# 记账异步过账幂等与本地消息补偿——代码核查报告

> 评审日期：2026-12-16  
> 评审性质：只读代码/数据库结构核查与架构评审；本阶段未修改业务代码、未执行数据库迁移、未修改任何业务数据。  
> 评审依据：当前仓库代码、`accounting-core/src/main/resources/db/migration/` 下 V1~V32 迁移脚本、现有测试，以及此前对运行库的只读查询结果。  
> 说明：本文以代码证据为准；无法从代码或仓库确认的运行环境行为统一标记为“待确认”。

---

## 1. 核查范围与总体结论

### 1.1 模块范围

| 模块 | 是否存在 | 核查内容 |
|---|---|---|
| `accounting-api` | 是 | 请求/响应 DTO、`ResultCode` |
| `accounting-core` | 是 | 记账入口、过账、异步消息、MQ 消费、回滚/红冲、Job、持久层、迁移脚本、单测 |
| `accounting-job` | 否（独立模块不存在） | Job Handler 全部位于 `accounting-core/.../infrastructure/job` |
| `accounting-ui` | 是 | `journal` 页面展示本地消息明细；未检索到调用 `LocalMessageOpsController` 的页面代码 |

### 1.2 总体结论

1. **线上问题的直接技术链路成立**：`doExecutePosting` 重试时不过滤已 POSTED 分录，`writeAsyncPostingMessage` 以 `entryId` 作为 `business_key` 直接插入 `t_local_message`，触发 `uk_business_key` 冲突。
2. **消费失败语义存在严重缺陷**：余额不足（`ResultCode.INSUFFICIENT_BALANCE = "2001"`）不属于 `RollbackDomainService.isRetryable` 认可的可重试异常，`PostingMessageConsumer` 会进入“不可重试异常 → 单边回滚 → 正常返回”分支，基类随后写入 `t_message_receipt.status = 1` 成功回执。
3. **现有回滚机制不能可靠完成“已过账分录冲回”**：反向凭证复用原凭证的 `trace_no/trace_seq`，必然与 `t_accounting_voucher.uk_trace_no` 冲突；反向分录号固定 `REV_ENTRY+序号`，第二次跨凭证回滚还会与全局 `uk_entry_id` 冲突；反向凭证只有主表记录，没有 `t_accounting_voucher_entry` 分录记录，却直接写入了反向账户明细。
4. **消费端缺少凭证级并发/状态保护**：只在事务提交后的状态联动阶段使用凭证分布式锁；真正的余额更新、明细写入、分录更新事务没有凭证锁，也没有校验凭证状态，更没有在取得账户行锁后重新读取分录最新状态。
5. **消息状态无法闭环**：`t_local_message.status` 只表达投递侧状态；`SENT` 不代表消费成功；消费失败不回写消息，`SENT` 消息不会被补偿 Job 扫到；现有 `t_message_receipt` 以 RocketMQ `msgId + consumerGroup` 为唯一键，不能把重投的新 `msgId` 关联回原本地消息。
6. **现有代码已具备一部分幂等基础，但分散且不完整**：`uk_trace_no`、两份账户明细表的 `uk_voucher_no(voucher_no, entry_id)`、账户/子账户/凭证/分录的乐观锁 `@Version` 与受影响行数校验、按 `account_no` 排序加锁、提交入口 trace 幂等锁、凭证互斥锁（提交过账/红冲已用）等。它们不是“没有防护”，但防护之间存在竞态和异常处理错位。
7. **原方案 V33 迁移不能原样上线**：当前最新迁移是 `V32__period_end_transfer_dicts.sql`，不存在 V33；`application.yml` 中 `spring.flyway.enabled: false`；原 V33 的存量回填 `WHERE biz_type IS NULL OR biz_type = ''` 在新增 `NOT NULL DEFAULT 'POSTING_ENTRY'` 后不会命中任何行；立即删除 `uk_business_key` 存在新旧版本混跑风险。

---

## 2. 实际代码调用链

### 2.1 记账入口到凭证生成

`JournalingApplicationService.submitJournal`（`accounting-core/src/main/java/com/kltb/accounting/core/application/service/JournalingApplicationService.java:75-122`）：

1. 校验明细金额合计、`tradeType`、`customerType`。
2. 以 `RedisKeyConstants.Lock.Idempotent.trace(traceNo, traceSeq)` 加分布式锁（wait=0，lease=-1 watchdog），锁内执行 `doSubmit`。
3. `doSubmit` 先调用 `journalingDomainService.checkIdempotent(traceNo, traceSeq)`；实现只是 `businessRecordRepository.selectByTraceNo(traceNo, traceSeq)`（`JournalingDomainService.java:64-66`）。**只要记录存在，无论状态是 PROCESSING/SUCCESS/FAILED/REVERSED，都直接返回幂等响应**，不会重新处理。
4. `determineAccountingDate` 读取全局会计日期缓存，如当前会计日已日切归档则自动推进到下一日并更新缓存（`JournalingDomainService.java:77-84`）。
5. `journalingDomainService.persistJournal` 在 `TransactionTemplate` 内写 `t_business_record`、`t_business_detail`、`t_transaction`（`JournalingDomainService.java:107-163`）。
6. 预开户检查、自动开户通过 `accountPreCheckDomainService.preCheckAndOpenAccounts` 完成。
7. `voucheringApplicationService.generateVoucher` 在**一个 `TransactionTemplate`** 内完成（`VoucheringApplicationService.java:206` 起）：写 `t_accounting_voucher` 与 `t_accounting_voucher_entry`（`VoucheringDomainService.java:272-273` 写入 `unilateral`/`buffered` 标志）；写辅助核算；当分录命中缓冲规则时组装并写入 `t_buffer_posting_detail`；回填凭证 `txnNo`；回填事务关联账户数。`VoucheringDomainService.java:240` 将凭证 `postingType` 设置为 `PostingTypeEnum.AUTOMATIC`。
8. 如果生成了凭证，调用 `postingApplicationService.executePosting`；返回后如果凭证 `POSTED` 或满足 `isJournalLogicallySuccess`（所有非缓冲分录已 POSTED，且缓冲分录均已进入缓冲明细队列，`JournalingApplicationService.java:870-908`），则将流水、事务更新为 SUCCESS。
9. 异常处理：
   - `DuplicateKeyException`：视为入口并发，查询已有流水并返回幂等响应（`:104-109`）；注意这也会把某些意外的唯一键冲突当作幂等成功返回，需要结合具体场景审视。
   - `AccountException` / `RuntimeException`：调用 `executeFullJournalRollback` 整笔回滚后重抛（`:110-120`）。

### 2.2 过账编排与重试

`PostingApplicationService`（`accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingApplicationService.java`）：

1. `executePosting` 带内存重试循环（`:69-98`）：`MAX_RETRY = 3`，重试延迟 `{10s, 30s, 60s}`（`:61-62`）。异常时只有在“重试耗尽”或“不可重试”时调用 `rollbackDomainService.markTransactionFailed`，再抛出异常。
2. `doExecutePosting`（`:103-232`）：
   - 事务/锁外读取凭证（`:107`），仅允许状态 `PENDING(1)` 或 `FAILED(4)`（`:111-115`）。
   - 事务/锁外读取所有非缓冲分录（`:118-122`），**只过滤 `buffered == 1`，不过滤 `POSTED` 分录**。
   - 校验所有非缓冲分录有账户号，账户号去重排序后批量查询账户并校验存在/可记账（`:125-147`）。
   - 获取**凭证互斥锁** `RedisKeyConstants.Lock.Voucher.voucherMutex(voucherNo)`（wait=0，lease=60s，`:150-152`）。
   - `TransactionTemplate` 内执行（`:156-223`）：
     a. 用锁外读到的 voucher 对象设置 `POSTING` 并 `updateById`（`:158-159`）；
     b. 分流实时（`unilateral == 1`）与异步（非缓冲且非实时）分录（`:162-174`）；
     c. 实时分录按 `accountNo` 排序后调用 `postingDomainService.executeRealTimePosting`（`:176-180`）；
     d. 对所有异步分录逐条调用 `writeAsyncPostingMessage` 写入本地消息并放入 `pendingMessages`（`:182-186`）；
     e. 无异步分录则凭证置 `POSTED`，有异步分录保持 `POSTING`（`:188-196`）；
     f. 无异步时事务置 SUCCESS，否则保持 PROCESSING（`:198-213`）。
   - 事务提交后逐条发送 `pendingMessages`（`:225-228`）；发送失败只记录日志，保持消息 `PENDING` 等待 Job。
3. 关键事实：
   - 每次重试都把全部异步分录重新 `writeAsyncPostingMessage` → `LocalMessageService.save` → `localMessageMapper.insert` → 第二次必然触发 `uk_business_key`。
   - 重试也把已 POSTED 的实时分录再次送入 `executeRealTimePosting`；即使账户行被重复更新，后续明细唯一键会让事务回滚，但整次重试被当作失败处理，进而 `markTransactionFailed` 再次把凭证/事务/流水置失败。
   - 锁在读取凭证和分录之后获取，锁内不重新读取数据库状态；等待锁期间状态可能已变化，只靠 `@Version` 乐观锁兜底。
   - `executePosting` 的同步退避总时长可达 10+30+60=100s，而凭证锁固定 lease 60s，存在持锁线程 sleep 期间锁过期、其他线程进入的窗口；同时阻塞调用线程。

