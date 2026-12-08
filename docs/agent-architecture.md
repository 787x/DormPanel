# AI 智能体基础设施

`agent-bridge` 是主机上的独立观察服务。`agent-core` 是 X08E 和 Phone 共用的 Android 库。课表、WebDAV、Todo、HA 和 Android 应用启动路径各自独立。X08E 从正式应用入口持有并按设置启用 Repository。Phone 共享数据层。

```text
Provider 日志 / Claude Hook / 本机发布者
    → 字段白名单和稳定事件身份
    → SQLite 事务（事件去重、来源游标、状态、提醒、发布序列）
    → HTTPS 快照与历史 / WSS 增量
    → AgentRepository（每个端点一条连接）
    → StateFlow + 有界本地缓存
```

Bridge 在同一写事务内提交日志探测游标、已解析记录位置、任务/提醒、去重记录及发布帧。跨块记录只在读齐后归约；进程中止可以从探测前继续读取。数据库 4 迁移保留主机、配对、历史和去重凭据，并换流代次。活动租期与历史保存分开。实时观测在 120 秒后过期。最近投影最多 64 个未终结项，普通任务最多展示最后观察后 24 小时，含最后已知待处理请求的任务最多 72 小时。容量压力下优先回收陈旧普通任务，并限制陈旧等待挤占新任务。重启恢复最近投影为 STALE，历史查询仍保存最后已知执行状态和明确的终结证据。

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

同一端点的观察者订阅同一个 `StateFlow`。每个端点独立使用连接代次、认证和带抖动的退避。配置替换或停用取消对应读取和 WebSocket。历史、详情、统计和确认操作使用可取消的 REST 请求。运行状态中的 `current` 表示接收端已同步，任务的 `state` 是最后已知状态，`observation` 与 `observedRecently()` 表达近期观察证据。`tasks` 含近期活动及陈旧未终结项，`waitingTasks` 派生最后已知等待。原始时间戳用于历史和统计。在线年龄从 Bridge 同一时钟的 `referenceTime` 与 `observedAt` 的差值开始，用接收端单调时钟继续累计，离线仍会增长。缓存恢复不保存进程的时间锚点，同步后才能重新建立。离线的任务仍可查看上次快照。网络恢复后须收到同步边界才进入 `ONLINE`。

端点 ID 用于本机连接管理。源主机 ID 用于任务与事件身份，也与授权客户端凭据绑定。每个源主机建立一条直接连接。新配置指向另一主机时须重新配对；同一主机经用户验证的地址或证书更新可以沿用设备授权。旧预览版 Android 凭据保存在原命名空间，本版本不读取或发送，须重新配对。

Android 每个主机保存独立原子快照文件。日志帧先按序归约，每次提交至多 32 帧，在磁盘写入成功后才发布该批检查点。缓存保存任务、提醒、游标及本地待消费通知。进程在提交前退出会从上一次已提交游标恢复，写入失败可观察为 CACHE_FAILED。停用和配置更换停止请求，后续同端点代次共享写入互斥边界。历史按需获取。

提醒消费者通过统一的 AgentDataSource 观察 hosts 与 updates。`newLiveAlert` 表示同一批次最终提交后仍可派送的新候选，批内解决、回收、过期或替换会取消这一资格。异步消费时重新读取最新 host 候选。updates 是有界低延迟提示。候选、游标和状态一起持久化。消费者使用 `AgentHostState.notificationCandidates()` 读取当前经时效和权威状态过滤的候选。恢复或替换快照时对齐 Bridge 记录和仍待处理的请求。普通完成/取消保留 5 分钟且最多占 96 项，重要候选保留 30 分钟，总容量 128。释放容量会清除当前本地溢出，`notificationDiscards` 保留累计过期、淘汰和拒收计数。调用 consumeNotification 表示本地派送完成，独立于 Bridge 的 acknowledge 已读权限。调用方以提醒 ID 作为平台通知去重键；外部通知展示与本地提交之间没有跨系统事务。

FakeAgentRepository 使用相同协议投影，支持历史过滤和分页、详情、统计、状态切换以及本地候选和已读状态。可用完整快照和事件夹具模拟多端点。Fake 支持可控墙钟及单调时钟，用相同时间锚点和观测年龄统计活动任务。Fake 用于 UI 执行流，不模拟真实 TLS、权限撤销、发布窗口、过期清理或磁盘故障；这些由真实 Bridge Demo 或集成测试验证。

## 扩展 Adapter

继承 `Adapter`，定义来源键、文件匹配模式、能力和原始记录到事件的转换。只投影可证明的会话、轮次、事件顺序和观测事实。新日志结构有明确身份及解析规则后才启用对应能力。对新的稳定事件身份及未知状态加夹具。可以通过本机发布方式接入无需读取文件的 Adapter。Android 根据能力和协议字段消费任务；已有事件可容纳新 Provider。

托管会话、远程审批、任务控制及聚合端点属于后续阶段。第一版将业务验证保留为 `UNKNOWN`，工具输出或 Agent 结论不能直接作为用户目标的验证结果。

## X08E 运行时

`DashboardViewModel` 持有一个 `AgentController`，共用一份数据源和设置投影。启用的已配对主机才打开连接。卡片、灵动岛与中心订阅生命周期可见状态，数据新鲜度使用 Core 的单调时钟锚点。项目、历史、统计与 Git 在用户打开时查询，统一进程内统计缓存避免每张卡片重复发起相同查询。

本机连接配置及展示设置在同一端点偏好文件提交。新配对先写完整的新 Keystore 槽，再切换配置引用，旧槽在断开后清理；启动时重试已失去引用的旧槽清理。门户只提交公开连接材料，确认后以设备端当前版本执行。

提醒的唯一发现来源是已同步主机的权威候选。共享呈现器按重要程度和主机轮换选择下一组，普通完成事件等待一个短窗口后最多合并八条。仅开启视觉渠道时，遮挡、失焦或编辑会等待实际绘制，候选在等待时不落已派送标记。黑屏或勿扰可按设置抑制，后台可使用用户独立启用的渠道。屏幕上的一组提醒以已绘制为呈现边界，随后写入有界去重记录并消费；系统通知和声音先写去重记录再触发外部效果。进程崩溃可能漏掉一次外部效果或重现一帧视觉提示。候选消费、用户消除和 Bridge 已读是独立动作。

去重记录用持久插入顺序而非墙钟保留，容量为 8192，仍有候选的已写记录在清理时受保护。失败的候选单独退避，不阻塞其他主机。撤销通知时核对绑定和实际等待请求。普通结果通知限时留存。

统计以端点绑定、查询、系统时区和相对周期起点区分缓存。可见的综合卡片共享统计请求，同一主机的变化在最小 20 秒的窗口后合并刷新。日期、时区、连接、权限和恢复可见均会重新核对缓存，离线结果标记其覆盖区间。停用、解绑与重新配对令旧查询代次失效；普通离线保留合法最后数据。
