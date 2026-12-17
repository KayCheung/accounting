# 记账异步过账幂等与本地消息补偿——实施计划（V3）

> 文档性质：基于 V2 实施计划、评审结果与本轮**代码核实结论**整理的实施规范，替代 `POSTING_IDEMPOTENCY_IMPLEMENTATION_PLAN_V2.md` 作为后续开发依据。  
> 输入来源：`POSTING_IDEMPOTENCY_CODE_REVIEW.md`、`POSTING_IDEMPOTENCY_DESIGN_REVIEW.md`、`POSTING_IDEMPOTENCY_IMPLEMENTATION_PLAN_V2.md`、`评审结果.md`，以及本轮对照代码仓库的实际核实结果。  
> 当前阶段：方案定稿阶段；本文的代码和数据库变更均未实施，需按阶段确认后执行。  
> 强制规范：不修改 `docs/` 下其他只读资源；不使用 `@Transactional`，统一 `TransactionTemplate`；金额使用 `BigDecimal`（String 构造/`compareTo` 比较）；禁止负数运算与 SQL 计算余额；中文注释、中文异常提示。  
> 阅读约定（V3 新增，全文必须按标记理解）：

| 标记 | 含义 | 对 Coding Agent 的要求 |
|---|---|---|
| 【现状已核实（正确）】 | 当前代码已实现且经代码核对正确 | **保留，不得当作缺陷重构** |
| 【现状缺陷（代码核实）】 | 当前代码实际存在、已定位文件/方法的问题 | 必须修复，并补真实 MySQL 测试 |
| 【待实现要求】 | 尚未实现的新模型/新流程设计约束 | 按对应 Phase 实现，不得提前当作现状问题描述 |
| 【设计约束】 | 必须长期遵守的不变量/边界 | 实现与测试均需保证 |
| 【待确认】 | 需财务/产品/DBA/运维确认的业务或发布口径 | 未确认前保持安全默认（不自动补偿/不自动冲账/告警人工） |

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

**非目标**：
- 不重构账户/科目/规则模型、绝对值余额计算逻辑、手工凭证主流程；
- 不重写缓冲记账引擎；保持缓冲表/独立锁/独立事务/独立补偿机制，仅修复经代码核实的独立缺陷及状态联动；
- 不将实时分录强行并入异步消息（除非财务/产品确认后单独立项）；
- 不直接开放“同 traceNo 任意重新记账”；不改变业务状态枚举（WAIT_FUNDS 待确认，不在 Phase 1 引入）；
- 不直接执行生产数据库迁移或修改生产数据。

### 1.3 实施原则

1. **资金安全优先、最小必要改造**：复用既有 trace 唯一键、账户排序行锁、凭证锁、乐观锁、明细唯一键、红冲流程；不新增无必要组件。
2. **严格区分现状与设计约束**：只有标记【现状缺陷（代码核实）】的才需要改现有实现；标记【现状已核实（正确）】的不得重构；【待实现要求】按 Phase 落地。禁止把评审中的未来设计约束描述成现状缺陷。
3. **高/低风险分离**：

| 风险级别 | 工作项 | 要求 |
|---|---|---|
| 高风险（资金/一致性直接相关） | 消费/过账凭证锁与锁内重读；重试过滤 POSTED；回滚错误单边自动冲账去除、尝试取消与迟到拦截；消费权威数据与唯一键语义；余额不足分类与回执契约；挂起 Job 强退去除；V33/V34 迁移与旧版本隔离 | 必须真实 MySQL 集成/并发测试、代码评审、灰度、开关可控、可观测 |
| 中风险 | 凭证级 `POSTING_VOUCHER` 消息切换与消费补偿 Job、追加尝试、运维接口改受控服务、监控告警、缓冲并发保护修复 | 先兼容旧消息/双跑，再灰度/按租户/业务线开关，可 dryRun |
| 一般优化 | 同步重试改异步/缩短阻塞、死信 Job 合并/告警清理、前端展示、旧接口清理、索引收尾、性能优化 | 可排期执行，不得削弱高风险项验收 |

4. **先兼容后切换、先加列后切索引**：数据库采用 V33/V34 两阶段，杜绝旧节点/旧消费者与新多尝试/新消息格式混跑污染。
5. **不信任消息体，数据库为权威**：消息仅传递凭证/分录定位与校验信息，金额/方向/账户/科目/会计日期/摘要等全部从数据库凭证与分录读取。
6. **不把技术建议当业务决策**：余额不足语义、混合过账处理口径、跨会计日补偿、独立 WAIT_FUNDS 状态、技术回滚凭证会计口径等由产品/财务确认，未确认项保持安全默认（不自动补偿/不自动冲账/告警人工）。
7. **不同生命周期分离**：记账执行、消息投递重试、业务消费补偿是三个独立生命周期，同步请求只负责发起记账并返回当前处理结果，后续恢复交给异步任务（见 2.1.5、5.1）。

### 1.4 代码核实基线（V3 新增）

> 本节是 V3 与 V2/评审稿的关键差异来源。以下均已对照当前仓库代码核实；后续章节按本基线修正。

| 主题 | 当前代码核实事实 | V3 判定与要求 |
|---|---|---|
| 实时过账锁与多分录同账户 | `PostingDomainService.executeRealTimePosting` 先按 `account_no` 去重、调用 `selectForUpdateBatch`，随后按序对每个账户锁子账户，预校验所有账户，再**逐条分录循环**计算余额、更新同一账户对象、逐条写明细、逐条更新分录。`t_account_detail` 唯一键为 `(voucher_no, entry_id)`。账户实体有 `@Version`。 | 【现状已核实（正确）】保留“锁集去重、分录逐条滚动”，禁止按账户合并金额。**【需修正】** `AccountMapper.xml` 的 `selectForUpdateBatch` 把 `FOR UPDATE` 写在派生表外侧，内层只有 `ORDER BY`，不能当作已经锁住 `t_account`。Phase 1A 必须改成对基表 `ORDER BY account_no ASC FOR UPDATE`。新消费路径复用修正后的语句，不得复用派生表写法（详见 2.1.2、3.6）。 |
| 锁外读取/锁内未重读 | `PostingApplicationService.doExecutePosting` 在获取凭证锁之前读取凭证与全部分录，锁内事务沿用锁外对象；`AsyncPostingDomainService.consumeAsyncPostingMessage` 在账户锁前检查分录 `POSTED`，锁后不刷新；`PostingMessageConsumer` 无凭证锁。 | 【现状缺陷（代码核实）】需补：消费端凭证锁、锁内（事务内）重新读取凭证/分录/尝试、锁内条件更新。 |
| 同步重试与锁租约 | `executePosting` 每次重试重新进入 `doExecutePosting`，重新读凭证/分录并重新获取锁；锁在 `DistributedLockTemplate.finally` 释放后才 sleep，**不存在持锁 sleep**。真实问题：`RETRY_DELAYS={10s,30s,60s}` 共 100 秒阻塞请求线程；凭证锁固定 lease=60 秒且无 watchdog；单次 attempt 读取在锁外。 | 【现状缺陷（代码核实）】修正 V2/评审表述：不是“持锁 sleep”，而是阻塞 100s + 固定租约无续期 + 锁外读取。按 2.1.5/5.1 拆分生命周期并锁内重读。 |
| 消费确认与本地消息 | `PostingMessageConsumer` 已用 `TransactionTemplate` 包裹消费，`consumeAsyncPostingMessage` 内调用 `localMessageService.markSent(entryId)` 也在同一事务内。但 `markSent` 更新的是投递状态 `status=SENT`，且条件为 `message_id=? OR business_key=?`；当前无 `consume_status`。 | 【现状缺陷（代码核实）】同事务存在，但语义错误（投递状态冒充消费确认）且按 `business_key` 可批量命中多个 attempt。新模型须同事务条件确认 `consume_status=CONFIRMED`，绑定 `message_id` 与有效 attempt（详见 2.1.4、3.2）。 |
| 技术回滚编号 | `RollbackDomainService` 使用固定 `"REV"+voucherNo` 与 `"REV_ENTRY"+seq`；而 `t_accounting_voucher.uk_voucher_no`、`t_accounting_voucher_entry.uk_entry_id` 均为全局唯一键。`ReversalDomainService` 已用 `BusinessNoGenerator` 生成 `REV_ENTRY` 前缀唯一 entryId，可作参照。 | 【现状缺陷（代码核实）】任何保留的反向凭证/分录生成路径必须改用全局唯一生成器；完整技术回滚重构范围按 2.1.6 分阶段，不阻塞 Phase 1A。 |
| 本地消息表结构 | `V7__infra.sql` 中 `t_local_message` 有 `uk_business_key(business_key)`、无 `tenant_id`；当前唯一写入点 `business_key=entryId`（`entry_id` 全局唯一），计划中的 `POSTING_VOUCHER` 用 `voucherNo`（`voucher_no` 全局唯一）。 | V34 组合唯一键改造为【待实现要求】；`tenant_id` 缺失属于隔离/查询/审计维度缺口，**不是跨租户重复键风险**（删除评审中该项风险判断）。 |
| 缓冲记账引擎 | 当前已有 `executeEodPosting` 独立 mode=3 入口并做 Running Balance 校验（V2/评审中“EOD 分支错误”按当前代码已过时，删除该缺陷判断）。真实问题：`BufferPostingDetailRepository.updateToSuccess/updateToFailed/updateToProcessing/resetForRetry` 用新建 PO 调 `updateById`，未带 `version`、无状态条件，乐观锁实际不生效；按账户批量过账时 `accountRepository.selectByAccountNo` 未加 `FOR UPDATE`，仅依赖 Redis 账户锁；单笔过账状态检查在锁外。 | 删除“EOD 分支错误”作为现状缺陷；保留【现状缺陷（代码核实）】缓冲明细并发保护不足、批量过账账户缺数据库行锁，作为独立验收项。 |
| 新消息模型能力 | 当前代码不存在 `consume_status`、`attempt_no`、`biz_type`、`parent_message_id`、`VoucherPostingPayload`、`PostingCompensationJobHandler`、`PostingRepairService`。 | 【待实现要求】V2 相关设计约束保留，但必须标记为未实现，不得写成现状缺陷。 |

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
- **重新发起**：同一 trace 幂等返回；失败业务重新发起需新 traceNo/新流水（是否提供“失败重开”由产品确认）；`retryJournal` 仅允许满足安全前提的失败流水（无部分过账/无反向凭证/无明细异常）并需改造其复用旧凭证逻辑。
- **异步消息模式不变量（V3 强化）**：
  - 同一凭证在任一时刻只能采用一种有效的异步过账消息模式（`POSTING_ENTRY` 或 `POSTING_VOUCHER`，不得并存有效模式消息）；
  - 模式切换必须在凭证锁内完成，并检查旧模式是否存在未完成的有效消息/尝试；
  - `voucher-message.enabled` 开关只能控制**新凭证**的生产策略，不能改变已经生成的凭证/消息应如何消费；不得简单切开关改变存量凭证的消息模式。

#### 2.1.2 过账执行（`PostingApplicationService` / `PostingDomainService` / `AsyncPostingDomainService` / `BufferPostingEngineDomainService`）

- **实时过账**：【现状已核实（正确）】保留 `doExecutePosting` 内事务、账户 `selectForUpdateBatch` 按 `account_no` 升序批量加锁、子账户逐账户按序加锁、逐条分录滚动余额与写明细、同事务提交。**不要重构成按账户聚合计算**。需补充【现状缺陷/待实现要求】：
  - 凭证锁内事务重读凭证与分录（当前读取在锁外）；
  - 只处理允许状态的分录（跳过已 POSTED；实时/异步均校验明细存在性异常）；
  - 分录条件更新（或版本条件）POSTED，受影响 0 行按重读结果处理；
  - 权威 DB 字段计算，校验明细唯一冲突/异常；
  - 受影响行数/乐观锁冲突正确归类，不误判业务失败；
  - 同凭证多条实时分录命中同一账户时，保持逐条顺序、不得合并（见下方 P0-3 规范）。

- **异步过账（新凭证级 `POSTING_VOUCHER`）**【待实现要求】：`consumeVoucherPostingMessage` 在凭证锁 + 单 `TransactionTemplate` 内加载凭证及全部非缓冲异步分录；按 DB 分录重算；锁定凭证涉及的全部账户（按 `account_no` 升序批量）；跳过已 POSTED 并校验明细；阻止未 POSTED 已有明细；写入明细/更新余额/条件更新分录；联动凭证/事务/流水终态；**同事务**条件更新该消息尝试消费状态 `CONFIRMED`（见 2.1.4）。

- **P0-3 账户锁定与分录处理规范（V3 定稿，必须原样遵守）**：

