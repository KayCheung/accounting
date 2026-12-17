# 记账异步过账幂等与本地消息补偿长期方案实施计划

> 状态：待评审  
> 适用模块：`accounting-core`、`accounting-api`、`accounting-ui`、`accounting-job`（如涉及）  
> 约束：不修改 `docs/` 目录只读资源；不使用 `@Transactional`，统一使用 `TransactionTemplate`；金额使用 `BigDecimal`，禁止 SQL 计算余额；所有关键逻辑使用中文注释与中文异常提示。

---

## 1. 背景与问题

### 1.1 线上现象

放款记账时，内部资金账户是新建科目后自动生成的账户，初始余额为 0。记账过程中：

1. 凭证生成成功；
2. 外部账户分录异步消息发送并消费成功，余额已增加；
3. 内部账户分录消费时因余额不足失败；
4. 页面本地消息明细显示 `SENT`；
5. 后续补足内部账户余额后，点击重试报：

```text
Duplicate entry 'ENT202612161555422010001' for key 't_local_message.uk_business_key'
```

### 1.2 已核实的样本数据

#### 样本一：`LOAN_DISBURSE_L202612140000001002`

- `t_business_record.status = 3`（失败）
- `t_transaction.status = 3`（失败），失败原因为 `t_local_message.uk_business_key` 重复
- 凭证 `PAY20261216000025`：`status = 4`（过账失败）
- 分录：
  - 外部账户 `12026121600013`：`ENT202612161555422010001`，已 POSTED，账户余额已增加 20,000，明细已存在
  - 内部账户 `INNER10030105001`：`ENT202612161555422020001`，未过账（FAILED），无账户明细
- 本地消息：两条均为 `SENT`
- 回执：两条均被写成成功 `status = 1`
- 无 `REV` 反向凭证，外部账户未冲回

#### 样本二：`LOAN_DISBURSE_L202612080000001007`

- 流水、事务均为处理中，凭证 `PAY20261216000013` 为过账中
- 外部账户 `12026121600006` 已 POSTED
- 内部账户 `INNER10030105001` 对应分录仍未过账
- 本地消息两条均为 `SENT`
- 同样无反向凭证

内部账户在 `15:57:05` 通过手工凭证 `VOU20261216000001` 补入 `20,000,000`，此前余额为 0。

### 1.3 直接根因

1. **过账重试不幂等**：`PostingApplicationService.doExecutePosting` 重试时未过滤已 POSTED 分录，对所有非缓冲分录重新调用 `writeAsyncPostingMessage`。
2. **本地消息盲目插入**：`AsyncPostingDomainService.writeAsyncPostingMessage` 以 `entryId` 作为 `business_key` 直接调用 `LocalMessageService.save()` 插入，触发 `uk_business_key` 唯一约束冲突。
3. **消费失败语义错误**：`PostingMessageConsumer` 捕获余额不足等不可重试异常后执行单边回滚并正常返回，导致 `AbstractMqConsumer` 写入成功回执，但分录实际未过账。
4. **本地消息状态无法区分投递与消费**：`SENT` 仅代表 MQ 发送成功，不表示消费成功；消费失败后消息停留在 `SENT`，补偿 Job 扫描 `PENDING/FAILED`，无法处理。
5. **部分过账窗口**：逐分录异步消息并发消费，分部账户成功、内部账户失败时产生部分过账；单边回滚又因并发时序可能查不到已过账分录，遗留半成品数据。
6. **回滚本身存在唯一键缺陷**：`RollbackDomainService.rollbackPostedEntries` 生成 `REV + 原凭证号` 时复用原凭证 `trace_no/trace_seq`，与 `t_accounting_voucher.uk_trace_no(trace_no, trace_seq)` 冲突。
7. **回滚不清理 SENT 消息**：`markFailedByBusinessKeys` 只更新 `status = PENDING`，`SENT` 消息不会被作废。
8. **同 traceNo 重发被幂等拦截**：`t_business_record`、`t_accounting_voucher` 均有 `uk_trace_no(trace_no, trace_seq)`，回滚后记录仍存在，`submitJournal` 会直接返回幂等结果，不会重新记账。

---

## 2. 目标与非目标

### 2.1 目标

