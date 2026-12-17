# 记账异步过账幂等与本地消息补偿——修订后的实施计划（V2）

> 文档性质：对原方案 `POSTING_IDEMPOTENCY_IMPLEMENTATION_PLAN.md` 的修订版，替代其作为后续实施依据（以本计划及评审报告为准）。  
> 评审输入：`POSTING_IDEMPOTENCY_CODE_REVIEW.md`、`POSTING_IDEMPOTENCY_DESIGN_REVIEW.md`。  
> 当前阶段：方案评审阶段；本文中的代码和数据库变更尚未实施，需经用户/产品/财务/DBA/运维确认后按阶段执行。  
> 强制规范：不修改 `docs/` 下只读资源（本文件位于任务指定的评审文档目录）；不使用 `@Transactional`，统一使用 `TransactionTemplate`；金额使用 `BigDecimal`（String 构造/`compareTo` 比较）；禁止负数运算和通过 SQL 计算账户余额/更新余额；中文注释、中文异常提示；关键代码按现有分层架构实现。  
> 环境/业务前提见第 10 节“待确认事项”，其中 Phase 2/Phase 3 的关键项未确认前不得开工或执行数据修复。

---

## 1. 目标、范围与原则

### 1.1 目标

1. **过账幂等**：任意重复提交、重复 MQ 投递、并发消费、人工重试、自动补偿都不会重复变更余额或重复生成账户/子账户明细。
2. **账户一致性**：凭证、分录、主/子账户余额、主/子账户明细、本地消息消费状态保持一致；能够识别异常态而不自动重复入账。
3. **消息闭环**：投递状态、消费状态、broker ACK、回执、业务状态清晰分离且最终一致；`SENT` 不等于消费成功；业务失败不写成功回执。
4. **凭证级原子边界**：明确并落实“纯异步非缓冲分录单消息单事务”；混合实时+异步、缓冲分录边界按明确规则处理，避免不可控部分过账。
5. **失败可恢复**：余额不足、系统异常、消息丢失/未知、服务宕机等可识别、可退避、可补偿或可人工接管，且不误冲账。
6. **回滚/红冲安全**：技术回滚、业务红冲、部分过账修复、失败重新发起的语义与实现分离；迟到消息、重复回滚、重复红冲不产生重复资金变动。
7. **可审计、可运维**：不原地重置原消息记录；追加尝试有历史；运维动作代码化、受控、可 dryRun、有监控告警。

### 1.2 范围与非目标

**范围内**：
- `accounting-core`：记账入口/过账服务、异步消息/消费、回滚/红冲、缓冲缺陷修复、Job、本地消息服务、持久层、迁移脚本、DTO/Controller。
- `accounting-api`：本地消息响应/查询 DTO 扩展、必要请求 DTO。
- `accounting-ui`：本地消息展示/操作（以现有 `journal/index.vue` 本地消息列表和实际运维需求为准）。
- 测试补充、监控指标/告警、DDL 与运维 Runbook。

**非目标（本期不做/不重构）**：
- 不重构账户/科目/规则模型、绝对值余额计算逻辑、手工凭证主流程；
- 不重写缓冲记账引擎；保持缓冲表/独立锁/独立事务/独立补偿机制，仅修复独立缺陷及状态联动；
- 不将实时分录强行并入异步消息（除非财务/产品在确认后单独立项改变语义）；
- 不直接开放“同 traceNo 任意重新记账”；不改变业务状态枚举（WAIT_FUNDS 待确认，不在 Phase 1 引入）；
- 不直接执行生产数据库迁移或修改生产数据。

### 1.3 实施原则

1. **资金安全优先、最小必要改造**：先复用既有 trace 唯一键、账户排序行锁、凭证锁、乐观锁、明细唯一键、红冲流程；不新增无必要组件。
2. **高/低风险分离**：

| 风险级别 | 工作项 | 要求 |
|---|---|---|
| 高风险（资金/一致性直接相关） | 凭证锁扩展到消费/回滚/状态迁移；锁内重读与条件更新；重试过滤 POSTED；回滚编号/完整分录/尝试取消/迟到拦截；消费权威数据与唯一键语义；余额不足分类与回执契约；挂起 Job 强退去除；V33/V34 迁移与旧版本隔离 | 必须真实 MySQL 集成/并发测试、代码评审、灰度、开关可控、可观测 |
| 中风险 | 凭证级 `POSTING_VOUCHER` 消息切换、消费补偿 Job/追加尝试、运维接口改受控服务、监控告警 | 先兼容旧消息/双跑，再灰度/按租户/业务线开关，可 dryRun |
| 一般优化 | 同步重试改异步/缩短阻塞、死信 Job 合并/告警清理、前端展示、旧接口清理、索引收尾、性能优化 | 可排期执行，不得削弱高风险项验收 |

3. **先兼容后切换、先加列后切索引**：数据库采用 V33/V34 两阶段，杜绝旧节点/旧消费者与新多尝试/新消息格式混跑污染。
4. **不信任消息体，数据库为权威**：消息仅传递凭证/分录定位与校验信息，金额/方向/账户/科目/会计日期等全部从数据库凭证与分录读取。
5. **不把技术建议当业务决策**：余额不足语义、混合过账修复口径、跨会计日补偿、独立 WAIT_FUNDS 状态、技术回滚凭证会计口径等由产品/财务确认，未确认项保持安全默认（不自动补偿/不自动冲账/告警人工）。

---

## 2. 最终目标架构

### 2.1 组件职责

#### 2.1.1 记账入口（`JournalingApplicationService` / `JournalingDomainService` / `VoucheringApplicationService`）

- **凭证和分录生成**：保持 `VoucheringApplicationService.generateVoucher` 单事务内创建凭证、分录、辅助核算、缓冲明细、txnNo 回填；保持实时/缓冲/异步分录标志来源。
- **记账业务幂等**：保持 `submitJournal` trace 幂等锁 + `businessRecordRepository.selectByTraceNo(traceNo,traceSeq)` 语义；同一 trace 已存在返回旧结果；不更改 `uk_trace_no` 规则。
- **过账任务生成**：
  - 实时分录：继续在 `PostingApplicationService.doExecutePosting` 事务内过账；
  - 非缓冲异步分录：Phase 1 兼容逐分录消息（防重），Phase 2 起按凭证聚合为一条 `POSTING_VOUCHER` 消息；
  - 缓冲分录：仅由凭证生成事务写入缓冲队列，由缓冲引擎独立处理，不生成 `POSTING_VOUCHER`。
- **本地消息持久化**：与凭证状态、本地消息尝试记录在同一 `TransactionTemplate` 事务中写入；`consume_status` 新消息显式写 PENDING(0)，不依赖数据库默认值（默认 9 仅用于存量/旧代码过渡）；消息唯一 `(biz_type,business_key,attempt_no)` 与 `uk_message_id`。
- **重新发起**：同一 trace 幂等返回；失败业务重新发起需新 traceNo/新流水（具体接口是否提供“失败重开”由产品确认）；`retryJournal` 仅允许满足安全前提的失败流水（无部分过账/无反向凭证/无明细异常）并需改造其复用旧凭证逻辑。

#### 2.1.2 过账执行（`PostingApplicationService` / `PostingDomainService` / `AsyncPostingDomainService` / `BufferPostingEngineDomainService`）

- **实时过账**：保持 `doExecutePosting` 内事务、账户 `selectForUpdateBatch` 按 `account_no` 升序批量加锁、子账户逐账户按序加锁、余额与明细同事务。补充：
  - 凭证锁内事务重读凭证与分录；
  - 只处理允许状态的分录（跳过已 POSTED；实时/异步均校验明细存在性异常）；
  - 分录条件更新（或版本条件）POSTED，受影响 0 行按重读结果处理；
  - 权威 DB 字段计算，校验明细唯一冲突/异常；
  - 受影响行数/乐观锁冲突正确归类，不误判业务失败。
- **异步过账（新凭证级）**：`consumeVoucherPostingMessage` 在凭证锁 + 单 `TransactionTemplate` 内加载凭证及全部非缓冲异步分录；按 DB 分录重算；锁定凭证涉及的全部账户（按 account_no 升序批量）；跳过已 POSTED 并校验明细；阻止未 POSTED 已有明细；写入明细/更新余额/条件更新分录；联动凭证/事务/流水终态；同事务条件更新该消息尝试消费状态 CONFIRMED。
- **异步过账（存量分录级兼容）**：`consumeAsyncPostingMessage` 保留处理 `POSTING_ENTRY`，但补齐同样的凭证锁/状态校验/锁内重读/DB 权威字段/明细检查/尝试校验；消费成功后不再调用 `markSent(entryId)`，改按上下文本地 messageId 确认。
- **缓冲过账**：保持 `BufferPostingEngineDomainService` 独立事务/账户锁/乐观锁升级/失败重试上限；修复第 5 节列出的独立缺陷；凭证状态联动与消息/实时过账不耦合。

#### 2.1.3 消息投递（`LocalMessageService` / `RocketMqProducerTemplate` / `LocalMessageRetryJob` / `LocalMessageDeadLetterJobHandler`）

- **Outbox 记录**：`t_local_message` 一条记录对应一次尝试（`biz_type`、`business_key`、`attempt_no`、`parent_message_id`、投递 `status`、消费 `consume_status`、错误信息、时间等）。
- **MQ 发送**：发送事务提交后执行；发送成功只更新投递状态 SENT + `send_time`（仅按 `message_id` 且条件满足 PENDING；不碰 consume_status）；发送失败/返回 null 保持 PENDING 按退避由 Job 重试或达到上限 FAILED 告警。
- **投递重试**：`LocalMessageRetryJob` 默认只处理 `status=PENDING AND next_retry_time<=now`，复用 `claimForSend` CAS；退避 10/30/60/120/300s；超限 FAILED 告警；不修改 consume_status；`retryFailed/mode=all` 不再直接重发原行，改走受控追加/重发服务或停用。
- **慢投递/失败重发/手工重发**：统一走受控 `LocalMessageAttemptService` 的追加新尝试/慢投递服务；修复 `claimForDeadLetter` 条件；单一 job 归属避免与 RetryJob/手工重放重复；不处理业务余额不足补偿。
- **消息尝试历史**：不删除/不覆盖历史尝试；原 SENT 投递记录保留；取消/失效体现在消费状态或终态，不重置为 PENDING 重放原记录。

#### 2.1.4 消息消费（`AbstractMqConsumer` / `PostingMessageConsumer` / `PostingMessagePayload` / `VoucherPostingPayload`）

- **消费幂等**：
  - broker 层：保留 `t_message_receipt` 按 RocketMQ `msgId + consumerGroup` 去重（只防同一 broker 消息重复回调）；
  - 业务层：凭证锁 + 事务内重读状态 + 条件更新 + 明细唯一约束/明细存在性检查；尝试层校验本地尝试有效性。
- **凭证状态校验**：`REVERSED`/存在有效反向凭证、已作废/非有效补偿尝试、`FAILED` 非法重入等拒绝；`POSTED` 幂等确认；`POSTING`/`FAILED` 仅在允许的尝试场景按规则处理。
- **分录状态校验**：四象限分类（见 3.2）；已 POSTED 幂等并校验明细；异常态告警不自动记账。
- **账户余额检查**：依然由 `AccountBalanceCalculator` 绝对值法则计算，不足抛 `AccountException(ResultCode.INSUFFICIENT_BALANCE)`（结果码 `"2001"`）；消费事务回滚，不在事务内吞异常。
- **账户明细写入**：主/子账户明细与余额在同一事务；唯一约束冲突回滚后新事务重读分类，不简单当成功/失败。
- **消费确认**：
  - 成功：业务事务内条件更新对应尝试 `consume_status=CONFIRMED`、`consume_time=now`（推荐；若采用提交后更新则必须有对账修复机制与指标）；
  - 消费结果由 `PostingMessageConsumer` 显式返回给 `AbstractMqConsumer`（见 4.3 结果契约），回执状态不与业务失败混淆。

