package com.kltb.accounting.core.infrastructure.persistence.repository;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.BufferStatusEnum;
import com.kltb.accounting.core.infrastructure.persistence.entity.BufferPostingDetailPO;
import com.kltb.accounting.core.infrastructure.persistence.mapper.BufferPostingDetailMapper;
import com.kltb.accounting.core.shared.exception.AccountException;
import com.kltb.accounting.core.shared.util.DateTimeUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 缓冲记账明细持久化仓储
 */
@Repository
@RequiredArgsConstructor
public class BufferPostingDetailRepository {

    private final BufferPostingDetailMapper bufferPostingDetailMapper;

    /**
     * 按 accountNo 查询待入账缓冲金额汇总
     */
    public BigDecimal sumPendingAmountByAccountNo(String accountNo) {
        BigDecimal result = bufferPostingDetailMapper.sumPendingAmountByAccountNo(accountNo);
        return result != null ? result : BigDecimal.ZERO;
    }

    /**
     * 批量查询待入账缓冲明细
     */
    public List<BufferPostingDetailPO> selectPendingByCondition(
            LocalDate accountingDate, Integer bufferMode, Integer status, int limit) {
        return bufferPostingDetailMapper.selectPendingByCondition(
                accountingDate, bufferMode, status, limit);
    }

    /**
     * 按账户汇总缓冲金额（GROUP BY）
     */
    public List<Map<String, Object>> sumByAccountNo(LocalDate accountingDate, Integer status) {
        return bufferPostingDetailMapper.sumByAccountNo(accountingDate, status);
    }

    /**
     * 查询某账户某会计日期最后一条缓冲明细
     */
    public BufferPostingDetailPO selectLastDetailByAccountAndDate(String accountNo, LocalDate accountingDate) {
        return bufferPostingDetailMapper.selectLastDetailByAccountAndDate(accountNo, accountingDate);
    }

    /**
     * 查询某会计日期已成功入账的缓冲明细（Running Balance 校验用）
     */
    public List<BufferPostingDetailPO> selectSuccessByDate(LocalDate accountingDate, int limit) {
        return bufferPostingDetailMapper.selectPendingByCondition(
                accountingDate, null, BufferStatusEnum.SUCCESS.getCode(), limit);
    }

    /**
     * 按分片值范围查询缓冲明细
     */
    public List<BufferPostingDetailPO> selectByShardingRange(
            Long shardingStart, Long shardingEnd, LocalDate accountingDate, Integer status, int limit) {
        return bufferPostingDetailMapper.selectByShardingRange(
                shardingStart, shardingEnd, accountingDate, status, limit);
    }

    /**
     * 按 ID 查询
     */
    public BufferPostingDetailPO selectById(Long id) {
        return bufferPostingDetailMapper.selectById(id);
    }

    /**
     * 更新为处理中
     */
    public void updateToProcessing(Long id) {
        BufferPostingDetailPO current = requireUpdatable(id);
        current.setStatus(BufferStatusEnum.PROCESSING);
        current.setStartTime(LocalDateTime.now());
        updateWithVersion(current, "缓冲明细更新为处理中冲突: id=" + id);
    }

    /**
     * 更新为成功（支持首次执行记录 startTime）
     */
    public void updateToSuccess(Long id, LocalDateTime completeTime, LocalDateTime startTime) {
        BufferPostingDetailPO current = requireUpdatable(id);
        current.setStatus(BufferStatusEnum.SUCCESS);
        current.setCompleteTime(completeTime);
        if (startTime != null) {
            current.setStartTime(startTime);
        }
        updateWithVersion(current, "缓冲明细更新为成功冲突: id=" + id);
    }