> **账户锁定与分录处理必须分离。**
>
> 过账前先加载本次凭证全部有效分录，从分录中提取涉及的 `account_no`，去重并按升序排列，批量锁定账户记录。
>
> 账户集合去重仅用于确定数据库锁定目标，不代表分录去重，也不代表账户维度的金额聚合。
>
> 账户锁定完成后，仍须按照稳定的分录顺序（例如 `row_num`，必要时结合 `entry_id`）逐条处理分录。每条分录独立计算借贷方向和金额，基于该账户当前余额计算 `pre_balance`、`post_balance`，逐条更新账户余额、写入账户明细并更新分录状态。
>
> 同一账户存在多条分录时，后续分录必须使用前一条分录处理后的余额继续计算。禁止先按账户汇总净额再统一计算余额，禁止合并分录或账户明细。
>
> 对新增的 `POSTING_VOUCHER` 消费模式，应复用**修正后**的账户预锁定：对 `t_account` 基表按 `account_no` 升序 `SELECT ... FOR UPDATE`，锁范围覆盖本次事务实际变更的全部账户。不得复用“派生表外侧 `FOR UPDATE`”的旧 SQL。Java 侧仍保持锁集去重、分录逐条滚动，不改成按账户汇总。

  **明确禁止项**：
  1. 禁止把“锁目标 `account_no` 去重”实现为“分录去重/按账户合并分录”；
  2. 禁止按账户净额汇总金额后只计算一次余额；
  3. 禁止合并同一凭证同一账户的多条分录或只写一条账户明细；
  4. 禁止将现有实时过账（`PostingDomainService`）已正确实现的逐条滚动逻辑当作缺陷改造。

  **补充要求**：
  - 锁定必须在任何余额计算、余额更新之前完成；只能对本次事务实际变更涉及的全部账户完成预锁后再开始更新；
  - 同一账户多条分录的明细必须逐条写入，唯一键以 `(voucher_no, entry_id)` 区分；
  - 建议在真实 MySQL 并发测试中覆盖“同一凭证多分录命中同一账户（金额/摘要不同）”及“第二账户余额不足整体回滚”场景。

- **异步过账（存量分录级兼容）**【待实现要求】：`consumeAsyncPostingMessage` 保留处理 `POSTING_ENTRY`，但补齐同样的凭证锁/状态校验/锁内重读/DB 权威字段/明细检查/尝试校验；消费成功后不再调用 `markSent(entryId)`，改按上下文本地 `messageId` 确认；迟到消息/已取消尝试不得确认或入账。

- **缓冲过账**：【现状已核实（正确）的部分保留】保持 `BufferPostingEngineDomainService` 独立事务/账户锁/乐观锁升级/失败重试上限与 `executeEodPosting` 独立入口。修复【现状缺陷（代码核实）】：
  - `updateToSuccess/updateToFailed/updateToProcessing/resetForRetry` 增加版本条件或状态条件（不得用无 version 的新建 PO 调 `updateById` 冒充乐观锁）；
  - 批量过账账户读取需数据库行锁（`FOR UPDATE`/排序预锁）或等效可靠并发保护，不能仅依赖 Redis 租约；
  - 单笔过账状态检查需在锁内/事务内二次确认；
  - 凭证状态联动避免异步消息消费完成错误覆盖缓冲状态（详见 2.1.6 与 5.1 P1A-10）。

#### 2.1.3 消息投递（`LocalMessageService` / `RocketMqProducerTemplate` / `LocalMessageRetryJob` / `LocalMessageDeadLetterJobHandler`）

- **Outbox 记录**：`t_local_message` 一条记录对应一次尝试（`biz_type`、`business_key`、`attempt_no`、`parent_message_id`、投递 `status`、消费 `consume_status`、错误信息、时间等）。
- **MQ 发送**：发送事务提交后执行；发送成功只更新投递状态 `SENT` + `send_time`（仅按 `message_id` 且条件满足 PENDING；不碰 `consume_status`）；发送失败/返回 null 保持 PENDING 按退避由 Job 重试或达到上限 FAILED 告警。
- **`markSent` 修正**【现状缺陷（代码核实）】：当前按 `message_id OR business_key` 匹配且无 attempt 区分，多 attempt 会污染历史。改为仅按 `message_id`、仅 `PENDING → SENT` 条件更新；禁止被消费确认复用。
- **投递重试**：`LocalMessageRetryJob` 默认只处理 `status=PENDING AND consume_status IN (PENDING(0), UNKNOWN(9)) AND next_retry_time<=now`，复用 `claimForSend` CAS；退避 10/30/60/120/300s；超限 FAILED 告警；不修改 `consume_status`；`retryFailed/mode=all` 不再直接重发原行，改走受控追加/重发服务或停用。
- **慢投递/失败重发/手工重发**：统一走受控 `LocalMessageAttemptService` 的追加新尝试/慢投递服务；修复 `claimForDeadLetter` 条件；单一 job 归属避免与 RetryJob/手工重放重复；不处理业务余额不足补偿。
- **消息尝试历史**：不删除/不覆盖历史尝试；原 SENT 投递记录保留；取消/失效体现在消费状态或终态，不重置为 PENDING 重放原记录。

#### 2.1.4 消息消费（`AbstractMqConsumer` / `PostingMessageConsumer` / `PostingMessagePayload` / `VoucherPostingPayload`）

- **消费幂等**：
  - broker 层：保留 `t_message_receipt` 按 RocketMQ `msgId + consumerGroup` 去重（只防同一 broker 消息重复回调）；
  - 业务层：凭证锁 + 事务内重读状态 + 条件更新 + 明细唯一约束/明细存在性检查；尝试层校验本地尝试有效性。
- **凭证状态校验**：`REVERSED`/存在有效反向凭证、已作废/非有效补偿尝试、`FAILED` 非法重入等拒绝；`POSTED` 幂等确认；`POSTING`/`FAILED` 仅在允许的尝试场景按规则处理。
- **分录状态校验**：四象限分类（见 7.2）；已 POSTED 幂等并校验明细；异常态告警不自动记账。
- **账户余额检查**：依然由 `AccountBalanceCalculator` 绝对值法则计算，不足抛 `AccountException(ResultCode.INSUFFICIENT_BALANCE)`（结果码 `"2001"`）；消费事务回滚，不在事务内吞异常。
- **账户明细写入**：主/子账户明细与余额在同一事务；唯一约束冲突回滚后新事务重读分类，不简单当成功/失败；唯一键冲突不得简单视为幂等成功。
- **消费确认（P0-1 定稿要求）**【待实现要求】：
  1. 账务变更与消费确认必须处于**同一个数据库事务**：在消费业务事务提交前，按 `message_id + attempt_no`（结合 `biz_type/business_key`）条件更新本尝试 `consume_status=CONFIRMED`、`consume_time=now`；不得先提交账务事务再另起事务确认。
  2. 消费确认必须校验当前 attempt 未被取消、仍有效；条件更新失败必须区分“已确认 / 已取消 / 状态异常”，按重读结果处理。
  3. 不得仅凭分录已 `POSTED` 就无条件确认任意迟到消息：尤其是旧 attempt 已被取消时，即使该分录后来被其他 attempt 过账，也不得把旧 attempt 改为 `CONFIRMED`（旧 attempt 保持 `CANCELLED`）。
  4. 当前代码的同事务包裹已存在，但 `markSent(entryId)` 更新投递状态且按 `business_key` 命中多个 attempt，必须替换为上述按 `messageId + attempt` 的条件确认。
- **UNKNOWN 语义（P0-2 定稿要求）**【待实现要求】：
  - `consume_status=UNKNOWN(9)` 不能仅凭分录 `POSTED` 自动认定为原消息消费成功；
  - 必须区分“账务结果已经成立”与“原消息尝试是否确实执行成功”，后者需要独立核对依据（尝试关联、凭证状态、明细、反向凭证、是否有其他有效尝试等）与审计记录；
  - 允许核对程序/受控修复在满足核对依据后条件迁移状态并留下审计，但不得作为自动补偿扫描的可恢复失败依据，未核对前不自动追加尝试。
- **消费结果回执**：由 `PostingMessageConsumer` 显式返回给 `AbstractMqConsumer`（见 6.3 结果契约），回执状态不与业务失败混淆。

#### 2.1.5 失败补偿与重试生命周期（`PostingCompensationJobHandler` / `LocalMessageAttemptService` / `PostingRepairService`）

- **生命周期分离（P1-7 修正）**【待实现要求】：
  - 将“记账执行”“消息投递重试”“业务消费补偿”定义为三个独立生命周期；
  - 同步请求只负责发起记账并返回当前处理结果，后续恢复交给异步任务；
  - 禁止任何“持锁 sleep 再继续”模式；当前代码不存在持锁 sleep，但需解决：请求线程最长阻塞 100 秒、凭证锁固定 60 秒无 watchdog、凭证/分录在锁外读取；
  - 若暂时保留同步重试，每次执行前必须重新获得锁并重新读取数据库状态（当前每次重试确实重新进入 `doExecutePosting` 重新加锁重读，但读取发生在锁外，必须移到锁内/事务内；不得依赖第一次读取对象继续执行）。
- **余额不足处理**：消费尝试记录 `consume_status=FAILED`、`consume_error_code="2001"`、`consume_error_message`、`next_compensate_time` 退避；在“凭证级纯异步单事务、无部分过账、无反向凭证、无明细异常”前提下允许补偿 Job 追加新尝试；混合/存量部分过账不自动走此路径。
- **系统异常重试**：可重试异常按 broker/退避重试；重试上限后记录/告警，不盲目冲账；通过补偿 Job 核对/追加或人工处理。
- **消费失败/未知补偿**：`PostingCompensationJobHandler` 扫描条件必须按 3.5 分离，至少包括：
  1. `consume_status=FAILED` 且错误码可恢复、`next_compensate_time<=now` 的尝试；
  2. `status=SENT` 且 `consume_status IN (PENDING,UNKNOWN)` 超过超时阈值的尝试（核对业务状态：已一致则按 2.1.4 UNKNOWN 规则条件修复并审计；未过账/尝试失效则按策略追加/告警）；
  3. 凭证状态 `POSTING/FAILED`、存在未过账非缓冲分录的异常巡检（仅作为异常上报/受控补偿，不自动处理部分过账/反向凭证/明细异常）。
  - 特别地，`status=FAILED`（投递终止）+ `consume_status=PENDING` 不得被补偿 Job 当作业务消费失败处理；
  - 投递重试、消费补偿、消息取消的扫描条件分别定义（见 3.5）。
- **部分过账修复**：仅专用 `PostingRepairService`（Phase 3）在财务确认口径、dryRun 报告审核后执行；锁内事务；不混入日常自动补偿。
- **超时人工接管**：次数上限、等待时长/跨日阈值可配置；超限告警转人工；支持 dryRun/limit/traceNo/时间窗口/分片；不自动重试异常态。
- **精确校验**：POSTED 明细缺失只告警不自动补明细；未 POSTED 已有明细告警不重复记账；已回滚/反向凭证拒绝重发；余额不足账户跳过并退避。

#### 2.1.6 回滚和红冲（`RollbackDomainService` / `ReversalDomainService` / `JournalingApplicationService`）

**实施边界（V3 按评审 P0-5 与代码核实收敛）**：

| 工作项 | 建议阶段 | 要求 |
|---|---|---|
| 消费端停止错误单边自动回滚（余额不足/不可重试/重试超限不再自动调用 `executeRollbackForAsyncFailure`） | Phase 1A 必须 | 改为分类结果/告警/人工，不盲目冲账 |
| 取消未消费消息及迟到消息拦截 | Phase 1A 必须 | 覆盖 PENDING 与 SENT 未确认尝试，取消后迟到消息不产生任何账务/状态变更 |
| 无部分过账的失败处理 | Phase 1A 必须 | 更新凭证/事务/流水 FAILED 或按确认口径记录；取消尝试；不生成反向凭证 |
| 保留路径的编号唯一性最小修复 | Phase 1A 必须 | 任何仍保留的反向凭证不得继续使用固定 `REV+voucherNo`、`REV_ENTRY+seq`，也不得复制原凭证的 `trace_no + trace_seq`（`t_accounting_voucher.uk_trace_no`）。凭证号用 `generateVoucherNo("REV")`，分录号用短前缀 `generateEntryId("RVE")`（`REV_ENTRY`+毫秒时间戳约 30 字符，贴着 `entry_id VARCHAR(32)` 上限，不采用），跟踪号用 `generateTraceNo("RVT")` 且 `trace_seq=1`。插入前校验长度：凭证号/分录号 ≤32，跟踪号 ≤64，超长直接失败，不截断。先停止消费端和挂起任务自动调用，再让这条路径能够插入 |
| 混合/部分过账且已存在 POSTED 分录 | Phase 1A | 不自动冲账/不自动补齐，进入异常清单告警人工 |
| 完整技术回滚能力（反向凭证/完整分录/辅助/主子明细/余额冲回/重复幂等/关联字段口径） | 财务确认后实施，不阻塞 Phase 1A | 复用 `ReversalDomainService` 已有反向凭证生成与账户变更能力，仅区分来源类型、原凭证关联和业务状态；不得直接修改已 POSTED 原分录状态；技术回滚与业务红冲会计语义差异须财务确认，不能擅自共用业务接口 |
| 历史部分过账修复 | Phase 3 | RepairService + 财务审批 + dryRun |

说明：
- 技术回滚与业务红冲长期避免维护两套账务处理逻辑：优先评估复用 `ReversalDomainService` 的反向凭证/分录/辅助/明细/余额能力；但两者是否共用业务接口必须由财务确认。
- 不允许技术回滚直接修改已经 `POSTED` 的原分录状态。
- 重复回滚幂等（检查已有冲回/状态/反向凭证关联）；不删除历史消息/回执/账务记录；不删除辅助核算是可逆需财务确认（现有回滚会删除辅助核算，需评估是否保留/恢复）。

