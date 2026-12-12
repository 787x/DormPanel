# DormPanel Agent Bridge v0.1.0（预发布）

Agent Bridge 在开发电脑上收集受支持的会话活动，让 X08E、Phone 或 fnOS Agent Hub 安全查看任务进度和等待提醒。主机管理员可以按项目授予任务提交、远程审批、队列和 Git Worktree 等操作权限。

- **被动观察**：支持 Codex 和 Claude Code 的本机 JSONL；Claude Hook 可补充等待和生命周期事件。Antigravity IDE 支持可读的 JSONL transcript，只有明确的终态记录才结束任务。仅有 Protobuf 或 SQLite 的快照及未知记录可能无法识别。
- **托管任务**：Codex 已通过真实任务提交和远程审批验证。Claude 托管接口已实现，真实账户执行仍待验证。任务队列保存操作回执和恢复状态，结果待核对时可按原操作 ID 查询。
- **连接与授权**：核对 TLS 证书后安全配对。观察、项目控制和审批分别授权。Provider 软件及账户认证请通过各自官方渠道安装和配置。

## 下载与部署

- **Windows x64**：解压便携 ZIP，运行 `dormpanel-agent.exe` 或用 `windows-desktop.cmd` 打开桌面管理，可启停 Bridge 并打开托盘入口。PR #125 已验证从 ZIP 启动 HTTPS Bridge 和用管理窗口启停进程。
- **Linux / macOS**：将 wheel、`requirements.lock`、`install-posix.sh`、`service-posix.sh` 放在同一目录，按指南使用 Python 3.11+ 安装。基础观察无需 Claude SDK。Linux wheel 原位升级与 systemd 用户服务已有实测，macOS LaunchAgent 待实测。
- 下载后先用 `SHA256SUMS.txt` 核对文件。更新程序时沿用原工作目录，保留主机身份、证书和配对状态。

[Bridge 部署指南](https://github.com/787x/DormPanel/blob/bridge-v0.1.0/docs/agent-bridge-guide.md) · [安全配对与授权](https://github.com/787x/DormPanel/blob/bridge-v0.1.0/docs/agent-security.md) · [多端使用指南](https://github.com/787x/DormPanel/blob/bridge-v0.1.0/docs/agent-ecosystem-guide.md)
