# Agent Protocol v1

传输使用 HTTPS 和 WSS，载荷使用 UTF-8 JSON 对象。协议、历史和设备授权独立于 DormPanel 的业务同步。

## 身份与来源

| 字段 | 语义 |
| --- | --- |
| `hostId` | 初次创建 SQLite 工作区时生成的 UUID，独立于 IP、证书及设备显示名称 |
| `provider`, `source` | Adapter 或服务端为发布者指定的来源。自定义上报身份由本机凭据绑定 |
| `sessionId`, `sessionKey` | 上游会话标识和按主机、Provider、来源派生的全局标识 |
| `turnId`, `taskKey`, `taskId` | 上游轮次、可选业务任务键和全局任务标识；缺省任务键采用轮次 ID |
| `providerEventId`, `eventId` | Provider 范围唯一的事件键及全局去重键 |
| `sourceOrder`, `time` | 同一业务来源的顺序和 UTC Unix 毫秒。跨主机时间仅供显示与查询 |
| `epoch`, `seq`, `cursor` | Bridge 流代次、已提交帧序号、客户端最后应用帧的序号 |

派生标识用 SHA-256 哈希紧凑 ASCII JSON 数组，如 `taskId = SHA256(JSON([hostId, provider, source, sessionId, turnId, taskKey]))`。配对授权使用独立 UUID。所有整数限制为 JSON 精确安全范围 0–9007199254740991。命名字段接受 1–128 个 ASCII 字符 `[A-Za-z0-9_.:-]`。`null` 用于未知指标或当前不存在的关系，空字符串不能用作身份。标注/文件/项目中保留的是经过最小投影的标识。

## 事件与状态

`session.started/updated/ended` 记录会话变化。`task.started/updated/completed/failed/cancelled` 更新任务。任务更新支持 `IDLE`、`THINKING`、`WORKING`、`WAITING_USER` 及 `UNKNOWN`；后三个终态由专用事件设置。等待类型采用 `INPUT` 或 `PERMISSION`。工具、计划和使用量分别使用 `tool.started/completed`、`plan.updated`、`usage.updated`。权限观察事件使用 `approval.requested/resolved`。工具调用错误保留在 Activity 中。任务终态与项目业务结果验证分开，v1 的验证状态为 `UNKNOWN`。文件访问分为读取、计划写入与上报写入，Adapter 提供证据时才会上报对应级别。读取和拟写记录都是对工具行为的观察，独立的 Git 或文件系统变更核验留给后续版本。

使用量支持 `cumulative` 和 `delta`。首次真实计数前为 `null`，同一任务的累计模式取已观察最大值，增量模式可累计乱序到达的有效去重增量，任务中途切换模式不会混加。计划保留真实步骤的稳定键和状态，标题可能因隐私投影而不可用。快照和帧的任务投影同时保留已知开始、更新时间和结束时间。快照只带未终结任务，终态帧更新历史并从活动快照移除该任务。

`host.status` 可带独立 Provider 采集状态和能力列表。`origin` 为 `backfill` 或 `live`，`confidence` 为 `observed` 或 `reported`。首次读取文件时，以已存在字节为历史边界，包括当时的半行。重连帧另有 `delivery` 字段，分为 `replay` 或 `live`。等待或终结的实时转换可在同一帧附带新提醒，创建提醒与状态事务一致。已读使用 `alert.acknowledged`，过期退出使用 `alert.removed`。只有发起确认的客户端看到对应 ack，其余客户端收到同序号的 `cursor` 帧。提醒已读不改变任务或权限状态。提醒容量耗尽时通过 `alertsOverflow` 明示缺口，任务流仍可继续。

## 查询与恢复

- `GET /v1/health` 提供无敏感字段的版本及存储探测。`GET /v1/capabilities` 返回支持版本、当前 Provider 能力及所有控制能力为 false。
- `POST /v1/pair` 接收 `{code,label}`，返回客户端凭据、主机身份和授权范围。其余显示 API 使用 `Authorization: Bearer ...`。
- `GET /v1/snapshot` 返回 `{version,hostId,epoch,cursor,tasks,providers,alerts,alertsOverflow}`。
- `WS /v1/events?epoch=…&cursor=…` 从请求游标之后依序发送帧。在当前发布头已同步后发送 `ready`，空闲期间稀疏发送同型心跳。首次收到 `ready` 前，客户端不能进入在线已同步状态。快照后到订阅前提交的事件通过补发窗口提供。过期游标、代次变化或流间隙引发完整快照。WebSocket `reset` 后以 4409 关闭，授权撤销以 4401 关闭。
- `GET /v1/tasks` 支持 `host`、`provider`、`project`、`state`、UTC 毫秒范围 `[start,end)`、`limit` 及 `before`，响应 `{items,next}`。分页键为开始时间和任务 ID，以倒序键集分页。任务详情使用 `GET /v1/tasks/{id}`。
- `GET /v1/statistics` 支持 `period=today|week|month|range`、IANA `zone` 以及自定义范围的 `start/end`。周从本地星期一开始，日/月以指定时区日历边界计算。统计范围按开始时间纳入任务，统计值为查询时可观察到的数据。执行时间为已结束任务的 `endedAt-startedAt` 累加之和，包含等待并可能覆盖并发区段。Provider/项目分组最多 100 项，溢出时标记 `partialGroups`。未知指标为 `null`，各指标的 `…Samples` 数量供调用方标识不完整统计。`active` 计入没有终结证据的任务，`observedActive` 只统计当前启动周期最近两分钟内有实时观察的未终结任务。费用不作推算。
- `GET /v1/alerts` 读取提醒，`POST /v1/alerts/{id}/ack` 需要 `acknowledge`。
- `POST /v1/events` 仅接受回环地址上的上报身份。自定义发布者声明 `version,id,type,sessionId,turnId,time,order,data`，并可声明 `taskKey`。每个发布者的事件 ID 不可复用；为同任务提供严格递增的 order。早于 task.started 到达的事件在有界队列中等待关联。`applied=false` 表示已去重、暂存或投影无变化。禁止自报 Provider 或客户端权限。

完整快照后，忽略已应用序号的重复帧。遇到序号缺口则重新同步。新版本号或未知必需事件导致安全停用该连接，未知可选字段可忽略；只有明确标记 `optional:true` 的扩展事件可作为游标前进。v1 Bridge 启动时轮换事件流代次并将旧观察标为非实时，历史及主机、任务、提醒、配对身份继续可用。共享向量放在 `test-vectors/agent-v1`。
