# DormPanel Schedule Manager v0.9.0（预发布）

## 本次更新

- **课程与效率**：继续在浏览器管理课程、工作区、共享 Todo 和备忘。Todo 支持截止日期、优先级和重复规则，可与兼容的 Android 客户端共享；课程工作区、历史与加密备份沿用原有入口。
- **Agent Hub**：在 fnOS 网页集中观察多台 Agent Bridge，管理 AI 任务、队列和审批。跨主机工作流可逐步派送，在步骤间等待人工验收；Todo 可以关联已有 AI 任务或作为创建任务的入口。
- **CLI/MCP**：提供 AI 来源、任务、工作流和操作回执工具。默认读权限，写入需要独立授权，敏感操作走管理员审批。保留原操作 ID，结果待核对时先查询回执。

## 从 0.8.3 原位升级

1. 在 fnOS 应用中心确认已安装官方 **Node.js 22**。可在「备份与维护」先创建一份新的加密备份。
2. 下载 `dormpanel-schedule-manager-0.9.0.fpk`，按 `SHA256SUMS.txt` 校验。
3. 在官方「应用中心 → 手动安装」选择 FPK，对已安装的 DormPanel Schedule Manager 原位升级。请使用应用中心升级入口，`install-local` 可能先卸载已有应用并清除数据。
4. 打开页面核对工作区、课程、Todo 和同步状态。原位升级保留安装身份、Writer 身份、连接和本地待发布状态。启用共享效率功能时分别核对各端的 DPV3/4 支持，升级本身不会改变现有同步绑定。

[使用指南](https://github.com/787x/DormPanel/blob/fpk-v0.9.0/fnos-app/README.md) · [Agent Hub 与权限](https://github.com/787x/DormPanel/blob/fpk-v0.9.0/docs/agent-ecosystem-guide.md) · [完整更新](https://github.com/787x/DormPanel/compare/fpk-v0.8.3...fpk-v0.9.0)