### 2.3 实时过账

`PostingDomainService.executeRealTimePosting`（`accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingDomainService.java:61-308`）：

- 校验凭证/txnNo，查找预冻结记录与入金冻结规则。
- 对传入分录账户去重后调用 `accountRepository.selectForUpdateBatch(accountNos)` 批量加行锁（`:103`）；`AccountRepository.selectForUpdateBatch` 会过滤空值、按账户号排序后调用 Mapper（`AccountRepository.java:144-156`）。
- 逐账户 `subAccountRepository.selectForUpdate(accountNo)` 锁定子账户（`:109-112`）。
- 预校验所有目标账户存在、可过账（`:114-119`）。
- 逐分录计算余额（`AccountBalanceCalculator.calculate`，绝对值法则，内部在余额不足时抛 `AccountException(ResultCode.INSUFFICIENT_BALANCE)`，结果码 `"2001"`，见 `AccountBalanceCalculator.java:78,182,223`、`ResultCode.java:30`），更新主账户、子账户、冻结记录，创建入金冻结记录。
- 更新分录状态为 `POSTED` 并 `accountingVoucherRepository.updateEntryById(entry)`（`:294-297`）；最后批量插入 `t_account_detail`、`t_sub_account_detail`（`:300-304`）。
- **未做**：入口未按分录状态跳过 `POSTED`；未检查未 POSTED 分录是否已存在明细；未在取得账户锁后刷新分录状态。
- 已有保护：账户/子账户 PO 带 `@Version`，Repository 受影响行数为 0 时抛 `OPTIMISTIC_LOCK_FAILED`（`AccountRepository.java:174-184`，`PersistenceAffectedRowsEnforcementTest` 覆盖）；明细表唯一键 `uk_voucher_no(voucher_no, entry_id)`（`V2__account.sql:77,108`）；整个实时过账在 `doExecutePosting` 的同一个 `TransactionTemplate` 内。

### 2.4 异步消息写入与投递

`AsyncPostingDomainService`（`accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`）：

- `writeAsyncPostingMessage`（`:73-100`）：
  - 构造 `PostingMessagePayload(voucherNo, entryId, accountNo, subjectCode, debitCredit, changeDirection, amount, accountingDate, currency, summary)`；
  - 新 UUID 作为 `messageId`；`businessKey = entryId`；`tag = POSTING_ENTRY`；`status = PENDING`；`retryCount = 0`；`maxRetry = 3`；`nextRetryTime = now`；
  - 直接 `localMessageService.save(message)` → `localMessageMapper.insert(po)`（`LocalMessageService.java:56-76`）。
- `sendAsyncPostingMessage`（`:111-134`）：`rocketMqProducerTemplate.send(topic, tag, messageId, body)`；`sendResult != null` 时调用 `localMessageService.markSent(message.getMessageId())`。`RocketMqProducerTemplate` 发送异常/未配置 producer 返回 null，不抛异常。
- `LocalMessageService.markSent`（`LocalMessageService.java:90-105`）：条件为 `message_id = ? OR business_key = ?`，没有状态条件判断，执行 `status = SENT, send_time = now`。
- **消费成功后调用 `localMessageService.markSent(payload.getEntryId())`**（`:337-338`），按 `business_key` 更新该分录相关消息；当前只有单条记录时看不出问题，引入追加式多 attempt 后会误更新同 `business_key` 的所有尝试。

### 2.5 MQ 消费入口与消费回执

`AbstractMqConsumer`（`accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/AbstractMqConsumer.java:85-136`）：

- 使用 RocketMQ 的 `message.getMsgId()` + `consumerGroup` 查询 `t_message_receipt.isSuccessConsumed`，已成功则直接 `CONSUME_SUCCESS` 跳过（`:95-100`）。
- 调用子类 `doConsume(data, message)`（`:107-109`）。
- 只要 `doConsume` 正常返回（不抛异常），就写入 `status = 1` 成功回执并返回 `CONSUME_SUCCESS`（`:110-119`）。
- 只有抛出异常时，基类才写入 `status = 2` 失败回执并返回 `RECONSUME_LATER`（`:121-134`）。
- 回执写入异常被捕获并只记日志，仍按业务结果返回（`saveReceipt` `:219-233`）。
- `t_message_receipt` 唯一键是 `(message_id, consumer_group)`（`V7__infra.sql:69`），`message_id` 是 RocketMQ 的 `msgId`；本地消息重投（即使 payload 相同、Message Keys 是本地 `message_id`）会生成新的 broker `msgId`，因此**基类去重不能防止同一本地消息的再次投递，只能防止同一 broker 消息的本地回执重试重复**。

`PostingMessageConsumer`（`accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessageConsumer.java:51-86`）：

1. `message.getReconsumeTimes() >= 3`：尝试 `executeRollbackOnAsyncFailure(voucherNo, entryId, "重试超过最大次数 3")`，捕获并记录回滚异常，然后 **`return`**（`:52-64`）。正常返回 → 基类写 `status=1` 成功回执并 ACK。
2. 正常路径：`transactionTemplate.execute(() -> asyncPostingDomainService.consumeAsyncPostingMessage(payload))`（`:66-70`），提交后再调用 `syncVoucherStatusIfAllPosted(voucherNo)`（`:72`）。
3. `catch (Exception e)`：
   - `!rollbackDomainService.isRetryable(e)` → 调用 `executeRollbackOnAsyncFailure`，然后 **`return`**（`:73-80`）。正常返回 → 基类写 `status=1` 成功回执并 ACK。
   - 可重试 → 重新抛出（`:81-84`）→ 基类写 `status=2` 失败回执并返回 `RECONSUME_LATER`。
4. `RollbackDomainService.isRetryable`（`RollbackDomainService.java:470-486`）只识别 `AsyncRetryException`、`PessimisticLockingFailureException`、`TimeoutException`、`TransientDataAccessResourceException`（递归 cause）。`AccountException("2001")` 不属于可重试异常 → 余额不足直接走单边回滚并返回成功 ACK 分支。

### 2.6 异步消费过账核心逻辑

`AsyncPostingDomainService.consumeAsyncPostingMessage`（`AsyncPostingDomainService.java:155-341`）实际在消费者外层 `TransactionTemplate` 中执行：

1. 参数非空校验（`:157-166`）。
2. 查询该凭证的所有分录并筛出 `payload.entryId`（`:169-174`）；若 `entry.status == POSTED` 直接 `return`（`:181-184`，幂等跳过；**不校验该已过账分录的明细是否存在**）。
3. 查询凭证，校验凭证存在且 `txnNo` 非空（`:187-195`）；**没有校验凭证状态**（`REVERSED`/`FAILED` 不拦截），也没有查反向凭证。
4. 先非锁定读取主账户并校验，再 `selectForUpdateBatch(singletonList(accountNo))` 锁主账户（`:198-210`），`subAccountRepository.selectForUpdate` 锁子账户（`:212-216`）。
5. **使用 payload 的 `amount`、`debitCredit`、`changeDirection`、`accountNo`、`subjectCode`、`currency`、`summary` 计算余额与写明细**（`:223-327`），凭证/分录仅用于读取 `voucher/entry` 元信息和最终更新状态，金额方向没有以数据库分录为权威来源。消息体过期或被篡改会误导记账。
6. 更新子账户（`:267-269`）→ 更新主账户（`:272-275`）→ 插入 `t_account_detail`（`:277-300`）→ 存在子账户时插入 `t_sub_account_detail`（`:302-327`）→ 更新分录 POSTED（`:329-332`）→ `updateStatusIfAllNonBufferPosted`（`:334-335`）→ `localMessageService.markSent(payload.getEntryId())`（`:337-338`）。
7. **无凭证级锁**；分录的 `POSTED` 检查发生在取得账户行锁之前；取得行锁后没有重新读取分录/凭证。两个消费者若都先读到未过账，第二个会在更新账户后插入明细时撞 `uk_voucher_no(voucher_no, entry_id)` 回滚；如果第二笔更新分录发生冲突，乐观锁版本也可能拦截。数据库唯一键和乐观锁是最后的防线，但重复键异常会被外层当作不可重试业务异常，触发单边回滚。
8. 消费者事务提交后，`syncVoucherStatusIfAllPosted`（`:402-423`）用凭证互斥锁 + 新事务检查 `updateStatusIfAllNonBufferPosted`，用于修复并发消费时 MySQL RR 隔离级别下“所有分录都判定未全过账”的终态遗漏；锁失败只记 warn，交由定时任务兜底。
9. `updateStatusIfAllNonBufferPosted`（`:361-392`）：所有非缓冲分录 POSTED 时，若无缓冲分录置凭证 POSTED；更新事务 SUCCESS；按凭证 `traceNo` 更新流水 SUCCESS。对有缓冲分录的凭证，业务流水/事务仍会 SUCCESS（由缓冲队列接管语义决定），凭证状态等待缓冲引擎（`BufferPostingEngineDomainService.updateVoucherStatus` 所有缓冲过账后置 POSTED）。

