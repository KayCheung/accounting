-- V33：新增尝试/消费状态字段（只增不改旧约束；旧代码可继续运行）
-- 新代码插入新消息时必须显式写 consume_status = 0（待确认）。
-- 本列默认值 9 表示存量或未设置，避免自动补偿误扫历史消息。
-- 本脚本不在应用内自动执行（spring.flyway.enabled=false），由发布流程在 Phase 1A 代码之前执行。

ALTER TABLE t_local_message
    ADD COLUMN biz_type VARCHAR(32) NOT NULL DEFAULT 'POSTING_ENTRY'
        COMMENT '消息业务类型：POSTING_ENTRY/POSTING_VOUCHER' AFTER tag,
    ADD COLUMN attempt_no INT NOT NULL DEFAULT 1
        COMMENT '投递/消费尝试序号，从1开始' AFTER business_key,
    ADD COLUMN parent_message_id VARCHAR(64) NULL DEFAULT NULL
        COMMENT '上一尝试 message_id（审计链）' AFTER attempt_no,
    ADD COLUMN consume_status TINYINT NOT NULL DEFAULT 9
        COMMENT '消费状态：0-待确认,1-已确认成功,2-消费失败,3-已取消/失效,9-存量未知' AFTER status,
    ADD COLUMN consume_error_code VARCHAR(32) NOT NULL DEFAULT ''
        COMMENT '消费错误码/结果码，如 2001(余额不足)' AFTER consume_status,
    ADD COLUMN consume_error_message VARCHAR(255) NOT NULL DEFAULT ''
        COMMENT '消费失败原因' AFTER consume_error_code,
    ADD COLUMN consume_time DATETIME NOT NULL DEFAULT '1970-01-01 00:00:00'
        COMMENT '消费确认/失败记录时间' AFTER consume_error_message,
    ADD COLUMN next_compensate_time DATETIME NULL DEFAULT NULL
        COMMENT '下一次可创建补偿尝试的时间' AFTER next_retry_time;

ALTER TABLE t_local_message
    ADD KEY idx_local_msg_retry_scan (status, next_retry_time),
    ADD KEY idx_local_msg_consume_scan (consume_status, next_compensate_time);
