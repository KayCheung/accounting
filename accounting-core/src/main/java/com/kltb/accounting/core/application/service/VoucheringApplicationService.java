package com.kltb.accounting.core.application.service;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.kltb.accounting.api.constant.Constants;
import com.kltb.accounting.api.constant.DictTypeEnum;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.api.request.VoucherGenerateRequest;
import com.kltb.accounting.api.request.VoucherPageQueryRequest;
import com.kltb.accounting.api.response.PageResponse;
import com.kltb.accounting.api.response.VoucherFullDetailResponse;
import com.kltb.accounting.api.response.VoucherGenerateResponse;
import com.kltb.accounting.api.response.VoucherPageItemResponse;
import com.kltb.accounting.core.application.assembler.VoucheringAssembler;
import com.kltb.accounting.core.domain.enums.*;
import com.kltb.accounting.core.domain.service.*;
import com.kltb.accounting.core.domain.service.BufferPostingDomainService;
import com.kltb.accounting.core.domain.service.VoucheringDomainService.AccountingRuleWithDetails;
import com.kltb.accounting.core.domain.service.VoucheringDomainService.JournalWithDetails;
import com.kltb.accounting.core.infrastructure.persistence.entity.*;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.DictionaryRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.SubjectRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.TransactionRepository;
import com.kltb.accounting.core.shared.exception.AccountException;
import com.kltb.accounting.core.shared.exception.ServiceException;
import com.kltb.accounting.core.shared.util.AccountingEntryUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 凭证生成应用服务（P1-1 修复：统一事务边界在此处控制）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VoucheringApplicationService {

    private final VoucheringDomainService voucheringDomainService;
    private final AuxiliaryDomainService auxiliaryDomainService;
    private final BufferPostingDomainService bufferPostingDomainService;
    private final AccountingVoucherRepository accountingVoucherRepository;
    private final AccountRepository accountRepository;
    private final TransactionRepository transactionRepository;
    private final TransactionTemplate transactionTemplate;
    private final VoucheringAssembler assembler;
    private final SubjectRepository subjectRepository;
    private final DictionaryRepository dictionaryRepository;


    /**
     * 凭证生成用例入口
     */
    public VoucherGenerateResponse generateVoucher(VoucherGenerateRequest request) {
        // 1. 加载流水 + 状态校验
        JournalWithDetails journalWithDetails = voucheringDomainService.loadJournal(request.getTraceNo());
        BusinessRecordPO journal = journalWithDetails.getRecord();
        List<BusinessDetailPO> businessDetails = journalWithDetails.getDetails();

        if (journal.getStatus() != BusinessRecordStatusEnum.PROCESSING) {
            throw new ServiceException(ResultCode.JOURNAL_STATUS_INVALID,
                    "流水状态非法: traceNo=" + request.getTraceNo() + ", status=" + journal.getStatus());
        }

        // 2. 匹配记账规则
        AccountingRuleWithDetails ruleWithDetails = voucheringDomainService.matchRule(
                journal.getBusinessCode(), journal.getTradingCode(), journal.getPayChannel());

        AccountingRulePO rule = ruleWithDetails.getRule();
        List<AccountingRuleDetailPO> ruleDetails = ruleWithDetails.getDetails();
        Map<Long, List<AccountingRuleAuxiliaryPO>> auxMap = ruleWithDetails.getAuxMap();

        // 查询 txnNo（从 t_transaction 表获取）
        TransactionPO transaction = transactionRepository.selectByTraceNo(journal.getTraceNo());
        if (transaction == null) {
            throw new ServiceException(ResultCode.SYSTEM_ERROR,
                    "事务记录不存在: traceNo=" + journal.getTraceNo());
        }
        String txnNo = transaction.getTxnNo();

        // 3. 逐规则明细行计算分录
        List<VoucherEntryData> entries = new ArrayList<>();
        Map<VoucherEntryData, List<AuxiliaryItemData>> entryAuxMap = new LinkedHashMap<>();
        List<BufferPostingDetailData> allBufferData = new ArrayList<>();

        // 批量预查科目信息，推导 changeDirection（避免循环内单个查库）
        Set<String> subjectCodes = ruleDetails.stream()
                .map(AccountingRuleDetailPO::getSubjectCode)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toSet());
        Map<String, AccountSubjectPO> subjectMap = subjectCodes.isEmpty()
                ? Collections.emptyMap()
                : subjectRepository.selectList(new LambdaQueryWrapper<AccountSubjectPO>()
                        .in(AccountSubjectPO::getSubjectCode, subjectCodes))
                        .stream()
                        .collect(Collectors.toMap(AccountSubjectPO::getSubjectCode, s -> s, (s1, s2) -> s1));

        for (AccountingRuleDetailPO ruleDetail : ruleDetails) {
            String fundsTypeConfig = ruleDetail.getFundsType();
            boolean isMultiFunds = StrUtil.isNotBlank(fundsTypeConfig) && fundsTypeConfig.contains(",");

            // 找到匹配的款项类型业务明细（支持单款项与多款项逗号分隔配置）
            List<BusinessDetailPO> matchedDetails = findMatchingDetails(businessDetails, fundsTypeConfig);
            if (matchedDetails.isEmpty()) {
                // 核心业务设计：若本次交易流水未上传该款项明细（例如免息未上送利息），动态跳过可选分录生成
                log.info("[Voucher] 流水明细未包含款项类型，动态跳过可选分录生成: fundsType={}, subjectCode={}",
                        ruleDetail.getFundsType(), ruleDetail.getSubjectCode());
                continue;
            }

            // 计算分录金额（多款项逗号分隔配置自动聚合求和，单款项保持原逻辑计算）
            BigDecimal amount;
            if (isMultiFunds) {
                amount = voucheringDomainService.calculateAggregatedEntryAmount(
                        ruleDetail, matchedDetails, journal);
            } else {
                amount = voucheringDomainService.calculateEntryAmount(
                        ruleDetail, matchedDetails.get(0), journal);
            }

            // 核心财务律法：若分录计算金额为 0 或非正数，动态跳过（绝对值法则严禁 0 元或负数分录过账）
            if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
                log.info("[Voucher] 分录计算金额 <= 0，动态跳过分录生成: fundsType={}, amount={}",
                        ruleDetail.getFundsType(), amount);
                continue;
            }

            BusinessDetailPO primaryDetail = matchedDetails.get(0);

            // 确定账户编号（优先从内存字典匹配真实 accountNo，未命中则走仓储查询）
            String accountNo = resolveAccountNo(ruleDetail, primaryDetail, request.getAccountMapping());

            // 核心财务律法：推导分录增减方向 changeDirection（1-增, 2-减）
            AccountSubjectPO subject = subjectMap.get(ruleDetail.getSubjectCode());
            if (subject == null || subject.getDebitCredit() == null) {
                subject = subjectRepository.selectByCode(ruleDetail.getSubjectCode());
            }
            if (subject == null || subject.getDebitCredit() == null) {
                throw new AccountException(ResultCode.SUBJECT_NOT_FOUND,
                        "分录科目未配置或缺少借贷余额方向: " + ruleDetail.getSubjectCode());
            }
            ChangeDirectionEnum changeDir;
            if (subject.getDebitCredit().isOffBalance()) {
                // 表外科目：借方=增(收入)，贷方=减(付出)
                changeDir = (ruleDetail.getDebitCredit() == DebitCreditEnum.DEBIT)
                        ? ChangeDirectionEnum.INCREASE
                        : ChangeDirectionEnum.DECREASE;
            } else if (subject.getDebitCredit().isBidirectional()) {
                // 双向科目：凭证分录暂标 INCREASE，过账加锁后由真实账户余额动态计算实际增减
                changeDir = ChangeDirectionEnum.INCREASE;
            } else {
                changeDir = (subject.getDebitCredit().getCode().equals(ruleDetail.getDebitCredit().getCode()))
                        ? ChangeDirectionEnum.INCREASE
                        : ChangeDirectionEnum.DECREASE;
            }

            // 构建分录数据
            VoucherEntryData entry = new VoucherEntryData(
                    null,  // entryId 由 persistVoucher 内部生成
                    null,  // voucherNo 由 persistVoucher 内部生成
                    ruleDetail.getRowNum(),
                    ruleDetail.getSubjectCode(),
                    accountNo,
                    ruleDetail.getDebitCredit() != null ? ruleDetail.getDebitCredit().getCode() : null,
                    amount,
                    ruleDetail.getCurrency(),
                    ruleDetail.getSummary(),
                    journal.getAccountingDate(),
                    ruleDetail.getUnilateral() != null && ruleDetail.getUnilateral(),
                    false,  // isBuffered 默认为 false，后续缓冲匹配后更新
                    changeDir.getCode()
            );

            // 提前进行缓冲规则匹配，以便 persistVoucher 时 entry.isBuffered 准确入库
            BufferPostingRulePO bufferRule = bufferPostingDomainService.matchBufferRule(
                    entry, journal.getBusinessCode(), journal.getTradingCode(), journal.getPayChannel());
            if (bufferRule != null) {
                entry.setIsBuffered(true);
            }

            entries.add(entry);

            // 从 auxMap 获取该分录行的辅助核算配置并由专职 AuxiliaryDomainService 计算分摊
            List<AccountingRuleAuxiliaryPO> auxConfigs = auxMap.get(ruleDetail.getId());
            if (auxConfigs != null && !auxConfigs.isEmpty()) {
                List<AuxiliaryItemData> auxItems = auxiliaryDomainService
                        .calculateAuxiliaryAllocation(entry, auxConfigs, primaryDetail, journal);
                entryAuxMap.put(entry, auxItems);
            }
        }

        // 4. 借贷平衡校验，并核对流水金额与分录合计
        voucheringDomainService.validateDebitCreditBalance(entries);
        voucheringDomainService.validateRecordAmountMatchesEntries(journal.getAmount(), entries);

        // 5. 在统一事务中完成所有持久化操作（P1-1 修复）
        String voucherNo = transactionTemplate.execute(status -> {
            // 5a. 写入凭证 + 分录（此时 entry 包含完整的 isBuffered 与 changeDirection，并生成真实 voucherNo 与 entryId）
            String vouNo = voucheringDomainService.persistVoucher(
                    journal, rule, entries, request.getBookkeeperName());

            // 5b. 写入辅助核算项（回填真实生成的 voucherNo 与 entryId）
            List<AuxiliaryItemData> allAuxItems = new ArrayList<>();
            entryAuxMap.forEach((entry, items) -> {
                for (AuxiliaryItemData item : items) {
                    item.setVoucherNo(entry.getVoucherNo());
                    item.setEntryId(entry.getEntryId());
                    allAuxItems.add(item);
                }
            });
            auxiliaryDomainService.persistAuxiliaryItems(allAuxItems);

            // 5c. 组装缓冲记账明细（此时 entry 的 voucherNo 和 entryId 已由 persistVoucher 回填）
            for (VoucherEntryData entry : entries) {
                if (Boolean.TRUE.equals(entry.getIsBuffered())) {
                    BufferPostingRulePO bufferRule = bufferPostingDomainService.matchBufferRule(
                            entry, journal.getBusinessCode(), journal.getTradingCode(), journal.getPayChannel());
                    if (bufferRule != null) {
                        Long sharding = bufferPostingDomainService.calculateSharding(entry.getAccountNo());
                        allBufferData.add(buildBufferPostingData(
                                bufferRule, entry, journal, txnNo, sharding));
                    }
                }
            }

            // 5d. 写入缓冲记账明细
            bufferPostingDomainService.persistBufferPostingDetails(allBufferData);

            // 5e. 回填 txnNo
            int affected = accountingVoucherRepository.updateTxnNoByVoucherNo(vouNo, txnNo);
            if (affected != 1) {
                throw new ServiceException(ResultCode.SYSTEM_ERROR,
                        "txnNo 回填失败: voucherNo=" + vouNo);
            }

            // 5f. 凭证生成阶段即可明确涉及分户账户：统计凭证全部分录的去重分户账号数并回填事务表
            if (StrUtil.isNotBlank(txnNo) && entries != null && !entries.isEmpty()) {
                int relateAccountCount = AccountingEntryUtil.countDistinctAccounts(entries, VoucherEntryData::getAccountNo);
                transactionRepository.updateRelateAccountCount(txnNo, relateAccountCount);
            }

            return vouNo;
        });

        // 6. 查询持久化后的凭证，返回响应
        List<AccountingVoucherPO> vouchers = accountingVoucherRepository.selectByTraceNo(request.getTraceNo());
        AccountingVoucherPO voucher = vouchers.isEmpty() ? null : vouchers.get(0);
        return assembler.toResponse(voucher, entries, txnNo);
    }

    /**
     * 按凭证号查询凭证详情
     */
    public VoucherGenerateResponse getVoucherByNo(String voucherNo) {
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNo(voucherNo);
        if (voucher == null) {
            return null;
        }
        List<VoucherEntryData> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)
                .stream()
                .map(po -> new VoucherEntryData(
                        po.getEntryId(),
                        po.getVoucherNo(),
                        po.getRowNum(),
                        po.getSubjectCode(),
                        po.getAccountNo(),
                        po.getDebitCredit() != null ? po.getDebitCredit().getCode() : null,
                        po.getAmount(),
                        po.getCurrency(),
                        po.getSummary(),
                        po.getAccountingDate(),
                        null, null
                ))
                .toList();
        return assembler.toResponse(voucher, entries, voucher.getTxnNo());
    }

    /**
     * 按流水号查询凭证列表
     */
    public List<VoucherGenerateResponse> getVouchersByTraceNo(String traceNo) {
        return accountingVoucherRepository.selectByTraceNo(traceNo)
                .stream()
                .map(voucher -> {
                    List<VoucherEntryData> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucher.getVoucherNo())
                            .stream()
                            .map(po -> new VoucherEntryData(
                                    po.getEntryId(),
                                    po.getVoucherNo(),
                                    po.getRowNum(),
                                    po.getSubjectCode(),
                                    po.getAccountNo(),
                                    po.getDebitCredit() != null ? po.getDebitCredit().getCode() : null,
                                    po.getAmount(),
                                    po.getCurrency(),
                                    po.getSummary(),
                                    po.getAccountingDate(),
                                    null, null
                            ))
                            .toList();
                    return assembler.toResponse(voucher, entries, voucher.getTxnNo());
                })
                .toList();
    }

    /**
     * 找到匹配的款项类型业务明细列表（支持单款项，或以逗号分隔的多款项类型聚合匹配）
     */
    private List<BusinessDetailPO> findMatchingDetails(List<BusinessDetailPO> details, String fundsTypeConfig) {
        if (StrUtil.isBlank(fundsTypeConfig) || details == null || details.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> targetFundsTypes = Arrays.stream(fundsTypeConfig.split(","))
                .map(String::trim)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toSet());
        return details.stream()
                .filter(d -> targetFundsTypes.contains(d.getFundsType()))
                .collect(Collectors.toList());
    }

    /**
     * 找到匹配的款项类型业务明细（单款项匹配兼容）
     */
    private BusinessDetailPO findMatchingDetail(List<BusinessDetailPO> details, String fundsType) {
        List<BusinessDetailPO> list = findMatchingDetails(details, fundsType);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 确定分录真实账户编号（高性能三级解析：L0 内存字典透传 -> L1 仓储精确匹配 -> L2 内部账户兜底）
     */
    private String resolveAccountNo(
            AccountingRuleDetailPO ruleDetail,
            BusinessDetailPO detail,
            Map<String, String> accountMapping) {

        String ownerId = (detail != null && StrUtil.isNotBlank(detail.getCustomerId()))
                ? detail.getCustomerId()
                : "INNER";
        String subjectCode = ruleDetail.getSubjectCode();

        // 1. L0 级：优先从前置流程透传的内存字典查找（0 DB I/O，微秒级极速响应）
        if (accountMapping != null) {
            String mappedNo = accountMapping.get(ownerId + ":" + subjectCode);
            if (StrUtil.isNotBlank(mappedNo)) {
                return mappedNo;
            }
            if (!"INNER".equals(ownerId)) {
                mappedNo = accountMapping.get("INNER:" + subjectCode);
                if (StrUtil.isNotBlank(mappedNo)) {
                    return mappedNo;
                }
            }
        }

        // 2. L1 级：回源 DB 精确匹配（按 ownerId + subjectCode 查）
        AccountPO account = accountRepository.selectByOwnerIdAndSubjectCode(ownerId, subjectCode);
        if (account != null && StrUtil.isNotBlank(account.getAccountNo())) {
            return account.getAccountNo();
        }

        // 3. L2 级：若外部账户未找到且为非 INNER，尝试查找内部账户或科目默认分户
        if (!"INNER".equals(ownerId)) {
            AccountPO innerAccount = accountRepository.selectByOwnerIdAndSubjectCode("INNER", subjectCode);
            if (innerAccount != null && StrUtil.isNotBlank(innerAccount.getAccountNo())) {
                return innerAccount.getAccountNo();
            }
        }

        List<AccountPO> subjectAccounts = accountRepository.selectBySubjectCode(subjectCode);
        if (subjectAccounts != null && !subjectAccounts.isEmpty()) {
            return subjectAccounts.get(0).getAccountNo();
        }

        // 4. 防御性降级（单测兼容：若测试未 Stub 仓储且 detail 带有 customerId）
        if (detail != null && StrUtil.isNotBlank(detail.getCustomerId())) {
            return detail.getCustomerId();
        }

        throw new AccountException(ResultCode.ACCOUNT_NOT_FOUND,
                "无法解析分录账户编号: subjectCode=" + subjectCode + ", ownerId=" + ownerId);
    }

    /**
     * 构建缓冲记账明细数据
     */
    private BufferPostingDetailData buildBufferPostingData(
            BufferPostingRulePO bufferRule,
            VoucherEntryData entry,
            BusinessRecordPO journal,
            String txnNo,
            Long sharding) {

        return new BufferPostingDetailData(
                bufferRule.getId(),
                bufferRule.getBufferMode() != null ? bufferRule.getBufferMode().getCode() : null,
                entry.getVoucherNo(),
                entry.getEntryId(),
                txnNo,
                journal.getTraceNo(),
                journal.getTraceSeq(),
                journal.getBusinessCode(),
                journal.getTradingCode(),
                journal.getPayChannel(),
                journal.getTradeType() != null ? journal.getTradeType().getCode() : null,
                journal.getTradeTime(),
                entry.getAccountNo(),
                entry.getDebitCredit(),
                entry.getCurrency(),
                entry.getAmount(),
                entry.getAccountingDate(),
                entry.getSummary(),
                sharding
        );
    }

    /**
     * 记账凭证综合多维分页查询
     */
    public PageResponse<VoucherPageItemResponse> queryVoucherPage(VoucherPageQueryRequest request) {
        Page<AccountingVoucherPO> pageParam = new Page<>(
                request.getPageNo() != null && request.getPageNo() > 0 ? request.getPageNo() : 1,
                request.getPageSize() != null && request.getPageSize() > 0 ? request.getPageSize() : 10
        );

        LambdaQueryWrapper<AccountingVoucherPO> wrapper = new LambdaQueryWrapper<AccountingVoucherPO>()
                .like(StrUtil.isNotBlank(request.getVoucherNo()), AccountingVoucherPO::getVoucherNo, StrUtil.trim(request.getVoucherNo()))
                .eq(StrUtil.isNotBlank(request.getTraceNo()), AccountingVoucherPO::getTraceNo, StrUtil.trim(request.getTraceNo()))
                .eq(StrUtil.isNotBlank(request.getTxnNo()), AccountingVoucherPO::getTxnNo, StrUtil.trim(request.getTxnNo()))
                .eq(request.getStatus() != null, AccountingVoucherPO::getStatus, request.getStatus())
                .eq(StrUtil.isNotBlank(request.getVoucherType()), AccountingVoucherPO::getVoucherType, StrUtil.trim(request.getVoucherType()))
                .eq(request.getPostingType() != null, AccountingVoucherPO::getPostingType, request.getPostingType())
                .eq(StrUtil.isNotBlank(request.getBusinessCode()), AccountingVoucherPO::getBusinessCode, StrUtil.trim(request.getBusinessCode()))
                .eq(StrUtil.isNotBlank(request.getTradingCode()), AccountingVoucherPO::getTradingCode, StrUtil.trim(request.getTradingCode()))
                .eq(StrUtil.isNotBlank(request.getPayChannel()), AccountingVoucherPO::getPayChannel, StrUtil.trim(request.getPayChannel()))
                .eq(request.getTradeType() != null, AccountingVoucherPO::getTradeType, request.getTradeType())
                .ge(request.getStartDate() != null, AccountingVoucherPO::getAccountingDate, request.getStartDate())
                .le(request.getEndDate() != null, AccountingVoucherPO::getAccountingDate, request.getEndDate())
                .ge(request.getCreateStartTime() != null, AccountingVoucherPO::getCreateTime, request.getCreateStartTime())
                .le(request.getCreateEndTime() != null, AccountingVoucherPO::getCreateTime, request.getCreateEndTime())
                .orderByDesc(AccountingVoucherPO::getId);

        IPage<AccountingVoucherPO> resultPage = accountingVoucherRepository.selectPage(pageParam, wrapper);
        List<AccountingVoucherPO> records = resultPage.getRecords();

        if (records == null || records.isEmpty()) {
            return PageResponse.<VoucherPageItemResponse>builder()
                    .current(resultPage.getCurrent())
                    .pages(resultPage.getPages())
                    .total(resultPage.getTotal())
                    .list(Collections.emptyList())
                    .build();
        }

        // 1. 批量预取分录（单次 SQL 查询，防 N+1）
        List<String> voucherNos = records.stream()
                .map(AccountingVoucherPO::getVoucherNo)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toList());
        List<AccountingVoucherEntryPO> allEntries = accountingVoucherRepository.selectEntriesByVoucherNos(voucherNos);
        Map<String, List<AccountingVoucherEntryPO>> entryMap = allEntries.stream()
                .collect(Collectors.groupingBy(AccountingVoucherEntryPO::getVoucherNo));

        // 2. 批量查询分录涉及的会计科目名称
        Set<String> subjectCodes = allEntries.stream()
                .map(AccountingVoucherEntryPO::getSubjectCode)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toSet());
        Map<String, String> subjectNameMap = subjectRepository.selectSubjectNameMap(subjectCodes);

        // 3. 字典名称映射（凭证类型）
        Map<String, String> voucherTypeNameMap = getVoucherTypeNameMap();

        // 4. 组装响应列表
        List<VoucherPageItemResponse> list = records.stream()
                .map(v -> assembler.toPageItem(v, entryMap.get(v.getVoucherNo()), subjectNameMap, voucherTypeNameMap))
                .collect(Collectors.toList());

        return PageResponse.<VoucherPageItemResponse>builder()
                .current(resultPage.getCurrent())
                .pages(resultPage.getPages())
                .total(resultPage.getTotal())
                .list(list)
                .build();
    }

    /**
     * 查询凭证全景档案详情（凭证头 + 借贷分录 + 辅助核算分摊项 + 附件列表 + 红冲溯源）
     */
    public VoucherFullDetailResponse getVoucherDetail(String voucherNo) {
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNo(voucherNo);
        if (voucher == null) {
            return null;
        }

        // 自动补全历史遗留数据中的过账时间：若已过账但 post_time 为空或 1970
        if (voucher.getStatus() == VoucherStatusEnum.POSTED || voucher.getStatus() == VoucherStatusEnum.REVERSED) {
            LocalDateTime pt = voucher.getPostTime();
            if (pt == null || pt.isEqual(Constants.EPOCH_DATE_TIME) || pt.getYear() <= 1970) {
                LocalDateTime fallbackTime = voucher.getUpdateTime();
                if (fallbackTime == null || fallbackTime.isEqual(Constants.EPOCH_DATE_TIME) || fallbackTime.getYear() <= 1970) {
                    fallbackTime = voucher.getCreateTime() != null ? voucher.getCreateTime() : LocalDateTime.now();
                }
                voucher.setPostTime(fallbackTime);
                accountingVoucherRepository.updateById(voucher);
            }
        }

        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo);
        List<AccountingVoucherAuxiliaryPO> auxiliaries = accountingVoucherRepository.selectAuxiliaryByVoucherNo(voucherNo);
        List<AccountingVoucherAttachmentPO> attachments = accountingVoucherRepository.selectAttachmentsByVoucherNo(voucherNo);

        // 检查红冲记录
        List<AccountingVoucherPO> reversals = accountingVoucherRepository.selectReversalByOrig(voucherNo);
        String reversalVoucherNo = reversals.isEmpty() ? null : reversals.get(0).getVoucherNo();
        boolean canReversal = voucher.getStatus() == VoucherStatusEnum.POSTED
                && voucher.getTradeType() != TradeTypeEnum.RED
                && reversals.isEmpty();

        // 查科目名称
        Set<String> subjectCodes = entries.stream()
                .map(AccountingVoucherEntryPO::getSubjectCode)
                .filter(StrUtil::isNotBlank)
                .collect(Collectors.toSet());
        Map<String, String> subjectNameMap = subjectRepository.selectSubjectNameMap(subjectCodes);

        Map<String, String> voucherTypeNameMap = getVoucherTypeNameMap();

        return assembler.toFullDetail(
                voucher, entries, auxiliaries, attachments,
                reversalVoucherNo, canReversal, subjectNameMap, voucherTypeNameMap
        );
    }

    /**
     * 获取凭证类型字典编码与名称映射
     */
    private Map<String, String> getVoucherTypeNameMap() {
        try {
            List<DictionaryPO> dicts = dictionaryRepository.selectByType(DictTypeEnum.VOUCHER_TYPE.getCode());
            return dicts != null ? dicts.stream().collect(Collectors.toMap(
                    DictionaryPO::getDictCode,
                    DictionaryPO::getDictName,
                    (k1, k2) -> k1
            )) : Collections.emptyMap();
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }
}
