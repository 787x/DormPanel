# AI 多端候选验收

本轮由一个 PR 交付。候选包用于隔离验证，公开版本与正式签名沿用仓库发布流程。

## 构建

| 产物 | 构建及验证环境 |
| --- | --- |
| X08E、Phone 测试 APK | Android 构建任务 `:app:assembleX08eTest` 与 `:phone-app:assembleX08eTest`。签名验证使用隔离测试身份 |
| fnOS FPK | 官方 fnpack 构建，`verify-package.mjs` 对包内 66 个源码文件和运行依赖布局验证。测试清单版本 0.8.4，保持既有安装身份 |
| HA ZIP | 既有构建脚本生成，逐项对照集成文件与 SHA-256 |
| Windows x64 ZIP | PyInstaller 使用 CPython 3.12.14 打包，包含 CLI、管理窗口与托盘 |
| Linux / macOS wheel 与脚本 | 通用 `py3-none-any` wheel，依赖版本与哈希来自 `uv.lock`。Linux x86_64 与 CPython 3.14.4 已实测 |

产品构建源码提交为 `2c780b84507f3f67e5a7e8f188ba4f3a31c09b24`。Windows 便携包由提交 `713438a` 重新构建，补入 CPython 与第三方许可证。所有本地产物可使用同目录的 `SHA256SUMS.txt` 复核。

## 已验证

- **Bridge 与 Agent Core**：Bridge 共 73 项测试通过，Agent Core 共 13 项 JVM 单测通过。物理 API 28 分别经直连和 Hub 运行两项测试，覆盖 Keystore、TLS、提醒恢复、独立确认与拒绝主机身份不匹配的路由。
- **Phone**：API 37 模拟器使用正式入口，完成 TLS 配对与重新打开后的状态同步、系统通知授权与拒绝降级、离开页面后显式后台监控与用户停止。已将 AI 近期任务小组件添加到桌面，并验证点按进入对应应用页面。
- **真实 Codex**：Phone 从正式队列入口创建任务，Codex CLI 0.152.0 完成一轮，Bridge 账本仅增加唯一对应作业。另一轮在 Phone 打开真实权限请求并拒绝，Bridge 记录 `resolved / deny`，隔离工作区没有生成目标文件。
- **Hub 与 Web**：两个逻辑独立的真实 HTTPS/WSS Bridge 使用确定性 Provider。验证响应丢失后重开 Hub 仍核对同一 UUIDv7、不同主体不能查看未共享任务、跨主机步骤经过人工验收才派送、移动客户端撤销立即断流，以及旧 Todo 修订无法复活已解除关联。浏览器通过隔离 HTTPS 网关打开正式 Web 导航和执行观察配对。Phone API 37 正式入口通过 Hub 配对并读到原 Bridge 状态。
- **fnOS 升级**：通过指定测试机应用中心将 0.8.1 原位更新至 0.8.3，再更新至测试清单版本 0.8.4。应用保持运行。升级前后，安装身份文件、课程目录和业务 CLI/MCP 账本哈希一致。两个 Unix Socket 保留 `0600` 包用户权限。
- **CLI / MCP**：既有 AgentService 专项与新增双 Bridge 集成合计 30 项通过，另有 2 项外部业务夹具跳过。已升级 FPK 的 CLI 与独立 MCP stdio 各发现 16 个 AI 工具，默认权限为只读。独立管理员批准、原操作号解析、禁用 Hub 时的隔离行为均有实际请求证据。
- **Home Assistant**：27 项 Python 测试通过。Home Assistant Core 2026.9.3 在隔离环境中通过配置选项配对真 TLS Bridge，注册稳定来源实体。实时事件触发实际 HA 自动化并将测试用 `input_boolean` 打开，随后卸载集成。既有设备链路的独立 Core 回归也通过，覆盖 24 个原有实体、真实服务调用、设备隔离及 HA 重启。语音组件缺少 WSL 构建依赖，其启动错误不影响上述用例。
- **Windows 与 Linux**：从 ZIP 解压运行 Bridge 并通过 HTTPS 访问。更换程序后，Windows 保留原主机身份、证书和客户端配对，撤销后快照返回 401。管理窗口实际启停隔离进程。Linux wheel 原位更换通过，systemd 用户实例启动、重启及停止均已实测。

