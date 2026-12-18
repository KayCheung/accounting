package com.kltb.accounting.core.domain.service;

import com.kltb.accounting.api.response.TransferPreviewResponse;
import com.kltb.accounting.core.domain.enums.*;
import com.kltb.accounting.core.infrastructure.account.BusinessNoGenerator;
import com.kltb.accounting.core.infrastructure.cache.AccountingDateCache;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountBalancePO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountSubjectPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.PeriodEndTransferRulePO;
import com.kltb.accounting.core.infrastructure.persistence.repository.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PeriodEndTransferDomainServiceTest {

    @Mock
    private PeriodEndTransferRuleRepository ruleRepository;

    @Mock
    private PeriodEndTransferRecordRepository recordRepository;

    @Mock
    private AccountBalanceRepository accountBalanceRepository;

    @Mock
    private AccountingVoucherRepository voucherRepository;

    @Mock
    private SubjectRepository subjectRepository;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private BusinessNoGenerator businessNoGenerator;

    @Mock
    private AccountRepository accountRepository;

    @Mock
    private AccountOpeningDomainService accountOpeningDomainService;

    @Mock
    private PostingDomainService postingDomainService;

    @Mock
    private EodDomainService eodDomainService;

    @Mock
    private AccountingDateCache accountingDateCache;

    @InjectMocks
    private PeriodEndTransferDomainService transferDomainService;


    @Test
    @DisplayName("期末结转试算预览：只读计算，匹配账户生成借贷平衡预览分录")
    void previewTransfer_success_balanced() {
        LocalDate date = LocalDate.of(2026, 10, 8);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_PROFIT");
        rule.setRuleName("主营业务收入损益结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("60*");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT); // 贷方余额转借方
        rule.setStatus(AvailableStatusEnum.ENABLED);

        when(ruleRepository.selectEnabledRules(any())).thenReturn(List.of(rule));
        when(ruleRepository.findByRuleCode("TR_REV_PROFIT")).thenReturn(rule);

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(date);
        balance.setSubjectCode("600101");
        balance.setAccountNo("ACT600101001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("1000.00"));

        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of(balance));

        AccountSubjectPO targetSubject = new AccountSubjectPO();
        targetSubject.setSubjectCode("410301");
        targetSubject.setSubjectName("本年利润");
        when(subjectRepository.selectByCode("410301")).thenReturn(targetSubject);

        AccountSubjectPO srcSubject = new AccountSubjectPO();
        srcSubject.setSubjectCode("600101");
        srcSubject.setSubjectName("主营业务收入-通用");
        when(subjectRepository.selectByCode("600101")).thenReturn(srcSubject);

        TransferPreviewResponse preview = transferDomainService.previewTransfer(date, "TR_REV_PROFIT", null);

        assertThat(preview).isNotNull();
        assertThat(preview.getAccountingDate()).isEqualTo(date);
        assertThat(preview.getTotalRules()).isEqualTo(1);
        assertThat(preview.getActiveRules()).isEqualTo(1);
        assertThat(preview.getGrandTotalAmount()).isEqualByComparingTo("1000.00");
        assertThat(preview.isAllBalanced()).isTrue();
        assertThat(preview.getRulePreviews()).hasSize(1);
        assertThat(preview.getRulePreviews().get(0).getEntries()).hasSize(2);
    }

    @Test
    @DisplayName("期末结转执行：同日同规则已执行过且未强制重试时，幂等跳过")
    void executeTransfer_idempotentSkip() {
        LocalDate date = LocalDate.of(2026, 10, 8);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_PROFIT");
        rule.setStatus(AvailableStatusEnum.ENABLED);

        when(ruleRepository.findByRuleCode("TR_REV_PROFIT")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_PROFIT")).thenReturn(true);

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_PROFIT", null, false);

        assertThat(results).isEmpty();
        verify(transactionTemplate, never()).execute(any());
    }

    @Test
    @DisplayName("期末结转执行：正常执行生成凭证并冲销源余额")
    @SuppressWarnings("unchecked")
    void executeTransfer_success() {
        LocalDate date = LocalDate.of(2026, 10, 8);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_PROFIT");
        rule.setRuleName("主营业务收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("60*");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);

        when(ruleRepository.findByRuleCode("TR_REV_PROFIT")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_PROFIT")).thenReturn(false);
        when(businessNoGenerator.generateTransferNo(date)).thenReturn("TRN20261008001");
        when(businessNoGenerator.generateVoucherNo("PET", date)).thenReturn("PET20261008001");
        when(businessNoGenerator.generateEntryId()).thenReturn("ENT001", "ENT002");

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(date);
        balance.setSubjectCode("6001");
        balance.setAccountNo("ACT6001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setDebitAmount(BigDecimal.ZERO);
        balance.setCreditAmount(new BigDecimal("2000.00"));
        balance.setEndBalance(new BigDecimal("2000.00"));

        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of(balance));

        AccountPO targetAcc = new AccountPO();
        targetAcc.setAccountNo("INNER410301001");
        targetAcc.setOwnerId("INNER");
        targetAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAcc));

        AccountPO srcAcc = new AccountPO();
        srcAcc.setAccountNo("ACT6001");
        srcAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT6001")).thenReturn(srcAcc);

        AccountSubjectPO targetSubject = new AccountSubjectPO();
        targetSubject.setSubjectCode("410301");
        targetSubject.setSubjectName("本年利润");
        targetSubject.setDebitCredit(SubjectBalanceDirectionEnum.CREDIT);
        when(subjectRepository.selectByCode("410301")).thenReturn(targetSubject);

        when(eodDomainService.calculateDailyBalances(date)).thenReturn(List.of(balance));

        // 模拟 transactionTemplate.execute 直接执行回调
        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_PROFIT", null, false);

        assertThat(results).hasSize(1);
        PeriodEndTransferDomainService.TransferRuleResult r = results.get(0);
        assertThat(r.getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        assertThat(r.getVoucherNo()).isEqualTo("PET20261008001");
        assertThat(r.getTotalAmount()).isEqualByComparingTo("2000.00");

        // 验证真实分户过账与分录落库
        verify(voucherRepository).insert(argThat(v ->
                "PERIOD_END".equals(v.getVoucherType())
                        && "PERIOD_END_TRANSFER".equals(v.getTradingCode())
                        && "INTERNAL".equals(v.getPayChannel())
                        && "EOD".equals(v.getBusinessCode())));
        verify(voucherRepository, times(2)).insertEntry(any());
        verify(postingDomainService).executeRealTimePosting(any(), anyList());
        verify(eodDomainService).calculateDailyBalances(date);
        verify(accountBalanceRepository).batchUpsert(anyList());
        verify(recordRepository).insert(any());
    }

    @Test
    @DisplayName("历史期末补偿：补偿失败时落库失败记录并上报失败结果，不影响任务后续规则")
    @SuppressWarnings("unchecked")
    void executeAutoTransfer_catchUpFailureRecordsFailResult() {
        LocalDate currentDate = LocalDate.of(2026, 11, 3);
        LocalDate lastMonthEnd = LocalDate.of(2026, 10, 31);

        PeriodEndTransferRulePO monthlyRule = new PeriodEndTransferRulePO();
        monthlyRule.setRuleCode("TR_REV_GUARANTEE");
        monthlyRule.setRuleName("担保费收入月末结转");
        monthlyRule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        monthlyRule.setSourceSubjectCode("602101");
        monthlyRule.setTargetSubjectCode("410301");
        monthlyRule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        monthlyRule.setStatus(AvailableStatusEnum.ENABLED);
        monthlyRule.setAutoTransfer(true);
        monthlyRule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(monthlyRule));
        when(recordRepository.existsSuccessfulTransfer(any(), any())).thenReturn(false);
        when(businessNoGenerator.generateTransferNo(lastMonthEnd)).thenReturn("TRN20261031001", "TRN20261031002");
        when(businessNoGenerator.generateVoucherNo("PET", lastMonthEnd)).thenReturn("PET20261031001");
        when(businessNoGenerator.generateTxnNo(lastMonthEnd)).thenReturn("TXN20261031001");

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(lastMonthEnd);
        balance.setSubjectCode("602101");
        balance.setAccountNo("ACT602101001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("500.00"));
        when(accountBalanceRepository.selectByDate(lastMonthEnd)).thenReturn(List.of(balance));

        AccountPO targetAcc = new AccountPO();
        targetAcc.setAccountNo("INNER410301001");
        targetAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAcc));

        AccountPO srcAcc = new AccountPO();
        srcAcc.setAccountNo("ACT602101001");
        srcAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT602101001")).thenReturn(srcAcc);

        // 凭证落库直接抛异常，模拟 trading_code NOT NULL 等数据库约束失败
        doThrow(new RuntimeException("Field 'trading_code' doesn't have a default value"))
                .when(voucherRepository).insert(any());

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        when(ruleRepository.selectAutoTriggerableRules(currentDate, null)).thenReturn(List.of());

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(currentDate, null);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.FAILED);
        // 失败记录归属原历史期末 2026-10-31，且失败原因未超列长度
        verify(recordRepository).insert(argThat(rec ->
                rec.getStatus() == TransferRecordStatusEnum.FAILED
                        && rec.getAccountingDate().equals(lastMonthEnd)
                        && rec.getFailReason() != null
                        && rec.getFailReason().contains("trading_code")));
    }

    @Test
    @DisplayName("结转周期判定：isTriggerable 正确识别每日、月末、季末与年末")
    void periodCycle_isTriggerable_correct() {
        LocalDate nonMonthEnd = LocalDate.of(2026, 10, 8);
        LocalDate monthEndNormal = LocalDate.of(2026, 10, 31);
        LocalDate quarterEnd = LocalDate.of(2026, 9, 30);
        LocalDate yearEnd = LocalDate.of(2026, 12, 31);

        // DAILY: 任何日期均可触发
        assertThat(PeriodCycleEnum.DAILY.isTriggerable(nonMonthEnd)).isTrue();
        assertThat(PeriodCycleEnum.DAILY.isTriggerable(monthEndNormal)).isTrue();

        // MONTHLY: 仅月末触发
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(nonMonthEnd)).isFalse();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(monthEndNormal)).isTrue();

        // MONTHLY: 月末不固定为 30/31，2 月 28、闰年 2 月 29、小月 30 日均视为月末，29 日非闰年则不是月末
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2026, 2, 28))).isTrue();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2026, 2, 27))).isFalse();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2028, 2, 29))).isTrue();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2028, 2, 28))).isFalse();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2026, 4, 30))).isTrue();
        assertThat(PeriodCycleEnum.MONTHLY.isTriggerable(LocalDate.of(2026, 4, 29))).isFalse();

        // QUARTERLY/YEARLY: 季末与年末同样按自然月末推演（3-31 / 6-30 / 9-30 / 12-31）
        assertThat(PeriodCycleEnum.QUARTERLY.isTriggerable(LocalDate.of(2026, 6, 30))).isTrue();
        assertThat(PeriodCycleEnum.QUARTERLY.isTriggerable(LocalDate.of(2026, 6, 29))).isFalse();
        assertThat(PeriodCycleEnum.YEARLY.isTriggerable(LocalDate.of(2026, 12, 30))).isFalse();

        // QUARTERLY: 仅季末月末触发
        assertThat(PeriodCycleEnum.QUARTERLY.isTriggerable(nonMonthEnd)).isFalse();
        assertThat(PeriodCycleEnum.QUARTERLY.isTriggerable(monthEndNormal)).isFalse(); // 10月非季末
        assertThat(PeriodCycleEnum.QUARTERLY.isTriggerable(quarterEnd)).isTrue();     // 9月为季末

        // YEARLY: 仅年末 12-31 触发
        assertThat(PeriodCycleEnum.YEARLY.isTriggerable(monthEndNormal)).isFalse();
        assertThat(PeriodCycleEnum.YEARLY.isTriggerable(quarterEnd)).isFalse();
        assertThat(PeriodCycleEnum.YEARLY.isTriggerable(yearEnd)).isTrue();

        // MANUAL: 自动任务始终不可触发
        assertThat(PeriodCycleEnum.MANUAL.isTriggerable(yearEnd)).isFalse();
    }

    @Test
    @DisplayName("自动结转执行：仅执行 autoTransfer=true 且满足当前日期周期的规则")
    @SuppressWarnings("unchecked")
    void executeAutoTransfer_filterAutoAndCycle() {
        LocalDate date = LocalDate.of(2026, 10, 8);

        PeriodEndTransferRulePO dailyAutoRule = new PeriodEndTransferRulePO();
        dailyAutoRule.setRuleCode("RULE_DAILY");
        dailyAutoRule.setRuleName("每日结转规则");
        dailyAutoRule.setSourceSubjectCode("60*");
        dailyAutoRule.setStatus(AvailableStatusEnum.ENABLED);
        dailyAutoRule.setAutoTransfer(true);
        dailyAutoRule.setPeriodCycle(PeriodCycleEnum.DAILY);

        when(ruleRepository.selectAutoTriggerableRules(date, null)).thenReturn(List.of(dailyAutoRule));
        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of());

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(date, null);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getRuleCode()).isEqualTo("RULE_DAILY");
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        verify(ruleRepository).selectAutoTriggerableRules(date, null);
    }

    @Test
    @DisplayName("自动结转执行：跨天自动补偿（Catch-Up）——在非月末自动检测上月末漏结并以原月末日期补齐凭证")
    @SuppressWarnings("unchecked")
    void executeAutoTransfer_catchUpMissedMonthEnd_success() {
        // 当前会计日为 11月3日（非月末）
        LocalDate currentDate = LocalDate.of(2026, 11, 3);
        LocalDate lastMonthEnd = LocalDate.of(2026, 10, 31);

        PeriodEndTransferRulePO monthlyRule = new PeriodEndTransferRulePO();
        monthlyRule.setRuleCode("TR_REV_GUARANTEE");
        monthlyRule.setRuleName("担保费收入月末结转");
        monthlyRule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        monthlyRule.setSourceSubjectCode("602101");
        monthlyRule.setTargetSubjectCode("410301");
        monthlyRule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        monthlyRule.setStatus(AvailableStatusEnum.ENABLED);
        monthlyRule.setAutoTransfer(true);
        monthlyRule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        // 阶段 1 Catch-Up 扫描启用规则包含该月结规则
        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(monthlyRule));
        // 10月31日未成功结转（如之前失败或遗漏）
        when(recordRepository.existsSuccessfulTransfer(lastMonthEnd, "TR_REV_GUARANTEE")).thenReturn(false);

        // 10月31日有待结转余额 500.00
        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(lastMonthEnd);
        balance.setSubjectCode("602101");
        balance.setAccountNo("ACT_602101_001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("500.00"));
        when(accountBalanceRepository.selectByDate(lastMonthEnd)).thenReturn(List.of(balance));

        AccountPO targetAccount = new AccountPO();
        targetAccount.setAccountNo("INNER410301001");
        targetAccount.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAccount));

        AccountPO srcAccount = new AccountPO();
        srcAccount.setAccountNo("ACT_602101_001");
        srcAccount.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT_602101_001")).thenReturn(srcAccount);

        when(businessNoGenerator.generateTransferNo(lastMonthEnd)).thenReturn("TRN20261031001");
        when(businessNoGenerator.generateVoucherNo("PET", lastMonthEnd)).thenReturn("PET20261031001");
        when(businessNoGenerator.generateTxnNo(lastMonthEnd)).thenReturn("TXN20261031001");
        when(businessNoGenerator.generateEntryId()).thenReturn("ENT001", "ENT002");

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        // 阶段 2 当期 11-03 无常规触发规则
        when(ruleRepository.selectAutoTriggerableRules(currentDate, null)).thenReturn(List.of());

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(currentDate, null);

        assertThat(results).hasSize(1);
        PeriodEndTransferDomainService.TransferRuleResult catchUpRes = results.get(0);
        assertThat(catchUpRes.getRuleCode()).isEqualTo("TR_REV_GUARANTEE");
        assertThat(catchUpRes.getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        assertThat(catchUpRes.getTotalAmount()).isEqualByComparingTo(new BigDecimal("500.00"));

        // 验证关键点：生成的凭证日期与流水必须归属于原月末 2026-10-31，绝不污染 11 月
        verify(recordRepository).insert(argThat(rec ->
                rec.getAccountingDate().equals(lastMonthEnd) && rec.getRuleCode().equals("TR_REV_GUARANTEE")
        ));
        verify(voucherRepository).insert(argThat(v ->
                v.getAccountingDate().equals(lastMonthEnd) && v.getAmount().compareTo(new BigDecimal("500.00")) == 0
        ));
    }

    @Test
    @DisplayName("自动结转执行：跨天自动补偿（Catch-Up）——若上月末已成功结转，则自动幂等跳过")
    void executeAutoTransfer_catchUpSkippedWhenAlreadySuccess() {
        LocalDate currentDate = LocalDate.of(2026, 11, 3);
        LocalDate lastMonthEnd = LocalDate.of(2026, 10, 31);

        PeriodEndTransferRulePO monthlyRule = new PeriodEndTransferRulePO();
        monthlyRule.setRuleCode("TR_REV_GUARANTEE");
        monthlyRule.setStatus(AvailableStatusEnum.ENABLED);
        monthlyRule.setAutoTransfer(true);
        monthlyRule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(monthlyRule));
        // 10月31日已成功结转
        when(recordRepository.existsSuccessfulTransfer(lastMonthEnd, "TR_REV_GUARANTEE")).thenReturn(true);
        when(ruleRepository.selectAutoTriggerableRules(currentDate, null)).thenReturn(List.of());

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(currentDate, null);

        assertThat(results).isEmpty();
        verify(recordRepository, never()).insert(any());
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("自动结转执行：跨天自动补偿（Catch-Up）——若上月末之后已存在同规则成功结转，则跳过避免重复结转")
    void executeAutoTransfer_catchUpSkippedWhenLaterTransferExists() {
        LocalDate currentDate = LocalDate.of(2026, 12, 17);
        LocalDate lastMonthEnd = LocalDate.of(2026, 11, 30);

        PeriodEndTransferRulePO monthlyRule = new PeriodEndTransferRulePO();
        monthlyRule.setRuleCode("TR_REV_INTEREST");
        monthlyRule.setStatus(AvailableStatusEnum.ENABLED);
        monthlyRule.setAutoTransfer(true);
        monthlyRule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(monthlyRule));
        when(recordRepository.existsSuccessfulTransfer(lastMonthEnd, "TR_REV_INTEREST")).thenReturn(false);
        // 2026-12-09 已人工成功结转同一规则
        when(recordRepository.existsSuccessfulTransferBetween(lastMonthEnd, currentDate, "TR_REV_INTEREST")).thenReturn(true);
        when(ruleRepository.selectAutoTriggerableRules(currentDate, null)).thenReturn(List.of());

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(currentDate, null);

        assertThat(results).isEmpty();
        verify(accountBalanceRepository, never()).selectByDate(lastMonthEnd);
        verify(recordRepository, never()).insert(any());
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("历史期末补偿：月末/季末按自然日历推演（2月28、闰年2月29、季末3月31），不固定为30/31")
    void executeAutoTransfer_catchUpResolvesNaturalPeriodEnd() {
        PeriodEndTransferRulePO monthlyRule = new PeriodEndTransferRulePO();
        monthlyRule.setRuleCode("TR_MONTHLY");
        monthlyRule.setStatus(AvailableStatusEnum.ENABLED);
        monthlyRule.setAutoTransfer(true);
        monthlyRule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        PeriodEndTransferRulePO quarterlyRule = new PeriodEndTransferRulePO();
        quarterlyRule.setRuleCode("TR_QUARTERLY");
        quarterlyRule.setStatus(AvailableStatusEnum.ENABLED);
        quarterlyRule.setAutoTransfer(true);
        quarterlyRule.setPeriodCycle(PeriodCycleEnum.QUARTERLY);

        LocalDate feb2026End = LocalDate.of(2026, 2, 28);
        LocalDate feb2028End = LocalDate.of(2028, 2, 29);
        LocalDate mar2026End = LocalDate.of(2026, 3, 31);

        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(monthlyRule, quarterlyRule));
        // 默认视为历史期末均已成功结转，仅用于验证补偿日期解析结果，不触发真实补偿链路
        when(recordRepository.existsSuccessfulTransfer(any(), any())).thenReturn(true);
        when(ruleRepository.selectAutoTriggerableRules(any(), any())).thenReturn(List.of());

        // 非闰年 3 月初：上月末应为 2-28
        transferDomainService.executeAutoTransfer(LocalDate.of(2026, 3, 5), null);
        verify(recordRepository).existsSuccessfulTransfer(feb2026End, "TR_MONTHLY");

        // 闰年 3 月初：上月末应为 2-29
        transferDomainService.executeAutoTransfer(LocalDate.of(2028, 3, 5), null);
        verify(recordRepository).existsSuccessfulTransfer(feb2028End, "TR_MONTHLY");

        // 4 月初：上季末应为 3-31
        transferDomainService.executeAutoTransfer(LocalDate.of(2026, 4, 10), null);
        verify(recordRepository).existsSuccessfulTransfer(mar2026End, "TR_QUARTERLY");
    }

    @Test
    @DisplayName("期末结转执行：失败原因超长时按 fail_reason 列长度截断且不中断整批结转")
    @SuppressWarnings("unchecked")
    void executeTransfer_failReasonTruncated() {
        LocalDate date = LocalDate.of(2026, 10, 31);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_GUARANTEE");
        rule.setRuleName("担保费收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("602101");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);

        when(ruleRepository.findByRuleCode("TR_REV_GUARANTEE")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_GUARANTEE")).thenReturn(false);
        when(businessNoGenerator.generateTransferNo(date)).thenReturn("TRN20261031001");
        when(businessNoGenerator.generateVoucherNo("PET", date)).thenReturn("PET20261031001");
        when(businessNoGenerator.generateTxnNo(date)).thenReturn("TXN20261031001");

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(date);
        balance.setSubjectCode("602101");
        balance.setAccountNo("ACT602101001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("500.00"));
        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of(balance));

        AccountPO targetAcc = new AccountPO();
        targetAcc.setAccountNo("INNER410301001");
        targetAcc.setOwnerId("INNER");
        targetAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAcc));

        AccountPO srcAcc = new AccountPO();
        srcAcc.setAccountNo("ACT602101001");
        srcAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT602101001")).thenReturn(srcAcc);

        // 模拟凭证落库抛出超长异常信息（真实场景为 MyBatis SQLException 完整堆栈拼装文本）
        String longMessage = "### Error updating database. Cause: java.sql.SQLException: Field 'trading_code' doesn't have a default value; "
                + "x".repeat(1000);
        doThrow(new RuntimeException(longMessage)).when(voucherRepository).insert(any());

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_GUARANTEE", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.FAILED);

        // 失败记录必须成功落库，且 fail_reason 已被截断到列长度以内
        verify(recordRepository).insert(argThat(rec ->
                rec.getStatus() == TransferRecordStatusEnum.FAILED
                        && rec.getAccountingDate().equals(date)
                        && rec.getFailReason() != null
                        && rec.getFailReason().length() <= 255
                        && rec.getFailReason().startsWith("### Error updating database")));
    }

    @Test
    @DisplayName("结转取数：会计日已存在日余额但源科目余额为0时，不得回退读取实时余额")
    @SuppressWarnings("unchecked")
    void executeTransfer_zeroDailyBalance_doesNotFallbackToRealtimeBalance() {
        LocalDate date = LocalDate.of(2026, 12, 9);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("600101");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        rule.setPeriodCycle(PeriodCycleEnum.DAILY);

        when(ruleRepository.findByRuleCode("TR_REV_INTEREST")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_INTEREST")).thenReturn(false);
        when(businessNoGenerator.generateTransferNo(date)).thenReturn("TRN20261209001");

        AccountBalancePO zeroBalance = new AccountBalancePO();
        zeroBalance.setAccountingDate(date);
        zeroBalance.setSubjectCode("600101");
        zeroBalance.setAccountNo("INNER600101003");
        zeroBalance.setEndBalance(BigDecimal.ZERO);
        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of(zeroBalance));
        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_INTEREST", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        assertThat(results.get(0).getTotalAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        verify(accountRepository, never()).selectAllActiveAccounts();
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("结转取数：历史会计日未生成日余额时禁止回退读取实时余额")
    @SuppressWarnings("unchecked")
    void executeTransfer_historicalDateWithoutDailyBalance_doesNotFallback() {
        LocalDate date = LocalDate.of(2026, 11, 30);
        when(accountingDateCache.getCurrentDate()).thenReturn(LocalDate.of(2026, 12, 17));

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("600101");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        rule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.findByRuleCode("TR_REV_INTEREST")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_INTEREST")).thenReturn(false);
        when(businessNoGenerator.generateTransferNo(date)).thenReturn("TRN20261130001");
        when(accountBalanceRepository.selectByDate(date)).thenReturn(List.of());
        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_INTEREST", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        assertThat(results.get(0).getTotalAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        verify(accountRepository, never()).selectAllActiveAccounts();
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("周期校验：月结规则不允许在非期末日执行，防止期间归属错乱")
    void executeTransfer_monthlyRuleOnNonPeriodEnd_rejected() {
        LocalDate date = LocalDate.of(2026, 12, 9);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setPeriodCycle(PeriodCycleEnum.MONTHLY);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        when(ruleRepository.findByRuleCode("TR_REV_INTEREST")).thenReturn(rule);

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_INTEREST", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.FAILED);
        assertThat(results.get(0).getFailReason()).contains("非期末日");
        verify(transactionTemplate, never()).execute(any());
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("强制重试保护：已成功结转并生成凭证后禁止强制重跑，避免重复结转")
    void executeTransfer_forceRetryOnSuccess_rejected() {
        LocalDate date = LocalDate.of(2026, 10, 8);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_PROFIT");
        rule.setRuleName("主营业务收入结转");
        rule.setPeriodCycle(PeriodCycleEnum.DAILY);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        when(ruleRepository.findByRuleCode("TR_REV_PROFIT")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(date, "TR_REV_PROFIT")).thenReturn(true);

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(date, "TR_REV_PROFIT", null, true);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.FAILED);
        assertThat(results.get(0).getFailReason()).contains("禁止强制重试");
        verify(recordRepository, never()).deleteByDateAndRule(any(), any());
        verify(transactionTemplate, never()).execute(any());
    }

    @Test
    @DisplayName("历史期末补偿：结转成功后级联重算后续已存在日余额，保持余额链条连续")
    @SuppressWarnings("unchecked")
    void executeAutoTransfer_catchUpRollsForwardSubsequentDailyBalances() {
        LocalDate currentDate = LocalDate.of(2026, 12, 17);
        LocalDate lastMonthEnd = LocalDate.of(2026, 11, 30);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("600101");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        rule.setAutoTransfer(true);
        rule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.selectEnabledRules(null)).thenReturn(List.of(rule));
        when(recordRepository.existsSuccessfulTransfer(lastMonthEnd, "TR_REV_INTEREST")).thenReturn(false);
        when(recordRepository.existsSuccessfulTransferBetween(lastMonthEnd, currentDate, "TR_REV_INTEREST")).thenReturn(false);

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(lastMonthEnd);
        balance.setSubjectCode("600101");
        balance.setAccountNo("ACT600101001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("500.00"));
        when(accountBalanceRepository.selectByDate(lastMonthEnd)).thenReturn(List.of(balance));

        AccountPO targetAcc = new AccountPO();
        targetAcc.setAccountNo("INNER410301001");
        targetAcc.setOwnerId("INNER");
        targetAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAcc));

        AccountPO srcAcc = new AccountPO();
        srcAcc.setAccountNo("ACT600101001");
        srcAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT600101001")).thenReturn(srcAcc);

        AccountSubjectPO targetSubject = new AccountSubjectPO();
        targetSubject.setSubjectCode("410301");
        targetSubject.setDebitCredit(SubjectBalanceDirectionEnum.CREDIT);
        when(subjectRepository.selectByCode("410301")).thenReturn(targetSubject);

        when(businessNoGenerator.generateTransferNo(lastMonthEnd)).thenReturn("TRN20261130001");
        when(businessNoGenerator.generateVoucherNo("PET", lastMonthEnd)).thenReturn("PET20261130001");
        when(businessNoGenerator.generateTxnNo(lastMonthEnd)).thenReturn("TXN20261130001");
        when(businessNoGenerator.generateEntryId()).thenReturn("ENT001", "ENT002");

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });
        when(eodDomainService.calculateDailyBalances(lastMonthEnd)).thenReturn(List.of(balance));

        AccountBalancePO laterBalance = new AccountBalancePO();
        laterBalance.setAccountingDate(currentDate);
        laterBalance.setSubjectCode("600101");
        when(accountBalanceRepository.selectByDateRange(lastMonthEnd.plusDays(1), currentDate))
                .thenReturn(List.of(laterBalance));
        when(eodDomainService.calculateDailyBalances(currentDate)).thenReturn(List.of(laterBalance));
        when(ruleRepository.selectAutoTriggerableRules(currentDate, null)).thenReturn(List.of());

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeAutoTransfer(currentDate, null);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        verify(accountBalanceRepository).selectByDateRange(lastMonthEnd.plusDays(1), currentDate);
        verify(eodDomainService).calculateDailyBalances(currentDate);
        verify(accountBalanceRepository).batchUpsert(List.of(laterBalance));
    }

    @Test
    @DisplayName("手动执行结转：指定历史期末日补执行时，若之后已存在同规则成功结转则拒绝回溯")
    void executeTransfer_historicalPeriodEnd_rejectedWhenLaterTransferExists() {
        LocalDate periodEnd = LocalDate.of(2026, 11, 30);
        LocalDate currentDate = LocalDate.of(2026, 12, 17);
        when(accountingDateCache.getCurrentDate()).thenReturn(currentDate);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setPeriodCycle(PeriodCycleEnum.MONTHLY);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        when(ruleRepository.findByRuleCode("TR_REV_INTEREST")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(periodEnd, "TR_REV_INTEREST")).thenReturn(false);
        when(recordRepository.existsSuccessfulTransferBetween(periodEnd, currentDate, "TR_REV_INTEREST")).thenReturn(true);

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(periodEnd, "TR_REV_INTEREST", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.FAILED);
        assertThat(results.get(0).getFailReason()).contains("禁止回溯");
        verify(transactionTemplate, never()).execute(any());
        verify(voucherRepository, never()).insert(any());
    }

    @Test
    @DisplayName("手动执行结转：指定历史期末日补执行成功后，级联重算至当前会计日的已存在日余额")
    @SuppressWarnings("unchecked")
    void executeTransfer_historicalPeriodEnd_rollsForwardSubsequentDailyBalances() {
        LocalDate periodEnd = LocalDate.of(2026, 11, 30);
        LocalDate currentDate = LocalDate.of(2026, 12, 17);
        when(accountingDateCache.getCurrentDate()).thenReturn(currentDate);

        PeriodEndTransferRulePO rule = new PeriodEndTransferRulePO();
        rule.setRuleCode("TR_REV_INTEREST");
        rule.setRuleName("个人贷款利息收入结转");
        rule.setTransferType(TransferTypeEnum.PROFIT_LOSS);
        rule.setSourceSubjectCode("600101");
        rule.setTargetSubjectCode("410301");
        rule.setTransferDirection(TransferDirectionEnum.CREDIT_TO_DEBIT);
        rule.setStatus(AvailableStatusEnum.ENABLED);
        rule.setPeriodCycle(PeriodCycleEnum.MONTHLY);

        when(ruleRepository.findByRuleCode("TR_REV_INTEREST")).thenReturn(rule);
        when(recordRepository.existsSuccessfulTransfer(periodEnd, "TR_REV_INTEREST")).thenReturn(false);
        when(recordRepository.existsSuccessfulTransferBetween(periodEnd, currentDate, "TR_REV_INTEREST")).thenReturn(false);

        AccountBalancePO balance = new AccountBalancePO();
        balance.setAccountingDate(periodEnd);
        balance.setSubjectCode("600101");
        balance.setAccountNo("ACT600101001");
        balance.setCurrency("CNY");
        balance.setBalanceDirection(BalanceDirectionEnum.CREDIT);
        balance.setEndBalance(new BigDecimal("500.00"));
        when(accountBalanceRepository.selectByDate(periodEnd)).thenReturn(List.of(balance));

        AccountPO targetAcc = new AccountPO();
        targetAcc.setAccountNo("INNER410301001");
        targetAcc.setOwnerId("INNER");
        targetAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectBySubjectCode("410301")).thenReturn(List.of(targetAcc));

        AccountPO srcAcc = new AccountPO();
        srcAcc.setAccountNo("ACT600101001");
        srcAcc.setStatus(AccountStatusEnum.NORMAL);
        when(accountRepository.selectByAccountNo("ACT600101001")).thenReturn(srcAcc);

        AccountSubjectPO targetSubject = new AccountSubjectPO();
        targetSubject.setSubjectCode("410301");
        targetSubject.setDebitCredit(SubjectBalanceDirectionEnum.CREDIT);
        when(subjectRepository.selectByCode("410301")).thenReturn(targetSubject);

        when(businessNoGenerator.generateTransferNo(periodEnd)).thenReturn("TRN20261130001");
        when(businessNoGenerator.generateVoucherNo("PET", periodEnd)).thenReturn("PET20261130001");
        when(businessNoGenerator.generateTxnNo(periodEnd)).thenReturn("TXN20261130001");
        when(businessNoGenerator.generateEntryId()).thenReturn("ENT001", "ENT002");

        when(transactionTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(null);
        });
        when(eodDomainService.calculateDailyBalances(periodEnd)).thenReturn(List.of(balance));

        AccountBalancePO laterBalance = new AccountBalancePO();
        laterBalance.setAccountingDate(currentDate);
        laterBalance.setSubjectCode("600101");
        when(accountBalanceRepository.selectByDateRange(periodEnd.plusDays(1), currentDate))
                .thenReturn(List.of(laterBalance));
        when(eodDomainService.calculateDailyBalances(currentDate)).thenReturn(List.of(laterBalance));

        List<PeriodEndTransferDomainService.TransferRuleResult> results =
                transferDomainService.executeTransfer(periodEnd, "TR_REV_INTEREST", null, false);

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getStatus()).isEqualTo(TransferRecordStatusEnum.SUCCESS);
        verify(accountBalanceRepository).selectByDateRange(periodEnd.plusDays(1), currentDate);
        verify(eodDomainService).calculateDailyBalances(currentDate);
        verify(accountBalanceRepository).batchUpsert(List.of(laterBalance));
    }
}