**已过账红冲**：保留 `ReversalDomainService`：凭证锁、新 REV 凭证号/traceNo/traceSeq=1/唯一 entryId、完整分录/辅助/明细、原凭证 REVERSED、重复红冲校验；确认与业务失败技术回滚的查询/展示口径互不混淆（`orig_voucher_no` 或类型标记口径见待确认）。

**迟到消息拦截**：消费端在事务内校验凭证状态、反向凭证存在性、尝试 `consume_status` 有效且未取消/非过期；已回滚凭证或已取消尝试拒绝；不产生余额/明细/状态变更。

**重新发起**：同 `traceNo` 继续幂等返回；新业务使用新 traceNo；专用“失败重开”是否提供待确认；禁止静默复用旧 trace 记录。

#### 2.1.7 锁顺序与数据库并发保护（V3 新增汇总，详见 3.6）

- 统一锁顺序：入口 trace 幂等锁（Redis，若已有）→ 凭证互斥锁（Redis）→ 数据库事务内凭证行锁/条件抢占 → 账户行锁（`account_no` 升序）→ 子账户行锁（按 `account_no` 升序）→ 分录/尝试/业务行；各过账路径（实时、异步消费、回滚、红冲、缓冲联动）需对齐该顺序，并通过真实 MySQL 并发测试验证无死锁。
- Redis 锁仅是并发控制辅助，不得作为资金一致性唯一保障；必须有数据库条件更新/版本校验/唯一约束/行锁兜底。
- 凭证状态更新必须带状态或版本条件；Redis 锁租约超时/丢失后不得继续提交未提交的账务操作；评估 watch dog 或续期，同时缩短事务。

### 2.2 架构流程（文字时序）

**A. 新凭证纯异步正常流程（Phase 2 起）**

```text
submitJournal (trace锁)
  -> doSubmit (幂等检查)
  -> persistJournal 事务: business_record + business_detail + transaction
  -> generateVoucher 事务: voucher(entries: 实时/异步/缓冲) + aux + buffer_detail + txnNo回填
  -> executePosting (凭证锁，锁内重读凭证/分录)
       事务: voucher PENDING/FAILED -> POSTING（条件更新）
             实时分录: 按 account_no 去重预锁账户 -> 逐条分录滚动计算/更新余额/写明细/条件更新分录
             非缓冲异步分录: 写1条 POSTING_VOUCHER 本地尝试(PENDING投递, consume_status=0)；检查不存在旧模式有效消息
       提交后发送MQ: 成功仅 markSent(仅messageId且PENDING->SENT)；失败保持PENDING等Job
  -> 返回（有异步/缓冲时凭证POSTING，业务流水按逻辑成功规则/异步最终状态）
消费:
  PostingMessageConsumer (按tag分流) 获取凭证锁
    TransactionTemplate:
      事务内重读有效尝试 & 凭证 & 全部非缓冲异步分录（当前读）
      校验尝试有效、凭证状态、反向凭证、分录状态/明细异常
      提取全部分录涉及 account_no -> 去重排序 -> 批量锁主账户 -> 按序锁子账户（任何余额计算/更新前完成）
      按稳定分录顺序逐条按DB权威字段计算（绝对值法则；同账户后续分录使用前一条处理后余额）
      逐条更新余额/写主/子明细/条件更新分录 POSTED
      全部非缓冲异步分录均过账 -> 凭证POSTED/事务SUCCESS/流水SUCCESS（缓冲存在时按逻辑成功规则）
      同事务按 message_id+attempt 条件更新尝试 consume_status 0/9->1 CONFIRMED, consume_time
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
       在凭证锁+事务+数据库并发保护下追加 attempt_no+1 (consume_status=0, PENDING)并发送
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
- 修复经核实的独立缺陷（状态更新并发保护、批量账户数据库行锁、重试抢占与版本条件）；`executeEodPosting` 已存在，不做“EOD 分支错误”重复改造；
- 缓冲明细作废仅由技术回滚（修订后，待财务确认）或专用修复执行；不进入 `POSTING_VOUCHER`；
- 凭证状态不能因异步消息消费完成而错误覆盖缓冲状态。

---

## 3. 状态机、锁与一致性不变量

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
- 消费状态确认/失败/取消均使用条件更新（`WHERE message_id=? AND attempt_no=? AND consume_status IN (...)` 或等效 id+状态+尝试条件），检查受影响行数并按重读结果处理；
- `consume_time` 成功/失败记录时间；`next_compensate_time` 仅可恢复失败设置；`consume_error_code` 优先存 `ResultCode` 码（如 `"2001"`）及常量语义码，长度 >=32；
- **业务事务内成功确认（P0-1）**：账务变更与 `consume_status=CONFIRMED` 必须同事务提交；确认绑定 `message_id` + 有效 `attempt_no`；不得仅因分录 `POSTED` 无条件确认任意迟到消息；旧尝试已 `CANCELLED` 时即使分录已被新尝试过账也保持 `CANCELLED`；
- **UNKNOWN 不能仅凭分录 POSTED 自动认定原消息消费成功（P0-2）**：需区分账务结果成立与原尝试执行成功，核对程序修复需有独立依据与审计。

### 3.3 尝试模型与唯一约束不变量

- 一条本地消息记录 = 一次独立尝试（`attempt_no` 从 1 递增，`message_id` 唯一），不原地重置。
- 唯一键：`uk_message_id(message_id)`、V34 后 `uk_biz_business_attempt(biz_type,business_key,attempt_no)`。
- `biz_type` 值：
  - `POSTING_ENTRY`：存量/Phase1 兼容的按分录异步消息，`business_key=entryId`；
  - `POSTING_VOUCHER`：Phase2 起凭证内非缓冲异步聚合消息，`business_key=voucherNo`。
- **活跃尝试不变量（P0-4 强化）**：
  - 仅凭 `consume_status=0 AND status IN (PENDING,SENT)` 判定活跃不够严谨：消息可能已发送、消费者已开始执行但尚未更新 `consume_status`，补偿 Job 误判超时会试图新增 attempt；
  - 判定是否允许追加新尝试时，必须综合检查：**消息投递状态 + 消息消费状态 + 凭证状态 + 分录状态 + 账户明细 + 是否存在反向凭证 + 是否存在其他有效尝试 + 凭证当前有效异步消息模式**；
  - 对 `UNKNOWN` 必须区分：未发送的 UNKNOWN、已发送但未确认的 UNKNOWN、已失效的 UNKNOWN、已由其他路径过账的 UNKNOWN；这些情况不得使用同一套处理逻辑；
  - 数据库唯一索引 `(biz_type,business_key,attempt_no)` 只能保证尝试序号不重复，**不能保证同一业务键只有一个活跃尝试**；
  - 追加尝试必须同时受凭证锁/业务锁与数据库层可验证的并发兜底保护（例如业务键锁定行表、凭证行锁或经过验证的原子抢占方案），不得只依赖 Redis 锁 + `MAX(attempt_no)+1`；需覆盖 Redis 锁过期、网络分区、多实例同时创建场景；
  - 同一 `(biz_type,business_key)` 同时至多一个有效未终态尝试（`consume_status=0` 且投递状态 `IN (PENDING,SENT)`，或待确认的历史 9 且尚未核对完成）。
- **既有实现核实注意**：当前无任何 attempt 字段/逻辑，上述均为【待实现要求】；当前 `markSent` 按 `message_id OR business_key` 更新会在多 attempt 下污染历史，必须改为仅 `message_id` 条件更新。
- **同一凭证异步消息模式不变量（V3 新增）**：
  - 同一凭证任一时刻只能采用一种有效异步过账模式；
  - `POSTING_ENTRY` 与 `POSTING_VOUCHER` 不得在同一凭证上同时存在未完成的有效消息/尝试；
  - 模式切换必须在凭证锁内检查旧模式是否存在未完成有效消息；功能开关只控制新凭证生产策略，不改变已生成消息/凭证的消费模式。
- 尝试创建/追加流程【待实现要求】：
  1. 获得锁（复用凭证锁或显式 `Lock.Idempotent.postingBiz(bizType,businessKey)`，锁 key 含 tenantId，由 `DistributedLockTemplate` 自动构建）；
  2. 开启 `TransactionTemplate`；
  3. 数据库层串行化兜底（锁定业务锚点行/业务键锁行/原子抢占），重新查询最新尝试、活跃尝试及业务状态；存在活跃未终态尝试则拒绝/返回，不新建；若上次尝试需确认失效，先条件迁移为 CANCELLED/终态；
  4. 计算 `nextAttemptNo = max(attempt_no)+1`（锁内 + 唯一约束兜底，不得仅凭无锁查询）；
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
| 分录 `t_accounting_voucher_entry` | 1 PENDING / 2 POSTED / 3 FAILED | 未 POSTED（PENDING/FAILED）→POSTED（仅过账事务 + 条件更新/锁内重读）；POSTED 不直接回退；技术回滚/作废不修改已 POSTED 原分录状态，使用反向分录；异常修复按审计路径 |
| 缓冲明细 `t_buffer_posting_detail` | PENDING/PROCESSING/SUCCESS/FAILED | 保持现有独立生命周期；修复重试/CAS/版本；回滚作废仅处理未完成（PENDING/PROCESSING），已 SUCCESS 需冲回走反向/修复 |

### 3.5 投递状态与消费状态组合语义及扫描条件（V3 新增）

| 投递状态 `status` | 消费状态 `consume_status` | 解释 | 处理归属 |
|---|---|---|---|
| PENDING | PENDING(0) | 等待发送（新模型） | `LocalMessageRetryJob` 按退避发送；不新增 attempt |
| PENDING | UNKNOWN(9) | 存量/旧生产者未发送 | 投递 RetryJob 可继续发送（兼容存量）；不自动补偿；核对后条件迁移 |
| SENT | PENDING(0) | 已发送，等待业务确认 | 等待消费；超时由 `PostingCompensationJobHandler` 核对业务状态，不盲目追加 |
| SENT | CONFIRMED(1) | 业务执行成功 | 终态；无动作 |
| SENT | FAILED(2) | 已投递但业务消费失败 | 按错误码：2001 可恢复的到期追加新尝试；其他告警/人工；不盲目冲账 |
| SENT | CANCELLED(3) | 已发送但尝试已失效 | 迟到消息消费端拒绝，保持无账务变更 |
| SENT | UNKNOWN(9) | 旧消费者已消费但未知 | 核对业务状态；按 UNKNOWN 规则条件迁移并审计；不得仅凭 POSTED 自动确认 |
| FAILED | PENDING(0) / UNKNOWN(9) | 投递终止，业务尚未确认 | **不得**被补偿 Job 当业务消费失败处理；RetryJob 不发送；核对/人工决定是否追加新尝试或取消 |
| FAILED | CANCELLED(3) | 消息已取消 | 终态；无动作 |
| FAILED | CONFIRMED(1)（历史/异常） | 投递终止但业务成功 | 对账识别/告警，按核对后修复，不自动记账 |
| FAILED | FAILED(2) | 投递终止且业务失败 | 告警/人工，不自动重复 |

**扫描条件分别定义**：
- 投递重试 Job：`status = PENDING(1) AND consume_status IN (0,9) AND next_retry_time <= now`（用 CAS 抢占；不查业务失败）；
- 消费补偿 Job：`consume_status = FAILED(2) AND consume_error_code = '2001' AND next_compensate_time <= now`，以及 `status = SENT(2) AND consume_status IN (0,9)` 超过超时阈值的核对任务；不扫描 `status=FAILED + consume_status=PENDING` 作为业务失败；
- 消息取消服务：覆盖 PENDING 与 SENT 未确认尝试，条件更新 `consume_status=0/9 -> CANCELLED`，未发送的投递状态置 `FAILED`，已发送的保持 `SENT`；不改写已终态尝试。

### 3.6 锁顺序、租约与并发保护（V3 新增）

**统一锁顺序（所有过账/回滚/红冲/补偿/修复路径遵循）**：

1. 入口 trace 幂等锁（Redis，若已有）；
2. 凭证互斥锁（Redis，`DistributedLockTemplate`，key 含 tenantId）；
3. 数据库事务内：锁定凭证行（`SELECT ... FOR UPDATE` 或等效条件抢占）并校验状态；
4. 账户行锁：对本次涉及的全部 `account_no` 去重、升序，`selectForUpdateBatch` 批量锁定；
5. 子账户行锁：按 `account_no` 升序逐账户锁定；
6. 分录/尝试/业务记录等行级条件更新。

要求：
- 锁顺序须与实时过账、异步消费、红冲、缓冲联动一致，不能仅凭排序账户号认为死锁问题已解决；通过真实 MySQL 并发测试验证；
- 账户批量锁必须作用在 `t_account` 基表：`WHERE account_no IN (...) ORDER BY account_no ASC FOR UPDATE`。禁止 `SELECT * FROM (SELECT ... ORDER BY account_no) t FOR UPDATE`，该写法会物化派生表，外侧 `FOR UPDATE` 锁不到账户行。乐观锁 `@Version` 只作为冲突检测，不代替行锁；
- 锁/事务内必须重新读取凭证/分录/尝试状态，不得使用锁外旧对象继续记账；
- Redis 锁仅作为并发控制辅助，资金一致性必须有数据库行锁/条件更新/版本校验/唯一约束兜底；
- 当前代码凭证锁固定租约 60 秒（`PostingApplicationService`）、同步终态检查/缓冲锁 30 秒且无 watchdog，需评估续期（watchdog）或缩短事务；状态更新必须带状态/版本条件；锁丢失后不得继续提交未提交的账务操作；
- 评估并落实数据库层凭证行锁（或等效条件抢占），避免完全依赖 Redis 租约（对应评审“60 秒租约问题未彻底解决”）。

### 3.7 状态不变量（巡检/验收必须验证）

1. `voucher.status=POSTED` ⇒ 所有非缓冲分录 `POSTED`；每个已 POSTED 分录在主明细表恰好一条 `(voucher_no,entry_id)`，涉及可用子账户应有对应子明细（按现有业务规则）。
2. 分录 `POSTED` ⇒ 对应主账户明细存在且唯一；子账户场景一致；禁止 POSTED 缺明细自动重记账。
3. 分录未 `POSTED` 且无合法已反向历史 ⇒ 不应存在该 `(voucher_no,entry_id)` 的主/子明细；若存在则视为异常并告警/人工，不自动再记账。
4. 业务流水 `SUCCESS` ⇒ 所有非缓冲分录 POSTED 且缓冲分录均已入缓冲队列（现有逻辑成功语义，除非业务确认改动）；事务 SUCCESS 同步。
5. 已 `REVERSED` 或存在有效反向凭证的凭证，其原异步尝试不能再次入账（迟到消息被拒绝）。
6. 同一 `(biz_type,business_key)` 不存在多个活跃待确认尝试；已确认尝试不被后续补偿/取消改写；同一凭证不存在两种有效异步消息模式并存。
7. 消息消费成功/失败与业务结果一致；`consume_status=CONFIRMED` ⇒ 业务事务已提交且结果可验证（分录 POSTED/已验证幂等状态）。
8. 同一账户多条分录时：每条明细的 `pre_balance/post_balance` 链连续，后续分录基于前一条处理后余额计算；最终余额与逐条明细一致。

---

## 4. 数据库变更与迁移方案

### 4.1 迁移边界与前置确认

- 当前最新迁移：`V32__period_end_transfer_dicts.sql`（代码核实）；新脚本命名顺延为 V33、V34。
- `spring.flyway.enabled: false`：实际由发布平台/DBA 执行迁移；需确认版本记录方式/手工执行流程，V33/V34 执行顺序、回滚脚本/备份入 Runbook。
- 生产 MySQL 版本/`sql_mode` 待确认（项目背景 5.7，仓库 docker 默认 8.0）；DDL 以 MySQL 5.7 兼容语法书写，不依赖 `IF NOT EXISTS`；大表 DDL 需 DBA 评估 `ALGORITHM`、锁表/主从延迟，必要时低峰窗口或在线 DDL 工具；**本阶段不执行生产迁移**。
- 迁移策略：**V33 只做向后兼容的加列/加索引，保留 `uk_business_key`；V34 在旧版本退出后切换唯一索引，且为不可直接回退发布节点**。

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

ALTER TABLE t_local_message
    ADD KEY idx_local_msg_retry_scan (status, next_retry_time),
    ADD KEY idx_local_msg_consume_scan (consume_status, next_compensate_time);
```