1. 任意重复投递、人工重试、自动补偿都不会重复记账（不重复生成账户明细、不重复变更余额）。
2. 本地消息尝试记录可审计、可追踪：投递状态与消费状态分离，补偿使用新尝试记录，不通过改状态“原地重放”。
3. 异步过账不再产生部分过账；余额不足时可进入待补偿状态，补足余额后自动收敛。
4. 消费失败不再误写成功回执；系统异常、业务失败、余额不足分类明确。
5. 回滚、红冲、失败重试在同一 traceNo/traceSeq 约束下行为正确、可审计。
6. 存量异常数据可通过代码化补偿任务批量修复，无需手工修改业务状态。
7. 具备监控、告警、人工重放和补偿限流/重试上限能力。

### 2.2 非目标

- 本期不重构缓冲记账引擎（`t_buffer_posting_detail` 独立机制），仅保证其与本地消息状态字段兼容。
- 本期不改变账户/科目/规则模型及余额绝对值计算逻辑。
- 本期不改变手工凭证主流程。
- 不开放“同 traceNo 任意重新记账”，如需重新发起，提供独立接口或新 traceNo/traceSeq 规则。

---

## 3. 总体方案

### 3.1 设计原则

1. **Outbox 追加式尝试**：原始投递记录不原地重置；每次补偿追加新的 `attempt_no` 记录。
2. **投递状态与消费状态分离**：`status` 只管发送，新增 `consume_status` 表示消费结果。
3. **幂等下沉到分录与明细**：
   - 消费事务内检查分录状态；
   - 条件更新分录状态；
   - `t_account_detail` / `t_sub_account_detail` 唯一键 `(voucher_no, entry_id)` 作为数据库最终防线；
   - 不依赖 `t_message_receipt` 作为业务幂等唯一依据。
4. **异步过账凭证级原子化**：一张凭证的异步非缓冲分录合并为一条消息，消费端单事务完成，避免部分过账。
5. **余额不足可恢复失败**：识别 `INSUFFICIENT_BALANCE`，零部分过账时进入待补偿；存在部分过账或混合实时/异步场景需有冲回或原子边界保护。
6. **运维动作代码化**：页面重试、批量补偿、回滚均调用领域服务，不提供直接改表 SQL 的长期运维手段。

### 3.2 目标记账流程

#### 正常异步凭证流程

```text
提交流水
  -> 生成凭证和分录
  -> executePosting：
       实时分录在事务内过账
       异步非缓冲分录聚合为一条 POSTING_VOUCHER 本地消息（PENDING）
  -> 事务提交
  -> 发送 RocketMQ：
       成功：消息投递状态 SENT
       失败：保持 PENDING，由 retry job 退避重发
  -> 消费端（单事务）：
       加载凭证和全部非缓冲分录
       跳过已 POSTED 分录
       按 account_no 升序锁定账户
       计算余额、写账户/子账户明细
       条件更新分录状态为 POSTED
       更新凭证/事务/流水状态
  -> 事务提交后：
       消息 consume_status = CONFIRMED，记录 consume_time
```

#### 余额不足流程

```text
消费事务内余额不足
  -> 当前事务回滚，该次尝试没有任何分录被更新
  -> 标记该尝试 consume_status = FAILED，error_code = INSUFFICIENT_BALANCE
  -> 凭证保持 FAILED（或产品确认后的待资金状态），记录 fail_reason，不生成反向凭证
  -> 记录告警与待补偿列表
  -> PostingCompensationJob 定时扫描：
       校验无部分过账、无反向凭证、账户余额已满足
       -> 追加新的尝试记录（attempt_no + 1，status = PENDING）
       -> 正常 MQ 流程重新消费，成功后联动成功
```

> 说明：仅在“该凭证无已过账分录”的前提下允许不冲回、进入待补偿。若存在已过账分录（例如历史逐分录模式或实时分录已提交），必须走冲回或原子边界处理，禁止长期悬挂部分过账。

#### 人工重试流程

- 页面重试调用 `PostingApplicationService.executePosting`（或统一补偿服务）；
- 事务内只处理未 POSTED 分录；
- 本地消息通过 `issueAttempt` 追加新尝试，禁止重新 `insert` 相同 `business_key`；
- 若余额仍不足，按余额不足流程处理，不破坏已有过账分录。

---

## 4. 数据模型变更

### 4.1 Flyway 迁移

新增：`accounting-core/src/main/resources/db/migration/V33__local_message_attempt_and_consume_status.sql`

建议 DDL：

