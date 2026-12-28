# Rust 纯原生 Agent Bridge 实现计划（`agent-bridge-rs`）

## 目标概述

使用 **纯 Rust 原生单二进制（零 Python/Node 运行时、零 WebView/浏览器套壳）** 构建全新的 DormPanel Agent Bridge（`agent-bridge-rs/`），在 **100% 兼容现有 Agent Protocol v1 与 `~/.dormpanel-agent` 数据目录** 的前提下，彻底解决以下问题：
1. **极致轻量常驻后台**：单 exe（约 8–15 MB），Windows 托盘待机内存 **8–15 MB**、空闲 CPU ≈ 0%，内置 SQLite 与纯 Rust TLS（无需任何外部 DLL 或 `.vbs` 隐藏黑框）。
2. **第一类 7 项人为限制全部改为可关闭开关**：默认保留严格兼容行为，同时提供一键 **「个人宽松模式（`relaxedMode`）」** 及逐项细粒度开关（自动全授权所有项目、忽略 Provider 版本号锁死、允许整仓 Diff、默认开启命令审批/问答、直接使用原仓库目录、可选 Codex 沙箱模式、自动发现指定目录下的所有 Git 仓库、Windows Codex 路径自动解析）。
3. **原生易用托盘与桌面管理端**：开箱即用的原生 Windows 系统托盘右键菜单、原生一键开机自启（写 `HKCU\...\Run`）、局域网 IP 自动探测、一键「连接 X08E / 手机」二维码向导、全图形化设置与项目权限勾选界面。

---

## 需要用户确认的决策

> [!IMPORTANT]
> 请在开始编码前确认以下三点：
> 1. **原生 GUI 框架选择**：
>    - **方案 1（推荐）`egui` + `eframe`**：纯 Rust 代码编写、编译快、单 exe 极稳、二维码/表单/中文字体渲染成熟，关窗即释放渲染上下文回到 ~10 MB 托盘待机。
>    - **方案 2 `Slint`**：内置 Fluent（Windows 11 风格）主题、外观最接近系统自带软件，但需要引入 `.slint` 界面 DSL 且编译稍慢。
> 2. **托管执行的 Provider 范围**：阶段 3 托管执行优先完整支持 **Codex（原生 `codex app-server` stdio JSON-RPC，与本机已装的 `codex-cli` 无缝衔接）**；Claude 托管执行因依赖 Anthropic 官方 Python SDK，是否先保留观察 + Claude Hook 支持（或后续按需再接 Claude CLI）？
> 3. **原 Python `agent-bridge/` 目录保留**：新建独立目录 `agent-bridge-rs/`，保留原 `agent-bridge/` 作为协议对照与现有 CI 兼容，直到 Rust 版验证稳定后再决定是否替换默认发布包。

---

## 整体架构

```mermaid
flowchart LR
    subgraph Desktop["Windows 原生单文件 dormpanel-bridge.exe"]
        Tray["原生系统托盘 (tray-icon + muda)"]
        GUI["原生管理窗口 (按需创建，关窗即销毁释放显存/内存)"]
        AutoStart["原生开机自启 (winreg HKCU\\Run)"]
        Core["Tokio 异步核心"]
        Adapters["日志采集器 (Codex / Claude / Antigravity / Hook)"]
        Managed["托管调度与 Codex App Server (stdio RPC)"]
        SQLite["SQLite (rusqlite bundled, 兼容 schema 4)"]
        HTTPS["HTTPS + WSS 服务 (axum + rustls + rcgen)"]
    end

    X08E["X08E / Phone / fnOS / HA (零改动兼容 Protocol v1)"]

    Tray <--> Core
    GUI <--> Core
    AutoStart -.-> Tray
    Adapters --> SQLite
    Managed <--> SQLite
    Core --> HTTPS
    SQLite <--> HTTPS
    HTTPS <== "LAN HTTPS / WSS (TLS Pinning)" ==> X08E
```

### 核心 Crate 选型（全部纯 Rust / 静态链接）
- **异步与网络**：`tokio`、`axum`（含 `ws`）、`rustls`、`tokio-rustls`、`rcgen`（纯 Rust 生成带私网 IP SAN 的自签 TLS 证书与 SHA-256 指纹）
- **存储与协议**：`rusqlite`（`bundled` 内置 SQLite）、`serde`、`serde_json`、`sha2`、`uuid`（v4 + v7）、`chrono`、`chrono-tz`、`base64`、`rand`
- **系统与桌面原生**：`tray-icon`、`muda`（原生托盘菜单）、`eframe` / `egui`（或 `slint`）、`qrcode`（原生像素绘制二维码）、`arboard`（一键复制剪贴板）、`rfd`（系统原生文件夹选择框）、`if-addrs`（自动枚举本机局域网 IPv4）、`winreg`（Windows 注册表开机自启）

