package com.kltb.accounting.core.infrastructure.messaging;

import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.ConsumeStatusEnum;
import com.kltb.accounting.core.domain.enums.MessageStatusEnum;
import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.shared.exception.ServiceException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/**
 * 追加过账尝试。开关关闭或 V34 未执行时拒绝写入，避免撞 business_key 唯一键。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocalMessageAttemptService {

    private final MessagingFeatureProperties messagingFeatureProperties;
    private final LocalMessageService localMessageService;
    private final DistributedLockTemplate distributedLockTemplate;
    private final TransactionTemplate transactionTemplate;

    public LocalMessagePO appendAttempt(String businessKey, String reason) {
        if (messagingFeatureProperties == null || !messagingFeatureProperties.isAttemptAppendEnabled()) {
            throw new ServiceException(ResultCode.PARAM_ERROR,
                    "追加尝试未开启。V34 执行且旧消费者下线之前，禁止为同一业务键写入新尝试");
        }
        if (businessKey == null || businessKey.isBlank()) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "追加尝试缺少业务键");
        }
        String lockKey = "local-msg-attempt:" + businessKey;
        try {
            return distributedLockTemplate.execute(lockKey, 3, 30, () ->
                    transactionTemplate.execute(status -> doAppend(businessKey, reason)));
        } catch (DuplicateKeyException ex) {
            throw new ServiceException(ResultCode.PARAM_ERROR,
                    "当前仍存在 business_key 唯一键，不能追加尝试。请先完成 V34: " + businessKey);
        }
    }

    private LocalMessagePO doAppend(String businessKey, String reason) {
        List<LocalMessagePO> rows = localMessageService.selectByBusinessKeys(List.of(businessKey));
        if (rows == null || rows.isEmpty()) {
            throw new ServiceException(ResultCode.DATA_NOT_FOUND, "没有可追加的原消息: " + businessKey);
        }
        boolean active = rows.stream().anyMatch(row ->
                row.getConsumeStatus() == null
                        || row.getConsumeStatus() == ConsumeStatusEnum.PENDING
                        || row.getConsumeStatus() == ConsumeStatusEnum.UNKNOWN);
        if (active) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "存在未终态尝试，禁止追加: " + businessKey);
        }
        LocalMessagePO latest = rows.stream()
                .max(Comparator.comparing(row -> row.getAttemptNo() == null ? 1 : row.getAttemptNo()))
                .orElseThrow();
        int nextAttempt = (latest.getAttemptNo() == null ? 1 : latest.getAttemptNo()) + 1;
        LocalMessagePO next = new LocalMessagePO();
        next.setMessageId(UUID.randomUUID().toString().replace("-", ""));
        next.setTopic(latest.getTopic());
        next.setTag(latest.getTag());
        next.setBizType(latest.getBizType());
        next.setBusinessKey(businessKey);
        next.setAttemptNo(nextAttempt);
        next.setParentMessageId(latest.getMessageId());
        next.setPayload(latest.getPayload());
        next.setStatus(MessageStatusEnum.PENDING);
        next.setConsumeStatus(ConsumeStatusEnum.PENDING);
        next.setConsumeErrorMessage(reason == null ? "" : reason);
        next.setRetryCount(0);
        next.setMaxRetry(latest.getMaxRetry() == null ? 3 : latest.getMaxRetry());
        next.setNextRetryTime(LocalDateTime.now());
        localMessageService.save(next);
        log.warn("[LOCAL-MSG] 已追加尝试: businessKey={} attemptNo={} parent={}",
                businessKey, nextAttempt, latest.getMessageId());
        return next;
    }
}
