# DormPanel AI 智能体多端使用指南

## 电脑直连

1. 在电脑启动 Agent Bridge。仅观察模式可独立运行，Codex、Claude Code、Antigravity 按现有 Provider 采集配置提供记录。启用托管执行前，先在电脑端明确工作区、Provider 和设备权限。
2. X08E 打开「AI 智能体 → 主机配置」。Phone 打开「课表 → 管理 → AI 智能体 → 主机与安全配对」，粘贴短期配对 JSON。与电脑端核对 HTTPS 地址、源主机身份和证书 SHA-256。Android 17 及以上版本使用 Phone AI 连接时会申请局域网访问权限。
3. 在 Bridge 查看配对设备 ID。针对指定项目执行 `control-grant`，然后通过 `control-share` 决定既有托管任务对其他设备的可见性。审批、任务控制、会话内容和 Git 权限分别授权。对观察设备保留默认观察权限。

### Phone 日常操作

「实时」显示当前配置主机的观察投影，「队列」提供授权项目、新建及托管任务详情，「历史」可查看历史和提醒，「统计」通过 Bridge 读取时间窗口。打开审批前会再次读取当前请求。连接断开后原控制回执仍按原操作号核对。

Phone 默认在应用前台同步。主机设置可开启独立系统通知，或主动启动最多两小时的后台同步。可从服务通知或 AI 设置停止，也会遵守系统数据同步服务时限。系统拒绝权限、强制停止或终止进程后，行为以系统实际状态为准。桌面可添加「AI 状态」与「AI 近期任务」小组件。每个实例可设置主机、Provider 或项目，小组件共享应用数据源。

在 Todo 条目选择「AI 任务」，可带原待办身份打开智能体队列。创建时验证数据集、清单、任务和期次；可在任务详情关联已有 Todo、解除关联、保存回复为 Todo 或备忘、手动完成原 Todo。待核对的远端创建使用原操作日志。存在共享数据集且设备加入 Hub 协作时，可明确发布或解除共享关系。

## fnOS Agent Hub

1. 在 fnOS 的 **HTTPS** 管理页打开「AI 智能体」，启用 Hub。保持 fnOS 网关管理会话；直接暴露 Node Unix Socket 会破坏系统身份边界。
2. 每台 Bridge 运行 `dormpanel-agent pair` 和 `dormpanel-agent tls-public`。在「添加主机」填写名称、短期配对 JSON 和公共 PEM。Hub 校验证书、SAN、指纹与源主机身份，当前支持带明确端口的私网 IPv4 地址。
3. Web 控制使用「绑定个人控制配对」。按需给该 Bridge 设备授予项目权限。CLI/MCP 和移动客户端必须各自签发另一套 Bridge 配对；移除 Hub 路由和撤销 Bridge 设备是两项独立操作。
4. 各主机的独立 WSS 游标用于确认观察状态。离线时可展示带时间的最后缓存。历史和统计从对应的 Bridge 查询，各主机的时间窗和覆盖范围应分别核对。

### 移动客户端监听

管理员可在 FPK 私有数据目录的 `agent-hub/` 下配置三个文件，并正常重启 FPK。文件仅授予包用户读取权限，目录仅授予包用户访问权限。证书须为监听的私网 IP 签发，并在 SAN 中列出该 IP。

- `listener.json` 例值为 `{"enabled":true,"url":"https://192.168.1.20:8766"}`。
- `listener.pem` 存放 Hub 的公开证书。
- `listener.key` 存放同一证书的私钥。

监听默认关闭。启用后在 Web 主机详情选择「签发移动端配对」，为每个设备准备独立的 Bridge 短期配对码。Phone 可粘贴 Hub JSON。X08E 可在 AI 主机配置中填写 JSON 的 URL、指纹、hostId 和短期 code。Hub URL 包含 `/hub/v1/<sourceHostId>`；它保留源主机身份，同时绑定独立的 Hub 设备身份和上游 Bridge 设备。旧 Android 客户端仍可直连 Bridge。需要切换同一源的连接路径时，先核对未完成的原操作，然后通过新配对显式切换该设备的路由。

签发时可选择加入管理员的协作范围。同一范围可共享提醒处理标记与已明确发布的 Todo 关系。Bridge 设备已读、通知消费、协作标记和 Provider 请求终态分别记录。协作标记随在线同步边界传播，已经显示的通知或声音无法撤回。Todo 关系只存身份与修订号，解除写入修订标记。恢复设备先回读修订，再决定是否分享。移动配对也可单独授权查看 fnOS 业务操作摘要，包括独立管理员待批、正在执行、已结束、失败和未知结果。业务记录以 fnOS 安装身份为来源。

