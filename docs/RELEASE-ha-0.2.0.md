# DormPanel Home Assistant Integration v0.2.0

DormPanel 集成现在可以连接电脑上的 Agent Bridge 或 fnOS Agent Hub。把 AI 任务状态放到仪表盘，或用任务完成、失败、等待输入和等待审批的事件触发手机推送与家居自动化。

- AI 来源使用单独的只读配对和证书校验。实体提供有限的活动与等待状态，事件只传递自动化所需的脱敏信息。
- 侧边栏、Lovelace 概览卡片、X08E 原生设置控制、Helper 兼容及课表和 APK 中继继续可用。

## 安装或原位升级

1. 下载 `DormPanel-HA-0.2.0.zip`，用发布页的 `SHA256SUMS.txt` 核对文件。
2. 解压并覆盖 HA 配置目录下的 `custom_components/dormpanel/`，然后重启 Home Assistant。保留现有配置条目和 HA 存储。首次安装可从「设置 → 设备与服务 → 添加集成」选择 DormPanel。
3. 要启用 AI 来源，先在 Bridge 或 Hub 创建仅观察配对码，再打开 DormPanel 集成的配置选项添加来源并核对证书。配对后可在实体和自动化工具中选择对应来源。
4. 侧边栏自动使用带内容哈希的资源地址。手动注册过 Lovelace 资源的用户可按管理指南更新资源条目、重新加载资源并刷新浏览器，原卡片配置可继续使用。

[安装与设备管理](https://github.com/787x/DormPanel/blob/ha-v0.2.0/docs/ha-dormpanel-management.md) · [多端配对与自动化](https://github.com/787x/DormPanel/blob/ha-v0.2.0/docs/agent-ecosystem-guide.md) · [完整更新](https://github.com/787x/DormPanel/compare/ha-v0.1.3...ha-v0.2.0)
