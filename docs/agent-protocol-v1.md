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

`state` 描述最后一条可验证的业务状态。独立的 `observation` 表示 `ACTIVE`、`STALE`、`HISTORICAL` 或 `TERMINAL`。`observedAt` 和 `fresh` 描述实时观察。没有终结证据的任务保留空 `endedAt`。观测年龄达到 120 秒后 Bridge 发布 `task.observation`，同一任务保留在最近投影并转为 `STALE`。普通任务在 24 小时后、最后已知等待在 72 小时后退出最近投影。容量压力也可使项目提前退出。此时用 `task.removed` 从最近集合移出。历史接口可继续查询。新的可信实时事件可恢复未终结任务，真实终态仍可在没有活动记录时追加。任务帧的 `active` 表示是否进入最近 Snapshot 投影，其中可同时包含 ACTIVE 和 STALE。已终结包含历史，工具错误和 Agent 终态独立于业务验证状态 `verification`。

任务含已知工具、计划、文件和可读标题等有限结构。文件访问级别区分读取、拟写入和已报告写入。Token 支持累计和增量，增量按事件 ID 去重。Codex 会话累计值仅在已知基线时折算成 Turn 用量。完整可识别起始序列中显式零计数或首个累计值与原生本次增量相等可支持零基线。后续轮次使用已知的前一终结轮次会话计数。可靠归属于前一轮的迟到计数可在下一轮开始前更新基线。已经使用该边界时，冲突证据撤下受影响的后续用量估计，直到有可靠边界。没有可靠基线时返回未知。检测到回退或计数重置时保留已证实的部分，`tokensPartial` 和 `partialTokenSamples` 标注覆盖边界。Provider 的不可观察能力由能力接口和采集状态报告。

## 提醒与固定同步边界

任务投影中的 `requests` 保存并列等待。完整身份为任务 ID、原生 `requestId` 和 `kind`（PERMISSION 或 INPUT）。提醒和客户端候选使用相同三元组，等待提醒 ID 包含类别。历史提醒原 ID 继续可查询，按其负载中的类别匹配，升级不生成补播。解决凭证先于 requested 到达时也会保留。迟到的 requested 无法重新打开已解决的同一原生调用，解决事件只影响匹配的请求。已知请求按任务与等待类别隔离。普通 `tool.completed` 只有在同一调用且唯一匹配一个已知等待时记录解决凭证。提供可靠类别的源可在 `tool.completed` 提供 `requestKind`，即使请求尚未到达。未分类的完成事件不批量占用请求凭证。Hook 的本机接收时间用于暂存和诊断。Hook 与 transcript 共用工具事件身份，可靠的原生 transcript 顺序可补齐暂定工具证据，不增加同一调用的计数。缺少可靠身份的等待使用同一任务内的保守占位并标识 `ambiguous`。容量缺口显示 `requestsOverflow`。任务终态清除正在等待的请求。已读确认只更新当前客户端的提醒状态。

Bridge 可在任务帧附带新提醒。等待提醒按任务和请求身份产生稳定 ID。终态提醒按终结事件身份生成。回收通过 `alert.removed` 发布。仅发起确认的客户端看到 `alert.acknowledged`，其他订阅者收到保有同一序号的 `cursor`。普通提醒会先回收，活跃阻塞保留优先级。`alertCapacityPressure` 表示当前提醒容量完全被有优先级保护的等待占用。`alertCoverageGaps` 与 `alertsOverflow` 表示最近投影里仍未解决且缺少提醒的实时请求。插入新提醒只改变实际覆盖的请求，历史丢弃及淘汰保留在主机诊断计数。等待状态仍以任务投影为准。

1. 客户端从 `GET /v1/snapshot` 获取活动任务、提醒、Provider 状态和一致性游标。
2. `WS /v1/events?epoch=…&cursor=…` 在首次读事务固定初始边界。发送至该边界的帧标为 `delivery=replay`。
3. Bridge 在恰好到达边界时发送 `ready`，包含 `initial:true` 和此边界游标。之后的帧标为 `delivery=live`。积压后持续有新事件也不改变边界。
4. 空闲时的 `ready` 心跳带 `initial:false` 和已发送游标。Snapshot、增量和 ready 携带 Bridge 的 `referenceTime`。客户端以 `referenceTime-observedAt` 为起始年龄，并锚定自己的单调时钟。客户端仅在已应用初始边界后进入 ONLINE。重复序号无副作用，序号缺口或代次变化需要重取快照。`reset` 后关闭码为 4409，撤销授权用 4401。

