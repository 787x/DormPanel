# Agent Bridge 开发版部署

需要 Python 3.11+。在仓库根目录使用 uv 安装锁定依赖。Windows PowerShell、macOS 和 Linux 可使用相同命令。把示例路径 `./artifacts/agent-local` 换成只有当前用户可读写的长期目录。

```sh
uv sync --project agent-bridge --locked
uv run --project agent-bridge --locked dormpanel-agent --version
uv run --project agent-bridge --locked dormpanel-agent --home ./artifacts/agent-local init
uv run --project agent-bridge --locked dormpanel-agent --home ./artifacts/agent-local serve
```

`serve` 在前台运行，按 Ctrl+C 停止。 `init` 只在新目录运行，重启继续使用同一工作目录。默认路径为用户目录下 `.dormpanel-agent`。配置 `config.json`、SQLite 文件 `agent.sqlite` 和 TLS 材料均在该目录中。可以停止后编辑保留天数 `days`、数据库预算 `diskMiB`、扫描间隔 `scanSeconds` 、`hostLabel`、`publicLabels` 及 `adapters`。移除单个 Adapter 路径即可停用该来源。相对路径以服务当前工作目录解析，长期部署建议使用绝对路径。采用当前主机监听的私网 IP 初始化 LAN，如 `init --lan 192.168.1.20`。已初始化目录可以停止服务后用 `renew-tls --lan 192.168.1.20` 修改监听地址并签发新证书，或用 `renew-tls --local-only` 恢复回环。此操作保留 DB 和客户端授权；客户端须重新核对指纹和地址。服务启动时不代替用户修改防火墙或系统服务。

以下命令均带前缀 `uv run --project agent-bridge --locked dormpanel-agent --home <工作目录>`。

| 命令 | 操作 |
| --- | --- |
| `info`, `doctor` | 查看版本、主机身份、证书指纹、Adapter、Hook、ACL 检查及存储诊断 |
| `maintain --days N [--compact]` | 停服务后分批缩短保留期、释放逻辑空间并截断 WAL。可选 VACUUM 回收物理文件空间 |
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
| Claude Code | `~/.claude/projects/**/*.jsonl` 的用户消息 UUID、工具 ID、显式 `end_turn` 与最终消息用量。Hook 补充等待、Stop、工具和会话生命周期。子代理 transcript 及已知命令元消息单独跳过。Hook 使用官方 prompt_id、工具调用 ID 及 transcript 的原生消息链关联；相同工具事件补全字段且只计数一次。缺少可靠身份的 Stop、Notification 或权限观察可延后或缺失，日志 end_turn 仍独立生效。 |
| Antigravity IDE | `~/.gemini/antigravity/brain/<conversation>/.system_generated/logs/transcript.jsonl`。采用显式用户输入、Planner 记录、已知工具以及明确的任务终结记录。普通 Planner DONE 回复可能是中间步骤。无法读取的版本、仅包含 Protobuf 或 SQLite 的快照、未知等待或错误记录保持不确定。 |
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

## 升级、历史回填与维护

保留原工作目录，停服务后做完整备份再升级。SQLite schema 1、2 或 3 原位迁移至 4，保留 Host ID、已配对授权、任务和来源游标，轮换事件流代次。未知数据库版本拒绝打开。Android 开发版旧缓存可独立重建；v1 Android 凭据需要本地重新配对。保存的新凭据绑定已验证源主机，变更 IP 或证书时从可信渠道更换端点配置即可保留同一主机配对。

已知活动文件与 Codex 当前及前一日目录优先，按目录游标轮换每页最多 128 项。Claude 活跃项目每页最多 64 项。近期变化、新候选及历史回填分别获得有限读取机会。Antigravity 优先探测近期变化的会话路径。超大型、无日期索引的目录仍依赖分段枚举，初次发现的延迟取决于目录位置和更新预算。PARTIAL 表示回填覆盖可能不完整。现有文件的初始字节或无法证明实时性的记录进入历史；已知文件重启期间的追加及移动/替换已经存在的字节采用恢复语义。已经完成发现边界、具有时间佐证的新会话可以直接产生实时提醒。缺少完整开始记录的 Codex 续接需要明确的原生会话和 Turn，或已验证会话的标准 UUID 文件名加明确 Turn。日志格式缺少身份或顺序证据时，采集降级且不串接到最近任务。

