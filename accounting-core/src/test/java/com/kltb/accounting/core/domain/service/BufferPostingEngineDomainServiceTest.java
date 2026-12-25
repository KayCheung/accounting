package com.kltb.accounting.core.domain.service;

import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.core.domain.enums.*;
import com.kltb.accounting.core.infrastructure.persistence.entity.*;
import com.kltb.accounting.core.infrastructure.persistence.repository.*;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BufferPostingEngineDomainService 单元测试
 */
@ExtendWith(MockitoExtension.class)
class BufferPostingEngineDomainServiceTest {

    @Mock
    private BufferPostingDetailRepository bufferPostingDetailRepository;

    @Mock
    private AccountRepository accountRepository;

    @Mock
    private SubAccountRepository subAccountRepository;

    @Mock
    private AccountDetailRepository accountDetailRepository;

    @Mock
    private SubAccountDetailRepository subAccountDetailRepository;

    @Mock
    private AccountingVoucherRepository accountingVoucherRepository;

    @Mock
    private DistributedLockTemplate distributedLockTemplate;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private RunningBalanceValidator runningBalanceValidator;

    @Mock
    private SubjectRepository subjectRepository;

    private BufferPostingEngineDomainService bufferPostingEngineDomainService;

    @BeforeEach
    void setUp() {
        bufferPostingEngineDomainService = new BufferPostingEngineDomainService(
                bufferPostingDetailRepository,
                accountRepository,
                subAccountRepository,
                accountDetailRepository,
                subAccountDetailRepository,
                accountingVoucherRepository,
                distributedLockTemplate,
                transactionTemplate,
                runningBalanceValidator,
                subjectRepository
        );

        // 模拟分布式锁直接执行 supplier
        lenient().when(distributedLockTemplate.execute(anyString(), anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    Supplier<?> supplier = invocation.getArgument(3);
                    return supplier.get();
                });

        // 模拟 TransactionTemplate 直接执行 callback
        lenient().when(transactionTemplate.execute(any()))
                .thenAnswer(invocation -> {
                    TransactionCallback<?> callback = invocation.getArgument(0);
                    TransactionStatus status = new SimpleTransactionStatus();
                    return callback.doInTransaction(status);
                });
    }

