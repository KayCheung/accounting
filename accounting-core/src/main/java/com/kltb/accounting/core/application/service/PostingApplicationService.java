package com.kltb.accounting.core.application.service;

import cn.hutool.core.util.StrUtil;
import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.api.request.PostingExecuteRequest;
import com.kltb.accounting.api.response.PostingExecuteResponse;
import com.kltb.accounting.core.application.assembler.PostingAssembler;
import com.kltb.accounting.core.domain.enums.AccountStatusEnum;
import com.kltb.accounting.core.domain.enums.TransactionStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.domain.service.AsyncPostingDomainService;
import com.kltb.accounting.core.domain.service.PostingDomainService;
import com.kltb.accounting.core.domain.service.VoucheringDomainService;
import com.kltb.accounting.core.domain.service.RollbackDomainService;
import com.kltb.accounting.core.infrastructure.account.AccountValidator;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherEntryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.infrastructure.persistence.entity.TransactionPO;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountRepository;
import com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties;
import com.kltb.accounting.core.infrastructure.persistence.repository.TransactionRepository;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.infrastructure.redis.RedisKeyConstants;
import com.kltb.accounting.core.shared.exception.AccountException;
import com.kltb.accounting.core.shared.exception.ServiceException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 过账编排应用服务
 * <p>
 * 核心职责：统一事务边界 + 分布式锁 + 分录分流 + 状态联动 + 重试机制
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PostingApplicationService {

    private final PostingDomainService postingDomainService;
    private final AsyncPostingDomainService asyncPostingDomainService;
    private final VoucheringDomainService voucheringDomainService;
    private final RollbackDomainService rollbackDomainService;
    private final AccountingVoucherRepository accountingVoucherRepository;
    private final AccountRepository accountRepository;
    private final com.kltb.accounting.core.infrastructure.persistence.repository.AccountDetailRepository accountDetailRepository;
    private final MessagingFeatureProperties messagingFeatureProperties;
    private final TransactionRepository transactionRepository;
    private final TransactionTemplate transactionTemplate;
    private final DistributedLockTemplate distributedLockTemplate;
    private final PostingAssembler assembler;

    /**
     * 执行过账。请求线程只做一次，不再睡眠重试。
     * 可重试异常直接抛出。已有过账分录时不把整笔记成失败。
     */
    public PostingExecuteResponse executePosting(PostingExecuteRequest request) {
        try {
            return doExecutePosting(request);
        } catch (Exception e) {
            AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(request.getVoucherNo());
            String txnNo = Optional.ofNullable(voucher).map(AccountingVoucherPO::getTxnNo).orElse(null);
            String traceNo = Optional.ofNullable(voucher).map(AccountingVoucherPO::getTraceNo).orElse(null);
            if (rollbackDomainService.isRetryable(e)) {
                throw e;
            }
            if (hasPostedNonBufferEntry(request.getVoucherNo())) {
                log.error("[POSTING] 凭证已有过账分录，不标记整笔失败、不冲账: voucherNo={}",
                        request.getVoucherNo(), e);
                throw e;
            }
            rollbackDomainService.markTransactionFailed(
                    txnNo, request.getVoucherNo(), traceNo, e.getMessage());
            throw e;
        }
    }

    /**
     * 过账执行核心逻辑（内部方法）
     */
    private PostingExecuteResponse doExecutePosting(PostingExecuteRequest request) {
        String voucherNo = request.getVoucherNo();
        String lockKey = RedisKeyConstants.Lock.Voucher.voucherMutex(voucherNo);

        return distributedLockTemplate.execute(lockKey, 0, 60, () -> {
            List<LocalMessagePO> pendingMessages = new ArrayList<>();

            PostingExecuteResponse response = transactionTemplate.execute(status -> {
                AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
                if (voucher == null) {
                    throw new ServiceException(ResultCode.VOUCHER_NOT_FOUND, "凭证不存在: " + voucherNo);
                }
                if (voucher.getStatus() == VoucherStatusEnum.POSTED) {
                    List<AccountingVoucherEntryPO> postedEntries = accountingVoucherRepository
                            .selectEntriesByVoucherNo(voucherNo);
                    TransactionPO txn = voucher.getTxnNo() != null
                            ? transactionRepository.selectByTxnNo(voucher.getTxnNo()) : null;
                    return assembler.toResponse(voucher, postedEntries, txn);
                }
                if (voucher.getStatus() != VoucherStatusEnum.PENDING
                        && voucher.getStatus() != VoucherStatusEnum.FAILED) {
                    throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                            "凭证状态非法，仅允许未过账或过账失败凭证执行过账: " + voucherNo
                                    + ", 当前状态=" + (voucher.getStatus() != null ? voucher.getStatus().getDesc() : "null"));
                }

                List<AccountingVoucherEntryPO> voucherEntries = accountingVoucherRepository
                        .selectEntriesByVoucherNo(voucherNo);
                if (voucherEntries == null) {
                    voucherEntries = List.of();
                }
                voucheringDomainService.validateRecordAmountMatchesVoucherEntries(voucher.getAmount(), voucherEntries);
                List<AccountingVoucherEntryPO> allEntries = voucherEntries.stream()
                        .filter(e -> e.getBuffered() == null || e.getBuffered() != 1)
                        .collect(Collectors.toList());
                assertEntryDetailConsistency(voucherNo, allEntries);

                for (AccountingVoucherEntryPO entry : allEntries) {
                    if (StrUtil.isBlank(entry.getAccountNo())) {
                        throw new AccountException(ResultCode.PARAM_ERROR,
                                "凭证分录未关联有效分户账号，禁止执行过账: voucherNo=" + voucherNo
                                        + ", entryId=" + entry.getEntryId());
                    }
                }

                List<String> accountNos = allEntries.stream()
                        .map(AccountingVoucherEntryPO::getAccountNo)
                        .distinct()
                        .sorted()
                        .collect(Collectors.toList());
                List<AccountPO> accounts = accountRepository.selectByAccountNos(accountNos);
                Map<String, AccountPO> accountMap = accounts.stream()
                        .collect(Collectors.toMap(AccountPO::getAccountNo, a -> a, (k1, k2) -> k1));
                for (String accountNo : accountNos) {
                    AccountPO account = accountMap.get(accountNo);
                    AccountValidator.validateExists(account, accountNo);
                    AccountValidator.validatePostable(account);
                }

                if (accountingVoucherRepository.claimForPosting(voucherNo) == 0) {
                    throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                            "凭证状态已变化，拒绝重复过账: " + voucherNo);
                }
                voucher.setStatus(VoucherStatusEnum.POSTING);
                // 抢占语句已经把数据库版本加一，内存版本必须跟上，否则随后 updateById 会因乐观锁失败
                if (voucher.getVersion() != null) {
                    voucher.setVersion(voucher.getVersion() + 1);
                }

                // b. 分录分流
                List<AccountingVoucherEntryPO> realTimeEntries = new ArrayList<>();
                List<AccountingVoucherEntryPO> asyncEntries = new ArrayList<>();

                for (AccountingVoucherEntryPO entry : allEntries) {
                    if (entry.getStatus() == VoucherEntryStatusEnum.POSTED) {
                        continue;
                    }
                    if (entry.getUnilateral() != null && entry.getUnilateral() == 1) {
                        // 实时分录
                        realTimeEntries.add(entry);
                    } else if (entry.getBuffered() == null || entry.getBuffered() != 1) {
                        // 异步分录（非缓冲）
                        asyncEntries.add(entry);
                    }
                    // 缓冲分录跳过
                }

                // c. 实时过账（按 account_no 升序排列）
                realTimeEntries.sort(Comparator.comparing(AccountingVoucherEntryPO::getAccountNo));
                if (!realTimeEntries.isEmpty()) {
                    postingDomainService.executeRealTimePosting(voucher, realTimeEntries);
                }

                // d. 已有本地消息的分录在本事务补记，不再插入第二条消息。
                // 没有消息的分录仍写本地消息。凭证级开关只作用于新消息。
                List<AccountingVoucherEntryPO> replayEntries = new ArrayList<>();
                List<AccountingVoucherEntryPO> newAsyncEntries = new ArrayList<>();
                for (AccountingVoucherEntryPO entry : asyncEntries) {
                    if (asyncPostingDomainService.hasPostingMessage(entry.getEntryId())) {
                        replayEntries.add(entry);
                    } else {
                        newAsyncEntries.add(entry);
                    }
                }
                replayEntries.sort(Comparator.comparing(AccountingVoucherEntryPO::getAccountNo,
                        Comparator.nullsLast(String::compareTo)));
                if (!replayEntries.isEmpty()) {
                    postingDomainService.executeRealTimePosting(voucher, replayEntries);
                    asyncPostingDomainService.confirmOpenAttempts(replayEntries.stream()
                            .map(AccountingVoucherEntryPO::getEntryId)
                            .collect(Collectors.toList()));
                }
                if (messagingFeatureProperties != null
                        && messagingFeatureProperties.isVoucherMessageEnabled()
                        && !newAsyncEntries.isEmpty()) {
                    pendingMessages.add(asyncPostingDomainService.writeVoucherPostingMessage(voucher));
                } else {
                    for (AccountingVoucherEntryPO entry : newAsyncEntries) {
                        pendingMessages.add(asyncPostingDomainService.writeAsyncPostingMessage(entry, voucher));
                    }
                }

                // e. 状态联动。已补记的分录不再等待消息。
                boolean hasAsync = !newAsyncEntries.isEmpty();
                if (!hasAsync) {
                    // 无异步分录：凭证状态=已过账
                    voucher.setStatus(VoucherStatusEnum.POSTED);
                    voucher.setPostTime(LocalDateTime.now());
                    accountingVoucherRepository.updateById(voucher);
                }
                // 有异步分录：凭证状态保持 2(过账中)，等待 MQ 消费完成后联动更新

                // f. 事务状态更新
                if (voucher.getTxnNo() != null) {
                    TransactionPO txn = transactionRepository.selectByTxnNo(voucher.getTxnNo());
                    if (txn != null) {
                        if (!hasAsync) {
                            // 无异步分录：事务状态=成功
                            transactionRepository.updateStatusByTxnNo(
                                voucher.getTxnNo(),
                                TransactionStatusEnum.SUCCESS,
                                null,
                                LocalDateTime.now()
                            );
                        }
                        // 有异步分录：事务状态保持 1(处理中)
                    }
                }

                // g. 构建响应
                List<AccountingVoucherEntryPO> allNonBufferEntries = new ArrayList<>(realTimeEntries);
                allNonBufferEntries.addAll(asyncEntries);

                TransactionPO txn = voucher.getTxnNo() != null
                    ? transactionRepository.selectByTxnNo(voucher.getTxnNo()) : null;

                return assembler.toResponse(voucher, allNonBufferEntries, txn);
            });

            // 6. 事务成功提交后，立即主动投递 MQ 消息（Transactional Outbox 模式）
            if (!pendingMessages.isEmpty()) {
                asyncPostingDomainService.sendAsyncPostingMessages(pendingMessages);
            }

            return response;
        });
    }

    /**
     * 过账中的凭证已有部分分录入账时，只补记尚未入账的非缓冲分录。
     * 没有任何已过账分录时不自动开账。明细不一致时拒绝。
     *
     * @return true 表示本次补记了未过账分录
     */
    public boolean resumePartialPosting(String voucherNo) {
        if (StrUtil.isBlank(voucherNo)) {
            throw new ServiceException(ResultCode.PARAM_ERROR, "凭证号不能为空");
        }
        String lockKey = RedisKeyConstants.Lock.Voucher.voucherMutex(voucherNo);
        Boolean resumed = distributedLockTemplate.execute(lockKey, 0, 60, () ->
                transactionTemplate.execute(status -> {
                    AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNoSimple(voucherNo);
                    if (voucher == null) {
                        throw new ServiceException(ResultCode.VOUCHER_NOT_FOUND, "凭证不存在: " + voucherNo);
                    }
                    if (voucher.getStatus() != VoucherStatusEnum.POSTING) {
                        return false;
                    }
                    if (StrUtil.isNotBlank(voucher.getOrigVoucherNo())) {
                        throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                                "反向凭证禁止掉单补记: " + voucherNo);
                    }
                    List<AccountingVoucherPO> reversals = accountingVoucherRepository.selectReversalByOrig(voucherNo);
                    if (reversals != null && !reversals.isEmpty()) {
                        throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                                "已存在反向凭证，禁止掉单补记: " + voucherNo);
                    }

                    List<AccountingVoucherEntryPO> allEntries = accountingVoucherRepository
                            .selectEntriesByVoucherNo(voucherNo);
                    if (allEntries == null) {
                        allEntries = List.of();
                    }
                    voucheringDomainService.validateRecordAmountMatchesVoucherEntries(voucher.getAmount(), allEntries);
                    List<AccountingVoucherEntryPO> nonBufferEntries = allEntries.stream()
                            .filter(entry -> entry.getBuffered() == null || entry.getBuffered() != 1)
                            .collect(Collectors.toList());
                    boolean anyPosted = nonBufferEntries.stream()
                            .anyMatch(entry -> entry.getStatus() == VoucherEntryStatusEnum.POSTED);
                    List<AccountingVoucherEntryPO> pendingEntries = nonBufferEntries.stream()
                            .filter(entry -> entry.getStatus() != VoucherEntryStatusEnum.POSTED)
                            .collect(Collectors.toList());
                    if (!anyPosted || pendingEntries.isEmpty()) {
                        return false;
                    }
                    assertEntryDetailConsistency(voucherNo, nonBufferEntries);

                    pendingEntries.sort(Comparator.comparing(AccountingVoucherEntryPO::getAccountNo,
                            Comparator.nullsLast(String::compareTo)));
                    postingDomainService.executeRealTimePosting(voucher, pendingEntries);
                    asyncPostingDomainService.confirmOpenAttempts(pendingEntries.stream()
                            .map(AccountingVoucherEntryPO::getEntryId)
                            .collect(Collectors.toList()));

                    boolean hasBuffer = allEntries.stream()
                            .anyMatch(entry -> entry.getBuffered() != null && entry.getBuffered() == 1);
                    if (!hasBuffer) {
                        voucher.setStatus(VoucherStatusEnum.POSTED);
                        voucher.setPostTime(LocalDateTime.now());
                        accountingVoucherRepository.updateById(voucher);
                        if (StrUtil.isNotBlank(voucher.getTxnNo())) {
                            transactionRepository.updateStatusByTxnNo(
                                    voucher.getTxnNo(),
                                    TransactionStatusEnum.SUCCESS,
                                    null,
                                    LocalDateTime.now());
                        }
                    }
                    return true;
                }));
        return Boolean.TRUE.equals(resumed);
    }

    /**
     * 查询过账状态
     */
    public PostingExecuteResponse getPostingStatus(String voucherNo) {
        AccountingVoucherPO voucher = accountingVoucherRepository.selectByVoucherNo(voucherNo);
        if (voucher == null) {
            throw new ServiceException(ResultCode.VOUCHER_NOT_FOUND, "凭证不存在: " + voucherNo);
        }

        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository
            .selectEntriesByVoucherNo(voucherNo);

        TransactionPO txn = voucher.getTxnNo() != null
            ? transactionRepository.selectByTxnNo(voucher.getTxnNo()) : null;

        return assembler.toResponse(voucher, entries, txn);
    }

    /**
     * 查询事务状态
     */
    public com.kltb.accounting.api.response.TransactionStatusResponse getTransactionStatus(String txnNo) {
        TransactionPO transaction = transactionRepository.selectByTxnNo(txnNo);
        if (transaction == null) {
            throw new ServiceException(ResultCode.DATA_NOT_FOUND, "事务不存在: " + txnNo);
        }

        // 查找关联凭证
        AccountingVoucherPO voucher = accountingVoucherRepository
            .selectByTraceNo(transaction.getTraceNo())
            .stream()
            .filter(v -> txnNo.equals(v.getTxnNo()))
            .findFirst()
            .orElse(null);

        return assembler.toTransactionResponse(transaction, voucher);
    }

    private boolean hasPostedNonBufferEntry(String voucherNo) {
        List<AccountingVoucherEntryPO> entries = accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo);
        if (entries == null) {
            return false;
        }
        return entries.stream()
                .filter(entry -> entry.getBuffered() == null || entry.getBuffered() != 1)
                .anyMatch(entry -> entry.getStatus() == VoucherEntryStatusEnum.POSTED);
    }

    private void assertEntryDetailConsistency(String voucherNo, List<AccountingVoucherEntryPO> entries) {
        List<com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO> details =
                accountDetailRepository.selectByVoucherNo(voucherNo);
        if (details == null) {
            details = List.of();
        }
        for (AccountingVoucherEntryPO entry : entries) {
            boolean hasDetail = details.stream().anyMatch(detail -> entry.getEntryId().equals(detail.getEntryId()));
            if (entry.getStatus() == VoucherEntryStatusEnum.POSTED && !hasDetail) {
                throw new ServiceException(ResultCode.DATA_NOT_FOUND,
                        "分录已过账但缺少账户明细，禁止补记: voucherNo=" + voucherNo + ", entryId=" + entry.getEntryId());
            }
            if (entry.getStatus() != VoucherEntryStatusEnum.POSTED && hasDetail) {
                throw new ServiceException(ResultCode.VOUCHER_STATUS_ILLEGAL,
                        "分录未过账但已有账户明细，禁止重复记账: voucherNo=" + voucherNo + ", entryId=" + entry.getEntryId());
            }
        }
    }
}
