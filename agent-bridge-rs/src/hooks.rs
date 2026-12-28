use anyhow::Result;
use serde_json::{Map, Value, json};
use std::fs;
use std::path::{Path, PathBuf};

use crate::store::Store;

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
