#![cfg_attr(all(windows, not(debug_assertions)), windows_subsystem = "windows")]

use anyhow::Result;
use clap::{Parser, Subcommand};
use serde_json::json;
use std::io::Read;
use std::path::PathBuf;

use dormpanel_bridge::config::{BridgeConfig, default_home, resolve_codex_executable, validate_lan_ip};
use dormpanel_bridge::desktop;
use dormpanel_bridge::hooks::{default_claude_settings, manage_claude_hooks, report_claude_event};
use dormpanel_bridge::managed::set_grants;
use dormpanel_bridge::server::run_https_server;
use dormpanel_bridge::store::Store;
use dormpanel_bridge::tls::{ServerLock, cert_fingerprint, generate_tls, read_public_pem};

#[derive(Parser)]
#[command(name = "dormpanel-bridge", version = "0.2.0", about = "DormPanel Native Rust Agent Bridge")]
struct Cli {
    #[arg(long, global = true)]
    home: Option<PathBuf>,

    #[command(subcommand)]
    command: Option<Commands>,
}

#[derive(Subcommand)]
enum Commands {
    /// Launch ultra-lightweight native tray daemon (default when no subcommand is given)
    Desktop {
        #[arg(long)]
        start_hidden: bool,
    },
    /// Open the native management GUI window (exits and releases GPU/font memory on close)
    Ui {
        #[arg(long)]
        open_pair: bool,
    },
    /// Initialize Bridge working directory and TLS certificate
    Init {
        #[arg(long)]
        lan: Option<String>,
        #[arg(long, default_value_t = 8765)]
        port: u16,
        #[arg(long)]
        relaxed: bool,
    },
    /// Renew TLS certificate and optionally switch LAN IP
    RenewTls {
        #[arg(long)]
        lan: Option<String>,
        #[arg(long)]
        local_only: bool,
    },
    /// Run HTTPS/WSS Bridge server in foreground
    Serve,
    /// Show Bridge identity, URL, and certificate fingerprint
    Info,
    /// Run storage, adapter, and config diagnostics
    Doctor,
    /// Generate short-lived pairing JSON
    Pair {
        #[arg(long)]
        ack: bool,
    },
    /// List paired devices
    Clients,
    /// Revoke a paired device by client ID
    Revoke { client_id: String },
    /// Print public TLS certificate PEM
    TlsPublic,
    /// Set project control scopes for a device
    ControlGrant {
        client_id: String,
        project_id: String,
        scopes: Vec<String>,
    },
    /// Install, check, or uninstall Claude Code hooks
    ClaudeHooks {
        action: String,
        #[arg(long)]
        settings: Option<PathBuf>,
    },
    /// Internal fail-open Claude Code hook event reporter (reads JSON from stdin)
    ClaudeEvent,
}

#[cfg(windows)]
fn maybe_attach_parent_console_early() {
    // Inspect raw args BEFORE clap parses so --help, --version, and parse errors print to parent console.
    let raw: Vec<String> = std::env::args().skip(1).collect();
    let is_gui_launch = raw.is_empty()
        || raw
            .iter()
            .any(|a| a == "desktop" || a == "ui");
    if !is_gui_launch {
        unsafe {
            windows_sys::Win32::System::Console::AttachConsole(u32::MAX);
        }
    }
}

#[cfg(not(windows))]
fn maybe_attach_parent_console_early() {}