### 2.7 缓冲记账链路

1. 缓冲分录在凭证生成事务内写入 `t_buffer_posting_detail`（`VoucheringApplicationService.java:206` 事务块内 `persistBufferPostingDetails`）。
2. `BufferPostingEngineDomainService`：
   - 独立按账户分布式锁 `buildLockKey(detail.accountNo)`（`:228-233`），按账户汇总批处理也有独立锁（`:246-251`）。
   - `processSingleDetail(detail, isRetry)`（`:208-234`）：如果重试（手动/自动补偿）且明细 FAILED 或重试次数已达上限，先 `resetForRetry(detail.id)` 并本地置 PENDING/重试数 0；只有 PENDING 才继续；然后在账户锁内 `executePostingWithLockUpgrade`。
   - `executePostingInTransaction`（`:344-470`）在 `TransactionTemplate` 内完成账户/子账户更新、插入主/子明细、更新分录 POSTED、更新凭证状态（`updateVoucherStatus`）、写缓冲明细 SUCCESS。`accountRepository.updateById`/`subAccountRepository.updateById` 受影响行数为 0 抛乐观锁错误，`executePostingWithLockUpgrade` 在乐观锁冲突时重试最多 3 次，再升级为悲观锁（`selectForUpdate*`）；最终失败由 `handlePostingFailure` 递增 retry_count，达到上限 3 置 FAILED。
   - 汇总批处理 `executeBatchPostingForAccount`（`:479` 起）在一个事务内按 Running Balance 推导、一次性更新账户/子账户、批量写明细、逐条更新分录与缓冲明细/凭证；但读取账户时用 `selectByAccountNo`/`selectByAccountNoAndType`（`:485-495`），没有数据库悲观锁，依赖账户乐观锁版本；与实时过账事务的行锁/版本机制有交叉。
   - `BufferPostingDetailRepository.resetForRetry`（`BufferPostingDetailRepository.java:247-254`）新建 PO 只带 `id、status、retryCount、failReason` 执行 `updateById`，未带 `version`（实体有乐观锁字段）；更新是否会绕过版本条件取决于 MyBatis-Plus 乐观锁插件对 null version 的处理，需测试确认。
3. `BufferPostingApplicationService`：
   - `executeSingleMode`（`BufferPostingApplicationService.java:100-110`）：`EOD_BATCH` 分支调用的是 `executeSinglePosting` 而不是 `executeEodPosting`（现存缺陷）。
   - `executeForAccount`（`:116-141`）与 `compensateFailedDetails`（`:150-169`）都扫描 PENDING+FAILED / FAILED 明细并调用 `processSingleDetail(detail, true)`；人工重试/自动补偿会重置重试计数，且选择阶段没有 CAS/锁抢占，多实例同时选中同一明细时依赖账户锁串行，仍需确认是否会重复处理或重复失败计数。
   - `handlePostingFailure` 在异常时更新重试信息/置 FAILED；但 `processSingleDetail(detail, true)` 捕获后是否再次抛出，取决于 `executePostingWithLockUpgrade` 抛出的异常类型；代码路径需要测试覆盖。
4. `BufferPostingCompensationJobHandler` 定时扫描失败缓冲明细并调用补偿逻辑（代码位于 `infrastructure/job/`，本次核查确认存在；具体调度频率以部署配置为准）。

### 2.8 回滚、红冲、重试与流水对账

#### 2.8.1 `markTransactionFailed`

`RollbackDomainService.markTransactionFailed`（`RollbackDomainService.java:63-104`）：独立 `TransactionTemplate` 内更新 `t_transaction.status=FAILED`、`t_business_record.status=FAILED`、`t_accounting_voucher.status=FAILED`，把所有非 POSTED 分录置 FAILED。**不处理消息、不冲回已过账分录、不释放/取消缓冲明细、无锁**。

#### 2.8.2 `executeFullJournalRollback`

`RollbackDomainService.executeFullJournalRollback`（`:112-214`）：

- 校验流水存在、非 SUCCESS；若流水已是 FAILED 且 `hasPendingRollbackData` 为 false 则拒绝重复回滚。
- 用 `Idempotent.trace(traceNo, traceSeq)` 分布式锁（wait=3，lease=-1），锁内 `TransactionTemplate`：
  - 查询事务、按 traceNo/txnNo 查凭证；
  - 每张凭证：非 POSTED 分录置 FAILED；已 POSTED 分录调用 `rollbackPostedEntries`；
  - 凭证置 FAILED（带 failReason）、删除辅助核算（逻辑删除）；
  - `markFailedByBusinessKeys` 作废本地消息（只改 `status=PENDING`）；
  - 缓冲明细 `markFailedByTraceNo` 只改 PENDING/PROCESSING 为 FAILED；
  - 释放原预冻结资金；更新事务、流水 FAILED。
- `hasPendingRollbackData`（`:495-553`）：流水 PROCESSING 返回 true；凭证非 FAILED/REVERSED 返回 true；存在 POSTED/PENDING 分录返回 true；存在辅助明细返回 true；冻结未释放或事务非 FAILED 返回 true。

#### 2.8.3 `executeRollbackForAsyncFailure` 与 `rollbackPostedEntries`

`RollbackDomainService.executeRollbackForAsyncFailure`（`:222-270`）：

- 锁外读取原凭证、筛选当前 POSTED 分录（`:231-241`），再开启独立事务；**没有凭证锁/流水锁**。
- 若 `postedEntries` 非空调用 `rollbackPostedEntries`；原凭证置 FAILED；删除辅助核算；事务/流水置 FAILED。**不取消本地消息、不处理缓冲明细、不校验凭证当前状态是否已被其他消费者改变**。
- 在 `PostingMessageConsumer` 的重试超限分支，调用它的异常被 catch 吞掉后仍返回成功 ACK；在不可重试异常分支，异常会抛给基类（写失败回执并重试）。

`rollbackPostedEntries`（`:275-439`）：

- 生成 `REV + 原voucherNo` 反向凭证；**直接复制原凭证的 `txnNo`、`traceNo`、`traceSeq`**（`:283-302`）→ 因原凭证仍在表中且 `uk_trace_no(trace_no,trace_seq)` 唯一，插入必冲突；若原凭证 trace 为空也不应发生，当前表字段 NOT NULL。
- 反向凭证状态设为 `FAILED`，且**没有向 `t_accounting_voucher_entry` 插入反向分录**；循环中对每个已过账分录：
  - 反向分录号 `REV_ENTRY + 序号`（每个凭证都从 1 开始），而 `t_accounting_voucher_entry` 的 `uk_entry_id(entry_id)` 是全局唯一，跨凭证回滚会冲突；
  - 按 account_no 排序、逐个 `selectForUpdate` 账户和子账户、更新主/子余额、直接插入反向 `t_account_detail`/`t_sub_account_detail`（voucherNo=REV 凭证号，entryId=REV_ENTRYn）；
  - 原分录状态置 `FAILED`。
- 结果：即使修正 trace 冲突，也会出现“反向凭证无分录、反向明细无对应分录”的凭证-分录-明细不一致，且原分录 POSTED→FAILED 而原明细仍保留；这种事件语义需要在方案中明确（技术回滚 vs 红冲）。

#### 2.8.4 重试流水

`JournalingApplicationService.retryJournal`（`:598-649`）：

- 只允许 `t_business_record.status == FAILED`；用 `Idempotent.trace` 锁；将流水、事务置 PROCESSING；按 traceNo 查凭证，无凭证尝试重新生成；有凭证调用 `postingApplicationService.executePosting`；仅当返回 `VoucherStatusEnum.isPosted` 时把流水置 SUCCESS；异常时 `markJournalFailed` 恢复流水/事务/凭证/分录失败状态。
- 若凭证存在且带有已 POSTED 分录/已存在本地消息，重试同样触发前述重复消息唯一键及重复过账路径。
- UI 流水页“重试”调用 `retryJournal`，确认提示为“将重新生成凭证并执行过账”（`accounting-ui/src/views/business/journal/index.vue:942-958`），但代码对已有凭证是复用旧凭证重试过账，不会新建凭证；与提示文案存在偏差。

#### 2.8.5 红冲

`ReversalDomainService`（`ReversalDomainService.java`）：

- `executeReversal` 先锁外校验，再用 `Lock.Voucher.voucherMutex(origVoucherNo)` 加锁，锁内双重读取校验（`:74-100`）。
- `validateReversable`：原凭证必须 `POSTED`、所有分录 `POSTED`、无 `orig_voucher_no` 指向的已有红冲记录（`:226-256`）。
- 事务内生成独立红冲凭证号 `businessNoGenerator.generateVoucherNo("REV", accountingDate)`（`:112`）、新 `traceNo` + `traceSeq=1`（`:273-274`）、新红冲分录号 `businessNoGenerator.generateEntryId("REV_ENTRY")`（`:306`），复制辅助核算，调用 `executeRealTimePosting` 走标准实时过账，红冲凭证置 POSTED，原凭证置 REVERSED（`:122-181`）。
- 这是当前代码中回滚/红冲中较完整的实现：独立分布式锁、独立凭证号/traceNo/entryId、完整分录、账户与明细同事务、原凭证 REVERSED、重复红冲校验。与 `RollbackDomainService` 的“技术回滚”是两套不同语义和实现。

