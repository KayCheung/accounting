package com.kltb.accounting.core.application.service;

import com.kltb.accounting.api.request.ReversalRequest;
import com.kltb.accounting.api.response.ReversalResponse;
import com.kltb.accounting.core.application.assembler.ReversalAssembler;
import com.kltb.accounting.core.domain.enums.BusinessRecordStatusEnum;
import com.kltb.accounting.core.domain.enums.TradeTypeEnum;
import com.kltb.accounting.core.domain.service.ReversalDomainService;
import com.kltb.accounting.core.domain.service.ReversalDomainService.ReversalResult;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.BusinessRecordRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.PeriodEndTransferRecordRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReversalApplicationServiceTest {

    @Mock
    private ReversalDomainService reversalDomainService;
    @Mock
    private ReversalAssembler reversalAssembler;
    @Mock
    private AccountingVoucherRepository voucherRepository;
    @Mock
    private BusinessRecordRepository businessRecordRepository;
    @Mock
    private PeriodEndTransferRecordRepository periodEndTransferRecordRepository;

    @InjectMocks
    private ReversalApplicationService reversalApplicationService;

    @Test
    @DisplayName("executeReversal: 红冲结转凭证后联动失效对应的期末结转记录")
    void executeReversal_marksTransferRecordReversed() {
        ReversalRequest request = new ReversalRequest();
        request.setOrigVoucherNo("PET20261209000002");
        request.setBookkeeperName("admin");
        request.setSummary("重做期末结转");

        ReversalResult domainResult = new ReversalResult(
                "PET20261209000002", "REV20261217000001", new BigDecimal("52135.34"),
                LocalDate.of(2026, 12, 17), 2, LocalDateTime.now(), TradeTypeEnum.RED.getCode());
        when(reversalDomainService.executeReversal("PET20261209000002", "admin", "重做期末结转"))
                .thenReturn(domainResult);

        AccountingVoucherPO origVoucher = new AccountingVoucherPO();
        origVoucher.setVoucherNo("PET20261209000002");
        origVoucher.setTraceNo("TRN20261209001");
        when(voucherRepository.selectByVoucherNoSimple("PET20261209000002")).thenReturn(origVoucher);

        ReversalResponse expected = ReversalResponse.builder()
                .origVoucherNo("PET20261209000002")
                .reversalVoucherNo("REV20261217000001")
                .build();
        when(reversalAssembler.toResponse(domainResult)).thenReturn(expected);

        ReversalResponse actual = reversalApplicationService.executeReversal(request);

        assertThat(actual.getReversalVoucherNo()).isEqualTo("REV20261217000001");
        verify(businessRecordRepository).updateStatusByTraceNo("TRN20261209001", BusinessRecordStatusEnum.REVERSED);
        verify(periodEndTransferRecordRepository).markReversedByVoucherNo("PET20261209000002");
    }
}