#### 2.1.5 失败补偿（`PostingCompensationJobHandler` / `LocalMessageAttemptService` / `PostingRepairService`）

- **余额不足处理**：消费尝试记录 `consume_status=FAILED`、`consume_error_code="2001"`（/INSUFFICIENT_BALANCE 语义码）、`consume_error_message`、`next_compensate_time` 退避；在“凭证级纯异步单事务、无部分过账、无反向凭证、无明细异常”前提下允许补偿 Job 追加新尝试；混合/存量部分过账不自动走此路径。
- **系统异常重试**：可重试异常按 broker/退避重试；重试上限后记录/告警，不盲目冲账；通过补偿 Job 核对/追加或人工处理。
- **消费失败/未知补偿**：`PostingCompensationJobHandler` 扫描：
  1. `consume_status=FAILED` 且错误码可恢复、`next_compensate_time<=now` 的尝试；
  2. `status=SENT` 且 `consume_status IN (PENDING,UNKNOWN)` 超过超时阈值的尝试（核对业务状态：已一致则修复消费状态；未过账/尝试失效则按策略追加/告警）；
  3. 凭证状态 `POSTING/FAILED`、存在未过账非缓冲分录的异常巡检（仅作为异常上报/受控补偿，不自动处理部分过账/反向凭证/明细异常）。
- **部分过账修复**：仅专用 `PostingRepairService`（Phase 3）在财务确认口径、dryRun 报告审核后执行；锁内事务；不混入日常自动补偿。
- **超时人工接管**：次数上限、等待时长/跨日阈值可配置；超限告警转人工；支持 dryRun/limit/traceNo/时间窗口/分片；不自动重试异常态。
- **精确校验**：POSTED 明细缺失只告警不自动补明细；未 POSTED 已有明细告警不重复记账；已回滚/反向凭证拒绝重发；余额不足账户跳过并退避。

#### 2.1.6 回滚和红冲（`RollbackDomainService` / `ReversalDomainService` / `JournalingApplicationService`）

- **失败回滚（技术回滚）**：
  - 使用统一锁顺序：入口 trace 锁（若已有）→ 凭证锁 → 账户行锁（account_no 升序）；事务内重读凭证/分录/尝试；
  - 取消/失效相关未确认消息尝试（覆盖 PENDING 与 SENT 未确认，置 `consume_status=CANCELLED`；未发送投递状态置 FAILED 停止重发；保留历史记录）；
  - 若已存在 POSTED 分录需冲回：生成独立反向凭证号（唯一生成器，不能仅固定 `REV+原号` 导致重复冲突）、新 `traceNo`/`traceSeq=1`、全局唯一反向 `entryId`（业务号生成器）、**完整写入反向凭证分录**、辅助核算及主/子明细、按 account_no 升序锁账户、与余额同事务；反向凭证状态与关联字段口径见待确认（不得出现当前“凭证 FAILED 但无分录/明细存在”的不一致）；重复回滚幂等（检查已有冲回/状态/反向凭证关联）；
  - 无已过账分录/纯异步未提交失败：不需要反向凭证，更新凭证/事务/流水按 FAILED（fail_reason 记录），取消尝试；
  - 不删除历史消息/回执/账务记录；不删除辅助核算是否可逆需财务确认（现有回滚会删除辅助核算，需评估是否保留/恢复）。
- **已过账红冲**：保留 `ReversalDomainService`：凭证锁、新 REV 凭证号/traceNo/traceSeq=1/唯一 entryId、完整分录/辅助/明细、原凭证 REVERSED、重复红冲校验；确认与业务失败技术回滚的查询/展示口径互不混淆（`orig_voucher_no` 或类型标记口径见待确认）。
- **迟到消息拦截**：消费端在事务内校验凭证状态、反向凭证存在性、尝试 `consume_status` 有效且未取消/非过期；已回滚凭证或已取消尝试拒绝；不产生余额/明细/状态变更。
- **重新发起**：同 `traceNo` 继续幂等返回；新业务使用新 traceNo；专用“失败重开”是否提供待确认；禁止静默复用旧 trace 记录。

### 2.2 架构流程（文字时序）

**A. 新凭证纯异步正常流程（Phase 2 起）**

```text
submitJournal (trace锁)
  -> doSubmit (幂等检查)
  -> persistJournal 事务: business_record + business_detail + transaction
  -> generateVoucher 事务: voucher(entries: 实时/异步/缓冲) + aux + buffer_detail + txnNo回填
  -> executePosting (凭证锁)
       事务: voucher PENDING/FAILED -> POSTING
             实时分录: 锁定排序账户，按DB计算、余额/明细/条件分录更新
             非缓冲异步分录: 写1条 POSTING_VOUCHER 本地尝试(PENDING投递, consume_status=0)
       提交后发送MQ: 成功仅 markSent(仅messageId/条件)PENDING->SENT；失败保持PENDING等Job
  -> 返回（有异步/缓冲时凭证POSTING，业务流水按逻辑成功规则/异步最终状态）
消费:
  PostingMessageConsumer (按tag分流) 获取凭证锁
    TransactionTemplate:
      加载有效尝试 & 凭证 & 全部非缓冲异步分录（当前读）
      校验尝试有效、凭证状态、反向凭证、分录状态/明细异常
      按DB分录计算（绝对值法则）；按account_no升序批量锁主/子账户
      更新余额/写主/子明细/条件更新分录 POSTED
      全部非缓冲异步分录均过账 -> 凭证POSTED/事务SUCCESS/流水SUCCESS（缓冲存在时按逻辑成功规则）
      条件更新尝试 consume_status 0->1 CONFIRMED, consume_time
    提交
    -> 写消费回执成功 -> CONSUME_SUCCESS
  (失败: 见 B/C/D)
```

**B. 余额不足（纯异步凭证级单事务）**

```text
消费事务内 AccountBalanceCalculator 抛出 2001
  -> 事务回滚，所有非缓冲异步分录/BALANCE/DETAIL均未提交（零部分过账）
  -> 独立事务(条件，仅允许仍为待确认的本次尝试): consume_status=FAILED, error_code=2001, next_compensate_time=退避时间
  -> PostingMessageConsumer 返回显式“终止失败(ACK，不重投该尝试)”；AbstractMqConsumer 写失败回执(非成功)
  -> 凭证/事务/流水按方案A置 FAILED + fail_reason（或财务确认其他状态）；追加/补偿待资金条件满足时创建新尝试
  -> PostingCompensationJob (到期/余额补足/校验无部分过账/无反向凭证/尝试最新有效)
       在凭证锁+事务下追加 attempt_no+1 (consume_status=0, PENDING)并发送
  -> 新尝试正常消费成功后联动凭证/事务/流水状态；旧尝试历史保留
```

**C. 系统临时异常**

```text
消费事务失败 -> 可重试异常抛出 -> AbstractMqConsumer 写失败回执 status=2 -> RECONSUME_LATER
-> RocketMQ/业务重试策略重试（旧尝试消费状态保持待确认/或记录重试计数；不提前 CONFIRMED/FAILED）
-> 超过最大重试/时间 -> 记录 consume_status=FAILED(error=RETRY_EXHAUSTED) 告警
-> 由补偿 Job 核对业务状态后按策略追加新尝试/转人工；不盲目冲账
```

**D. 不得自动处理/需人工或 RepairService 的异常**

```text
检测到 POSTED 缺明细 / 未POSTED已有明细 / 凭证存在反向凭证 / 部分过账混合 / 数据不一致
-> 消费或补偿/巡检拒绝自动记账，记录错误码、指标告警，转人工/RepairService dryRun 审核
```

**E. 混合实时+异步凭证（边界 B）**

```text
实时分录在提交事务已提交；非缓冲异步消息独立消费
异步失败（如余额不足）:
  - 纯异步凭证不分支处理（零部分过账）
  - 混合凭证已有实时POSTED：不自动盲目回滚/不自动补齐；
    按财务确认策略（待确认）：
      策略1 保留实时已过账 + 等待资金按补偿补齐缺口（期间告警/跟踪）
      策略2 执行修订后的技术回滚（完整反向凭证、取消尝试）并转人工重新发起新trace
  在财务决定前默认：不执行自动冲账/自动补偿，置入异常清单告警人工（安全默认，不放大资金变动）
```

**F. 缓冲分录（边界 C）**

- 凭证生成事务写入缓冲明细后，业务流水可在“非缓冲全部过账 + 缓冲已入队”逻辑下成功（保持现有 `isJournalLogicallySuccess` 语义）；
- 缓冲引擎独立按账户锁/事务处理，失败重试上限按引擎策略；
- 修复 EOD 分支错误、resetForRetry 版本保护/抢占；缓冲明细作废仅由技术回滚（修订后）或专用修复执行；不进入 `POSTING_VOUCHER`。

---

## 3. 状态机与一致性不变量

### 3.1 投递状态（`t_local_message.status`，沿用 `MessageStatusEnum`）

| 状态码 | 名称 | 含义 | 允许迁移 | 说明 |
|---|---|---|---|---|
| 1 | PENDING | 待发送 | → SENT（发送成功）；→ FAILED（重试耗尽/取消未发送） | 写入时新尝试显式设置；投递失败按退避仍保持 PENDING 直到上限；`claimForSend` 只抢占 PENDING |
| 2 | SENT | 已发送给 MQ | 投递状态不再回退；消费结果由 consume_status 表达 | 发送成功后仅更新 `send_time`；SENT 不等于业务成功；历史不可被重置成 PENDING（不原地重放） |
| 3 | FAILED | 投递失败/已终止投递 | 终态；如需重新投递由受控服务追加新尝试 | 保留告警/人工；死信/慢投递/手工重发不得直接改回 PENDING 覆盖原记录（除非明确“恢复投递”新尝试） |
| 4 | CONFIRMED | 旧枚举预留“已确认” | **废弃，不再写入** | 仅兼容历史读取；不作为消费状态使用 |

> 取消/作废对未发送 PENDING 尝试：可将投递状态置 FAILED（停止 Job 发送）并将 `consume_status=3 CANCELLED`；对已 SENT 尝试：投递状态保持 SENT（保留真实投递历史），`consume_status=3 CANCELLED` 使消费端拒绝。禁止把 SENT 改成 PENDING 重放。

### 3.2 消费状态（`t_local_message.consume_status` 新增）

| 状态码 | 名称 | 含义 | 允许迁移 |
|---|---|---|---|
| 0 | PENDING（待确认） | 新尝试已创建，等待/正在消费；投递状态可为 PENDING 或 SENT | → 1 CONFIRMED（业务事务提交或已验证幂等）/ → 2 FAILED（消费业务失败）/ → 3 CANCELLED（回滚/超期过期/被新尝试取代且确认失效） |
| 1 | CONFIRMED（已确认成功） | 业务事务已提交/已验证已入账，明确消费成功 | 终态；重复确认条件更新幂等（受影响 0 行视为已确认，按需重读） |
| 2 | FAILED（消费失败） | 消费失败记录（`consume_error_code` 区分可恢复如 2001 / 不可恢复 / 重试耗尽等） | 终态失败记录；**不在原行上重置为 PENDING**；可恢复失败由补偿 Job 追加新尝试；不可恢复转人工 |
| 3 | CANCELLED（已取消/失效） | 因回滚、作废、被新尝试取代且确认无有效在途、或过期确认失效 | 终态；迟到消息消费端必须拒绝，不产生账务变更 |
| 9 | UNKNOWN（存量未知） | V33 新增列的默认值/旧版本消息未设置；用于存量与滚动期旧生产者消息 | 可由消费端/对账在验证后条件迁移到 CONFIRMED/FAILED/CANCELLED；**不得作为自动补偿扫描的可恢复失败依据**；未被核对前不自动追加尝试 |

