package com.kltb.accounting.core.application.service;

import com.kltb.accounting.api.constant.ResultCode;
import com.kltb.accounting.api.request.PostingExecuteRequest;
import com.kltb.accounting.api.response.PostingExecuteResponse;
import com.kltb.accounting.core.application.assembler.PostingAssembler;
import com.kltb.accounting.core.domain.enums.AccountStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.domain.service.AsyncPostingDomainService;
import com.kltb.accounting.core.domain.service.PostingDomainService;
import com.kltb.accounting.core.domain.service.RollbackDomainService;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherEntryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.LocalMessagePO;
import com.kltb.accounting.core.infrastructure.persistence.entity.TransactionPO;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.TransactionRepository;
import com.kltb.accounting.core.infrastructure.redis.DistributedLockTemplate;
import com.kltb.accounting.core.shared.exception.AccountException;
import com.kltb.accounting.core.shared.exception.ServiceException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PostingApplicationServiceTest {

    @Mock
    private PostingDomainService postingDomainService;

    @Mock
    private AsyncPostingDomainService asyncPostingDomainService;

    @Mock
    private com.kltb.accounting.core.domain.service.VoucheringDomainService voucheringDomainService;

    @Mock
    private RollbackDomainService rollbackDomainService;

    @Mock
    private AccountingVoucherRepository accountingVoucherRepository;

    @Mock
    private TransactionRepository transactionRepository;

    @Mock
    private AccountRepository accountRepository;

    @Mock
    private com.kltb.accounting.core.infrastructure.persistence.repository.AccountDetailRepository accountDetailRepository;

    @Mock
    private com.kltb.accounting.core.infrastructure.config.MessagingFeatureProperties messagingFeatureProperties;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private DistributedLockTemplate distributedLockTemplate;

    @Spy
    private PostingAssembler assembler = new PostingAssembler();

    @InjectMocks
    private PostingApplicationService postingApplicationService;

    @BeforeEach
    void setUp() {
        lenient().when(distributedLockTemplate.execute(anyString(), anyLong(), anyLong(), any()))
                .thenAnswer(invocation -> {
                    java.util.function.Supplier<?> action = invocation.getArgument(3);
                    return action.get();
                });

        lenient().when(transactionTemplate.execute(any()))
                .thenAnswer(invocation -> {
                    TransactionCallback<?> callback = invocation.getArgument(0);
                    return callback.doInTransaction(mock(TransactionStatus.class));
                });

        lenient().when(rollbackDomainService.isRetryable(any())).thenReturn(false);
        lenient().when(accountDetailRepository.selectByVoucherNo(anyString())).thenReturn(Collections.emptyList());
        lenient().when(accountingVoucherRepository.claimForPosting(anyString())).thenReturn(1);
        lenient().doCallRealMethod().when(voucheringDomainService)
                .validateRecordAmountMatchesVoucherEntries(any(), any());
    }

    private void matchAmount(AccountingVoucherPO voucher, AccountingVoucherEntryPO debit, AccountingVoucherEntryPO credit) {
        java.math.BigDecimal amount = new java.math.BigDecimal("100");
        voucher.setAmount(amount);
        debit.setAmount(amount);
        debit.setDebitCredit(com.kltb.accounting.core.domain.enums.DebitCreditEnum.DEBIT);
        credit.setAmount(amount);
        credit.setDebitCredit(com.kltb.accounting.core.domain.enums.DebitCreditEnum.CREDIT);
    }

    @Test
    @DisplayName("executePosting: 批量一次性查询账户成功并执行过账")
    void executePosting_batchQueryAccounts_success() {
        String voucherNo = "VOUCHER001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.PENDING);
        voucher.setTxnNo("TXN001");

        AccountingVoucherEntryPO entry1 = new AccountingVoucherEntryPO();
        entry1.setEntryId("ENTRY001");
        entry1.setVoucherNo(voucherNo);
        entry1.setAccountNo("ACC001");
        entry1.setUnilateral(1); // 实时
        entry1.setBuffered(0);

        AccountingVoucherEntryPO entry2 = new AccountingVoucherEntryPO();
        entry2.setEntryId("ENTRY002");
        entry2.setVoucherNo(voucherNo);
        entry2.setAccountNo("ACC002");
        entry2.setUnilateral(1); // 实时
        entry2.setBuffered(0);
        matchAmount(voucher, entry1, entry2);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(entry1, entry2));

        AccountPO acc1 = new AccountPO();
        acc1.setAccountNo("ACC001");
        acc1.setStatus(AccountStatusEnum.NORMAL);

        AccountPO acc2 = new AccountPO();
        acc2.setAccountNo("ACC002");
        acc2.setStatus(AccountStatusEnum.NORMAL);

        when(accountRepository.selectByAccountNos(List.of("ACC001", "ACC002"))).thenReturn(List.of(acc1, acc2));

        TransactionPO txn = new TransactionPO();
        txn.setTxnNo("TXN001");
        when(transactionRepository.selectByTxnNo("TXN001")).thenReturn(txn);

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);
        req.setOperatorName("admin");

        PostingExecuteResponse response = postingApplicationService.executePosting(req);

        assertThat(response).isNotNull();
        // 关键验证：批量查询方法被调用 1 次，入参为 [ACC001, ACC002]
        verify(accountRepository, times(1)).selectByAccountNos(List.of("ACC001", "ACC002"));
        // 验证不再循环逐个调用 selectByAccountNo
        verify(accountRepository, never()).selectByAccountNo(anyString());
        verify(postingDomainService, times(1)).executeRealTimePosting(eq(voucher), anyList());
    }

    @Test
    @DisplayName("executePosting: 账户不存在时抛出 ACCOUNT_NOT_FOUND 异常")
    void executePosting_accountNotFound_throwsException() {
        String voucherNo = "VOUCHER001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.PENDING);

        AccountingVoucherEntryPO entry1 = new AccountingVoucherEntryPO();
        entry1.setEntryId("ENTRY001");
        entry1.setVoucherNo(voucherNo);
        entry1.setAccountNo("ACC001");
        AccountingVoucherEntryPO entry2 = new AccountingVoucherEntryPO();
        entry2.setEntryId("ENTRY002");
        entry2.setAccountNo("ACC001");
        matchAmount(voucher, entry1, entry2);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(entry1, entry2));

        // 批量查询返回空列表，表示 ACC001 并不存在
        when(accountRepository.selectByAccountNos(List.of("ACC001"))).thenReturn(Collections.emptyList());

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);

        assertThatThrownBy(() -> postingApplicationService.executePosting(req))
                .isInstanceOf(AccountException.class)
                .hasMessageContaining("账户不存在");
    }

    @Test
    @DisplayName("executePosting: 账户状态冻结时抛出 ACCOUNT_FROZEN 异常")
    void executePosting_accountFrozen_throwsException() {
        String voucherNo = "VOUCHER001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.PENDING);

        AccountingVoucherEntryPO entry1 = new AccountingVoucherEntryPO();
        entry1.setEntryId("ENTRY001");
        entry1.setVoucherNo(voucherNo);
        entry1.setAccountNo("ACC001");
        AccountingVoucherEntryPO entry2 = new AccountingVoucherEntryPO();
        entry2.setEntryId("ENTRY002");
        entry2.setAccountNo("ACC001");
        matchAmount(voucher, entry1, entry2);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(entry1, entry2));

        AccountPO acc1 = new AccountPO();
        acc1.setAccountNo("ACC001");
        acc1.setStatus(AccountStatusEnum.FROZEN);

        when(accountRepository.selectByAccountNos(List.of("ACC001"))).thenReturn(List.of(acc1));

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);

        assertThatThrownBy(() -> postingApplicationService.executePosting(req))
                .isInstanceOf(AccountException.class)
                .hasMessageContaining("冻结");
    }

    @Test
    @DisplayName("executePosting: 分录缺少 accountNo 时抛出 PARAM_ERROR 异常")
    void executePosting_entryMissingAccountNo_throwsException() {
        String voucherNo = "VOUCHER001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.PENDING);

        AccountingVoucherEntryPO entry1 = new AccountingVoucherEntryPO();
        entry1.setEntryId("ENTRY001");
        entry1.setVoucherNo(voucherNo);
        entry1.setAccountNo(null);
        AccountingVoucherEntryPO entry2 = new AccountingVoucherEntryPO();
        entry2.setEntryId("ENTRY002");
        entry2.setAccountNo("ACC001");
        matchAmount(voucher, entry1, entry2);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(entry1, entry2));

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);

        assertThatThrownBy(() -> postingApplicationService.executePosting(req))
                .isInstanceOf(AccountException.class)
                .hasMessageContaining("未关联有效分户账号");
    }

    @Test
    @DisplayName("executePosting: 凭证不存在时抛出 VOUCHER_NOT_FOUND 异常")
    void executePosting_voucherNotFound_throwsException() {
        when(accountingVoucherRepository.selectByVoucherNoSimple("UNKNOWN")).thenReturn(null);

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo("UNKNOWN");

        assertThatThrownBy(() -> postingApplicationService.executePosting(req))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("凭证不存在");
    }

    @Test
    @DisplayName("executePosting: 凭证已过账时幂等返回，不再抢占")
    void executePosting_voucherStatusIllegal_throwsException() {
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo("VOUCHER001");
        voucher.setStatus(VoucherStatusEnum.POSTED);

        when(accountingVoucherRepository.selectByVoucherNoSimple("VOUCHER001")).thenReturn(voucher);

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo("VOUCHER001");

        assertThatCode(() -> postingApplicationService.executePosting(req))
                .doesNotThrowAnyException();
        verify(accountingVoucherRepository, never()).claimForPosting(anyString());
    }

    @Test
    @DisplayName("executePosting: 包含异步分录时，事务内保存本地消息并在事务提交后主动投递 MQ 消息")
    void executePosting_withAsyncEntries_shouldWriteLocalMessageAndSendMQAfterCommit() {
        String voucherNo = "VOUCHER_ASYNC_001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.PENDING);
        voucher.setTxnNo("TXN_ASYNC_001");

        AccountingVoucherEntryPO realEntry = new AccountingVoucherEntryPO();
        realEntry.setEntryId("ENTRY_REAL");
        realEntry.setVoucherNo(voucherNo);
        realEntry.setAccountNo("ACC_001");
        realEntry.setUnilateral(1); // 实时
        realEntry.setBuffered(0);

        AccountingVoucherEntryPO asyncEntry = new AccountingVoucherEntryPO();
        asyncEntry.setEntryId("ENTRY_ASYNC");
        asyncEntry.setVoucherNo(voucherNo);
        asyncEntry.setAccountNo("ACC_002");
        asyncEntry.setUnilateral(0); // 异步
        asyncEntry.setBuffered(0);
        matchAmount(voucher, realEntry, asyncEntry);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(realEntry, asyncEntry));

        AccountPO acc1 = new AccountPO().setAccountNo("ACC_001").setStatus(AccountStatusEnum.NORMAL);
        AccountPO acc2 = new AccountPO().setAccountNo("ACC_002").setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNos(List.of("ACC_001", "ACC_002"))).thenReturn(List.of(acc1, acc2));

        TransactionPO txn = new TransactionPO().setTxnNo("TXN_ASYNC_001");
        when(transactionRepository.selectByTxnNo("TXN_ASYNC_001")).thenReturn(txn);

        LocalMessagePO generatedMsg = new LocalMessagePO()
                .setMessageId("MSG_ASYNC_100")
                .setTopic("posting_topic")
                .setTag("POSTING_ENTRY")
                .setBusinessKey("ENTRY_ASYNC");
        when(asyncPostingDomainService.writeAsyncPostingMessage(eq(asyncEntry), eq(voucher))).thenReturn(generatedMsg);

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);
        req.setOperatorName("admin");

        PostingExecuteResponse response = postingApplicationService.executePosting(req);

        assertThat(response).isNotNull();

        // 1. 验证实时分录执行实时过账
        verify(postingDomainService, times(1)).executeRealTimePosting(eq(voucher), anyList());

        // 2. 验证异步分录在事务内写入本地消息
        verify(asyncPostingDomainService, times(1)).writeAsyncPostingMessage(eq(asyncEntry), eq(voucher));

        // 3. 验证主事务提交后立即主动投递 MQ 消息
        ArgumentCaptor<List<LocalMessagePO>> msgListCaptor = ArgumentCaptor.forClass(List.class);
        verify(asyncPostingDomainService, times(1)).sendAsyncPostingMessages(msgListCaptor.capture());
        assertThat(msgListCaptor.getValue()).containsExactly(generatedMsg);

        // 4. 验证凭证状态保持 POSTING (2)，事务状态保持不变（未提前置为 SUCCESS）
        assertThat(voucher.getStatus()).isEqualTo(VoucherStatusEnum.POSTING);
        verify(transactionRepository, never()).updateStatusByTxnNo(anyString(), eq(com.kltb.accounting.core.domain.enums.TransactionStatusEnum.SUCCESS), any(), any());
    }

    @Test
    @DisplayName("executePosting: 已有本地消息的未过账分录在当前事务补记，不再插入消息")
    void executePosting_existingMessage_shouldReplayUnpostedEntry() {
        String voucherNo = "PAY20261216000025";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.FAILED);
        voucher.setTxnNo("TXN_RETRY");
        voucher.setVersion(4);

        AccountingVoucherEntryPO posted = new AccountingVoucherEntryPO();
        posted.setEntryId("ENT_POSTED");
        posted.setVoucherNo(voucherNo);
        posted.setAccountNo("ACC_OUT");
        posted.setUnilateral(0);
        posted.setBuffered(0);
        posted.setStatus(com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.POSTED);

        AccountingVoucherEntryPO pending = new AccountingVoucherEntryPO();
        pending.setEntryId("ENT_PENDING");
        pending.setVoucherNo(voucherNo);
        pending.setAccountNo("ACC_INNER");
        pending.setUnilateral(0);
        pending.setBuffered(0);
        pending.setStatus(com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.FAILED);
        matchAmount(voucher, posted, pending);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(posted, pending));
        when(accountRepository.selectByAccountNos(List.of("ACC_INNER", "ACC_OUT"))).thenReturn(List.of(
                new AccountPO().setAccountNo("ACC_INNER").setStatus(AccountStatusEnum.NORMAL),
                new AccountPO().setAccountNo("ACC_OUT").setStatus(AccountStatusEnum.NORMAL)));
        when(transactionRepository.selectByTxnNo("TXN_RETRY")).thenReturn(new TransactionPO().setTxnNo("TXN_RETRY"));
        when(asyncPostingDomainService.hasPostingMessage("ENT_PENDING")).thenReturn(true);
        com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO detail =
                new com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO();
        detail.setEntryId("ENT_POSTED");
        when(accountDetailRepository.selectByVoucherNo(voucherNo)).thenReturn(List.of(detail));

        PostingExecuteRequest req = new PostingExecuteRequest();
        req.setVoucherNo(voucherNo);

        postingApplicationService.executePosting(req);

        ArgumentCaptor<List<AccountingVoucherEntryPO>> entriesCaptor = ArgumentCaptor.forClass(List.class);
        verify(postingDomainService).executeRealTimePosting(eq(voucher), entriesCaptor.capture());
        assertThat(entriesCaptor.getValue()).containsExactly(pending);
        verify(asyncPostingDomainService).confirmOpenAttempts(List.of("ENT_PENDING"));
        verify(asyncPostingDomainService, never()).writeAsyncPostingMessage(any(), any());
        verify(asyncPostingDomainService, never()).sendAsyncPostingMessages(anyList());
        assertThat(voucher.getStatus()).isEqualTo(VoucherStatusEnum.POSTED);
        assertThat(voucher.getVersion()).isEqualTo(5);
        verify(accountingVoucherRepository).updateById(voucher);
    }

    @Test
    @DisplayName("resumePartialPosting: 过账中只补未入账分录，并推进凭证为已过账")
    void resumePartialPosting_shouldPostOnlyPendingEntry() {
        String voucherNo = "PAY20261216000001";
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo(voucherNo);
        voucher.setStatus(VoucherStatusEnum.POSTING);
        voucher.setTxnNo("TXN_PART");
        voucher.setVersion(3);

        AccountingVoucherEntryPO posted = new AccountingVoucherEntryPO();
        posted.setEntryId("ENT_POSTED");
        posted.setAccountNo("ACC_OUT");
        posted.setBuffered(0);
        posted.setStatus(com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.POSTED);
        AccountingVoucherEntryPO pending = new AccountingVoucherEntryPO();
        pending.setEntryId("ENT_PENDING");
        pending.setAccountNo("ACC_INNER");
        pending.setBuffered(0);
        pending.setStatus(com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum.PENDING);
        matchAmount(voucher, posted, pending);

        when(accountingVoucherRepository.selectByVoucherNoSimple(voucherNo)).thenReturn(voucher);
        when(accountingVoucherRepository.selectReversalByOrig(voucherNo)).thenReturn(Collections.emptyList());
        when(accountingVoucherRepository.selectEntriesByVoucherNo(voucherNo)).thenReturn(List.of(posted, pending));
        com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO detail =
                new com.kltb.accounting.core.infrastructure.persistence.entity.AccountDetailPO();
        detail.setEntryId("ENT_POSTED");
        when(accountDetailRepository.selectByVoucherNo(voucherNo)).thenReturn(List.of(detail));

        boolean resumed = postingApplicationService.resumePartialPosting(voucherNo);

        assertThat(resumed).isTrue();
        ArgumentCaptor<List<AccountingVoucherEntryPO>> entriesCaptor = ArgumentCaptor.forClass(List.class);
        verify(postingDomainService).executeRealTimePosting(eq(voucher), entriesCaptor.capture());
        assertThat(entriesCaptor.getValue()).containsExactly(pending);
        verify(accountingVoucherRepository, never()).claimForPosting(anyString());
        assertThat(voucher.getStatus()).isEqualTo(VoucherStatusEnum.POSTED);
        assertThat(voucher.getVersion()).isEqualTo(3);
        verify(transactionRepository).updateStatusByTxnNo(eq("TXN_PART"),
                eq(com.kltb.accounting.core.domain.enums.TransactionStatusEnum.SUCCESS), any(), any());
    }
}
