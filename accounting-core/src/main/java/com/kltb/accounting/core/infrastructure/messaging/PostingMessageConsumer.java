package com.kltb.accounting.core.infrastructure.messaging;

import cn.hutool.core.util.StrUtil;
import com.kltb.accounting.core.domain.enums.ConsumeStatusEnum;
import com.kltb.accounting.core.domain.service.AsyncPostingDomainService;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.domain.service.RollbackDomainService;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.infrastructure.redis.RedisKeyConstants;
import com.kltb.accounting.core.shared.exception.GenericException;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * RocketMQ 消费端：异步过账消息监听器
 * <p>
 * 职责：接收异步过账消息，委托 AsyncPostingDomainService 执行。
 * 继承 AbstractMqConsumer，具备内置消费幂等校验（t_message_receipt）与消费回执追踪能力。
 * 不可重试异常或重试超限记为终止失败：失败回执、ACK 本条消息、不自动冲账。
 * 可重试异常向上抛出由基类捕获记录失败回执，并触发 RocketMQ 重试（RECONSUME_LATER）。
 * <p>
 * 是否记账：是（消费端执行余额变更）
 * 事务处理：每次消费通过 TransactionTemplate 开启独立事务
 */
@Slf4j
@Component
public class PostingMessageConsumer extends AbstractMqConsumer<PostingMessagePayload> {

    private final AsyncPostingDomainService asyncPostingDomainService;
    private final RollbackDomainService rollbackDomainService;
    private final LocalMessageService localMessageService;
    private final DistributedLockTemplate distributedLockTemplate;
    private final TransactionTemplate transactionTemplate;

    @Value("${accounting.messaging.rocketmq.consumer.posting-group:GID_ACCOUNTING_POSTING}")
    private String consumerGroup;

    private static final int MAX_RETRY = 3;

    public PostingMessageConsumer(MessageReceiptRepository receiptRepository,
                                  AsyncPostingDomainService asyncPostingDomainService,
                                  RollbackDomainService rollbackDomainService,
                                  LocalMessageService localMessageService,
                                  DistributedLockTemplate distributedLockTemplate,
                                  TransactionTemplate transactionTemplate) {
        super(receiptRepository);
        this.asyncPostingDomainService = asyncPostingDomainService;
        this.rollbackDomainService = rollbackDomainService;
        this.localMessageService = localMessageService;
        this.distributedLockTemplate = distributedLockTemplate;
        this.transactionTemplate = transactionTemplate;
    }

    @Override
    protected String getConsumerGroup() {
        return consumerGroup != null ? consumerGroup : "GID_ACCOUNTING_POSTING";
    }