---

## 拟定目录结构与分阶段实现

### [NEW] `agent-bridge-rs/` Cargo 项目结构

```text
agent-bridge-rs/
├── Cargo.toml
├── src/
│   ├── main.rs               # 统一入口：无参数/desktop 启动原生托盘；带子命令作为 CLI
│   ├── config.rs             # config.json 读写、relaxedMode 与 7 项可关闭限制开关、autoDiscoverRoots
│   ├── tls.rs                # 纯 Rust 证书生成/轮换、IP SAN、SHA-256 指纹、单实例文件锁
│   ├── protocol.rs           # Agent Protocol v1 编解码、taskId/eventId 哈希、校验与时间规则
│   ├── store.rs              # SQLite schema 4 兼容存储、去重、游标、提醒、历史、统计与发布流
│   ├── adapters.rs           # Codex rollout / Claude JSONL / Antigravity transcript 采集器
│   ├── hooks.rs              # Claude Code Hook 安装/检查/卸载与事件上报
│   ├── git_projects.rs       # 受控只读 Git 状态查询（支持 autoDiscoverRoots 自动发现）
│   ├── server.rs             # Axum HTTPS/WSS 服务（/v1/health, /v1/pair, /v1/snapshot, /v1/events 等）
│   ├── managed/
│   │   ├── mod.rs            # 托管队列、autoGrantAll 自动全授权、allowFullDiff、UUIDv7 回执与 410 窗口
│   │   ├── codex.rs          # Codex app-server stdio JSON-RPC、Windows 路径自动解析、sandbox/版本开关
│   │   └── git.rs            # 受控 Worktree 与 Diff（支持 useExisting 与全仓 Diff）
│   └── desktop/
│       ├── mod.rs            # 主事件循环：托盘常驻、按需开关原生 GUI 窗口（关窗即释放）
│       ├── tray.rs           # 原生右键菜单（状态/启停/重启/配对/开机自启/打开目录/退出）
│       ├── autostart.rs      # Windows HKCU\Run 原生读写与状态查询
│       ├── network.rs        # 本机私网 IPv4 自动探测与排序（优先真实 WLAN/以太网）
│       └── ui.rs             # 4 标签页原生界面（概览与连接向导 / 已配对设备 / 设置与宽松开关 / 诊断）
└── tests/
    ├── protocol_vectors.rs   # 直接加载 test-vectors/agent-v1/stream.json 校验跨语言一致性
    ├── store_and_server.rs   # 配对、快照、WSS 固定初始边界、提醒已读、历史统计集成测试
    └── managed_switches.rs   # 7 项宽松/可关闭限制开关与严格默认兼容测试
```

---

### 阶段 1：核心协议 v1 + 观察服务 + 7 项配置开关（MVP 可直接连 X08E）
1. **配置与宽松模式（`config.rs`）**：
   - 完全兼容现有 `~/.dormpanel-agent/config.json` 与 `agent.sqlite`（可直接接管现有已配对的 X08E，无需重新配对）。
   - 新增 7 项可关闭限制开关与一键预设 `relaxedMode`：
     - `autoGrantAll`（已配对设备自动拥有全部项目完整权限，免逐条 `control-grant`）
     - `ignoreVersionCheck`（忽略 Codex/Claude 版本号锁死，仅记录告警不阻断）
     - `allowFullDiff`（`allowDiff: true` 时允许省略 `diffPaths` 读取整仓 Diff）
     - `requireExecutionBoundary: false` + 默认开启 `commandApproval` / `structuredInput`
     - `useExisting` 默认 `true`（不强制单独建 Worktree 目录）
     - Codex `sandbox` 可选 `workspace-write` / `danger-full-access` + Windows `codex.exe` 自动解析
     - `autoDiscoverRoots`（指定目录自动发现全部 Git 仓库，同时供给观察与托管）