约束：
- 新代码新增尝试插入时**显式写 `consume_status=0`**，不依赖 DB 默认值 9；
- 消费状态确认/失败/取消均使用条件更新（`WHERE message_id=? AND consume_status IN (...)` 或按 id+状态+尝试），检查受影响行数并按重读结果处理；
- `consume_time` 成功/失败记录时间；`next_compensate_time` 仅可恢复失败设置；`consume_error_code` 优先存 `ResultCode` 码（如 `"2001"`）及/或常量语义码，长度与现有一致（>=32）；
- **业务事务内成功确认**：消费业务事务提交前条件更新本尝试为 CONFIRMED；若业务已 POSTED 幂等跳过，则在独立事务/锁内将本尝试确认为 CONFIRMED（已终态则幂等）；尝试为 UNKNOWN 的合法新消费可按同样规则确认；已 CANCELLED 的尝试拒绝并被消费端终止。

### 3.3 尝试模型与唯一约束不变量

- 一条本地消息记录 = 一次独立尝试（`attempt_no` 从 1 递增，`message_id` 唯一），不原地重置。
- 唯一键：`uk_message_id(message_id)`、V34 后 `uk_biz_business_attempt(biz_type,business_key,attempt_no)`。
- `biz_type` 值：
  - `POSTING_ENTRY`：存量/Phase1 兼容的按分录异步消息，`business_key=entryId`；
  - `POSTING_VOUCHER`：Phase2 起凭证内非缓冲异步聚合消息，`business_key=voucherNo`。
- **活跃尝试不变量**：同一 `(biz_type,business_key)` 同时至多一个“未终态有效尝试”，即 `consume_status=0` 且投递状态 `IN (PENDING,SENT)`（或待确认的历史 9 且尚未核对完成）。在追加新尝试前，必须在 per-businessKey 锁 + 事务内查询是否存在此类尝试；存在则不得追加（返回/复用/等待），并结合凭证/持仓状态处理。数据库唯一约束保证 attempt_no 不重复。
- 尝试创建/追加流程：
  1. 获得锁（按业务对象复用凭证锁或显式 `Lock.Idempotent.postingBiz(bizType,businessKey)`，锁 key 含 tenantId，由 `DistributedLockTemplate` 自动构建）；
  2. 开启 `TransactionTemplate`；
  3. 重新查询最新尝试及活跃尝试：存在活跃未终态尝试则拒绝/返回，不新建；若上次尝试需确认失效，先条件迁移为 CANCELLED/终态；
  4. 计算 `nextAttemptNo = max(attempt_no)+1`（可基于查询结果，但必须锁内 + 唯一约束兜底）；
  5. 插入新尝试（`consume_status=0`、`status=PENDING`、`payload`、`parent_message_id=上一尝试message_id`、`business_key`/`biz_type`/`attempt_no`）；
  6. 提交后由调用方发送 MQ（发送失败保持 PENDING 由 RetryJob 投递）或由 RetryJob 扫描发送；
  7. 若唯一键冲突：回滚、重读，若是并发同号冲突则重试/返回，不得静默成功。
- 已终态尝试（CONFIRMED/FAILED/CANCELLED）永不改回 PENDING，不重用同 attempt_no 行。

### 3.4 业务状态机（沿用现有枚举；按确认结果决定是否扩展）

| 实体 | 现有状态 | 目标流转规则 |
|---|---|---|
| 流水 `t_business_record` | 1 PROCESSING / 2 SUCCESS / 3 FAILED / 4 REVERSED | PROCESSING→SUCCESS（过账/逻辑成功条件：非缓冲全 POSTED + 缓冲已入队按现有语义）；PROCESSING/FAILED→FAILED（失败记录）；SUCCESS→REVERSED（业务红冲）；修复场景 FAILED→SUCCESS 仅经财务确认的 RepairService 且审计留痕 |
| 事务 `t_transaction` | 1 PROCESSING / 2 SUCCESS / 3 FAILED | 与流水/凭证一致；成功时更新 finish_time/清失败缘由或按现有口径；失败留 fail_reason；修复审计 |
| 凭证 `t_accounting_voucher` | 1 PENDING / 2 POSTING / 3 POSTED / 4 FAILED / 5 REVERSED | PENDING/FAILED→POSTING（仅受控入口 + 锁内重读/条件更新）；POSTING→POSTED（所有非缓冲分录 POSTED；无缓冲分录或全部缓冲过账按现有缓冲联动）；POSTING/FAILED→FAILED（明确失败/回滚）；POSTED→REVERSED（业务红冲）；技术回滚后的反向凭证状态与 origin 标记按财务确认但必须流转一致 |
| 分录 `t_accounting_voucher_entry` | 1 PENDING / 2 POSTED / 3 FAILED | 未 POSTED（PENDING/FAILED）→POSTED（仅过账事务 + 条件更新/锁内重读）；POSTED 不直接回退；技术回滚/作废不发生产账分录回退，使用反向分录；异常修复按审计路径 |
| 缓冲明细 `t_buffer_posting_detail` | PENDING/PROCESSING/SUCCESS/FAILED（以实际枚举为准） | 保持现有独立生命周期；修复重试/CAS/版本；回滚作废仅处理未完成（PENDING/PROCESSING），已 SUCCESS 需冲回走反向/修复 |

**状态不变量（巡检/验收必须验证）**：
1. `voucher.status=POSTED` ⇒ 所有非缓冲分录 `POSTED`；每个已 POSTED 分录在主明细表恰好一条 `(voucher_no,entry_id)`，涉及可用子账户应有对应子明细（按现有业务规则）。
2. 分录 `POSTED` ⇒ 对应主账户明细存在且唯一；子账户场景一致；禁止 POSTED 缺明细自动重记账。
3. 分录未 `POSTED` 且无合法已反向历史 ⇒ 不应存在该 `(voucher_no,entry_id)` 的主/子明细；若存在则视为异常并告警/人工，不自动再记账。
4. 业务流水 `SUCCESS` ⇒ 所有非缓冲分录 POSTED 且缓冲分录均已入缓冲队列（现有逻辑成功语义，除非业务确认改动）；事务 SUCCESS 同步。
5. 已 `REVERSED` 或存在有效反向凭证的凭证，其原异步尝试不能再次入账（迟到消息被拒绝）。
6. 同一 `(biz_type,business_key)` 不存在多个活跃待确认尝试；已确认尝试不被后续补偿/取消改写。
7. 消息消费成功/失败与业务结果一致；`consume_status=CONFIRMED` ⇒ 业务事务已提交且结果可验证（分录 POSTED/已验证幂等状态）。

---

## 4. 数据库变更与迁移方案

### 4.1 迁移边界与前置确认

- 当前最新迁移：`V32__period_end_transfer_dicts.sql`；新脚本命名顺延为 V33、V34（如发布平台要求扩展名/路径一致，按项目现有 `db/migration` 规范创建）。
- `application.yml:44-45` `spring.flyway.enabled: false`：实际由发布平台/DBA 执行迁移；需确认是否使用 Flyway 表/手工执行；无论哪种，V33/V34 执行顺序、版本记录、回滚脚本/备份需入 Runbook。
- 生产 MySQL 版本/`sql_mode` 待确认（项目背景 5.7，仓库 docker 默认 8.0）；DDL 以 MySQL 5.7 兼容语法书写，不依赖 `IF NOT EXISTS`（MySQL 5.7 ALTER 不支持该写法时需通过可重复执行脚本校验）；大表 DDL 需 DBA 评估 `ALGORITHM=INPLACE/COPY`、锁表/主从延迟，必要时低峰窗口或在线 DDL 工具（gh-ost/pt-osc）；**本阶段不执行生产迁移**。
- 迁移策略：**V33 只做向后兼容的加列/加索引，保留 `uk_business_key`；V34 在旧版本退出后切换唯一索引**。

### 4.2 V33：本地消息尝试与消费状态字段（新增列/索引，保留旧唯一键）

建议脚本：`accounting-core/src/main/resources/db/migration/V33__local_message_attempt_columns.sql`

```sql
-- V33：新增尝试/消费状态字段（只增不改旧约束；旧代码可继续运行）
-- 注意：新代码插入新消息时必须显式写 consume_status = 0（待确认）；
-- 本列默认值 9 表示存量/旧版本未设置，避免自动补偿误扫历史消息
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

-- 投递重试扫描（status,next_retry_time）与业务补偿扫描（consume_status,next_compensate_time）
-- 索引名/数量需 DBA 结合表规模确认，可只建当前查询确实需要的索引
ALTER TABLE t_local_message
    ADD KEY idx_local_msg_retry_scan (status, next_retry_time),
    ADD KEY idx_local_msg_consume_scan (consume_status, next_compensate_time);
```

**关键修正（相对原 V33）**：
- 不删除 `uk_business_key`，不添加 `uk_biz_business_attempt`（该索引在旧唯一键存在时无法允许同 business_key 多尝试，且立即删除有旧版本混跑风险）；
- `consume_status` 默认改为 `9`（存量未知），不把历史 `SENT(2)` 映射为 `0-待确认`，防止补偿 Job 自动重试/重复消费历史消息；不再执行无效的 `UPDATE ... WHERE biz_type IS NULL OR biz_type=''`；
- 旧代码忽略新列可继续运行；旧生产者新增消息时未显式写 `consume_status` → 得到 9，待新消费端处理时/存量对账时条件迁移确认；旧消费者消费新消息仍可能更新旧字段，但此阶段禁止新业务尝试/新格式启用，只做安全修复并存。

**存量回填/核对策略（只读报告优先）**：
1. V33 后不批量更新存量记录状态（尤其禁止把 SENT/FAILED 大批量重置 PENDING）；
2. 提供只读核对查询/脚本（按 traceNo/businessKey 关联 `t_accounting_voucher_entry`、`t_account_detail`、`t_sub_account_detail`、`t_accounting_voucher`、`t_business_record`、`t_transaction`），分类存量消息：
   - 分录 POSTED 且明细存在 ⇒ 业务上已过账，可在核对程序/经批准修复中确认（CONFIRMED）；
   - 分录未 POSTED 且无明细且凭证无反向凭证、无部分过账 ⇒ 待补偿/修复候选；
   - 已 POSTED 缺明细、未 POSTED 有明细、存在反向凭证、未知/跨日 ⇒ 异常清单人工/RepairService；
3. 核对/状态迁移必须是代码化的受控任务（带锁与条件更新、审计日志、dryRun），不直接 SQL 改表；在 Phase 3 经批准执行。

### 4.3 V34：唯一索引切换（旧版本退出后执行）

前置条件（全部满足才允许执行）：
- Phase 1A 新代码已全量部署，旧版本生产者/消费者（尤其旧 `markSent` 按 businessKey 更新、旧 consumer 无凭证锁逻辑）已下线/不可再运行；
- 功能开关 `attemptAppendEnabled=false`、`voucherMessageEnabled=false` 仍关闭；环境中不存在 `attempt_no>1` 或 `POSTING_VOUCHER` 新消息（或已完成专项迁移与确认）；
- 只读校验无重复组合：
  `SELECT biz_type,business_key,attempt_no,COUNT(*) FROM t_local_message WHERE is_delete=0 GROUP BY biz_type,business_key,attempt_no HAVING COUNT(*)>1` 返回空；