**关键说明**：
- 不删除 `uk_business_key`，不添加 `uk_biz_business_attempt`（旧唯一键存在时无法允许同 `business_key` 多尝试，且立即删除有旧版本混跑风险）；
- `consume_status` 默认 9（存量未知），不把历史 `SENT(2)` 映射为 `0-待确认`，防止补偿 Job 自动重试/重复消费历史消息；
- 旧代码忽略新列可继续运行；旧生产者新增消息未显式写 `consume_status` → 得到 9，待核对/条件迁移；
- 当前代码 `markSent` 按 `message_id OR business_key` 更新，V33 后 Phase 1A 先修正为仅按 `message_id` 条件更新并在 Phase 1A 期间禁止新业务尝试/新格式启用。

**存量回填/核对策略（只读报告优先）**：
1. V33 后不批量更新存量记录状态（尤其禁止把 SENT/FAILED 大批量重置 PENDING）；
2. 提供只读核对查询/脚本（按 traceNo/businessKey 关联 `t_accounting_voucher_entry`、`t_account_detail`、`t_sub_account_detail`、`t_accounting_voucher`、`t_business_record`、`t_transaction`），分类存量消息；
3. 核对/状态迁移必须是代码化的受控任务（带锁与条件更新、审计日志、dryRun），不直接 SQL 改表；在 Phase 3 经批准执行。

### 4.3 V34：唯一索引切换（旧版本退出后执行）

前置条件（全部满足才允许执行）：
- Phase 1A 新代码已全量部署，旧版本生产者/消费者（尤其旧 `markSent` 按 businessKey 更新、旧 consumer 无凭证锁逻辑）已下线/不可再运行；
- 功能开关 `attemptAppendEnabled=false`、`voucherMessageEnabled=false` 仍关闭；环境中不存在 `attempt_no>1` 或 `POSTING_VOUCHER` 新消息（或已完成专项迁移与确认）；
- 只读校验无重复组合：
  `SELECT biz_type,business_key,attempt_no,COUNT(*) FROM t_local_message WHERE is_delete=0 GROUP BY biz_type,business_key,attempt_no HAVING COUNT(*)>1` 返回空；
- **扩展前置检查（评审 P1-6）**：确认是否存在旧消息生产者、旧消费者、旧运维接口直接修改消息状态（`LocalMessageOpsController.reset/replay` 等）、外部脚本使用 `business_key` 操作消息；确认无这些入口在运行；
- **业务键/租户核对**：当前唯一写入点 `business_key=entryId`（`uk_entry_id` 全局唯一），未来 `POSTING_VOUCHER` 用 `voucherNo`（`uk_voucher_no` 全局唯一），跨租户业务键重复风险不成立；V34 前仍做一次只读重复/异常数据核对即可；`t_local_message` 无 `tenant_id` 属于隔离/查询/审计维度问题，需求确认后另行评估，不作为本次重复键风险处理；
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
- MySQL 5.7/8.0 均在一条 ALTER 中原子切换索引，避免“既无唯一约束”窗口；如 DBA 要求先建后删，须在开启多尝试写入前完成二者之一且保证旧唯一不阻断新尝试；
- V34 后旧版本代码依赖 `business_key` 唯一，与新模型 `biz_type+business_key+attempt_no` 数据和语义不兼容，**旧代码不能直接回滚**；上线前必须准备数据库恢复方案、保留具备 Phase1A 安全修复的兼容版本、消费者降级方案，而不只是普通 DDL 回滚脚本；
- `idx_business_key` 为按 businessKey 查询/旧接口兼容保留；索引数量与表规模需 DBA 评估。

### 4.4 表字段与 DTO 对应

| 表字段 | 实体/响应 | 说明 |
|---|---|---|
| `biz_type` | `LocalMessagePO.bizType`、`LocalMessageResponse.bizType` | 新增；DTO 默认兼容值 |
| `attempt_no` | `LocalMessagePO.attemptNo`、响应 `attemptNo` | 新增，1 起 |
| `parent_message_id` | `LocalMessagePO.parentMessageId`、响应 | 可选审计 |
| `status` | 现有 `status/statusDesc` | 仅投递状态，文案标注“投递状态”而非成功/失败总状态 |
| `consume_status/consume_error_code/consume_error_message/consume_time/next_compensate_time` | 实体、响应扩展字段 | 新增；兼容旧 JSON 读（`fail-on-unknown-properties: false`） |
| `t_message_receipt` | 保留 | broker msgId+consumer_group 审计/去重；不迁移为本地消息状态主存储；结果契约修正后 status 语义可信 |

---

## 5. 代码改造清单（按文件/方法/优先级）

> 标记：**P0** 资金安全必须；**P1** 核心正确性/迁移/任务；**P2** 运维/监控/优化。路径前缀 `accounting-core/src/main/java/com/kltb/accounting/core/`（另有说明除外）。  
> 注意：Phase 1A 不包含完整技术回滚重构；回滚完整能力在财务确认后实施（不阻塞 Phase 1A）。

### 5.1 Phase 1A：核心幂等与消费安全修复（修复经核实的现状缺陷 + V33）