#### 2.8.6 挂起流水补偿

`HangingJournalCompensationJobHandler`（`HangingJournalCompensationJobHandler.java:47-104`）：扫描超时 PROCESSING 流水（默认 5 分钟）调用 `journalingApplicationService.reconcileHangingJournal`；扫描超时 POSTING 凭证调用 `syncVoucherStatusIfAllPosted`。

`reconcileHangingJournal`（`JournalingApplicationService.java:706-804`）：

- 持 trace 锁，锁内重新读取流水，仅处理 PROCESSING。
- 无凭证：尝试重新预开户/生成凭证并过账；失败则 `executeFullJournalRollback`。
- 凭证 PENDING/FAILED：直接调用 `postingApplicationService.executePosting`；异常则 `executeFullJournalRollback`（`:755-774`）。
- 凭证 POSTING：满足 `isJournalLogicallySuccess` 则补状态成功并同步凭证终态；否则若流水创建时间早于 30 分钟前，直接 `executeFullJournalRollback("掉单超时超过30分钟未完成")`（`:775-791`）。
- 凭证 POSTED：补流水/事务 SUCCESS。
- 该逻辑会在长时间余额不足等待、部分过账或回滚后重试失败时触发强制整笔回滚，与“自动补偿/等待资金”的目标存在直接冲突。

#### 2.8.7 凭证异常重试

`PostingMonitorDomainService.retryAbnormalVoucher`（`PostingMonitorDomainService.java:300-345`）：允许 `FAILED` 或 `POSTING` 凭证重试，最大 5 次（`MAX_RETRY_COUNT = 5`），调用 `postingApplicationService.executePosting`，异常后递增 `retry_count` 并记录 `fail_reason`。但 `PostingApplicationService.doExecutePosting` 只允许 `PENDING/FAILED`，传入 `POSTING` 会抛 `VOUCHER_STATUS_ILLEGAL`；允许范围不一致，属现存缺陷。另外 `getAbnormalVouchers` 使用 `selectByStatusAndDateRange`（见第 4 节 SQL 缺陷）。

### 2.9 定时任务与运维入口

| 组件 | 文件 | 实际行为 |
|---|---|---|
| `LocalMessageRetryJob` | `infrastructure/job/LocalMessageRetryJob.java` | 默认扫描 `status=PENDING AND next_retry_time<=now`（最多 100 条），`claimForSend` CAS 抢占后发送；成功 `markSent(messageId)`；失败退避（10/30/60/120/300s），达到 maxRetry 置 FAILED。支持参数 `retryFailed=true`/`mode=failed`/`mode=all`，额外扫描 FAILED 消息重发同一行。 |
| `LocalMessageDeadLetterJobHandler` | `infrastructure/job/LocalMessageDeadLetterJobHandler.java` | 扫描 `status=FAILED`、`retry_count<maxRetry(默认10)`、`update_time<=now-5min`、近 7 天内消息；`claimForDeadLetter` 抢占后重发原 payload，成功 markSent，失败递增 `retry_count`，达到上限只打告警日志。 |
| `LocalMessageApplicationService.replay` | `application/service/LocalMessageApplicationService.java:79-114,157-196` | 手动重放指定 messageId；若消息已是 `SENT` 直接当作成功返回；否则直接发送原 payload，无抢占/锁；成功 markSent，失败递增 retry_count。 |
| `LocalMessageApplicationService.reset` | 同上 `:128-155` | 按 messageId 或时间范围把 FAILED 消息重置为 PENDING、`retry_count=0`、`next_retry_time=now`；只对 status=FAILED 生效。 |
| `LocalMessageOpsController` | `interfaces/LocalMessageOpsController.java` | 暴露 `POST /accounting/ops/local-messages/page|replay|reset`。 |
| `HangingJournalCompensationJobHandler` | `infrastructure/job/HangingJournalCompensationJobHandler.java` | 超时流水推进/状态对齐，含 30 分钟强制整笔回滚（见 2.8.6）。 |
| `BufferPostingCompensationJobHandler` | `infrastructure/job/` | 定时补偿失败缓冲明细（调用缓冲补偿服务）。 |

---

## 3. 事务边界、锁与并发控制

### 3.1 关键事务边界

| 流程 | 事务范围 | 锁/并发控制 | 备注 |
|---|---|---|---|
| 提交流水持久化 | `JournalingDomainService.persistJournal` 内 `TransactionTemplate` | 外层 trace Redis 锁（`submitJournal`） | 流水、流水明细、事务同事务 |
| 凭证生成 | `VoucheringApplicationService.generateVoucher` 内 `TransactionTemplate` | 外层 trace Redis 锁 | 凭证、分录、辅助核算、缓冲明细、txnNo 回填同事务 |
| 过账提交 | `PostingApplicationService.doExecutePosting` 内 `TransactionTemplate` | 外层凭证 Redis 锁（wait0/lease60）；实时账户/子账户行锁由 Domain 加；实体乐观锁 | 实时更新+写本地消息+凭证/事务状态同事务；MQ 发送在事务外 |
| 异步消费（单分录） | `PostingMessageConsumer` 外层 `TransactionTemplate` + `consumeAsyncPostingMessage` | **无凭证锁**；主/子账户 `SELECT FOR UPDATE`；实体乐观锁；明细唯一键 | 消费事务提交后另起 `syncVoucherStatusIfAllPosted`（凭证锁+新事务） |
| 缓冲单条/批量 | `BufferPostingEngineDomainService` `TransactionTemplate` | 按账户 Redis 锁；账户更新依赖乐观锁，重试升级悲观锁 | 与实时过账锁体系不完全一致 |
| 异步失败单边回滚 | `RollbackDomainService.executeRollbackForAsyncFailure` 内 `TransactionTemplate` | **无分布式锁**；账户/子账户 `SELECT FOR UPDATE` | 回滚前查询 POSTED 分录在事务外 |
| 整笔流水回滚 | `executeFullJournalRollback` 内 `TransactionTemplate`，外包 trace Redis 锁 | trace Redis 锁；账户分散加锁 | 未使用凭证锁；与消费者可能并发 |
| 红冲 | `ReversalDomainService` 内 `TransactionTemplate`，外包凭证 Redis 锁 | 凭证 Redis 锁 + 账户行锁 | 独立 trace/凭证/分录，较完整 |
| 消息发送重试 Job | 每条消息无整体事务，多次独立 SQL 更新 | `claimForSend` 条件 CAS（含 next_retry_time<=now） | `claimForDeadLetter` 缺 CAS 条件，见 5.3 |
| 运维重放/重置 | 独立 SQL 更新 | 无抢占锁 | 与 Job 并发可达重复投递/覆盖状态 |

### 3.2 锁与并发问题

1. **凭证锁覆盖不完整**：`doExecutePosting` 与 `ReversalDomainService` 用同一 `RedisKeyConstants.Lock.Voucher.voucherMutex(voucherNo)`，但 `PostingMessageConsumer` 的记账事务、`executeRollbackForAsyncFailure`、`markTransactionFailed` 都没拿该锁。提交过账、消费者、回滚/红冲之间可以在同一凭证上并发。
2. **读取在锁外/事务外**：`doExecutePosting` 在拿到凭证锁前已读取 voucher 与 entries；`executeRollbackForAsyncFailure` 在事务外筛选 postedEntries；`consumeAsyncPostingMessage` 在锁账户前检查分录 POSTED，锁后不刷新；`ReversalDomainService` 做了锁内双重读取，可作为正面参照。
3. **账户加锁顺序**：`AccountRepository.selectForUpdateBatch` 会排序；`PostingApplicationService` 对实时分录按 accountNo 排序；`RollbackDomainService` 对回填分录排序；单账户消费天然单锁。总体加锁顺序基础存在。后续若做凭证级消费，必须一次性按 accountNo 升序锁定凭证涉及的全部账户，避免跨账户死锁。
4. **事务/锁内重试 sleep 与固定 lease**：`PostingApplicationService.executePosting` 的 `executePosting` 在 `doExecutePosting` 返回/抛出后才 sleep，实际锁在 `doExecutePosting` 内部释放后才 sleep，所以不是“持锁 sleep 100s”；但 `doExecutePosting` 内事务+实时过账占用时间与 lease 60s 需要评估，且同步重试最坏阻塞调用线程约 100s。更关键的是重试时凭证/分录重新读取，**锁外读取的过期数据问题依然存在**（重试循环每轮再次读取并锁，但在锁前读取）。修正说明：经核对代码，sleep 位于 `doExecutePosting` 外部，不持锁 sleep；此处风险主要是同步阻塞与锁前读取/锁租期。
5. **锁释放早于事务提交**：`DistributedLockTemplate.execute` 包裹 `transactionTemplate.execute`，事务在锁内提交，正常路径提交发生在解锁前；`executeFullJournalRollback` 同理；`syncVoucherStatusIfAllPosted` 锁包事务；没有发现“提交后立即释放锁但事务异步提交”的实现（`TransactionTemplate` 同步提交）。但消费主事务与后续 `syncVoucherStatusIfAllPosted` 锁之间有一个提交后的空窗，靠后者锁内重查与定时任务兜底。