- 完成备份/DBA 在线 DDL 方案确认。

建议脚本：`accounting-core/src/main/resources/db/migration/V34__local_message_attempt_unique.sql`

```sql
-- V34：全量升级完成、旧唯一键语义退出后执行
ALTER TABLE t_local_message
    DROP INDEX uk_business_key,
    ADD UNIQUE KEY uk_biz_business_attempt (biz_type, business_key, attempt_no),
    ADD KEY idx_business_key (business_key);
```

说明：
- MySQL 5.7/8.0 均在一条 ALTER 中原子切换索引，避免出现“既无唯一约束”窗口；如 DBA 要求先建后删，可拆成“先加新唯一 + 新普通索引，验证后删旧唯一”，但必须在多尝试写入开启前完成二者之一且保证旧唯一不阻断新尝试；需 DBA 评估索引构建锁/耗时；
- V34 后旧版本代码不可直接回滚继续使用（见 9.2 回滚限制）；`idx_business_key` 为按 businessKey 查询/旧接口兼容保留；
- V33/V34 索引数量与表规模需 DBA 评估，可在不影响查询语义前提合并/调整命名。

### 4.4 表字段与 DTO 对应

| 表字段 | 实体/响应 | 说明 |
|---|---|---|
| `biz_type` | `LocalMessagePO.bizType`、`LocalMessageResponse.bizType` | 新增；DTO 可给默认兼容值 |
| `attempt_no` | `LocalMessagePO.attemptNo`、响应 `attemptNo` | 新增，1 起 |
| `parent_message_id` | `LocalMessagePO.parentMessageId`、响应 | 可选审计 |
| `status` | 现有 `status/statusDesc` | 仅投递状态，文案应标注“投递状态”而非成功/失败总状态 |
| `consume_status/consume_error_code/consume_error_message/consume_time/next_compensate_time` | 实体、响应扩展字段 | 新增；兼容旧 JSON 读（未知字段忽略配置已有 `fail-on-unknown-properties: false`） |
| `t_message_receipt` | 保留 | broker msgId+consumer_group 审计/去重；不迁移为本地消息状态主存储；结果契约修正后 status 语义可信 |

---

## 5. 代码改造清单（按文件/方法/优先级）

> 标记：**P0** 资金安全必须；**P1** 核心正确性/迁移/任务；**P2** 运维/监控/优化。Phase 为建议实施阶段。以下文件路径均相对仓库根目录，完整前缀 `accounting-core/src/main/java/com/kltb/accounting/core/`（另有说明除外）。

### 5.1 Phase 1A：最小安全修复（不开启多尝试/新消息格式）

| 编号 | 文件与方法 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P1A-01 | `application/service/PostingApplicationService.java` `doExecutePosting` / `executePosting` | 凭证锁内开启事务并重新读取凭证/分录（当前读）；校验凭证状态条件（只允许 PENDING/FAILED，条件更新 POSTING，受影响 0 行重读判定/幂等）；实时/异步均只处理未 POSTED 分录，跳过已 POSTED 并调用明细存在性检查（缺明细告警不重记）；未 POSTED 已有明细阻断/告警；异步消息写入先检查同 businessKey 是否已有活跃消息/尝试，避免撞唯一键；写消息与状态同事务；同步重试策略优化：不要在长事务/锁内阻塞；失败标记需锁内基于最新状态，禁止对已 POSTED 部分凭证直接 markTransactionFailed（转告警/人工或按修复策略）；对已存在 POSTED 的凭证重试路径返回幂等/受控错误而非重复插入 | P0/高 |
| P1A-02 | `domain/service/PostingDomainService.java` `executeRealTimePosting` | 保留排序批量锁/事务；增加分录状态校验/跳过 POSTED（或由上层已过滤后防御）、明细存在性校验、使用最新分录对象；更新分录条件/受影响校验；发现异常态抛出明确中文业务异常/告警码，不写账户；防止重复插入明细导致误冲账 | P0/高 |
| P1A-03 | `domain/service/AsyncPostingDomainService.java` `writeAsyncPostingMessage` / `sendAsyncPostingMessage` / `consumeAsyncPostingMessage` / `updateStatusIfAllNonBufferPosted` / `executeRollbackOnAsyncFailure` | 写消息：新消息显式 `consume_status=0`、设置 `biz_type`/attemptNo/parent、支持 payload 添加本地 messageId（或通过 Message Keys 传递）；发送成功 `markSent(messageId)` 仅按 message_id 条件更新；消费：增加凭证锁/事务内重读凭证+分录+尝试，校验凭证状态/反向凭证/尝试有效，跳过已 POSTED 并校验明细，未 POSTED 已有明细告警阻断，**全部记账要素从 DB 分录/凭证读取**（金额、方向、账户、科目、会计日期、摘要），条件更新分录 POSTED，唯一键冲突按新事务重查分类处理；消费成功在事务内条件确认尝试（或按选定确认方案）；移除 `markSent(payload.getEntryId())`；状态联动保留但避免重复提交/锁外误更新；余额不足/非重试异常不再调用单边回滚（改由消费者分类处理，见 P1A-05） | P0/高 |
| P1A-04 | `domain/service/RollbackDomainService.java` `executeRollbackForAsyncFailure` / `executeFullJournalRollback` / `rollbackPostedEntries` / `markTransactionFailed` / `hasPendingRollbackData` | 统一凭证锁 + trace 锁顺序；锁内事务重读凭证/分录/尝试；取消/失效全部未确认尝试（新增 `LocalMessageService.cancelAttempts` 语义，覆盖 PENDING+SENT 未确认）；未过账失败无反向凭证不自动冲账；已过账需冲回时：独立 traceNo/traceSeq=1、独立 voucherNo、全局唯一 reverseEntryId、完整写入反向凭证及分录/辅助/明细/余额，按 account_no 升序锁，重复回滚幂等；`markFailedByBusinessKeys` 替换为尝试条件取消，避免按 businessKey 误伤/覆盖；`markTransactionFailed` 不冲回已 POSTED 分录/不覆盖并发状态；辅助核算删除策略需财务确认（可保留/修复） | P0/高 |
| P1A-05 | `infrastructure/messaging/PostingMessageConsumer.java`、`AbstractMqConsumer.java` | 定义显式消费结果（成功/终止失败/可重试），禁止业务失败正常返回却写成功回执；重构分支：余额不足（2001）记录消费失败可恢复并 ACK 终止本尝试（新纯异步零部分过账前提；混合/部分过账按策略转人工/告警，不自动冲账）；不可恢复业务/数据异常记录错误码、告警、不自动补偿；可重试异常抛出交给基类/框架退避重试，重试耗尽转失败/告警不放回滚；取消 `retryCount>=3` 自动回滚逻辑；基类回执 status 与结果一致，回执失败记录告警但不影响消息可靠性；保留 broker msgId+group 去重 | P0/高 |
| P1A-06 | `infrastructure/messaging/LocalMessageService.java` | `markSent` 改为仅按 `messageId` 且有条件（只 PENDING→SENT，含重试计数/重读语义）；新增 `markConsumeConfirmed/markConsumeFailed/markConsumeCancelled` 条件更新、`cancelActiveAttempts(bizType/businessKey, reason)`（覆盖 PENDING/SENT 未确认）；`issueInitial/issueAttempt` 骨架实现（Phase 1B 开关启用前只允许 attempt=1 及兼容旧唯一键）；`selectByBusinessKeys` 支持按尝试返回/最新摘要；`resetToPending`/`resetFailedByTimeRange` 标记废弃并在内部拒绝/改走受控服务（接口兼容期由 P1A-08 控制）；`claimForDeadLetter` 增加 `update_time <= protectedUntil` 条件（或改为显式抢占字段/版本）；`queryPendingByShard` 继续使用但加索引；`markFailedByBusinessKeys` 不再被新流程用作取消消息 | P0/高 |
| P1A-07 | `domain/service/RollbackDomainService.java` + `ReversalDomainService.java`（参照/联动） | 红冲保持现状并回归验证；技术回滚反向凭证编号/分录/关联字段按财务确认口径落地；确认 `orig_voucher_no`/凭证类型查询不会将技术回滚误当业务红冲；更新 `hasPendingRollbackData` 识别新尝试/反向凭证/明细一致性；如技术回滚不生成反向凭证的备选方案需设计审计载体（不做无分录反向凭证） | P0/高 |
| P1A-08 | `application/service/LocalMessageApplicationService.java`、`interfaces/LocalMessageOpsController.java`、`infrastructure/job/LocalMessageRetryJob.java`、`LocalMessageDeadLetterJobHandler.java` | `replay` 禁止将 SENT 当成功；手工重试改走“校验业务状态/部分过账/反向凭证后追加补偿尝试/受控重发”服务（Phase1A 可先用受控重发/明确错误，Phase1B 完整追加）；`reset` 下线或改为受控追加/标废兼容返回，不能直改状态；RetryJob 默认仅 PENDING；`retryFailed/mode=all` 禁用或迁移至统一受控服务；DeadLetter 与 RetryJob 单一归属，修复并发抢占；增加 dryRun/traceNo 参数留给补偿服务 | P1/高 |
| P1A-09 | `application/service/JournalingApplicationService.java`、`domain/service/PostingMonitorDomainService.java`、`infrastructure/job/HangingJournalCompensationJobHandler.java` | `reconcileHangingJournal` 不再对 POSTING 超时执行整笔强退、不再对 FAILED/PENDING 盲目调用 `executePosting` 触发重复插入；改为逻辑成功状态同步/异常告警/超时标记，重过账交给受控补偿/修复服务；`retryJournal` 仅允许安全前提失败流水并改走统一修复/补偿路径（禁止重复消息）；`PostingMonitorDomainService.retryAbnormalVoucher` 状态范围与过账入口一致或改为受控重试服务；修复 `AccountingVoucherMapper.selectByStatusAndDateRange` posting_type 条件为数值枚举（如 `posting_type IN (1, 2)` 以枚举为准），并补测试确认；同步清理/保留辅助核算策略按财务确认 | P1/高 |
| P1A-10 | `domain/service/BufferPostingEngineDomainService.java`、`application/service/BufferPostingApplicationService.java`、`infrastructure/persistence/repository/BufferPostingDetailRepository.java` | 修复 `EOD_BATCH` 调用 `executeEodPosting`；`resetForRetry` 带 version 或使用条件更新保证乐观锁/并发安全；补偿/人工重试增加抢占/条件领取（PENDING/FAILED 状态 CAS 或缓冲锁内二次状态检查）与重试上限控制；处理失败异常分类；保持独立引擎边界，不影响本轮凭证级消息；补测试 | P1/中 |
| P1A-11 | 迁移脚本 V33、V34 占位实现；`LocalMessagePO`、`LocalMessageResponse`、`LocalMessagePageQueryRequest`、前后端字段 | 实现 V33 字段映射/默认；DTO 增加 bizType/attemptNo/consumeStatus/consumeErrorCode/consumeErrorMessage/consumeTime/nextCompensateTime/parentMessageId；前端本地消息列表展示投递状态与消费状态及错误原因（先展示兼容旧字段）；`LocalMessageOpsController` 响应字段同步；V34 脚本准备但按发布流程单独执行 | P1/中 |
| P1A-12 | 测试/配置 | 补真实 MySQL 集成/并发测试；更新 `PostingMessageConsumerTest` 错误语义；新增功能开关配置（见 5.4）；`application.yml`/Nacos 配置项文档；监控指标补充（见 5.5） | P1/高 |

### 5.2 Phase 1B：唯一索引切换与追加式尝试/受控重试

