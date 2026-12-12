# DormPanel Android v0.3.0 — AI 智能体中心与智能桌面

本次更新为 **X08E** 加入 AI 灵动岛、智能体中心、今日概览和桌面备份，也让 **Phone** 可以查看 AI 任务、处理远程审批，并在手机桌面添加 AI 小组件。

**本次发布版本：**

- **X08E：v0.3.0**
- **Phone：v0.2.0**

支持 Android 9 及以上版本。

---

## ✨ 本次更新亮点

### 🤖 1. AI 灵动岛与智能体中心

- **X08E** 可通过灵动岛、桌面卡片和主动提醒查看任务进度，进入智能体中心可查看会话、任务详情和历史。
- X08E 和 Phone 都可以安全配对多台 Agent Bridge，也可以连接可选的 fnOS Agent Hub。按项目授权后，可提交任务、处理远程审批、查看队列和 Git Worktree，并从 Todo 发起或关联任务。[AI 智能体多端使用指南](https://github.com/787x/DormPanel/blob/v0.3.0/docs/agent-ecosystem-guide.md)

### 🖥️ 2. X08E 智能桌面与家居控制

- 新增桌面布局备份和预览恢复，可在统一设备诊断中心查看连接与状态信息。
- 新增 Home Assistant 场景和脚本卡片，支持查看传感器历史。
- 今日概览集中显示近期安排。桌面卡片可按时段、课程、截止时间或家居状态显示。[今日概览与提醒](https://github.com/787x/DormPanel/blob/v0.3.0/docs/x08e-today-and-reminders.md)

### 📚 3. Todo、作业考试与提醒

- X08E 和 Phone 的 Todo 支持截止日期、优先级和重复规则，课表可记录作业与考试。
- X08E 可为课程、日程、待办、作业和考试设置提醒，并在控制中心管理提示音和查看提醒记录。

### 📱 4. 手机扫码管理与 Phone 小组件

- 在 X08E 控制中心打开「扫码配置」，一次扫码即可用手机管理桌面、日历、待办、备忘、提醒和课表文件。涉及设备数据的提交仍由 X08E 确认。门户使用局域网 HTTP，请在可信网络内使用。
- **Phone** 可在「管理 → AI 智能体」查看任务和处理已授权的操作，也可用系统通知、AI 状态与 AI 近期任务小组件查看进度。

---

## 🏠 原有功能继续保留

- **可编辑卡片桌面**：自由添加、移动和调整卡片尺寸。
- **天气与 Home Assistant 控制**：查看天气及家居设备状态，控制设备和执行场景。
- **日历与课程表**：周视图、ICS 文件与订阅、课程管理、课表导入和共享同步。
- **效率工具**：Todo、备忘录、计时器等。
- **应用管理与系统快捷控制**：打开和安装应用，调整亮度、音量、屏幕常亮及黑屏。
- **AirPlay 音频接收**：可在控制中心按需启用。

DormPanel 继续与 MIUI Home、小爱同学及小米原有服务共存。

---

## 📦 下载与升级

| 设备 | 本次版本 | 下载 |
|---|---|---|
| 小米 Redmi 小爱触屏音箱 Pro 8（X08E） | v0.3.0 | [DormPanel-X08E-0.3.0.apk](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-X08E-0.3.0.apk) |
| Android 手机 | v0.2.0 | [DormPanel-Phone-0.2.0.apk](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-Phone-0.2.0.apk) |

**升级方法**

1. 下载适合设备的 APK。
2. 建议通过 [SHA256SUMS.txt](https://github.com/787x/DormPanel/releases/download/v0.3.0/SHA256SUMS.txt) 核对文件完整性。
3. 使用系统安装器覆盖安装，或使用 `adb install -r` 原位升级。

两端沿用现有正式签名。X08E 的 versionCode 为 25，可从 v0.2.1（23）或 v0.2.2-rc.1（24）覆盖升级；Phone 的 versionCode 为 15，可从 v0.1.13（14）覆盖升级。正常覆盖安装会保留原有应用数据和同步绑定。

**请勿先卸载旧版或清除应用数据。** 卸载或清理数据可能造成配置、密钥及同步身份丢失。

### 配套组件

- Agent Bridge：[v0.1.0（预发布）](https://github.com/787x/DormPanel/releases/tag/bridge-v0.1.0)
- Home Assistant Integration：[v0.2.0](https://github.com/787x/DormPanel/releases/tag/ha-v0.2.0)
- fnOS DormPanel Schedule Manager：[v0.9.0（预发布）](https://github.com/787x/DormPanel/releases/tag/fpk-v0.9.0)

## ℹ️ 使用说明与注意事项

- 更新 APK 会保留原有的同步绑定。已有 Sync v2 或旧版 Sync v3（DPV3/3）的用户，如需共享 Todo 和备忘，请按共享管理流程显式迁移，并保留原目录和历史。启用前请确认各参与端支持相应记录类型。
- Phone 的后台监控需要手动启动，单次最多两小时。实际运行受通知权限、Android 前台服务时限及厂商后台管理影响，可在服务通知或 AI 设置中停止。
- 本次核验了两份正式 APK 的包名、版本、签名及 SHA-256。隔离 API 28 和 API 37 模拟器通过覆盖安装并打开 AI 入口。真机生产数据和同步绑定未在本轮做升级验收。[多端功能验收记录](https://github.com/787x/DormPanel/blob/v0.3.0/docs/agent-ecosystem-candidate.md)
- AirPlay 原生库覆盖 `armeabi-v7a`、`arm64-v8a` 和 `x86_64`。原生依赖源码和构建说明随版本提供。[源码包](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-AirPlay-Dependencies-0.3.0.tar) · [构建说明](https://github.com/787x/DormPanel/blob/v0.3.0/docs/x08e-airplay.md)

---

**完整更新：** [X08E v0.2.1 → v0.3.0](https://github.com/787x/DormPanel/compare/v0.2.1...v0.3.0) · [Phone 自 v0.1.13 的代码对比](https://github.com/787x/DormPanel/compare/v0.1.13...v0.3.0)

感谢使用 DormPanel！
