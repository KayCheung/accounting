package com.kltb.accounting.core.infrastructure.persistence.repository;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherAttachmentPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherAuxiliaryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherEntryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountingVoucherAttachmentMapper;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountingVoucherAuxiliaryMapper;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountingVoucherEntryMapper;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountingVoucherMapper;
import com.kltb.accounting.core.shared.exception.AccountException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 记账凭证持久化仓储
 */
@Repository
@RequiredArgsConstructor
public class AccountingVoucherRepository {

    private final AccountingVoucherMapper voucherMapper;
    private final AccountingVoucherEntryMapper entryMapper;
    private final AccountingVoucherAuxiliaryMapper auxiliaryMapper;
    private final AccountingVoucherAttachmentMapper attachmentMapper;

    /**
     * 按凭证号查询凭证
     *
     * @param voucherNo 凭证号
     * @return 凭证PO，不存在时返回null
     */
    public AccountingVoucherPO selectByVoucherNo(String voucherNo) {
        return voucherMapper.selectWithEntries(voucherNo);
    }

    /**
     * 按系统跟踪号查询凭证列表
     *
     * @param traceNo 系统跟踪号
     * @return 凭证列表，无数据时返回空列表
     */
    public List<AccountingVoucherPO> selectByTraceNo(String traceNo) {
        List<AccountingVoucherPO> result = voucherMapper.selectByTraceNo(traceNo);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按系统跟踪号列表批量查询凭证列表
     *
     * @param traceNos 系统跟踪号列表
     * @return 凭证列表，无数据时返回空列表
     */
    public List<AccountingVoucherPO> selectByTraceNos(List<String> traceNos) {
        if (traceNos == null || traceNos.isEmpty()) {
            return Collections.emptyList();
        }
        List<AccountingVoucherPO> result = voucherMapper.selectByTraceNos(traceNos);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按全局事务号查询凭证列表
     *
     * @param txnNo 全局事务号
     * @return 凭证列表，无数据时返回空列表
     */
    public List<AccountingVoucherPO> selectByTxnNo(String txnNo) {
        if (StrUtil.isBlank(txnNo)) {
            return Collections.emptyList();
        }
        List<AccountingVoucherPO> result = voucherMapper.selectByTxnNo(txnNo);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按原凭证号查询红冲凭证
     *
     * @param origVoucherNo 原凭证号
     * @return 红冲凭证列表，无数据时返回空列表
     */
    public List<AccountingVoucherPO> selectReversalByOrig(String origVoucherNo) {
        List<AccountingVoucherPO> result = voucherMapper.selectReversalByOrig(origVoucherNo);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 插入凭证
     */
    public void insert(AccountingVoucherPO voucher) {
        if (voucher == null) {
            throw new AccountException(ResultCode.PARAM_ERROR, "待插入凭证对象不能为空");
        }
        int affected = voucherMapper.insert(voucher);
        if (affected == 0) {
            throw new AccountException(ResultCode.SYSTEM_ERROR,
                    "凭证插入失败: voucherNo=" + voucher.getVoucherNo());
        }
    }

    /**
     * 更新凭证（带乐观锁）
     */
    public boolean updateById(AccountingVoucherPO voucher) {
        if (voucher == null) {
            throw new AccountException(ResultCode.PARAM_ERROR, "待更新凭证对象不能为空");
        }
        int affected = voucherMapper.updateById(voucher);
        if (affected == 0) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED,
                    "凭证更新失败(乐观锁版本冲突或记录不存在): voucherNo=" + voucher.getVoucherNo());
        }
        return true;
    }

    /**
     * 按凭证号查询分录列表
     *
     * @param voucherNo 凭证号
     * @return 分录列表，无数据时返回空列表
     */
    public List<AccountingVoucherEntryPO> selectEntriesByVoucherNo(String voucherNo) {
        List<AccountingVoucherEntryPO> result = entryMapper.selectByVoucherNo(voucherNo);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 查询待过账的分录
     *
     * @param voucherNo 凭证号
     * @return 待过账分录列表，无数据时返回空列表
     */
    public List<AccountingVoucherEntryPO> selectPendingPosting(String voucherNo) {
        List<AccountingVoucherEntryPO> result = entryMapper.selectPendingPosting(voucherNo);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按凭证号和状态查询分录
     */
    public List<AccountingVoucherEntryPO> selectEntriesByVoucherNoWithStatus(String voucherNo, Integer status) {
        List<AccountingVoucherEntryPO> result = entryMapper.selectByVoucherNoWithStatus(voucherNo, status);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按凭证号和分录ID查询单条分录
     */
    public AccountingVoucherEntryPO selectEntryByVoucherNoAndEntryId(String voucherNo, String entryId) {
        return entryMapper.selectByVoucherNoAndEntryId(voucherNo, entryId);
    }

    /**
     * 插入分录
     */
    public void insertEntry(AccountingVoucherEntryPO entry) {
        if (entry == null) {
            throw new AccountException(ResultCode.PARAM_ERROR, "待插入分录对象不能为空");
        }
        int affected = entryMapper.insert(entry);
        if (affected == 0) {
            throw new AccountException(ResultCode.SYSTEM_ERROR,
                    "凭证分录插入失败: entryId=" + entry.getEntryId());
        }
    }

    /**
     * 更新分录（带乐观锁）
     */
    public boolean updateEntryById(AccountingVoucherEntryPO entry) {
        if (entry == null) {
            throw new AccountException(ResultCode.PARAM_ERROR, "待更新分录对象不能为空");
        }
        int affected;
        if (entry.getId() != null) {
            affected = entryMapper.updateById(entry);
        } else if (StrUtil.isNotBlank(entry.getEntryId())) {
            affected = entryMapper.update(entry, new LambdaQueryWrapper<AccountingVoucherEntryPO>()
                    .eq(AccountingVoucherEntryPO::getEntryId, entry.getEntryId()));
        } else {
            affected = 0;
        }
        if (affected == 0) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED,
                    "凭证分录更新失败(乐观锁版本冲突或记录不存在): entryId=" + entry.getEntryId());
        }
        return true;
    }

    /**
     * 仅当分录还未过账时，把它更新为已过账。
     */
    public void markEntryPosted(AccountingVoucherEntryPO entry) {
        if (entry == null || StrUtil.isBlank(entry.getEntryId())) {
            throw new AccountException(ResultCode.PARAM_ERROR, "待过账分录号不能为空");
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        int affected = entryMapper.update(
                null,
                new LambdaUpdateWrapper<AccountingVoucherEntryPO>()
                        .eq(AccountingVoucherEntryPO::getEntryId, entry.getEntryId())
                        .and(condition -> condition.isNull(AccountingVoucherEntryPO::getStatus)
                                .or()
                                .in(AccountingVoucherEntryPO::getStatus,
                                        com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.PENDING,
                                        com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.FAILED))
                        .set(AccountingVoucherEntryPO::getStatus,
                                com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.POSTED)
                        .set(AccountingVoucherEntryPO::getBalanceUpdateTime, now)
                        .setSql("version = version + 1")
        );
        if (affected == 0) {
            throw new AccountException(ResultCode.OPTIMISTIC_LOCK_FAILED,
                    "分录状态已变化，拒绝重复过账: entryId=" + entry.getEntryId());
        }
        entry.setStatus(com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.POSTED);
        entry.setBalanceUpdateTime(now);
    }

    /**
     * 按分录ID查询辅助核算项
     *
     * @param entryId 分录流水号
     * @return 辅助核算项列表，无数据时返回空列表
     */
    public List<AccountingVoucherAuxiliaryPO> selectAuxiliaryByEntryId(String entryId) {
        List<AccountingVoucherAuxiliaryPO> result = auxiliaryMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AccountingVoucherAuxiliaryPO>()
                        .eq(AccountingVoucherAuxiliaryPO::getEntryId, entryId)
                        .eq(AccountingVoucherAuxiliaryPO::getIsDelete, 0));
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 批量查询多个分录的辅助核算项（红冲用，避免 N+1 查询）
     *
     * @param entryIds 分录ID列表
     * @return 辅助核算项列表，无数据时返回空列表
     */
    public List<AccountingVoucherAuxiliaryPO> selectAuxiliaryByEntryIds(List<String> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<AccountingVoucherAuxiliaryPO> result = auxiliaryMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AccountingVoucherAuxiliaryPO>()
                        .in(AccountingVoucherAuxiliaryPO::getEntryId, entryIds)
                        .eq(AccountingVoucherAuxiliaryPO::getIsDelete, 0));
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 插入辅助核算项
     */
    public void insertAuxiliary(AccountingVoucherAuxiliaryPO auxiliary) {
        auxiliaryMapper.insert(auxiliary);
    }

    /**
     * 按凭证号查询附件列表
     *
     * @param voucherNo 凭证号
     * @return 附件列表，无数据时返回空列表
     */
    public List<AccountingVoucherAttachmentPO> selectAttachmentsByVoucherNo(String voucherNo) {
        List<AccountingVoucherAttachmentPO> result = attachmentMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AccountingVoucherAttachmentPO>()
                        .eq(AccountingVoucherAttachmentPO::getVoucherNo, voucherNo)
                        .eq(AccountingVoucherAttachmentPO::getIsDelete, 0));
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 插入附件
     */
    public void insertAttachment(AccountingVoucherAttachmentPO attachment) {
        attachmentMapper.insert(attachment);
    }

    /**
     * 按业务键统计凭证数量（规则停用校验用）
     *
     * @param businessCode 业务线编码
     * @param tradingCode 交易编码
     * @param payChannel 支付渠道
     * @return 关联凭证数
     */
    public long countByBusinessKey(String businessCode, String tradingCode, String payChannel) {
        return voucherMapper.countByBusinessKey(businessCode, tradingCode, payChannel);
    }

    /**
     * 回填事务编号到凭证
     */
    public int updateTxnNoByVoucherNo(String voucherNo, String txnNo) {
        return voucherMapper.updateTxnNoByVoucherNo(voucherNo, txnNo);
    }

    /**
     * 仅当凭证仍为未过账或过账失败时，抢占为过账中。
     *
     * @return 受影响行数，0 表示状态已变化
     */
    public int claimForPosting(String voucherNo) {
        if (StrUtil.isBlank(voucherNo)) {
            return 0;
        }
        return voucherMapper.update(null, new LambdaUpdateWrapper<AccountingVoucherPO>()
                .eq(AccountingVoucherPO::getVoucherNo, voucherNo)
                .eq(AccountingVoucherPO::getIsDelete, 0)
                .in(AccountingVoucherPO::getStatus, VoucherStatusEnum.PENDING, VoucherStatusEnum.FAILED)
                .set(AccountingVoucherPO::getStatus, VoucherStatusEnum.POSTING)
                .setSql("version = version + 1"));
    }

    /**
     * 按凭证号更新凭证状态
     */
    public int updateStatusByVoucherNo(String voucherNo, Integer status) {
        int affected = voucherMapper.updateStatusByVoucherNo(voucherNo, status, LocalDateTime.now());
        if (affected == 0) {
            throw new AccountException(ResultCode.DATA_NOT_FOUND,
                    "凭证状态更新失败(记录不存在或已删除): voucherNo=" + voucherNo);
        }
        return affected;
    }

    /**
     * 查询超时处于过账中的凭证（定时巡检自愈用）
     */
    public List<AccountingVoucherPO> selectTimeoutPostingVouchers(LocalDateTime beforeTime, int limit) {
        List<AccountingVoucherPO> result = voucherMapper.selectTimeoutPostingVouchers(beforeTime, limit);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按凭证号查询凭证（不带分录）
     */
    public AccountingVoucherPO selectByVoucherNoSimple(String voucherNo) {
        return voucherMapper.selectByVoucherNo(voucherNo);
    }

    /**
     * 按会计日期和状态统计凭证数量（Step 17 P0-7）
     */
    public int countByAccountingDateAndStatus(LocalDate accountingDate, Integer status) {
        LambdaQueryWrapper<AccountingVoucherPO> wrapper = new LambdaQueryWrapper<AccountingVoucherPO>()
                .eq(AccountingVoucherPO::getAccountingDate, accountingDate)
                .eq(AccountingVoucherPO::getIsDelete, 0);
        if (status != null) {
            wrapper.eq(AccountingVoucherPO::getStatus, status);
        }
        return voucherMapper.selectCount(wrapper).intValue();
    }

    /**
     * 按凭证状态和会计日期范围查询凭证（Step 12 P0-2）
     */
    public List<AccountingVoucherPO> selectByStatusAndDateRange(
        Integer status, LocalDate startDate, LocalDate endDate,
        String businessCode, int limit) {
        return selectByStatusAndDateRange(status, startDate, endDate, businessCode, null, limit);
    }

    /**
     * 按状态、日期和入账类型查询。postingType 为空时不按入账类型过滤。
     */
    public List<AccountingVoucherPO> selectByStatusAndDateRange(
        Integer status, LocalDate startDate, LocalDate endDate,
        String businessCode, Integer postingType, int limit) {
        List<AccountingVoucherPO> result = voucherMapper.selectByStatusAndDateRange(
            status, startDate, endDate, businessCode, postingType, limit);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按凭证状态分组统计（Step 12 P0-2）
     */
    public List<Map<String, Object>> countByStatusGroup(
        LocalDate startDate, LocalDate endDate, String businessCode) {
        List<Map<String, Object>> result = voucherMapper.countByStatusGroup(
            startDate, endDate, businessCode);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 批量插入分录（红冲用）
     */
    public void batchInsertEntries(List<AccountingVoucherEntryPO> entries) {
        if (entries != null && !entries.isEmpty()) {
            entryMapper.batchInsert(entries);
        }
    }

    /**
     * 批量插入辅助核算项（红冲用）
     */
    public void batchInsertAuxiliaries(List<AccountingVoucherAuxiliaryPO> auxiliaries) {
        if (auxiliaries != null && !auxiliaries.isEmpty()) {
            auxiliaryMapper.batchInsert(auxiliaries);
        }
    }

    /**
     * 更新凭证状态 + 记账人（红冲完成后标记原凭证）
     */
    public int updateStatusAndBookkeeper(String voucherNo,
                                         com.kltb.accounting.core.domain.enums.VoucherStatusEnum status,
                                         String bookkeeperName) {
        return voucherMapper.updateStatusAndBookkeeper(voucherNo, status, bookkeeperName);
    }

    /**
     * 凭证综合分页查询
     */
    public IPage<AccountingVoucherPO> selectPage(IPage<AccountingVoucherPO> page, LambdaQueryWrapper<AccountingVoucherPO> wrapper) {
        return voucherMapper.selectPage(page, wrapper);
    }

    /**
     * 批量查询多个凭证的分录列表（按凭证号列表预取，避免 N+1 问题）
     */
    public List<AccountingVoucherEntryPO> selectEntriesByVoucherNos(List<String> voucherNos) {
        if (voucherNos == null || voucherNos.isEmpty()) {
            return Collections.emptyList();
        }
        return entryMapper.selectList(new LambdaQueryWrapper<AccountingVoucherEntryPO>()
                .in(AccountingVoucherEntryPO::getVoucherNo, voucherNos)
                .eq(AccountingVoucherEntryPO::getIsDelete, 0)
                .orderByAsc(AccountingVoucherEntryPO::getRowNum));
    }

    /**
     * 按凭证号查询所有辅助核算项
     */
    public List<AccountingVoucherAuxiliaryPO> selectAuxiliaryByVoucherNo(String voucherNo) {
        if (voucherNo == null || voucherNo.isBlank()) {
            return Collections.emptyList();
        }
        return auxiliaryMapper.selectList(new LambdaQueryWrapper<AccountingVoucherAuxiliaryPO>()
                .eq(AccountingVoucherAuxiliaryPO::getVoucherNo, voucherNo)
                .eq(AccountingVoucherAuxiliaryPO::getIsDelete, 0));
    }

    /**
     * 按科目编码、可选账户号与会计日期范围查询已过账分录列表（明细账用）
     */
    public List<AccountingVoucherEntryPO> selectEntriesBySubjectAndDateRange(String subjectCode, String accountNo,
                                                                             LocalDate startDate, LocalDate endDate) {
        LambdaQueryWrapper<AccountingVoucherEntryPO> wrapper = new LambdaQueryWrapper<AccountingVoucherEntryPO>()
                .eq(AccountingVoucherEntryPO::getSubjectCode, subjectCode)
                .eq(accountNo != null && !accountNo.isBlank(), AccountingVoucherEntryPO::getAccountNo, accountNo)
                .ge(startDate != null, AccountingVoucherEntryPO::getAccountingDate, startDate)
                .le(endDate != null, AccountingVoucherEntryPO::getAccountingDate, endDate)
                .eq(AccountingVoucherEntryPO::getStatus, 2) // 2-已过账
                .eq(AccountingVoucherEntryPO::getIsDelete, 0)
                .orderByAsc(AccountingVoucherEntryPO::getAccountingDate)
                .orderByAsc(AccountingVoucherEntryPO::getVoucherNo)
                .orderByAsc(AccountingVoucherEntryPO::getRowNum);
        List<AccountingVoucherEntryPO> result = entryMapper.selectList(wrapper);
        return result != null ? result : Collections.emptyList();
    }

    /**
     * 按凭证号集合逻辑删除辅助核算项（流水回滚/凭证作废场景）
     */
    public int deleteAuxiliaryByVoucherNos(Collection<String> voucherNos) {
        if (voucherNos == null || voucherNos.isEmpty()) {
            return 0;
        }
        AccountingVoucherAuxiliaryPO updatePO = new AccountingVoucherAuxiliaryPO();
        updatePO.setIsDelete(1L);
        return auxiliaryMapper.update(updatePO, new LambdaUpdateWrapper<AccountingVoucherAuxiliaryPO>()
                .in(AccountingVoucherAuxiliaryPO::getVoucherNo, voucherNos)
                .eq(AccountingVoucherAuxiliaryPO::getIsDelete, 0));
    }

    /**
     * 按分录ID集合逻辑删除辅助核算项（流水回滚/凭证作废场景）
     */
    public int deleteAuxiliaryByEntryIds(Collection<String> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return 0;
        }
        AccountingVoucherAuxiliaryPO updatePO = new AccountingVoucherAuxiliaryPO();
        updatePO.setIsDelete(1L);
        return auxiliaryMapper.update(updatePO, new LambdaUpdateWrapper<AccountingVoucherAuxiliaryPO>()
                .in(AccountingVoucherAuxiliaryPO::getEntryId, entryIds)
                .eq(AccountingVoucherAuxiliaryPO::getIsDelete, 0));
    }
}
