# Rust 纯原生 Agent Bridge（`agent-bridge-rs`）实现与验收总结

## 核心成果

已新建纯 Rust 原生单二进制 Agent Bridge 项目 [agent-bridge-rs](file:///D:/Projects/DormPanel/agent-bridge-rs/Cargo.toml)，完全摆脱 Python 运行时与 WebView 浏览器套壳，同时 **100% 兼容 Agent Protocol v1 与既有 `C:\Users\34530\.dormpanel-agent` 数据目录**（X08E 无需重新配对即直接无缝切换并同步）。

| 实测指标 | 原 Python Bridge | 新 Rust 原生 Bridge (`dormpanel-bridge.exe`) |
| --- | --- | --- |
| 分发产物 | Python `.venv` / `.vbs` 或 PyInstaller 多文件包 | **单文件 `10.04 MB` 原生 exe**（内置 SQLite + 纯 Rust TLS） |
| 后台托盘常驻内存 | ~60–80 MB | **实测 `5.1 MB` Private / `16.0 MB` Working Set** |
| 窗口关闭内存释放 | 隐藏窗口不释放 | **独立按需 GUI 子进程，关窗即退出并 100% 释放 GPU/字体内存** |
| 托盘右键菜单 | 仅「显示窗口 / 退出」 | 状态栏、显示窗口、启动/停止/重启、连接新设备二维码、开机自启勾选、打开数据目录、退出 |
| 开机自启开关 | 非打包版隐藏 | 全模式可用，直接读写 Windows 注册表 `HKCU\...\Run` |

---

## 主要实现模块

### 1. 全部 7 项人为限制的可关闭开关与 `relaxedMode`
- [config.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/config.rs)：
  - 保留严格默认值以兼容原有安全模型；新增顶层 `relaxedMode` 一键宽松开关及 7 项逐项开关：
    1. `autoGrantAll`（自动授予已配对设备全部项目完整权限，免逐条 `control-grant`）
    2. `ignoreVersionCheck`（忽略 Codex/Claude 版本号锁死）
    3. `allowFullDiff`（`allowDiff: true` 时允许省略 `diffPaths` 读取整仓 Diff）
    4. `requireExecutionBoundary`（关闭时不强制手写 `acceptExecutionBoundary`；宽松模式下默认开启 `commandApproval` / `structuredInput`）
    5. `defaultUseExisting`（直接使用现有仓库目录，免强制单独建 Worktree 根目录）
    6. `providers.codex.sandbox`（可选 `workspace-write` 或 `danger-full-access`）+ Windows `codex.exe` / `.cmd` 自动路径解析
    7. `autoDiscoverRoots`（指定目录自动扫描全部一级 Git 仓库，同时供给只读 Git 查询与托管执行）

### 2. 协议 v1、Schema 4 存储、日志采集与托管执行
- [protocol.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/protocol.rs) & [store.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/store.rs)：完全兼容 SQLite schema 4（`meta` 表 `host`/`boot` 键名、已配对 `clients`、活动投影、提醒、统计与流式发布）。
- [adapters.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/adapters.rs)、[hooks.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/hooks.rs)、[git_projects.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/git_projects.rs)：实现 Codex / Claude Code / Antigravity 增量日志采集、Claude Hook 管理与只读 Git 查询。
- [managed/mod.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/managed/mod.rs)、[managed/codex.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/managed/codex.rs)、[managed/git.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/managed/git.rs)：实现 `/v1/control/*` 托管控制、权限自动全授权与 `codex app-server` stdio JSON-RPC 适配器。
- [server.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/server.rs) & [tls.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/tls.rs)：基于 `axum` + `hyper` + `tokio-rustls` + `rcgen` 的纯 Rust HTTPS/WSS 服务（含 `fixedInitialBoundary` 同步边界与自签 IP SAN 证书）。

### 3. 原生 Windows 托盘与按需 `egui` 管理窗口
- [desktop/mod.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/desktop/mod.rs)：超轻量托盘守护进程 + 按需 `ui` 子进程分离架构。
- [desktop/tray.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/desktop/tray.rs)、[desktop/autostart.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/desktop/autostart.rs)、[desktop/network.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/desktop/network.rs)：完整右键菜单、Windows 注册表原生开机自启、自动探测局域网私网 IPv4（自动将虚拟网卡排后）。
- [desktop/ui.rs](file:///D:/Projects/DormPanel/agent-bridge-rs/src/desktop/ui.rs)：4 标签页原生中文字体界面（概览与一键配对二维码向导 / 已配对设备与复选框项目权限弹窗 / 可视化设置与宽松模式开关 / 诊断与 Claude Hooks 工具）。

---

## 测试与实机验收结果

1. **自动化测试（全部 PASS）**：
   - `cargo test --manifest-path agent-bridge-rs/Cargo.toml`
   - `protocol_vectors::matches_shared_agent_v1_stream_vector`：通过仓库共享向量 [stream.json](file:///D:/Projects/DormPanel/test-vectors/agent-v1/stream.json) 跨语言校验。
   - `bridge_integration::pairing_snapshot_ingest_and_tls_fingerprint`：通过 TLS 指纹、单次配对码、鉴权、事件入库与快照校验。
   - `bridge_integration::strict_vs_relaxed_managed_switches_and_auto_discover`：验证严格默认行为不变，同时验证 `relaxedMode`、`autoGrantAll`、`allowFullDiff`、`defaultUseExisting`、`autoDiscoverRoots` 与开机自启命令生成。
2. **Release 单文件构建**：
   - `cargo build --manifest-path agent-bridge-rs/Cargo.toml --release` 成功产出 [dormpanel-bridge.exe](file:///D:/Projects/DormPanel/agent-bridge-rs/target/release/dormpanel-bridge.exe)（**10.04 MB**）。
3. **本机与 X08E 实机验收（PASS）**：
   - 停止旧 Python Bridge 并启动 Rust 原生托盘守护进程后，实测内存仅 **5.1 MB Private / 16.0 MB Working Set**。
   - 本机 `https://192.168.1.220:8765/v1/health` 返回原 `hostId`：`7f79cd6f-6f8d-4128-a26b-7dab23d2537a`。
   - X08E（`192.168.1.238`）无需重新配对直接重连成功，界面显示 **`1 / 1 已同步主机`**、**`LAPTOP-6ORBUU2C · 已同步`**、**`Antigravity · AVAILABLE`**。