    @Test
    @DisplayName("逐条缓冲过账成功：同时更新主账户与子账户余额，并写入 t_account_detail 流水")
    void executeSinglePosting_success() {
        String accountNo = "10010001";
        LocalDate accountingDate = LocalDate.of(2026, 10, 13);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo("V202610130001")
                .setEntryId("E001")
                .setTxnNo("TXN001")
                .setTraceNo("TRC001")
                .setTraceSeq(0)
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("100.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(0);
        detail.setId(100L);

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1001")
                .setBalance(new BigDecimal("1000.00"));

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.DEBIT) // 借方账户，借方增加
                .setBalance(new BigDecimal("1000.00"));

        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(bufferPostingDetailRepository.selectById(100L)).thenReturn(detail);

        AccountingVoucherEntryPO entry = new AccountingVoucherEntryPO();
        entry.setEntryId("E001");
        entry.setStatus(VoucherEntryStatusEnum.PENDING);
        when(accountingVoucherRepository.selectEntryByVoucherNoAndEntryId("V202610130001", "E001")).thenReturn(entry);

        // 执行单笔明细过账
        bufferPostingEngineDomainService.processSingleDetail(detail);

        // 校验 1：主账户余额变更为 1100.00，并且调用了 updateById
        assertThat(account.getBalance()).isEqualByComparingTo(new BigDecimal("1100.00"));
        verify(accountRepository).updateById(account);

        // 校验 2：子账户余额变更为 1100.00，并且调用了 updateById
        assertThat(subAccount.getBalance()).isEqualByComparingTo(new BigDecimal("1100.00"));
        verify(subAccountRepository).updateById(subAccount);

        // 校验 3：向 t_account_detail 插入明细流水
        ArgumentCaptor<AccountDetailPO> accountDetailCaptor = ArgumentCaptor.forClass(AccountDetailPO.class);
        verify(accountDetailRepository).insert(accountDetailCaptor.capture());
        AccountDetailPO capturedDetail = accountDetailCaptor.getValue();
        assertThat(capturedDetail.getAccountNo()).isEqualTo(accountNo);
        assertThat(capturedDetail.getPreBalance()).isEqualByComparingTo(new BigDecimal("1000.00"));
        assertThat(capturedDetail.getAmount()).isEqualByComparingTo(new BigDecimal("100.00"));
        assertThat(capturedDetail.getPostBalance()).isEqualByComparingTo(new BigDecimal("1100.00"));

        // 校验 4：向 t_sub_account_detail 插入记录
        verify(subAccountDetailRepository).insert(any(SubAccountDetailPO.class));

        // 校验 5：更新缓冲明细为 SUCCESS
        verify(bufferPostingDetailRepository).updateToSuccess(eq(100L), any(LocalDateTime.class), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("按账户汇总批量过账：通过 Running Balance 逐笔推导，批量落库流水")
    void processAccountSummary_success() {
        String accountNo = "10010001";
        LocalDate accountingDate = LocalDate.of(2026, 10, 13);

        BufferPostingDetailPO d1 = new BufferPostingDetailPO()
                .setVoucherNo("V001")
                .setEntryId("E1")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("100.00"))
                .setTradeTime(LocalDateTime.of(2026, 10, 13, 10, 0, 0))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING);
        d1.setId(101L);

        BufferPostingDetailPO d2 = new BufferPostingDetailPO()
                .setVoucherNo("V002")
                .setEntryId("E2")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.CREDIT) // 借方账户，贷方减少
                .setAmount(new BigDecimal("30.00"))
                .setTradeTime(LocalDateTime.of(2026, 10, 13, 10, 5, 0))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING);
        d2.setId(102L);

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1001")
                .setBalance(new BigDecimal("1000.00"));

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.DEBIT)
                .setBalance(new BigDecimal("1000.00"));

        when(accountRepository.selectForUpdateBatch(any())).thenReturn(List.of(account));
        when(subAccountRepository.selectForUpdate(accountNo)).thenReturn(List.of(subAccount));

        bufferPostingEngineDomainService.processAccountSummary(accountNo, accountingDate, List.of(d1, d2));

        // 1000 + 100 - 30 = 1070
        assertThat(account.getBalance()).isEqualByComparingTo(new BigDecimal("1070.00"));
        assertThat(subAccount.getBalance()).isEqualByComparingTo(new BigDecimal("1070.00"));

        // 校验流水批量写入
        ArgumentCaptor<List<AccountDetailPO>> detailsCaptor = ArgumentCaptor.forClass(List.class);
        verify(accountDetailRepository).batchInsert(detailsCaptor.capture());
        List<AccountDetailPO> capturedDetails = detailsCaptor.getValue();
        assertThat(capturedDetails).hasSize(2);

        // 第 1 笔：pre=1000, amount=100, post=1100
        assertThat(capturedDetails.get(0).getPreBalance()).isEqualByComparingTo(new BigDecimal("1000.00"));
        assertThat(capturedDetails.get(0).getPostBalance()).isEqualByComparingTo(new BigDecimal("1100.00"));

        // 第 2 笔：pre=1100, amount=30, post=1070
        assertThat(capturedDetails.get(1).getPreBalance()).isEqualByComparingTo(new BigDecimal("1100.00"));
        assertThat(capturedDetails.get(1).getPostBalance()).isEqualByComparingTo(new BigDecimal("1070.00"));
    }

    @Test
    @DisplayName("单笔过账失败（首次执行）：记录 fail_reason，递增 retry_count，并设置 startTime")
    void executeSinglePosting_failure_firstTime_incrementsRetryAndSetsStartTime() {
        String accountNo = "INNER10030102001";
        LocalDate accountingDate = LocalDate.of(2026, 10, 21);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo("V202610210001")
                .setEntryId("E001")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("4236.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(0);
        detail.setId(6L);

        when(bufferPostingDetailRepository.selectPendingByCondition(accountingDate, BufferModeEnum.ASYNC_SINGLE.getCode(), BufferStatusEnum.PENDING.getCode(), 50))
                .thenReturn(List.of(detail));

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1003")
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(subjectRepository.selectByCode("1003")).thenReturn(new AccountSubjectPO().setDebitCredit(SubjectBalanceDirectionEnum.CREDIT));
        when(bufferPostingDetailRepository.selectById(6L)).thenReturn(detail);

        BufferPostingEngineDomainService.BatchPostingResult result =
                bufferPostingEngineDomainService.executeSinglePosting(accountingDate, 50);

        assertThat(result.getFailedCount()).isEqualTo(1);
        assertThat(result.getSuccessCount()).isEqualTo(0);

        // 校验：首次执行失败，调用 incrementRetryCount，且传入非空的 startTime
        verify(bufferPostingDetailRepository).incrementRetryCount(eq(6L), contains("余额不足"), notNull());
    }

    @Test
    @DisplayName("单笔过账失败（重试执行）：递增 retry_count，但保留已有的 startTime 不被覆盖")
    void executeSinglePosting_failure_retry_preservesExistingStartTime() {
        String accountNo = "INNER10030102001";
        LocalDate accountingDate = LocalDate.of(2026, 10, 21);
        LocalDateTime firstStartTime = LocalDateTime.of(2026, 10, 21, 10, 0, 0);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo("V202610210001")
                .setEntryId("E001")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("4236.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(1)
                .setStartTime(firstStartTime);
        detail.setId(6L);

        when(bufferPostingDetailRepository.selectPendingByCondition(accountingDate, BufferModeEnum.ASYNC_SINGLE.getCode(), BufferStatusEnum.PENDING.getCode(), 50))
                .thenReturn(List.of(detail));

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1003")
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(subjectRepository.selectByCode("1003")).thenReturn(new AccountSubjectPO().setDebitCredit(SubjectBalanceDirectionEnum.CREDIT));
        when(bufferPostingDetailRepository.selectById(6L)).thenReturn(detail);

        BufferPostingEngineDomainService.BatchPostingResult result =
                bufferPostingEngineDomainService.executeSinglePosting(accountingDate, 50);

        assertThat(result.getFailedCount()).isEqualTo(1);

        // 校验：重试执行失败，调用 incrementRetryCount，但传入的 startTimeToSet 为 null（即不覆盖库中原有时间）
        verify(bufferPostingDetailRepository).incrementRetryCount(eq(6L), contains("余额不足"), isNull());
    }

    @Test
    @DisplayName("单笔过账失败（达到最大重试次数 3 次）：流转为 FAILED，不再继续重试")
    void executeSinglePosting_failure_exceedsMaxRetry_marksFailed() {
        String accountNo = "INNER10030102001";
        LocalDate accountingDate = LocalDate.of(2026, 10, 21);
        LocalDateTime firstStartTime = LocalDateTime.of(2026, 10, 21, 10, 0, 0);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo("V202610210001")
                .setEntryId("E001")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("4236.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(2) // 当前是第 2 次，本次失败即达第 3 次
                .setStartTime(firstStartTime);
        detail.setId(6L);

        when(bufferPostingDetailRepository.selectPendingByCondition(accountingDate, BufferModeEnum.ASYNC_SINGLE.getCode(), BufferStatusEnum.PENDING.getCode(), 50))
                .thenReturn(List.of(detail));

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1003")
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(BigDecimal.ZERO);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(subjectRepository.selectByCode("1003")).thenReturn(new AccountSubjectPO().setDebitCredit(SubjectBalanceDirectionEnum.CREDIT));
        when(bufferPostingDetailRepository.selectById(6L)).thenReturn(detail);

        BufferPostingEngineDomainService.BatchPostingResult result =
                bufferPostingEngineDomainService.executeSinglePosting(accountingDate, 50);

        assertThat(result.getFailedCount()).isEqualTo(1);

        // 校验：达到 3 次，调用 updateToFailed 将状态置为 FAILED，retryCount 置为 3
        verify(bufferPostingDetailRepository).updateToFailed(eq(6L), contains("已达最大重试次数(3)"), eq(3), isNull());
    }

    @Test
    @DisplayName("人工重试/补偿：对处于 FAILED 且达到重试上限的明细执行重试，成功重置状态并入账")
    void processSingleDetail_manualRetryOnFailed_resetsAndSucceeds() {
        String accountNo = "10010001";
        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo("V202610130001")
                .setEntryId("E001")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.DEBIT)
                .setAmount(new BigDecimal("100.00"))
                .setAccountingDate(LocalDate.of(2026, 10, 13))
                .setStatus(BufferStatusEnum.FAILED)
                .setRetryCount(3);
        detail.setId(100L);

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("1001")
                .setBalance(new BigDecimal("1000.00"));

        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.DEBIT)
                .setBalance(new BigDecimal("1000.00"));

        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(bufferPostingDetailRepository.selectById(100L)).thenReturn(detail);

        AccountingVoucherEntryPO entry = new AccountingVoucherEntryPO();
        entry.setEntryId("E001");
        entry.setStatus(VoucherEntryStatusEnum.PENDING);
        when(accountingVoucherRepository.selectEntryByVoucherNoAndEntryId("V202610130001", "E001")).thenReturn(entry);

        // 人工重试执行
        bufferPostingEngineDomainService.processSingleDetail(detail, true);

        // 校验 1：触发 resetForRetry 重置明细
        verify(bufferPostingDetailRepository).resetForRetry(100L);
        assertThat(detail.getStatus()).isEqualTo(BufferStatusEnum.PENDING);
        assertThat(detail.getRetryCount()).isEqualTo(0);

        // 校验 2：过账成功并更新为 SUCCESS
        verify(bufferPostingDetailRepository).updateToSuccess(eq(100L), any(LocalDateTime.class), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("缓冲分录过账后若仍有未过账非缓冲分录，凭证必须保持过账中")
    void processSingleDetail_whenNonBufferEntryStillPending_shouldKeepVoucherPosting() {
        String accountNo = "INNER10030104002";
        String voucherNo = "PAY20261225000032";
        LocalDate accountingDate = LocalDate.of(2026, 12, 25);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo(voucherNo)
                .setEntryId("ENT202612251453144110001")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.CREDIT)
                .setAmount(new BigDecimal("1440.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(0);
        detail.setId(79L);

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("10030104")
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(new BigDecimal("18982800.00"));
        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(new BigDecimal("18982800.00"));

        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(bufferPostingDetailRepository.selectById(79L)).thenReturn(detail);
        when(subjectRepository.selectByCode("10030104"))
                .thenReturn(new AccountSubjectPO().setDebitCredit(SubjectBalanceDirectionEnum.CREDIT));

        AccountingVoucherEntryPO bufferEntry = new AccountingVoucherEntryPO();
        bufferEntry.setEntryId("ENT202612251453144110001");
        bufferEntry.setBuffered(1);
        bufferEntry.setStatus(VoucherEntryStatusEnum.PENDING);
        when(accountingVoucherRepository.selectEntryByVoucherNoAndEntryId(voucherNo, "ENT202612251453144110001"))
                .thenReturn(bufferEntry);

        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.POSTING);
        when(accountingVoucherRepository.selectByVoucherNo(voucherNo)).thenReturn(voucher);

        AccountingVoucherEntryPO postedBufferEntry = new AccountingVoucherEntryPO();
        postedBufferEntry.setEntryId("ENT202612251453144110001");
        postedBufferEntry.setBuffered(1);
        postedBufferEntry.setStatus(VoucherEntryStatusEnum.POSTED);
        AccountingVoucherEntryPO pendingDebitEntry = new AccountingVoucherEntryPO();
        pendingDebitEntry.setEntryId("ENT202612251453144100001");
        pendingDebitEntry.setBuffered(0);
        pendingDebitEntry.setStatus(VoucherEntryStatusEnum.PENDING);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo))
                .thenReturn(List.of(pendingDebitEntry, postedBufferEntry));

        bufferPostingEngineDomainService.processSingleDetail(detail);

        assertThat(voucher.getStatus()).isEqualTo(VoucherStatusEnum.POSTING);
        verify(accountingVoucherRepository, never()).updateById(voucher);
    }

    @Test
    @DisplayName("全部分录都已过账后，缓冲过账才把凭证更新为已过账")
    void processSingleDetail_whenAllEntriesPosted_shouldMarkVoucherPosted() {
        String accountNo = "INNER10030104002";
        String voucherNo = "PAY20261225000099";
        LocalDate accountingDate = LocalDate.of(2026, 12, 25);

        BufferPostingDetailPO detail = new BufferPostingDetailPO()
                .setVoucherNo(voucherNo)
                .setEntryId("ENT_BUFFER_OK")
                .setAccountNo(accountNo)
                .setDebitCredit(DebitCreditEnum.CREDIT)
                .setAmount(new BigDecimal("1440.00"))
                .setAccountingDate(accountingDate)
                .setStatus(BufferStatusEnum.PENDING)
                .setRetryCount(0);
        detail.setId(80L);

        AccountPO account = new AccountPO()
                .setAccountNo(accountNo)
                .setSubjectCode("10030104")
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(new BigDecimal("18982800.00"));
        SubAccountPO subAccount = new SubAccountPO()
                .setAccountNo(accountNo)
                .setBalanceType(BalanceTypeEnum.AVAILABLE)
                .setBalanceDirection(BalanceDirectionEnum.CREDIT)
                .setBalance(new BigDecimal("18982800.00"));

        when(accountRepository.selectByAccountNo(accountNo)).thenReturn(account);
        when(subAccountRepository.selectByAccountNoAndType(accountNo, BalanceTypeEnum.AVAILABLE.getCode())).thenReturn(subAccount);
        when(bufferPostingDetailRepository.selectById(80L)).thenReturn(detail);
        when(subjectRepository.selectByCode("10030104"))
                .thenReturn(new AccountSubjectPO().setDebitCredit(SubjectBalanceDirectionEnum.CREDIT));

        AccountingVoucherEntryPO bufferEntry = new AccountingVoucherEntryPO();
        bufferEntry.setEntryId("ENT_BUFFER_OK");
        bufferEntry.setBuffered(1);
        bufferEntry.setStatus(VoucherEntryStatusEnum.PENDING);
        when(accountingVoucherRepository.selectEntryByVoucherNoAndEntryId(voucherNo, "ENT_BUFFER_OK"))
                .thenReturn(bufferEntry);

        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.POSTING);
        when(accountingVoucherRepository.selectByVoucherNo(voucherNo)).thenReturn(voucher);

        AccountingVoucherEntryPO postedDebitEntry = new AccountingVoucherEntryPO();
        postedDebitEntry.setEntryId("ENT_DEBIT_OK");
        postedDebitEntry.setBuffered(0);
        postedDebitEntry.setStatus(VoucherEntryStatusEnum.POSTED);
        AccountingVoucherEntryPO postedBufferEntry = new AccountingVoucherEntryPO();
        postedBufferEntry.setEntryId("ENT_BUFFER_OK");
        postedBufferEntry.setBuffered(1);
        postedBufferEntry.setStatus(VoucherEntryStatusEnum.POSTED);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo))
                .thenReturn(List.of(postedDebitEntry, postedBufferEntry));

        bufferPostingEngineDomainService.processSingleDetail(detail);

        assertThat(voucher.getStatus()).isEqualTo(VoucherStatusEnum.POSTED);
        verify(accountingVoucherRepository).updateById(voucher);
    }
}
