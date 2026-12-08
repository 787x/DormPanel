# AI 智能体基础设施

`agent-bridge` 是主机上的独立观察服务。`agent-core` 是 X08E 和 Phone 共用的 Android 库。课表、WebDAV、Todo、HA 和 Android 应用启动路径各自独立。应用只声明模块依赖，实例化和启用 Repository 由后续界面负责。

```text
Provider 日志 / Claude Hook / 本机发布者
    → 字段白名单和稳定事件身份
    → SQLite 事务（事件去重、来源游标、状态、提醒、发布序列）
    → HTTPS 快照与历史 / WSS 增量
    → AgentRepository（每个端点一条连接）
    → StateFlow + 有界本地缓存
```

Bridge 在同一写事务内提交状态和发布记录。日志读取位置也在这一事务中提交。断电或故障回滚后可重新读取同一批数据，已提交的稳定事件 ID 在正常重启后仍用于去重。原始记录只经过主机内存。任务历史、使用量及活动由已提交投影查询。快照读事务为投影及流游标建立一致边界。

## Android 接入

在自己的生命周期结束时关闭 Repository。存储构造和显式的配置、凭据读写放在 I/O dispatcher。配对材料由用户确认的主机提供。后续界面可引用以下入口。

```kotlin
val endpoint = AgentEndpoint(localEndpointId, url, certificateSha256, sourceHostId)
val objects = withContext(Dispatchers.IO) {
    val credentials = AndroidAgentCredentials(context)
    val cache = AndroidAgentCache(context)
    val credential = AgentPairing.pair(endpoint, shortLivedCode, "living-room")
    credentials.write(endpoint.endpointId, credential)
    AndroidAgentEndpoints(context).write(listOf(endpoint))
    AgentRepository(credentials, cache)
}
objects.enable(endpoint)
// 观察 objects.hosts。离开功能时调用 disable(endpoint.endpointId)。
// 所有者释放时调用 objects.close()。
```

同一端点的观察者订阅同一个 `StateFlow`。每个端点独立使用连接代次、认证和带抖动的退避。配置替换或停用取消对应读取和 WebSocket。历史、详情、统计和确认操作使用可取消的 REST 请求。运行状态中的 `current` 表示接收端已同步，任务的 `fresh` 记录 Bridge 是否在该启动周期实时观察到它，`observedRecently` 供调用方根据观察时间判定是否过期。离线的任务仍可查看上次快照。网络恢复后须收到同步边界才进入 `ONLINE`。

端点 ID 用于本机配置、连接和凭据，源主机 ID 用于任务/事件身份。未来聚合端点可在协议升级后提供多个源主机，本期每个端点验证一个源主机，同一 Repository 内每个源主机只建立一个直接连接。缓存保留至多八个投影，各投影独立保存任务、提醒确认和游标。历史页面按需读取；本地缓存放在单独的 app 私有存储。FakeAgentRepository 可载入正式快照/事件供 UI 开发。Bridge Demo 可演练完整通信与历史。

提醒消费者以持久快照中的 `alertId` 跟踪记录。短时的 `updates` 通知流有 32 项缓冲，慢订阅者可能跳过通知，重新进入时以 `hosts` 中的提醒列表为准。只把 `newLiveAlert` 当作新实时提醒候选；历史发现和订阅补发都有独立的来源标记。每个客户端的已读记录独立于本地通知 UI。

## 扩展 Adapter

继承 `Adapter`，定义来源键、文件匹配模式、能力和原始记录到事件的转换。只投影可证明的会话、轮次、事件顺序和观测事实。新日志结构有明确身份及解析规则后才启用对应能力。对新的稳定事件身份及未知状态加夹具。可以通过本机发布方式接入无需读取文件的 Adapter。Android 根据能力和协议字段消费任务；已有事件可容纳新 Provider。

托管会话、远程审批、任务控制及聚合端点属于后续阶段。第一版将业务验证保留为 `UNKNOWN`，工具输出或 Agent 结论不能直接作为用户目标的验证结果。