```sql
-- 1. 新增字段
ALTER TABLE t_local_message
    ADD COLUMN biz_type VARCHAR(32) NOT NULL DEFAULT 'POSTING_ENTRY' COMMENT '消息业务类型：POSTING_VOUCHER/POSTING_ENTRY' AFTER tag,
    ADD COLUMN attempt_no INT NOT NULL DEFAULT 1 COMMENT '投递尝试序号，从1开始' AFTER business_key,
    ADD COLUMN parent_message_id VARCHAR(64) NULL COMMENT '上一次尝试的 message_id' AFTER attempt_no,
    ADD COLUMN consume_status TINYINT NOT NULL DEFAULT 0 COMMENT '消费状态：0-待消费,1-已确认成功,2-消费失败' AFTER status,
    ADD COLUMN consume_error_code VARCHAR(32) NOT NULL DEFAULT '' COMMENT '消费失败错误码' AFTER consume_status,
    ADD COLUMN consume_error_message VARCHAR(255) NOT NULL DEFAULT '' COMMENT '消费失败原因' AFTER consume_error_code,
    ADD COLUMN consume_time DATETIME NOT NULL DEFAULT '1970-01-01 00:00:00' COMMENT '消费确认时间' AFTER consume_error_message,
    ADD COLUMN next_compensate_time DATETIME NULL COMMENT '下次可补偿时间，用于余额不足退避' AFTER next_retry_time;

-- 2. 去除 business_key 单列唯一约束，改为按尝试唯一
ALTER TABLE t_local_message
    DROP INDEX uk_business_key,
    ADD UNIQUE KEY uk_biz_business_attempt (biz_type, business_key, attempt_no),
    ADD KEY idx_business_key (business_key),
    ADD KEY idx_scan (status, next_retry_time),
    ADD KEY idx_consume_scan (consume_status, next_compensate_time);

-- 3. 存量数据兼容
UPDATE t_local_message
SET biz_type = 'POSTING_ENTRY',
    attempt_no = 1,
    consume_status = CASE
        WHEN status = 4 THEN 1
        ELSE 0
    END
WHERE biz_type IS NULL OR biz_type = '';
```

> 上线前需核对 MySQL 5.7 对 `DROP INDEX`、`CASE`、默认值写法兼容性，并在测试库执行验证。若采用双写灰度，可先加字段与索引，待旧版本下线后再删除 `uk_business_key`（拆分为两个迁移脚本更稳妥）。

### 4.2 枚举调整

- 新增 `BizTypeEnum`：`POSTING_VOUCHER("POSTING_VOUCHER")`、`POSTING_ENTRY("POSTING_ENTRY")`（兼容存量）。
- 新增 `ConsumeStatusEnum`：`PENDING(0)`、`CONFIRMED(1)`、`FAILED(2)`。
- 保留 `MessageStatusEnum` 作为投递状态：`PENDING(1)`、`SENT(2)`、`FAILED(3)`；`CONFIRMED(4)` 后续废弃或仅兼容旧数据。
- 新增 `MessageErrorCode` 常量：`INSUFFICIENT_BALANCE`、`SYSTEM_ERROR`、`ROLLED_BACK`、`RETRY_EXHAUSTED` 等。

### 4.3 实体与仓储

- `LocalMessagePO` 增加新字段。
- `LocalMessageService` 新增：
  - `issueInitial(...)`：首次写入尝试，`attempt_no = 1`；
  - `issueCompensationAttempt(businessKey, bizType, payload, parentMessageId, reason)`：查询最大 `attempt_no`，在当前事务/独立事务中追加新记录（`status = PENDING`，`consume_status = PENDING`）；
  - `markSent(messageId)`：仅按 `message_id` 更新，不再按 `businessKey`；
  - `markConsumeConfirmed(messageId, consumeTime)`：仅从待消费/失败可重试状态更新；
  - `markConsumeFailed(messageId, errorCode, errorMessage, nextRetryTime)`；
  - `cancelPendingAttempts(bizType, businessKey, reason)`：回滚时作废未消费尝试（投递状态 FAILED + 消费状态 FAILED）。
- 现有 `resetToPending`、`resetFailedByTimeRange` 等直接改状态方法：
  - 从管理端接口下线或改为调用 `issueCompensationAttempt`；
  - `LocalMessageRetryJob` 只负责发送 `status = PENDING`，不再承担消费重放；
  - `LocalMessageDeadLetterJobHandler` 与手工 replay 改为追加新尝试。
- 保留并修正 `LocalMessageService.selectByBusinessKeys` 查询最新尝试逻辑。

---

## 5. 代码改造清单

### 5.1 过账入口与重试幂等

文件：

- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingDomainService.java`

改造点：

1. `doExecutePosting`：
   - 实时分录、异步分录均只处理 `status != POSTED` 的分录；
   - 异步分录仅对未过账分录生成/追加消息；
   - 对已 POSTED 分录校验 `t_account_detail` 是否存在，缺失则告警，不重复入账。
2. `writeAsyncPostingMessage`：
   - 改为通过 `LocalMessageService.issueInitial/issueAttempt` 写入；
   - 同一 `business_key` 已存在未完成尝试时复用并按策略处理，不触发唯一键冲突；
   - 新模型下异步过账在凭证级只生成一条消息。
3. `PostingDomainService.executeRealTimePosting`：
   - 保持按 `account_no` 升序加锁；
   - 已 POSTED 分录跳过；
   - 账户更新、明细写入、分录状态更新统一在 `TransactionTemplate` 事务中；
   - 校验仓储更新返回影响行数。

### 5.2 消费端幂等与状态闭环

文件：

- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessageConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/AbstractMqConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`

改造点：

1. 新增凭证级消费方法 `consumeVoucherPostingMessage(VoucherPostingPayload payload)`：
   - 事务内加载凭证及全部非缓冲分录；
   - 凭证状态校验（REVERSED/已作废拒绝，FAILED/POSTING 允许重驱，POSTED 幂等跳过）；
   - 跳过已 POSTED 分录，校验其明细存在；
   - 对未过账分录按 `account_no` 升序锁定账户/子账户并计算余额；
   - 写入账户明细、子账户明细；
   - 条件更新分录为 POSTED；
   - 全部成功后联动凭证、事务、流水终态。
2. 保留 `consumeAsyncPostingMessage` 兼容存量 `POSTING_ENTRY` 消息，内部同样加入：
   - 事务内重新读取分录/凭证；
   - 已 POSTED 幂等跳过；
   - 未 POSTED 但明细已存在时告警并阻止重复入账。
3. 消费成功确认：
   - 消费事务提交后调用 `markConsumeConfirmed(messageId)`；
   - 若此时分录已 POSTED，重复确认幂等。
4. 消费失败处理：
   - `PostingMessageConsumer` 捕获 `AccountException(INSUFFICIENT_BALANCE)`：
     - 记录 `consume_error_code = INSUFFICIENT_BALANCE`；
     - 不回写成功回执；
     - 校验当前凭证是否存在已过账分录：
       - 无已过账：进入待补偿，设置 `next_compensate_time` 退避；
       - 有已过账：按策略执行回滚或强制补偿，不长期悬挂；
     - 返回消费确认状态需明确，避免 `AbstractMqConsumer` 写成功回执。
   - 可重试系统异常：抛给基类写失败回执并返回 `RECONSUME_LATER`。
   - 不可重试配置/数据异常：写失败回执与消费失败状态，终止自动重试并告警。
5. `AbstractMqConsumer`：
   - 支持子类显式返回消费结果或标记收据状态，避免业务已失败仍写成功回执；
   - 保留按 RocketMQ `msgId + consumerGroup` 的 MQ 去重；
   - 幂等检查与回执写入逻辑适配新状态字段。

### 5.3 凭证级消息模型

文件：

- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessagePayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/config/RocketMqConsumerConfig.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessageConsumer.java`

改造点：

1. 新增 `VoucherPostingPayload`：`voucherNo`、`txnNo`、`traceNo`，不依赖长消息体传金额快照，消费端以数据库凭证/分录为权威数据。
2. 异步过账写入一条 `POSTING_VOUCHER` 消息（同一凭证的异步分录聚合在一个消费事务）。
3. 消费者按 tag/业务类型分流：
   - `POSTING_VOUCHER` 走凭证级消费；
   - `POSTING_ENTRY` 走存量兼容消费。
4. 消费端必须重新计算金额和方向，严禁信任消息体金额（防消息过期/篡改）。
5. 如暂不切换消息粒度，先在 P0 修复逐分录幂等，后续 Phase 2 再切换。

### 5.4 回滚与重新发起

文件：

- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/RollbackDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/JournalingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/ReversalDomainService.java`（参考）

改造点：

1. `rollbackPostedEntries` 生成反向凭证：
   - 使用 `BusinessNoGenerator.generateTraceNo` 生成独立 `traceNo`，`traceSeq` 设为 1，避免 `uk_trace_no` 冲突；
   - 为反向凭证生成独立 `voucherNo`（保留 `REV` 前缀或沿用规则），避免重复回滚冲突。
2. 回滚完成后：
   - 调用 `LocalMessageService.cancelPendingAttempts` 取消该凭证/分录未发送及待消费尝试；
   - 消费端校验凭证状态，已回滚凭证的迟到消息不得入账。
