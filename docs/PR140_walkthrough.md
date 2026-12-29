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

| 验证项 | 命令 | 结果 |
| :--- | :--- | :--- |
| 独立核心打包 | `npm run prepare:deploy`（`sync-server/`） | PASS（打包 32 个核心模块闭包） |
| 服务端单元测试 & 并发自动合并 | `npm test`（`sync-server/`） | PASS（3/3：字段级合并、备忘录冲突副本、删父改子解绑、多用户隔离、配对码、并发同步、历史回退、WS 推送） |
| Web UI 多视口 E2E 响应式测试 | `npm run test:e2e`（Playwright） | PASS（覆盖 `390×844` iPhone、`820×1180` iPad、`1280×800` X08E、`1440×900` 桌面，无 JS 错误、无横向溢出） |
| Android 单元测试 | `.\gradlew.bat :schedule-core:testDebugUnitTest --tests "com.dormpanel.app.schedule.ServerSyncClientTest"` | PASS（JSON 编解码、上传期间本地新编辑重放合并、MockWebServer 配对与同步） |
| Android 双端 APK 构建 | `.\gradlew.bat :app:assembleDebug :phone-app:assembleDebug` | PASS（X08E 与 Phone Debug APK 均构建成功） |

## 尚未执行的实机验收（待你部署后验证）
- 在 `100.93.75.119` ECS 上运行 `sudo bash sync-server/deploy/install-ecs.sh`（或 `docker compose up -d --build`）启动服务并完成管理员初始化；
- 使用 iOS Safari 访问 `http://100.93.75.119:8780` 并添加到主屏幕体验移动端 UI；
- 将最新构建的 X08E / Phone APK 安装到实机，通过网页生成的 6 位配对码直连并实测三端实时同步与离线自动合并。
