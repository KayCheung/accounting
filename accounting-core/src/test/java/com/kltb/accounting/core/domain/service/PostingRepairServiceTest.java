package com.kltb.accounting.core.domain.service;

import com.kltb.accounting.core.domain.enums.VoucherEntryStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.infrastructure.messaging.LocalMessageService;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherEntryPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountDetailRepository;
import com.kltb.accounting.core.infrastructure.persistence.repository.AccountingVoucherRepository;
import com.kltb.accounting.core.shared.exception.ServiceException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PostingRepairServiceTest {

    @Mock
    private AccountingVoucherRepository accountingVoucherRepository;
    @Mock
    private AccountDetailRepository accountDetailRepository;
    @Mock
    private LocalMessageService localMessageService;
    @InjectMocks
    private PostingRepairService postingRepairService;

    @Test
    void dryRun_reportsPostedEntryWithoutDetail() {
        AccountingVoucherPO voucher = new AccountingVoucherPO();
        voucher.setVoucherNo("V001");
        voucher.setStatus(VoucherStatusEnum.POSTING);
        AccountingVoucherEntryPO entry = new AccountingVoucherEntryPO();
        entry.setEntryId("E001");
        entry.setStatus(VoucherEntryStatusEnum.POSTED);
        when(accountingVoucherRepository.selectByVoucherNoSimple("V001")).thenReturn(voucher);
        when(accountingVoucherRepository.selectReversalByOrig("V001")).thenReturn(List.of());
        when(accountingVoucherRepository.selectEntriesByVoucherNo("V001")).thenReturn(List.of(entry));
        when(accountDetailRepository.selectByVoucherNo("V001")).thenReturn(List.of());
        when(localMessageService.selectByBusinessKeys(List.of("E001"))).thenReturn(List.of());

        assertThat(postingRepairService.dryRun("V001"))
                .anyMatch(line -> line.contains("缺少账户明细"));
    }

    @Test
    void execute_refusesEvenWhenConfirmed() {
        assertThatThrownBy(() -> postingRepairService.execute("V001", true))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("未开放");
    }
}