---

## 4. 数据库结构与 SQL 约束核查

### 4.1 核心表与约束

| 表 | 迁移脚本 | 关键字段/状态 | 唯一/查询索引 |
|---|---|---|---|
| `t_local_message` | `V7__infra.sql:33-51` | `message_id`, `topic`, `tag`, `business_key`, `payload`, `status`（1待发送/2已发送/3发送失败/4已确认，类注释 CONFIRMED 预留），`retry_count`, `max_retry`, `next_retry_time`, `send_time`, `is_delete` | `uk_message_id(message_id)`、**`uk_business_key(business_key)`**、`idx_create_time(create_time,topic,status)`；**无 tenant_id 字段，MyBatis 租户拦截器忽略该表** |
| `t_message_receipt` | `V7__infra.sql:53-72` | `message_id`（rocketmq msgId）, `business_key`, `consumer_group`, `topic`, `status`（1成功/2失败）, `error_code/message`, `payload`, `received_time`, `processed_time`, `is_delete` | `uk_message_id_consumer(message_id,consumer_group)`、`idx_business_key`、`idx_received_time`；不存本地 `t_local_message.message_id` |
| `t_account_detail` | `V2__account.sql:77-80` | 余额流水明细，`voucher_no`, `entry_id`, pre/post/amount 等 | **`uk_voucher_no(voucher_no, entry_id)`**、`idx_accounting_date`、`idx_txn_no`、`idx_trace_no` |
| `t_sub_account_detail` | `V2__account.sql:108-110` | 子账户明细（含 balance_type），字段同上 | **`uk_voucher_no(voucher_no, entry_id)`**、`idx_accounting_date`、`idx_trace_no` |
| `t_accounting_voucher` | `V3__voucher.sql:8-38` | `voucher_no`, `txn_no`, `trace_no`, `trace_seq`, `posting_type`（**TINYINT：1手工/2机制**）, `status`（1未过账/2过账中/3已过账/4失败/5冲销）, `orig_voucher_no`, `version`, `is_delete` | `uk_voucher_no(voucher_no)`、**`uk_trace_no(trace_no,trace_seq)`**、`idx_orig_voucher_no` |
| `t_accounting_voucher_entry` | `V3__voucher.sql:41-67` | `entry_id`, `voucher_no`, `status`（1未过账/2已过账/3失败）, `unilateral`/`buffered`（后续迁移/实体字段）, `version` | **`uk_entry_id(entry_id)`（全局唯一）**、`idx_voucher_no`、`idx_accounting_date` |
| `t_business_record` | `V6__journal.sql:8-29` | `trace_no`, `trace_seq`, `status`（1处理中/2成功/3失败/4已红冲）, `version` | **`uk_trace_no(trace_no,trace_seq)`**、`idx_trade_time`、`idx_accounting_date` |
| `t_transaction` | `V6__journal.sql:48-65` | `txn_no`, `trace_no`, `status`（1处理中/2成功/3失败）, `fail_reason`, `finish_time`, `version` | `uk_txn_no(txn_no)`、`idx_trace_no`、`idx_accounting_date_status` |

说明：
- 最新迁移文件为 `V32__period_end_transfer_dicts.sql`；`V33__local_message_attempt_and_consume_status.sql` 不存在。
- 所有业务表普遍含逻辑删除 `is_delete`（0 未删），但上述唯一键（`uk_trace_no`、`uk_voucher_no`、`uk_business_key`、`uk_entry_id`、明细 `uk_voucher_no`）均未包含 `is_delete` 列；逻辑删除后仍占用唯一键。`t_local_message` 实体 `@TableLogic` 与 `selectByBusinessKeys` 显式过滤 `is_delete=0`，但物理唯一索引仍对已逻辑删除行生效。
- `t_accounting_voucher`、`t_accounting_voucher_entry`、`t_account`/子账户等实体有 `@Version`，Repository 更新受影响 0 行会抛 `OPTIMISTIC_LOCK_FAILED`/`SYSTEM_ERROR`（见 `PersistenceAffectedRowsEnforcementTest`）；`LocalMessagePO` **没有 `@Version`**。
- `application.yml:44-45` 显示 `spring.flyway.enabled: false`；迁移脚本是由 Flyway 自动应用还是人工/发布平台执行需确认。仓库 `docker/docker-compose.yml:22` 默认 `mysql:8.0`，项目背景文档标注 MySQL 5.7；生产实际数据库版本与 `sql_mode` 待确认。

### 4.2 已发现的 SQL 缺陷

`AccountingVoucherMapper.selectByStatusAndDateRange`（`accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/persistence/mapper/AccountingVoucherMapper.java:120-142`）：

```java
wrapper.apply("posting_type IN ('REALTIME', 'ASYNC')")
```

`posting_type` 是 `TINYINT`（值为 1/2，实体枚举 `PostingTypeEnum`），与字符串 `'REALTIME'`/`'ASYNC'` 比较在 MySQL 中会做数值转换：字符串按数值 0 处理（并可能产生截断警告；严格 `sql_mode` 下是否报错取决于配置），无法匹配 1 或 2。该 Mapper 被以下路径使用：
- `PostingEngineDomainService.java:91`
- `PostingMonitorDomainService.java:244,258`（异常凭证查询/监控/重试列表等）

结论倾向：该查询在运行时会返回空结果（或触发 SQL 模式相关错误），导致异常凭证监控/批量重试扫描失效；需在测试库确认实际 `sql_mode` 行为后修复为数值条件（如 `posting_type IN (1, 2)` 对应枚举码，具体以枚举定义为准）。本次评审未执行 SQL 验证，标记为“高概率缺陷，待运行库确认”。

---

## 5. MQ 发送、消费与状态闭环

### 5.1 四类状态必须区分

| 概念 | 载体 | 当前含义 | 当前问题 |
|---|---|---|---|
| RocketMQ ACK | consumer 返回值 `CONSUME_SUCCESS/RECONSUME_LATER` | broker 是否重投 | `doConsume` 捕获业务失败后正常返回仍 ACK 成功；这本身可以用于终止重试，但应与业务成功区分 |
| 本地消息投递状态 | `t_local_message.status` PENDING/SENT/FAILED | 是否已调用 MQ 发送成功 | SENT 被 UI/运维误认为业务成功；失败消费不回写 SENT；重试发送同一行覆盖历史 |
| 消费回执 | `t_message_receipt.status` 1成功/2失败，键 broker `msgId`+group | 记录某次 broker 消息在某消费组的处理结果 | 业务失败仍可能写 1；按 broker msgId 去重，不按本地 messageId；重投产生新 msgId 无法关联同一本地尝试 |
| 业务状态 | 凭证/分录/事务/流水 `status` | 业务记账结果 | 余额不足等非重试异常直接走回滚并最终 FAILED；部分过账可出现 voucher FAILED 但 entry POSTED；`WAIT_FUNDS` 等语义不存在 |

`MessageStatusEnum`（`domain/enums/MessageStatusEnum.java:20-23`）：`PENDING(1,"待发送")`、`SENT(2,"已发送")`、`FAILED(3,"发送失败")`、`CONFIRMED(4,"已确认")`；注释说明 CONFIRMED 为预留未来使用，代码中未见以 CONFIRMED 状态落库或流转的业务路径。

### 5.2 关键场景与当前代码行为