    @Override
    protected void doConsume(PostingMessagePayload payload, MessageExt message) throws Exception {
        int retryCount = message.getReconsumeTimes();
        if (retryCount >= MAX_RETRY) {
            log.error("[POSTING-CONSUMER] 重试超限，终止本尝试且不冲账: entryId={} reconsumeTimes={}",
                payload.getEntryId(), retryCount);
            recordTerminal(payload, message, "RETRY_EXHAUSTED", "重试超过最大次数 " + MAX_RETRY);
            throw new TerminalConsumeException("RETRY_EXHAUSTED", "重试超过最大次数 " + MAX_RETRY);
        }

        try {
            String lockKey = RedisKeyConstants.Lock.Voucher.voucherMutex(payload.getVoucherNo());
            distributedLockTemplate.execute(lockKey, 5, 60, () -> {
                if (isConfirmedAttempt(message)) {
                    log.info("[POSTING-CONSUMER] 尝试已确认，跳过重复入账: messageId={}", message.getKeys());
                    return null;
                }
                transactionTemplate.execute(status -> {
                    rejectClosedAttempt(message);
                    asyncPostingDomainService.consumeAsyncPostingMessage(payload);
                    if (StrUtil.isNotBlank(message.getKeys())) {
                        localMessageService.markConsumeConfirmed(message.getKeys(), 1);
                    }
                    return null;
                });
                return null;
            });
            // 单条分录事务成功提交后，在分布式锁与独立事务中执行终态检查与联动更新
            asyncPostingDomainService.syncVoucherStatusIfAllPosted(payload.getVoucherNo());
        } catch (TerminalConsumeException terminal) {
            throw terminal;
        } catch (Exception e) {
            if (isDuplicateKey(e)) {
                AsyncPostingDomainService.DuplicateDetailOutcome outcome =
                        asyncPostingDomainService.reconcileDuplicateDetail(
                                payload.getVoucherNo(), payload.getEntryId(), message.getKeys(),
                                StrUtil.isBlank(message.getKeys()) ? null : 1);
                if (outcome == AsyncPostingDomainService.DuplicateDetailOutcome.IDEMPOTENT) {
                    log.info("[POSTING-CONSUMER] 明细唯一键冲突后确认分录已过账: entryId={}", payload.getEntryId());
                    asyncPostingDomainService.syncVoucherStatusIfAllPosted(payload.getVoucherNo());
                    return;
                }
                if (outcome == AsyncPostingDomainService.DuplicateDetailOutcome.BLOCK) {
                    recordTerminal(payload, message, "DUPLICATE_DETAIL", "账户明细已存在但分录状态不一致");
                    throw new TerminalConsumeException("DUPLICATE_DETAIL", "账户明细已存在但分录状态不一致");
                }
            }
            if (!rollbackDomainService.isRetryable(e)) {
                String code = resolveTerminalCode(e);
                log.error("[POSTING-CONSUMER] 不可重试异常，终止本尝试且不冲账: entryId={}", payload.getEntryId(), e);
                recordTerminal(payload, message, code, e.getMessage());
                throw new TerminalConsumeException(code, e.getMessage());
            }
            log.warn("[POSTING-CONSUMER] 消费失败，等待重试: attempt={}/{} entryId={}",
                retryCount + 1, MAX_RETRY, payload.getEntryId());
            throw e;
        }
    }

    private boolean isDuplicateKey(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof org.springframework.dao.DuplicateKeyException
                    || current instanceof java.sql.SQLIntegrityConstraintViolationException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isConfirmedAttempt(MessageExt message) {
        LocalMessagePO attempt = loadAttempt(message);
        return attempt != null && attempt.getConsumeStatus() == ConsumeStatusEnum.CONFIRMED;
    }

    private void rejectClosedAttempt(MessageExt message) {
        LocalMessagePO attempt = loadAttempt(message);
        if (attempt == null || attempt.getConsumeStatus() == null) {
            return;
        }
        if (attempt.getConsumeStatus() == ConsumeStatusEnum.CANCELLED
                || attempt.getConsumeStatus() == ConsumeStatusEnum.FAILED) {
            throw new TerminalConsumeException("TERMINAL_CANCELLED",
                    "尝试已取消或已失败，拒绝入账: messageId=" + attempt.getMessageId());
        }
    }

    private LocalMessagePO loadAttempt(MessageExt message) {
        if (message == null || StrUtil.isBlank(message.getKeys())) {
            return null;
        }
        return localMessageService.selectByMessageId(message.getKeys());
    }

    private void recordTerminal(PostingMessagePayload payload, MessageExt message, String errorCode, String errorMessage) {
        Integer attemptNo = StrUtil.isBlank(message.getKeys()) ? null : 1;
        asyncPostingDomainService.recordTerminalConsumeFailure(
                payload.getVoucherNo(), message.getKeys(), attemptNo, errorCode, errorMessage);
    }

    private String resolveTerminalCode(Exception exception) {
        if (exception instanceof GenericException genericException && genericException.getResultCode() != null) {
            return genericException.getResultCode().getCode();
        }
        return "TERMINAL";
    }
}
