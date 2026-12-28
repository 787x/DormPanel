use anyhow::{Context, Result, bail};
use regex::Regex;
use serde_json::{Value, json};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::Arc;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, Command};
use tokio::sync::{Mutex, oneshot};
use std::collections::HashMap;

use crate::config::{BridgeConfig, ManagedProviderConfig, resolve_codex_executable};

pub const SUPPORTED_CODEX: &str = "0.152.0";

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

#[derive(Debug, Clone)]
pub struct CodexProvider {
    pub executable: PathBuf,
    pub version: String,
    pub version_mismatch: bool,
    pub command_approval: bool,
    pub structured_input: bool,
    pub default_model: Option<String>,
    pub approval_policy: String,
    pub sandbox: String,
    pub models: Vec<Value>,
}

#[derive(Debug, Clone)]
pub struct ProviderDiagnostic {
    pub available: bool,
    pub version: Option<String>,
    pub version_mismatch: bool,
    pub reason: Option<String>,
}

impl CodexProvider {
    pub fn load(bridge_cfg: &BridgeConfig, opts: &ManagedProviderConfig) -> (Option<Self>, ProviderDiagnostic) {
        let Some(exe) = resolve_codex_executable(opts.executable.as_deref()) else {
            return (
                None,
                ProviderDiagnostic {
                    available: false,
                    version: None,
                    version_mismatch: false,
                    reason: Some("codex executable not found".into()),
                },
            );
        };

        let require_boundary = bridge_cfg.effective_require_execution_boundary();
        if require_boundary && opts.accept_execution_boundary != Some(true) {
            return (
                None,
                ProviderDiagnostic {
                    available: false,
                    version: None,
                    version_mismatch: false,
                    reason: Some("acceptExecutionBoundary is required in strict mode".into()),
                },
            );
        }

        let detected = detect_codex_version(&exe);
        let ignore_ver = opts
            .ignore_version_check
            .unwrap_or_else(|| bridge_cfg.effective_ignore_version_check());
        let mismatch = detected.as_deref() != Some(SUPPORTED_CODEX);
        if mismatch && !ignore_ver {
            return (
                None,
                ProviderDiagnostic {
                    available: false,
                    version: detected,
                    version_mismatch: true,
                    reason: Some(format!(
                        "codex version mismatch (expected {SUPPORTED_CODEX}; enable ignoreVersionCheck to allow)"
                    )),
                },
            );
        }

        let approval_policy = opts
            .approval_policy
            .clone()
            .unwrap_or_else(|| "on-request".to_string());
        if !matches!(approval_policy.as_str(), "on-request" | "untrusted") {
            return (
                None,
                ProviderDiagnostic {
                    available: false,
                    version: detected,
                    version_mismatch: mismatch,
                    reason: Some("invalid approvalPolicy".into()),
                },
            );
        }

        let sandbox = opts
            .sandbox
            .clone()
            .unwrap_or_else(|| "workspace-write".to_string());
        if !matches!(sandbox.as_str(), "workspace-write" | "danger-full-access") {
            return (
                None,
                ProviderDiagnostic {
                    available: false,
                    version: detected,
                    version_mismatch: mismatch,
                    reason: Some("invalid sandbox mode".into()),
                },
            );
        }

        let command_approval = opts.command_approval.unwrap_or(bridge_cfg.relaxed_mode);
        let structured_input = opts.structured_input.unwrap_or(bridge_cfg.relaxed_mode);

        let provider = Self {
            executable: exe,
            version: detected.clone().unwrap_or_else(|| "unknown".to_string()),
            version_mismatch: mismatch,
            command_approval,
            structured_input,
            default_model: opts.default_model.clone(),
            approval_policy,
            sandbox,
            models: Vec::new(),
        };

        (
            Some(provider),
            ProviderDiagnostic {
                available: true,
                version: detected,
                version_mismatch: mismatch,
                reason: None,
            },
        )
    }

    pub fn capabilities_json(&self) -> Value {
        json!({
            "version": self.version,
            "versionMismatch": self.version_mismatch,
            "create": true,
            "continue": true,
            "interrupt": true,
            "steer": true,
            "approval": true,
            "commandApproval": self.command_approval,
            "structuredInput": self.structured_input,
            "models": self.models,
            "mode": self.sandbox,
            "defaultModel": self.default_model,
            "approvalPolicy": self.approval_policy,
        })
    }

    pub async fn open_peer(&self, cwd: &Path) -> Result<CodexPeer> {
        let mut cmd = build_codex_command(&self.executable, &[
            "app-server",
            "--listen",
            "stdio://",
            "-c",
            "mcp_servers={}",
            "-c",
            "web_search=\"disabled\"",
        ]);
        cmd.current_dir(cwd)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        #[cfg(windows)]
        cmd.creation_flags(CREATE_NO_WINDOW);

        let mut child = cmd.spawn().context("failed to spawn codex app-server")?;
        let stdin = child.stdin.take().context("missing codex stdin")?;
        let stdout = child.stdout.take().context("missing codex stdout")?;
        let peer = CodexPeer::new(child, stdin, stdout);

        peer.rpc(
            "initialize",
            json!({
                "clientInfo": {"name": "dormpanel-bridge-rs", "version": "0.2.0"},
                "capabilities": {"experimentalApi": self.structured_input}
            }),
        )
        .await?;
        peer.notify("initialized", json!({})).await?;
        Ok(peer)
    }

