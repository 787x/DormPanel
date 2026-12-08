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

Bridge 在同一写事务内提交日志探测游标、已解析记录位置、任务/提醒、去重记录及发布帧。跨块记录只在读齐后归约；进程中止可以从探测前继续读取。数据库 2 迁移保留主机、配对、历史和去重凭据，并换流代次。活动租期与历史保存分开。默认活动租期 120 秒，每次实时观察续租；超过活动预算时撤下最早观察项，保留未知终结的原始证据。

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

端点 ID 用于本机连接管理。源主机 ID 用于任务与事件身份，也与授权客户端凭据绑定。每个源主机建立一条直接连接。新配置指向另一主机时须重新配对；同一主机经用户验证的地址或证书更新可以沿用设备授权。旧预览版 Android 凭据保存在原命名空间，本版本不读取或发送，须重新配对。

Android 每个主机保存独立原子快照文件。日志帧先按序归约，每次提交至多 32 帧，在磁盘写入成功后才发布该批检查点。缓存保存任务、提醒、游标及本地待消费通知。进程在提交前退出会从上一次已提交游标恢复，写入失败可观察为 CACHE_FAILED。停用和配置更换停止请求，后续同端点代次共享写入互斥边界。历史按需获取。

提醒消费者通过统一的 AgentDataSource 观察 hosts 与 updates。updates 是有界低延迟提示；持久的 pendingNotifications 是重新接入或慢消费者的读取入口。调用 consumeNotification 表示本地派送完成，独立于 Bridge 的 acknowledge 已读权限。调用方以提醒 ID 作为平台通知去重键；外部通知展示与本地提交之间没有跨系统事务。

FakeAgentRepository 使用相同协议投影，支持历史过滤和分页、详情、统计、状态切换以及本地候选和已读状态。可用完整快照和事件夹具模拟多端点。Fake 用于 UI 执行流，不模拟真实 TLS、权限撤销、发布窗口、过期清理或磁盘故障；这些由真实 Bridge Demo 或集成测试验证。

## 扩展 Adapter

继承 `Adapter`，定义来源键、文件匹配模式、能力和原始记录到事件的转换。只投影可证明的会话、轮次、事件顺序和观测事实。新日志结构有明确身份及解析规则后才启用对应能力。对新的稳定事件身份及未知状态加夹具。可以通过本机发布方式接入无需读取文件的 Adapter。Android 根据能力和协议字段消费任务；已有事件可容纳新 Provider。

托管会话、远程审批、任务控制及聚合端点属于后续阶段。第一版将业务验证保留为 `UNKNOWN`，工具输出或 Agent 结论不能直接作为用户目标的验证结果。
