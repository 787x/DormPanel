# iOS 阶段 B 验收记录

基于阶段 A（[PR #143](https://github.com/787x/DormPanel/pull/143)）实现本机 SQLite 事务存储、JSON 无损迁移、增量 WebDAV Sync v3 引擎（持久化对象缓存与分页索引）、协同服务器完整管理能力及同步中心。

## 核心交付

### 1. 本机 SQLite 事务存储与安全迁移
- 在 `DormCore` 新增零第三方依赖的 `CSQLite` + `SQLiteStore`（WAL 模式、`FULL` 同步、5 秒忙等待、嵌套 Savepoint 事务）。
- 分表管理工作区（含 `local_revision` 乐观并发版本）、已保存多连接列表、不可变 V3 对象缓存（`v3_objects`）、分页增量历史索引（`v3_index`）、冲突证据（`conflicts`）与脱敏发布日志（`publish_log`）。
- 启动迁移严格检查 `isProtectedDataAvailable`，保留原 `DormPanel.json` 不删除，事务导入后逐空间回读核验 `writer`、端点、`revision`、原始 `pending` 候选字节、`attempts` 集合及旧 `attempted` 字段；损坏文件或失败自动回滚且禁止空库覆盖；迁移完成后写入 `migrated_from_json = 1` 防止重启重复导入。
- `Domain` 移至独立串行队列，周视图投影按 `(workspaceId, localRevision, stateHash, weekStart, timeZone)` 缓存；跨窗口切换工作区时，在途同步锁定原 `workspaceId`，不会改写新选中空间。

### 2. WebDAV Sync v3 长期可靠性升级（解除 481 对象限制）
- 将单次全目录重扫升级为持久化双通道发现队列（`scan` 新目录发现与 `scopeAudit` 旧目录周期审计交替推进）+ 活跃分代刷新 + SQLite 持久化对象缓存与分页索引（`V3IndexEngine`）。
- 保留每轮 512 请求 / 64 MiB / 90 秒预算，达到预算保存游标与进度，重启后继续推进并在同步中心展示尚未完成的检查范围。
- 增量规划（`davPlan`）仅加载活跃前沿（≤ 64 tips）、本机基线与共同基线状态，支持复杂并行同代分代的自动汇聚换代（受 4 次重试预算保护）、等价前沿识别与旧分代迟到提交整合。
- **解除 WebDAV 待确认期间的本地编辑阻断**：上传前持久化 `DAVCapture`（捕获快照与版本），上传期间允许继续编辑，回读确认后通过 `davReplay` 重放后续编辑；无冲突自动保留并触发下轮同步，有冲突持久化证据并交由用户逐组选择（确认前校验 `workspaceId` 与 `localRevision`）。

### 3. 协同服务器模式完善与同步中心
- 解除 `100.93.75.119` 单一明文 HTTP 硬编码限制：默认要求 HTTPS，公网明文 HTTP 强制拦截；局域网/本地/CGNAT 私网 `http://` 在用户显式确认内网风险后放行（仍保留 iOS ATS 保护，不全局开启 `NSAllowsArbitraryLoads`）。
- 补齐服务器连接测试（`/api/health` + `/api/bootstrap` 延迟与诊断）、网络与 TLS/ATS/HTTP 分类诊断、自定义多连接管理与切换影响预览、直接创建服务器课表空间、服务器状态页、历史版本列表/差异比较/一键恢复。
- 严格遵循 `sync-server` 现有 `sessionOnly` 权限边界：已绑定设备查看与撤销、6 位配对码生成、空间重命名通过内嵌临时账号会话验证（内存持有 Cookie + CSRF，不保存密码）或浏览器 Web 管理端完成。
- 同步中心严格区分证据级别：本机已保存、候选待确认、远端回读已确认、已检查可见历史、旧历史审计完成、服务器已确认版本、其他设备接收状态未知。

## 验证记录

### Linux 本地验证（已完成）
- `node Bridge/build.mjs`：通过。
- `node Bridge/test.mjs`：领域逻辑、DPV3/3 + DPV3/4、Kotlin/Node 固定向量、多时段、作业与备忘全部通过。
- `node Bridge/rotation.mjs`：分代换代与旧分代迟到提交整合通过。
- `node Bridge/v3-scale-test.mjs`：**累计 1024 次发布（共 1038 个不可变对象，跨越 7 个 Epoch）**，稳态单轮最高 3 次请求 / 978 字节；覆盖冷启动分轮预算打断续传、目录漏列不丢见证、损坏本地缓存自愈、并行同代分代汇聚换代（Epoch 3）、迟到提交整合、上传期间并发编辑无冲突重放、冲突逐组解决（`davReplay(choice)`）与 3 分支远端并发冲突完整折叠。
- `node Bridge/server-test.mjs`：真实 `sync-server` 实例端到端验证连接测试、直接创建空间、401 凭据续期与幂等重试、历史版本列表/差异/恢复、设备令牌禁止越权、会话认证生成配对码/配对/重命名/设备列表/撤销设备（撤销后 401）以及协同服务器 ↔ WebDAV 无损往返。

### macOS GitHub Actions 验证（随 PR 触发）
- `swift test --package-path Core`（涵盖 `SQLiteStoreTests` 含不可变 `v3_receipts` 收据存活与 `DAV.quarantinePending`、`V3HistoryEngineTests` 含 18 层完整分片目录发现校验、`RecoveryTests`、`GridTests`、`TodayTests`）。
- XcodeGen 生成工程、`xcodebuild` 模拟器 Debug 构建、设备 Release 构建与未签名 IPA 打包、临时模拟器截图。

### 尚需签名真机验收项
- 设备锁屏保护（`isProtectedDataAvailable`）切换与后台 `BGAppRefreshTask` 实际调度。
- Keychain 凭据跨版本升级与真机自签证书 / 局域网权限弹窗体验。