3. `markFailedByBusinessKeys` 覆盖所有未终态尝试（不再仅限 `PENDING`），但以状态机设计替代临时 SQL。
4. 同一 `traceNo` 重新提交维持幂等返回；业务需要重新发起时：
   - 使用新 `traceNo`；或
   - 新增显式“失败重开”用例，由服务层生成新 traceNo/新凭证，禁止静默复用原记录。
5. `HangingJournalCompensationJobHandler`：
   - 暂停对“部分过账/待补偿”数据的 30 分钟强制回滚；
   - 改为交由 `PostingCompensationJob` 处理；
   - 凭证/流水终态对齐只做状态推进，不直接重复过账。

### 5.5 自动补偿 Job

新增：

- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/PostingCompensationJobHandler.java`
- 或复用 `LocalMessageDeadLetterJobHandler` 拆分出明确补偿职责。

扫描范围：

1. 消费失败且错误码为 `INSUFFICIENT_BALANCE`，到达 `next_compensate_time` 的消息；
2. 凭证状态 `FAILED/POSTING`、存在未过账非缓冲分录、无反向凭证、凭证创建时间超过阈值（如 1 分钟）的流水；
3. 处理前校验：
   - 存在 `POSTED` 分录但对应明细缺失的异常数据只告警不自动补明细；
   - 未过账分录已有账户明细的异常数据只告警，不重复记账；
   - 余额不足的账户跳过并记录等待原因；
   - 超过最大补偿次数（建议 10 次）或等待时间（如跨会计日/超过 24 小时）转人工告警。

处理动作：

- 调用 `LocalMessageService.issueCompensationAttempt` 追加新尝试，不修改历史尝试状态；
- 新尝试 `business_key` 使用 `voucherNo`（`POSTING_VOUCHER`）或未过账分录 `entryId`（存量兼容）；
- 支持 XXL-JOB 参数：`dryRun`、`limit`、`traceNo`、`startTime`、`endTime`、`maxAttempt`；
- 支持分片（按 `MOD(id, shardTotal)` 或主键范围）与限流；
- 输出统计数据、错误日志、指标。

### 5.6 定时发送与死信 Job

文件：

- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageRetryJob.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageDeadLetterJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/LocalMessageApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/interfaces/LocalMessageOpsController.java`

改造点：

1. `LocalMessageRetryJob`：
   - 只扫描 `status = PENDING` 且 `next_retry_time <= NOW()`；
   - 发送成功仅更新投递状态 `SENT`、`send_time`，不更新 `consume_status`；
   - 发送失败按退避更新 `retry_count`/`next_retry_time`，超过上限置 `FAILED` 告警；
   - 抢占逻辑使用数据库 CAS，防止并发 Job 重复发送。
2. `LocalMessageDeadLetterJobHandler`：
   - 对 `FAILED` 消息重发也通过追加新尝试或明确重新发送策略处理，避免覆盖历史；
   - 不负责余额不足待补偿（交由 `PostingCompensationJob`）。
3. `LocalMessageApplicationService` / `LocalMessageOpsController`：
   - 手工重试接口改为追加补偿尝试（校验业务状态与余额后）；
   - 删除“按时间范围重置为 PENDING”的直接改状态运维能力或保留但标记废弃；
   - 分页/详情响应增加新字段：`bizType`、`attemptNo`、`status`（投递）、`consumeStatus`、`consumeErrorCode`、`consumeErrorMessage`、`consumeTime`、`nextCompensateTime`。
4. `accounting-api` 响应 DTO：`LocalMessageResponse`、`LocalMessagePageQueryRequest`（如支持按消费状态过滤）同步扩展。

### 5.7 管理端与监控

- 本地消息明细页面展示投递状态与消费状态两列，显示尝试次数与历史尝试；
- 重试按钮文案区分“重新发送”与“追加补偿尝试”；
- 新增指标：
  - `accounting_local_message_pending_count`
  - `accounting_local_message_consume_failed_count{error_code}`
  - `accounting_partial_posted_voucher_count`
  - `accounting_posting_compensation_total{result}`
- 告警规则：
  - 消费失败 `INSUFFICIENT_BALANCE` 数量 > 0；
  - 部分过账凭证数量 > 0；
  - 消息 `SENT` 且 `consume_status = PENDING` 超过阈值（如 5 分钟）；
  - 补偿次数超限/跨日未完成。

---

## 6. 存量数据修复方案

### 6.1 修复前置