### 跨主机工作流

在 Web 页面添加 2 至 8 个步骤，指定实际主机、工作区、Provider 和前序依赖。每个工作流最多同时有两步交由 Bridge 执行。Hub 先保存意图与 UUIDv7，再由各 Bridge 安排自己的运行槽和工作区。Hub 重启后查询原回执，未知结果会阻止后续派送。

需要人工确认的步骤，在执行成功后提交用户核对过的有界摘要。摘要和任务引用可作为后续步骤的数据。请预先准备目标仓库并核对实际提交或其他版本证据。同名分支、同名仓库和不同主机上的本地路径各自解释。取消工作流会停止后续派送，远端已接收任务的停止由对应 Bridge 处理。

### CLI 与 MCP

从现有 fnOS 包用户入口执行 `dormpanel-cli ai hosts list --json`，或在 MCP 客户端查找 `ai_hosts_list`。先在 Web 主机详情授权本机 CLI/MCP 观察。写入还需要专用 Bridge 配对、项目授权、「CLI / MCP 与业务操作」中的提交权限，以及管理员对具体输入的批准。

`ai.approvals.request` 申请独立批准，管理员在 HTTPS Web 页面核对参数。实际提交发送原 fnOS operationId 和 approvalId。CLI 的 `operations receipt` 读本地回执，`ai receipts get` 接收 `host` 和 `originalOperationId`，通过原绑定查询 Bridge。MCP 只能读取脱敏待处理事项，Provider 请求由具备权限的人类客户端处理。

## Home Assistant

在「设置 → 设备与服务 → DormPanel → 配置」添加只读短期配对 JSON 和对应公开证书。Bridge 直连使用 `pair`，Hub 使用独立移动配对，并选择本设备独立。对同一源只保留一条路径。实体按稳定源主机 ID 注册。离线后指标不可用，未知 Token 保持未知。管理员可在 Bridge 配置中显式设置 `"publicQueueCount": true`，向观察设备提供全主机排队总数，该投影不含工作区或队列任务。未开启时排队传感器保持未知。

下例在**用户配置**后用权限请求点亮指示灯。替换灯实体与源主机 ID，按需复制到通知自动化并把 `kind` 改为 `COMPLETED` 或 `FAILED`。持续离线可用连接传感器的状态触发器，设置 `to: offline` 和适当的 `for`。

```yaml
alias: AI 等待确认时点亮指示灯
triggers:
  - trigger: event
    event_type: dormpanel_agent_alert
    event_data:
      kind: PERMISSION
      host_id: 请替换为实际源主机ID
actions:
  - action: light.turn_on
    target:
      entity_id: light.desk_status
```

HA 将事件去重记录持久化后才派送自动化。两步之间若进程中断，该事件可能少一次派送。首次快照和重连回放只用于观察恢复。HA 无 AI 控制或审批服务。

## Bridge 安装、升级和卸载

### Windows

解压 x64 便携包，双击 `windows-desktop.cmd`。在管理窗口初始化、启动并查看本机服务。启用 LAN 前填入电脑上的私网 IP，更新证书后在各客户端重新核对。配对二维码含短期配对资料。Provider、队列、项目和设备授权分别在管理窗口操作。托盘关闭窗口后可留驻，使用托盘「退出」时会提示托管进程与审批可能受到影响。「登录时启动设置」管理当前 Windows 用户的自启，移动程序目录或卸载前可先关闭。

从源码在 Windows 生成便携包时，运行 `agent-bridge/deploy/build-windows.ps1 -OutputDirectory <新目录>`。结果含可执行入口、运行时、第三方依赖清单、许可证、构建信息和 SHA-256。便携包中的 CLI 仍可独立运行。

### macOS 与 Linux

使用 Python 3.11 或以上，需有可用的 `venv` 和 pip；也可以将 `DORMPANEL_BRIDGE_UV` 指向已安装的 uv 可执行文件。候选 wheel 为通用 Python 包，各架构仍需相应运行依赖的 wheel。用 `uv build --wheel` 生成 wheel，`uv export --locked --no-dev --no-emit-project --output-file requirements.lock` 生成含哈希依赖表。使用 `sh deploy/install-posix.sh <wheel> requirements.lock` 安装或原位升级。脚本在验证新运行环境后切换用户级 CLI。默认入口为 `~/.local/bin/dormpanel-agent`。

