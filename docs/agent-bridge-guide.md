# Agent Bridge 开发版部署

需要 Python 3.11+。在仓库根目录使用 uv 安装锁定依赖。Windows PowerShell、macOS 和 Linux 可使用相同命令。把示例路径 `./artifacts/agent-local` 换成只有当前用户可读写的长期目录。

```sh
uv sync --project agent-bridge --locked
uv run --project agent-bridge --locked dormpanel-agent --version
uv run --project agent-bridge --locked dormpanel-agent --home ./artifacts/agent-local init
uv run --project agent-bridge --locked dormpanel-agent --home ./artifacts/agent-local serve
```

`serve` 在前台运行，按 Ctrl+C 停止。 `init` 只在新目录运行，重启继续使用同一工作目录。默认路径为用户目录下 `.dormpanel-agent`。配置 `config.json`、SQLite 文件 `agent.sqlite` 和 TLS 材料均在该目录中。可以停止后编辑保留天数 `days`、数据库预算 `diskMiB`、扫描间隔 `scanSeconds` 及 `adapters`。移除单个 Adapter 路径即可停用该来源。相对路径以服务当前工作目录解析，长期部署建议使用绝对路径。采用当前主机监听的私网 IP 初始化 LAN，如 `init --lan 192.168.1.20`。已初始化目录可以停止服务后用 `renew-tls --lan 192.168.1.20` 修改监听地址并签发新证书，或用 `renew-tls --local-only` 恢复回环。此操作保留 DB 和客户端授权；客户端须重新核对指纹和地址。服务启动时不代替用户修改防火墙或系统服务。

以下命令均带前缀 `uv run --project agent-bridge --locked dormpanel-agent --home <工作目录>`。

| 命令 | 操作 |
| --- | --- |
| `info`, `doctor` | 查看版本、主机身份、证书指纹、路径是否存在及 Hook 配置诊断 |
| `pair`, `pair --ack` | 生成短效配对材料；后者同时授权提醒已读 |
| `clients`, `revoke <clientId>` | 查询或撤销显示设备 |
| `publisher <name>`, `revoke-publisher <name>` | 配置或撤销本机自定义发布者 |
| `emit <name>` | 从 stdin 读单个 JSON 对象并用本地发布者上报 |
| `claude-hooks install/check/uninstall` | 安装、检查、卸载配置在本 Bridge 工作目录下的 Hook，可用 `--settings <文件>` 选择目标 Claude 配置 |

将配对 JSON 中的 `url`、`hostId`、`sha256` 和 `code` 经可核验渠道交给客户端。Android 开发宿主使用 `AgentPairing.pair`，把返回值交给 `AndroidAgentCredentials`，最后启用对应端点。健康检查可使用 curl 的 `--cacert` 指向当前目录中的 `tls.pem`。换证书后以新 slot 内的 `tls.pem` 为准。

## Provider 兼容范围

| Provider | 输入与限制 |
| --- | --- |
| Codex CLI / Desktop | `$CODEX_HOME/sessions`（默认用户目录 `.codex/sessions`）下带 `session_meta`、显式轮次事件的本地 `rollout-*.jsonl`。Desktop 使用相同兼容 rollout 时自动支持；云会话、没有轮次身份的旧记录、未持久化的审批、以及不同 Desktop 存储结构的状态可能不可用。 |
| Claude Code | `~/.claude/projects/**/*.jsonl` 的用户消息 UUID、工具 ID、显式 `end_turn` 与最终消息用量。Hook 补充等待、Stop、工具和会话生命周期。子代理 transcript 及已知命令元消息单独跳过。Hook 用已写出的用户 UUID 关联当前轮次，无法锚定时由日志投影，不生成推测的轮次。 |
| Antigravity IDE | `~/.gemini/antigravity/brain/<conversation>/.system_generated/logs/transcript.jsonl`。采用显式用户输入、Planner 记录、已知工具以及可识别的终结记录。无法读取的版本、仅包含 Protobuf 或 SQLite 的快照、未知等待或错误记录保持不确定。 |
| Custom Agent | 本机 HTTPS 及独立上报凭据，支持任务、工具、计划、两类等待和实际使用量。事件格式使用统一 v1。 |

Claude Hook 安装时只添加本工具的精确命令条目。卸载移除对应条目并撤销专用发布者。配置编辑完成后通过 Claude 的 `/hooks` 检查并按 Claude 版本要求重启会话。Hook 上报使用回环 HTTPS、短超时及无输出的成功退出，网络不可用时允许 Claude 继续运行。上报中无审批决定。Windows 使用 Claude 支持的 Git Bash 命令 Hook 环境。权限事件字段不足时可保留未关联权限观察，已读不解除等待。参考 [Claude Code Hooks](https://code.claude.com/docs/en/hooks)、[Codex v1 rollout 约定](https://github.com/openai/codex/blob/main/codex-rs/docs/protocol_v1.md)、[Antigravity IDE Hooks](https://antigravity.google/docs/ide/hooks/?app=antigravity-ide-) 及 [AirDesk 采集设计](https://github.com/1105355879zzy/AirDesk/blob/main/backend/collectors/ai_monitor.py)。实现独立编写。

本机自定义发布示例。把 time 换成实际 UTC Unix 毫秒，在同一任务内让 order 递增重用 sessionId/turnId，重试使用同一 id。

```json
{"version":1,"id":"sessionA.turn1.start","type":"task.started","sessionId":"sessionA","turnId":"turn1","time":1796083200000,"order":1,"data":{"projectId":"my-project"}}
```

## Demo 和验证

用独立目录执行 `init --demo --port 8766`，再运行 `serve`。第二台逻辑主机换另一个目录和端口，分别配对。Demo 使用正式 SQLite、查询和订阅，循环产生多 Provider、多轮次、并发、计划、权限等待、普通输入等待、完成、失败、取消及重复事件。

```sh
uv sync --project agent-bridge --locked --group test
uv run --project agent-bridge --locked --group test python -m unittest discover -s agent-bridge/tests -v
```

将 `DORMPANEL_AGENT_PYTHON` 设为项目虚拟环境 Python 的绝对路径（Windows 为 `agent-bridge/.venv/Scripts/python.exe`；macOS/Linux 为 `agent-bridge/.venv/bin/python`），再执行 `./gradlew :agent-core:testDebugUnitTest :app:assembleDebug :phone-app:assembleDebug`。不提供解释器时 JVM 仍运行向量测试，实际 Bridge 集成测试会跳过。

API 28 实机可单独构建 `:agent-core:assembleDebugAndroidTest`，安装测试 APK，使用隔离 Demo 的短效配对材料运行 `com.dormpanel.agent.core.test/androidx.test.runner.AndroidJUnitRunner`。传入 instrumentation arguments `agentUrl`、`agentSha256`、`agentHostId`、`agentPairCode`，测试配对使用 `pair --ack`。USB 环境可使用临时 ADB reverse 到回环 HTTPS，测试结束撤去映射。这个入口与 DormPanel 的正式应用及业务数据隔离。

开发版已在 Windows、WSL Ubuntu 验证依赖安装和 TLS 启停，在 X08E Android 9/API 28 用 USB 临时转发验证 Agent Core。macOS、Phone 真机及 X08E Wi-Fi 直连仍待实测。