| 场景 | 当前代码实际行为 | 与期望的差距 |
|---|---|---|
| MQ 发送失败/返回 null | `sendAsyncPostingMessage` 捕获，消息保持 PENDING，Job 重试 | 基本符合“可重新投递”；但发送失败后 `markSent` 不执行；若返回 null 未告警指标需补 |
| MQ 发送成功 | 立即 `markSent` → SENT；不表示消费成功 | 缺少消费状态字段；SENT 被运维重放视为“直接成功” |
| 消费者余额不足 | 抛 `AccountException("2001")` → 事务回滚 → `isRetryable=false` → `executeRollbackOnAsyncFailure` → 正常返回 → 写成功回执 status=1并 ACK | 不应写成功回执；不应盲目单边回滚（还存在无锁/唯一键缺陷）；应记录消费失败原因与可恢复策略 |
| 消费者系统临时异常 | 若属于四类可重试异常 → 抛给基类→回执 status=2→RECONSUME_LATER；其他异常（如 `DuplicateKeyException`、普通 `RuntimeException`）视为不可重试 → 单边回滚+成功回执 | 分类过窄且非可重试异常一律触发回滚，含唯一键/数据异常等应告警而非回滚 |
| 消费事务成功但回执写入失败 | `AbstractMqConsumer.saveReceipt` 捕获异常只记日志，返回 CONSUME_SUCCESS；RocketMQ 不重投 | 本地业务已成功，业务幂等可承接后续人工/重投；回执丢失仅影响查询/去重，但当前没有本地消息消费状态兜底 |
| MQ 重复投递（同 broker msgId） | 基类按 broker msgId+group 命中成功回执跳过 | 仅防 broker 重试；重放同一本地消息产生新 broker msgId 不跳过 |
| 数据库提交成功后消费者宕机 | 业务事务已提交但回执未写；broker 重投产生新 msgId → 基类不跳过 → 进入消费业务；分录 POSTED 时提前 return → 正常返回写成功回执 | 单分录路径靠 POSTED 提前返回；但该检查在锁外，且不校验明细存在；凭证状态未校验，迟到/并发下不可靠 |
| 消息迟到（已回滚/作废凭证） | 消费者不检查凭证状态、不检查反向凭证，也不校验本地消息/尝试是否作废；只要分录非 POSTED 就尝试过账；若已有明细撞唯一键 → 异常被当不可重试 → 触发回滚 | 必须拦截：作废/回滚凭证的迟到消息不能入账，也不能因重复键触发再次回滚 |
| 回滚后消息仍在途 | `executeFullJournalRollback` 只把 PENDING 消息置 FAILED；SENT 消息保持 SENT；`executeRollbackForAsyncFailure` 完全不处理消息 | 在途 SENT 消息仍可触发消费尝试；作废/取消应覆盖未确认的所有尝试，并由消费端校验尝试有效性 |
| 消费成功更新本地消息 | 在业务事务内调用 `markSent(payload.getEntryId())`，按 business_key 匹配 | 不区分投递与消费；用 entryId 更新，后续多尝试会误改其他行；没有 consume 状态/时间/error |

---

## 6. 现有幂等、补偿与回滚机制盘点

### 6.1 已实现的有效/部分有效机制

| 机制 | 位置 | 评价 |
|---|---|---|
| 提交记账 trace 幂等锁 + `uk_trace_no` | `JournalingApplicationService:94-103`、`V6__journal.sql:26`、`V3__voucher.sql:36` | 有效阻断同 traceNo/traceSeq 重复创建；`checkIdempotent` 对任意状态直接返回旧结果，业务重开需新 trace 或专用流程 |
| 凭证互斥锁 | `PostingApplicationService:150`、`ReversalDomainService:84` | 已覆盖提交过账与红冲，但未覆盖 MQ 消费记账与异步失败回滚 |
| 账户按 account_no 排序批量加锁 | `AccountRepository.selectForUpdateBatch:144-156`、调用方排序 | 降低死锁风险；覆盖实时过账、单分录消费、回滚的账户更新片段 |
| 账户/子账户/凭证/分录乐观锁与受影响行数检查 | `@Version` + Repository `updateById` 抛异常 | 对并发更新有最终保护，但不能替代显式状态校验；冲突异常当前被当作业务失败 |
| 账户明细唯一约束 | `V2__account.sql:77,108` | 主/子账户明细都覆盖 `(voucher_no, entry_id)`，是防重复明细的数据库最终防线；需要正确解释唯一冲突语义 |
| 本地消息 `uk_message_id`/`uk_business_key` | `V7__infra.sql:48-49` | 当前阻断直接重复插入导致线上重试报错；追加式尝试模型需要演进唯一键 |
| 消费端 `entry.status == POSTED` 提前返回 | `AsyncPostingDomainService:181-184` | 提供基本重复消费幂等，但检查时点、明细校验、凭证状态校验不足 |
| 凭证终态分布式锁同步 | `AsyncPostingDomainService.syncVoucherStatusIfAllPosted:402-423` | 解决提交后多消费者终态遗漏的 MVCC 问题，方向正确；仍依赖前置记账正确 |
| 回执按 broker msgId + group 去重 | `AbstractMqConsumer:95-100` | 对 RocketMQ 自身重投有效；对人工重放/Job 重发无效 |
| 任务投递抢占 `claimForSend` | `LocalMessageService:199-215` | 含 `status=PENDING`、`next_retry_time<=now`、`retry_count` 条件，CAS 基本正确 |
| `BufferPostingEngineDomainService` 账户锁/乐观锁重试/失败计数 | 见 2.7 | 缓冲引擎本身具备独立幂等/并发框架，但存在若干缺陷需单独修复 |
| 红冲流程 | `ReversalDomainService` | 独立锁/编号/分录/明细/终态，整体完整，可作为技术回滚修复的参照 |

### 6.2 补偿与回滚机制缺陷汇总

1. `RollbackDomainService.rollbackPostedEntries` 复用原 traceNo/traceSeq、固定 `REV_ENTRY` 序号、不生成反向分录记录，导致唯一键冲突及凭证明细链路不一致。
2. `executeRollbackForAsyncFailure` 无锁、无消息取消、无缓冲明细处理、无凭证状态校验；`postedEntries` 读取在事务外，存在与消费者并发导致漏查或重复回滚的窗口。
3. `markTransactionFailed` 不冲回已过账分录、不取消消息，直接把凭证/流水/事务置 FAILED，留下部分过账悬挂。
4. `markFailedByBusinessKeys` 只更新 PENDING 消息，无法处理已 SENT/在途消息；`executeFullJournalRollback` 只作废 PENDING 本地消息和 PENDING/PROCESSING 缓冲明细。
5. `LocalMessageRetryJob` 的 `retryFailed`/`mode=all` 与 `LocalMessageDeadLetterJobHandler`、`LocalMessageApplicationService.replay` 的职责重叠，可能对同一 FAILED 消息重复投递；`claimForDeadLetter` 的更新条件只有 `id/status/retry_count`，没有校验 `update_time` 冷却窗口（仅设置未来 update_time），两个节点对同一行可同时 claim 成功，无法防并发重复发送。
6. `LocalMessageApplicationService.replay` 对 `SENT` 消息直接视为成功（`:169-171`），掩盖消费未成功；`reset` 直接改表重置状态且无审计/并发保护，违背“不改原消息记录”的运维方向。
7. `HangingJournalCompensationJobHandler`/`reconcileHangingJournal` 的超时 30 分钟强制整笔回滚与等待资金/部分过账/自动补偿冲突；`retryJournal` 复用已有 FAILED 凭证重试又会撞重复消息/重复分录。
8. `PostingMessageConsumer` 的 `retryCount>=3` 分支吞掉回滚异常后正常返回，导致成功回执；不可重试异常分支的回滚异常未吞掉时又抛给基类写失败回执并重试，行为不一致。
9. 缓冲记账存在独立性缺陷（EOD 模式分支调用错误方法、`resetForRetry` 丢失 version、补偿重试无 CAS/无限重置等，详见 2.7）。
10. `PostingMonitorDomainService.retryAbnormalVoucher` 允许 `POSTING` 但 `doExecutePosting` 拒绝 `POSTING`；`selectByStatusAndDateRange` 存在 posting_type 字符串比较缺陷。

---

## 7. 已发现问题清单（按风险优先级）

> 以下为静态代码核查发现的缺陷/风险；P0 直接关系资金安全或线上一致性，P1 为高概率功能/一致性缺陷，P2 为健壮性/运维/潜在问题。实际影响需结合部署配置与数据验证。