状态和提醒记录可以从快照与补发恢复。实时通知候选必须来自初始边界后的 `delivery=live` 和采集 `origin=live`；Kotlin 客户端将候选及游标一起提交。候选消费、Bridge 已读和请求实际解决是独立语义。提醒回收、请求解决或候选过期会撤下派送资格，完整快照仅协调已持久化候选。尚未进入客户端原子提交的帧仍能恢复服务器记录，但补发时没有新提醒资格。未知必需事件和不支持的版本会停止连接，显式 `optional:true` 的扩展允许推进游标。

## 接口

- `GET /v1/health`、`GET /v1/capabilities` 提供健康、协议与能力。后者及显示接口需要授权。
- `POST /v1/pair` 读取 `{code,label}`，返回源主机、客户端 ID、随机凭据及权限。
- `GET /v1/tasks` 使用 `host`、`provider`、`project`、`state`、UTC `[start,end)`、`before`、`limit` 过滤。分页以开始时间和任务 ID 的倒序复合键为边界。`GET /v1/tasks/{id}` 提供详情。
- `GET /v1/statistics` 支持 `period=today|week|month|range`、IANA `zone` 和自定义区间。以任务开始时间纳入统计。执行时长累计可包含并发时间，`active` 与 `unknownOutcome` 分别表示实时观察和没有终结证据的历史任务。指标样本数标明已知覆盖，未知指标为 `null`。
- `GET /v1/alerts`、`POST /v1/alerts/{id}/ack` 查询及确认提醒。确认需要 `acknowledge`。
- `POST /v1/events` 只接受回环发布者凭据。常规上报含 `version,id,type,sessionId,turnId,time,order,data`，可含 `taskKey`。不允许自报来源或能力。较早到达的关联事件进入有界暂存，等待相同任务的开始事件；过期及淘汰产生审计计数和去重保护。`applied=false` 表示未形成新投影。

共享 Python/Kotlin 向量位于 `test-vectors/agent-v1`。

## X08E 可选项目 Git 接口

`GET /v1/health` 可返回 `hostId`。客户端在更换地址或指纹并保留凭据时，先在经过证书指纹及 SAN 验证的连接上读取该身份，核对成功后再建立有凭据连接。常规配对仍使用原有 v1 流程。

`GET /v1/projects/{projectId}/git` 需要 `observe`，只接受明确授权的项目 ID。能力字段为 `features.projectGit`。结果包含 `repositoryId`、`worktreeId`、`checkedAt`、短 `head`、可选 `branch`、`dirty`、`changed`、`staged`、`untracked`、`conflicted`、`diffAvailable`。当差异统计可用时返回 `insertions`、`deletions` 和 `binary`。修改数为查询时的跟踪变更条目，暂存数为其中已有暂存变更的条目，未跟踪和冲突单独计数。子模块内容及重命名推断未纳入。结果中的 `verification` 保持 `UNKNOWN`，Git 状态无法证明测试通过。未授权项目返回 404，当前工作区查询不可用返回 503。旧 Bridge 可继续配对、同步和读取历史，缺失的可选查询显示不可用。

### 可选提醒来源与最近结果

提醒对象可包含 provider，值为权威任务的 Provider ID。实时任务帧没有此字段时，客户端可从同帧已验证任务补全。旧快照或旧本机候选只有在可核实来源时才补全；无法辨别 Provider 且已设置 Provider 静音时，X08E 保守抑制该提醒。抑制会提交本机消费，解除静音后不会回放。

快照可包含独立的 recentResults，最多 16 条，按结束时间与稳定任务 ID 排序，只含最近 24 小时的终态任务。客户端也可从已提交的终态增量更新这个展示缓存。它不计入活动任务容量，不参与通知候选生成。跨进程恢复时保存过滤后的有界结果，重新同步后根据 Bridge 时间继续判定范围。旧 Bridge 完整快照可以省略该字段，客户端从后续终态事件逐步补充。协议版本仍为 1。
## 托管控制

托管功能默认关闭。启用后，`/v1/capabilities` 的可选 `features.managedControl` 为 true。配对的 `scopes` 保留观察协议语义。客户端通过 TLS 和既有 Bearer 身份查询 `GET /v1/control` 读取当前项目、工作区、Provider 能力和队列。快照中的 `managed` 为可选任务投影字段。定向 `host.status` 帧可携带 `controlChanged: true`，无权限受众按既有 cursor 帧推进序列。控制内容保留在 REST 权威查询。

| 接口 | 内容 |
| --- | --- |
| `GET /v1/control/tasks/{id}` | 作业状态、业务验收、授权消息和实时待处理请求 |
| `GET /v1/control/observations/{id}` | 从既有观察任务定位授权托管作业 |
| `GET /v1/control/workspaces/{id}?diff=true` | 当前 Git 信息，Diff 须额外授权 |
| `GET /v1/control/audit` | 当前权限范围内最近操作 |
| `POST /v1/control/commands` | 控制命令 |
| `GET /v1/control/receipts/{operationId}` | 同一设备当前仍授权的命令回执 |
| `GET /v1/control/receipts?before=…&limit=…` | 同一设备的授权回执，按接收顺序分页 |
| `GET /v1/control/tasks` | 按范围、状态、项目、Provider 和游标分页查询授权任务 |