    pub async fn discover_models(&mut self, cwd: &Path) -> Result<()> {
        let peer = self.open_peer(cwd).await?;
        let res = peer.rpc("model/list", json!({"limit": 32})).await;
        peer.close().await;
        if let Ok(val) = res {
            if let Some(arr) = val.get("data").and_then(|v| v.as_array()) {
                self.models = arr
                    .iter()
                    .filter(|r| r.get("hidden").and_then(|h| h.as_bool()) != Some(true))
                    .filter_map(|r| {
                        let id = r.get("model")?.as_str()?;
                        let efforts: Vec<Value> = r
                            .get("supportedReasoningEfforts")
                            .and_then(|e| e.as_array())
                            .map(|a| {
                                a.iter()
                                    .filter_map(|x| x.get("reasoningEffort").cloned())
                                    .collect()
                            })
                            .unwrap_or_default();
                        Some(json!({"id": id, "efforts": efforts}))
                    })
                    .collect();
            }
        }
        Ok(())
    }
}

pub fn detect_codex_version(executable: &Path) -> Option<String> {
    let mut cmd = std::process::Command::new(if is_cmd_script(executable) {
        Path::new("cmd.exe")
    } else {
        executable
    });
    if is_cmd_script(executable) {
        cmd.arg("/c").arg(executable).arg("--version");
    } else {
        cmd.arg("--version");
    }
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let out = cmd.output().ok()?;
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    let re = Regex::new(r"\b(\d+\.\d+\.\d+)\b").ok()?;
    re.captures(&text).map(|c| c[1].to_string())
}

fn is_cmd_script(path: &Path) -> bool {
    path.extension()
        .and_then(|e| e.to_str())
        .map(|e| e.eq_ignore_ascii_case("cmd") || e.eq_ignore_ascii_case("bat"))
        .unwrap_or(false)
}

fn build_codex_command(executable: &Path, args: &[&str]) -> Command {
    if is_cmd_script(executable) {
        let mut c = Command::new("cmd.exe");
        c.arg("/c").arg(executable).args(args);
        c
    } else {
        let mut c = Command::new(executable);
        c.args(args);
        c
    }
}

pub struct CodexPeer {
    child: Arc<Mutex<Child>>,
    stdin: Arc<Mutex<ChildStdin>>,
    next_id: Arc<Mutex<u64>>,
    pending: Arc<Mutex<HashMap<u64, oneshot::Sender<Result<Value>>>>>,
    pub incoming_rx: Mutex<tokio::sync::mpsc::UnboundedReceiver<Value>>,
}

impl CodexPeer {
    fn new(child: Child, stdin: ChildStdin, stdout: tokio::process::ChildStdout) -> Self {
        let pending: Arc<Mutex<HashMap<u64, oneshot::Sender<Result<Value>>>>> =
            Arc::new(Mutex::new(HashMap::new()));
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        let pending_clone = pending.clone();

        tokio::spawn(async move {
            let mut reader = BufReader::new(stdout);
            let mut line = String::new();
            loop {
                line.clear();
                match reader.read_line(&mut line).await {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        let trimmed = line.trim();
                        if trimmed.is_empty() {
                            continue;
                        }
                        let Ok(msg) = serde_json::from_str::<Value>(trimmed) else { continue };
                        if msg.get("method").is_none() {
                            if let Some(id) = msg.get("id").and_then(|v| v.as_u64()) {
                                if let Some(sender) = pending_clone.lock().await.remove(&id) {
                                    if let Some(err) = msg.get("error") {
                                        let _ = sender.send(Err(anyhow::anyhow!("rpc error: {err}")));
                                    } else {
                                        let _ = sender.send(Ok(msg.get("result").cloned().unwrap_or(Value::Null)));
                                    }
                                    continue;
                                }
                            }
                        }
                        let _ = tx.send(msg);
                    }
                }
            }
        });

        Self {
            child: Arc::new(Mutex::new(child)),
            stdin: Arc::new(Mutex::new(stdin)),
            next_id: Arc::new(Mutex::new(1)),
            pending,
            incoming_rx: Mutex::new(rx),
        }
    }

    pub async fn rpc(&self, method: &str, params: Value) -> Result<Value> {
        let id = {
            let mut guard = self.next_id.lock().await;
            let current = *guard;
            *guard += 1;
            current
        };
        let (tx, rx) = oneshot::channel();
        self.pending.lock().await.insert(id, tx);
        let line = serde_json::to_string(&json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        }))?;
        {
            let mut stdin = self.stdin.lock().await;
            stdin.write_all(line.as_bytes()).await?;
            stdin.write_all(b"\n").await?;
            stdin.flush().await?;
        }
        match tokio::time::timeout(std::time::Duration::from_secs(30), rx).await {
            Ok(Ok(res)) => res,
            Ok(Err(_)) => bail!("codex peer disconnected"),
            Err(_) => bail!("codex rpc timeout for {method}"),
        }
    }

    pub async fn notify(&self, method: &str, params: Value) -> Result<()> {
        let line = serde_json::to_string(&json!({
            "jsonrpc": "2.0",
            "method": method,
            "params": params,
        }))?;
        let mut stdin = self.stdin.lock().await;
        stdin.write_all(line.as_bytes()).await?;
        stdin.write_all(b"\n").await?;
        stdin.flush().await?;
        Ok(())
    }

    pub async fn reply(&self, id: Value, result: Value) -> Result<()> {
        let line = serde_json::to_string(&json!({
            "jsonrpc": "2.0",
            "id": id,
            "result": result,
        }))?;
        let mut stdin = self.stdin.lock().await;
        stdin.write_all(line.as_bytes()).await?;
        stdin.write_all(b"\n").await?;
        stdin.flush().await?;
        Ok(())
    }

    pub async fn close(&self) {
        let mut child = self.child.lock().await;
        let _ = child.kill().await;
    }
}