1. 暂停 `hangingJournalCompensationJob`，防止 PROCESSING 流水触发有问题的超时回滚；
2. 补足所有受影响内部账户余额，按账户汇总确认余额 >= 待补记金额；
3. 备份 `t_local_message`、`t_accounting_voucher`、`t_accounting_voucher_entry`、`t_account_detail` 相关数据或开启审计记录；
4. 上线代码修复与 `PostingCompensationJob`（先 dryRun）。

### 6.2 代码化批量修复

新增一次性修复入口（XXL-JOB 或管理端运维接口），逻辑如下：

1. 扫描满足条件的凭证：
   - `t_accounting_voucher.status IN (2, 4)`；
   - 同一凭证存在 `status = 2` 和 `status <> 2` 的未删除分录；
   - 不存在 `orig_voucher_no` 指向的反向凭证；
   - 未过账分录无 `t_account_detail` 明细；
   - 本地消息存在 `SENT` 或失败记录对应未过账分录。
2. 逐笔获取分布式锁与数据库事务：
   - 仅为未过账分录追加新的补偿尝试消息；
   - 不修改/删除原 `SENT` 消息；
   - 已过账分录不生成任何新消息；
   - 余额不足的跳过并记录。
3. 补偿任务/消费端按正常幂等路径补记缺失分录；
4. 完成后校验：
   - 全部非缓冲分录 POSTED；
   - 凭证 POSTED；
   - 事务与流水 SUCCESS；
   - 每个 `(voucher_no, entry_id)` 账户明细恰好一条。

### 6.3 紧急兜底

如上线窗口紧急，仅允许对已核验的少量内部账户消息做受控临时处理，并记录审计；禁止全表批量更新 `t_local_message.status`，禁止批量点击流水重试，禁止对已有反向凭证的数据直接重放。

---

## 7. 分阶段实施计划

### Phase 0：止血与准备（0.5 天）

| 编号 | 任务 | 产出 | 验收 |
|---|---|---|---|
| P0-1 | 暂停 `hangingJournalCompensationJob` | 调度配置变更记录 | PROCESSING 样本不再被超时扫描 |
| P0-2 | 核对受影响账户余额并补足 | 余额核对清单 | 待补记金额 <= 可用余额 |
| P0-3 | 备份相关表数据/开启审计 | 备份记录 | 可按 traceNo 追溯原始状态 |

### Phase 1：P0 代码硬修复（2~3 天）

| 编号 | 任务 | 涉及文件 | 验收 |
|---|---|---|---|
| P1-1 | 重试过滤已 POSTED 分录 | `PostingApplicationService`、`PostingDomainService` | 重试已有过账分录不会重复记账 |
| P1-2 | 本地消息按尝试追加，去除盲目 insert | `LocalMessageService`、`AsyncPostingDomainService` | 重试不报 `uk_business_key` |
| P1-3 | `markSent` 改为仅按 `message_id` 更新 | `LocalMessageService`、`AsyncPostingDomainService` | 消费成功不误改历史尝试 |
| P1-4 | 修复消费失败回执 | `PostingMessageConsumer`、`AbstractMqConsumer` | 余额不足不再写成功回执 |
| P1-5 | 余额不足分类与待补偿状态 | `PostingMessageConsumer`、`AsyncPostingDomainService` | 消息置消费失败并带错误码，不静默成功 |
| P1-6 | 回滚反向凭证独立 traceNo/traceSeq | `RollbackDomainService` | 回滚不报 `uk_trace_no` |
| P1-7 | 回滚作废在途/待发送消息 | `RollbackDomainService`、`LocalMessageService` | 回滚后迟到消息不重复入账 |
| P1-8 | 修正 `markFailedByBusinessKeys` 状态覆盖 | `LocalMessageService` | SENT/未消费尝试可被正确作废 |
| P1-9 | 数据库迁移脚本（先加字段/索引） | `V33__...sql` | 测试库迁移成功，旧版本兼容 |

### Phase 2：P1 架构升级（3~5 天）

| 编号 | 任务 | 涉及文件 | 验收 |
|---|---|---|---|
| P2-1 | 凭证级 `POSTING_VOUCHER` 消息模型 | `AsyncPostingDomainService`、`PostingMessagePayload`、`PostingMessageConsumer` | 一张凭证异步分录单事务完成 |
| P2-2 | 消费端事务内强幂等 | `AsyncPostingDomainService`、`PostingMessageConsumer` | 重复消息/并发消费不重复扣款、不重复明细 |
| P2-3 | 消费状态闭环与确认时机 | `AsyncPostingDomainService`、`AbstractMqConsumer` | 提交后确认，失败不误报成功 |
| P2-4 | `PostingCompensationJob` | 新增 Job Handler、配置 | dryRun 可盘点，正式模式可自动补记 |
| P2-5 | 补偿追加尝试与余额校验 | `LocalMessageService`、补偿 Job | 余额不足退避，补足后自动收敛 |
| P2-6 | 存量消息兼容与迁移 | `PostingMessageConsumer`、Job | 存量 `POSTING_ENTRY` 可正常消费 |
| P2-7 | 管理端展示与重试接口改造 | `LocalMessageApplicationService`、Controller、Frontend | 展示投递/消费状态与尝试历史 |
| P2-8 | 监控指标与告警规则 | `AccountingMetrics`、`alert-rules.yml` | 关键异常有指标和告警 |

