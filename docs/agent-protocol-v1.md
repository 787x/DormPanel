# Agent Protocol v1

输出是 UTF-8 JSON，通过 HTTPS 及 WSS 传输。PR #122 审查修复保留 v1 版本号，固定同步边界和活动投影是本 PR 的最终 v1 语义。预览客户端和 Bridge 应成对升级。能力接口标明 `fixedInitialBoundary` 与 `activityProjection`。

## 身份、时间与持久性

- `hostId` 是数据库首次初始化时生成的 UUID。主机显示名称、地址和证书可以独立更新。
- `provider`、`source` 由服务端指定。自定义发布者凭据决定来源命名空间。
- `sessionId`、`turnId`、`taskKey` 保留上游身份。任务键缺省为 Turn ID。全局 `taskId` 是 `SHA256(JSON([hostId,provider,source,sessionId,turnId,taskKey]))`，使用紧凑 ASCII JSON。项目显示名称、任务标题和文件标签不参与身份计算。
- `providerEventId` 是上游事件键，`eventId` 按主机、Provider、来源和上游键派生。事件重试须保留 ID、时间和业务负载。
- `time` 是 UTC Unix 毫秒。日志内容的原生时间配合已验证的会话、Turn、调用 ID 和同一来源记录先后解释 `sourceOrder`。不同主机的时间不能决定状态先后。文件代次、已探测偏移和已解析的完整记录偏移只用于主机恢复。代次切换本身不给旧事件更高优先级。
- `epoch`、`seq`、`cursor` 分别是 Bridge 流代次、发布帧序号和客户端最后应用的序号。数据库事务和快照边界使用这一序列，独立于日志顺序。

整数限制在 0–9007199254740991。身份使用 1–128 个 ASCII 字符 `[A-Za-z0-9_.:-]`。未知值为 `null`。正式长期回放受单调保留边界限制，截止点及更早的原时间事件退出可接收范围。过期的历史记录无法通过重新扫描复活。

## 观测与活动集合

事件 `session.started/updated/ended` 记录会话变化。`task.started/updated/completed/failed/cancelled` 更新任务。`tool.started/completed`、`plan.updated`、`usage.updated` 分别保存工具、真实计划和用量。权限观察使用 `approval.requested/resolved`。

`origin=backfill` 表示启动时已发现的历史或缺少实时来源证据的已有文件。`recovered` 表示已知来源重启、移动或换代时捕获的已有字节。`live` 表示已观测来源的在线追加，或在已建立发现边界之后出现、且有采集时间佐证的新会话。回填和恢复形成历史证据。未知来源采用历史语义。

`state` 描述最后一条可验证的业务状态。独立的 `observation` 表示 `ACTIVE`、`STALE`、`HISTORICAL` 或 `TERMINAL`。`observedAt` 和 `fresh` 描述实时观察。没有终结证据的任务保留空 `endedAt`。在活动租期结束或达到活动集合上限时，Bridge 通过 `task.removed` 将任务从实时集合移出。历史接口可继续查询。新的可信实时事件可恢复未终结任务，真实终态仍可在没有活动记录时追加。任务帧的 `active` 表示是否进入 Snapshot 投影。已终结包含历史，工具错误和 Agent 终态独立于业务验证状态 `verification`。

任务含已知工具、计划、文件和可读标题等有限结构。文件访问级别区分读取、拟写入和已报告写入。Token 支持累计和增量，增量按事件 ID 去重；数据缺失返回未知。Provider 的不可观察能力由能力接口和采集状态报告。

## 提醒与固定同步边界

任务投影中的 `requests` 保存带 `requestId` 的并列等待。权限和普通输入分开。迟到的解决事件只影响自己匹配的请求。缺少可靠身份的等待使用同一任务内的保守占位并标识 `ambiguous`。容量缺口显示 `requestsOverflow`。任务终态清除正在等待的请求。已读确认只更新当前客户端的提醒状态。

Bridge 可在任务帧附带新提醒。等待提醒按任务和请求身份产生稳定 ID。终态提醒按终结事件身份生成。回收通过 `alert.removed` 发布。仅发起确认的客户端看到 `alert.acknowledged`，其他订阅者收到保有同一序号的 `cursor`。普通提醒会先回收，活跃阻塞保留优先级。`alertsOverflow` 表示当前存在无法存入提醒的压力，容量恢复后可消除；累计缺口保留在主机诊断计数。等待状态仍以任务投影为准。

1. 客户端从 `GET /v1/snapshot` 获取活动任务、提醒、Provider 状态和一致性游标。
2. `WS /v1/events?epoch=…&cursor=…` 在首次读事务固定初始边界。发送至该边界的帧标为 `delivery=replay`。
3. Bridge 在恰好到达边界时发送 `ready`，包含 `initial:true` 和此边界游标。之后的帧标为 `delivery=live`。积压后持续有新事件也不改变边界。
4. 空闲时的 `ready` 心跳带 `initial:false` 和已发送游标。客户端仅在已应用初始边界后进入 ONLINE。重复序号无副作用，序号缺口或代次变化需要重取快照。`reset` 后关闭码为 4409，撤销授权用 4401。

状态和提醒记录可以从快照与补发恢复。实时通知候选必须来自初始边界后的 `delivery=live` 和采集 `origin=live`；Kotlin 客户端将候选及游标一起提交。候选消费和 Bridge 已读是两个动作。尚未进入客户端原子提交的帧仍能恢复服务器记录，但补发时没有新提醒资格。未知必需事件和不支持的版本会停止连接，显式 `optional:true` 的扩展允许推进游标。

## 接口

- `GET /v1/health`、`GET /v1/capabilities` 提供健康、协议与能力。后者及显示接口需要授权。
- `POST /v1/pair` 读取 `{code,label}`，返回源主机、客户端 ID、随机凭据及权限。
- `GET /v1/tasks` 使用 `host`、`provider`、`project`、`state`、UTC `[start,end)`、`before`、`limit` 过滤。分页以开始时间和任务 ID 的倒序复合键为边界。`GET /v1/tasks/{id}` 提供详情。
- `GET /v1/statistics` 支持 `period=today|week|month|range`、IANA `zone` 和自定义区间。以任务开始时间纳入统计。执行时长累计可包含并发时间，`active` 与 `unknownOutcome` 分别表示实时观察和没有终结证据的历史任务。指标样本数标明已知覆盖，未知指标为 `null`。
- `GET /v1/alerts`、`POST /v1/alerts/{id}/ack` 查询及确认提醒。确认需要 `acknowledge`。
- `POST /v1/events` 只接受回环发布者凭据。常规上报含 `version,id,type,sessionId,turnId,time,order,data`，可含 `taskKey`。不允许自报来源或能力。较早到达的关联事件进入有界暂存，等待相同任务的开始事件；过期及淘汰产生审计计数和去重保护。`applied=false` 表示未形成新投影。

共享 Python/Kotlin 向量位于 `test-vectors/agent-v1`。