## 验收边界

- 当前环境缺少 Android 正式签名口令。候选 APK 使用独立测试包身份，正式签名原位升级尚无证据。
- 当前环境没有 macOS 与可用的 Claude SDK 凭据。LaunchAgent、真实 Claude 请求与 Codex → Claude → Todo 全链路仍待验证。Windows 托盘、登录自启及卸载保留数据尚无完整的干净 Windows 验收。
- X08E Wi-Fi 无 ADB 转发直连、黑屏与勿扰组合、小米系统顶部手势和生产设备原位升级尚未完整验收。两项 fnOS 业务外部夹具不计为本轮通过。

## PR #125 审查修复验收

| 产物 | 构建源码 | SHA-256 |
| --- | --- | --- |
| Phone 测试 APK | 2400654aba39bbd0d8e4ae400cb46205d1699391 | 28dc5ceb7eaae3f6ab418ffc23058d847a3ca35c2057f98f0656f197a5678d31 |
| X08E 测试 APK | a3e55f369d32bc86d24c7a8bcdbff6e5bbed3f8e | 73fcfb3a1fad4ceae12ad099d2d1dd5ccf0b694939f0109de41ddd56a91cab92 |
| fnOS FPK | 6473a97240f771ded13dc6a45e68cbe81494b44b | 5c1d8c8e8a42ce2448f725fb8428e4cfa2366e9a2fb077a0e676a9fe95bbe874 |

- Phone 与 X08E 测试 APK 构建通过。Phone 89 项 JVM 用例通过；API 37 模拟器用真实 Bridge 确认候选入库后、派送协调器尚未启动时可以恢复系统通知，并确认静音候选被消费。另一个 API 37 用例使用真实本机 Productivity 存储，丢弃一次保存结果后重开存储，核对 Todo 和备忘未重复写入、用户编辑得以保留、新用途可以独立保存。物理 X08E API 28 独立测试包通过 2 项 Keystore 与真实 TLS 提醒恢复测试。
- Agent Core JVM 13 项中通过 12 项；两次运行均在 Bridge 重启后的等待超时。另用独立检出复跑审查基线 51a4832，同样在检查点 20 停在 OFFLINE，游标为 20。
- fnOS Agent 与 Hub 通过 30 项，2 项依赖外部业务夹具而跳过。双 Bridge 验证步骤预留后、转发记录落盘后、请求发出前、Bridge 接收后响应丢失及回执已取得但步骤尚未保存的恢复。按原 UUIDv7 及真实任务数核对。还覆盖 34 次归档后继续创建、旧回执归档后查询、本机时间回拨边界、原 Host ID 更换地址和证书、拒绝陌生 Host ID 及 Todo 旧修订。
- Edge 通过隔离 HTTPS 管理入口验证自动观察同步、等待请求、新状态下保留打开的草稿、提交后响应丢失、刷新后按原浏览器索引恢复唯一工作流，以及上游授权撤销后关闭已打开的审批并清除参数。fnOS 实际 Writer、CLI/MCP、重复期次及效率页面回归另通过 17 项。FPK 用官方 fnpack 构建，逐项核对包内 66 个源码文件及权限、网关和依赖布局。
- 本轮实机范围没有覆盖全部通知权限和缓存故障组合、全部 Web 特权详情和迟到响应组合、三端共享 Todo 的真实数据集端到端与共享保存回执中断后的远端同步。保留前轮原位升级和其余平台证据的原源码标记。
## PR #125 第二轮审查验收

