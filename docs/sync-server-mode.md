# DormPanel 服务器协同模式（Server-Coordinated Sync）

服务器协同模式是 DormPanel 在原有纯 WebDAV Sync v3（DPV3/3、DPV3/4）之外新增的并列同步模式，默认目标部署地址为 ECS `http://100.93.75.119:8780`。它通过轻量多用户服务端串行定序、字段级自动合并与 WebSocket 实时推送，消除日常同步中的人工冲突弹窗，并提供面向 iOS、Android、平板与桌面的响应式 Web 应用。

## 核心特性

1. **多用户与独立课表空间**：支持多用户账号密码登录（支持单字母及任意 1–64 位非空用户名），每位用户可拥有多个独立课表空间；首次打开网页创建管理员账号，默认关闭自助注册（管理员可在「管理」页创建用户或开关自助注册）。
2. **字段级自动合并（免人工冲突弹窗）**：
   - 服务端在 SQLite 写事务内串行定序并递增 `revision`；
   - 离线并发修改不同字段时自动无损合并（例如 A 端改课程标题/任务正文，B 端改教室/勾完成）；
   - 离线并发修改同一字段时：课表/Todo/作业按服务端接收顺序自动采纳新提交，旧版本完整保留在历史快照中，随时可在「管理 → 历史版本」一键回退；备忘录正文冲突自动保留原版本并生成「冲突副本」，绝不丢失长文本；
   - 关联引用完整性自动保护（例如删父课程与改作业并发时自动解绑作业保留记录，删清单与改任务并发时自动保留清单）。
3. **全尺寸响应式 Web UI（PWA 友好）**：
   - 手机竖屏（iOS Safari / 添加到主屏幕 / Android 浏览器）：还原 Android Phone 版周/日课表网格、节次/时间轴、5天/7天切换、彩色课程卡片、底部抽屉详情与底部 5-Tab 导航（课表 / Todo / 备忘 / 作业 / 管理）；
   - 平板与桌面端：左侧导航 + 宽屏周课表与完整管理面板，自动适配深浅色主题。
4. **X08E 与 Android Phone 直观直连（含 X08E 手机扫码免敲字配置）**：
   - **X08E 推荐方式（手机扫码配置网页）**：在 X08E 打开原有「扫码配置」二维码，用手机扫码进入管理页的 **「课程管理」**，顶部即为 **协同服务器** 配置卡片。直接在手机端粘贴服务器地址（默认 `http://100.93.75.119:8780`）与 6 位配对码（或账号密码），勾选「保留并自动合并 X08E 本机现有课表与共享记录」，提交后在 X08E 屏幕上点一次确认即可完成连接与无损迁移，无需在 X08E 屏幕敲字。
   - **Android Phone / X08E 本机弹窗**：在共享设置中点击「连接协同服务器（推荐 · 免冲突）」或「切换到协同服务器（保留 WebDAV 绑定）」，同样支持 6 位配对码或账号密码连接。
   - **协同服务器 ↔ WebDAV 随时无损双向切换**：已绑定 WebDAV v2/v3 的设备切换到协同服务器时，原 WebDAV 绑定、凭据和历史基线均完整保留（v3 激活时通过 `v3().engine.edit(...)` 完整同步课表与颜色/Todo/备忘/作业）。之后随时可在手机扫码配置页或设备弹窗中点击「切回 WebDAV 模式（断开协同服务器）」，期间最新修改会保留为本地增量，点一次同步即可安全合回 WebDAV。

## 在 ECS（100.93.75.119）部署启动

### 方式一：Node.js 22+ 与 systemd（推荐）

在开发机打包独立核心（可选，`install-ecs.sh` 也会自动执行）：
```bash
cd sync-server
npm run prepare:deploy
```

将仓库（或 `sync-server/` 目录）上传到 `100.93.75.119`，执行一键部署脚本：
```bash
sudo bash sync-server/deploy/install-ecs.sh
```

服务默认监听 `0.0.0.0:8780`，访问 `http://100.93.75.119:8780` 完成首次管理员初始化。

### 方式二：Docker Compose

```bash
cd sync-server
npm run prepare:deploy
cd deploy
docker compose up -d --build
```

## 常用运维命令

```bash
# 查看服务状态与日志
sudo systemctl status dormpanel-sync
sudo journalctl -u dormpanel-sync -f

# 备份 SQLite 数据库（WAL 安全）
sqlite3 /opt/dormpanel-sync/data/dormpanel-sync.sqlite ".backup /tmp/dormpanel-sync-backup.sqlite"
```

## 测试与 CI（已合入 PR #140）

- 服务端打包与单测：`cd sync-server && npm run prepare:deploy && npm test`
- Web UI（4 视口）与 X08E 扫码配置网页真实浏览器 E2E：`cd sync-server && npm run test:e2e`
- Android 单元测试（含 Kotlin 直连真实 Node 服务联调与扫码配置校验）：
  `.\gradlew.bat :schedule-core:testDebugUnitTest :app:testDebugUnitTest`
- GitHub Actions 已通过 `.github/ci/plan.py` 与 `.github/workflows/ci.yml` 的 `sync_server` 套件自动运行打包、单测与 Playwright E2E。
