package com.kltb.accounting.core.infrastructure.persistence.repository;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.kltb.accounting.core.domain.enums.TransferRecordStatusEnum;
import com.kltb.accounting.core.domain.enums.VoucherStatusEnum;
import com.kltb.accounting.core.infrastructure.persistence.entity.AccountingVoucherPO;
import com.kltb.accounting.core.infrastructure.persistence.entity.PeriodEndTransferRecordPO;
import com.kltb.accounting.core.infrastructure.persistence.mapper.AccountingVoucherMapper;
import com.kltb.accounting.core.infrastructure.persistence.mapper.PeriodEndTransferRecordMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PeriodEndTransferRecordRepositoryTest {

    @Mock
    private PeriodEndTransferRecordMapper recordMapper;

    @Mock
    private AccountingVoucherMapper accountingVoucherMapper;

    @InjectMocks
    private PeriodEndTransferRecordRepository repository;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), PeriodEndTransferRecordPO.class);
    }

    @Test
    @DisplayName("existsSuccessfulTransfer: 关联凭证已红冲时视为无有效成功结转，允许重做")
    void existsSuccessfulTransfer_reversedVoucherExcluded() {
        LocalDate date = LocalDate.of(2026, 12, 9);
        PeriodEndTransferRecordPO record = new PeriodEndTransferRecordPO();
        record.setRuleCode("TR_REV_INTEREST");
        record.setVoucherNo("PET20261209000002");
        record.setStatus(TransferRecordStatusEnum.SUCCESS);
        when(recordMapper.selectList(any())).thenReturn(List.of(record));

        AccountingVoucherPO reversedVoucher = new AccountingVoucherPO();
        reversedVoucher.setVoucherNo("PET20261209000002");
        reversedVoucher.setStatus(VoucherStatusEnum.REVERSED);
        when(accountingVoucherMapper.selectByVoucherNo("PET20261209000002")).thenReturn(reversedVoucher);

        boolean exists = repository.existsSuccessfulTransfer(date, "TR_REV_INTEREST");

        assertThat(exists).isFalse();
    }

    @Test
    @DisplayName("existsSuccessfulTransferBetween: 关联凭证处于已过账状态时返回 true，拦截重复补结转")
    void existsSuccessfulTransferBetween_postedVoucherReturnsTrue() {
        LocalDate start = LocalDate.of(2026, 11, 30);
        LocalDate end = LocalDate.of(2026, 12, 17);
        PeriodEndTransferRecordPO record = new PeriodEndTransferRecordPO();
        record.setRuleCode("TR_REV_INTEREST");
        record.setVoucherNo("PET20261209000002");
        record.setStatus(TransferRecordStatusEnum.SUCCESS);
        when(recordMapper.selectList(any())).thenReturn(List.of(record));

        AccountingVoucherPO postedVoucher = new AccountingVoucherPO();
        postedVoucher.setVoucherNo("PET20261209000002");
        postedVoucher.setStatus(VoucherStatusEnum.POSTED);
        when(accountingVoucherMapper.selectByVoucherNo("PET20261209000002")).thenReturn(postedVoucher);

        boolean exists = repository.existsSuccessfulTransferBetween(start, end, "TR_REV_INTEREST");

        assertThat(exists).isTrue();
    }

    @Test
    @DisplayName("markReversedByVoucherNo: 凭证红冲后更新对应结转记录状态")
    void markReversedByVoucherNo_updatesRecord() {
        when(recordMapper.update(isNull(), any())).thenReturn(1);

        int updated = repository.markReversedByVoucherNo("PET20261209000002");

        assertThat(updated).isEqualTo(1);
        verify(recordMapper).update(isNull(), any());
    }
}