| 编号 | 文件与方法 | 改造内容 | 优先级 |
|---|---|---|---|
| P1B-01 | 数据库执行 V34（前置满足后） | 按 4.3 执行索引切换；确认旧唯一键被组合唯一替代、`idx_business_key` 存在、无活跃旧版本写入；记录变更与验证结果 | P1/高 |
| P1B-02 | `LocalMessageService` / 新增 `LocalMessageAttemptService`（建议放 `infrastructure/messaging` 或 `application/service`） | 实现受控 `issueInitial` / `issueCompensationAttempt` / `appendAttempt`：per-businessKey 锁 + `TransactionTemplate` + 活跃尝试检查 + max+1 + 唯一约束冲突重试；不允许无锁查 max+1；校验业务状态/无部分过账/无反向凭证前置由调用方（补偿/运维/修复服务）提供；显式设置字段与审计（来源/原因可存 error_code 或 parent/payload） | P1/高 |
| P1B-03 | `LocalMessageService` / `LocalMessageAttemptService` | 实现消费确认/失败/取消条件 SQL；`markSent` 条件更新；旧尝试保留；增加按 bizType/businessKey 查最新/全部尝试、按状态扫描查询；`claimForSend` 保持；补救 `RetryJob`/`DeadLetter` 统一受控重发入口；旧 `reset/replay` 接口改为调用 AttemptService（或明确下线兼容策略） | P1/高 |
| P1B-04 | `LocalMessageApplicationService`、Controller、API DTO、前端 | 手工重试按钮调用受控补偿尝试接口（校验返回明确原因，如部分过账不允许自动重试）；分页/详情支持筛选 consume_status/biz_type、尝试历史展示；`reset` 兼容返回/废弃标记；更新接口文档 | P1/中 |
| P1B-05 | 测试 | 多线程并发追加同 businessKey 只有一个成功/号连续；活跃尝试防重；`markSent` 只更新指定 messageId；取消 SENT 未确认；索引迁移升级/兼容测试；旧版本回滚约束验证 | P1/高 |

> 开关：`accounting.messaging.attempt-append.enabled`：V34 完成前强制 false；完成后 true；开启后所有新增尝试必须走 P1B-02 服务；关闭开关时手工重试/补偿按安全错误返回，不直接改状态。

### 5.3 Phase 2：凭证级 `POSTING_VOUCHER` 消息与消费补偿 Job

| 编号 | 文件与方法 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P2-01 | 新增 `infrastructure/messaging/VoucherPostingPayload.java`；`PostingMessagePayload.java` 兼容改造 | `VoucherPostingPayload` 含 `voucherNo`、`txnNo`/`traceNo`、`bizType=POSTING_VOUCHER`、`localMessageId`、`attemptNo`（可按协议设为可选）；旧 `PostingMessagePayload` 保留支持存量，消费时校验 DB 权威字段；payload 不再作为金额/方向来源；序列化字段兼容新增/忽略未知 | P0/高 |
| P2-02 | `PostingApplicationService.doExecutePosting` + `AsyncPostingDomainService`（或新 `VoucherPostingDomainService`） | 当 `voucherMessageEnabled=true` 且存在非缓冲异步分录时：只为整张凭证生成 1 条 `POSTING_VOUCHER` 本地尝试（`business_key=voucherNo`、attempt=1、consume_status=0、parent null），同事务写入；移除逐分录 `POSTING_ENTRY` 新生成；空集合不发消息；实时分录与缓冲分录按边界处理；写消息防重（凭证锁/活跃检查）；发送事务外 | P0/高 |
| P2-03 | `domain/service/AsyncPostingDomainService.java`（扩展或新服务方法 `consumeVoucherPostingMessage`）、`PostingMessageConsumer.java`、`RocketMqConsumerConfig.java`/tag 路由 | 新方法实现第 2.1.2 节凭证级单事务消费：凭证锁+事务、加载凭证/全部非缓冲分录、尝试有效/凭证状态/反向凭证校验、四象限明细检查、按 DB 分录重算、按 account_no 升序批量锁主/子账户、子账户按序、写明细/更新余额/条件更新分录、终态联动（事务/流水/凭证，保留缓冲逻辑成功语义）、同事务条件确认尝试；消费端按 tag/bizType 分流 `POSTING_VOUCHER` 与 `POSTING_ENTRY`；路由分发确认仍订阅 `posting_topic` `*` 或显式双 tag，需验证 | P0/高 |
| P2-04 | `PostingMessageConsumer` / `AbstractMqConsumer` | 完成结果契约：成功/终止失败（余额不足/不可恢复/取消）/重试；回执记录正确状态；取消/过期/非法尝试拒绝并记录消费取消/失败；失败重试耗尽不自动冲账；告警指标 | P0/高 |
| P2-05 | `JournalingApplicationService.reconcileHangingJournal` / `HangingJournalCompensationJobHandler` | 完成安全改造：仅终态同步/异常上报/掉单告警；禁止自动重过账和 30 分钟强制整笔回滚；明确恢复调度与开关 | P1/高 |
| P2-06 | 新增 `infrastructure/job/PostingCompensationJobHandler.java`（或复用/拆分 DeadLetter，保持单一职责） | 实现第 2.1.5 节扫描与处理：可恢复失败（2001）到期追加尝试；SENT+待确认/未知超时核对业务状态并修复确认/取消/追加；校验无反向凭证/无部分过账异常/最新有效尝试；余额不足跳过退避；次数/时长上限转告警；dryRun/limit/traceNo/时间范围/shard/限速；统计日志与指标；不自动处理部分过账/异常数据；与投递 Job 不重叠 | P0/高 |
| P2-07 | `LocalMessageRetryJob` / `LocalMessageDeadLetterJobHandler` / 受控重发服务 | 收敛失败重发归属：RetryJob 仅 PENDING；DeadLetter 作为慢投递/告警（若保留）统一走受控重发/追加；修复抢占 CAS；禁止直接复用 `markSent` 无状态条件；旧 `retryFailed/mode=all` 移除或改为追加尝试并明确迁移；手工 replay 走同一服务 | P1/中 |
| P2-08 | `accounting-api` DTO、Controller、前端 | 本地消息详情/列表展示 `bizType/attemptNo/status(投递)/consumeStatus/consumeErrorCode/consumeErrorMessage/consumeTime/nextCompensateTime`，尝试历史、错误原因与按钮文案区分（重发/追加补偿）；`journal` 页本地消息列表扩展；新增运维页如需要；接口文档 | P1/中 |

> 开关：`accounting.messaging.voucher-message.enabled`：默认 false；必须在 Phase 1 新消费者（支持双 payload/tag）全量上线后，才按租户/业务线/白名单灰度开启新消息生产；旧消费者全量退出后才能全量开启。灰度期间双消费兼容、旧 `POSTING_ENTRY` 仍可正常消费。

### 5.4 Phase 3：业务补偿验证与存量修复

| 编号 | 文件/产物 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P3-01 | 新增 `application/service/PostingRepairService.java`（或 `domain/service/PostingRepairDomainService`，按现有分层）及 `PostingRepairJobHandler`/受控运维入口 | 存量盘点与修复：支持 dryRun 输出分类/影响清单；正式模式按批次在 trace→凭证→账户锁（按 account_no 升序）内校验并执行财务确认的修复动作：补齐缺失分录/修订技术回滚/保持失败等；每笔校验无反向凭证冲突、明细匹配（POSTED 必有且唯一明细、未 POSTED 无可重复明细/异常历史符合定义）、尝试状态；不得改/删原消息历史；新动作产生新尝试/审计记录；幂等防重；记录修复前后余额/明细/状态/操作人原因；提供 batch limit/shard/stop | P0/高 |
| P3-02 | 代码化存量分类/核对报告（只读脚本/Job dryRun） | 按 4.2 分类扫描全量数据，输出 traceNo 清单/需补记金额/反向凭证/辅助情况/消息状态；由财务确认后选择：补齐并重开状态 vs 修订冲回后新 trace；样本一/二单独核对（注意样本一辅助是否已删、外部已 POSTED 无反向凭证；样本二挂起 Job 必须先中和）；补足内部账户余额需有业务/财务手工凭证审计依据，不由修复 Job 自动充值 | P0/高 |
| P3-03 | `HangingJournalCompensationJobHandler` 恢复调度/修复验证 | 在 P2-05 完成后，经评审/开关测试恢复挂起巡检调度（只同步/告警）；确认不再对样本/存量强行回滚；观察周期与指标 | P1/中 |
| P3-04 | 测试/演练 | Phase 3 前完成存量修复 dryRun 演练与备份/恢复演练；修复后校验余额、明细、凭证/分录/流水状态、尝试状态；形成审计报告 | P1/高 |

### 5.5 Phase 4：监控、运维、清理与文档

| 编号 | 工作项 | 内容 |
|---|---|---|
| P4-01 | 监控指标（`infrastructure/monitor/AccountingMetrics.java` 及采集点） | 补充：
- `accounting_local_message_pending_count`（投递待发送）
- `accounting_local_message_consume_pending_count` / `consume_failed_count{error_code}`
- `accounting_posted_entry_missing_detail_count`
- `accounting_nonposted_entry_with_detail_count`
- `accounting_partial_posted_voucher_count`
- `accounting_posting_compensation_total{result}` / `retry_exhausted`
- `accounting_local_message_sent_consume_pending_stale_count`
- 注意与现有 `accounting_posting_total`/`accounting_posting_duration_seconds`/`accounting_buffer_*`/`accounting_local_message_failed_count`/`accounting_eod_status` 风格一致；指标需真实采集实现，不只是文档列表 |
| P4-02 | 告警（`accounting-core/src/main/resources/alert-rules.yml` 及运维平台） | `INSUFFICIENT_BALANCE` 消费失败 >0（或按业务容忍）；部分过账/明细异常 >0；`SENT + 待确认` 超时 >0；补偿次数/时长超限；回滚失败/重复冲突；任务失败；阈值/通知渠道由运维确认 |
| P4-03 | 清理旧逻辑/旧接口/旧消息 | 确认无旧 `POSTING_ENTRY` 在途/积压后下线旧生产者路径/兼容方法；兼容期结束后下线 `reset` 直改接口；旧字段/旧状态 CONFIRMED 兼容读清理需评估；旧 `markFailedByBusinessKeys`/按 businessKey 更新移除；`LocalMessageRetryJob` 旧 `retryFailed/mode=all` 不保留；保留历史审计数据不物理删除 |
| P4-04 | 文档/运维手册 | 更新本地消息状态说明、错误码表（2001 等）、补偿/修复操作手册、应急处理流程、DDL/回滚 Runbook、监控看板说明 |
| P4-05 | 性能与回归 | 实时入账 P99 ≤ 500ms、余额查询 P99 ≤ 100ms 不退化（原项目性能目标）；锁粒度/事务时长/索引效果评估；同步重试阻塞优化为异步/不阻塞请求线程；输出回归报告 |

---

## 6. 消息模型与 Try 状态细则

### 6.1 Payload

**Phase 1 兼容 `PostingMessagePayload`（存量 `POSTING_ENTRY`）**：
- 字段可保留现有字段以兼容存量消费者/回放；消费端校验 DB 与 payload 不一致时：以 DB 为准并告警，必要时拒绝异常不一致；
- 新代码生成时新增本地 `messageId`/attempt 信息（可放 payload 或通过 Message Keys 传递；现有发送 keys=本地 message_id，消费端可从 `MessageExt.getKeys()` 获取并在回执/确认中传递），不再依赖 entryId 查消息；
- 不把 payload 金额当权威：`consumeAsyncPostingMessage` 改为读取 `entry`/`voucher` 的金额、方向、账户、科目、币种、摘要、会计日期；payload 仅用于定位/兼容校验。