压力下可先使用 doctor 检查诊断计数和主库剩余空间。停服务、备份一致的完整工作目录后，可用 maintain --days N 提前收紧有效保留范围，删除达到边界的历史和辅助索引，清理 WAL。此接收截止线单调前进，调大天数不会让旧数据重新被接收。`--compact` 可在磁盘有足够临时空间时缩小文件；物理文件已满时，优先为 SQLite 释放临时空间，再运行维护。操作保留授权和主机身份。

Codex CLI 0.152.0 已用隔离本机模拟模型生成 rollout。Session 累计计数与本次用量的区分基于 [Codex Token Accounting](https://github.com/openai/symphony/blob/main/elixir/docs/token_accounting.md)。Claude Hook 的 prompt_id 是 Hook 与遥测的提示键，官方不保证等于 transcript UUID。本实现仅使用显式 transcript 提示键或原生工具引用交叉验证。没有这些证据的 PermissionRequest、Notification、Stop 或 StopFailure 会延后或缺失，SessionEnd 保留为会话事件。Antigravity Planner DONE 保留为活动证据，只有明确的任务终态事件结束任务。[Claude Hook 字段](https://code.claude.com/docs/en/hooks) · [Antigravity 日志入口](https://antigravity.google/docs/ide/hooks/?app=antigravity-ide-)

## 在 X08E 使用与授权 Git

正式 X08E 应用的设备端和扫码配置步骤见 [X08E AI 智能体中心](agent-x08e-guide.md)。健康检查可返回公开的 `hostId`，供 X08E 在保留原凭据的地址或指纹更新前做无凭据探测。

在 Bridge 的 `config.json` 中添加 `"gitProjects": {"项目ID": "/absolute/path/to/checkout"}` 后重启。键为智能体中心中对应主机的项目 ID。目录必须是操作者明确授权的仓库根目录或 linked worktree；桥接进程需要可执行 Git 并读取该工作区。每次仅执行固定只读查询，有并发、超时和输出预算。支持普通 SHA-1 仓库与关联工作区；分离 HEAD、未创建提交、特殊索引或不支持的 Git 元数据可能限制部分字段。分支名称仅在启用 `publicLabels` 时显示，返回值不包含文件名、源码、Diff 正文或本机路径。工作区查询不提供任务级归因或测试证明。

Git 工作区报告为受限扫描。普通仓库和关联工作区读取自身的 .gitignore 和安全可读的公共 Git 元数据目录 info/exclude。全局忽略配置、子模块和隔离的仓库扩展以覆盖字段提示；缺少应有索引或仓库格式不可解析时返回不可用。状态结果不能用来证明整个工作区完全无修改。
## 托管执行

观察版无需托管依赖。停服后在私有 Bridge 工作目录的 `config.json` 添加 `managed`，按示例替换绝对路径。已有仓库和 Worktree 根是独立、已存在的目录。建议先用测试仓库和专用低权限账号验证平台限制。

```json
{
  "managed": {
    "enabled": true,
    "parallel": 1,
    "providerParallel": {"codex": 1, "claude": 1},
    "providers": {
      "codex": {
        "executable": "/absolute/path/to/codex",
        "acceptExecutionBoundary": true,
        "commandApproval": false,
        "structuredInput": false
      },
      "claude": {"acceptExecutionBoundary": true}
    },
    "projects": {
      "sandbox-project": {
        "root": "/absolute/path/to/repository",
        "worktrees": "/absolute/path/to/managed-worktrees",
        "base": "main",
        "providers": ["codex", "claude"],
        "useExisting": false,
        "allowDiff": false
      }
    }
  }
}
```

上例是配置增量。现有 `lan`、`adapters`、TLS 和观察设置仍需保留。Windows 使用官方 Codex 可执行文件的绝对路径。当前适配器按 Codex CLI **0.152.0** 和 Claude Agent SDK Python **0.2.190** 检查版本。Codex 使用主机原有官方登录，模型目录随当前账户变化。可以在 X08E 明确选择列出的模型，也可在主机设置 `defaultModel`。无该项时保留主机的默认模型策略，模型不可用时报告失败。通过 `approvalPolicy` 可选 `on-request` 或 `untrusted`。开启受支持的命令审批须另设 `commandApproval`。Codex 结构化问题依赖版本中的实验接口，须显式开启 `structuredInput`。

项目已有授权、任务或工作区记录后，原来的项目 ID 绑定到对应的仓库和 Worktree 根。更换根路径时为新目标创建新项目 ID 并重新授权。

允许读取 Diff 时须同时设置 `"allowDiff": true` 和明确范围，例如 `"diffPaths": ["src", "tests"]`。路径相对于仓库根，设备通过独立内容授权访问。超过查询预算时停止读取。

Claude 由主机管理员显式安装可选依赖 `uv sync --locked --extra claude`，其中包含官方 CLI。先依照 Anthropic 的 SDK 部署文档配置受支持的认证及账单。SDK/API 使用可能需要有效的 API 账单、云供应商配置或组织明确授予的订阅能力。Bridge 使用主机已有设置，X08E 只持有自己的 Bridge 配对凭据。当前 Claude 适配器沿用 SDK 的模型配置，可在一轮结束后续接原会话。

Claude 托管是独立运行配置，默认不加载用户或项目设置中的自动放行、Hooks 和插件。管理员可在 Claude 托管配置添加 `denyTools`，把适用于托管工作区的规则交给 SDK 拒绝；主机企业策略仍由官方 CLI 执行。

```text
dormpanel-agent --home <目录> control-doctor
dormpanel-agent --home <目录> clients
dormpanel-agent --home <目录> control-grant <设备ID> sandbox-project task_control approval session_content git_write
dormpanel-agent --home <目录> control-share <任务ID> <另一设备ID>
dormpanel-agent --home <目录> control-queue pause
dormpanel-agent --home <目录> control-queue resume
```

`control-grant` 替换当前设备对项目的全部托管权限，省略权限参数可撤销。另一设备必须已有项目操作授权，管理员可用 `control-share … --remove` 撤销任务共享。正常配对码仍只授予观察和可选已读。设置、真实安装和计费差异见 [Codex App Server](https://developers.openai.com/codex/app-server/)、[Claude SDK 配置](https://code.claude.com/docs/en/agent-sdk/overview)及 [Bridge 安全边界](agent-security.md#托管执行的授权和隐私)。

启动或控制请求若结果未知，可用 `control-doctor` 和 X08E 回执定位隔离任务。主机重启时按已持久化的队列恢复，原运行或派送没有可核实终态时占用相应工作区。管理员在 Provider 端和操作系统中核实进程及子进程停止后，通过 `control-queue release --task <任务ID> --verified-stopped` 释放占用。批准、回答和 Git 命令保留原回执。操作失败后的重复提交应使用同一操作 ID。未确认的 Worktree 保留分支、目录及 SQLite 记录供人工核查。

单主机支持最多 16 个项目、512 条作业、8192 条回执、16384 条最近审计，最多 4 个执行槽及每项目 8 个受管 Worktree。每个执行最多 32 个审批或输入请求，单次请求最长 3 分钟，Prompt 和回复各 12000 UTF-8 字节，Git 查询上限 64 KiB。普通命令预留容量给拒绝、回答、中断和取消。调度器和停服后的 `maintain` 会分批清理超过三天且窗口已关闭的已核实回执，以及超过十四天且没有依赖、未决回执或隔离占用的终态作业。仍有作业引用的可继续会话身份保留。维护沿用原主机身份、配对、权限与观察游标。

`control-doctor` 可检查队列和回执各状态的数量。未知回执应先在主机核对；主机管理员可用 `control-archive <设备ID> <操作ID> --verified` 确认归档已脱离活动或隔离资源的未知回执。仍被隔离的工作区和执行受原有核查限制。

Worktree 的持久化准备、可能已启动、已核实和隔离状态对应独立恢复路径。确定未启动时撤销创建预留或恢复移除前的工作区。启动后的不确定结果保留现场，停服后可用 `control-reconcile-git` 重新核对 Git 元数据及注册状态，并列出仍隔离的工作区。

依赖的任务归属、共享状态、项目与内容权限在派送前重新检查。恢复共享后，仍符合条件的排队任务可以继续；单独撤掉内容权限时只传递当前任务的 Prompt。可信 Provider 活动和有效原生等待维持观察新鲜度。Codex 根据精确的原生轮次去重；身份注册窗口及 Claude 缺少精确轮次关联的重叠期间会记录采集覆盖缺口，其他独立轮次继续观测。已观察到未结束的外部轮次会阻止同一会话的托管续接。

### 专项验证

在 Windows 主机使用 Codex CLI 0.152.0 与模型目录返回的 `gpt-5.6-luna`。Bridge 实际创建会话并执行两轮，第二轮回读第一轮上下文。在独立审批测试中，官方权限请求收到拒绝回执，另一次中断由官方终态确认。两个场景均检查目标文件未产生。

X08E 真机 API 28、1280×800 使用独立 `.agentpr3.testbed` APK。真实 Codex 新任务和真实权限拒绝分别通过一项 instrumentation。配对、提交、回执通过本机 HTTPS，ADB reverse 只承载原 TLS 流量。验收检查 Bridge SQLite 的决定为拒绝，工作区没有被拒绝操作的副作用。复跑使用 `tests/managed_host.py`、已登录的 Codex 与隔离目录，再运行 `AgentManagedAndroidTest`。Wi-Fi 直连以及新的托管提醒在黑屏和勿扰下的完整实机组合仍待验证。

调度、权限、故障恢复及真实 Git Worktree 由 Bridge 专项测试覆盖；真实 Claude 账户执行和 Codex → Claude → Todo 全流程仍待带可用 Claude 认证的主机验证。Android 全量回归复现了已记录的 `WebDavClientTest.lastModifiedFallbackAndTimeout` 及 `SyncV3EngineTest.publishes1024AndRotatesWithoutGlobalCommitLimit` 失败。

首轮审查修复后，Bridge 65 项测试通过，Agent Core JVM、X08E 投影专项测试及 X08E/Phone 构建通过。真机隔离夹具重新通过真实 Codex 批准、拒绝和任务创建。主机收到两种原生决定，分别保存回执。批准用例中 Codex 报告 Windows 拒绝目标文件写入，实际工作区检查确认文件未产生。独立响应故障夹具在 Bridge 持久化后隐藏成功响应，设备新进程通过批量回执恢复原 Todo 关联，主机只有一条创建回执和一个任务。Claude 固定版本输入字段、用量与许可路径进行了确定性检查，真实账户仍待验证。

第二轮审查验证使用真实 CodexPeer 写入锁和可控管道，断言撤销后发送零条旧命令。Git 测试在真实临时仓库注入启动前撤权、变更后失败及结果事务丢失。X08E 隔离包覆盖连续拒绝、关键日志预算、72 条归档重读、解除标记保护和 HTTP 410 后的人工关联及放弃。真机经临时 USB 转发接入隔离 HTTPS Bridge。

第三轮 Android 源码基线为 `d30810aaafa12557b171bd475c8b9d1677cfcccd`。API 28 真机七项专项通过，覆盖 AtomicFile 崩溃文件状态、解除标记、容量、隐藏已接收响应、重启后复用原 operationId、停止重试及人工 Todo 恢复。仅剩备份的集成夹具实际保留了一个对应任务和一条创建回执。Agent Core 的人工冲突及写入失败专项通过。双主机 TLS 重启用例在组合运行出现超时，基线与该分支分别单跑通过。

收尾修复通过隔离 SQLite 和可控时钟验证 GET/POST 关闭证据、截止相等、时钟回拨、重开数据库、提交失败、并发接收和维护回滚。收尾只改 Bridge，复用上述 Android 构建及真机证据。真实 Claude 账户、完整跨 Provider 工作流、Wi-Fi 直连及黑屏和勿扰组合仍属未复验范围。