| 编号 | 文件与方法 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P1A-01 | `application/service/PostingApplicationService.java` `doExecutePosting` / `executePosting` | **锁内重读**：拿到凭证锁后开启事务并重新读取凭证/分录（当前读取在锁外）；凭证状态条件校验与条件更新 POSTING（受影响 0 行重读判定/幂等）；实时/异步均只处理未 POSTED 分录，跳过已 POSTED 并调用明细存在性检查（缺明细告警不重记）；未 POSTED 已有明细阻断/告警；异步消息写入先检查同 businessKey 是否存在活跃消息/尝试且不存在另一异步消息模式，避免撞唯一键；写消息与状态同事务；**同步重试生命周期优化**：缩短/移除 100 秒请求线程阻塞，重试改异步或按配置收敛，不在锁内 sleep；每次 attempt 执行前重新获取锁并锁内重读状态（当前已重新加锁重读但读取在锁外，须修正）；凭证锁固定 lease 60 秒须评估 watchdog/续期 + 数据库凭证行锁或等效条件抢占；失败标记基于最新状态，禁止对已 POSTED 部分凭证直接 `markTransactionFailed`（告警/人工或修复策略）；对已存在 POSTED 的凭证重试返回幂等/受控错误而非重复插入 | P0/高 |
| P1A-02 | `domain/service/PostingDomainService.java` `executeRealTimePosting`；`resources/mapper/AccountMapper.xml` `selectForUpdateBatch` | **保留按 `account_no` 去重、逐条分录滚动余额/写明细/更新分录，不重构为账户聚合**。`selectForUpdateBatch` 改为基表 `ORDER BY account_no ASC FOR UPDATE`（见 3.6），Repository 继续对账号排序后传入。仅补充：分录状态校验/跳过 POSTED、明细存在性校验、使用最新分录对象、条件更新/受影响校验；异常态抛中文业务异常，不写账户；多分录同账户保持逐条明细与余额链 | P0/高 |
| P1A-03 | `domain/service/AsyncPostingDomainService.java` `writeAsyncPostingMessage` / `sendAsyncPostingMessage` / `consumeAsyncPostingMessage` / `updateStatusIfAllNonBufferPosted` / `executeRollbackOnAsyncFailure` | 写消息：新消息显式 `consume_status=0`、设置 `biz_type`/attemptNo/parent，支持通过 Message Keys/上下文传递本地 `messageId`；发送成功 `markSent(messageId)` 仅按 `message_id` 且 `PENDING->SENT` 条件更新；消费：**增加凭证锁**（当前无）、事务内重读凭证+分录+尝试（当前分录状态在账户锁前检查、锁后不重读），校验凭证状态/反向凭证/尝试有效/凭证异步消息模式，跳过已 POSTED 并校验明细，未 POSTED 已有明细告警阻断，**全部记账要素从 DB 分录/凭证读取**，条件更新分录 POSTED，唯一键冲突按新事务重查分类处理；消费成功在事务内按 `message_id+attempt` 条件确认消费状态（不再调用 `markSent(entryId)`）；迟到/已取消尝试拒绝；状态联动避免锁外误更新/并发覆盖；消费端不再自动执行单边回滚（改由消费者分类处理，见 P1A-04/P1A-05） | P0/高 |
| P1A-04 | `domain/service/RollbackDomainService.java` `executeRollbackForAsyncFailure` / `executeFullJournalRollback` / `rollbackPostedEntries` / `markTransactionFailed` / `hasPendingRollbackData` | **Phase 1A 最小范围（不含完整技术回滚重构）**：统一锁顺序（凭证锁 → 凭证行/账户行 `account_no` 升序）；事务内重读凭证/分录/尝试；**停止消费端错误单边自动回滚**：异步失败调用方不再调用 `executeRollbackForAsyncFailure`（保留方法但改为安全阻断/受控人工或按确认策略）；取消/失效全部未确认尝试（新增 `LocalMessageService.cancelAttempts` 语义，覆盖 PENDING+SENT 未确认）；**保留路径的编号最小修复**：反向凭证号用 `generateVoucherNo("REV")`，反向分录号用 `generateEntryId("RVE")`，反向跟踪号用 `generateTraceNo("RVT")` 且 `trace_seq=1`，不得复制原 `trace_no/trace_seq`，避免撞 `uk_voucher_no`、`uk_entry_id`、`uk_trace_no`；插入前校验凭证号/分录号 ≤32、跟踪号 ≤64；须在消费端与挂起任务停止自动调用之后启用，避免把当前因唯一键失败而回滚的自动冲账变成真实资金反向；`markFailedByBusinessKeys` 替换为尝试条件取消，避免按 businessKey 误伤/覆盖；`markTransactionFailed` 不冲回已 POSTED 分录/不覆盖并发状态；混合/部分过账且已 POSTED 场景不自动冲账/不自动补齐，进入异常清单告警人工；辅助核算删除策略需财务确认（可保留/修复）。**完整反向凭证/完整分录/辅助/明细/余额冲回重构移至财务确认后（见 P2-09）** | P0/高 |
| P1A-05 | `infrastructure/messaging/PostingMessageConsumer.java`、`AbstractMqConsumer.java` | 定义显式消费结果（成功/终止失败/可重试），禁止业务失败正常返回却写成功回执；重构分支：余额不足（2001）记录消费失败可恢复并按策略 ACK 终止本尝试（前提：纯异步零部分过账；混合/部分过账告警人工不自动冲账）；不可恢复业务/数据异常记录错误码、告警、不自动补偿；可重试异常抛出交给基类/框架退避重试，重试耗尽转失败/告警不放回滚；**取消 `retryCount>=3` 自动回滚逻辑**（当前写成功回执且调用单边回滚，属现状缺陷）；基类回执 status 与结果一致，回执失败记录告警但不影响消息可靠性；保留 broker msgId+group 去重 | P0/高 |
| P1A-06 | `infrastructure/messaging/LocalMessageService.java` | **`save()` 白名单必须写入新列**：当前 `save()` 只拷贝 `messageId/topic/tag/businessKey/payload/status/retry`。若不改这里，插入语句不会带 `consume_status`，V33 默认值 9 会把新消息标成存量未知。`save()` 必须拷贝 `bizType/attemptNo/parentMessageId/consumeStatus/consumeErrorCode/consumeErrorMessage/consumeTime/nextCompensateTime`；调用方未传时显式写 `bizType=POSTING_ENTRY`、`attemptNo=1`、`consumeStatus=0`，禁止依赖默认 9。**`markSent` 修正**：仅按 `messageId` 且仅 `PENDING->SENT` 条件更新，不再按 `business_key` 匹配、不碰消费状态。新增 `markConsumeConfirmed/markConsumeFailed/markConsumeCancelled` 条件更新（按 `message_id` + `attempt_no` + 状态集合）；`cancelActiveAttempts` 覆盖 PENDING/SENT 未确认；`issueInitial/issueAttempt` 在 Phase 1B 开关打开前只允许 attempt=1。`resetToPending`/`resetFailedByTimeRange` 改为拒绝或走受控服务。`claimForDeadLetter` 增加保护时间条件。`queryPendingByShard` 扫描条件按 3.5。`markFailedByBusinessKeys` 不再被新流程用作取消消息 | P0/高 |
| P1A-07 | `domain/service/RollbackDomainService.java` + `ReversalDomainService.java`（参照/联动） | 红冲保持现状并回归验证；技术回滚与业务红冲会计语义差异由财务确认；`hasPendingRollbackData` 识别新尝试/反向凭证/明细一致性；确认 `orig_voucher_no`/凭证类型查询不会将技术回滚误当业务红冲；**保留的编号唯一性最小修复在 P1A-04 完成；完整反向凭证重构不在此阶段** | P1/高 |
| P1A-08 | `application/service/LocalMessageApplicationService.java`、`interfaces/LocalMessageOpsController.java`、`infrastructure/job/LocalMessageRetryJob.java`、`LocalMessageDeadLetterJobHandler.java` | `replay` 禁止将 SENT 当成功；手工重试改走“校验业务状态/部分过账/反向凭证后追加补偿尝试/受控重发”服务（Phase1A 可先用受控重发/明确错误，Phase1B 完整追加）；`reset` 下线或改为受控追加/标废兼容返回，不能直改状态；RetryJob 默认仅按 3.5 扫描条件 `PENDING + consume_status IN (0,9)`；`retryFailed/mode=all` 禁用或迁移统一受控服务；DeadLetter 与 RetryJob 单一归属，修复并发抢占；增加 dryRun/traceNo 参数留给补偿服务 | P1/高 |
| P1A-09 | `application/service/JournalingApplicationService.java`、`domain/service/PostingMonitorDomainService.java`、`infrastructure/job/HangingJournalCompensationJobHandler.java` | `reconcileHangingJournal` 不再对 POSTING 超时执行整笔强退、不再对 FAILED/PENDING 盲目调用 `executePosting` 触发重复插入；改为逻辑成功状态同步/异常告警/超时标记，重过账交给受控补偿/修复服务；`retryJournal` 仅允许安全前提失败流水并改走统一修复/补偿路径（禁止重复消息）；`PostingMonitorDomainService.retryAbnormalVoucher` 状态范围与过账入口一致或改受控重试服务；修复 `AccountingVoucherMapper.selectByStatusAndDateRange` posting_type 条件为数值枚举，并补测试确认；同步清理/保留辅助核算策略按财务确认 | P1/高 |
| P1A-10 | `domain/service/BufferPostingEngineDomainService.java`、`application/service/BufferPostingApplicationService.java`、`infrastructure/persistence/repository/BufferPostingDetailRepository.java` | **仅修复经代码核实的缺陷（删除“EOD 分支错误”项，`executeEodPosting` 已正确实现）**：`updateToSuccess/updateToFailed/updateToProcessing/resetForRetry` 改为带 `version` 或 `status` 条件更新（不得用空 version 新建 PO 调 `updateById`，当前乐观锁实际不生效）；`resetForRetry` 带版本/状态条件且不得重置已 SUCCESS 明细；补偿/人工重试增加抢占/条件领取（PENDING/FAILED CAS 或缓冲锁内二次状态检查）与重试上限控制；按账户批量过账的账户查询改 `FOR UPDATE`/排序预锁（当前 `selectByAccountNo` 无行锁），不能仅依赖 Redis 30 秒租约；单笔过账状态检查移入锁内/事务内；凭证状态联动不被异步消费覆盖；保持独立引擎边界，不影响本轮凭证级消息；补测试 | P1/中 |
| P1A-11 | 迁移脚本 V33、V34 占位实现；`LocalMessagePO`、`LocalMessageResponse`、`LocalMessagePageQueryRequest`、前后端字段 | 实现 V33 字段映射/默认；DTO 增加 bizType/attemptNo/consumeStatus/consumeErrorCode/consumeErrorMessage/consumeTime/nextCompensateTime/parentMessageId；前端展示投递状态与消费状态及错误原因（先兼容旧字段）；`LocalMessageOpsController` 响应字段同步；V34 脚本准备但按发布流程单独执行 | P1/中 |
| P1A-12 | 测试/配置 | 补真实 MySQL 集成/并发测试（见 8.7，包含多分录同账户、锁顺序、租约过期、并发追加等）；更新 `PostingMessageConsumerTest` 错误语义；新增功能开关配置（见 5.4/5.3 各阶段）；`application.yml`/Nacos 配置项文档；监控指标补充（见 5.5） | P1/高 |

### 5.2 Phase 1B：V34 与追加式尝试/受控重试

| 编号 | 文件与方法 | 改造内容 | 优先级 |
|---|---|---|---|
| P1B-01 | 数据库执行 V34（前置满足后） | 按 4.3 执行索引切换（含扩展前置检查）；确认旧唯一键被组合唯一替代、`idx_business_key` 存在、无活跃旧版本写入；记录变更与验证结果 | P1/高 |
| P1B-02 | `LocalMessageService` / 新增 `LocalMessageAttemptService` | 实现受控 `issueInitial` / `issueCompensationAttempt` / `appendAttempt`：per-businessKey 锁 + `TransactionTemplate` + **数据库层串行化兜底（业务键锁行/凭证行锁/原子抢占，不能只依赖 Redis + max+1）** + 多因素活跃尝试检查（3.3）+ max+1 + 唯一约束冲突重试；不允许无锁查 max+1；校验业务状态/无部分过账/无反向凭证/异步消息模式不冲突由调用方（补偿/运维/修复服务）提供；显式设置字段与审计（来源/原因可存 error_code 或 parent/payload） | P1/高 |
| P1B-03 | `LocalMessageService` / `LocalMessageAttemptService` | 实现消费确认/失败/取消条件 SQL；`markSent` 条件更新；旧尝试保留；增加按 bizType/businessKey 查最新/全部尝试、按 3.5 扫描条件查询；`claimForSend` 保持；补救 `RetryJob`/`DeadLetter` 统一受控重发入口；旧 `reset/replay` 接口改为调用 AttemptService（或明确下线兼容策略） | P1/高 |
| P1B-04 | `LocalMessageApplicationService`、Controller、API DTO、前端 | 手工重试按钮调用受控补偿尝试接口（校验返回明确原因，如部分过账不允许自动重试）；分页/详情支持筛选 consume_status/biz_type、尝试历史展示；`reset` 兼容返回/废弃标记；更新接口文档 | P1/中 |
| P1B-05 | 测试 | 多线程/多实例并发追加同 businessKey 只有一个成功/号连续（含 Redis 锁过期/网络分区模拟）；活跃尝试多因素防重；并发消费与补偿 Job 同时判断超时不产生第二有效尝试；`markSent` 只更新指定 messageId；取消 SENT 未确认；索引迁移升级/兼容测试；旧版本回滚约束验证 | P1/高 |

> 开关：`accounting.messaging.attempt-append.enabled`：V34 完成前强制 false；完成后 true；开启后所有新增尝试必须走 P1B-02 服务；关闭开关时手工重试/补偿按安全错误返回，不直接改状态。

### 5.3 Phase 2：凭证级 `POSTING_VOUCHER` 消息、消费补偿 Job 与（财务确认后）技术回滚

| 编号 | 文件与方法 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P2-01 | 新增 `infrastructure/messaging/VoucherPostingPayload.java`；`PostingMessagePayload.java` 兼容改造 | `VoucherPostingPayload` 含 `voucherNo`、`txnNo`/`traceNo`、`bizType=POSTING_VOUCHER`、`localMessageId`、`attemptNo`；旧 `PostingMessagePayload` 保留支持存量，消费时校验 DB 权威字段；payload 不再作为金额/方向来源；序列化字段兼容新增/忽略未知 | P0/高 |
| P2-02 | `PostingApplicationService.doExecutePosting` + `AsyncPostingDomainService`（或新 `VoucherPostingDomainService`） | 当 `voucherMessageEnabled=true` 且存在非缓冲异步分录时：只在凭证锁内且确认不存在旧模式有效消息时，为整张凭证生成 1 条 `POSTING_VOUCHER` 本地尝试（`business_key=voucherNo`、attempt=1、consume_status=0、parent null），同事务写入；移除逐分录 `POSTING_ENTRY` 新生成；空集合不发消息；实时分录与缓冲分录按边界处理；写消息防重（凭证锁/活跃检查/模式不变量）；开关只控制新凭证生产策略；发送事务外 | P0/高 |
| P2-03 | `domain/service/AsyncPostingDomainService.java`（扩展或新服务方法 `consumeVoucherPostingMessage`）、`PostingMessageConsumer.java`、`RocketMqConsumerConfig.java`/tag 路由 | 新方法实现凭证级单事务消费：凭证锁+事务、事务内加载凭证/全部非缓冲分录/有效尝试、尝试有效/凭证状态/反向凭证/模式校验、四象限明细检查、按 DB 分录重算；**严格执行 2.1.2 P0-3 规范**：提取分录 `account_no` 去重排序批量锁主账户→按序锁子账户→再按稳定分录顺序逐条滚动计算/更新余额/写明细/条件更新分录（禁止按账户聚合金额/合并分录）；终态联动（事务/流水/凭证，保留缓冲逻辑成功语义）；同事务按 `message_id+attempt` 条件确认尝试 `CONFIRMED`；消费端按 tag/bizType 分流 `POSTING_VOUCHER` 与 `POSTING_ENTRY`；路由分发确认订阅 `posting_topic` `*` 或显式双 tag，需验证 | P0/高 |
| P2-04 | `PostingMessageConsumer` / `AbstractMqConsumer` | 完成结果契约：成功/终止失败（余额不足/不可恢复/取消）/重试；回执记录正确状态；取消/过期/非法尝试拒绝并记录消费取消/失败；旧 attempt 取消后即使分录已被新 attempt 过账也不得被迟到旧消息改写为 CONFIRMED；失败重试耗尽不自动冲账；告警指标 | P0/高 |
| P2-05 | `JournalingApplicationService.reconcileHangingJournal` / `HangingJournalCompensationJobHandler` | 完成安全改造：仅终态同步/异常上报/掉单告警；禁止自动重过账和 30 分钟强制整笔回滚；明确恢复调度与开关 | P1/高 |
| P2-06 | 新增 `infrastructure/job/PostingCompensationJobHandler.java`（或复用/拆分 DeadLetter，保持单一职责） | 实现第 2.1.5/3.5 节扫描与处理：可恢复失败（2001）到期追加新尝试；SENT+待确认/未知超时核对业务状态并按 UNKNOWN 规则修复确认/取消/追加；校验无反向凭证/无部分过账异常/最新有效尝试/模式一致；余额不足跳过退避；次数/时长上限转告警；dryRun/limit/traceNo/时间范围/shard/限速；统计日志与指标；不把 `FAILED(delivery)+PENDING(consume)` 当业务失败；不自动处理部分过账/异常数据；与投递 Job 扫描条件不重叠 | P0/高 |
| P2-07 | `LocalMessageRetryJob` / `LocalMessageDeadLetterJobHandler` / 受控重发服务 | 收敛失败重发归属：RetryJob 仅按 3.5 扫描 PENDING+consume_status(0/9)；DeadLetter 作为慢投递/告警（若保留）统一走受控重发/追加；修复抢占 CAS；禁止直接复用 `markSent` 无状态条件；旧 `retryFailed/mode=all` 移除或改为追加尝试并明确迁移；手工 replay 走同一服务 | P1/中 |
| P2-08 | `accounting-api` DTO、Controller、前端 | 本地消息详情/列表展示 `bizType/attemptNo/status(投递)/consumeStatus/consumeErrorCode/consumeErrorMessage/consumeTime/nextCompensateTime`，尝试历史、错误原因与按钮文案区分（重发/追加补偿）；`journal` 页本地消息列表扩展；新增运维页如需要；接口文档 | P1/中 |
| P2-09 | `RollbackDomainService` / 复用 `ReversalDomainService` 反向能力（**需财务确认后实施，不阻塞 Phase 1A**） | 完整技术回滚能力重构：独立反向凭证号（唯一生成器）、独立 traceNo/traceSeq=1、全局唯一反向 entryId、完整反向凭证分录/辅助核算/主/子明细/余额冲回、按 `account_no` 升序锁、与余额同事务、重复回滚幂等；尽可能复用 `ReversalDomainService` 已有反向凭证生成/账户变更能力，仅区分来源类型、原凭证关联与业务状态；不得直接修改已 POSTED 原分录状态；技术回滚与业务红冲查询/展示口径互不混淆；辅助核算是否恢复按财务确认 | P0（财务确认后）/高 |

