# DormPanel 服务器协同模式实施计划

## Goal Description

在保留现有纯 WebDAV Sync v3（DPV3/3、DPV3/4）无服务器模式的基础上，新增**服务器协同模式（Server-Coordinated Sync）**，目标部署在 ECS 服务器 `100.93.75.119` 上，解决纯 WebDAV 模式下协议层并发分叉、上传不确定恢复以及高频人工冲突弹窗的痛点，并提供面向 iOS、Android、平板与桌面的响应式 Web 客户端。

核心交付目标：
1. **独立轻量多用户同步服务器（`sync-server/`）**：基于 Node.js 22+ 与内置 SQLite，复用仓库既有 DPV3/4（DPXS/1 + DPXR/1）业务校验与投影规则；支持多用户账号密码登录、独立课表空间、配对码/二维码快速连接、WebSocket 实时推送、全量历史版本与一键回退。
2. **零打断自动合并引擎**：服务端串行定序（SQLite 事务 + 递增 `revision` 乐观锁），采用**字段级三方自动合并**；仅当离线并发修改同一字段时，课表/Todo/作业等按服务端接收顺序自动覆盖并保留历史快照可随时一键回退，备忘录正文自动生成冲突副本，不再阻塞同步或弹出繁琐冲突窗。
3. **全尺寸响应式 Web 应用（PWA 友好）**：覆盖课表（周/日视图、节次/时间轴、5天/7天、彩色课程卡片、编辑、颜色、学期/调休、ICS/CSV/XLS 导入导出）、共享效率（Todo、备忘、作业/考试）、历史版本回退与设备/空间管理。移动端布局与交互贴近 Android Phone 版（[TimetableActivity.kt](file:///d:/Projects/DormPanel/phone-app/src/main/java/com/dormpanel/phone/TimetableActivity.kt) / [PhoneWeekView.kt](file:///d:/Projects/DormPanel/phone-app/src/main/java/com/dormpanel/phone/PhoneWeekView.kt) / [CourseCard.kt](file:///d:/Projects/DormPanel/phone-app/src/main/java/com/dormpanel/phone/CourseCard.kt)），方便 iOS Safari / 添加到主屏幕使用，平板与桌面端自适应多栏布局。
4. **Android 客户端接入（`schedule-core/`）**：X08E 与 Phone 共享 `SharedMode.SERVER`，支持直观的服务器连接与空间切换、离线优先本地持久保存、实时推送同步与断线重连，同时完全保留既有 WebDAV v2/v3 数据与绑定。
5. **ECS 部署包与脚手架（`sync-server/deploy/`）**：提供面向 `100.93.75.119` 的一键安装/配置脚本、systemd 服务文件、Docker Compose 及 Nginx/Caddy 反代模板，完成代码与验证后由你直接在 ECS 上启动。

---

## User Review Required

> [!IMPORTANT]
> **与现有 WebDAV v3 的兼容性与切换边界**
> - 服务器协同模式为**独立新增模式（`SharedMode.SERVER`）**，不会自动修改或清除已有的 WebDAV v2/v3 绑定、本地 Room 数据库或远端 WebDAV 目录。
> - 客户端在“未绑定”状态可直接连接 ECS 服务器，选择“将本机现有课表上传创建新空间”或“加入服务器已有空间”；已绑定 WebDAV v3 的设备需显式解绑/切换（保留原本地与远端数据）。

> [!NOTE]
> **多用户注册与安全边界**
> - 首次启动服务端时通过环境变量或首次引导页创建初始管理员账号；默认关闭开放自助注册（管理员可在 Web 管理页新建用户、重置密码，或按需开启“允许邀请码注册 / 开放注册”），避免暴露在 `100.93.75.119` 时被任意注册。
> - 密码使用 Node.js 内置 `crypto.scrypt` 加盐哈希；Web 端使用 `HttpOnly + SameSite=Lax` Session Cookie + CSRF 保护；Android 设备使用独立签发、可单台吊销的 Bearer Device Token（Android 端复用现有 Keystore 加密存储）。
> - 若 `100.93.75.119` 仅内网/Tailscale 访问，支持 HTTP 直连；若公网暴露，部署包内附带 Caddy/Nginx HTTPS 反代模板。

> [!NOTE]
> **X08E（Android 9 / 2 GB RAM / 1280×800）低资源约束**
> - 遵循 [AGENTS.md](file:///d:/Projects/DormPanel/AGENTS.md)：Android 端只在 Activity 可见或有待发变更时维持轻量 WebSocket（低频心跳），后台依赖既有 `ScheduleSyncJobs` 按需同步；不引入持续动画或高频轮询；断网或服务器不可用时，本地课表、Todo、备忘与作业完全正常读写。

---

## Architecture Overview

```mermaid
flowchart LR
    subgraph Clients["多端客户端"]
        X08E["X08E (Android 9)\nschedule-core"]
        Phone["Android Phone\nschedule-core"]
        WebMobile["iOS / 移动端浏览器\n类 Phone 版 PWA UI"]
        WebDesktop["平板 / 桌面浏览器\n多栏管理 UI"]
    end

    subgraph ECS["ECS 100.93.75.119 · sync-server (Node.js 22+)"]
        API["REST API + Auth\n多用户 / 空间 / 配对 / 业务 CRUD"]
        WS["WebSocket 推送网关\n按 spaceId 广播 revision 变更"]
        Merge["字段级自动合并引擎\nField-Level 3-Way + LWW + 备忘冲突副本"]
        Core["复用业务校验与投影层\nDPXS/1 + DPXR/1 领域规则"]
        DB[("SQLite (WAL)\nusers / spaces / revisions\nsnapshots / devices / pairings")]
    end

    X08E <-->|"HTTP + WS (Bearer Token)"| API
    Phone <-->|"HTTP + WS (Bearer Token)"| API
    WebMobile <-->|"HTTP + WS (Session Cookie)"| API
    WebDesktop <-->|"HTTP + WS (Session Cookie)"| API
    API <--> WS
    API --> Merge --> Core --> DB
```

### 自动合并与零冲突弹窗策略

```mermaid
flowchart TD
    Push["客户端提交本地状态\n(baseRevision, localState, clientMutationId)"] --> Tx["SQLite 写事务开启"]
    Tx --> Check{"幂等检查\nclientMutationId 已提交?"}
    Check -- "是" --> ReturnExisting["直接返回已提交的 revision 与状态"]
    Check -- "否" --> Head{"baseRevision == currentRevision?"}
    Head -- "是 (无并发)" --> Validate["DPV3/4 领域校验"]
    Head -- "否 (存在并发)" --> FieldMerge["三方字段级自动合并\nbase=snapshot(baseRevision)\nlocal=提交状态, remote=当前最新状态"]
    FieldMerge --> SameField{"同一字段被改成了不同值?"}
    SameField -- "否" --> AutoMerged["无损自动合并"]
    SameField -- "是" --> TypeCheck{"记录类型?"}
    TypeCheck -- "memo.text 正文" --> MemoCopy["保留服务端版本 +\n自动生成“原标题 (冲突副本 时间)”"]
    TypeCheck -- "课表 / Todo / 作业 / 颜色" --> LWW["按服务端接收顺序采纳新提交\n(被覆盖版本留存在 revisions 历史)"]
    AutoMerged --> RelCheck["关联引用完整性校验与安全修复\n(防孤儿任务/覆盖/作业)"]
    MemoCopy --> RelCheck
    LWW --> RelCheck
    RelCheck --> Validate
    Validate --> Commit["写入新 revision + 完整快照 +\n合并摘要日志 → 提交事务"]
    Commit --> Broadcast["WS 推送 revision 更新给同空间在线设备"]
```

---

## Proposed Changes

### 1. 独立多用户同步服务器（`sync-server/`）

新建根目录 `sync-server/` 模块（Node.js >= 22，原生 ESM + `node:sqlite`，与 `fnos-app` 保持一致的轻量风格，不引入重框架）。直接复用 `fnos-app/src/` 中的纯业务模块（`protocol.mjs`、`shared-records.mjs`、`shared-types.mjs`、`shared-course-colors.mjs`、`shared-productivity.mjs`、`projection.mjs`、`catalog.mjs`、`operations.mjs`、`course-management.mjs`、`import.mjs`、`xls.mjs`、`ics-export.mjs`、`productivity.mjs`、`productivity-dates.mjs`），确保服务端与 Android / fnOS 的业务校验、投影算法和业务哈希 100% 一致。

#### [NEW] `sync-server/package.json`
- 声明模块配置、依赖（`@js-temporal/polyfill`、`ical.js`、`ws`、`zod`）及脚本（`start`、`test`、`test:e2e`）。

#### [NEW] `sync-server/src/domain.mjs`
- 统一封装对 `fnos-app/src/` 纯业务模块的桥接导出（状态校验、业务哈希计算、周/日投影、课表与效率编辑操作、ICS/CSV/XLS 导入预览与提交、ICS 导出、课程颜色计算）。

#### [NEW] `sync-server/src/db.mjs`
- 基于 Node.js 22 内置 `DatabaseSync`（WAL 模式、外键开启、单进程串行写事务），建立以下核心表：
  - `users`（`id`, `username`, `display_name`, `password_hash`, `role` [`admin`|`user`], `disabled`, `created_at`）
  - `spaces`（`id`, `owner_user_id`, `name`, `current_revision`, `business_hash`, `updated_at`, `created_at`）
  - `space_revisions`（`space_id`, `revision`, `parent_revision`, `author_user_id`, `device_id`, `client_mutation_id`, `summary`, `merge_note`, `business_hash`, `state_json`, `created_at`；保留历史快照并支持按上限自动归档/清理旧快照同时保留关键节点）
  - `devices`（`id`, `user_id`, `space_id`, `name`, `platform` [`x08e`|`phone`|`web`|`other`], `token_hash`, `last_seen_at`, `revoked_at`, `created_at`）
  - `pairing_codes`（`code`, `user_id`, `space_id`, `expires_at`, `used_at`, `created_at`；6 位易读配对码 + 二维码 payload，默认 10 分钟有效、一次性使用）
  - `sessions`（`id`, `user_id`, `token_hash`, `csrf_token`, `expires_at`, `created_at`）
  - `server_settings`（`key`, `value`，如 `allow_registration`、`history_retention_count`）

#### [NEW] `sync-server/src/field-merge.mjs`
- 实现**确定性字段级三方自动合并引擎**：
  - 对八集合（`events`、`entries`、`sources`、`imported`、`dayAdjustments`、`classOverrides`、`profiles`、`customProfileKeys`）与扩展记录（`course.color`、`todo.list`、`todo.task`、`todo.plan`、`memo.text`、`academic.item`）分别做**记录级 + 字段级 diff**：
    - `events` / `entries` / `dayAdjustments` / `classOverrides` / `todo.task` / `todo.plan` / `academic.item` / `memo.text`：逐字段比较 `base` / `local` / `remote`，互不重叠的字段变更自动无损合并（例如 A 端改任务标题、B 端勾完成，合并后两者均保留）。
    - 同字段冲突兜底：
      - `memo.text` 的 `body`（或 `title`）同字段冲突：保留 `remote` 原记录，同时基于 `local` 自动创建一条带新 UUID 的冲突副本（标题追加 `（冲突副本 MM-DD HH:mm）`），记录在 `merge_note` 中，不丢文字、不弹窗阻塞。
      - 其他业务类型同字段冲突：按服务端接收顺序采用新提交（`local`）的值，并将被覆盖的 `remote` 状态保留在 `space_revisions` 中，用户随时可在“历史版本”里对比与一键回退。
    - 关联完整性保护（替代原本一刀切的关联组冲突）：
      - 删除父记录（如 `todo.list`、`entries`、`sources`）与另一端新增/修改子记录并发时，按最终生效的父记录集合做一致性校验：若父记录已删除且存在悬空子记录，自动恢复父记录（或解除弱关联，如 `academic.item` 解绑已删课程），确保合并结果 100% 通过 DPV3/4 领域校验。

#### [NEW] `sync-server/src/auth.mjs`
- 密码 `scrypt` 哈希与校验、Web Session Cookie 签发/验证/CSRF 校验、设备 Bearer Token 签发/校验/吊销、6 位一次性配对码生成与兑换（`POST /api/pair/exchange` 返回 `deviceToken` + `spaceId` + 用户信息）。

#### [NEW] `sync-server/src/ws.mjs`
- 基于 `ws` 的实时推送网关（路径 `/api/ws`）：
  - 支持 Web Session Cookie 或设备 Bearer Token 鉴权；
  - 订阅指定 `spaceId` 的变更事件：`revision_updated`（含 `revision`、`businessHash`、`summary`、`mergeNote`、`authorDevice`）、`space_reverted`、`device_revoked`；
  - 心跳 ping/pong（默认 30s）与僵尸连接清理。

#### [NEW] `sync-server/src/server.mjs` & `sync-server/src/index.mjs`
- 提供完整 HTTP REST API + 静态资源托管：
  - **认证与引导**：`GET /api/bootstrap`、`POST /api/setup`（首次初始化管理员）、`POST /api/auth/login`、`POST /api/auth/register`（受开关控制）、`POST /api/auth/logout`、`GET /api/auth/me`
  - **空间与设备管理**：`GET/POST/PATCH/DELETE /api/spaces`、`GET/DELETE /api/devices`、`POST /api/spaces/:id/pairing`、`POST /api/pair/exchange`、管理员用户管理 `GET/POST/PATCH /api/admin/users`
  - **客户端同步核心协议**：
    - `GET /api/spaces/:id/state`（返回 `revision`、`businessHash`、`state`、可选 `sinceRevision` 判断 `304/upToDate`）
    - `POST /api/spaces/:id/sync`（提交 `{ baseRevision, clientMutationId, state, summary }`，服务端事务内执行字段级自动合并，返回最新 `{ revision, businessHash, state, merged, mergeNote }` 并推送 WS）
    - `GET /api/spaces/:id/revisions`（分页历史列表）、`GET /api/spaces/:id/revisions/:rev`（查看某版本差异）、`POST /api/spaces/:id/revert`（一键回退为新 revision）
  - **面向 Web 端的细粒度业务 API**（所有写操作同样走统一事务与 WS 广播）：
    - 课表投影 `GET /api/spaces/:id/week`、课程 CRUD 与单周/全周覆盖、学期与节次配置、调休/停课、课程颜色、日历事件
    - 导入预览与确认 `POST /api/spaces/:id/import/preview` & `/import/commit`（支持 ICS / 湖北大学 CSV / XLS）、ICS 导出 `GET /api/spaces/:id/export.ics`
    - 共享效率 CRUD（Todo 清单/任务/重复计划、备忘录、作业/考试）

---

### 2. 全尺寸响应式 Web UI（`sync-server/web/`）

采用原生现代 HTML5 + CSS3（CSS Variables + Grid/Flex + `@media` 响应式断点 + 深色模式）+ 原生 ES Modules（零前端打包复杂度，加载快，移动端/iOS Safari 流畅，内置 PWA `manifest.json` 与纯 JS 二维码渲染用于配对）。

#### [NEW] `sync-server/web/index.html` & `sync-server/web/manifest.json`
- 适配 iOS Safari（`viewport-fit=cover`、`apple-mobile-web-app-capable`、状态栏配色、图标），支持添加到主屏幕像原生 App 一样使用。

#### [NEW] `sync-server/web/styles.css`
- 统一视觉系统（浅色 / 深色双主题，配色与课程卡片柔和底色对齐 Android Phone 版 [CourseColors.kt](file:///d:/Projects/DormPanel/phone-app/src/main/java/com/dormpanel/phone/CourseColors.kt)）：
  - **移动端（`< 768px`，iOS/Android 手机）**：
    - 顶部紧凑工具栏：空间切换 + 当前教学周/日期 + 视图切换（周/日、节次/时间轴、5天/7天）+ 同步状态绿点；
    - 中间全屏可滚动周课表网格（32px 左侧节次/时间轴 + 等宽日期列 + 当前时间红线 + 圆角彩色课程卡片，还原 [PhoneWeekView.kt](file:///d:/Projects/DormPanel/phone-app/src/main/java/com/dormpanel/phone/PhoneWeekView.kt)）；
    - 点击课程/新建弹出移动端友好的底部 Sheet（Bottom Sheet）进行查看与编辑（支持单周修改、全周修改、改色、删除）；
    - 底部固定 5-Tab 导航栏：**课表 / Todo / 备忘 / 作业 / 管理**（含安全区 padding）。
  - **平板端（`768px – 1199px`）与桌面端（`>= 1200px`）**：
    - 左侧固定/可折叠侧边导航 + 顶部快捷操作栏 + 宽屏周课表 + 右侧详情/编辑抽屉或常驻面板，一屏高效完成排课、调休、导入、设备管理和历史对比。

#### [NEW] `sync-server/web/js/` 模块集
- `api.js`：统一封装 REST 请求、CSRF 头、自动 WS 重连与实时状态刷新事件总线。
- `auth-view.js`：首次初始化管理员引导、多用户登录/注册页。
- `schedule-view.js`：核心课表视图（周视图网格 + 日视图卡片列表 + 教学周跳转 + 节次/时间轴切换 + 5天/7天切换 + 当前时间红线 + 点击详情 Bottom Sheet / 侧边编辑表单 + 课程颜色选择器）。
- `manage-schedule-view.js`：课程批量管理、学期/节次表配置、停课/补课日期调整、日历事件、ICS/CSV/XLS 拖拽上传导入预览与 ICS 导出。
- `productivity-view.js`：共享 Todo（清单切换、勾选、截止日期/优先级/重复规则）、备忘录（含冲突副本标识与对比）、作业/考试（按课程筛选与完成）。
- `settings-view.js`：空间切换与新建、**一键生成配对码 & 二维码**（展示服务器地址 `100.93.75.119` 与 6 位配对码供 X08E/Phone 扫码/输入直连）、已连接设备列表与一键吊销、历史版本时间线与一键回退、管理员用户管理面板。
- `qr.js`：轻量无外部依赖二维码 Canvas/SVG 生成器。

---

### 3. Android 客户端接入（`schedule-core/`，X08E & Phone 共用）

复用现有 `RoomScheduleStore` 本地优先事务与 `SharedScheduleController` 架构，最小侵入式接入 `SharedMode.SERVER`。

#### [MODIFY] [SharedSchedulePresentation.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedSchedulePresentation.kt)
- `SharedMode` 新增 `SERVER`；
- `SharedAction` 新增 `CONNECT_SERVER`、`DISCONNECT_SERVER`、`SERVER_HISTORY`（按需）；
- `bound` 包含 `SharedMode.SERVER`，并补充服务器模式的状态摘要文案（如“已连接协同服务器 · 实时同步中”、“离线 · 本地修改已保存，联网后自动合并”）。

#### [NEW] `schedule-core/src/main/java/com/dormpanel/app/schedule/ServerSyncConfig.kt`
- 管理服务器协同模式的持久化配置（`serverUrl`、`spaceId`、`spaceName`、`deviceId`、`username`、`baseRevision`、`lastBusinessHash`、`pendingMutationId`），`deviceToken` 通过现有 Android Keystore 加密体系保存（不与 WebDAV 账号混用）。

#### [NEW] `schedule-core/src/main/java/com/dormpanel/app/schedule/ServerSyncClient.kt`
- 基于现有 OkHttp 实现：
  - 账号密码登录获取空间列表 / 配对码一键兑换（`POST /api/pair/exchange`）；
  - 创建空间（上传本机课表）或加入已有空间；
  - `pullState()` 与 `pushSync(baseRevision, mutationId, localState)`；
  - 轻量 `WebSocket` 实时监听器（收到 `revision_updated` 时触发按需同步，采用指数退避重连，后台/休眠时释放连接以保障 X08E 零空闲耗电）。

#### [NEW] `schedule-core/src/main/java/com/dormpanel/app/schedule/ServerFieldMerge.kt`
- 客户端侧轻量字段级三方合并（用于“上传期间用户在本地又做了新编辑”时的回执重放，确保 `capture` 之后的本地新修改在接收服务端合并结果后 100% 保留）。

#### [MODIFY] [ScheduleDatabase.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/ScheduleDatabase.kt)
- 在 `RoomScheduleStore` 中支持 `SharedMode.SERVER` 状态读写与事务化应用服务端下发快照（复用现有本地课程与 `sharedRecords` 持久路径，不破坏 v2/v3 表结构和旧数据）。

#### [MODIFY] [SharedScheduleSync.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedScheduleSync.kt)
- 在 `SharedScheduleController` 中分流 `SharedMode.SERVER` 的同步逻辑：本地提交后立即通过 `ServerSyncClient` 推送并接收自动合并后的最新状态；接管 WebSocket 推送通知并刷新 UI 观察者。

#### [MODIFY] [SharedScheduleDialog.kt](file:///d:/Projects/DormPanel/schedule-core/src/main/java/com/dormpanel/app/schedule/SharedScheduleDialog.kt)
- 优化连接入口，在未绑定时提供直观的模式选择：
  - **服务器协同模式（推荐）**：填写服务器地址（默认预填提示 `http://100.93.75.119:8780`），支持**配对码一键连接**（最简单，在网页点一下生成 6 位码填入即可）或**账号密码登录选空间**；支持“上传本机课表创建新空间”或“加入已有空间”。
  - **WebDAV 模式（原有）**：保留在折叠/切换入口中，既有配置不受影响。
- 已连接服务器时展示清晰的连接卡片：服务器地址、当前账号/空间、实时连接状态、最近同步时间、“立即同步”、“断开连接（保留本机数据）”。

---

### 4. ECS（`100.93.75.119`）部署脚本与文档

#### [NEW] `sync-server/deploy/install-ecs.sh`
- 面向 Ubuntu/Debian/CentOS Linux ECS 的一键部署脚本：检查 Node.js 22+、安装依赖、生成 `.env`（默认监听 `0.0.0.0:8780`，预设访问地址提示 `http://100.93.75.119:8780`）、配置数据目录权限与 systemd 服务。

#### [NEW] `sync-server/deploy/dormpanel-sync.service`
- systemd 守护进程配置（自动重启、日志输出到 journald、低内存限制）。

#### [NEW] `sync-server/deploy/Dockerfile` & `sync-server/deploy/docker-compose.yml`
- 可选容器化部署方式，挂载持久化数据卷 `/data`。

#### [NEW] `sync-server/deploy/Caddyfile.example` & `sync-server/deploy/nginx.conf.example`
- 含 WebSocket 升级头（`Upgrade` / `Connection`）的反向代理参考配置。

#### [NEW] `docs/sync-server-mode.md`
- 完整记录服务器协同模式架构、HTTP/WS 协议规范、字段级自动合并规则、多端连接流程与 `100.93.75.119` 部署运维指南。

---

## Verification Plan

### Automated Tests
1. **同步服务端单元测试与集成测试（Node.js）**
   ```powershell
   cd d:\Projects\DormPanel\sync-server; npm test
   ```
   覆盖：
   - 多用户创建、登录、越权访问隔离（A 用户无法访问/修改 B 用户空间）；
   - 配对码生成、过期、一次性兑换、设备 Token 吊销；
   - 并发同步定序：两台设备基于同一 `baseRevision` 并发修改不同字段 → 验证无损自动合并；
   - 同字段冲突兜底：课表/Todo 同字段并发改 → 验证后提交生效且旧版本留存在历史快照中可一键回退；备忘录正文并发改 → 验证自动生成冲突副本且双方内容均不丢失；
   - 关联完整性：一端删清单/课程，另一端改任务/作业 → 验证合并结果严格通过 DPV3/4 领域校验；
   - WebSocket 实时推送广播与幂等重试（相同 `clientMutationId` 重发不产生重复版本）。

2. **Web UI 多尺寸响应式自动化测试（Playwright）**
   ```powershell
   cd d:\Projects\DormPanel\sync-server; npm run test:e2e
   ```
   覆盖 4 个典型视口：`390×844`（iPhone 竖屏）、`820×1180`（iPad）、`1280×800`（X08E 横屏）、`1440×900`（桌面），验证登录、周/日课表切换、课程编辑、Todo/备忘/作业操作、配对码生成与深色模式无布局溢出或遮挡。

3. **Android 单元测试与构建验证**
   ```powershell
   cd d:\Projects\DormPanel; .\gradlew.bat :schedule-core:testDebugUnitTest :app:assembleDebug :phone-app:assembleDebug
   ```
   覆盖：
   - `ServerSyncClient` + MockWebServer 往返同步、配对码兑换、断线离线保存与恢复后自动合并；
   - 上传期间发生新本地编辑的回执重放（`ServerFieldMerge`）；
   - 既有 WebDAV v2/v3 测试全部通过，无回归。

### Manual Verification
1. **ECS 部署验证**：用户在 `100.93.75.119` 执行 `sync-server/deploy/install-ecs.sh`（或 `docker compose up -d`）启动服务，通过浏览器访问 `http://100.93.75.119:8780` 完成首次管理员初始化。
2. **iOS / 移动端体验验收**：使用 iPhone Safari 打开页面并添加到主屏幕，核对周课表网格、节次模式、课程点击底部抽屉编辑、底部 Tab 切换（课表/Todo/备忘/作业/管理）与深色模式表现。
3. **三端实时联动验收**：在 Web 管理页生成 6 位配对码，分别在 X08E 与 Android Phone 输入地址与配对码直连同一空间；测试在线实时同步（秒级互见）以及断网并发编辑同一课表/Todo/备忘后联网自动合并无弹窗。
