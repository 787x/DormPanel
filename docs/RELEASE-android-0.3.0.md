# DormPanel Android v0.3.0 — AI 智能体中心与智能桌面

本次发布带来 **X08E v0.3.0** 和 **Phone v0.2.0**，支持 Android 9 及以上版本。可在音箱桌面和手机查看 AI 任务，在离开电脑时接收提醒，并对已授权的项目提交任务或处理审批。

## X08E

- **AI 灵动岛与桌面卡片**：在首页查看正在运行、等待处理和已结束的任务，按需开启主动提醒。进入 AI 智能体中心查看多台主机、会话和任务详情。
- **从查看到协作**：可用安全配对连接多台 Bridge，也可选用 fnOS Agent Hub。按项目授权后可提交任务、处理远程审批、管理队列和 Git Worktree，并从 Todo 发起或关联任务。
- **更好用的桌面**：新增布局备份和预览恢复、统一设备诊断，以及 HA 场景与脚本卡片、传感器历史。今日概览汇集即将到来的事项，卡片可按时段、课程、截止时间或家居状态显示。
- **学习与效率**：Todo 新增截止日期、优先级和重复规则，课程表可管理作业与考试。课程、日程、待办、作业和考试可设置提醒，并在应用内查看提醒记录。
- **一次扫码管理多项配置**：从控制中心打开「扫码配置」，用手机网页管理桌面、日历、学习效率工具和文件。涉及设备数据的提交仍由 X08E 确认；请在可信局域网使用。

## Phone

- 在课表中记录作业和考试，待办支持截止日期、优先级及重复规则。原有课程、共享 Todo 和备忘可继续使用。
- 「管理 → AI 智能体」支持 Bridge 直连和 Hub 模式，可查看主机与任务、提交任务、远程控制与审批，并与 Todo 关联。
- 可在 Android 桌面添加 AI 近期任务小组件。离开应用后持续监控需要主动启动，并受 Android 通知权限、前台服务和厂商后台管理影响。可随时停止监控。

## 下载与升级

| 设备 | 版本 | APK |
|---|---|---|
| 小米 Redmi 小爱触屏音箱 Pro 8（X08E） | 0.3.0（25） | [DormPanel-X08E-0.3.0.apk](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-X08E-0.3.0.apk) |
| Android 手机 | 0.2.0（15） | [DormPanel-Phone-0.2.0.apk](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-Phone-0.2.0.apk) |

用 [SHA256SUMS.txt](https://github.com/787x/DormPanel/releases/download/v0.3.0/SHA256SUMS.txt) 核对文件，通过系统安装器覆盖安装，或使用 `adb install -r`。两端沿用各自的包名和既有正式签名，可从 X08E v0.2.1 或 v0.2.2-rc.1、Phone v0.1.13 原位升级。请保留原应用和数据，正常覆盖安装会保留布局、课程和同步绑定。

启用 AI 功能请参考 [多端使用指南](https://github.com/787x/DormPanel/blob/v0.3.0/docs/agent-ecosystem-guide.md)。X08E 继续支持 AirPlay 音频接收，随版提供 [依赖源码包](https://github.com/787x/DormPanel/releases/download/v0.3.0/DormPanel-AirPlay-Dependencies-0.3.0.tar) 与 [构建和许可证说明](https://github.com/787x/DormPanel/blob/v0.3.0/docs/x08e-airplay.md)。

**完整更新** · [X08E 自 v0.2.1](https://github.com/787x/DormPanel/compare/v0.2.1...v0.3.0) · [Phone 自 v0.1.13](https://github.com/787x/DormPanel/compare/v0.1.13...v0.3.0)