> 开关：`accounting.messaging.voucher-message.enabled`：默认 false；必须在 Phase 1 新消费者（支持双 payload/tag）全量上线后，才按租户/业务线/白名单灰度开启新消息生产；旧消费者全量退出后才能全量开启。灰度期间双消费兼容、旧 `POSTING_ENTRY` 仍可正常消费；开关只控制新凭证生产策略，不改变已生成消息消费模式。

### 5.4 Phase 3：业务补偿验证与存量修复

| 编号 | 文件/产物 | 改造内容 | 优先级/高风险 |
|---|---|---|---|
| P3-01 | 新增 `application/service/PostingRepairService.java`（或按现有分层）及 `PostingRepairJobHandler`/受控运维入口 | 存量盘点与修复：支持 dryRun 输出分类/影响清单；正式模式按批次在 trace→凭证锁→凭证行→账户锁（按 account_no 升序）内校验并执行财务确认的修复动作：补齐缺失分录/修订技术回滚/保持失败等；每笔校验无反向凭证冲突、明细匹配（POSTED 必有且唯一明细、未 POSTED 无可重复明细/异常历史符合定义）、尝试状态；不得改/删原消息历史；新动作产生新尝试/审计记录；幂等防重；记录修复前后余额/明细/状态/操作人原因；提供 batch limit/shard/stop | P0/高 |
| P3-02 | 代码化存量分类/核对报告（只读脚本/Job dryRun） | 按 4.2/7.2 分类扫描全量数据，输出 traceNo 清单/需补记金额/反向凭证/辅助情况/消息状态；由财务确认后选择：补齐并重开状态 vs 修订冲回后新 trace；样本一/二单独核对（注意样本一辅助是否已删、外部已 POSTED 无反向凭证；样本二挂起 Job 必须先中和）；补足内部账户余额需有业务/财务手工凭证审计依据，不由修复 Job 自动充值 | P0/高 |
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
- 与现有 `accounting_posting_total`/`accounting_posting_duration_seconds`/`accounting_buffer_*`/`accounting_local_message_failed_count`/`accounting_eod_status` 风格一致；指标需真实采集实现 |
| P4-02 | 告警（`accounting-core/src/main/resources/alert-rules.yml` 及运维平台） | `INSUFFICIENT_BALANCE` 消费失败 >0（或按业务容忍）；部分过账/明细异常 >0；`SENT + 待确认` 超时 >0；补偿次数/时长超限；回滚失败/重复冲突；任务失败；阈值/通知渠道由运维确认 |
| P4-03 | 清理旧逻辑/旧接口/旧消息 | 确认无旧 `POSTING_ENTRY` 在途/积压后下线旧生产者路径/兼容方法；兼容期后下线 `reset` 直改接口；旧字段/旧状态 CONFIRMED 兼容读清理需评估；旧 `markFailedByBusinessKeys`/按 businessKey 更新移除；`LocalMessageRetryJob` 旧 `retryFailed/mode=all` 不保留；保留历史审计数据不物理删除 |
| P4-04 | 文档/运维手册 | 更新本地消息状态说明、错误码表（2001 等）、补偿/修复操作手册、应急处理流程、DDL/回滚 Runbook、监控看板说明 |
| P4-05 | 性能与回归 | 实时入账 P99 ≤ 500ms、余额查询 P99 ≤ 100ms 不退化；锁粒度/事务时长/索引效果评估；同步重试阻塞优化为异步/不阻塞请求线程；输出回归报告 |

---

## 6. 消息模型与消费结果细则

### 6.1 Payload

**Phase 1 兼容 `PostingMessagePayload`（存量 `POSTING_ENTRY`）**：
- 保留现有字段以兼容存量消费者/回放；消费端校验 DB 与 payload 不一致时：以 DB 为准并告警，必要时拒绝异常不一致；
- 新代码生成时新增本地 `messageId`/attempt 信息（可放 payload 或通过 Message Keys 传递；现有发送 keys=本地 message_id，消费端从 `MessageExt.getKeys()` 获取并用于确认）；
- 不把 payload 金额当权威：`consumeAsyncPostingMessage` 读取 `entry`/`voucher` 的金额、方向、账户、科目、币种、摘要、会计日期；payload 仅用于定位/兼容校验。

**Phase 2 `VoucherPostingPayload`（`POSTING_VOUCHER`）**：
```text
voucherNo, txnNo(optional校验), traceNo(optional校验), bizType, localMessageId, attemptNo
```
- 不携带金额/方向/账户列表；
- 消费端重新查数据库凭证+全部非缓冲分录；若凭证不存在/已 REVERSED/存在有效反向凭证/尝试无效/分录异常则拒绝并记录状态。

### 6.2 消息路由与兼容

- 当前 `RocketMqConsumerConfig` 订阅 `posting_topic`，tag `*`，消费组 `GID_ACCOUNTING_POSTING`（可配置）；保持双 tag 兼容或显式订阅双 tag，新消费者必须支持解析两种 payload/tag；
- 旧消费者只能解析旧 `POSTING_ENTRY`，不能消费 `POSTING_VOUCHER`；因此**先全量升级消费者，再开启新消息生产**；若无法确保所有节点升级，设置新消息发到独立 tag + 新消费组/灰度白名单，待旧积压清空后切换；
- `t_local_message.topic/tag` 保留规范值；`biz_type` 与 tag 一致并校验；
- 同一凭证不得同时存在两种有效异步过账模式；模式切换必须在凭证锁内完成并检查旧模式未完成有效消息；开关不改变已生成消息的消费模式（见 2.1.1/3.3）。

### 6.3 回执/ACK/状态对应（目标）

| 消费结果类型 | `PostingMessageConsumer` 结果 | `AbstractMqConsumer` 回执 | RocketMQ 返回 | 本地消息尝试状态 |
|---|---|---|---|---|
| 成功过账 | SUCCESS | status=1 成功回执 | CONSUME_SUCCESS | 业务事务内按 `message_id+attempt` 条件更新 consume_status=1 CONFIRMED（同事务提交） |
| 已验证已过账幂等 | SUCCESS（幂等） | status=1 | CONSUME_SUCCESS | 仅当尝试有效且未取消/未终态异常时条件更新 consume_status=1（原 0/9）；已 CANCELLED 保持 CANCELLED，不得改写 |
| 余额不足（2001，可恢复） | TERMINAL_FAILURE（ACK 终止本尝试，不重投） | status=2 失败回执（记录 errorCode `"2001"`、原因） | CONSUME_SUCCESS（已 ACK 终止该消息；不无限重投） | 独立事务条件更新 0/9→2 FAILED + next_compensate_time（前提：无部分过账策略允许） |
| 不可恢复业务/数据异常 | TERMINAL_FAILURE | status=2 失败回执 | CONSUME_SUCCESS 或按安全策略 ACK 终止 | 条件更新 0/9→2 FAILED（错误码数据异常/不可恢复）；不自动补偿/告警人工 |
| 已取消/迟到/非法尝试 | TERMINAL_CANCELLED/SUCCESS（拒绝且无变更） | status=2 或明确终止失败（不得写成功误报） | CONSUME_SUCCESS（已拒绝，无账务变更） | 尝试已是 CANCELLED/FAILED 则保持不变；若为漏记可条件取消/告警 |
| 旧 attempt 已取消，新 attempt 成功，旧消息迟到 | TERMINAL_CANCELLED（拒绝，无变更） | status=2 明确终止失败（不得写成功误报） | CONSUME_SUCCESS | 旧 attempt 保持 CANCELLED；不得因分录已 POSTED 改写为 CONFIRMED |
| 可重试系统异常 | RETRY（抛异常/由基类处理） | status=2 失败回执 | RECONSUME_LATER | 不提前确认；尝试保持 0/9；超过上限后由补偿/对账转 FAILED/告警，不冲账 |
| 回执写入失败 | 不影响已确定的业务处理 | 仅记录 error 日志/告警指标 | 按业务结果返回 | 尝试状态已在业务事务/条件事务内落库；后续重投靠幂等与状态修复 |

> 需修改 `AbstractMqConsumer` 以支持显式结果，避免仅凭“不抛异常=成功”写 status=1；如短期无法扩展结果类型，至少允许子类声明终止失败并在回执写 status=2、返回 CONSUME_SUCCESS，不得写成功。

---

## 7. 存量异常数据处理方案

### 7.1 Phase 0 止血与数据核查（只读、不改库）

1. **暂停/中和高风险自动任务**：确认并暂停 `hangingJournalCompensationJob`（防 30 分钟强退部分过账/等待资金数据）、按需暂停旧 `LocalMessageRetryJob` 的 `retryFailed/mode=all`、旧死信/手工 reset 操作；调度变更需运维记录与可恢复方案（本评审不执行）。
2. **全量只读盘点**（不只样本两条）：
   - 扫描凭证状态 `IN (2,4)` 且存在部分已过账分录的凭证、关联 trace/业务流水/事务状态；
   - 核对每条已 POSTED 分录是否恰有一条对应 `t_account_detail`（及子账户明细按业务）、每条未 POSTED 分录是否无对应明细或已有可解释的反向明细；
   - 检查是否存在 `orig_voucher_no` 关联的 `REV`/反向凭证、是否业务红冲或技术回滚；
   - 检查辅助核算是否被逻辑删除及影响；
   - 检查关联本地消息 `status`/`t_message_receipt`/（V33 后 consume_status）与业务状态对应；检查是否存在同一凭证两种异步消息模式并存；
   - 统计受影响账户（尤其内部资金账户 `INNER...`）、待补记金额、可用余额缺口、跨会计日情况。
3. **备份与审计**：DBA 备份 `t_local_message`、`t_message_receipt`、`t_accounting_voucher`、`t_accounting_voucher_entry`、`t_account_detail`、`t_sub_account_detail`、`t_business_record`、`t_transaction`、`t_account`/子账户等；记录盘点快照时间与人员。
4. **资金核对与补足**：由业务/财务核对手工补账凭证合规性与金额；修复 Job 不自动充值；补足余额前需确认对既有资金与账务的影响。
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
| C5 尝试/消息异常 | 存在 SENT+consume_status 待确认/未知超时、回执成功但业务失败、重复尝试活跃、失效消息仍可投递、同一凭证两种异步模式并存等 | 先校验业务最终状态：已一致则按 UNKNOWN 核对规则条件修复尝试状态 CONFIRMED/CANCELLED 并审计；未入账且安全前提满足则受控追加/复制；不满足转人工；不批量改原 status |
| C6 历史已红冲/已成功但流水状态不一致（逻辑成功自愈） | 由现有逻辑成功规则扫描 | 按现有 `isJournalLogicallySuccess` 与终态规则校验后状态对齐/告警；不改账务金额 |

### 7.3 RepairService 设计要点

- 输入：`dryRun=true/false`、`traceNo`（可选）、`limit`、`shardIndex/shardTotal`、`class`（仅允许的分类）、`operator/reason`、功能开关（默认关闭/仅 dryRun）；
- 流程：只读分类报告 → 审核批准 → 逐笔加锁执行：
  - 锁顺序：trace 幂等锁（若需要）→ 凭证锁 → 凭证行 → 账户行（按 account_no 升序）→ 业务行；
  - 事务内重新加载最新凭证/分录/明细/尝试/反向凭证，复核分类条件未变化；
  - C1/C2（若选补齐）：只对缺失未过账且无明细的分录按 DB 权威数据过账，更新余额/写明细/条件更新分录；更新凭证/事务/流水终态按财务确认口径；记录操作审计（前后状态/金额/原因）；
  - C2（若选冲回）：调用财务确认后的技术回滚能力（完整反向凭证、独立编号、锁内、幂等、取消尝试）；
  - C3/C4 不自动动作，仅输出清单/告警/人工会计调整；
  - 修复后校验不变量（第 3.7 节）并在同一或后续只读任务确认；校验失败回滚/停止本批并告警；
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
| P0-4 口径确认 | 产品/财务确认第 10 节关键口径（余额不足、部分过账修复、WAIT_FUNDS、跨日、技术回滚凭证与业务红冲口径） | 形成书面确认；未确认项默认不自动补偿/不自动冲账 |
| P0-5 迁移评审 | DBA/运维确认 MySQL 版本/sql_mode/Flyway 禁用下迁移流程/V33/V34 在线 DDL 方案及 V34 不可直接回退的恢复方案 | 迁移 Runbook 评审通过 |

### 8.2 Phase 1A：核心幂等与消费安全修复与 V33