**Phase 2 `VoucherPostingPayload`（`POSTING_VOUCHER`）**：
```text
voucherNo, txnNo(optional校验), traceNo(optional校验), bizType, localMessageId, attemptNo
```
- 不携带金额/方向/账户列表；
- 消费端重新查数据库凭证+全部非缓冲分录；若凭证不存在/已 REVERSED/存在有效反向凭证/尝试无效/分录异常则拒绝并记录状态。

### 6.2 消息路由与兼容

- 当前 `RocketMqConsumerConfig` 订阅 `posting_topic`，tag `*`，消费组 `GID_ACCOUNTING_POSTING`（可配置）；保持双 tag 兼容或显式订阅双 tag（验证 RocketMQ 表达式），新消费者必须支持解析两种 payload/tag；
- 旧消费者只能解析旧 `POSTING_ENTRY`，不能消费 `POSTING_VOUCHER`；因此**先全量升级消费者，再开启新消息生产**；若无法确保所有节点升级，设置新消息发到独立 tag + 新消费组/灰度白名单，待旧积压清空后切换；
- `t_local_message.topic/tag` 保留规范值；`biz_type` 与 tag 一致并校验。

### 6.3 回执/ACK/状态对应（目标）

| 消费结果类型 | `PostingMessageConsumer` 结果 | `AbstractMqConsumer` 回执 | RocketMQ 返回 | 本地消息尝试状态 |
|---|---|---|---|---|
| 成功过账 | SUCCESS | status=1 成功回执 | CONSUME_SUCCESS | 业务事务内 consume_status=1 CONFIRMED（事务提交） |
| 已验证已过账幂等 | SUCCESS（幂等） | status=1 | CONSUME_SUCCESS | 条件更新 consume_status=1（如原 0/9；已终态保持/幂等） |
| 余额不足（2001，可恢复） | TERMINAL_FAILURE（ACK 终止本尝试，不重投） | status=2 失败回执（记录 errorCode `"2001"`/语义码、原因） | CONSUME_SUCCESS（已 ACK 终止该消息；不无限重投） | 独立事务条件更新 0/9→2 FAILED + next_compensate_time（前提：无部分过账策略允许） |
| 不可恢复业务/数据异常 | TERMINAL_FAILURE | status=2 失败回执 | CONSUME_SUCCESS 或按安全策略 ACK 终止 | 条件更新 0/9→2 FAILED（error_code 数据异常/不可恢复）；不自动补偿/告警人工 |
| 已取消/迟到/非法尝试 | TERMINAL_CANCELLED/SUCCESS（拒绝且无变更） | status=2 或明确终止失败（不得写成功误报） | CONSUME_SUCCESS（已拒绝，无账务变更） | 尝试已是 CANCELLED/FAILED 则保持不变；若为漏记可条件取消/告警 |
| 可重试系统异常 | RETRY（抛异常/由基类处理） | status=2 失败回执 | RECONSUME_LATER | 不提前确认；尝试保持 0/9；超过上限后由补偿/对账转 FAILED/告警，不冲账 |
| 回执写入失败 | 不影响已确定的业务处理 | 仅记录 error 日志/告警指标 | 按业务结果返回 | 尝试状态已在业务事务/条件事务内落库；后续重投靠幂等与状态修复 |

> 需修改 `AbstractMqConsumer` 以支持显式结果，避免仅凭“不抛异常=成功”写 status=1；如短期无法扩展结果类型，至少应允许子类通过返回值/受保护字段声明终止失败并在回执写 status=2、返回 CONSUME_SUCCESS，不得写成功。

---

## 7. 存量异常数据处理方案

### 7.1 Phase 0 止血与数据核查（只读、不改库）

1. **暂停/中和高风险自动任务**：确认并暂停 `hangingJournalCompensationJob`（防 30 分钟强退部分过账/等待资金数据）、按需暂停旧 `LocalMessageRetryJob` 的 `retryFailed/mode=all`、旧死信/手工 reset 操作；调度变更需运维记录与可恢复方案（本评审不执行）。
2. **全量只读盘点**（不只样本两条）：
   - 扫描凭证状态 `IN (2,4)` 且存在部分已过账分录的凭证、关联 trace/业务流水/事务状态；
   - 核对每条已 POSTED 分录是否恰有一条对应 `t_account_detail`（及子账户明细按业务）、每条未 POSTED 分录是否无对应明细或已有可解释的反向明细；
   - 检查是否存在 `orig_voucher_no` 关联的 `REV`/反向凭证、是否业务红冲或技术回滚；
   - 检查辅助核算是否被逻辑删除及影响；
   - 检查关联本地消息 `status`/`t_message_receipt`/（V33 后 consume_status）与业务状态对应；
   - 统计受影响账户（尤其内部资金账户 `INNER...`）、待补记金额、可用余额缺口、跨会计日情况。
3. **备份与审计**：DBA 备份 `t_local_message`、`t_message_receipt`、`t_accounting_voucher`、`t_accounting_voucher_entry`、`t_account_detail`、`t_sub_account_detail`、`t_business_record`、`t_transaction`、`t_account`/子账户等；记录盘点快照时间与人员。
4. **资金核对与补足**：由业务/财务核对手工补账凭证（如历史 `VOU...` 手工凭证）合规性与金额；修复 Job 不自动充值；补足余额前需确认对既有资金与账务的影响。
5. **样本核对**：
   - 样本一 `LOAN_DISBURSE_L202612140000001002`：凭证 FAILED、事务/流水 FAILED、外部分录 POSTED+明细、内部分录 FAILED+无明细、消息 SENT/回执成功、无反向凭证；需确认辅助核算是否已被 `executeRollbackForAsyncFailure` 删除；由财务确认“补齐内部分录并重开状态”或“冲回外部并按新 trace 重新发起”。
   - 样本二 `LOAN_DISBURSE_L202612080000001007`：凭证 POSTING、流水/事务 PROCESSING、外部分录 POSTED、内部分录未过账、消息 SENT、无反向凭证；先中和挂起 Job 防强退；确认补齐/重建策略后受控处理。
   - 核对存量涉及所有风险数据，避免仅修样本导致其他凭证悬挂。

### 7.2 修复分类与处理策略（Phase 3，需财务确认）

| 分类 | 判定条件（需代码核对，禁止仅凭 SQL 猜测） | 处理 |
|---|---|---|
| C0 健康已过账 | 凭证/分录/明细一致，POSTED 分录均有且仅有一条明细，无未过账异常 | 无需修复；可将存量未知消费状态在核对后标 CONFIRMED（审计） |
| C1 零过账失败/待资金 | 凭证/流水/事务 FAILED/非终态失败；所有非缓冲分录未 POSTED 且无明细；无反向凭证；无活跃有效过账 | 若财务允许自动补偿且资金补足：通过 AttemptService 追加新尝试按正常流程过账；否则保持 FAILED 由业务新 trace 重发；旧尝试置 FAILED/CANCELLED 不删除 |
| C2 部分已过账（无反向凭证、明细匹配） | 存在 POSTED 分录且明细存在；存在未 POSTED 分录且无明细；凭证/流水/事务可能 FAILED 或 POSTING；无有效反向凭证；无 POSTED 缺明细/未 POSTED 有明细 | **需财务二选一**：①只补未过账分录（受控 RepairService 锁内按 DB 计算补齐、更新分录/凭证/事务/流水状态，审计）；②修订后的技术回滚冲回已 POSTED 分录（完整反向凭证/分录/明细/余额），取消尝试，业务以新 trace 重新发起；不得直接追加普通消息后放任旧状态/并发 |
| C3 已冲回/存在反向凭证 | 已存在有效反向凭证/技术回滚记录/红冲关联；原凭证可能 FAILED/REVERSED | 不重复过账；核对反向凭证/分录/明细是否完整且余额一致；不完整则人工会计调整/Repair 专项；业务重新发起用新 trace；禁止对原记录直接重放/追加消息 |
| C4 明细异常 | POSTED 缺明细；未 POSTED 已有非反向历史明细；明细条数>1；子账户明细不一致；余额与明细推算不符（用代码核对绝对值/历史，不通过 SQL 直接计算余额） | 只告警/人工核查，禁止自动补明细/重复入账；由财务/会计出具调整方案并在审批后受控修复/手工凭证处理 |
| C5 尝试/消息异常 | 存在 SENT+consume_status 待确认/未知超时、回执成功但业务失败、重复尝试活跃、失效消息仍可投递等 | 先校验业务最终状态：已一致则条件修复尝试状态 CONFIRMED/CANCELLED；未入账且安全前提满足则受控追加/复制；不满足转人工；不批量改原 status |
| C6 历史已红冲/已成功但流水状态不一致（逻辑成功自愈） | 由现有逻辑成功规则扫描 | 按现有 `isJournalLogicallySuccess` 与终态规则校验后状态对齐/告警；不改账务金额 |

### 7.3 RepairService 设计要点

- 输入：`dryRun=true/false`、`traceNo`（可选）、`limit`、`shardIndex/shardTotal`、`class`（仅允许的分类）、`operator/reason`、功能开关（默认关闭/仅 dryRun）；
- 流程：只读分类报告 → 审核批准 → 逐笔加锁执行：
  - 锁顺序：trace 幂等锁（若需要）→ 凭证锁 → 账户行锁（按 account_no 升序）→ 业务行；
  - 事务内重新加载最新凭证/分录/明细/尝试/反向凭证，复核分类条件未变化；
  - C1/C2（若选补齐）：只对缺失未过账且无明细的分录按 DB 权威数据过账，更新余额/写明细/条件更新分录；更新凭证/事务/流水终态按财务确认口径；记录操作审计（前后状态/金额/原因）；
  - C2（若选冲回）：调用修订后的技术回滚（完整反向凭证、独立编号、锁内、幂等、取消尝试）；
  - C3/C4 不自动动作，仅输出清单/告警/人工会计调整；
  - 修复后校验不变量（第 3.4 节）并在同一或后续只读任务确认；校验失败回滚/停止本批并告警；
- 幂等：同一 trace/修复动作重复执行时先检查是否已完成/已有同类型修复记录，拒绝重复记账/重复冲回；所有 SQL 为条件更新/唯一约束保护；
- 不删除/覆盖历史消息、回执、账务记录；不直接修改辅助核算删除状态以“凑数”（辅助恢复需财务确认）；
- 记录：修复批次报告、逐笔清单、影响余额/明细前后对比、操作人/审批人、业务/财务确认单号。

### 7.4 紧急兜底

- 如线上仍有风险，仅可进行经核验的少量受控操作，且必须通过上述代码服务/审计流程；**禁止**：全表批量 `UPDATE t_local_message.status`、批量点击流水重试、对已有反向凭证/部分过账数据直接重放、手工删除消息/回执/明细、用 SQL 直接计算/更新账户余额。
- 任何临时止血需用户/负责人批准并记录审计/回滚步骤。

---

## 8. 分阶段实施计划、验收与测试

### 8.1 Phase 0：线上止血与只读核查（建议 0.5~1 天，不写业务代码/库）

| 任务 | 交付/动作 | 验收 |
|---|---|---|
| P0-1 任务中和 | 确认并暂停 `hangingJournalCompensationJob`、旧 `retryFailed/mode=all`/死信/手工 reset 等高风险自动路径（运维配置变更记录） | 高风险调度停止/受限，业务不因自动强退产生新异常；恢复路径明确 |
| P0-2 只读盘点 | 输出全量异常凭证/流水/账户/消息/反向凭证分类报告，包含样本一/二核对 | 数据清单可追溯至 traceNo；不修改任何数据 |
| P0-3 备份与基线 | DBA 备份/快照；记录账户余额/明细/关键状态基线 | 可恢复；审计可追溯 |
| P0-4 口径确认 | 产品/财务确认第 10 节关键口径（余额不足、部分过账修复、WAIT_FUNDS、跨日、技术回滚凭证） | 形成书面确认；未确认项默认不自动补偿/不自动冲账 |
| P0-5 迁移评审 | DBA/运维确认 MySQL 版本/sql_mode/Flyway 禁用下迁移流程/V33/V34 在线 DDL 方案 | 迁移 Runbook 评审通过 |

