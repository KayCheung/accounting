package com.kltb.accounting.core.domain.service;

import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.ConsumeStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.infrastructure.messaging.LocalMessageService;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherEntryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountDetailRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.shared.exception.ServiceException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 历史部分过账核对。dryRun 只出报告。执行入口不改余额、不改分录。
 */
@Service
@RequiredArgsConstructor
public class PostingRepairService {

    private final AccountingVoucherRepository accountingVoucherRepository;
    private final AccountDetailRepository accountDetailRepository;
    private final LocalMessageService localMessageService;

    public List<String> dryRun(String voucherNo) {
        List<String> findings = new ArrayList<>();
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
        if (voucher == null) {
            findings.add("凭证不存在: " + voucherNo);
            return findings;
        }
        if (voucher.getStatus() == VoucherStatusEnum.REVERSED) {
            findings.add("凭证已冲销: " + voucherNo);
        }
        List<AccountingVoucherPO> reversals = accountingVoucherRepository.selectReversalByOrig(voucherNo);
        if (reversals != null && !reversals.isEmpty()) {
            findings.add("存在反向凭证 " + reversals.size() + " 张: " + voucherNo);
        }
        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo);
        List<AccountDetailPO> details = accountDetailRepository.selectByVoucherNo(voucherNo);
        if (entries == null) {
            entries = List.of();
        }
        if (details == null) {
            details = List.of();
        }
        List<String> entryIds = new ArrayList<>();
        for (AccountingVoucherEntryPO entry : entries) {
            boolean hasDetail = details.stream().anyMatch(detail -> entry.getEntryId().equals(detail.getEntryId()));
            if (entry.getStatus() == VoucherEntryStatusEnum.POSTED && !hasDetail) {
                findings.add("分录已过账但缺少账户明细: " + entry.getEntryId());
            }
            if (entry.getStatus() != VoucherEntryStatusEnum.POSTED && hasDetail) {
                findings.add("分录未过账但已有账户明细: " + entry.getEntryId());
            }
            if (entry.getEntryId() != null) {
                entryIds.add(entry.getEntryId());
            }
        }
        if (!entryIds.isEmpty()) {
            List<LocalMessagePO> messages = localMessageService.selectByBusinessKeys(entryIds);
            if (messages != null) {
                long active = messages.stream().filter(message ->
                        message.getConsumeStatus() == null
                                || message.getConsumeStatus() == ConsumeStatusEnum.PENDING
                                || message.getConsumeStatus() == ConsumeStatusEnum.UNKNOWN).count();
                if (active > 0) {
                    findings.add("存在未终态异步消息 " + active + " 条: " + voucherNo);
                }
            }
        }
        if (findings.isEmpty()) {
            findings.add("未发现部分过账不一致: " + voucherNo);
        }
        return findings;
    }

    public void execute(String voucherNo, boolean confirmed) {
        if (!confirmed) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "历史修复未确认，拒绝执行: " + voucherNo);
        }
        throw new ServiceException(ResultCode.PARAM_ERROR,
                "历史部分过账修复未开放，不入账、不冲账。请先查看 dryRun 报告: " + voucherNo);
    }
}