| 任务（对应第 5.1 节） | 验收（必须在真实 MySQL 测试库验证） |
|---|---|
| P1A-01/02 锁内重读、重试过滤、多分录同账户、明细异常检查 | 重试已有 POSTED 分录不重复更新余额/明细、不报 `uk_business_key`；部分过账重试被安全处理；POSTED 缺明细/未 POSTED 有明细告警且不写账户；**同一凭证多条分录命中同一账户（金额/摘要不同）逐条写明细、余额链连续、最终余额正确**；凭证锁租约/阻塞与生命周期改造验证；所有表余额/明细条数断言通过 |
| P1A-03/04 消费凭证锁/锁内重读/权威 DB/迟到与取消/回滚最小修复 | 双消费者并发同凭证/同分录最终只产生一套余额和明细；迟到消息对已回滚/FAILED/REVERSED/已取消尝试不产生任何变更；取消的旧 attempt 在新 attempt 成功后迟到不得改写旧 attempt 状态或账务；保留的编号生成路径不撞 `uk_voucher_no`/`uk_entry_id`；消费端不再自动单边冲账；不存在余额/明细被重复冲回 |
| P1A-05/06 余额不足分类/结果契约/回执修正/消息状态操作 | 余额不足不写成功回执、不触发单边回滚；消费成功/失败/取消状态与业务事务一致；`markSent` 只影响指定 messageId 且有状态条件（多 attempt 下不批量污染）；手工 replay 不再把 SENT 当成功；`claimForDeadLetter` 并发只有一个成功/无重复发送；迟到旧 attempt 不得确认 |
| P1A-08/09/10 任务/挂起/监控/缓冲缺陷 | 挂起 Job 不再对等待/部分数据自动强退/重复过账；异常凭证查询 posting_type SQL 修正后有预期结果；RetryJob/DeadLetter/replay 无重复投递；**缓冲状态更新具备版本/状态条件、批量账户过账有数据库行锁、reset/补偿抢占/重试上限验证通过；EOD 现有入口回归通过（不重复改造）** |
| P1A-11/12 迁移与测试/开关 | V33 在真实 MySQL 5.7/目标版本测试库执行成功、旧代码兼容；新旧代码混合部署基础场景不报错；`PostingMessageConsumerTest` 更新并通过；新增真实 DB 集成/并发测试通过；开关 `attempt-append=false`、`voucher-message=false` 下兼容 |

### 8.3 Phase 1B：V34 与追加尝试/受控重试

前置：Phase 1A 全量上线且旧节点已退出、开关关闭、4.3 全部校验通过。  
验收：
- V34 索引切换成功，旧 `uk_business_key` 不再阻断；`uk_biz_business_attempt` 生效；按 businessKey 查询索引可用；
- 多线程/多实例并发追加同业务键只有一个活跃/号连续且不重复（含 Redis 锁过期/网络分区场景下数据库兜底仍有效）；活跃时拒绝新建；唯一冲突按重试/返回正确；
- 多因素活跃判断与 UNKNOWN 分类处理验证；
- `markSent`/确认/失败/取消条件更新已验证受影响行数与状态迁移；旧历史不被改回 PENDING；
- 手工重试/受控补偿走新服务，联锁校验部分过账/反向凭证/异常态拒绝并给明确中文提示；旧 reset 不直改表；
- 回滚旧版本代码限制与开关关闭验证。

### 8.4 Phase 2：凭证级消息与补偿 Job（灰度）

前置：V34 完成、消费者全量支持双 payload/tag、相关口径确认。  
验收：
- 纯异步凭证只生成 1 条 `POSTING_VOUCHER`；同一凭证存在多条异步分录（含命中同一账户多条）在一个事务提交/回滚，模拟第 2 条余额不足时第 1 条账户余额/明细也不落库；`POSTING_VOUCHER` 与 `POSTING_ENTRY` 不会在同一凭证并存有效模式；
- 消费并发/重复/迟到/已 POSTED/缺明细/已有明细/反向凭证/已取消旧尝试场景均安全，最终余额/明细断言正确；
- 余额不足记录消费失败 2001 与退避；新增补偿 Job 到期追加新尝试（不重置旧行），资金补足后自动收敛；补偿仍不足继续退避；消费过程中补偿 Job 判断超时不会产生第二有效消费尝试；两个补偿 Job 并发只生成一个有效尝试；超限/跨日告警人工；
- 补偿 Job dryRun 不写库，limit/traceNo/shard 有效；不把 `FAILED(delivery)+PENDING(consume)` 当业务失败；不自动处理部分过账/异常态/反向凭证；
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
- 性能回归：实时入账 P99 ≤ 500ms、余额查询 P99 ≤ 100ms；锁/事务指标正常；
- 全量回归测试通过，代码 Review 通过，无已知 P0/P1 未关闭问题。

### 8.7 测试计划补充明细

> 测试必须验证最终账户余额和账户明细，而不仅是方法返回值/状态字段；当前仓库缺少真实 DB 约束/并发测试，应在 Phase 1A 起增加基于真实 MySQL（Testcontainers 或匹配生产版本的测试库）的集成/并发测试；应用层测试保持中文注释/用例清晰。

**V3 必测场景（包含评审补充及本轮代码核实新增）**：

| 测试场景 | 预期结果 |
|---|---|
| 同一凭证多条分录命中同一账户（金额/摘要不同） | 每条分录各自写入明细（unique `voucher_no+entry_id`）；后续分录使用前一条处理后余额，明细 pre/post 链连续；最终账户余额正确 |
| 纯异步凭证第二个账户余额不足 | 第一个账户的余额和主/子明细也必须整体回滚 |
| 两个消费者同时处理同一凭证 | 只允许一个有效账务事务完成；最终余额/明细只变化一次 |
| Redis 凭证锁过期后另一个实例进入 | 数据库层行锁/条件更新/唯一约束仍保证不会重复记账 |
| 账务提交成功，MQ ACK 前宕机 | 重投后识别已完成，不重复更新余额 |
| 账务提交成功，消息确认状态更新失败 | 不允许出现无法核对的永久状态（同事务确认下应整体回滚；若历史/兼容路径分事务则必须可核对修复） |
| 旧 attempt 被取消，新 attempt 成功后旧消息迟到 | 旧 attempt 保持 CANCELLED，不得改变账务和消费状态，不得被改为 CONFIRMED |
| 两个补偿 Job 同时追加 attempt | 最终只有一个有效尝试（含 Redis 锁过期/多实例场景） |
| 消费过程中补偿 Job 判断消息超时 | 不得产生第二个有效消费尝试 |
| 混合实时和异步凭证发生余额不足 | 按财务确认策略处理，不自动错误冲账 |
| 凭证已 POSTED 但明细缺失 | 告警，不重复记账 |
| 凭证未 POSTED 但明细存在 | 阻断，不自动补记 |
| 消息发送成功但 markSent 失败 | 后续重发仍然幂等（仅按 messageId 条件生效） |
| 消费回执写入失败 | 不影响已经提交的账务结果，且具备审计和核对能力 |
| 旧消费者按 `business_key` 更新多 attempt 消息（回归防护） | Phase 1A/1B 后不再存在该更新方式；`markSent` 仅影响指定 messageId |
| UNKNOWN 存量消息仅分录 POSTED 无独立核对依据 | 不得自动标记 CONFIRMED；核对/修复需审计记录 |
| 同一凭证同时存在 `POSTING_ENTRY` 与 `POSTING_VOUCHER` 切换 | 凭证锁内检查旧模式有效消息；开关只影响新凭证生产，不改已生成消息消费 |

**原有测试矩阵保留并合并**：

| 分类 | 新增/修改测试（至少覆盖） | 断言重点 |
|---|---|---|
| 重复消费 | 同 broker msgId 重复回调；不同 msgId 携带同一本地 messageId/同一凭证；同分录多消费者并发；已 POSTED 分录再次消费；数据库提交后消费者宕机重投；同凭证多条异步消息并发 | 账户余额、主/子明细条数/金额只变化一次；消费状态/回执正确；无重复回执成功掩盖失败 |
| 余额不足 | 凭证内第1条异步成功、第2条余额不足（新 `POSTING_VOUCHER` 事务整体回滚）；全部异步均未过账余额不足；混合实时+异步余额不足（按确认策略）；补足余额后自动补偿；补偿时仍不足 | 纯异步失败零部分过账；余额/明细无变化；消费失败 code=2001、无成功回执；补偿新尝试成功一次；不足继续退避；混合不自动错误冲账 |
| 消息异常 | MQ 发送返回 null/异常保持 PENDING；发送成功但本地 markSent 失败；消费事务成功但确认/回执写入失败；消费事务失败但回执误写（回归）；MQ 重复投递；发送重试与业务补偿同时发生；SENT+待确认超时；迟到消息 | 投递状态/消费状态/回执/业务状态各自正确；无重复记账；重投幂等；超时核对修复；迟到拒绝 |
| 回滚/红冲 | 失败后回滚；部分过账后回滚；已回滚凭证收到迟到消息；同凭证重复回滚；红冲凭证重复提交；同 traceNo 重新提交；技术回滚反向凭证/分录/明细一致性 | 回滚成功不撞 `uk_trace_no`/`uk_entry_id`/`uk_voucher_no`；余额/明细双向一致；重复回滚不产生二次冲回；迟到无变更；红冲原凭证 REVERSED/红冲完整；同 trace 幂等返回旧结果 |
| 并发补偿/Job | 两个 Job 同时补偿同一凭证；人工重试与自动补偿并发；同业务键同时创建两个 attempt；消息仍在消费中触发补偿；补偿执行中服务宕机/重启；DeadLetter 并发 claim；手工 replay 与 Job 并发；缓冲补偿/人工并发 | 数据库兜底+唯一索引+锁只有一个有效尝试/无重复发送；旧记录不改写；宕机后按尝试/PENDING 继续；dryRun 不写库；所有断言最终余额/明细 |
| 系统/边界 | 账户冻结/注销/账户不存在、凭证 REVERSED/FAILED、反向凭证存在、POSTED 缺明细、未 POSTED 有明细、payload 金额/方向被篡改、DB 临时异常、锁冲突/乐观锁冲突、跨会计日/缓冲逻辑成功、多账户排序死锁验证 | 分类正确：幂等/可重试/终止失败/人工告警；绝不因 payload 记错金额；异常态无自动补记/无错误回滚；排序加锁无死锁；缓冲独立行为正确 |
| 迁移/兼容 | V33 在 MySQL 5.7/8.0 测试库升级；旧代码+新 schema；V33->V34 索引切换前后查询/插入；旧/新 payload 双消费；旧 messages SENT/未知状态处理；回滚限制验证 | 迁移成功无数据丢失；旧代码在 V33 后可用；V34 后组合唯一约束生效；兼容消费正确；存量未知不自动补偿 |
| 测试调整 | 更新 `PostingMessageConsumerTest` 中固化错误语义的预期（`consume_nonRetryableException_executesRollback_returnsConsumeSuccess`、`consume_retryLimitExceeded_executesRollback_returnsConsumeSuccess`）；补 `LocalMessageService` 单测、`PostingApplicationServiceTest`、`RollbackDomainServiceTest` 真实约束、`AbstractMqConsumerTest` 结果契约、`PersistenceAffectedRowsEnforcementTest` 真实 DB 补充 | 新语义断言通过；无“业务失败却成功回执”的测试预期 |

---

## 9. 上线顺序、兼容矩阵与回滚方案

### 9.1 上线顺序（严格按开关/阶段）

1. **Phase 0**：运维配置暂停高风险 Job → DBA 备份/基线 → 只读盘点 → 财务口径确认 → 迁移 Runbook 评审。
2. **V33 DDL**：测试库先验证旧版本代码可运行；生产低峰/在线 DDL 执行 V33；验证列/索引/旧唯一键保留、旧业务读写正常；新字段默认 9/旧行为兼容。
3. **Phase 1A 部署**：部署含安全修复的代码（开关 `attempt-append.enabled=false`、`voucher-message.enabled=false`）；新消费者兼容旧 `POSTING_ENTRY`；观察 `POSTING_ENTRY` 正常消费；本阶段不产生新格式/多尝试；配置监控/告警；运行回归测试。
4. **旧节点退出与 V34**：确认所有旧代码实例（含旧消费者/生产者/运维接口调用方/外部脚本）已下线或不可再写；确认无 `attempt_no>1`/`POSTING_VOUCHER` 数据（或已完成转换）；执行 V34 测试库+生产；验证索引/旧唯一键移除、查询正常；打开 `attempt-append.enabled=true`；验证受控追加/重试/取消/补偿查询。
5. **Phase 2 部署与灰度**：部署支持 `POSTING_VOUCHER` 消费与补偿 Job 的代码（消费端双兼容）；`voucher-message.enabled` 先按租户/业务线/白名单灰度开启生产；观察消息消费/余额/明细/告警；验证旧 `POSTING_ENTRY` 仍可消费；逐步扩大流量至全量；开启 `PostingCompensationJob` 先 `dryRun=true` 观察报告，审核后开启正式处理（先小批量）。
6. **Phase 3 存量修复**：部署 `PostingRepairService`/Job（默认 dryRun/关闭正式写入）；输出全量报告；财务/业务审批；分批正式修复（可暂停/限速）；核对不变量与审计；恢复改造后的挂起巡检调度并观察。
7. **Phase 4 清理**：确认旧生产者/旧消息清零、旧接口无调用后，下线旧兼容路径/接口/旧 Job 模式；更新监控阈值、运维手册、告警演练；性能回归；关闭临时开关或保留必要配置。