| 产物 | 构建源码 | SHA-256 |
| --- | --- | --- |
| Phone 测试 APK | c0328b3129d0280c5a0422859fe009bd00df3e3a | e272f7655970bdda56d4ede262acb8363fcd8076ebf9c49f887d7f71551c1f80 |
| X08E 测试 APK | c0328b3129d0280c5a0422859fe009bd00df3e3a | d15b1cb76f65b35b64a5bb3fc00d3ed03a1aea3a325976fd8642e25e4e24a64d |
| fnOS FPK | 40292c6def1e9d0ce70fb1dbf1807dc42039ad25 | e8e9ce661daed88c239c8c11624005300dc9bc5dab7e7fa64a41e72cc2bc16ae |

- Agent Core JVM 13 项全部通过。重启追踪捕获旧 WSS 的连接重置、监听未就绪时的拒绝，以及新代次要求全量同步后首次 HTTPS 请求的读写重置。收集器重连前清理对应主机的空闲连接池。真实重启用例使用独立认证快照核对新 epoch，随后验证 Repository 权威同步、历史提醒不重发、后续实时事件、撤权和端点替换。原等待预算及 TLS 核验保留。
- Android 定向构建通过。Phone JVM 89 项、API 37 模拟器通知和本机 Todo 保存各 1 项、物理 X08E API 28 两项 Keystore 和真实 TLS 提醒测试通过。
- fnOS 组合验证 47 项通过、2 项外部夹具跳过。真实双 Bridge 验证工作流读取授权过程中换绑、IPC 批准之前及消费之后换绑、双主机审批绑定、首次 GET 归约落盘失败与重试、换绑后的迟到 POST、Hub 重开及归档失败。实际 CLI 和 MCP stdio 使用创建返回的 ID 查询活动和归档记录，旧 UUID 可查询。缩小预算和推进时钟后验证回收不重新开放窗口，未知操作继续保留。最终字节预算提交另复跑双 Bridge 专项通过。
- Edge 实际 HTTPS 页面验证实时刷新保留草稿、旧授权表单换绑后被拒绝、上游撤权后清除审批、工作流保存响应丢失及刷新恢复、从 Writer Todo 创建任务后丢失响应、恢复共享关系及共享写入响应丢失后的重复核对。保持实际 Agent 任务仅一条。双 Bridge 用例结合隔离 DPV3/4 Writer 验证删除 Todo 或清单、期次推进、切换数据集以及 Agent 不可用时的受控清理，解除后的旧修订被拒绝。
- 官方 fnpack 生成 FPK 0.8.3，核对 66 个源码文件。此轮候选没有在 NAS 上重新执行原位升级。真实 Claude、macOS、正式签名 Android 升级、干净 Windows 安装及 X08E 厂商系统专项沿用前一节边界。

## PR #125 第三轮审查验收

| 产物 | 构建源码 | SHA-256 |
| --- | --- | --- |
| fnOS FPK 0.8.3 | 3a20e77ff5cfa797e407063522df1bee6c576783 | cc768e17ab9e8ba7b25b8d08677fd01546f1490edaa938c935426afd2149fbe9 |
| Phone 测试 APK | 2a7f07454c8704a7d3535baec28166bda8ed7dfc | b16679fe2bd64b0005e73c6231b84d94466f04eabc4b01d9050cd4ca316ed9b6 |
| X08E 测试 APK | 2a7f07454c8704a7d3535baec28166bda8ed7dfc | 81b1adafac5b500f0bc3bd06a74c6b283e57b53a03c56fedffbdea8e9e15c5db |