| 编号 | 级别 | 问题 | 代码证据 | 影响 |
|---|---|---|---|---|
| CR-P0-01 | P0 | 过账重试不跳过已 POSTED 分录，异步分录重新 insert 本地消息撞 `uk_business_key` | `PostingApplicationService.java:118-122,183-185`；`AsyncPostingDomainService.java:87-98`；`V7__infra.sql:49` | 重试报 `Duplicate entry ... uk_business_key`；异常触发 `markTransactionFailed` 将凭证/流水/事务置失败 |
| CR-P0-02 | P0 | 余额不足被判定为不可重试 → 单边回滚后正常返回 → 写成功回执 | `PostingMessageConsumer.java:73-80`；`RollbackDomainService.java:470-486`；`AbstractMqConsumer.java:107-119` | 消费失败但回执成功，消息停留 SENT，运维误判成功且补偿不收敛 |
| CR-P0-03 | P0 | 回滚反向凭证复用原 `trace_no/trace_seq`，必撞 `uk_trace_no`；反向条目号固定 `REV_ENTRYn` 撞全局 `uk_entry_id`；反向凭证无分录记录 | `RollbackDomainService.java:279-302,307-310,387-437`；`V3__voucher.sql:35-36,64` | 对已有过账分录的回滚无法成功或留下不一致；单边回滚可能因并发读不到 postedEntries 而“看似成功”但未冲回，形成样本中外部已入账、无反向凭证 |
| CR-P0-04 | P0 | 消费主事务无凭证锁/凭证状态校验/尝试有效性校验；已回滚或作废凭证的迟到消息仍尝试过账 | `AsyncPostingDomainService.java:155-341`（无 voucher status check/lock）；`PostingMessageConsumer.java:66-70`；`RollbackDomainService.java:222-270` | 与回滚/重试并发；迟到消息导致重复入账尝试、唯一键异常触发误回滚 |
| CR-P0-05 | P0 | 消费端先读 POSTED 检查、后锁账户，锁后不重读分录；并发消费依赖明细唯一键兜底但重复键被当不可重试异常触发回滚 | `AsyncPostingDomainService.java:169-184,203-216,277-332` | 并发消费者第二个事务写明细冲突回滚，可能误触发回滚；无法识别“POSTED 但明细缺失”“未 POSTED 但明细已存在”异常态 |
| CR-P0-06 | P0 | 回滚不取消/不失效 SENT 在途消息，`markFailedByBusinessKeys` 仅改 PENDING | `RollbackDomainService.java:188-193`；`LocalMessageService.java:276-289`；`executeRollbackForAsyncFailure` 全文无消息处理 | 已回滚/作废凭证仍收到消息 |
| CR-P1-01 | P1 | 消费使用 payload 金额/方向/账户/科目，而不是数据库分录权威数据 | `AsyncPostingDomainService.java:223-327` | 过期/篡改消息可导致余额与凭证不一致 |
| CR-P1-02 | P1 | `markSent` 用 `message_id OR business_key` 更新且无状态条件；消费成功后按 entryId 调用 | `LocalMessageService.java:90-105`；`AsyncPostingDomainService.java:337-338` | 追加式多尝试后误更新所有同 business_key 记录；可能覆盖其他状态 |
| CR-P1-03 | P1 | 回执按 broker msgId 去重，不按本地 messageId；回执写入失败仍返回成功；非重试业务失败路径写成功回执 | `AbstractMqConsumer.java:95-134,219-233`；`V7__infra.sql:69` | 无法作为本地消息消费状态与幂等依据；重投/人工重放绕过回执去重 |
| CR-P1-04 | P1 | `executeRollbackForAsyncFailure` 无锁、事务外读取 postedEntries、不处理 buffer 明细、覆写状态 | `RollbackDomainService.java:222-270,275-439` | 并发漏冲回/重复冲回；部分过账无法自愈 |
| CR-P1-05 | P1 | 挂起补偿 Job 30 分钟强制整笔回滚；`retryJournal` 复用已有 FAILED 凭证重试；监控重试状态范围不一致；`selectByStatusAndDateRange` posting_type 类型错误 | `JournalingApplicationService.java:755-791,616-632`；`HangingJournalCompensationJobHandler.java:64-99`；`PostingMonitorDomainService.java:300-328`；`AccountingVoucherMapper.java:137` | 掉单/等待资金/部分过账数据被强退；异常凭证查询为空或报错；POSTING 重试必报状态非法 |
| CR-P1-06 | P1 | `claimForDeadLetter` 缺冷却条件，任务/Failed重试/手工replay三处重复投递；手工 replay 对 SENT 直接成功；`reset` 直接改状态 | `LocalMessageService.java:199-215,344-358`；`LocalMessageRetryJob.java:51-60,137-169`；`LocalMessageDeadLetterJobHandler.java:87-107`；`LocalMessageApplicationService.java:157-196` | 同一消息多节点/多路径重复发送；掩盖未消费失败；运维绕过审计 |
| CR-P1-07 | P1 | 缓冲记账 `EOD_BATCH` 调用错方法；`resetForRetry` 丢 version；补偿重试无 CAS 抢占/无最大次数边界 | `BufferPostingApplicationService.java:100-110,116-169`；`BufferPostingDetailRepository.java:247-254`；`BufferPostingEngineDomainService.java:208-234` | 缓冲模式行为错误；版本保护可能失效；并发/无限重试风险 |
| CR-P1-08 | P1 | `executePosting` 同步重试最坏阻塞约 100s；重试/异常标记未在锁内基于最新状态判断 | `PostingApplicationService.java:61-98,103-232` | 接口 RT 恶化、线程占用；并发状态覆盖风险 |
| CR-P1-09 | P1 | `consumeAsyncPostingMessage` 已 POSTED 提前返回不校验明细；未 POSTED 但明细存在会撞唯一键；`hasPendingRollbackData` 等异常检测仅针对回滚判断，没有全局监控 | `AsyncPostingDomainService.java:181-184,277-300`；`RollbackDomainService.java:495-553` | 异常状态无法被主动识别/告警；重复键异常处理错误 |
| CR-P2-01 | P2 | `t_local_message` 无 tenant_id 且租户拦截器忽略；消息表查询/补偿扫描索引仅 `idx_create_time` 覆盖不足 | `V7__infra.sql:33-51`；`MybatisPlusConfig.java:38-40`；`LocalMessageService.java:177-187` | 多租户语义/排查需确认；表大时扫描性能 |
| CR-P2-02 | P2 | 最新迁移边界 V32、Flyway 禁用、docker MySQL 8.0 vs 背景 5.7；迁移执行方式与线上版本未确认 | `db/migration/`；`application.yml:43-45`；`docker-compose.yml:22` | 迁移方案不能假设自动执行或版本一致 |
| CR-P2-03 | P2 | `submitJournal` 对 `DuplicateKeyException` 一律返回幂等旧结果，可能掩盖非入口并发造成的唯一冲突 | `JournalingApplicationService.java:104-109` | 误判幂等成功，排查困难 |
| CR-P2-04 | P2 | 回滚反向凭证状态设 FAILED 且无分录；`orig_voucher_no` 关联了原凭证但与原 traceNo 复用；对账/报表可见性不明确 | `RollbackDomainService.java:283-302,387-437`；`V3__voucher.sql:27,35-36` | 报表/审计口径歧义，需财务确认 |

---

## 8. 现有测试覆盖核查

现有测试全部位于 `accounting-core/src/test/java`；未检索到 `@SpringBootTest`/Testcontainers/真实数据库集成测试，建议的并发/唯一约束测试目前不存在；`AccountRepositoryTest.java.bak`、`AccountingVoucherRepositoryTest.java.bak`、`SubjectRepositoryTest.java.bak` 为备份文件不参与编译测试。现有测试以 Mockito 单元测试为主。

| 测试类 | 已覆盖内容 | 缺口（与本主题相关） |
|---|---|---|
| `PostingApplicationServiceTest` | 批量查询账户、账户不存在/冻结、缺少账户号、凭证不存在/状态非法、含异步分录时事务内写本地消息并在提交后投递 | 未覆盖重试跳过 POSTED、异步消息重复插入冲突、锁内重读、部分过账重试、凭证并发/锁，未验证真实余额与明细 |
| `AsyncPostingDomainServiceTest` | payload 空/缺参、分录不存在、分录 POSTED 幂等返回、凭证不存在、txnNo 空、账户不存在/冻结/余额不足、正常过账成功、写/发消息、发送 null/异常、同步全部过账状态 | 仅 mock；未测锁后重读/并发双消费者、已 POSTED 无明细、未 POSTED 已有明细、凭证 FAILED/REVERSED 迟到消息、payload 与 DB 不一致、唯一键冲突、消费状态更新、真实余额与明细校验 |
| `PostingMessageConsumerTest` | 正常消费成功、重试超限回滚返回 CONSUME_SUCCESS、不可重试异常回滚返回 CONSUME_SUCCESS、可重试异常 RECONSUME_LATER | **把当前“失败仍返回成功”的行为固化为预期**，需随需求调整；未验证回执表实际写入 status、余额不足分类、部分过账回滚 |
| `AbstractMqConsumerTest` | 同 broker msgId 幂等跳过、首成功写 status=1、ServiceException/运行异常写 status=2 并 RECONSUME_LATER、回执写入失败不影响返回、失败后重试可重新执行业务（business twice） | 未覆盖不同 broker msgId 携带同一本地消息、业务终态失败但 ACK 成功的结果区分、回执与本地 consume_status 对账 |
| `RollbackDomainServiceTest` | 成功流水禁止回滚、正常回滚清理预冻结/本地消息/置失败、已全额回滚拒绝、部分已过账分录回滚冲余额、isRetryable 类型判断 | Mock 环境未触发 `uk_trace_no`/`uk_entry_id` 真实数据库约束；未覆盖单边回滚、重复回滚幂等、反向分录/明细完整性、SENT 消息取消、与消费并发竞态、余额不足分类 |
| `ReversalDomainServiceTest` | 原凭证不存在/未过账/分录未全过账/重复红冲、成功红冲继承 txnNo/空 txnNo 生成、可红冲判断、查询红冲记录 | 未覆盖真实唯一键/锁/并发；但流程设计与覆盖方向相对较好 |
| `LocalMessageRetryJobTest` | 第1次10s、第2次30s退避、超过 max_retry 置失败、分片参数、retryFailed=true 重发失败消息 | 未覆盖 claimForSend 并发抢占、发送成功状态条件、consume_status 联动、retryFailed 与死信/手工重放冲突 |
| `LocalMessageDeadLetterJobHandlerTest` | 慢重试成功 markSent、失败递增 retryCount、自定义参数 limit/maxRetry/cooldownMinutes | 未覆盖 claimForDeadLetter 并发 CAS 缺陷、重发同一行 vs 追加尝试、与 RetryJob 重叠 |
| `HangingJournalCompensationJobHandlerTest` | 无超时流水直接返回、发现挂起流水调用对账、发现过账中凭证调用终态同步 | 未覆盖 30 分钟强退部分过账/余额不足数据、对账内重试过账冲突 |
| `JournalingApplicationServiceTest` | 提交流水、预冻结/解冻、查询概览、状态查询、全流程成功、失败流水重试成功/异常恢复 FAILED、回滚成功/禁止、红冲成功、掉单对账、分页/查询、实时+缓冲部分成功流水 SUCCESS、PROCESSING 逻辑成功自愈 | 未覆盖同 traceNo 重提 FAILED 幂等返回、余额不足整链路、部分过账+回滚后重试、迟到消息、并发重复提交 |
| `ReversalDomainServiceTest` / `BufferPostingEngineDomainServiceTest` | 红冲校验与成功；缓冲单条成功、汇总成功、首次/重试失败计数、3次失败置 FAILED、人工重试 FAILED 重置成功 | 缓冲未覆盖并发补偿双节点、EOD 分支、resetForRetry 版本保护、汇总与实时并发、与凭证状态联动完整性 |
| `PersistenceAffectedRowsEnforcementTest` | Account/SubAccount/Voucher/Entry/Detail/Freeze 更新插入受影响 0 行抛异常、明细必填兜底 | 仅 Mock Mapper，非真实数据库约束测试 |

