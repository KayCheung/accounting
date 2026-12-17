-- V34：全量升级完成、旧唯一键语义退出后执行。
-- 本脚本不在应用内自动执行（spring.flyway.enabled=false）。
-- 执行前必须同时满足：
-- 1. Phase 1A 代码已全量部署，旧消费者已下线；
-- 2. attempt-append-enabled 与 voucher-message-enabled 仍为 false；
-- 3. 不存在 attempt_no > 1 或 POSTING_VOUCHER 消息；
-- 4. 只读检查无重复：
--    SELECT biz_type, business_key, attempt_no, COUNT(*)
--      FROM t_local_message
--     WHERE is_delete = 0
--     GROUP BY biz_type, business_key, attempt_no
--    HAVING COUNT(*) > 1;
-- 返回空才允许执行。执行后旧代码不能直接回滚，须先准备数据库恢复方案。

ALTER TABLE t_local_message
    DROP INDEX uk_business_key,
    ADD UNIQUE KEY uk_biz_business_attempt (biz_type, business_key, attempt_no),
    ADD KEY idx_business_key (business_key);