- 真实 HTTPS/WSS Bridge 3 项专项通过。确定性 Provider 验证 `interrupt + accepted` 在接收窗口关闭、归档压力和 Hub 重启下保留路由，后续进入 `observed` 时可回收，进入 `unknown` 或管理员结束核对时继续受保护。真实 Bridge 权限请求进入 `expired` 后可归档，旧请求无法再次提交。停放步骤恢复真实任务身份后先维持保护，取得终态证据后才解除。归档索引写入失败后旧版本仍可读，后续取消步骤保持取消，旧创建身份不可重放。
- 观察专项验证普通离线缓存、真实 HTTPS 401 和 WSS 4401，以及撤权后迟到快照无法重新发布。注入撤权及快照落盘失败后重启仍不展示旧数据。仅观察重新配对后恢复同步，原个人授权保持有效。
- 隔离 HTTPS Edge 通过正式入口验证撤权清除任务、重配恢复、过期回执结束待核对状态，以及控制响应丢失和换绑后查看原操作。第二个标签页停止并解除本地恢复。退出 Edge 并重开同一测试配置后，相同参数仍提示原操作可能已经执行，取消确认未创建重复任务，独立任务可正常创建。已核对创建回执且待关联时，从同一 Todo 再次提交复用原任务。关联写入丢回执后仍可按该任务恢复。
- fnOS AgentService、实际 CLI/MCP stdio、Todo Writer 和效率 Web 回归 46 项通过、2 项依赖外部业务夹具而跳过。JavaScript 静态语法检查通过。官方 fnpack 构建通过，包内容校验覆盖 67 个源码文件及权限、依赖布局。现有依赖 `fast-xml-parser` 的 npm 审计报告仍有一项中等发现。
- Agent Core JVM 14 项通过，含真实 Bridge 重启及 Android 对管理员关闭与接收窗口关闭的归约。Phone JVM 89 项通过。API 28 X08E 配置模拟器通过 2 项 Android AtomicFile 日志与归档保护测试。Phone 和 X08E 调试候选构建通过。
- 本轮没有重装 NAS 候选或复跑物理设备。Edge 已验证跨标签页和跨浏览器进程的索引持久化，同时写入的故障组合及手动放弃 Todo 恢复未单独复跑。真实 Claude、macOS、正式 Android 签名升级、干净 Windows 安装及部分 X08E 厂商系统仍沿用前轮待验收范围。

## PR #125 最终审查验收

| 产物 | 构建源码 | SHA-256 |
| --- | --- | --- |
| fnOS FPK 0.8.3 | e83a4cdbd89b6d3b6fb03acb9bb896dbbd8b2b66 | 7afe1175af5228422000c3307a4485f83fc078b003acf937218d93b50f239cf8 |

- Hub 专项 5 项通过。真实 Bridge 首次拒收中断请求，Provider 就绪后接收相同 UUIDv7、参数指纹及客户端身份的重试。故障注入覆盖回执落盘前的并发调用、重试落盘失败、迟到拒收、重试响应丢失、Hub 重开及闭窗后的归档压力。Provider 实际收到一次中断。原路由经 GET 恢复 `accepted`，取得 `observed` 后才回收。最新拒收可归档，旧格式拒收及存在此前未确认派送的记录继续保留。
- 工作流、真实 CLI/MCP、过期回执、未知结果、管理员结束未知核对和观察撤权专项通过。fnOS 业务及效率 Web 回归 46 项通过，2 项依赖外部业务夹具而跳过。JavaScript 静态检查与官方 fnpack 构建通过，核对包内 67 个源码文件。构建时 npm 仍报告既有依赖的一项中等发现。
- HTTPS Edge 实际入口回归通过，覆盖原操作核对、两个标签页的恢复索引、重启浏览器后的停止及解除保护、Todo 创建与关联响应丢失，以及观察撤权和重新配对。
- Phone 和 X08E 继续使用第三轮记录的同一候选。本轮未重新安装 NAS 候选，也未重做 Android、HA 或桌面部署验收。真实 Claude、macOS、正式 Android 签名升级、干净 Windows 安装及部分 X08E 厂商环境仍按发布阶段验收。