### 8.2 Phase 1A：核心安全修复与 V33（建议先编码+测试+评审）

| 任务（对应第 5.1 节） | 验收（必须在真实 MySQL 测试库验证） |
|---|---|
| P1A-01/02 重试过滤与实时/锁内重读、明细异常检查 | 重试已有 POSTED 分录不分录不重复更新余额/明细、不报 `uk_business_key`；部分过账重试被安全处理（不新增重复、不误标失败）；POSTED 缺明细/未 POSTED 有明细告警且不写账户；所有表余额/明细条数断言通过 |
| P1A-03/04 消费凭证锁/状态/权威 DB/尝试有效/回滚修订/尝试取消/迟到拦截 | 双消费者并发同凭证/同分录最终只产生一套余额和明细；迟到消息对已回滚/FAILED/REVERSED 凭证不产生任何变更；回滚不撞 `uk_trace_no`/`uk_entry_id`、反向凭证/分录/明细完整、重复回滚幂等；SENT 未确认尝试被 CANCELLED；不存在余额/明细被重复冲回 |
| P1A-05/06 余额不足分类/结果契约/回执修正/消息状态操作 | 余额不足不写成功回执、不成功 ACK 语义错误、不触发单边回滚；消费成功/失败/取消状态与业务事务一致；`markSent` 只影响指定 messageId 且有状态条件；手工 replay 不再把 SENT 当成功；`claimForDeadLetter` 并发只有一个成功/无重复发送 |
| P1A-08/09/10 任务/挂起/监控/缓冲缺陷 | 挂起 Job 不再对等待/部分数据自动强退/重复过账；异常凭证查询 posting_type SQL 修正后有预期结果；RetryJob/DeadLetter/replay 无重复投递；缓冲 EOD 调用正确、reset/补偿 CAS/重试上限验证通过 |
| P1A-11/12 迁移与测试/开关 | V33 在真实 MySQL 5.7/目标版本测试库执行成功、旧代码兼容；新旧代码混合部署基础场景不报错；`PostingMessageConsumerTest` 更新并通过；新增真实 DB 集成/并发测试通过；开关 `attempt-append=false`、`voucher-message=false` 下兼容 |

### 8.3 Phase 1B：V34 与追加尝试/受控重试

前置：Phase 1A 全量上线且旧节点已退出、开关关闭、无重复组合（4.3 校验）。
验收：
- V34 索引切换成功，旧 `uk_business_key` 不再阻断；`uk_biz_business_attempt` 生效；按 businessKey 查询索引可用；
- 多线程/多实例并发追加同业务键只有一个活跃/号连续且不重复；活跃时拒绝新建；唯一冲突按重试/返回正确；
- `markSent`/确认/失败/取消条件更新已验证受影响行数与状态迁移；旧历史不被改回 PENDING；
- 手工重试/受控补偿走新服务，联锁校验部分过账/反向凭证/异常态拒绝并给明确中文提示；旧 reset 不直改表；
- 回滚旧版本代码限制与开关关闭验证。

### 8.4 Phase 2：凭证级消息与补偿 Job（灰度）

前置：V34 完成、消费者全量支持双 payload/tag、相关口径确认。
验收：
- 纯异步凭证只生成 1 条 `POSTING_VOUCHER`；一条凭证内多条异步分录在一个事务提交/回滚（模拟第 2 条余额不足时第 1 条账户余额/明细也不落库）；
- 消费并发/重复/迟到/已 POSTED/缺明细/已有明细/反向凭证场景均安全，最终余额/明细断言正确；
- 余额不足记录消费失败 2001 与退避；新增补偿 Job 到期追加新尝试（不重置旧行），资金补足后自动收敛；补偿仍不足继续退避；超限/跨日告警人工；
- 补偿 Job dryRun 不写库，limit/traceNo/shard 有效；重复节点并发只生成一个有效尝试；不自动处理部分过账/异常态/反向凭证；
- 旧 `POSTING_ENTRY` 可正常消费；旧消费者不能消费新格式的限制通过先升级/灰度验证规避；
- 混合实时+异步/缓冲凭证按确认策略运行，不引入不可控部分过账；缓冲流程回归通过；
- 挂起 Job 仅巡检，不再强退/重复过账；监控指标/告警有效。

### 8.5 Phase 3：存量修复与恢复（需财务确认/dryRun）

验收：
- dryRun 报告覆盖全量异常分类，样本一/二及所有 C1/C2 清单经财务/业务确认；审批/备份记录完整；
- C1/C2 修复在真实库验证最终余额、主/子明细条数/金额、凭证/分录/事务/流水状态一致且不变量成立；未过账分录补齐不重复，已过账不新增消息/明细；C3/C4/C5/C6 按分类正确处理/告警不误改；
- RepairService 幂等、并发安全、审计完整；不删除消息/回执/账务记录；无直接 SQL 改状态/余额；
- 修复后挂起巡检恢复按安全逻辑运行，观察无回归；业务/财务验收签字。

### 8.6 Phase 4：运维、监控、清理与性能

验收：
- 指标真实上报，告警触发/恢复演练通过；运维手册/错误码表可用；
- 旧生产者/旧 consume 兼容路径、旧 reset/replay/`retryFailed` 等确认无调用后清理；旧 `POSTING_ENTRY` 积压清零；
- 性能回归：实时入账 P99 ≤ 500ms、余额查询 P99 ≤ 100ms（项目目标，需在基线环境测量）；锁/事务指标正常；
- 全量回归测试通过，代码 Review 通过，无已知 P0/P1 未关闭问题。

### 8.7 测试计划补充明细

> 任务书要求测试必须验证最终账户余额和账户明细，而不仅是方法返回值/状态字段。当前仓库缺少真实 DB 约束/并发测试（全部为 Mockito 单测），应在 Phase 1A 起增加基于真实 MySQL（Testcontainers 或匹配生产版本的测试库）的集成/并发测试；应用层测试保持中文注释/用例清晰。

| 分类 | 新增/修改测试（至少覆盖） | 断言重点 |
|---|---|---|
| 重复消费 | 同 broker msgId 重复回调；不同 msgId 携带同一本地 messageId/同一凭证；同分录多消费者并发；已 POSTED 分录再次消费；数据库提交后消费者宕机重投；同凭证多条异步消息并发 | 账户余额、主/子明细条数/金额只变化一次；消费状态/回执正确；无重复回执成功掩盖失败 |
| 余额不足 | 凭证内第1条异步成功、第2条余额不足（新 `POSTING_VOUCHER` 事务整体回滚）；全部异步均未过账余额不足；混合实时+异步余额不足（按确认策略）；补足余额后自动补偿；补偿时仍不足 | 纯异步失败零部分过账；余额/明细无变化；消费失败 code=2001、无成功回执；补偿新尝试成功一次；不足继续退避；混合不自动错误冲账 |
| 消息异常 | MQ 发送返回 null/异常保持 PENDING；发送成功但本地 markSent 失败；消费事务成功但确认状态更新失败/回执写入失败；消费事务失败但回执误写（回归）；MQ 重复投递；发送重试与业务补偿同时发生；SENT+待确认超时；迟到消息 | 投递状态/消费状态/回执/业务状态各自正确；无重复记账；重投幂等；超时核对修复；迟到拒绝 |
| 回滚/红冲 | 失败后回滚；部分过账后回滚；已回滚凭证收到迟到消息；同凭证重复回滚；红冲凭证重复提交；同 traceNo 重新提交；技术回滚反向凭证/分录/明细一致性 | 回滚成功不报 `uk_trace_no`/`uk_entry_id`；余额/明细双向一致；重复回滚不产生二次冲回；迟到无变更；红冲原凭证 REVERSED/红冲完整；同 trace 幂等返回旧结果 |
| 并发补偿/Job | 两个 Job 同时补偿同一凭证；人工重试与自动补偿并发；同业务键同时创建两个 attempt；消息仍在消费中触发补偿；补偿执行中服务宕机/重启；DeadLetter 并发 claim；手工 replay 与 Job 并发；缓冲补偿/人工并发 | 唯一索引+锁只有一个有效尝试/无重复发送；旧记录不改写；宕机后按尝试/PENDING 继续；dryRun 不写库；所有断言最终余额/明细 |
| 系统/边界 | 账户冻结/注销/账户不存在、凭证 REVERSED/FAILED、反向凭证存在、POSTED 缺明细、未 POSTED 有明细、payload 金额/方向被篡改、DB 临时异常、锁冲突/乐观锁冲突、跨会计日/缓冲逻辑成功、多账户排序死锁验证 | 分类正确：幂等/可重试/终止失败/人工告警；绝不因 payload 记错金额；异常态无自动补记/无错误回滚；排序加锁无死锁；缓冲独立行为正确 |
| 迁移/兼容 | V33 在 MySQL 5.7/8.0 测试库升级；旧代码+新 schema；V33->V34 索引切换前后查询/插入；旧/新 payload 双消费；旧 messages SENT/未知状态处理；回滚限制验证 | 迁移成功无数据丢失；旧代码在 V33 后可用；V34 后组合唯一约束生效；兼容消费正确；存量未知不自动补偿 |
| 测试调整 | 更新 `PostingMessageConsumerTest` 中 `consume_nonRetryableException_executesRollback_returnsConsumeSuccess`、`consume_retryLimitExceeded_executesRollback_returnsConsumeSuccess` 等固化错误语义的预期；补 `LocalMessageService` 单测（目前无独立测试类）、`PostingApplicationServiceTest` 找回/重试/并发、`RollbackDomainServiceTest` 真实约束、`AbstractMqConsumerTest` 结果契约、`PersistenceAffectedRowsEnforcementTest` 真实 DB 补充 | 新语义断言通过；无“业务失败却成功回执”的测试预期 |

---

## 9. 上线顺序、兼容矩阵与回滚方案

### 9.1 上线顺序（严格按开关/阶段）

1. **Phase 0**：运维配置暂停高风险 Job（如有调度）→ DBA 备份/基线 → 只读盘点 → 财务口径确认 → 迁移 Runbook 评审。
2. **V33 DDL**：测试库先在项目要求版本（MySQL 5.7/生产确认版本）执行并验证旧版本代码可运行；生产低峰/在线 DDL 执行 V33；验证列/索引/旧唯一键保留、旧业务读写正常。新字段默认 9/旧行为兼容。
3. **Phase 1A 部署**：部署含安全修复的代码（开关 `attempt-append.enabled=false`、`voucher-message.enabled=false`）；新消费者兼容旧 `POSTING_ENTRY`；观察 `POSTING_ENTRY` 正常消费；旧消费者/生产者仍可与之共存（新阶段不产生新格式/多尝试）；配置监控/告警；运行回归测试。
4. **旧节点退出与 V34**：确认所有旧代码实例（含旧消费者/生产者）已下线或不可再写；确认无 `attempt_no>1`/`POSTING_VOUCHER` 数据（或已完成转换）；执行 V34 测试库+生产；验证索引/旧唯一键移除、查询正常；打开 `attempt-append.enabled=true`；验证受控追加/重试/取消/补偿查询。
5. **Phase 2 部署与灰度**：部署支持 `POSTING_VOUCHER` 消费与补偿 Job 的代码（消费端双兼容）；`voucher-message.enabled` 先按租户/业务线/白名单灰度开启生产；观察消息消费/余额/明细/告警；验证旧 `POSTING_ENTRY` 仍可消费；逐步扩大流量至全量；开启 `PostingCompensationJob` 先 `dryRun=true` 观察报告，审核后开启正式处理（先小批量）。
6. **Phase 3 存量修复**：部署 `PostingRepairService`/Job（默认 dryRun/关闭正式写入）；输出全量报告；财务/业务审批；分批正式修复（可暂停/限速）；核对不变量与审计；恢复改造后的挂起巡检调度并观察。
7. **Phase 4 清理**：确认旧生产者/旧消息清零、旧接口无调用后，下线旧兼容路径/接口/旧 Job 模式；更新监控阈值、运维手册、告警演练；性能回归；关闭临时开关或保留必要配置。