### Phase 3：P2 存量修复与清理（2~3 天）

| 编号 | 任务 | 验收 |
|---|---|---|
| P3-1 | 执行存量修复 Job（dryRun -> 分批正式） | 两条样本及批量数据全部收敛 SUCCESS |
| P3-2 | 清理/下线旧 `uk_business_key` 相关代码与手工重置逻辑 | 代码中无按 businessKey 重置/覆盖记录的运维路径 |
| P3-3 | 消费完存量 `POSTING_ENTRY`，下线旧生产者 | 无旧消息积压 |
| P3-4 | 恢复 `hangingJournalCompensationJob`（改造后） | 不再触发强制回滚半成品 |
| P3-5 | 补全单元测试、集成测试、并发测试 | 全量测试通过 |
| P3-6 | 更新监控告警、运维手册 | 有明确处理与应急流程 |

---

## 8. 测试计划

### 8.1 单元测试

- `PostingApplicationService`：
  - 重试时跳过 POSTED 分录；
  - 已存在消息时追加尝试不冲突；
  - 部分分录已过账、部分未过账时只补未过账。
- `AsyncPostingDomainService`：
  - 重复消费同一分录/凭证幂等跳过；
  - 明细已存在但分录未 POSTED 触发告警不重复记账；
  - 余额不足抛出 `INSUFFICIENT_BALANCE` 并回滚事务；
  - 事务提交后才更新消费确认。
- `LocalMessageService`：
  - `issueCompensationAttempt` 生成 `attempt_no + 1`；
  - `markSent` 只更新指定 `message_id`；
  - 成功/失败状态机流转合法，非法流转拒绝。
- `RollbackDomainService`：
  - 反向凭证使用独立 traceNo/traceSeq，不触发唯一键冲突；
  - 回滚作废待发送尝试。
- `PostingCompensationJob`：
  - 余额不足跳过并退避；
  - 余额补足后追加尝试；
  - 超过最大次数告警转人工；
  - dryRun 不写库。
- `LocalMessageRetryJob`：
  - 仅扫描 PENDING；
  - 发送成功只置 SENT，不改 consume_status；
  - 并发抢占只有一个实例发送。

### 8.2 集成测试

- 完整链路：提交流水 -> 生成凭证 -> 异步消息 -> MQ 消费 -> 账户过账 -> 凭证/事务/流水成功；
- 余额不足 -> 无部分过账 -> 补足余额 -> 自动补偿成功；
- 已有部分过账存量数据 -> 修复 Job 只补未过账分录；
- 重复投递/重复消费 -> 只生成一条账户明细；
- 回滚后迟到消息 -> 被状态/消费端拦住，不入账；
- 同一 traceNo 重新提交 -> 幂等返回旧结果；
- 资产负债平衡校验：凭证过账前后试算平衡。

### 8.3 并发与性能测试

- 同一凭证多线程重复消费：只有一个事务成功扣款，其他幂等跳过；
- 多账户加锁顺序验证：按 `account_no` 升序，避免死锁；
- 补偿 Job 分片并发执行无重复尝试；
- 实时入账 P99 <= 500ms、余额查询 P99 <= 100ms 不退化。

---

## 9. 上线与回滚方案

### 9.1 上线顺序

1. DDL 兼容变更（新增字段、放宽唯一约束前先双写/灰度）；
2. 部署 Phase 1 代码修复（关闭新凭证级消息开关，`accounting.messaging.voucher-level.enabled=false`）；
3. 观察回归：重试不冲突、消费失败不再成功回执、回滚正常；
4. 部署 Phase 2 代码，开启凭证级消息灰度（先指定业务线/租户/白名单）；
5. 验证后全量开启，启动 `PostingCompensationJob` dryRun；
6. dryRun 报告审核后分批正式修复存量；
7. 恢复改造后的 `hangingJournalCompensationJob`。

### 9.2 回滚方案