    /**
     * 更新为失败（支持指定重试次数与首次执行 startTime）
     */
    public void updateToFailed(Long id, String failReason, Integer retryCount, LocalDateTime startTime) {
        BufferPostingDetailPO current = requireUpdatable(id);
        if (current.getStatus() == BufferStatusEnum.SUCCESS) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED,
                    "缓冲明细已成功，禁止改失败: id=" + id);
        }
        current.setStatus(BufferStatusEnum.FAILED);
        current.setFailReason(failReason);
        current.setCompleteTime(LocalDateTime.now());
        if (retryCount != null) {
            current.setRetryCount(retryCount);
        }
        if (startTime != null) {
            current.setStartTime(startTime);
        }
        updateWithVersion(current, "缓冲明细更新为失败冲突: id=" + id);
    }

    /**
     * 增加重试次数（支持首次执行记录 startTime）
     */
    public void incrementRetryCount(Long id, String failReason, LocalDateTime startTime) {
        BufferPostingDetailPO po = bufferPostingDetailMapper.selectById(id);
        if (po != null) {
            po.setRetryCount((po.getRetryCount() != null ? po.getRetryCount() : 0) + 1);
            po.setFailReason(failReason);
            po.setCompleteTime(LocalDateTime.now());
            if (startTime != null) {
                po.setStartTime(startTime);
            } else if (DateTimeUtil.isDefaultTime(po.getStartTime())) {
                po.setStartTime(LocalDateTime.now());
            }
            bufferPostingDetailMapper.updateById(po);
        }
    }

    /**
     * 按会计日期和状态统计缓冲明细数量（Step 17 P0-1）
     */
    public int countByAccountingDateAndStatus(LocalDate accountingDate, Integer status) {
        return bufferPostingDetailMapper.countByAccountingDateAndStatus(accountingDate, status);
    }

    /**
     * 插入缓冲明细
     */
     public void insert(BufferPostingDetailPO po) {
         bufferPostingDetailMapper.insert(po);
     }

    /**
     * 按系统跟踪号查询缓冲记账明细列表
     */
    public List<BufferPostingDetailPO> selectByTraceNo(String traceNo) {
        if (StrUtil.isBlank(traceNo)) {
            return Collections.emptyList();
        }
        return bufferPostingDetailMapper.selectList(
                new LambdaQueryWrapper<BufferPostingDetailPO>()
                        .eq(BufferPostingDetailPO::getTraceNo, traceNo)
                        .eq(BufferPostingDetailPO::getIsDelete, 0));
    }

    /**
     * 按凭证号查询缓冲记账明细列表
     */
    public List<BufferPostingDetailPO> selectByVoucherNo(String voucherNo) {
        if (StrUtil.isBlank(voucherNo)) {
            return Collections.emptyList();
        }
        return bufferPostingDetailMapper.selectList(
                new LambdaQueryWrapper<BufferPostingDetailPO>()
                        .eq(BufferPostingDetailPO::getVoucherNo, voucherNo)
                        .eq(BufferPostingDetailPO::getIsDelete, 0));
    }

    /**
     * 批量作废缓冲记账明细（流水异常回滚使用，防止 Job 继续批处理入账）
     */
    public void markFailedByTraceNo(String traceNo, String reason) {
        if (StrUtil.isBlank(traceNo)) {
            return;
        }
        List<BufferPostingDetailPO> list = selectByTraceNo(traceNo);
        for (BufferPostingDetailPO detail : list) {
            if (detail.getStatus() == BufferStatusEnum.PENDING || detail.getStatus() == BufferStatusEnum.PROCESSING) {
                updateToFailed(detail.getId(), reason, null, null);
            }
        }
    }

    /**
     * 分页多条件查询缓冲记账明细
     */
    public IPage<BufferPostingDetailPO> selectPageByCondition(
            LocalDate accountingDate, String accountNo, String voucherNo,
            Integer bufferMode, Integer status, LocalDate startDate, LocalDate endDate,
            long pageNo, long pageSize) {
        return bufferPostingDetailMapper.selectPageByCondition(
                accountingDate, accountNo, voucherNo, bufferMode, status, startDate, endDate, pageNo, pageSize);
    }

    /**
     * 按账户及条件查询明细（支持多状态，如 PENDING 与 FAILED）
     */
    public List<BufferPostingDetailPO> selectByAccountAndConditions(
            LocalDate accountingDate, String accountNo, Integer bufferMode,
            List<Integer> statuses, int limit) {
        return bufferPostingDetailMapper.selectByAccountAndConditions(
                accountingDate, accountNo, bufferMode, statuses, limit);
    }

    /**
     * 查询指定日期和模式下失败的明细（用于自动补偿）
     */
    public List<BufferPostingDetailPO> selectFailedByCondition(
            LocalDate accountingDate, Integer bufferMode, int limit) {
        return bufferPostingDetailMapper.selectPendingByCondition(
                accountingDate, bufferMode, BufferStatusEnum.FAILED.getCode(), limit);
    }

    /**
     * 重置明细状态为待处理并清空重试计数（用于人工重试或自动补偿）
     */
    public void resetForRetry(Long id) {
        BufferPostingDetailPO current = requireUpdatable(id);
        if (current.getStatus() == BufferStatusEnum.SUCCESS) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED,
                    "缓冲明细已成功，禁止重置重试: id=" + id);
        }
        current.setStatus(BufferStatusEnum.PENDING);
        current.setRetryCount(0);
        current.setFailReason("");
        updateWithVersion(current, "缓冲明细重置冲突: id=" + id);
    }

    private BufferPostingDetailPO requireUpdatable(Long id) {
        BufferPostingDetailPO current = selectById(id);
        if (current == null) {
            throw new AccountException(ResultCode.DATA_NOT_FOUND, "缓冲明细不存在: id=" + id);
        }
        return current;
    }

    private void updateWithVersion(BufferPostingDetailPO current, String conflictMessage) {
        int affected = bufferPostingDetailMapper.updateById(current);
        if (affected == 0) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED, conflictMessage);
        }
    }
}