**结论**：现有测试证明了若干局部逻辑（如分录已 POSTED 提前返回、账户排序锁、乐观锁受影响行数检查、红冲校验），但没有覆盖本次核心场景（重复消息冲突、余额不足成功回执、回滚唯一键、并发消费、真实明细/余额校验、迁移脚本/索引）。原方案中的测试计划需补充真实 DB（Testcontainers/MySQL 测试库）集成与并发测试，且需修改 `PostingMessageConsumerTest` 中固化错误语义的用例。

---

## 9. 线上样本数据对照（此前只读查询结果）

> 以下为 2026-12-16 此前对运行库的只读查询记录（未修改任何数据）；用于验证代码行为与实际数据一致性。后续如需复核请重新查询，不应在未确认前依据旧快照操作。

### 9.1 样本一：`LOAN_DISBURSE_L202612140000001002`

- `t_business_record.status = 3`（失败）；`t_transaction` 对应 `TXN20261216000025` 失败；`t_accounting_voucher` `PAY20261216000025` `status=4`（过账失败）。
- 分录：
  - 外部账户 `12026121600013`（`ENT202612161555422010001`，外部账户号 `12026121600013`，对应本地消息/回执）：已 POSTED，账户余额增加 20,000，账户明细存在。
  - 内部账户 `INNER10030105001`（`ENT202612161555422020001`）：未过账（FAILED），无账户明细。
- 两条本地消息 id 332/333（`ENT202612161555422010001`、`ENT202612161555422020001`）状态均为 `SENT`；关联回执被写成 `status=1` 成功。无 `REV` 反向凭证，外部账户未冲回。
- 失败原因中记录 `Duplicate entry 'ENT202612161555422010001' for key 't_local_message.uk_business_key'`，与重试 `writeAsyncPostingMessage` 直接插入冲突的代码路径一致；提示信息为本地消息冲突，而外部分录此前已经 POSTED 且无反向凭证。

### 9.2 样本二：`LOAN_DISBURSE_L202612080000001007`

- 流水/事务均为处理中（PROCESSING），凭证 `PAY20261216000013` 过账中（POSTING）。
- 外部账户 `12026121600006` 对应分录已 POSTED；内部账户 `INNER10030105001` 对应分录仍未过账；两条本地消息 id 308/309 均为 `SENT`；无反向凭证。

### 9.3 其他核实点

- 部分内部账户在 15:57:05 通过手工凭证 `VOU20261216000001` 补入 20,000,000，此前余额为 0；这解释余额不足背景，但不能替代对存量未过账分录的核对。
- 数据库实际查到的关键唯一键与迁移脚本一致：
  - `t_local_message`: `uk_business_key(business_key)`、`uk_message_id(message_id)`；
  - `t_accounting_voucher`: `uk_trace_no(trace_no,trace_seq)`、`uk_voucher_no(voucher_no)`；
  - `t_business_record`: `uk_trace_no(trace_no,trace_seq)`；
  - `t_account_detail` / `t_sub_account_detail`: 均有 `uk_voucher_no(voucher_no,entry_id)`；
  - 未见 `REV` 凭证与样本 trace/txn 关联。
- 与代码行为的对应解释：
  - 外部账户已 POSTED 但无反向凭证：可能源于 `executeRollbackForAsyncFailure` 在事务外筛选 `postedEntries` 时外部消费者尚未提交（读到空列表），或重试超限分支吞掉了回滚异常（其中 `uk_trace_no` 冲突会导致 `rollbackPostedEntries` 失败）后正常返回写成功回执。静态代码可确认这两条路径均存在，无法仅凭现状反推具体是哪一次执行时序，标记为“样本归因待日志/审计确认”。
  - 内部账户失败但消息 SENT/回执成功：与“余额不足 → 不可重试异常 → 单边回滚 → 正常返回 → 基类写成功回执”路径一致。

---

## 10. 尚待确认问题

以下事项无法仅从仓库代码确定，需产品或运行环境进一步核实；在确认前不应假设已实现或直接据此编码/执行数据变更：

1. **生产 MySQL 版本与 `sql_mode`**：项目背景标注 5.7，仓库 docker-compose 默认 8.0；影响 V33/V34 DDL 兼容性、在线 DDL 锁行为及 `selectByStatusAndDateRange` 字符串转数值比较的实际表现。
2. **数据库迁移执行机制**：`spring.flyway.enabled=false`，V1~V32 实际由谁执行、是否有版本记录表、发布流水如何执行 DDL、是否允许停机/在线 DDL（gh-ost/pt-osc）、生产表行数与复制延迟要求。
3. **RocketMQ 实际配置**：`RocketMqConsumerConfig` 订阅 `posting_topic` tag `*`，消费组名可配置；broker 重试次数/最大重试/死信队列策略、`LocalMessageRetryJob`/`LocalMessageDeadLetterJobHandler`/`HangingJournalCompensationJobHandler`/缓冲补偿 Job 是否实际调度及频率。
4. **“余额不足”业务语义**：内部资金账户余额不足是允许补款后继续完成原业务凭证（待补偿），还是必须终止原凭证并按新业务重新发起；是否允许存在混合“实时+异步”凭证的临时部分过账窗口；这需要财务/产品确认。
5. **混合/部分过账的会计口径**：实时已入账、异步失败时，是“等待资金补记缺失分录”还是“冲回已过账实时分录并重新发起”；冲回后的原凭证、流水、事务终态与审计展示如何定义；是否需要新增 `WAIT_FUNDS` 类业务状态。
6. **存量异常数据范围**：除已核查的两条样本外，受影响 traceNo/账户/金额、是否已有部分冲回/手工补账凭证、辅助核算是否被删除、跨会计日情况、业务是否已对客户确认结果；存量修复需先做只读盘点。
7. **旧消息与旧接口兼容**：生产是否存在其他类型/生产者使用 `t_local_message`（当前代码检索仅见 `AsyncPostingDomainService` 写入），运维端 `replay/reset` 是否被外部脚本或旧前端使用；UI 当前未检索到调用该 Controller，但不能排除外部系统调用。
8. **多租户上下文**：`t_local_message`/`t_message_receipt` 被租户拦截器忽略，且表无 `tenant_id`；消费线程/Job 的 `TenantContext` 来源与多租户隔离要求需确认。
9. **本地消息表规模与扫描性能**：索引调整、分片扫描、是否需要在 `t_local_message` 增加业务类型/消费状态索引，需要 DBA 结合表行数/慢日志评估。
10. **`orig_voucher_no` 的既有业务口径**：现有红冲使用该字段关联原凭证；技术回滚若也写 `REV` 凭证并设置 `orig_voucher_no`，会与“是否存在红冲记录”的查询/展示口径混用，需要财务/产品确认技术回滚凭证是否应区别于业务红冲记录。

---

## 11. 对方案评审的输入结论

1. 线上问题的直接根因在现有代码中均可定位并解释，**不能仅通过“补足余额后点击重试”解决**：当前重试路径会重复写本地消息/重复过账并触发唯一键异常和状态置失败。
2. 原方案识别的多项方向（重试过滤已过账分录、消息消费状态分离、追加尝试保留审计、凭证/分录/明细多层幂等、独立回滚编号、迟到消息拦截、拆分补偿职责）与代码现状基本对应；但**原方案低估了回滚实现缺陷、消费端凭证锁/状态校验缺失、payload 不可信、旧版本兼容和迁移风险**，且部分细节（如零部分过账仅适用于纯异步新模型、V33 存量回填语句无效、`markSent` 按 businessKey 更新与追加尝试冲突）需要修正。
3. 现有代码已有的约束和机制（trace 唯一键、明细唯一键、账户排序锁、乐观锁受影响行数检查、凭证互斥锁、红冲完整流程、缓冲引擎独立锁与事务、回执/RocketMQ 重试机制）应优先复用，避免推翻重做；详细逐项评审结论、推荐架构与分阶段实施计划见：
   - `POSTING_IDEMPOTENCY_DESIGN_REVIEW.md`
   - `POSTING_IDEMPOTENCY_IMPLEMENTATION_PLAN_V2.md`
