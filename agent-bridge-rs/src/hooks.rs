use anyhow::Result;
use serde_json::{Map, Value, json};
use std::fs;
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use crate::config::BridgeConfig;
use crate::protocol::{clock, is_valid_identifier, stable};
use crate::store::Store;
use crate::tls::tls_dir;

const HOOK_EVENTS: &[&str] = &[
    "SessionStart",
    "SessionEnd",
    "UserPromptSubmit",
    "PreToolUse",
    "PostToolUse",
    "PostToolUseFailure",
    "PermissionRequest",
    "PermissionDenied",
    "Notification",
    "Stop",
    "StopFailure",
];

pub fn default_claude_settings() -> PathBuf {
    let home = std::env::var("USERPROFILE")
        .or_else(|_| std::env::var("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("."));
    home.join(".claude").join("settings.json")
}

pub fn manage_claude_hooks(home: &Path, settings: &Path, action: &str, store: &Store) -> Result<Value> {
    let exe = std::env::current_exe()?;
    let command = format!(
        "\"{}\" --home \"{}\" claude-event",
        exe.to_string_lossy().replace('\\', "/"),
        home.to_string_lossy().replace('\\', "/")
    );
    let mut config: Map<String, Value> = if settings.is_file() {
        serde_json::from_str(&fs::read_to_string(settings)?)?
    } else {
        Map::new()
    };

    let mut hooks = config
        .get("hooks")
        .and_then(|v| v.as_object())
        .cloned()
        .unwrap_or_default();

    let target_entry = json!({
        "hooks": [{"type": "command", "command": command, "timeout": 2}]
    });

    let mut found = Vec::new();
    for ev in HOOK_EVENTS {
        let mut groups = hooks
            .get(*ev)
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default();
        let has_match = groups.iter().any(|g| g == &target_entry);
        if has_match {
            found.push((*ev).to_string());
        }
        if action == "install" && !has_match {
            groups.push(target_entry.clone());
            hooks.insert((*ev).to_string(), Value::Array(groups));
        } else if action == "uninstall" && has_match {
            groups.retain(|g| g != &target_entry);
            if groups.is_empty() {
                hooks.remove(*ev);
            } else {
                hooks.insert((*ev).to_string(), Value::Array(groups));
            }
        }
    }

    let secret_path = home.join("claude-hook.publisher");
    if action == "check" {
        found.sort();
        return Ok(json!({
            "configured": found,
            "publisher": secret_path.is_file(),
        }));
    }

    if action == "install" {
        if !secret_path.is_file() {
            let tok = store.ensure_publisher("claude-hook")?;
            fs::write(&secret_path, tok.as_bytes())?;
        }
        config.insert("hooks".into(), Value::Object(hooks));
        if let Some(p) = settings.parent() {
            fs::create_dir_all(p)?;
        }
        fs::write(settings, serde_json::to_string_pretty(&config)?)?;
        let mut all: Vec<String> = HOOK_EVENTS.iter().map(|s| (*s).to_string()).collect();
        all.sort();
        return Ok(json!({ "configured": all }));
    }

    if action == "uninstall" {
        config.insert("hooks".into(), Value::Object(hooks));
        if settings.is_file() {
            fs::write(settings, serde_json::to_string_pretty(&config)?)?;
        }
        let _ = store.remove_publisher("claude-hook");
        let _ = fs::remove_file(&secret_path);
        return Ok(json!({ "configured": [] }));
    }

    Ok(json!({ "configured": found }))
}

/// Convert a Claude Code hook JSON payload into a Bridge v1 publisher event.
pub fn parse_claude_hook_event(payload: &str, public_labels: bool) -> Option<Value> {
    if payload.len() > 1024 * 1024 {
        return None;
    }
    let values: Value = serde_json::from_str(payload).ok()?;
    let hook = values.get("hook_event_name").and_then(|v| v.as_str())?;
    let kind = match hook {
        "SessionStart" => "session.started",
        "SessionEnd" => "session.ended",
        "PreToolUse" => "tool.started",
        "PostToolUse" | "PostToolUseFailure" => "tool.completed",
        "PermissionRequest" => "approval.requested",
        "PermissionDenied" => "approval.resolved",
        "Notification" => "task.updated",
        "Stop" => "task.completed",
        "StopFailure" => "task.failed",
        _ => return None,
    };

    let session = values.get("session_id").and_then(|v| v.as_str())?;
    if !is_valid_identifier(session) {
        return None;
    }
    let call = values
        .get("tool_use_id")
        .and_then(|v| v.as_str())
        .filter(|s| is_valid_identifier(s));
    let prompt = values
        .get("prompt_id")
        .and_then(|v| v.as_str())
        .filter(|s| is_valid_identifier(s));

    if !kind.starts_with("session.") && call.is_none() && prompt.is_none() {
        return None;
    }

    let turn_id = prompt.or(call).unwrap_or("session");
    let now = clock();
    let event_id = format!(
        "hook.{}.{}.{}.{}",
        session,
        turn_id,
        hook,
        call.unwrap_or("0")
    );

    let mut data = Map::new();
    if kind.starts_with("tool.") || kind.starts_with("approval.") {
        if call.is_none() && kind != "approval.requested" {
            return None;
        }
        if let Some(c) = call {
            data.insert("callId".into(), json!(c));
            if kind.starts_with("approval.") {
                data.insert("requestId".into(), json!(c));
                data.insert("kind".into(), json!("PERMISSION"));
            }
        }
        if let Some(name) = values.get("tool_name").and_then(|v| v.as_str()) {
            data.insert("tool".into(), json!(name));
            if kind == "tool.started" && matches!(name, "Read" | "Write" | "Edit") {
                if let Some(fp) = values.pointer("/tool_input/file_path").and_then(|v| v.as_str()) {
                    if !fp.trim().is_empty() {
                        let fid = stable(&["file", fp]);
                        data.insert("fileId".into(), json!(fid));
                        data.insert(
                            "fileAccess".into(),
                            json!(if name == "Read" { "READ" } else { "INTENDED_WRITE" }),
                        );
                        if public_labels {
                            if let Some(fname) = Path::new(fp).file_name().and_then(|n| n.to_str()) {
                                data.insert("fileLabel".into(), json!(fname));
                            }
                        }
                    }
                }
            }
        }
        data.insert(
            "error".into(),
            json!(matches!(hook, "PostToolUseFailure" | "PermissionDenied")),
        );
    }

    if hook == "Notification" {
        if values.get("notification_type").and_then(|v| v.as_str()) != Some("idle_prompt") {
            return None;
        }
        data.insert("state".into(), json!("WAITING_USER"));
    }

    Some(json!({
        "version": 1,
        "id": event_id,
        "type": kind,
        "sessionId": session,
        "turnId": turn_id,
        "time": now,
        "order": now,
        "data": Value::Object(data),
    }))
}

/// Fail-open loopback HTTPS delivery of a Claude Code hook event to the running Bridge.
pub fn report_claude_event(home: &Path, cfg: &BridgeConfig, payload: &str) {
    let Some(event) = parse_claude_hook_event(payload, cfg.public_labels) else {
        return;
    };
    let secret_path = home.join("claude-hook.publisher");
    let Ok(token) = fs::read_to_string(&secret_path) else {
        return;
    };
    let token = token.trim();
    if token.is_empty() {
        return;
    }
    let _ = post_loopback_https(home, cfg, token, &event);
}

fn post_loopback_https(home: &Path, cfg: &BridgeConfig, token: &str, event: &Value) -> Result<()> {
    let cert_path = tls_dir(home, cfg).join("tls.pem");
    let mut cert_reader = std::io::BufReader::new(fs::File::open(cert_path)?);
    let mut roots = rustls::RootCertStore::empty();
    for cert in rustls_pemfile::certs(&mut cert_reader) {
        roots.add(cert?)?;
    }
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let client_cfg = rustls::ClientConfig::builder_with_provider(provider)
    .with_safe_default_protocol_versions()?
    .with_root_certificates(roots)
    .with_no_client_auth();

    let server_name = rustls::pki_types::ServerName::try_from("127.0.0.1")?.to_owned();
    let conn = rustls::ClientConnection::new(Arc::new(client_cfg), server_name)?;
    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], cfg.port));
    let stream = TcpStream::connect_timeout(&addr, Duration::from_millis(1200))?;
    let _ = stream.set_read_timeout(Some(Duration::from_millis(1200)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(1200)));
    let mut tls = rustls::StreamOwned::new(conn, stream);

    let body = serde_json::to_vec(event)?;
    let req = format!(
        "POST /v1/events HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        cfg.port,
        token,
        body.len()
    );
    tls.write_all(req.as_bytes())?;
    tls.write_all(&body)?;
    tls.flush()?;
    let mut resp = [0u8; 256];
    let _ = tls.read(&mut resp);
    Ok(())
}