先运行 `dormpanel-agent init`。可前台用 `dormpanel-agent serve`，也可用 `sh deploy/service-posix.sh install` 配置用户服务，再通过同一脚本的 `start`、`stop`、`restart`、`status`、`logs` 管理。Linux 使用 systemd 用户实例，macOS 使用 LaunchAgent。官方 Provider 仍由用户自行安装并授权；Claude SDK 是按需组件。

### 数据与恢复

升级前正常停服，单独保留 Bridge 的私有工作目录（默认 `~/.dormpanel-agent`），包括配置、TLS、SQLite 和任何未核对的操作。更换程序文件时继续使用同一 `--home`。关闭用户服务或删除程序包不影响数据目录。回退前核对数据库的版本兼容性，格式无法读取应停止并从升级前快照恢复。工作区占用不明时先人工核对，沿用 `control-doctor` 与明确的 `--verified`、`--verified-stopped` 操作。

fnOS Hub 存储在 FPK 私有 `var/agent-hub/`，独立于课程 Workspace。原位 FPK 更新保留该目录；课程加密备份的保留范围仍按课程备份说明。需要单独备份 Hub 时，在应用正常停止后保护其凭据、TLS 私钥及操作账本，并按私有权限还原。

若测试机已安装相同版本，构建和验证 FPK 时可显式设置 `DORMPANEL_FPK_CANDIDATE_VERSION` 为更高的测试安装版本。该选项只更改候选 FPK 的安装清单版本，应用身份与已签名公开版本仍按仓库既有发布约定管理。

## 核对原操作与管理长期运行

- **Phone** 在托管队列打开「操作回执」，可浏览本机记录、分页查看 Bridge 回执、按 UUID 核对、停止主动重试及恢复 Todo 意图。未确认的提交保留当前输入，按原参数提交会复用原操作身份。「停止主动重试」和「解除本机重试关联」仅改变本机恢复行为。保存回复时以源主机、Agent 任务、真实数据集和保存位置确定记录身份；需要独立记录时填写不同的另存用途。重读后若记录已存在，保留现有内容。
- **fnOS 管理页** 打开「恢复原操作」可查工作流创建和控制回执。响应超时可在原表单保留参数再次提交。重新打开浏览器时可从已保存的操作索引核对原结果。工作流详情可核对原操作并查看阻塞原因，归档已结束的工作流可腾出活动容量。取消只关闭后续派送，远端已受理步骤继续由 Bridge 管理。
- **fnOS Todo** 在 HTTPS Todo 管理页从指定期次打开「关联 AI 任务」，选择已经授权的主机和项目，提交可编辑的 Prompt，或选择已有任务。发布或解除使用共享关联的当前修订，应用仍通过既有 Todo 入口由人确认业务完成。手机和 X08E 使用原 Hub 协作项目权限读取共享关系。本机 Todo 使用各自数据域。
- **Hub 维护** 在网页可查看并整理操作日志，普通操作容量 15,360 条，关键控制可用总容量 16,384 条。每个 Todo 协作范围容量 1,024 条，解除标记保留以拒绝离线旧修订。主机详情的「更新地址或证书」需要新地址、公开证书及 SHA-256 指纹，确认后以原观察配对验证同一源主机。Hub 恢复连接后可用原授权继续查旧回执。

## 第二轮恢复与维护入口

- Web 控制草稿只能在原确认授权下提交。重新绑定后可复制普通输入，重新打开目标并确认。已经可能派送的操作继续从「恢复原操作」按原 UUIDv7 核对。
- CLI/MCP 使用创建响应中的工作流 ID 直接查询活动或归档记录。保留期外仅返回可用性错误。待批准记录的独立授权已失效时需重新申请。
- 从 Todo 创建 Agent 任务后，可在「恢复原操作」按原回执恢复或放弃原关联。关联恢复可识别已经提交的相同关系，并保护后来建立的关系和解除标记。Agent 任务不会因其关联恢复失败而被重建。
- 原 Todo、清单或期次已不可用时，可在 Agent 任务中正常解除。Agent 任务本身已归档或永久不可达时，所属管理员可在「管理失效 Todo 引用」按 Host ID 查询并明确清理指定关系。
- 工作流归档页可整理到期历史。操作日志整理入口按分桶分批检查，未核对或仍被活动流程引用的回执继续保留。普通历史届满后仍保持原防重放边界。
