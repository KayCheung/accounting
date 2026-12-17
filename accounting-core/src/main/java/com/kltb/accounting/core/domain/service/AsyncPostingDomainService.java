package com.kltb.accounting.core.domain.service;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.*;
import com.kltb.accounting.core.infrastructure.account.AccountBalanceCalculator;
import com.kltb.accounting.core.infrastructure.account.AccountBalanceResult;
import com.kltb.accounting.core.infrastructure.account.AccountValidator;
import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import org.apache.rocketmq.client.producer.SendResult;
import com.kltb.accounting.core.infrastructure.messaging.LocalMessageService;
import com.kltb.accounting.core.infrastructure.messaging.RocketMqProducerTemplate;
import com.kltb.accounting.core.infrastructure.messaging.PostingMessagePayload;
import com.kltb.accounting.core.infrastructure.persistence.entity.*;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountDetailMapper;
import com.kltb.accounting.core.infrastructure.persistence.mapper.SubAccountDetailMapper;
import com.kltb.accounting.core.infrastructure.persistence.repository.*;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.infrastructure.redis.RedisKeyConstants;
import com.kltb.accounting.core.shared.exception.AccountException;
import com.kltb.accounting.core.shared.exception.ServiceException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 异步过账领域服务
 * <p>
 * 职责：本地消息写入 + 消费端过账逻辑 + 状态联动
 * <p>
 * 是否记账：是（消费端执行余额变更）
 * 异常处理：
 *   - [AccountException] → 余额不足 → 消费失败，触发重试
 *   - [RuntimeException] → 系统异常 → 消费失败，触发重试
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncPostingDomainService {

    private final LocalMessageService localMessageService;
    private final RocketMqProducerTemplate rocketMqProducerTemplate;
    private final AccountingVoucherRepository accountingVoucherRepository;
    private final AccountRepository accountRepository;
    private final SubAccountRepository subAccountRepository;
    private final AccountDetailMapper accountDetailMapper;
    private final SubAccountDetailMapper subAccountDetailMapper;
    private final TransactionRepository transactionRepository;
    private final RollbackDomainService rollbackDomainService;
    private final BusinessRecordRepository businessRecordRepository;
    private final SubjectRepository subjectRepository;
    private final DistributedLockTemplate distributedLockTemplate;
    private final TransactionTemplate transactionTemplate;
    private final PostingDomainService postingDomainService;
    private final MessagingFeatureProperties messagingFeatureProperties;
    private final VoucheringDomainService voucheringDomainService;

    private static final String POSTING_TOPIC = "posting_topic";
    private static final String POSTING_TAG = "POSTING_ENTRY";

    /**
     * 写入异步过账本地消息（与实时过账同事务）
     *
     * @param entry   分录记录（is_unilateral=0 且 is_buffered=0）
     * @param voucher 凭证记录
     * @return 写入的本地消息持久化对象
     */
    public LocalMessagePO writeAsyncPostingMessage(AccountingVoucherEntryPO entry, AccountingVoucherPO voucher) {
        String payload = JSON.toJSONString(new PostingMessagePayload(
            voucher.getVoucherNo(),
            entry.getEntryId(),
            entry.getAccountNo(),
            entry.getSubjectCode(),
            entry.getDebitCredit() != null ? entry.getDebitCredit().getCode() : null,
            entry.getChangeDirection() != null ? entry.getChangeDirection().getCode() : null,
            entry.getAmount(),
            entry.getAccountingDate(),
            entry.getCurrency(),
            entry.getSummary()
        ));

        LocalMessagePO message = new LocalMessagePO();
        message.setMessageId(UUID.randomUUID().toString().replace("-", ""));
        message.setTopic(POSTING_TOPIC);
        message.setTag(POSTING_TAG);
        message.setBizType("POSTING_ENTRY");
        message.setBusinessKey(entry.getEntryId());
        message.setAttemptNo(1);
        message.setPayload(payload);
        message.setStatus(MessageStatusEnum.PENDING);
        message.setConsumeStatus(ConsumeStatusEnum.PENDING);
        message.setRetryCount(0);
        message.setMaxRetry(3);
        message.setNextRetryTime(LocalDateTime.now());

        List<LocalMessagePO> existingMessages = localMessageService.selectByBusinessKeys(List.of(entry.getEntryId()));
        boolean activeAttempt = existingMessages != null && existingMessages.stream().anyMatch(item ->
                item.getConsumeStatus() == null
                        || item.getConsumeStatus() == ConsumeStatusEnum.PENDING
                        || item.getConsumeStatus() == ConsumeStatusEnum.UNKNOWN);
        if (activeAttempt) {
            throw new ServiceException(ResultCode.PARAM_ERROR,
                    "分录已有未终态异步过账消息，禁止重复写入: entryId=" + entry.getEntryId());
        }
        localMessageService.save(message);
        return message;
    }

    /**
     * 该分录是否已经写过本地消息。有记录时不能再插入，否则会撞上 business_key 唯一键。
     */
    public boolean hasPostingMessage(String businessKey) {
        if (StrUtil.isBlank(businessKey)) {
            return false;
        }
        List<LocalMessagePO> existing = localMessageService.selectByBusinessKeys(List.of(businessKey));
        return existing != null && !existing.isEmpty();
    }

    /**
     * 补记成功后确认仍开放的尝试。
     */
    public void confirmOpenAttempts(List<String> businessKeys) {
        localMessageService.confirmOpenAttempts(businessKeys);
    }

    /**
     * 整张凭证一条异步消息。仅在凭证级开关打开时由过账入口调用。
     */
    public LocalMessagePO writeVoucherPostingMessage(AccountingVoucherPO voucher) {
        if (messagingFeatureProperties == null || !messagingFeatureProperties.isVoucherMessageEnabled()) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "凭证级过账消息未开启");
        }
        List<LocalMessagePO> existing = localMessageService.selectByBusinessKeys(List.of(voucher.getVoucherNo()));
        boolean active = existing != null && existing.stream().anyMatch(this::isActiveAttempt);
        if (active) {
            throw new ServiceException(ResultCode.PARAM_ERROR,
                    "凭证已有未终态过账消息，禁止再写凭证级消息: " + voucher.getVoucherNo());
        }
        PostingMessagePayload body = new PostingMessagePayload();
        body.setVoucherNo(voucher.getVoucherNo());
        body.setTxnNo(voucher.getTxnNo());
        body.setTraceNo(voucher.getTraceNo());
        body.setBizType("POSTING_VOUCHER");
        body.setAttemptNo(1);
        body.setAccountingDate(voucher.getAccountingDate());
        LocalMessagePO message = new LocalMessagePO();
        message.setMessageId(UUID.randomUUID().toString().replace("-", ""));
        message.setTopic(POSTING_TOPIC);
        message.setTag("POSTING_VOUCHER");
        message.setBizType("POSTING_VOUCHER");
        message.setBusinessKey(voucher.getVoucherNo());
        message.setAttemptNo(1);
        message.setPayload(JSON.toJSONString(body));
        message.setStatus(MessageStatusEnum.PENDING);
        message.setConsumeStatus(ConsumeStatusEnum.PENDING);
        message.setRetryCount(0);
        message.setMaxRetry(3);
        message.setNextRetryTime(LocalDateTime.now());
        localMessageService.save(message);
        return message;
    }

    /**
     * 凭证级消息在一个事务内按分录逐条过账，不按账户合并金额。
     */
    public void consumeVoucherPostingMessage(PostingMessagePayload payload) {
        if (payload == null || StrUtil.isBlank(payload.getVoucherNo())) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "凭证级过账消息缺少凭证号");
        }
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(payload.getVoucherNo());
        if (voucher == null) {
            throw new ServiceException(ResultCode.VOUCHER_NOT_FOUND, "凭证不存在: " + payload.getVoucherNo());
        }
        if (voucher.getStatus() == VoucherStatusEnum.REVERSED) {
            throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                    "凭证已冲销，拒绝凭证级过账: " + payload.getVoucherNo());
        }
        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(payload.getVoucherNo());
        if (entries == null) {
            entries = List.of();
        }
        voucheringDomainService.validateRecordAmountMatchesVoucherEntries(voucher.getAmount(), entries);
        List<AccountingVoucherEntryPO> pending = new java.util.ArrayList<>();
        for (AccountingVoucherEntryPO entry : entries) {
            if (entry.getBuffered() != null && entry.getBuffered() == 1) {
                continue;
            }
            if (entry.getStatus() == VoucherEntryStatusEnum.POSTED) {
                assertPostedDetailExists(payload.getVoucherNo(), entry.getEntryId());
                continue;
            }
            assertNoDetailBeforePosting(payload.getVoucherNo(), entry.getEntryId());
            pending.add(entry);
        }
        if (!pending.isEmpty()) {
            pending.sort(java.util.Comparator.comparing(AccountingVoucherEntryPO::getAccountNo,
                    java.util.Comparator.nullsLast(String::compareTo)));
            postingDomainService.executeRealTimePosting(voucher, pending);
        }
        updateStatusIfAllNonBufferPosted(payload.getVoucherNo());
    }

    private boolean isActiveAttempt(LocalMessagePO message) {
        return message.getConsumeStatus() == null
                || message.getConsumeStatus() == ConsumeStatusEnum.PENDING
                || message.getConsumeStatus() == ConsumeStatusEnum.UNKNOWN;
    }

    /**
     * 发送单条异步过账消息到 MQ（事务提交后调用）
     * <p>
     * 遵循 Transactional Outbox Pattern：
     * 发送成功立即将本地消息标记为已发送；
     * 发送失败或异常不中断主流程，保持 PENDING 状态，交由 LocalMessageRetryJob 定时补偿重试。
     *
     * @param message 本地消息对象
     */
    public void sendAsyncPostingMessage(LocalMessagePO message) {
        if (message == null || StrUtil.isBlank(message.getPayload())) {
            return;
        }
        try {
            byte[] body = message.getPayload().getBytes(StandardCharsets.UTF_8);
            SendResult sendResult = rocketMqProducerTemplate.send(
                message.getTopic(),
                message.getTag(),
                message.getMessageId(),
                body
            );
            if (sendResult != null) {
                localMessageService.markSent(message.getMessageId());
                log.info("[ASYNC-POSTING] 异步过账消息投递成功: messageId={}, businessKey={}",
                    message.getMessageId(), message.getBusinessKey());
            } else {
                log.warn("[ASYNC-POSTING] 异步过账消息投递返回空结果，交由 Job 补偿: messageId={}", message.getMessageId());
            }
        } catch (Exception e) {
            log.error("[ASYNC-POSTING] 异步过账消息投递异常，交由 Job 补偿: messageId={}, error={}",
                message.getMessageId(), e.getMessage(), e);
        }
    }

    /**
     * 批量发送异步过账消息到 MQ（事务提交后调用）
     *
     * @param messages 本地消息对象列表
     */
    public void sendAsyncPostingMessages(List<LocalMessagePO> messages) {
        if (messages == null || messages.isEmpty()) {
            return;
        }
        for (LocalMessagePO message : messages) {
            sendAsyncPostingMessage(message);
        }
    }

    /**
     * MQ 消费端：执行异步过账（独立事务）
     * <p>
     * 幂等：先检查分录 status 是否已是 2，是则直接返回成功
     */
    public void consumeAsyncPostingMessage(PostingMessagePayload payload) {
        // 1. 参数预校验（Fast-Fail）
        if (payload == null) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "异步过账消息体不能为空");
        }
        if (StrUtil.isBlank(payload.getVoucherNo()) || StrUtil.isBlank(payload.getEntryId())
            || StrUtil.isBlank(payload.getAccountNo())) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "异步过账消息体核心参数缺失");
        }
        if ("POSTING_VOUCHER".equals(payload.getBizType())) {
            consumeVoucherPostingMessage(payload);
            return;
        }
        if (payload.getAmount() == null || payload.getChangeDirection() == null) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "异步过账消息体金额或变动方向缺失");
        }

        // 2. 查询并校验分录（幂等检查）
        AccountingVoucherEntryPO entry = accountingVoucherRepository
            .selectEntriesByVoucherNo(payload.getVoucherNo())
            .stream()
            .filter(e -> payload.getEntryId().equals(e.getEntryId()))
            .findFirst()
            .orElse(null);

        if (entry == null) {
            log.error("[ASYNC-POSTING] 分录不存在: entryId={}, voucherNo={}", payload.getEntryId(), payload.getVoucherNo());
            throw new AccountException(ResultCode.DATA_NOT_FOUND, "分录不存在: " + payload.getEntryId());
        }

        if (entry.getStatus() == VoucherEntryStatusEnum.POSTED) {
            assertPostedDetailExists(payload.getVoucherNo(), entry.getEntryId());
            log.info("[ASYNC-POSTING] 分录已过账且明细存在，幂等跳过: entryId={}", payload.getEntryId());
            return;
        }
        assertNoDetailBeforePosting(payload.getVoucherNo(), entry.getEntryId());

        // 3. 查询并校验关联凭证（严格由凭证驱动，元数据完整性预检）
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(payload.getVoucherNo());
        if (voucher == null) {
            log.error("[ASYNC-POSTING] 异步过账凭证不存在: voucherNo={}", payload.getVoucherNo());
            throw new ServiceException(ResultCode.VOUCHER_NOT_FOUND, "异步过账凭证不存在: voucherNo=" + payload.getVoucherNo());
        }
        if (StrUtil.isBlank(voucher.getTxnNo())) {
            log.error("[ASYNC-POSTING] 异步过账凭证事务号缺失: voucherNo={}", payload.getVoucherNo());
            throw new ServiceException(ResultCode.PARAM_ERROR, "异步过账凭证事务号(txnNo)缺失，拒绝过账: voucherNo=" + payload.getVoucherNo());
        }
        if (voucher.getStatus() == VoucherStatusEnum.REVERSED) {
            throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                    "凭证已冲销，拒绝异步过账: voucherNo=" + payload.getVoucherNo());
        }
        voucheringDomainService.validateRecordAmountMatchesVoucherEntries(
                voucher.getAmount(), accountingVoucherRepository.selectEntriesByVoucherNo(payload.getVoucherNo()));
        requireEntryFacts(entry);
        if (StrUtil.isNotBlank(payload.getAccountNo()) && !payload.getAccountNo().equals(entry.getAccountNo())) {
            log.error("[ASYNC-POSTING] 消息账户与分录不一致，以分录为准: entryId={} payloadAccount={} entryAccount={}",
                    entry.getEntryId(), payload.getAccountNo(), entry.getAccountNo());
        }

        // 4. 查询主账户并校验状态（Fast-Fail），金额和方向以数据库分录为准
        String accountNo = entry.getAccountNo();
        AccountPO account = accountRepository.selectByAccountNo(accountNo);
        AccountValidator.validateExists(account, accountNo);
        AccountValidator.validatePostable(account, entry.getChangeDirection().getCode());

        // 5. 按 account_no 加悲观锁（行锁，获取最新持久态）
        List<AccountPO> lockedAccounts = accountRepository.selectForUpdateBatch(
            Collections.singletonList(accountNo));
        if (lockedAccounts.isEmpty()) {
            throw new AccountException(ResultCode.ACCOUNT_NOT_FOUND,
                "加锁查询账户为空: accountNo=" + accountNo);
        }
        AccountPO lockedAccount = lockedAccounts.get(0);
        entry = reloadEntry(payload.getVoucherNo(), payload.getEntryId());
        if (entry.getStatus() == VoucherEntryStatusEnum.POSTED) {
            assertPostedDetailExists(payload.getVoucherNo(), entry.getEntryId());
            return;
        }
        requireEntryFacts(entry);
        AccountValidator.validatePostable(lockedAccount, entry.getChangeDirection().getCode());

        // 6. 查询子账户并加锁（精准过滤可用余额子账户）
        List<SubAccountPO> subs = subAccountRepository.selectForUpdate(accountNo);
        SubAccountPO subAccount = subs != null
            ? subs.stream().filter(s -> BalanceTypeEnum.AVAILABLE.equals(s.getBalanceType())).findFirst().orElse(null)
            : null;

        // 7. 保存变更前余额
        BigDecimal oldBalance = lockedAccount.getBalance();
        BigDecimal subOldBalance = subAccount != null ? subAccount.getBalance() : null;

        // 获取科目配置（优先按消息科目查，为空按账户科目查，再查不到从账户现有方向兜底）
        String targetSubjectCode = StrUtil.isNotBlank(entry.getSubjectCode())
                ? entry.getSubjectCode()
                : lockedAccount.getSubjectCode();
        SubjectBalanceDirectionEnum subjectDir = null;
        if (StrUtil.isNotBlank(targetSubjectCode)) {
            AccountSubjectPO subj = subjectRepository.selectByCode(targetSubjectCode);
            if (subj != null) {
                subjectDir = subj.getDebitCredit();
            }
        }
        if (subjectDir == null) {
            subjectDir = (lockedAccount.getBalanceDirection() == BalanceDirectionEnum.CREDIT)
                    ? SubjectBalanceDirectionEnum.CREDIT
                    : SubjectBalanceDirectionEnum.DEBIT;
        }

        DebitCreditEnum entryDc = entry.getDebitCredit();
        ChangeDirectionEnum entryChangeDir = entry.getChangeDirection();
        BigDecimal amount = entry.getAmount();

        // 8. 试算新余额与方向（遵循绝对值法则，支持表外及双向翻转）
        AccountBalanceResult mainResult = AccountBalanceCalculator.calculate(
            oldBalance,
            lockedAccount.getBalanceDirection(),
            subjectDir,
            entryDc,
            entryChangeDir,
            amount
        );
        BigDecimal newBalance = mainResult.getNewBalance();

        BigDecimal subNewBalance = null;
        if (subAccount != null) {
            BalanceDirectionEnum subDir = subAccount.getBalanceDirection() != null
                    ? subAccount.getBalanceDirection()
                    : lockedAccount.getBalanceDirection();
            AccountBalanceResult subResult = AccountBalanceCalculator.calculate(
                subOldBalance,
                subDir,
                subjectDir,
                entryDc,
                entryChangeDir,
                amount
            );
            subNewBalance = subResult.getNewBalance();
            subAccount.setBalance(subNewBalance);
            subAccount.setBalanceDirection(subResult.getNewDirection());
            subAccountRepository.updateById(subAccount);
        }

        // 9. 更新主账户余额与方向（乐观锁版本号由 MyBatis-Plus 插件自动管理）
        lockedAccount.setBalance(newBalance);
        lockedAccount.setBalanceDirection(mainResult.getNewDirection());
        accountRepository.updateById(lockedAccount);

        // 11. 写入 t_account_detail
        AccountDetailPO detail = new AccountDetailPO();
        detail.setVoucherNo(voucher.getVoucherNo())
            .setEntryId(payload.getEntryId())
            .setTxnNo(voucher.getTxnNo())
            .setTraceNo(voucher.getTraceNo())
            .setTraceSeq(voucher.getTraceSeq() != null ? voucher.getTraceSeq() : 0)
            .setSubjectCode(entry.getSubjectCode())
            .setAccountNo(entry.getAccountNo())
            .setBusinessCode(voucher.getBusinessCode())
            .setTradingCode(voucher.getTradingCode())
            .setPayChannel(voucher.getPayChannel())
            .setTradeType(voucher.getTradeType())
            .setTradeTime(voucher.getTradeTime())
            .setDebitCredit(entryDc)
            .setChangeDirection(mainResult.getChangeDirection())
            .setCurrency(entry.getCurrency())
            .setPreBalance(oldBalance)
            .setAmount(amount)
            .setPostBalance(newBalance)
            .setAccountingDate(voucher.getAccountingDate())
            .setSummary(StrUtil.isNotBlank(entry.getSummary()) ? entry.getSummary() : voucher.getSummary())
            .setTenantId(voucher.getTenantId());
        accountDetailMapper.insert(detail);

        // 12. 写入 t_sub_account_detail
        if (subAccount != null) {
            SubAccountDetailPO subDetail = new SubAccountDetailPO();
            subDetail.setVoucherNo(voucher.getVoucherNo())
                .setEntryId(payload.getEntryId())
                .setTxnNo(voucher.getTxnNo())
                .setTraceNo(voucher.getTraceNo())
                .setTraceSeq(voucher.getTraceSeq() != null ? voucher.getTraceSeq() : 0)
                .setAccountNo(entry.getAccountNo())
                .setBalanceType(subAccount.getBalanceType() != null ? subAccount.getBalanceType() : BalanceTypeEnum.AVAILABLE)
                .setTradingCode(voucher.getTradingCode())
                .setTradeType(voucher.getTradeType())
                .setTradeTime(voucher.getTradeTime())
                .setDebitCredit(entryDc)
                .setChangeDirection(mainResult.getChangeDirection())
                .setCurrency(entry.getCurrency())
                .setPreBalance(subOldBalance)
                .setAmount(amount)
                .setPostBalance(subNewBalance)
                .setAccountingDate(voucher.getAccountingDate())
                .setSummary(StrUtil.isNotBlank(entry.getSummary()) ? entry.getSummary() : voucher.getSummary())
                .setTenantId(voucher.getTenantId());
            subAccountDetailMapper.insert(subDetail);
        }

        // 13. 更新分录状态为已过账
        entry.setStatus(VoucherEntryStatusEnum.POSTED);
        entry.setBalanceUpdateTime(LocalDateTime.now());
        accountingVoucherRepository.markEntryPosted(entry);

        // 14. 检查并联动更新凭证/事务状态
        updateStatusIfAllNonBufferPosted(payload.getVoucherNo());

        // 消费确认由 PostingMessageConsumer 在同一事务内按本地 messageId 调用 markConsumeConfirmed。
        // 这里不再 markSent(entryId)：那会按业务键改投递状态。

        log.info("[ASYNC-POSTING] 异步过账成功: entryId={}, accountNo={}", entry.getEntryId(), entry.getAccountNo());
    }

    /**
     * 明细唯一键冲突并且原事务已回滚后，在新事务里重查分录和明细。
     */
    public DuplicateDetailOutcome reconcileDuplicateDetail(String voucherNo, String entryId,
                                                           String messageId, Integer attemptNo) {
        DuplicateDetailOutcome outcome = transactionTemplate.execute(status -> {
            AccountingVoucherEntryPO latest = reloadEntry(voucherNo, entryId);
            boolean posted = latest.getStatus() == VoucherEntryStatusEnum.POSTED;
            boolean hasDetail = detailExists(voucherNo, entryId);
            if (posted && hasDetail) {
                return DuplicateDetailOutcome.IDEMPOTENT;
            }
            if (posted || hasDetail) {
                return DuplicateDetailOutcome.BLOCK;
            }
            return DuplicateDetailOutcome.ABSENT;
        });
        if (outcome == DuplicateDetailOutcome.IDEMPOTENT && StrUtil.isNotBlank(messageId) && attemptNo != null) {
            transactionTemplate.execute(status -> {
                localMessageService.markConsumeConfirmed(messageId, attemptNo);
                return null;
            });
        }
        return outcome;
    }

    private boolean detailExists(String voucherNo, String entryId) {
        List<AccountDetailPO> details = accountDetailMapper.selectByVoucherNo(voucherNo);
        return details != null && details.stream().anyMatch(detail -> entryId.equals(detail.getEntryId()));
    }

    public enum DuplicateDetailOutcome {
        IDEMPOTENT,
        BLOCK,
        ABSENT
    }

    /**
     * 消费事务已经回滚后调用。记录本次尝试失败。
     * 没有任何已过账分录时，把凭证、事务、流水记为失败。已有过账分录时只告警。
     */
    public void recordTerminalConsumeFailure(String voucherNo, String messageId, Integer attemptNo,
                                             String errorCode, String errorMessage) {
        transactionTemplate.execute(status -> {
            boolean insufficient = "2001".equals(errorCode);
            LocalDateTime nextCompensateTime = insufficient ? LocalDateTime.now().plusSeconds(60) : null;
            if (StrUtil.isNotBlank(messageId) && attemptNo != null) {
                localMessageService.markConsumeFailed(messageId, attemptNo, errorCode, errorMessage, nextCompensateTime);
            }
            List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo);
            boolean partialPosted = entries != null && entries.stream()
                    .anyMatch(item -> item.getStatus() == VoucherEntryStatusEnum.POSTED);
            AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
            if (partialPosted || voucher == null || voucher.getStatus() == VoucherStatusEnum.POSTED
                    || voucher.getStatus() == VoucherStatusEnum.REVERSED) {
                log.error("[ASYNC-POSTING] 异步消费终止，凭证已有过账或终态，不改凭证状态、不冲账: voucherNo={} errorCode={}",
                        voucherNo, errorCode);
                return null;
            }
            voucher.setStatus(VoucherStatusEnum.FAILED);
            voucher.setFailReason(errorMessage);
            accountingVoucherRepository.updateById(voucher);
            if (StrUtil.isNotBlank(voucher.getTxnNo())) {
                transactionRepository.updateStatusByTxnNo(
                        voucher.getTxnNo(), TransactionStatusEnum.FAILED, errorMessage, LocalDateTime.now());
            }
            if (StrUtil.isNotBlank(voucher.getTraceNo())) {
                businessRecordRepository.updateStatusByTraceNo(voucher.getTraceNo(), BusinessRecordStatusEnum.FAILED);
            }
            return null;
        });
    }

    private AccountingVoucherEntryPO reloadEntry(String voucherNo, String entryId) {
        return accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo).stream()
                .filter(item -> entryId.equals(item.getEntryId()))
                .findFirst()
                .orElseThrow(() -> new AccountException(ResultCode.DATA_NOT_FOUND, "分录不存在: " + entryId));
    }

    private void requireEntryFacts(AccountingVoucherEntryPO entry) {
        if (StrUtil.isBlank(entry.getAccountNo()) || entry.getAmount() == null
                || entry.getChangeDirection() == null || entry.getDebitCredit() == null) {
            throw new ServiceException(ResultCode.PARAM_ERROR,
                    "分录记账要素不完整，拒绝按消息体过账: entryId=" + entry.getEntryId());
        }
    }

    private void assertPostedDetailExists(String voucherNo, String entryId) {
        List<AccountDetailPO> details = accountDetailMapper.selectByVoucherNo(voucherNo);
        boolean exists = details != null && details.stream().anyMatch(detail -> entryId.equals(detail.getEntryId()));
        if (!exists) {
            throw new ServiceException(ResultCode.DATA_NOT_FOUND,
                    "分录已过账但缺少账户明细，禁止补记: voucherNo=" + voucherNo + ", entryId=" + entryId);
        }
    }

    private void assertNoDetailBeforePosting(String voucherNo, String entryId) {
        List<AccountDetailPO> details = accountDetailMapper.selectByVoucherNo(voucherNo);
        boolean exists = details != null && details.stream().anyMatch(detail -> entryId.equals(detail.getEntryId()));
        if (exists) {
            throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                    "分录未过账但已有账户明细，禁止重复记账: voucherNo=" + voucherNo + ", entryId=" + entryId);
        }
    }

    /**
     * 检查凭证所有非缓冲分录（含异步+实时）是否都已过账
     */
    public boolean areAllNonBufferEntriesPosted(String voucherNo) {
        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository
            .selectEntriesByVoucherNo(voucherNo);
        return entries.stream()
            .filter(e -> e.getBuffered() == null || e.getBuffered() != 1)
            .allMatch(e -> e.getStatus() == VoucherEntryStatusEnum.POSTED);
    }

    /**
     * 联动更新凭证状态和事务状态
     * 当所有非缓冲分录都过账成功后：
     *   - 若无缓冲分录：凭证 status=3(已过账)
     *   - 事务 status=2(成功)
     *   - 流水 status=2(成功)
     */
    public void updateStatusIfAllNonBufferPosted(String voucherNo) {
        if (areAllNonBufferEntriesPosted(voucherNo)) {
            List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo);
            boolean hasBuffer = entries.stream().anyMatch(e -> e.getBuffered() != null && e.getBuffered() == 1);
            if (!hasBuffer) {
                // 无缓冲分录，且所有非缓冲分录均已过账：更新凭证状态为已过账
                accountingVoucherRepository.updateStatusByVoucherNo(voucherNo, VoucherStatusEnum.POSTED.getCode());
            }

            // 更新事务状态
            AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
            if (voucher != null && voucher.getTxnNo() != null) {
                TransactionPO txn = transactionRepository.selectByTxnNo(voucher.getTxnNo());
                if (txn != null) {
                    transactionRepository.updateStatusByTxnNo(
                        voucher.getTxnNo(),
                        TransactionStatusEnum.SUCCESS,
                        null,
                        LocalDateTime.now()
                    );
                }
            }

            // 更新流水状态为成功
            if (voucher != null && StrUtil.isNotBlank(voucher.getTraceNo())) {
                businessRecordRepository.updateStatusByTraceNo(
                    voucher.getTraceNo(), BusinessRecordStatusEnum.SUCCESS);
            }

            log.info("[ASYNC-POSTING] 所有非缓冲分录已过账，凭证/事务/流水状态已联动更新: voucherNo={}", voucherNo);
        }
    }

    /**
     * 在凭证分布式锁与全新事务保护下，检查并对齐凭证终态。
     * <p>
     * 解决 RocketMQ 多线程并发消费场景下，MySQL 可重复读(REPEATABLE READ)
     * 隔离级别的 MVCC 快照读导致的多线程均判定“未全部分录过账”从而遗漏凭证终态推进的问题。
     *
     * @param voucherNo 凭证号
     */
    public void syncVoucherStatusIfAllPosted(String voucherNo) {
        if (StrUtil.isBlank(voucherNo)) {
            return;
        }
        String lockKey = RedisKeyConstants.Lock.Voucher.voucherMutex(voucherNo);
        try {
            distributedLockTemplate.execute(lockKey, 5, 30, () -> {
                transactionTemplate.execute(status -> {
                    AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
                    if (voucher == null || voucher.getStatus() == VoucherStatusEnum.POSTED || voucher.getStatus() == VoucherStatusEnum.REVERSED) {
                        return null;
                    }
                    updateStatusIfAllNonBufferPosted(voucherNo);
                    return null;
                });
                return null;
            });
        } catch (Exception e) {
            log.warn("[ASYNC-POSTING] 凭证终态同步加锁或执行异常，交由定时任务兜底: voucherNo={}, error={}",
                voucherNo, e.getMessage());
        }
    }

    /**
     * 异步消费失败后的回滚入口（由 PostingMessageConsumer 调用）
     * <p>
     * 当 MQ 消费重试超限且不可重试时，调用 RollbackDomainService 执行单边回滚。
     */
    public void executeRollbackOnAsyncFailure(String voucherNo, String entryId, String failReason) {
        // 先查询凭证关联的 txnNo
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
        if (voucher == null) {
            log.error("[ASYNC-POSTING] 回滚失败，凭证不存在: voucherNo={}", voucherNo);
            return;
        }
        String txnNo = voucher.getTxnNo();

        rollbackDomainService.executeRollbackForAsyncFailure(voucherNo, txnNo, failReason);
    }
}