每条命令包含小写规范 `operationId` 和 `action`。新操作使用 UUIDv7，内嵌时间戳，Bridge 接收窗口为三天。完整回执存在时，同一身份、同一参数仍返回原回执，参数变更返回冲突。升级前已接收的 UUIDv4 可查询或重试原操作，未见过的 UUIDv4 和窗口关闭的 UUIDv7 返回 HTTP 410。历史回收时持久化接收时钟上界，以便回拨后继续拒绝窗口已关闭的旧身份。410 表示身份失去新执行及回执核对资格，单独使用它无法确定远端是否创建任务。观察协议及旧观察客户端兼容性保持不变。

对 UUIDv7，GET 与 POST 均在已有的 `command-clock` 确认覆盖截止边界，或将新边界提交至 SQLite 后，才返回 `410 operation_window_closed`。GET 推进边界前在写事务内重查回执和保留的创建身份。POST 在写入任务或回执前提交关闭边界。清理回执与推进边界仍在同一维护事务中。边界写入或提交失败时返回暂时不可用，设备保留待核对状态。

命令入口的错误响应可附带 `admission: "notAccepted"` 和匹配的 `operationId`。这表示在授权设备的有效窗口内核对到这次接收失败及该操作没有既有回执。设备仅在本地持久化为第一次可能发送的请求收到匹配证据时释放记录。重试命中同样证据时，设备保留原命令和参数指纹，并允许切换到仅核对。该证据只描述当时的接收状态。普通 404、认证失败与暂时无法核对分别展示。只有 Bridge 确认窗口关闭后，已归档记录才允许解除重试关联。服务端不会为说明拒绝而披露无权读取的旧回执。

完整创建回执清除后，托管任务自己的创建身份仍可供原设备在当前授权下逐条查询。该证据保留至任务历史清理，与创建命令的接收窗口分开。

允许的操作包括 `create`、`cancel`、`verify`、`priority`、`interrupt`、`steer`、`decide`、`answer`、`retry`、`worktreeCreate` 和 `worktreeRemove`。设备身份、主机、目标资源和完整参数共同限定操作。审批或回答须回传作业 ID、请求 ID、指纹以及相应决定或结构化答案。

`received` 表示作业已入库，`dispatching` 表示已记录外部派送意图，`accepted` 表示 Provider 已接收或解析决定，`observed` 表示状态变更或外部效果已有确认。另有 `failed`、`expired`、`unknown`。接受中断后仍应查看执行终态。某个审批允许工具继续，工具结果通过执行链路单独观察。

请求以 Bridge 请求 ID 关联作业、执行代次、原生 ID 和类别，包含上下文指纹及 Bridge 截止时间。回复前检查实时请求和当前授权。缺失、过期、被替换及已处理请求拒绝再次决定。冷启动时，原进程的审批失效，未证实派送和正在执行的工作进入未知状态。操作者可以查询原回执，Bridge 不重放相关外部操作。

持久化用户决定后，请求继续等待原生确认，并停止接受第二个决定。Codex 原生请求结束通知或 Claude 相关工具结果可关闭对应等待；在发送或确认阶段失联时返回失败或未知，撤掉已不可操作的观察请求。没有终态证据的中断失败允许操作者重新选择控制动作。普通观察事件不含审批、回答或消息正文，消息流通过有内容授权的详情接口按需读取。

分页按创建时间和任务 ID 递减，服务器发出的 `next` 是排他边界。每次请求返回当时授权范围的 `total`，独立应用 `group`、`state`、`project` 和 `provider`。状态变化可能使记录移出筛选范围，设备按稳定 ID 打开详情。

Codex 用会话累计值之差报告轮次用量。Bridge 无法确证续接基线时只保留可归属部分，标注 `tokensPartial`。Claude 从 SDK 结果分别读取非缓存输入、输出、缓存写入和缓存读取，字段缺失时保持未知或标注部分。

最后一个等待请求失效或撤回时结算等待区间。有效期截止是已知边界，未确认的撤回只计入已观察区间并设置 `waitingPartial`。聚合统计通过 `partialWaitingSamples` 标注这些样本。撤回仍使用观察更新，原生解决通知独立处理。

## Hub 接入版本 1

