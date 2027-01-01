# 阶段 E · WebDAV 同步可靠性与恢复

[PR #147](https://github.com/787x/DormPanel/pull/147) 基于 `b40b435`。按[当前提交的检查](https://github.com/787x/DormPanel/pull/147/checks)核对自动化结果。维持 1.0 RC，签名安装、真机长时运行和完整跨端验收仍待完成。

## 数据保护与升级

| 场景 | 持久化边界和恢复方式 |
|---|---|
| 三个远端分支与本机修改同一字段 | 旧实现一次选择即可返回 PUBLISH。现在按远端比较轮次和本机比较分别取决策。发现下一组冲突就暂停，前序选择连同固定输入写入新记录。窗口按记录 ID 重建，旧窗口即使版本号相同也不能覆盖新决定。 |
| 上传回执或拉取期间继续编辑 | DormCore 对最新快照重放，提交时再检查连接、候选和修订号。新基线、业务状态、候选清理与冲突行共用 SQLite 事务。提交前中断保留原候选，提交后只需处理剩余冲突。 |
| PUT 结果不确定 | 先持久化尝试路径。重开后先 GET，确认逐字节相同才推进。已尝试路径返回 404 时停止，保留候选，禁止盲重传。 |
| 冲突期间再次编辑 | 旧决策被拒绝。重新检查已确认的回执时保留原 capture 和远端快照，重新比较最新本机状态。尚未发布的合并可重新扫描。数据库失败保留原记录。 |
| 历史审计 | 每连接使用独立的 readbackV2 游标。新一轮在首次 GET 前写入起点和上限，每次核验成功后才推进。新对象超出上轮范围时撤销完成状态，损坏对象修复后从失败位置继续。完成仅表示核对过当前已知对象。 |

不改变 DPV3 字节格式、数据库表结构或凭据。旧审计标记不能证明本轮完整性，首次主动审计从头开始。旧版无分轮标识的合并冲突应使用“重新检查冲突”重新规划；缺少 capture 的旧候选停止发布，保留证据并先备份本机。回退前保留数据库及 WAL 的一致快照，避免在有待决冲突或未确认候选时降级到旧处理逻辑。

## 自动化证据

完整运行命令见[路线图](ios-roadmap.md)。测试使用临时目录和虚构数据。

- Linux Swift 6.1.2 本地运行 26 项 XCTest 通过。真实 SQLite WAL 覆盖 SQLITE_FULL、触发器中断、同版本过期窗口、重开后继续冲突决策和审计。子进程在事务提交前后分别收到 SIGKILL，父进程重开数据库核对候选、尝试路径、基线和冲突。超时、重复 404 和错误回读用可替换传输模拟。Linux 不编译依赖 Apple 安全框架的备份及 Stage C 测试，macOS 运行完整包。
- Node 24 本地通过领域、阶段 C、阶段 E、换代、1024 提交及协同服务器测试。阶段 E 覆盖两种格式、不同输入顺序、三个远端值及本机值，解码发布字节验证最终字段。服务器用例检查令牌换新后同一 mutation 的幂等回执。
- `bash stage-e-interop.sh --local` 在临时回环 WebDAV 服务验证 iOS Bridge、fnOS V3Engine 的两种格式及冲突决策。CI 去掉该参数，插入 Android JVM 的 V3WebDavStore、V3Engine 换代和编辑，再投递旧分代离线提交。fnOS 使用测试传输和生产目录解析器，保持正式端点的回环地址限制。此项只覆盖引擎和协议，未运行三台设备 UI。

## 构建与故障复核

- [ed33ff3 的 iOS CI](https://github.com/787x/DormPanel/actions/runs/53005214482) 通过 macOS DormCore、模拟器、设备 Release、组件校验和截图。Xcode 16.4 构建的合并提交为 `ffd87ce`，与 PR 分支提交的 Git 树一致。未签名 IPA 的 SHA-256 为 `ef907881bade559a4168154d097b696346d35c0d57c3ba7aeb598f650b8061af`。该记录仅用于复核此前产物，最终候选需另行记录。
- 抽查发现同时安装 fnOS 依赖时 esbuild 会重复打包日期库。固定从 iOS 锁文件解析共享依赖后，在隔离目录分别以仅 iOS 依赖、完整工作区依赖构建，两份 Domain.js 与上面 IPA 中的文件逐字节一致。Linux CI 使用 cmp 持续检查。
- Android 共享模块的中断上传测试先等待 MockWebServer 记录收到的请求，再断言只收到一个带条件头的 PUT。等待有五秒上限，未改变 Android 生产代码或重试策略。
- 本地额外重复了 20 轮恢复测试、10 轮随机分支决策测试。临时 Linux 程序使用 App 的 Swift davSync 和真实 SQLite，替换钥匙串与 JavaScriptCore，验证两轮远端决策、一轮本机决策和另一客户端回读。该检查未覆盖 SwiftUI。
- 检查 `9b4fc7a` 的六张模拟器截图时发现 iPhone 深色截图仍为浅色、iPad 大字号截图只有系统栏。增加内容区亮度和着色像素检查，只有预期外观与课表内容同时出现才保存，等待超限则失败。对旧样本复测，四张有效画面通过，两张异常画面被拒绝。此项不能验证布局细节或真机交互。

## 同一候选提交的放行清单

- [ ] 记录 PR 最终 SHA、iOS 工作流、Android 及 fnOS 检查链接、Xcode 版本、候选包哈希与签名安装结果。不同 SHA 的产物分开记录。
- [ ] [A](ios-stage-a.md) 在 iPad 两个窗口分别处理同一冲突，核对每轮展示值、选择重置、旧窗口拒绝和重新打开的结果。
- [ ] [B](ios-stage-b.md) 使用隔离 WebDAV 目录、签名 iOS、Android Phone 和 fnOS 重跑双格式。分断网、PUT 成功丢响应、回执时强退、重启后编辑、旧对象损坏、磁盘满逐项核对版本和业务身份。记录设备型号、系统、网络、步骤、回读次数和脱敏结果。
- [ ] [C](ios-stage-c.md) 复验加密备份、空库恢复、共享记录与本地覆盖，确认恢复副本没有沿用原连接或发布候选。
- [ ] [D](ios-stage-d.md) 复验升级安装、App Group、Widget、通知、锁屏、实时活动、性能和长时耗电，分开记录签名测试与公开发布。

## 后续可靠性与工程化加固

针对阶段 E 代码审查发现的长历史冷加入、换代边界与工程测试缺口，追加以下修复并接入 CI：

- **长历史冷加入断点续跑**：`SQLiteStore`（schema v3）新增 `v3_staging` 暂存表，`V3IndexEngine` 持久化验证栈（`control:walk` / `stack:*` / `visiting:*`），`DAVSyncRunner` 落盘暂存已下载对象，单轮预算中断或重启后无缝续跑、零重复下载，消除 >500 提交冷加入活锁与内存堆积。
- **WebDAV v3 换代与前向兼容对齐**：`dav.js` 的 `ROTATE` 检查点改用 `carrierCommonState`（`common(parents)`）与 `davVerifyObject`/Android/fnOS 校验一致；分代容量 `>= 160` 遇同代冲突分支时按 `resolveSourceFirst` 先解冲突再换代；`entry.js` 与 `dav.js` 补齐 `sharedRegistry.writable(...)` 与未知可选共享记录只读保护。
- **生产同步引擎进入 `DormCore` 单测**：将 `DAVSyncRunner` 与 `ServerSyncRunner` 从 `App/Network.swift` 抽离到 `DormCore` 并以可替换传输层驱动真实 SQLite 回归测试（深链冷加入断点续跑、PUT 超时/404 防重传、协同服务器幂等重试与并发回放、切换连接防覆盖）。
- **边界与资源清理**：`V3IndexEngine.activeEpochs()` 按分代数排序、`isAncestor` 改用直接有界 BFS 避免 criss-cross 误抛；移除 WebDAV 连接清理孤儿缓存、已解决冲突自动压缩并裁剪、`ConflictReview` 异步解冲突、应急副本改走事务 `duplicateWorkspace`、`EndpointPolicy` 统一要求内网 HTTP 显式确认、后台刷新覆盖全部云端工作区。