- 代码回滚：关闭新消息模式开关，回退到 Phase 1 兼容模式；消费端保留对 `POSTING_VOUCHER` 与 `POSTING_ENTRY` 双兼容，避免在途消息丢失；
- 数据变更不回滚 `attempt` 记录，只暂停补偿 Job；
- 保留旧字段与旧路径兼容期，不立即删除 `status`、`uk_business_key` 等数据库结构，待稳定后清理。

### 9.3 兼容性要求

- 新旧版本消费端并存期间：
  - 新版本能消费旧 `POSTING_ENTRY`；
  - 旧版本是否消费新 `POSTING_VOUCHER` 不兼容，因此必须先全量升级消费端，再开启新消息生产；
  - 通过消费者组/消息 tag 灰度切换，避免旧节点消费新格式消息失败。

---

## 10. 验收标准

1. 任意重试、重复投递、补偿重放均不会重复生成 `t_account_detail` / `t_sub_account_detail`；
2. 余额不足时该凭证异步分录无部分过账；补足余额后可自动补偿成功；
3. 凭证/事务/流水状态与分录状态一致：不再出现外部已过账、内部未过账且记录为失败/挂起无法收敛；
4. 页面本地消息可区分投递状态与消费状态、展示尝试记录，不再出现“SENT 即成功”的误解；
5. 回滚、红冲、重新发起流程满足 `uk_trace_no`、`uk_business_key` 等唯一约束；
6. `hangingJournalCompensationJob` 不会误自动回滚待补偿数据；
7. 补偿 Job 具备分片、限流、最大次数、告警与人工接管能力；
8. 现有单元测试全部通过，新增幂等/并发/余额不足/补偿/回滚测试覆盖核心路径；
9. 监控指标和告警生效，运维不再需要手工修改 `t_local_message.status`。

---

## 11. 待评审确认事项

以下决策需评审确认后再进入编码：

1. **余额不足的业务语义**：
   - 选择 A（推荐）：零部分过账时进入待补偿，凭证显示失败原因“余额不足待资金补足”，补足后自动补偿成功；
   - 选择 B：余额不足仍作为最终失败，必须由业务更换新 traceNo 重新发起，不自动补偿。
2. **是否引入独立业务状态**：
   - 是否新增凭证/流水 `WAIT_FUNDS` 状态（需同步前端、枚举、报表、MQ 消费）；
   - 或沿用 `FAILED + fail_reason + consume_status=FAILED/INSUFFICIENT_BALANCE`，不改业务状态枚举。
3. **异步过账原子边界**：
   - 是否将全部异步非缓冲分录统一为凭证级单事务（推荐）；
   - 混合“实时 + 异步”分录的凭证，异步失败时实时分录是否仍允许单边冲回，需财务确认。
4. **补偿策略参数**：
   - 最大补偿次数（建议 10 次）、退避间隔、跨日/跨会计日处理策略、人工接管 SLA。
5. **存量修复执行方式**：
   - 修复 Job 正式批次大小、分片数、执行窗口；
   - 是否需要独立运维接口按 `traceNo` 精确重驱。
6. **回滚与同 traceNo 重开**：
   - 是否仅支持新 traceNo；是否新增业务“失败重开”接口。

---

## 12. 涉及文件总览

### 新增

- `accounting-core/src/main/resources/db/migration/V33__local_message_attempt_and_consume_status.sql`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/enums/BizTypeEnum.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/enums/ConsumeStatusEnum.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/enums/MessageErrorCode.java`（或常量类）
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/VoucherPostingPayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/PostingCompensationJobHandler.java`

### 修改

- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/persistence/entity/LocalMessagePO.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/LocalMessageService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessageConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/AbstractMqConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessagePayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/RollbackDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/LocalMessageApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageRetryJob.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageDeadLetterJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/HangingJournalCompensationJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/interfaces/LocalMessageOpsController.java`
- `accounting-api/src/main/java/com/kltb/accounting/api/response/LocalMessageResponse.java`
- `accounting-api/src/main/java/com/kltb/accounting/api/request/LocalMessagePageQueryRequest.java`
- 前端本地消息页面及重试操作相关组件
- `accounting-core/src/main/resources/alert-rules.yml`

### 测试

- `PostingApplicationServiceTest`
- `AsyncPostingDomainServiceTest`
- `PostingMessageConsumerTest`
- `LocalMessageRetryJobTest`
- `LocalMessageDeadLetterJobHandlerTest`
- `RollbackDomainServiceTest`
- 新增 `PostingCompensationJobHandlerTest`、`LocalMessageServiceTest`（如无）、并发集成测试
