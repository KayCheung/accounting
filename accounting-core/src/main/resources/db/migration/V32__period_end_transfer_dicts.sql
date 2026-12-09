-- accounting-core/src/main/resources/db/migration/V32__period_end_transfer_dicts.sql
-- Flyway V32：补全期末结转自动凭证所需的业务线/交易编码字典项
-- 背景：t_accounting_voucher 的 business_code / trading_code / pay_channel 均为 NOT NULL 列，
--       期末结转（日终 EOD）自动生成凭证必须写入合法字典编码，否则触发 "Field 'trading_code' doesn't have a default value"。

USE `accounting`;

INSERT IGNORE INTO t_dictionary (dict_type, dict_code, dict_name, dict_name_en, sort_order, group_key, status, is_system, ext_json, tenant_id) VALUES
('business_code', 'EOD', '日终结转', 'End of Day Transfer', 98, 'EOD', 1, 1, '', -1),
('trading_code', 'PERIOD_END_TRANSFER', '期末结转', 'Period-End Transfer', 98, 'TRADE', 1, 1, '', -1);

-- 期末结转凭证类型（voucher_type = PERIOD_END）的默认交易编码同步为专用结转编码，避免与资金转账交易编码混用
UPDATE t_dictionary
SET ext_json = '{"prefix":"结","title":"期末结转凭证","tradeType":1,"tradingCode":"PERIOD_END_TRANSFER","payChannel":"INTERNAL"}'
WHERE dict_type = 'voucher_type' AND dict_code = 'PERIOD_END';