### 9.2 新旧版本兼容矩阵

| 时期 | 生产者/代码 | 消费者/代码 | 数据库 | 允许的新行为 | 注意 |
|---|---|---|---|---|---|
| V33 后 Phase1A 前/中 | 旧/新混跑（新代码开关全关） | 旧/新混跑（新支持旧 payload） | V33：旧 `uk_business_key` 保留、默认 consume_status=9 | 仅旧 `POSTING_ENTRY` 单尝试写入/发送；不允许多 attempt/新格式 | 新代码写新消息显式 consume_status=0，旧代码写默认 9；新消费者可条件更新 9→确认/失败/取消；旧 `markSent` 按 businessKey 仅影响单行（当前唯一约束下安全） |
| V34 后 Phase1B（新代码全量） | 新代码（旧已退出） | 新代码（旧已退出） | V34：`uk_biz_business_attempt` + `idx_business_key`；旧唯一键删 | 允许同业务键追加新尝试（受控）；仍只会发旧 `POSTING_ENTRY` 单条/凭证（新消息开关关） | 旧代码不得回滚重用；若旧节点仍存活必须禁止 V34/新尝试 |
| Phase2 灰度/全量 | 新代码开 `POSTING_VOUCHER`（灰度） | 新代码双兼容（已全量升级，支持两 tag） | V34 | 新凭证发 `POSTING_VOUCHER`；存量/在途旧 `POSTING_ENTRY` 仍可消费 | 旧消费者绝不可消费新格式：必须全量升级消费者后再开新生产；灰度按租户/业务线/开关；消费组/topic tag 订阅验证 |
| Phase3/4 | 新代码/修复 Job | 新代码 | 保持 V34 | 受控 Repair/补偿；旧接口清理 | 旧消息积压清零前保留旧兼容消费；历史数据保留审计 |

### 9.3 回滚方案

**代码/应用回滚**：
1. 任何回滚前先关闭新生产/新行为开关：`voucher-message.enabled=false`、`attempt-append.enabled=false`、暂停 `PostingCompensationJob`（含 dryRun 如不需要）、暂停 `PostingRepairService` 正式执行；保留修复审批/暂停状态。
2. **消费者回滚限制**：只要环境中存在 `POSTING_VOUCHER` 在途/积压或 `attempt_no>1` 的记录，**不得回滚到旧消费者代码**（旧消费者无法解析新 payload，旧 `markSent` 按 businessKey 会污染多尝试、旧 `executeRollbackOnAsyncFailure`/写成功回执语义危险）；应保留新消费者双兼容并回滚非消费者写路径/修复开关；等待在途消息消费完/停止新生产后，再评估是否回退消息模型。
3. `attempt-append.enabled=false` 后手工重试/补偿追加新尝试接口返回明确中文提示（暂时不可用），由运维按应急流程/等待评审完成；不要用旧 reset/replay 重新开启直改状态路径。
4. `voucher-message.enabled=false` 后新凭证回退生成旧 `POSTING_ENTRY` 逐分录消息；新消费者双兼容可继续消费；旧 `POSTING_ENTRY` 处理需修好幂等/锁/回执安全（Phase1A 已上线）才可回退到此模式。
5. 回滚到 Phase1A 之前旧版本仅限未执行 V34 且开关全关、无多尝试/新格式数据的情形；旧版本必须被恢复为至少具备 Phase1A 安全修复的构建（建议发布分支保留 hotfix，不直接回到原始版本）。旧 `LocalMessageOpsController.reset/replay` 回滚需确认无外部调用与审计。

**数据库回滚**：
- V33 新增列/索引原则上不回滚（旧代码兼容忽略新增列），避免删列丢历史；如必须删除需先停止新代码/消费端并明确数据处置审批（不建议）。
- V34 删除旧 `uk_business_key`/新建组合唯一：不要轻率回滚到旧索引；如必须回退索引，必须在无多尝试数据/无新格式且旧版本不写入前执行；即使索引回退，新列保留；回滚脚本需 DBA 审核与备份。
- 修复/补偿写入的尝试记录、状态、账务反向/补齐记录不自动撤销；后续修正通过新的受控冲回/修复并审计，禁止手工删除；`PostingRepairService` 记录批次/审计表/日志供追溯。

**止损与降级**：
- 遇到消费异常/告警，可关闭 `voucher-message` 新生产、暂停补偿/修复 Job、保留投递 Job 对 PENDING 的重试；消息仍可靠保留在 `t_local_message` 中待恢复；禁止直接 UPDATE 业务/消息状态、删除消息/明细、SQL 计算/改余额。

---

## 10. 待确认事项清单（开工/阶段门禁）

| 编号 | 待确认项 | 影响阶段 | 需确认方 | 未确认时默认行为 |
|---|---|---|---|---|
| Q1 | 余额不足是采用方案 A（沿用 FAILED + 消息消费状态/2001 错误码，补足后自动补偿）还是方案 B（新增 WAIT_FUNDS 状态）；跨会计日/日切归档是否允许自动补偿 | Phase 1A 展示/Phase2 自动补偿 | 产品/财务 | 仅按方案 A 记录消费失败/告警；不自动跨日补偿；不新增枚举 |
| Q2 | 混合实时+异步凭证异步失败时：等待补记/修订冲回/其他；是否允许临时部分过账窗口；冲回后原 trace/凭证终态与重新发起方式 | Phase 1A 消费失败处理/Phase2 | 财务/产品 | 不自动冲账/不自动补偿；登记异常告警人工处理 |
| Q3 | 存量部分过账（样本一/二/全量）修复口径：补齐缺失分录并重开状态 vs 冲回后新 trace 重做；辅助核算被删是否需要恢复；FAILED→SUCCESS 是否允许及审计展示 | Phase 3 | 财务/产品/运维 | 只读盘点/dryRun；不修改数据 |
| Q4 | 补偿策略参数：最大补偿次数（原方案建议10次）、退避间隔、等待时长/跨日阈值、人工接管 SLA、单批限流/分片 | Phase 2/3 | 产品/财务/运维 | 可配置保守默认（如 10 次/24h/跨日转告警），不自动无限重试 |
| Q5 | 技术回滚反向凭证会计口径：凭证状态、是否用 REV/原凭证号关联、`orig_voucher_no` 与业务红冲区分、辅助核算处理、是否允许技术回滚 vs 仅红冲+新 trace | Phase 1A 回滚实现 | 财务/产品 | 保持安全阻断/告警，不生成不一致反向凭证；按未确认不自动执行复杂冲回 |
| Q6 | 同 traceNo 重开发起接口规则：是否仅要求业务换新 traceNo；是否新增“失败重开发起新 trace”接口；`retryJournal` 允许条件与 UI 文案 | Phase 1A/2 | 产品/接口方 | 维持同 trace 幂等返回旧结果；retry 仅允许安全前提或返回受控原因 |
| Q7 | 生产 MySQL 版本/`sql_mode`、迁移执行方式（Flyway 禁用下谁执行/版本记录）、在线 DDL 方案/窗口/复制延迟、备份回滚演练 | Phase 0/1A/1B | DBA/运维 | 不在生产执行 DDL；测试库验证后再排期 |
| Q8 | RocketMQ 实际重试配置/死信策略/消费组与广播、各 Job 实际启用状态与调度频率、灰度/开关发布能力、旧节点数量 | Phase 0/2 | 运维 | 不假设自动执行/重试次数；Phase0 确认后再操作调度 |
| Q9 | `LocalMessageOpsController.replay/reset` 外部脚本/旧前端调用情况与非仓库本地消息生产者；`t_local_message` 无 tenant_id 多租户隔离要求 | Phase 1A/1B/4 | 运维/研发/架构 | 保留接口兼容但禁止直接改表重放；不删除旧接口直至确认无调用；多租户按现状不扩展，需求确认后另评估 |
| Q10 | 监控告警平台接入与指标命名/阈值/通知渠道；验收性能基线环境 | Phase 4 | 运维 | 新增指标按现有 Micrometer 风格实现未接平台前先日志/指标暴露 |

---

## 11. 涉及文件总览（V2）

### 11.1 新增

- `accounting-core/src/main/resources/db/migration/V33__local_message_attempt_columns.sql`
- `accounting-core/src/main/resources/db/migration/V34__local_message_attempt_unique.sql`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/VoucherPostingPayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/PostingCompensationJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingRepairService.java`（或等价领域服务/Job，按现有分层）
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/LocalMessageAttemptService.java`（或合并入 `LocalMessageService`，保持职责清晰）
- 新增真实数据库集成/并发测试与 V33/V34 迁移测试（Testcontainers 或测试库配置，按项目测试依赖条件落地）
- 运维/DDL Runbook 与存量盘点 dryRun 工具说明（放任务允许的评审/运维文档位置，不修改只读 docs 资源）

### 11.2 修改

- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/RollbackDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/ReversalDomainService.java`（仅回归/必要时统一关联口径/复用编号工具）
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/BufferPostingEngineDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/BufferPostingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingMonitorDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/JournalingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/LocalMessageApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/LocalMessageService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessageConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/AbstractMqConsumer.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/PostingMessagePayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageRetryJob.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/LocalMessageDeadLetterJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/HangingJournalCompensationJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/interfaces/LocalMessageOpsController.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/persistence/entity/LocalMessagePO.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/persistence/repository/BufferPostingDetailRepository.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/persistence/mapper/AccountingVoucherMapper.java`（`selectByStatusAndDateRange` posting_type 条件修复）
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/monitor/AccountingMetrics.java`
- `accounting-core/src/main/resources/alert-rules.yml`
- `accounting-api/src/main/java/com/kltb/accounting/api/response/LocalMessageResponse.java`
- `accounting-api/src/main/java/com/kltb/accounting/api/request/LocalMessagePageQueryRequest.java`（如支持筛选 consume_status/biz_type）
- `accounting-ui/src/views/business/journal/index.vue` 及必要 API/类型文件（本地消息展示/操作）

### 11.3 测试文件

- 修改：`PostingApplicationServiceTest`、`AsyncPostingDomainServiceTest`、`PostingMessageConsumerTest`、`AbstractMqConsumerTest`、`RollbackDomainServiceTest`、`ReversalDomainServiceTest`、`LocalMessageRetryJobTest`、`LocalMessageDeadLetterJobHandlerTest`、`HangingJournalCompensationJobHandlerTest`、`JournalingApplicationServiceTest`、`BufferPostingEngineDomainServiceTest`、`BufferPostingApplicationService` 对应测试（如无则新增）
- 新增：`LocalMessageServiceTest`、`LocalMessageAttemptServiceTest`、`PostingCompensationJobHandlerTest`、`PostingRepairServiceTest`、真实 MySQL 集成/并发测试（幂等/余额不足/回滚/迟到/迁移/旧兼容）