- Hub 移动端以显式基地址 `https://<hub>/hub/v1/<sourceHostId>` 接入。其健康和短期配对响应在 Bridge 协议 `version: 1` 外返回 `hubVersion: 1`。源主机 ID 沿用 Bridge，Hub 客户端 ID 与上游 Bridge 客户端 ID 分别保存。
- 匹配该源的 REST 和 WSS 路由以 `/v1/` 追加在基地址后。WSS 保留源代次、源序列与初始同步边界，Hub 每个源独立观察，汇总页面无跨主机全局序列。
- `sharedHandled` 为可选 Hub 字段，由获授权客户端的快照和同步边界返回。它表示协作范围中的提醒处理证据。设备已读与真实请求状态继续来自 Bridge。
- `POST /v1/collaboration` 的 `saveTodo` 比较先前读取的修订值。关联用已共享 datasetId、清单 owner、Todo task 和 occurrence 表达。传入 `link: null` 写解除标记。冲突返回当前修订以及权威关联，客户端需再次确认才可提交。
- `GET /v1/business-events` 只对明确获授权的独立 Hub 客户端开放，返回 fnOS 安装来源和脱敏操作进度。该来源具有独立身份，不能据此推断 Provider 会话。
- Bridge 可由本机配置选择公开 `hostQueued` 聚合计数；原有 `managedQueued` 仍代表当前 Bridge 设备可见的排队任务。统计新增 `total.endedInRange` 和 `total.failedInRange`，按实际结束时间计数。历史用量仍沿用原统计时间口径。

### Hub 的工作流与回执索引

Web 工作流创建单独接受 UUIDv7。Hub 以管理员主体和创建 UUIDv7 查询持久化身份，并绑定规范化标题和步骤参数。重新提交相同参数会读取原工作流；修改参数会被拒绝。CLI/MCP 继续使用 fnOS 操作号映射。工作流创建窗口由 Hub 持久化，已登记的创建身份保留查询能力。

派送经过步骤预留、Hub 转发记录预留、可能已派送以及 Bridge 回执核对。只有 Bridge 可证明操作已接收。缺少回执时允许受授权用户核对原 UUIDv7；仍留在可派送状态时可以用原参数及原 Bridge 主体恢复该次派送。Bridge 确认的接收窗口关闭保留远端结果未知状态。Hub 本机容量回收边界返回独立的 `hub_window_closed`，无 `admission: notAccepted`，不能作为 Bridge 已拒绝原操作的证据。

Hub 对 POST 和按原身份查询的 GET 使用同一套回执归约。`create/retry + received` 并带任务 ID 证明任务已受理。`interrupt + accepted` 保留原路由，后续可转为 `observed` 或 `unknown`。`steer + accepted` 表示 Provider 已接受指令，Hub 可按需核对原任务已正常终结以及原回执仍为 `accepted`。Git 工作区身份待核对时继续保护原路由。归约按 Bridge 允许的状态转换及同状态 `updated` 证据处理迟到响应。`settled` 表示日志可按保留规则整理，任务最终执行结果仍通过源任务核对。

`expired` 是真实请求过期的权威回执，可以结束该请求的浏览器恢复记录。`archived / operator_closed_unknown` 表示管理员结束未知操作管理，原外部效果仍未知。`dispatching`、效果未确认的 `accepted`、`unknown` 和管理员关闭记录继续保留原路由。`operation_window_closed`、`hub_window_closed`、`hub_receipt_history_unavailable`、回执缺失及网络错误均保留结果不确定性。匹配的 `admission: notAccepted` 只证明该次接收失败。

Hub 保留逻辑 `operationId` 和原授权、参数绑定，并在每次实际 POST 前持久化独立的派送尝试标识。重试前撤销旧拒收的归档资格。一次派送的并发调用共享上游请求及回执落盘，迟到的拒收只在对应尝试仍为最新时参与归约。Bridge 的真实接收及终结回执仍按逻辑操作归约。派送尝试标识只在 Hub 内部使用，客户端和 Bridge 公共协议无需传递。

Android 仅在收到 Bridge 的 `410 operation_window_closed` 证据时确认本地重试窗口已关闭。管理员关闭未知操作时继续保留原日志和核对身份。

### 关联授权与历史可用性

Web 控制请求和工作流创建携带用户确认时的授权绑定。Hub 在读取项目、保存工作流和实际派送时使用相同绑定。fnOS IPC 的独立审批另外绑定源主机、Bridge 客户端、项目、工作区及任务身份。工作流本体接受 SHA-256 ID 和旧 UUID。创建 UUIDv7、fnOS 操作号以及步骤任务 ID 各自有独立语义。

POST 或 GET 获得的原回执在核对主体、源主机、Bridge 身份和参数指纹后，更新 Hub 的回执证据。收到或接受只表示录入或受理。正在派送和外部结果未知保留待核对状态。Hub 已回收的完整记录可返回 hub_receipt_history_unavailable 或 hub_window_closed，其中没有 Bridge 的 admission 证明。恢复仍沿用原操作身份。