2. **协议与存储（`protocol.rs`、`store.rs`、`tls.rs`）**：
   - 精确实现 `Agent Protocol v1` 的 `taskId`/`eventId` 派生、状态机、`ACTIVE/STALE/HISTORICAL/TERMINAL` 观察语义、提醒去重与容量回收、以及 `fixedInitialBoundary` 同步边界。
   - 通过 [stream.json](file:///D:/Projects/DormPanel/test-vectors/agent-v1/stream.json) 固定向量测试，确保与 Kotlin `agent-core` / Python Bridge 输出一致。
3. **采集与服务（`adapters.rs`、`git_projects.rs`、`hooks.rs`、`server.rs`）**：
   - 实现 Codex / Claude Code / Antigravity 日志增量扫描、只读 Git 状态查询、以及全套观察 REST + WSS 接口。

---

### 阶段 2：原生 Windows 系统托盘 + 原生 GUI 管理端 + 开机自启
1. **零黑框单文件托盘常驻（`desktop/tray.rs`、`desktop/autostart.rs`）**：
   - 使用 `#![windows_subsystem = "windows"]`（在 CLI 子命令时按需附着父控制台），双击 `dormpanel-bridge.exe` 直接启动，无终端黑框、无 `.vbs` 脚本。
   - 托盘右键菜单包含：
     - 服务状态行（`运行中 · 192.168.1.220:8765` / `已停止`）
     - `显示管理窗口`（默认双击项）
     - `启动` / `停止` / `重启`
     - `连接新设备（配对二维码）`
     - `登录时自动启动`（实时勾选，直接读写 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\DormPanelAgentBridge`）
     - `打开数据与配置目录`
     - `退出`
   - 关闭管理窗口时**销毁 GUI 渲染上下文**，后台仅保留托盘 + Tokio 服务（目标待机内存 8–15 MB）。
2. **原生引导式界面（`desktop/ui.rs`、`desktop/network.rs`）**：
   - **概览与快速连接**：自动列出本机局域网 IPv4 下拉框；一键「连接 X08E / 手机」自动完成初始化/局域网切换/启动服务，弹出带二维码、一键复制 JSON、明文连接参数和 3 步指引的配对窗口（默认勾选允许提醒已读）。
   - **已配对设备**：显示设备 ID、名称、已读权限、托管权限状态（开启 `autoGrantAll` 时显示「全部项目（自动全授权）」），点击「项目权限」弹出中文复选框勾选窗口（不再手打英文命令）。
   - **设置与宽松开关**：图形化表单直接开关 `publicLabels`、`hostLabel`、`autoDiscoverRoots`（原生文件夹选择框）、`managed.enabled`、`relaxedMode` 及全部 7 项细粒度开关，点「保存并生效」自动无缝热重启服务。
   - **诊断与工具**：内置 `doctor` 诊断视图、Claude Hooks 一键安装/检查/卸载、打开配置目录。

---

### 阶段 3：Rust 原生托管执行与远程审批（Codex App Server）
1. **托管控制引擎（`managed/mod.rs`、`managed/git.rs`）**：
   - 实现 `/v1/control` 全套 REST 接口（`snapshot`、`tasks`、`receipts`、UUIDv7 接收窗口与 410、命令队列、审批与问答请求生命周期、Worktree 创建/清理与受控 Diff）。
   - 接入 `autoGrantAll`、`allowFullDiff`、`useExisting` 与 `autoDiscoverRoots`。
2. **Codex 原生适配器（`managed/codex.rs`）**：
   - 异步拉起 `codex app-server --listen stdio://`，实现完整 JSON-RPC 对话、模型枚举、权限审批/拒绝、结构化问答与中断。
   - 支持 Windows 自动定位 `codex.exe`、`ignoreVersionCheck` 与可配置 `sandbox`。

---

## 验证计划

### 自动化测试
1. **协议向量对齐测试**：
   ```powershell
   cargo test --manifest-path agent-bridge-rs/Cargo.toml --test protocol_vectors
   ```
2. **存储、HTTPS/WSS 同步与宽松开关全量测试**：
   ```powershell
   cargo test --manifest-path agent-bridge-rs/Cargo.toml
   ```
3. **Release 单二进制构建与体积检查**：
   ```powershell
   cargo build --manifest-path agent-bridge-rs/Cargo.toml --release
   ```

### 实机与桌面端验证
1. 停止原 Python Bridge，直接运行 `agent-bridge-rs/target/release/dormpanel-bridge.exe`（复用现有 `C:\Users\34530\.dormpanel-agent`）。
2. 验证后台资源占用：关窗缩至托盘后，在任务管理器核对内存占用（目标 8–20 MB）与空闲 CPU（接近 0%）。
3. 验证托盘右键菜单、一键开机自启（核对注册表项）、局域网 IP 自动探测与一键配对二维码窗口。
4. 验证 X08E（`192.168.1.238`）无需重新配对直接自动重连显示「已同步」，实时观察本机 Antigravity / Codex 活动；开启「个人宽松模式」与自动发现目录后，验证 X08E「托管任务」直接可见已发现项目并可发起 Codex 任务与远程审批。
