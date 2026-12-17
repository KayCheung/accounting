package com.kltb.accounting.core.infrastructure.messaging;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 异步过账 MQ 消息体
 */
@Data
@NoArgsConstructor
public class PostingMessagePayload {
    private String voucherNo;
    private String entryId;
    private String accountNo;
    private String subjectCode;
    private Integer debitCredit;        // 1=借, 2=贷
    private Integer changeDirection;    // 1=增, 2=减
    private BigDecimal amount;
    private LocalDate accountingDate;
    private String currency;
    private String summary;
    /** POSTING_ENTRY 或 POSTING_VOUCHER。空值按分录消息处理。 */
    private String bizType;
    private String txnNo;
    private String traceNo;
    private Integer attemptNo;

    public PostingMessagePayload(String voucherNo, String entryId, String accountNo, String subjectCode,
                                  Integer debitCredit, Integer changeDirection, BigDecimal amount,
                                  LocalDate accountingDate, String currency, String summary) {
        this.voucherNo = voucherNo;
        this.entryId = entryId;
        this.accountNo = accountNo;
        this.subjectCode = subjectCode;
        this.debitCredit = debitCredit;
        this.changeDirection = changeDirection;
        this.amount = amount;
        this.accountingDate = accountingDate;
        this.currency = currency;
        this.summary = summary;
    }
}