fn main() -> Result<()> {
    maybe_attach_parent_console_early();

    let cli = Cli::parse();
    let home = cli.home.unwrap_or_else(default_home);

    match cli.command {
        None => desktop::run_tray_daemon(home, false),
        Some(Commands::Desktop { start_hidden }) => desktop::run_tray_daemon(home, start_hidden),
        Some(Commands::Ui { open_pair }) => desktop::run_ui_window(home, open_pair),
        Some(Commands::Init { lan, port, relaxed }) => {
            if let Some(ip) = &lan {
                validate_lan_ip(ip)?;
            }
            std::fs::create_dir_all(&home)?;
            let mut cfg = BridgeConfig::default();
            cfg.lan = lan;
            cfg.port = port;
            cfg.relaxed_mode = relaxed;
            let sha = generate_tls(&home, cfg.lan.as_deref())?;
            cfg.save(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            println!(
                "{}",
                serde_json::to_string_pretty(&json!({
                    "url": cfg.url(),
                    "hostId": store.host_id,
                    "sha256": sha,
                }))?
            );
            Ok(())
        }
        Some(Commands::RenewTls { lan, local_only }) => {
            let mut cfg = BridgeConfig::load(&home)?;
            if local_only {
                cfg.lan = None;
            } else if let Some(ip) = lan {
                validate_lan_ip(&ip)?;
                cfg.lan = Some(ip);
            }
            let slot = format!("slot-{}", uuid::Uuid::new_v4().simple());
            let dir = home.join("tls").join(&slot);
            let sha = generate_tls(&dir, cfg.lan.as_deref())?;
            cfg.tls_slot = Some(slot);
            cfg.save(&home)?;
            println!(
                "{}",
                serde_json::to_string_pretty(&json!({
                    "url": cfg.url(),
                    "sha256": sha,
                }))?
            );
            Ok(())
        }
        Some(Commands::Serve) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let _lock = ServerLock::acquire(&home)?;
            let rt = tokio::runtime::Builder::new_multi_thread()
                .enable_all()
                .build()?;
            rt.block_on(async {
                let (tx, rx) = tokio::sync::watch::channel(false);
                tokio::spawn(async move {
                    let _ = tokio::signal::ctrl_c().await;
                    let _ = tx.send(true);
                });
                run_https_server(home, cfg, store, rx).await
            })
        }
        Some(Commands::Info) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let sha = cert_fingerprint(&home, &cfg)?;
            println!(
                "{}",
                serde_json::to_string_pretty(&json!({
                    "version": "0.2.0",
                    "protocol": 1,
                    "url": cfg.url(),
                    "hostId": store.host_id,
                    "sha256": sha,
                    "relaxedMode": cfg.relaxed_mode,
                    "autoGrantAll": cfg.effective_auto_grant_all(),
                }))?
            );
            Ok(())
        }
        Some(Commands::Doctor) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let storage = store.doctor_storage()?;
            let codex_exe = resolve_codex_executable(
                cfg.managed
                    .as_ref()
                    .and_then(|m| m.providers.get("codex"))
                    .and_then(|c| c.executable.as_deref()),
            );
            println!(
                "{}",
                serde_json::to_string_pretty(&json!({
                    "storage": storage,
                    "codexExecutable": codex_exe.map(|p| p.to_string_lossy().into_owned()),
                    "gitProjects": cfg.effective_git_projects().keys().collect::<Vec<_>>(),
                    "managedProjects": cfg.effective_managed_projects().keys().collect::<Vec<_>>(),
                    "relaxedMode": cfg.relaxed_mode,
                }))?
            );
            Ok(())
        }
        Some(Commands::Pair { ack }) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let code = store.create_pair_code(ack)?;
            let sha = cert_fingerprint(&home, &cfg)?;
            println!(
                "{}",
                serde_json::to_string_pretty(&json!({
                    "url": cfg.url(),
                    "sha256": sha,
                    "hostId": store.host_id,
                    "version": 1,
                    "code": code,
                    "expiresInSeconds": 300,
                }))?
            );
            Ok(())
        }
        Some(Commands::Clients) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let list: Vec<_> = store
                .clients()?
                .into_iter()
                .map(|c| json!({"id": c.id, "label": c.label, "ack": if c.ack { 1 } else { 0 }}))
                .collect();
            println!("{}", serde_json::to_string_pretty(&list)?);
            Ok(())
        }
        Some(Commands::Revoke { client_id }) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let revoked = store.revoke_client(&client_id)?;
            println!("{}", serde_json::to_string_pretty(&json!({ "revoked": revoked }))?);
            Ok(())
        }
        Some(Commands::TlsPublic) => {
            let cfg = BridgeConfig::load(&home)?;
            print!("{}", read_public_pem(&home, &cfg)?);
            Ok(())
        }
        Some(Commands::ControlGrant {
            client_id,
            project_id,
            scopes,
        }) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let res = set_grants(&store, &client_id, &project_id, &scopes)?;
            println!("{}", serde_json::to_string_pretty(&res)?);
            Ok(())
        }
        Some(Commands::ClaudeHooks { action, settings }) => {
            let cfg = BridgeConfig::load(&home)?;
            let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
            let path = settings.unwrap_or_else(default_claude_settings);
            let res = manage_claude_hooks(&home, &path, &action, &store)?;
            println!("{}", serde_json::to_string_pretty(&res)?);
            Ok(())
        }
        Some(Commands::ClaudeEvent) => {
            // Fail-open: never emit stdout/stderr or non-zero exit code to Claude Code.
            if let Ok(cfg) = BridgeConfig::load(&home) {
                let mut buf = Vec::new();
                if std::io::stdin()
                    .take(1024 * 1024 + 1)
                    .read_to_end(&mut buf)
                    .is_ok()
                {
                    if let Ok(payload) = String::from_utf8(buf) {
                        report_claude_event(&home, &cfg, &payload);
                    }
                }
            }
            Ok(())
        }
    }
}
