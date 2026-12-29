# DormPanel 服务器协同模式 Walkthrough

## 完成内容

### 1. 独立多用户同步服务器（`sync-server/`）
- **核心与存储**：[db.mjs](file:///d:/Projects/DormPanel/sync-server/src/db.mjs)、[domain.mjs](file:///d:/Projects/DormPanel/sync-server/src/domain.mjs)、[state-ops.mjs](file:///d:/Projects/DormPanel/sync-server/src/state-ops.mjs)
  - 基于 Node.js 22+ 原生 `node:sqlite`（WAL 模式），串行事务定序，严格复用仓库既有 DPV3/4（DPXS/1 + DPXR/1）领域校验、投影、导入/导出与业务哈希逻辑。
  - 通过 [bundle-core.mjs](file:///d:/Projects/DormPanel/sync-server/scripts/bundle-core.mjs) 自动收集 32 个核心模块传递闭包，支持将 `sync-server/` 目录完全独立部署到 ECS。
- **多用户认证与配对**：[auth.mjs](file:///d:/Projects/DormPanel/sync-server/src/auth.mjs)
  - `scrypt` 加盐密码哈希、Web Session Cookie + CSRF 保护、可单台吊销的设备 Bearer Token、6 位一次性配对码（10 分钟有效）。
- **免人工弹窗字段级自动合并**：[field-merge.mjs](file:///d:/Projects/DormPanel/sync-server/src/field-merge.mjs)
  - 不同字段并发编辑无损合并；同字段冲突时课表/Todo/作业按服务端接收顺序自动覆盖并保留历史快照可一键回退，备忘录正文冲突自动保留原版本并生成「冲突副本」；并发删父/改子自动修复关联引用完整性。
- **HTTP REST API & WebSocket 实时推送**：[server.mjs](file:///d:/Projects/DormPanel/sync-server/src/server.mjs)、[ws.mjs](file:///d:/Projects/DormPanel/sync-server/src/ws.mjs)、[index.mjs](file:///d:/Projects/DormPanel/sync-server/src/index.mjs)

### 2. 全尺寸响应式 Web 应用（`sync-server/web/`）
- 入口与样式：[index.html](file:///d:/Projects/DormPanel/sync-server/web/index.html)、[manifest.json](file:///d:/Projects/DormPanel/sync-server/web/manifest.json)、[styles.css](file:///d:/Projects/DormPanel/sync-server/web/styles.css)
- 交互模块：[app.js](file:///d:/Projects/DormPanel/sync-server/web/js/app.js)、[api.js](file:///d:/Projects/DormPanel/sync-server/web/js/api.js)、[schedule-view.js](file:///d:/Projects/DormPanel/sync-server/web/js/schedule-view.js)、[productivity-view.js](file:///d:/Projects/DormPanel/sync-server/web/js/productivity-view.js)、[settings-view.js](file:///d:/Projects/DormPanel/sync-server/web/js/settings-view.js)
- 移动端（`< 768px`，iOS Safari / PWA）还原 Android Phone 版周/日课表网格、节次/时间轴切换、5天/7天切换、彩色课程卡片、底部抽屉详情编辑与底部 5-Tab 导航（课表 / Todo / 备忘 / 作业 / 管理）；平板与桌面端自适应左侧边栏与宽屏布局，支持自动/手动深浅色主题切换。

### 3. Android 端接入（`schedule-core/`，X08E & Phone 共用）
- 新增模块：[ServerSyncConfig.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ServerSyncConfig.kt)、[ServerStateJson.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ServerStateJson.kt)、[ServerFieldMerge.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ServerFieldMerge.kt)、[ServerSyncClient.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ServerSyncClient.kt)
- 集成入口：[SharedSchedulePresentation.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedSchedulePresentation.kt)、[ScheduleDatabase.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ScheduleDatabase.kt)、[SharedScheduleSync.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedScheduleSync.kt)、[SharedScheduleDialog.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedScheduleDialog.kt)
- 新增 `SharedMode.SERVER`，默认提示服务器地址 `http://100.93.75.119:8780`，支持 6 位配对码一键直连或账号密码登录；设备 Token 由 Android Keystore 加密存储；既有 WebDAV v2/v3 模式与本地数据完全保留不受影响。

### 4. ECS（`100.93.75.119`）部署脚本与文档
- 部署资产：[install-ecs.sh](file:///d:/Projects/DormPanel/sync-server/deploy/install-ecs.sh)、[dormpanel-sync.service](file:///d:/Projects/DormPanel/sync-server/deploy/dormpanel-sync.service)、[Dockerfile](file:///d:/Projects/DormPanel/sync-server/deploy/Dockerfile)、[docker-compose.yml](file:///d:/Projects/DormPanel/sync-server/deploy/docker-compose.yml)、[Caddyfile.example](file:///d:/Projects/DormPanel/sync-server/deploy/Caddyfile.example)、[nginx.conf.example](file:///d:/Projects/DormPanel/sync-server/deploy/nginx.conf.example)
- 说明文档：[sync-server-mode.md](file:///d:/Projects/DormPanel/docs/sync-server-mode.md)

---

## 实测验证结果

| 验证项 | 命令 / 环境 | 结果 |
| :--- | :--- | :--- |
| 独立核心打包 | `npm run prepare:deploy`（`sync-server/`） | PASS（打包 32 个核心模块闭包） |
| 服务端单元测试 & 并发自动合并 & 安全加固 | `npm test`（`sync-server/`） | PASS（8/8：字段级合并、跨字段不变量保护、备忘录冲突副本、删父改子解绑、长期离线 `fieldMergeStale`、多用户隔离、配对码、设备令牌作用域隔离、WS `Origin` 校验、登录限流、历史回退与 WS 推送） |
| Web UI 多视口 E2E 响应式测试 | `npm run test:e2e`（Playwright） | PASS（覆盖 `390×844` iPhone、`820×1180` iPad、`1280×800` X08E、`1440×900` 桌面，无 JS 错误、无横向溢出） |
| Android 单元测试 | `.\gradlew.bat :schedule-core:testDebugUnitTest --tests "com.dormpanel.app.schedule.ServerSyncClientTest" --tests "com.dormpanel.app.schedule.ServerSyncLiveIntegrationTest" --tests "com.dormpanel.app.schedule.SharedSchedulePresentationTest"` | PASS（JSON 编解码、非 V3 `sharedRecords` 编解码、上传期间含 `sources`/`profiles` 及时间不变量的本地新编辑重放合并、MockWebServer 与真实本地服务端同步、双向切换动作） |
| Android 双端 Debug 构建 | `.\gradlew.bat :app:assembleDebug :phone-app:assembleDebug` | PASS（X08E 与 Phone Debug APK 均构建成功） |
| GitHub Actions CI（PR #140 `20c374a`） | `gh pr checks 140` | PASS（10/10 全绿：`android`、`emulator`、`sync_server`、`fnos`、`bridge`、`ha`、`security`、`sync`、`plan`、`gate`） |

---

## 实机验收记录（2026-12-29）

### 1. X08E 正式签名 RC 构建与原位升级
- **设备**：Xiaomi Redmi 小爱触屏音箱 Pro 8（X08E，`28605/A0UH93770`，Android 9 / API 28）
- **构建产物**：`DormPanel-X08E-0.3.1-rc.2.apk`（`versionCode=27`，原位高于设备既有 `0.3.1-rc.1` / `versionCode=26`）
  - APK SHA-256：`88d9f349f1e836d9da07fdfd3c32ba076fac9b0c4da4957c282496e7c1c394d6`
  - V2 正式签名核验：`32d68b5c6ad0bfd1b87aa0d54514ef71c33838e7643eb038488af7ca2add17f7`
- **升级与启动验证**：`adb install -r` 原位覆盖安装成功；重启 `com.dormpanel.app/.MainActivity` 后截屏核验，原有卡片桌面、天气、家居控制、本地课表与既有 WebDAV 绑定均完整保留。

### 2. ECS 服务端部署与 Tailscale 互通
- **目标主机**：ECS `47.120.72.191` / Tailscale `100.93.75.119:8780`（Node.js `v22.20.0`，systemd `dormpanel-sync` 服务 `active`）
- **部署与配置**：`/opt/dormpanel-sync/src/` 已更新至 PR #140 安全与合并修复版本（`20c374a`），`PUBLIC_URL=http://100.93.75.119:8780`，保留已有 `/opt/dormpanel-sync/data/dormpanel-sync.sqlite` 数据。
- **连通性**：在局域网 OpenWrt 路由器（`192.168.1.1`，原配置已备份为 `/etc/config/firewall.bak-20261229`）开放 `tailscale` 区域与 `lan -> tailscale` 转发（`masq=1`）后，本机与 X08E 访问 `http://100.93.75.119:8780/api/health` 均正常直通（X08E ping ~51ms）。

### 3. X08E ↔ ECS 双向实时推送验收（零数据残留）
- **首次配对与无损合并上传**：
  - 在 X08E「日历与课表 → 课表管理 → 来源与同步 → 共享课表管理 → 切换到协同服务器（保留 WebDAV 绑定）」中，使用默认地址 `http://100.93.75.119:8780` + 6 位配对码（默认勾选“连接时保留并自动合并本机现有课表”）完成连接。
  - ECS 注册设备 `DormPanel X08E`（`platform: x08e`），空间「我的课表」从 `revision #1`（空白 149 B）升级至 **`revision #2`**（66,803 B，`首次上传本机课表`，`businessHash = ebad5b042aeee31c5b2142f403cb72fd333ac94b59285067703cbbd253b3b875`），X08E 状态栏显示「已连接协同服务器 · 自动合并同步」并保留「切回 WebDAV 模式（断开协同服务器）」入口。
- **方向 1（服务器 → X08E WebSocket 实时推送）**：
  - 通过 ECS HTTP API（`POST /api/spaces/:id/entries`）在周二（2026-12-29）09:00–10:30 新增测试课程「实机推送测试课」（教一 999），服务端推进至 **`revision #3`**（`businessHash = 29bd715daaf75918b7a9f4d7b50eca00ad23243cb3967219f0487808cd9aced4`）并广播 WebSocket。
  - **实测结果**：X08E 未点击任何同步按钮，2 秒内自动收到推送并刷新周课表网格，完整渲染「实机推送测试课 09:00–10:30 教一 999」及「查看 1 门」。
- **方向 2（X08E → 服务器 自动推送与干净还原）**：
  - 在 X08E 课表上直接点击「实机推送测试课」执行「删除重复课程」，不手动点击同步。
  - **实测结果**：约 2–3 秒内 X08E 自动推送至 ECS，服务端推进至 **`revision #4`**（`Android 同步`，66,803 B），`businessHash = ebad5b042aeee31c5b2142f403cb72fd333ac94b59285067703cbbd253b3b875`，**与 `revision #2` 逐字节完全一致**，无测试残留。

## 待补充实机体验（可选）
- 使用 iOS Safari 访问 `http://100.93.75.119:8780` 并添加到主屏幕体验移动端 PWA 课表 UI；
- 将 Android Phone 新版 APK 安装到实机并通过 6 位配对码加入同一空间，验证三端联合同步。