### 9.2 新旧版本兼容矩阵

| 时期 | 生产者/代码 | 消费者/代码 | 数据库 | 允许的新行为 | 注意 |
|---|---|---|---|---|---|
| V33 后 Phase1A 前/中 | 旧/新混跑（新代码开关全关） | 旧/新混跑（新支持旧 payload） | V33：旧 `uk_business_key` 保留、默认 consume_status=9 | 仅旧 `POSTING_ENTRY` 单尝试写入/发送；不允许多 attempt/新格式 | 新代码写新消息显式 consume_status=0，旧代码写默认 9；新消费者可条件更新 9→确认/失败/取消；旧 `markSent` 在旧唯一约束下仅影响单行 |
| V34 后 Phase1B（新代码全量） | 新代码（旧已退出） | 新代码（旧已退出） | V34：`uk_biz_business_attempt` + `idx_business_key`；旧唯一键删 | 允许同业务键追加新尝试（受控）；仍只会发旧 `POSTING_ENTRY` 单条/凭证（新消息开关关） | 旧代码不得回滚重用；若旧节点仍存活必须禁止 V34/新尝试 |
| Phase2 灰度/全量 | 新代码开 `POSTING_VOUCHER`（灰度） | 新代码双兼容（已全量升级，支持两 tag） | V34 | 新凭证发 `POSTING_VOUCHER`；存量/在途旧 `POSTING_ENTRY` 仍可消费；同一凭证不混用两种有效模式 | 旧消费者绝不可消费新格式：必须全量升级消费者后再开新生产；灰度按租户/业务线/开关；消费组/topic tag 订阅验证 |
| Phase3/4 | 新代码/修复 Job | 新代码 | 保持 V34 | 受控 Repair/补偿；旧接口清理 | 旧消息积压清零前保留旧兼容消费；历史数据保留审计 |

### 9.3 回滚方案

**代码/应用回滚**：
1. 任何回滚前先关闭新生产/新行为开关：`voucher-message.enabled=false`、`attempt-append.enabled=false`、暂停 `PostingCompensationJob`（含 dryRun 如不需要）、暂停 `PostingRepairService` 正式执行；保留修复审批/暂停状态。
2. **消费者回滚限制**：只要环境中存在 `POSTING_VOUCHER` 在途/积压或 `attempt_no>1` 的记录，**不得回滚到旧消费者代码**（旧消费者无法解析新 payload，旧 `markSent` 按 businessKey 会污染多尝试、旧 `executeRollbackOnAsyncFailure`/写成功回执语义危险）；应保留新消费者双兼容并回滚非消费者写路径/修复开关；等待在途消息消费完/停止新生产后，再评估是否回退消息模型。
3. `attempt-append.enabled=false` 后手工重试/补偿追加新尝试接口返回明确中文提示，由运维按应急流程/等待评审完成；不要用旧 reset/replay 重新开启直改状态路径。
4. `voucher-message.enabled=false` 后新凭证回退生成旧 `POSTING_ENTRY` 逐分录消息；新消费者双兼容可继续消费；旧 `POSTING_ENTRY` 处理需修好幂等/锁/回执安全（Phase1A 已上线）才可回退到此模式。
5. 回滚到 Phase1A 之前旧版本仅限未执行 V34 且开关全关、无多尝试/新格式数据的情形；旧版本必须被恢复为至少具备 Phase1A 安全修复的构建（建议发布分支保留 hotfix，不直接回到原始版本）。旧 `LocalMessageOpsController.reset/replay` 回滚需确认无外部调用与审计。

**数据库回滚**：
- V33 新增列/索引原则上不回滚（旧代码兼容忽略新增列），避免删列丢历史；如必须删除需先停止新代码/消费端并明确数据处置审批（不建议）。
- V34 删除旧 `uk_business_key`/新建组合唯一：**视为重要不可直接回退发布节点**，不要轻率回滚到旧索引；如必须回退索引，必须在无多尝试数据/无新格式且旧版本不写入前执行；上线前准备数据库恢复方案/兼容构建/消费者降级方案，不只是普通 DDL 回滚脚本；即使索引回退，新列保留；回滚脚本需 DBA 审核与备份。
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
| Q4 | 补偿策略参数：最大补偿次数、退避间隔、等待时长/跨日阈值、人工接管 SLA、单批限流/分片 | Phase 2/3 | 产品/财务/运维 | 可配置保守默认（如 10 次/24h/跨日转告警），不自动无限重试 |
| Q5 | 技术回滚反向凭证会计口径：凭证状态、是否用 REV/原凭证号关联、`orig_voucher_no` 与业务红冲区分、辅助核算处理；技术回滚与业务红冲是否复用同一反向凭证生成/账户变更能力（仅区分来源/关联/业务状态）还是各自实现；是否允许技术回滚 vs 仅红冲+新 trace | 财务确认后（Phase 2 P2-09），不阻塞 Phase 1A | 财务/产品 | Phase 1A 仅停止自动单边回滚、取消尝试、迟到拦截、编号唯一性最小修复；不实现/不触发复杂冲回；复杂部分过账转人工告警 |
| Q6 | 同 traceNo 重开发起接口规则：是否仅要求业务换新 traceNo；是否新增“失败重开发起新 trace”接口；`retryJournal` 允许条件与 UI 文案 | Phase 1A/2 | 产品/接口方 | 维持同 trace 幂等返回旧结果；retry 仅允许安全前提或返回受控原因 |
| Q7 | 生产 MySQL 版本/`sql_mode`、迁移执行方式（Flyway 禁用下谁执行/版本记录）、在线 DDL 方案/窗口/复制延迟、备份回滚演练 | Phase 0/1A/1B | DBA/运维 | 不在生产执行 DDL；测试库验证后再排期 |
| Q8 | RocketMQ 实际重试配置/死信策略/消费组与广播、各 Job 实际启用状态与调度频率、灰度/开关发布能力、旧节点数量 | Phase 0/2 | 运维 | 不假设自动执行/重试次数；Phase0 确认后再操作调度 |
| Q9 | `LocalMessageOpsController.replay/reset` 外部脚本/旧前端调用情况与非仓库本地消息生产者；`t_local_message` 无 `tenant_id` 的多租户隔离/查询/审计要求（非重复键风险） | Phase 1A/1B/4 | 运维/研发/架构 | 保留接口兼容但禁止直接改表重放；不删除旧接口直至确认无调用；多租户隔离按现状不扩展，需求确认后另评估 |
| Q10 | 监控告警平台接入与指标命名/阈值/通知渠道；验收性能基线环境 | Phase 4 | 运维 | 新增指标按现有 Micrometer 风格实现，未接平台前先日志/指标暴露 |

---

## 11. 涉及文件总览（V3）

### 11.1 新增

- `accounting-core/src/main/resources/db/migration/V33__local_message_attempt_columns.sql`
- `accounting-core/src/main/resources/db/migration/V34__local_message_attempt_unique.sql`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/VoucherPostingPayload.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/job/PostingCompensationJobHandler.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingRepairService.java`（或等价领域服务/Job，按现有分层）
- `accounting-core/src/main/java/com/kltb/accounting/core/infrastructure/messaging/LocalMessageAttemptService.java`（或合并入 `LocalMessageService`，保持职责清晰）
- 新增真实数据库集成/并发测试与 V33/V34 迁移测试
- 运维/DDL Runbook 与存量盘点 dryRun 工具说明（放任务允许的评审/运维文档位置）

### 11.2 修改

- `accounting-core/src/main/java/com/kltb/accounting/core/application/service/PostingApplicationService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/PostingDomainService.java`（仅补充防护，保留既有正确预锁与逐条滚动逻辑）
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/AsyncPostingDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/RollbackDomainService.java`
- `accounting-core/src/main/java/com/kltb/accounting/core/domain/service/ReversalDomainService.java`（回归/必要时统一关联口径/复用编号工具；完整技术回滚能力评估复用其反向凭证能力）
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
- 新增：`LocalMessageServiceTest`、`LocalMessageAttemptServiceTest`、`PostingCompensationJobHandlerTest`、`PostingRepairServiceTest`、真实 MySQL 集成/并发测试（幂等/余额不足/回滚/迟到/迁移/旧兼容/多分录同账户/锁顺序与租约过期/并发追加）

---

## 12. 附录 A：相对 V2 与评审稿的修订对照（V3 新增）

| 原评审/V2 表述 | V3 修正 | 依据 |
|---|---|---|
| P0-3：先加载全部分录、收集去重账户（易被理解为分录去重/账户聚合） | 明确“锁目标账户集合去重 ≠ 分录去重/金额聚合”；新增 2.1.2 P0-3 定稿规范与禁止项，分录按稳定顺序逐条滚动计算 | `PostingDomainService` 现状已正确；`t_account_detail uk(voucher_no,entry_id)` |
| P0-3：“不能出现处理分录 A 锁 A 更新，处理分录 B 锁 B” | 不是当前实时过账缺陷；改为“新增 `POSTING_VOUCHER` 必须沿用现有预锁模式” | `PostingDomainService.java:96-119`、`AccountMapper.xml` 批量排序 `FOR UPDATE` |
| P0-1：“需要明确同事务确认”隐含现状未同事务 | 当前 `PostingMessageConsumer` 事务已包裹消费且 `markSent` 在事务内；真实问题是 `markSent` 更新投递状态且按 `business_key OR message_id` 命中多 attempt；按 `message_id+attempt` 同事务条件确认 | `PostingMessageConsumer.java:66-72`、`AsyncPostingDomainService.java:337-338`、`LocalMessageService.java:90-105` |
| P1-7：禁止“获取锁→失败→sleep→再次执行” | 当前代码每次重试重新进入 `doExecutePosting`、重新加锁并于锁释放后 sleep，不存在持锁 sleep；真实问题为请求线程阻塞 100 秒、固定 60 秒 lease 无续期、锁外读取未锁内重读 | `PostingApplicationService.java:61-98, 107-152`、`DistributedLockTemplate.java:93-97` |
| P1-8：“EOD 分支错误”作为现状缺陷 | 删除该缺陷判断；当前已有 `executeEodPosting` 独立入口与 Running Balance 校验；保留缓冲状态更新无版本条件、批量账户无行锁等经核实缺陷 | `BufferPostingEngineDomainService.java:101-127, 485`、`BufferPostingDetailRepository.java:89-157, 247-254` |
| P1-6：“跨租户业务键重复风险” | 删除；现有 `business_key=entryId` 与计划 `voucherNo` 均全局唯一；`tenant_id` 缺失保留为隔离/查询/审计维度问题 | `V7__infra.sql:33-51`、`V3__voucher.sql:35,64`、`AsyncPostingDomainService.java:91` |
| 技术回滚完整重构列为 Phase 1A P0 | Phase 1A 仅做停止自动单边回滚、取消尝试、迟到拦截、编号唯一性最小修复、部分过账转人工；完整技术回滚在财务确认后实施（P2-09），不阻塞 1A | 评审 P0-5/第三节冲突 + `RollbackDomainService.java:280,310` |
| 批量 `FOR UPDATE` 已核实锁住账户 | 派生表外侧 `FOR UPDATE` 不能当作基表行锁；Phase 1A 改为基表 `ORDER BY account_no FOR UPDATE` 后再复用 | `AccountMapper.xml` `selectForUpdateBatch` |
| 反向单号只改 `REV+voucherNo` / `REV_ENTRY+seq` 即可插入 | 反向凭证原样复制 `trace_no, trace_seq`，会先撞 `uk_trace_no`；且 `REV_ENTRY`+毫秒时间戳贴着 `VARCHAR(32)`。改为独立 `RVT` 跟踪号、`REV` 凭证号、`RVE` 分录号，并先停自动调用 | `V3__voucher.sql` `uk_trace_no`；`RollbackDomainService.rollbackPostedEntries` |
| 新消息显式写 `consume_status=0` 即可 | `LocalMessageService.save()` 是字段白名单，漏改则会插入默认 9。P1A-06 必须改 `save()` | `LocalMessageService.save` |
| P0-2 UNKNOWN、P0-4 活跃尝试、模式切换规则 | 保留为明确【待实现要求】，并补充：UNKNOWN 不能仅凭分录 POSTED 自动确认；活跃 attempt 需多因素判断 + 数据库层并发兜底；同一凭证只允许一种有效异步模式 | 当前代码无对应字段/逻辑，属新模型设计约束 |
| P0-4 数据库并发兜底 | 明确唯一索引仅防 attempt_no 重复，不防多个活跃尝试；追加尝试必须有数据库层串行化/原子抢占（如业务键锁行、凭证行锁），不能只依赖 Redis + max+1 | 评审 P0-4 与 3.3 设计约束 |
| 投递状态/消费状态 FAILED 语义 | 新增 3.5 组合语义表与三类扫描条件；`FAILED(delivery)+PENDING(consume)` 不得被补偿 Job 当业务失败处理 | 评审第三节第 2 点 |
| 凭证锁 60 秒租约 | 纳入 2.1.7/3.6：评估续期/watchdog、数据库凭证行锁/条件抢占、状态条件更新、锁丢失不得继续提交 | 评审第三节第 3 点 + `DistributedLockTemplate.java` |
