package com.kltb.accounting.core.infrastructure.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 过账消息开关。默认全部关闭，避免在 V34 和财务确认之前自动追加尝试、改成凭证级消息或自动补记。
 */
@Data
@Component
@ConfigurationProperties(prefix = "accounting.messaging")
public class MessagingFeatureProperties {

    /** 允许为同一业务键追加 attempt_no &gt; 1 的新尝试。V34 完成前必须为 false。 */
    private boolean attemptAppendEnabled = false;

    /** 新凭证的非缓冲异步分录合并为一条 POSTING_VOUCHER 消息。 */
    private boolean voucherMessageEnabled = false;

    /** 自动补偿任务。即使打开，也只列出余额不足候选并告警，不入账、不冲账。 */
    private boolean compensationEnabled = false;

    /** 历史部分过账修复的执行开关。当前执行入口始终拒绝改账。 */
    private boolean repairExecuteEnabled = false;
}
