package com.kltb.accounting.core.infrastructure.messaging;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.api.request.LocalMessagePageQueryRequest;
import com.kltb.accounting.core.domain.enums.ConsumeStatusEnum;
import com.kltb.accounting.core.shared.exception.ServiceException;
import com.kltb.accounting.core.domain.enums.MessageStatusEnum;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.infrastructure.persistence.mapper.LocalMessageMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 本地消息表服务（Outbox Pattern）
 *
 * <p>职责：封装 t_local_message 的写入与查询能力，供业务事务内写入和补偿 Job 读取。
 *
 * <p>是否记账：否（中间件可靠投递支撑能力）。
 *
 * <p>事务处理：
 * <ul>
 *   <li>本类不创建新事务，不使用 @Transactional</li>
 *   <li>save() 必须由调用方在 TransactionTemplate 内调用，确保与业务数据同事务提交</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LocalMessageService {

    private static final int MAX_SCAN_LIMIT = 100;
    private static final int DEFAULT_MAX_RETRY = 3;
    private static final long CLAIM_PROTECT_SECONDS = 5L;

    private final LocalMessageMapper localMessageMapper;

    /**
     * 写入本地消息
     *
     * <p>是否记账：否。
     *
     * <p>异常处理：
     * <ul>
     *   <li>参数为空或关键字段为空：抛出 IllegalArgumentException，阻断调用方事务提交</li>
     * </ul>
     *
     * @param message 本地消息实体（必须包含 messageId/topic/businessKey）
     */
    public void save(LocalMessagePO message) {
        if (message == null) {
            throw new IllegalArgumentException("本地消息对象不能为空");
        }
        if (isBlank(message.getMessageId()) || isBlank(message.getTopic()) || isBlank(message.getBusinessKey())) {
            throw new IllegalArgumentException("messageId / topic / businessKey 不能为空");
        }

        // 防御性拷贝，防止调用方传入的对象被意外修改后泄漏回调用方
        LocalMessagePO po = new LocalMessagePO();
        po.setMessageId(message.getMessageId())
                .setTopic(message.getTopic())
                .setTag(message.getTag())
                .setBizType(isBlank(message.getBizType()) ? "POSTING_ENTRY" : message.getBizType())
                .setBusinessKey(message.getBusinessKey())
                .setAttemptNo(message.getAttemptNo() != null ? message.getAttemptNo() : 1)
                .setParentMessageId(message.getParentMessageId())
                .setPayload(message.getPayload())
                .setStatus(message.getStatus() != null ? message.getStatus() : MessageStatusEnum.PENDING)
                .setConsumeStatus(message.getConsumeStatus() != null ? message.getConsumeStatus() : ConsumeStatusEnum.PENDING)
                .setConsumeErrorCode(message.getConsumeErrorCode() != null ? message.getConsumeErrorCode() : "")
                .setConsumeErrorMessage(message.getConsumeErrorMessage() != null ? message.getConsumeErrorMessage() : "")
                .setConsumeTime(message.getConsumeTime())
                .setRetryCount(message.getRetryCount() != null ? message.getRetryCount() : 0)
                .setMaxRetry((message.getMaxRetry() != null && message.getMaxRetry() > 0) ? message.getMaxRetry() : DEFAULT_MAX_RETRY)
                .setNextRetryTime(message.getNextRetryTime() != null ? message.getNextRetryTime() : LocalDateTime.now())
                .setNextCompensateTime(message.getNextCompensateTime());
        localMessageMapper.insert(po);
    }

    /**
     * 标记消息已发送
     *
     * <p>是否记账：否。
     *
     * <p>异常处理：
     * <ul>
     *   <li>messageId 为空：抛出 IllegalArgumentException</li>
     * </ul>
     *
     * @param messageId 业务消息 ID
     */
    public void markSent(String messageId) {
        if (isBlank(messageId)) {
            throw new IllegalArgumentException("messageId 不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        int affected = localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                        .set(LocalMessagePO::getStatus, MessageStatusEnum.SENT)
                        .set(LocalMessagePO::getSendTime, now)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
        if (affected == 0) {
            log.info("[LOCAL-MSG] 未更新投递状态，消息不存在或已不是待发送: messageId={}", messageId);
        }
    }

    /**
     * 在账务事务内确认本尝试消费成功。
     * 只把待确认(0)改为已确认(1)。存量未知(9)和已取消不在这里改写。
     *
     * @param messageId 本地消息 ID
     * @param attemptNo 尝试序号
     */
    public void markConsumeConfirmed(String messageId, Integer attemptNo) {
        if (isBlank(messageId) || attemptNo == null) {
            throw new IllegalArgumentException("messageId / attemptNo 不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        int affected = localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .eq(LocalMessagePO::getAttemptNo, attemptNo)
                        .eq(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING)
                        .set(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.CONFIRMED)
                        .set(LocalMessagePO::getConsumeTime, now)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
        if (affected == 0) {
            log.info("[LOCAL-MSG] 消费确认未更新，尝试不存在、已确认或不是待确认: messageId={} attemptNo={}",
                    messageId, attemptNo);
        }
    }

    /**
     * 补记成功后，把仍待确认或存量未知的尝试记为已确认。已失败、已取消的记录不改写。
     */
    public void confirmOpenAttempts(List<String> businessKeys) {
        if (businessKeys == null || businessKeys.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getBusinessKey, businessKeys)
                        .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                        .set(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.CONFIRMED)
                        .set(LocalMessagePO::getConsumeTime, now)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
    }

    /**
     * 账务事务回滚后，在独立事务里把仍待确认的尝试记为消费失败。
     * 仅 2001 写入下一次补偿时间。已取消或已确认的尝试不改写。
     */
    public void markConsumeFailed(String messageId, Integer attemptNo, String errorCode,
                                  String errorMessage, LocalDateTime nextCompensateTime) {
        if (isBlank(messageId) || attemptNo == null) {
            throw new IllegalArgumentException("messageId / attemptNo 不能为空");
        }
        LocalDateTime now = LocalDateTime.now();
        String safeCode = errorCode == null ? "" : errorCode;
        String safeMessage = errorMessage == null ? "" : errorMessage;
        if (safeMessage.length() > 255) {
            safeMessage = safeMessage.substring(0, 255);
        }
        int affected = localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .eq(LocalMessagePO::getAttemptNo, attemptNo)
                        .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                        .set(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.FAILED)
                        .set(LocalMessagePO::getConsumeErrorCode, safeCode)
                        .set(LocalMessagePO::getConsumeErrorMessage, safeMessage)
                        .set(LocalMessagePO::getConsumeTime, now)
                        .set(nextCompensateTime != null, LocalMessagePO::getNextCompensateTime, nextCompensateTime)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
        if (affected == 0) {
            log.info("[LOCAL-MSG] 消费失败未更新，尝试不存在或已终态: messageId={} attemptNo={}", messageId, attemptNo);
        }
    }

    /**
     * 取消仍待确认的尝试。未发送的改为投递失败，已发送的保留已发送。
     */
    public void cancelActiveAttempts(List<String> businessKeys, String reason) {
        if (businessKeys == null || businessKeys.isEmpty()) {
            return;
        }
        log.warn("[LOCAL-MSG] 取消未确认尝试: businessKeys={}, reason={}", businessKeys, reason);
        LocalDateTime now = LocalDateTime.now();
        String safeReason = reason == null ? "" : reason;
        if (safeReason.length() > 255) {
            safeReason = safeReason.substring(0, 255);
        }
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getBusinessKey, businessKeys)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                        .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                        .set(LocalMessagePO::getStatus, MessageStatusEnum.FAILED)
                        .set(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.CANCELLED)
                        .set(LocalMessagePO::getConsumeErrorMessage, safeReason)
                        .set(LocalMessagePO::getConsumeTime, now)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getBusinessKey, businessKeys)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.SENT)
                        .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                        .set(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.CANCELLED)
                        .set(LocalMessagePO::getConsumeErrorMessage, safeReason)
                        .set(LocalMessagePO::getConsumeTime, now)
                        .set(LocalMessagePO::getUpdateTime, now)
        );
    }

    /**
     * 标记消息失败
     *
     * <p>是否记账：否。
     *
     * <p>异常处理：
     * <ul>
     *   <li>messageId 为空：抛出 IllegalArgumentException</li>
     * </ul>
     *
     * @param messageId 业务消息 ID
     * @param reason 失败原因（用于日志）
     */
    public void markFailed(String messageId, String reason) {
        if (isBlank(messageId)) {
            throw new IllegalArgumentException("messageId 不能为空");
        }
        log.error("[LOCAL-MSG] 标记消息失败 messageId={} reason={}", messageId, reason);
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .set(LocalMessagePO::getStatus, MessageStatusEnum.FAILED)
                        .set(LocalMessagePO::getUpdateTime, LocalDateTime.now())
        );
    }

    /**
     * 查询待发送消息
     *
     * <p>是否记账：否。
     *
     * <p>异常处理：
     * <ul>
     *   <li>limit 非法值：自动归一化为 [1,100] 范围</li>
     * </ul>
     *
     * @param limit 扫描数量上限（最大 100）
     * @return 待发送消息列表
     */
    public List<LocalMessagePO> queryPending(int limit) {
        return queryPendingByShard(limit, 0, 1);
    }

    /**
     * 查询待发送的本地消息（Step 12 P0-6）
     * 复用 queryPending 逻辑，返回待发送消息列表。
     *
     * @param limit 扫描数量上限（最大 100）
     * @return 待发送消息列表
     */
    public List<LocalMessagePO> selectPendingMessages(int limit) {
        return queryPending(limit);
    }

    /**
     * 分片查询待发送消息（XXL-JOB 分片）
     *
     * @param limit 扫描数量上限（最大 100）
     * @param shardIndex 分片序号（从 0 开始）
     * @param shardTotal 分片总数
     * @return 当前分片待发送消息
     */
    public List<LocalMessagePO> queryPendingByShard(int limit, int shardIndex, int shardTotal) {
        if (shardTotal <= 0 || shardIndex < 0 || shardIndex >= shardTotal) {
            return Collections.emptyList();
        }
        int actualLimit = Math.min(Math.max(limit, 1), MAX_SCAN_LIMIT);
        LocalDateTime now = LocalDateTime.now();

        LambdaQueryWrapper<LocalMessagePO> wrapper = new LambdaQueryWrapper<LocalMessagePO>()
                .eq(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                .le(LocalMessagePO::getNextRetryTime, now)
                .orderByAsc(LocalMessagePO::getId);

        if (shardTotal > 1) {
            wrapper.apply("MOD(id, {0}) = {1}", shardTotal, shardIndex);
        }
        // actualLimit 为内部 clamp 后的安全值（1~100），不存在 SQL 注入风险
        wrapper.last("LIMIT " + actualLimit);
        return localMessageMapper.selectList(wrapper);
    }

    /**
     * 抢占消息处理权（防并发重复处理）
     *
     * <p>通过 CAS 更新 next_retry_time 为短暂未来时间，防止同一消息被并发执行器重复处理。
     *
     * @param id 主键 ID
     * @param expectedRetryCount 期望的当前重试次数
     * @return true-抢占成功；false-已被其他执行器抢占
     */
    public boolean claimForSend(Long id, Integer expectedRetryCount) {
        if (id == null) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        int affected = localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getId, id)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                        .eq(Objects.nonNull(expectedRetryCount), LocalMessagePO::getRetryCount, expectedRetryCount)
                        .le(LocalMessagePO::getNextRetryTime, now)
                        .set(LocalMessagePO::getNextRetryTime, now.plusSeconds(CLAIM_PROTECT_SECONDS))
                        .set(LocalMessagePO::getUpdateTime, now)
        );
        return affected > 0;
    }

    /**
     * 发送失败后回写重试信息
     *
     * @param messageId 消息 ID
     * @param nextRetryCount 新重试次数
     * @param nextRetryTime 下次重试时间
     */
    public void scheduleRetry(String messageId, int nextRetryCount, LocalDateTime nextRetryTime) {
        if (isBlank(messageId) || nextRetryTime == null) {
            throw new IllegalArgumentException("messageId / nextRetryTime 不能为空");
        }
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .set(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                        .set(LocalMessagePO::getRetryCount, nextRetryCount)
                        .set(LocalMessagePO::getNextRetryTime, nextRetryTime)
                        .set(LocalMessagePO::getUpdateTime, LocalDateTime.now())
        );
    }

    /**
     * 更新消息重试信息（Step 12 P0-6）
     *
     * @param messageId 消息 ID
     * @param retryCount 新重试次数
     * @param nextRetryTime 下次重试时间
     * @param errorCode 错误原因
     */
    public void updateRetryInfo(String messageId, int retryCount, LocalDateTime nextRetryTime, String errorCode) {
        if (isBlank(messageId)) {
            throw new IllegalArgumentException("messageId 不能为空");
        }
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .set(LocalMessagePO::getRetryCount, retryCount)
                        .set(LocalMessagePO::getNextRetryTime, nextRetryTime)
        );
    }

    /**
     * 按业务键列表查询本地消息（用于分录异步消息状态回显）
     */
    public List<LocalMessagePO> selectByBusinessKeys(List<String> businessKeys) {
        if (businessKeys == null || businessKeys.isEmpty()) {
            return Collections.emptyList();
        }
        return localMessageMapper.selectList(
                new LambdaQueryWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getBusinessKey, businessKeys)
                        .eq(LocalMessagePO::getIsDelete, 0));
    }

    /**
     * 批量作废本地消息（流水异常回滚使用，防止 MQ 重复消费入账）
     */
    public void markFailedByBusinessKeys(List<String> businessKeys, String reason) {
        if (businessKeys == null || businessKeys.isEmpty()) {
            return;
        }
        log.warn("[LOCAL-MSG] 批量作废本地消息: businessKeys={}, reason={}", businessKeys, reason);
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getBusinessKey, businessKeys)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.PENDING)
                        .set(LocalMessagePO::getStatus, MessageStatusEnum.FAILED)
                        .set(LocalMessagePO::getUpdateTime, LocalDateTime.now())
        );
    }

    /**
     * 分片查询失败死信消息（用于慢补偿/死信定时任务）
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>分片参数非法：返回空列表</li>
     * </ul>
     *
     * @param limit 扫描数量上限（最大 100）
     * @param shardIndex 分片序号（从 0 开始）
     * @param shardTotal 分片总数
     * @param maxDeadLetterRetry 最大死信重试次数限制
     * @param updatedBefore 更新时间上限（冷却时间防抖）
     * @param createdAfter 创建时间下限（避免无限期扫描远古死信）
     * @return 当前分片符合条件的失败消息列表
     */
    public List<LocalMessagePO> queryFailedByShard(int limit, int shardIndex, int shardTotal,
                                                   int maxDeadLetterRetry, LocalDateTime updatedBefore,
                                                   LocalDateTime createdAfter) {
        if (shardTotal <= 0 || shardIndex < 0 || shardIndex >= shardTotal) {
            return Collections.emptyList();
        }
        int actualLimit = Math.min(Math.max(limit, 1), MAX_SCAN_LIMIT);

        LambdaQueryWrapper<LocalMessagePO> wrapper = new LambdaQueryWrapper<LocalMessagePO>()
                .eq(LocalMessagePO::getStatus, MessageStatusEnum.FAILED)
                .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                .lt(maxDeadLetterRetry > 0, LocalMessagePO::getRetryCount, maxDeadLetterRetry)
                .le(Objects.nonNull(updatedBefore), LocalMessagePO::getUpdateTime, updatedBefore)
                .ge(Objects.nonNull(createdAfter), LocalMessagePO::getCreateTime, createdAfter)
                .orderByAsc(LocalMessagePO::getId);

        if (shardTotal > 1) {
            wrapper.apply("MOD(id, {0}) = {1}", shardTotal, shardIndex);
        }
        wrapper.last("LIMIT " + actualLimit);
        return localMessageMapper.selectList(wrapper);
    }

    /**
     * 列出余额不足且已到补偿时间的失败尝试。只查询，不改账。
     */
    public List<LocalMessagePO> selectCompensationCandidates(int limit) {
        int actualLimit = Math.min(Math.max(limit, 1), MAX_SCAN_LIMIT);
        return localMessageMapper.selectList(
                new LambdaQueryWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.FAILED)
                        .eq(LocalMessagePO::getConsumeErrorCode, "2001")
                        .le(LocalMessagePO::getNextCompensateTime, LocalDateTime.now())
                        .orderByAsc(LocalMessagePO::getId)
                        .last("LIMIT " + actualLimit)
        );
    }

    /**
     * 抢占死信消息处理权（防并发重复处理）
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>参数为空：返回 false</li>
     * </ul>
     *
     * @param id 主键 ID
     * @param expectedRetryCount 期望的重试次数
     * @param protectSeconds 抢占保护秒数
     * @return true-抢占成功；false-已被其他任务抢占
     */
    public boolean claimForDeadLetter(Long id, Integer expectedRetryCount, long protectSeconds) {
        if (id == null) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        int affected = localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getId, id)
                        .eq(LocalMessagePO::getStatus, MessageStatusEnum.FAILED)
                        .in(LocalMessagePO::getConsumeStatus, ConsumeStatusEnum.PENDING, ConsumeStatusEnum.UNKNOWN)
                        .eq(Objects.nonNull(expectedRetryCount), LocalMessagePO::getRetryCount, expectedRetryCount)
                        .and(condition -> condition.isNull(LocalMessagePO::getUpdateTime)
                                .or()
                                .le(LocalMessagePO::getUpdateTime, now))
                        .set(LocalMessagePO::getUpdateTime, now.plusSeconds(protectSeconds))
        );
        return affected > 0;
    }

    /**
     * 记录死信重试失败并更新重试次数
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>messageId 为空：抛出 IllegalArgumentException</li>
     * </ul>
     *
     * @param messageId 消息 ID
     * @param nextRetryCount 新重试次数
     * @param reason 失败原因
     */
    public void recordDeadLetterFailure(String messageId, int nextRetryCount, String reason) {
        if (isBlank(messageId)) {
            throw new IllegalArgumentException("messageId 不能为空");
        }
        log.warn("[LOCAL-MSG-DEADLETTER] 死信重试失败 messageId={} retryCount={} reason={}",
                messageId, nextRetryCount, reason);
        localMessageMapper.update(
                null,
                new LambdaUpdateWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
                        .set(LocalMessagePO::getRetryCount, nextRetryCount)
                        .set(LocalMessagePO::getUpdateTime, LocalDateTime.now())
        );
    }

    /**
     * 按消息 ID 查询单笔本地消息
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>messageId 为空：返回 null</li>
     * </ul>
     *
     * @param messageId 消息 ID
     * @return 本地消息实体
     */
    public LocalMessagePO selectByMessageId(String messageId) {
        if (isBlank(messageId)) {
            return null;
        }
        return localMessageMapper.selectOne(
                new LambdaQueryWrapper<LocalMessagePO>()
                        .eq(LocalMessagePO::getMessageId, messageId)
        );
    }

    /**
     * 批量查询本地消息
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>messageIds 为空：返回空列表</li>
     * </ul>
     *
     * @param messageIds 消息 ID 列表
     * @return 本地消息列表
     */
    public List<LocalMessagePO> selectByMessageIds(List<String> messageIds) {
        if (messageIds == null || messageIds.isEmpty()) {
            return Collections.emptyList();
        }
        return localMessageMapper.selectList(
                new LambdaQueryWrapper<LocalMessagePO>()
                        .in(LocalMessagePO::getMessageId, messageIds)
                        .orderByAsc(LocalMessagePO::getId)
        );
    }

    /**
     * 将失败消息重置为待发送（PENDING）
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>messageIds 为空：返回 0</li>
     * </ul>
     *
     * @param messageIds 待重置的消息 ID 列表
     * @return 实际重置成功的记录数
     */
    public int resetToPending(List<String> messageIds) {
        log.warn("[LOCAL-MSG] 拒绝直接重置为待发送: messageIds={}", messageIds);
        throw new ServiceException(ResultCode.PARAM_ERROR,
                "禁止把已终态本地消息直接改回待发送，请走受控补偿");
    }

    /**
     * 按时间范围将失败消息批量重置为待发送（PENDING）
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>无异常抛出，返回影响行数</li>
     * </ul>
     *
     * @param startTime 创建时间下限（可选）
     * @param endTime 创建时间上限（可选）
     * @return 实际重置成功的记录数
     */
    public int resetFailedByTimeRange(LocalDateTime startTime, LocalDateTime endTime) {
        log.warn("[LOCAL-MSG] 拒绝按时间范围重置: start={} end={}", startTime, endTime);
        throw new ServiceException(ResultCode.PARAM_ERROR,
                "禁止按时间范围把失败消息直接改回待发送，请走受控补偿");
    }

    /**
     * 本地消息分页条件查询
     *
     * <p>是否记账：否。
     * <p>异常处理：
     * <ul>
     *   <li>参数非法时内部进行安全默认值修正</li>
     * </ul>
     *
     * @param request 分页查询请求
     * @return 分页结果
     */
    public Page<LocalMessagePO> pageQuery(LocalMessagePageQueryRequest request) {
        int pageNo = (request != null && request.getPageNo() != null && request.getPageNo() > 0)
                ? request.getPageNo() : 1;
        int pageSize = (request != null && request.getPageSize() != null && request.getPageSize() > 0)
                ? Math.min(request.getPageSize(), 200) : 20;

        Page<LocalMessagePO> page = new Page<>(pageNo, pageSize);
        if (request == null) {
            return localMessageMapper.selectPage(page, new LambdaQueryWrapper<LocalMessagePO>().orderByDesc(LocalMessagePO::getId));
        }

        MessageStatusEnum statusEnum = resolveStatusEnum(request.getStatus());
        ConsumeStatusEnum consumeStatus = resolveConsumeStatus(request.getConsumeStatus());

        LambdaQueryWrapper<LocalMessagePO> wrapper = new LambdaQueryWrapper<LocalMessagePO>()
                .eq(Objects.nonNull(statusEnum), LocalMessagePO::getStatus, statusEnum)
                .eq(Objects.nonNull(consumeStatus), LocalMessagePO::getConsumeStatus, consumeStatus)
                .eq(StrUtil.isNotBlank(request.getBizType()), LocalMessagePO::getBizType, request.getBizType())
                .like(StrUtil.isNotBlank(request.getTopic()), LocalMessagePO::getTopic, request.getTopic())
                .eq(StrUtil.isNotBlank(request.getMessageId()), LocalMessagePO::getMessageId, request.getMessageId())
                .eq(StrUtil.isNotBlank(request.getBusinessKey()), LocalMessagePO::getBusinessKey, request.getBusinessKey())
                .ge(Objects.nonNull(request.getStartTime()), LocalMessagePO::getCreateTime, request.getStartTime())
                .le(Objects.nonNull(request.getEndTime()), LocalMessagePO::getCreateTime, request.getEndTime())
                .orderByDesc(LocalMessagePO::getId);

        return localMessageMapper.selectPage(page, wrapper);
    }

    /**
     * 解析状态枚举码
     */
    public MessageStatusEnum resolveStatusEnum(Integer code) {
        if (code == null) {
            return null;
        }
        for (MessageStatusEnum e : MessageStatusEnum.values()) {
            if (e.getCode().equals(code)) {
                return e;
            }
        }
        return null;
    }

    public ConsumeStatusEnum resolveConsumeStatus(Integer code) {
        if (code == null) {
            return null;
        }
        for (ConsumeStatusEnum status : ConsumeStatusEnum.values()) {
            if (status.getCode().equals(code)) {
                return status;
            }
        }
        return null;
    }

    private boolean isBlank(String str) {
        return str == null || str.trim().isEmpty();
    }
}
