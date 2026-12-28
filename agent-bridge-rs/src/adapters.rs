use anyhow::Result;
use chrono::DateTime;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use crate::config::sanitize_project_id;
use crate::protocol::{clock, stable};
use crate::store::Store;

const MAX_LINES_PER_FILE: usize = 128;
const MAX_ACTIVE_FILES: usize = 12;

pub fn scan_all(adapters: &BTreeMap<String, String>, store: &Store) -> Result<bool> {
    let mut any_changed = false;
    for (provider, dir_str) in adapters {
        let root = PathBuf::from(dir_str);
        if !root.is_dir() {
            let _ = store.set_provider_status(provider, "UNAVAILABLE", &[]);
            continue;
        }
        let caps: &[&str] = match provider.as_str() {
            "codex" => &["state", "tools", "plan", "tokens", "waitInput"],
            "claude" => &["state", "tools", "tokens", "permissionObservation"],
            "antigravity" => &["state", "tools", "plan", "waitInput"],
            _ => &["state"],
        };
        let _ = store.set_provider_status(provider, "AVAILABLE", caps);

        let files = match provider.as_str() {
            "codex" => collect_recent_files(&root, "rollout-", ".jsonl", 3, MAX_ACTIVE_FILES),
            "claude" => collect_recent_files(&root, "", ".jsonl", 2, MAX_ACTIVE_FILES),
            "antigravity" => collect_antigravity_logs(&root, MAX_ACTIVE_FILES),
            _ => Vec::new(),
        };

        for file in files {
            if scan_jsonl_file(provider, &file, store)? {
                any_changed = true;
            }
        }
    }
    Ok(any_changed)
}

fn collect_recent_files(root: &Path, prefix: &str, suffix: &str, max_depth: usize, limit: usize) -> Vec<PathBuf> {
    let mut found: Vec<(u64, PathBuf)> = Vec::new();
    walk_files(root, prefix, suffix, max_depth, 0, &mut found);
    found.sort_by(|a, b| b.0.cmp(&a.0));
    found.into_iter().take(limit).map(|(_, p)| p).collect()
}

fn walk_files(
    dir: &Path,
    prefix: &str,
    suffix: &str,
    max_depth: usize,
    depth: usize,
    out: &mut Vec<(u64, PathBuf)>,
) {
    let Ok(entries) = fs::read_dir(dir) else { return };
    for entry in entries.flatten() {
        let path = entry.path();
        if path.is_dir() {
            if depth < max_depth {
                walk_files(&path, prefix, suffix, max_depth, depth + 1, out);
            }
        } else if path.is_file() {
            let Some(name) = path.file_name().and_then(|n| n.to_str()) else { continue };
            if (!prefix.is_empty() && !name.starts_with(prefix)) || !name.ends_with(suffix) {
                continue;
            }
            let mtime = entry
                .metadata()
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            out.push((mtime, path));
        }
    }
}

fn collect_antigravity_logs(root: &Path, limit: usize) -> Vec<PathBuf> {
    let mut found: Vec<(u64, PathBuf)> = Vec::new();
    let Ok(entries) = fs::read_dir(root) else { return Vec::new() };
    for entry in entries.flatten() {
        let conv = entry.path();
        if !conv.is_dir() {
            continue;
        }
        let log = conv.join(".system_generated").join("logs").join("transcript.jsonl");
        if log.is_file() {
            let mtime = fs::metadata(&log)
                .and_then(|m| m.modified())
                .ok()
                .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
                .map(|d| d.as_secs())
                .unwrap_or(0);
            found.push((mtime, log));
        }
    }
    found.sort_by(|a, b| b.0.cmp(&a.0));
    found.into_iter().take(limit).map(|(_, p)| p).collect()
}

fn scan_jsonl_file(provider: &str, path: &Path, store: &Store) -> Result<bool> {
    let source_key = format!("{}:{}", provider, stable(&[&path.to_string_lossy()]));
    let meta = fs::metadata(path)?;
    let file_len = meta.len();
    let mtime_ms = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| d.as_millis() as i64)
        .unwrap_or_else(clock);

    let prev = store.get_source_state(&source_key)?;
    let (mut offset, mut line_no, mut turn_index, is_initial) = match &prev {
        Some(v) => {
            let off = v["offset"].as_u64().unwrap_or(0);
            let ln = v["line"].as_i64().unwrap_or(0);
            let ti = v["turn"].as_i64().unwrap_or(1);
            if off > file_len {
                (0, 0, 1, false)
            } else {
                (off, ln, ti, false)
            }
        }
        None => (0, 0, 1, true),
    };

    if offset == file_len {
        return Ok(false);
    }

    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut reader = BufReader::new(file);
    let mut buf = String::new();
    let mut lines_read = 0usize;
    let mut any_ingested = false;
    let now = clock();
    let recent_file = (now - mtime_ms).abs() <= 120_000;
    let origin = if !is_initial || recent_file { "live" } else { "backfill" };

    let session_id = derive_session_id(provider, path);
    let project_label = derive_project_label(provider, path);
    let project_id = project_label.as_deref().map(sanitize_project_id);

    while lines_read < MAX_LINES_PER_FILE {
        buf.clear();
        let bytes = reader.read_line(&mut buf)?;
        if bytes == 0 {
            break;
        }
        if !buf.ends_with('\n') {
            break;
        }
        offset += bytes as u64;
        line_no += 1;
        lines_read += 1;

        let trimmed = buf.trim();
        if trimmed.is_empty() {
            continue;
        }
        let Ok(rec) = serde_json::from_str::<Value>(trimmed) else { continue };
        let events = translate_record(
            provider,
            &rec,
            &session_id,
            &mut turn_index,
            line_no,
            mtime_ms,
            project_id.as_deref(),
            project_label.as_deref(),
        );
        for ev in events {
            if store.ingest_raw(&ev, provider, "file", origin, "observed")? {
                any_ingested = true;
            }
        }
    }

    store.set_source_state(
        &source_key,
        Some(&session_id),
        &json!({
            "offset": offset,
            "line": line_no,
            "turn": turn_index,
        }),
    )?;

    Ok(any_ingested)
}

fn derive_session_id(provider: &str, path: &Path) -> String {
    if provider == "antigravity" {
        if let Some(conv) = path
            .parent()
            .and_then(|p| p.parent())
            .and_then(|p| p.parent())
            .and_then(|p| p.file_name())
            .and_then(|n| n.to_str())
        {
            return sanitize_project_id(conv);
        }
    }
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("session");
    sanitize_project_id(stem)
}

fn derive_project_label(provider: &str, path: &Path) -> Option<String> {
    if provider == "claude" {
        return path
            .parent()
            .and_then(|p| p.file_name())
            .and_then(|n| n.to_str())
            .map(|s| s.to_string());
    }
    None
}

fn parse_timestamp_ms(rec: &Value, fallback: i64) -> i64 {
    for key in ["timestamp", "time", "createdAt"] {
        if let Some(v) = rec.get(key) {
            if let Some(n) = v.as_i64() {
                return if n > 10_000_000_000 { n } else { n * 1000 };
            }
            if let Some(s) = v.as_str() {
                if let Ok(dt) = DateTime::parse_from_rfc3339(s) {
                    return dt.timestamp_millis();
                }
            }
        }
    }
    fallback
}

fn translate_record(
    provider: &str,
    rec: &Value,
    session_id: &str,
    turn_index: &mut i64,
    line_no: i64,
    fallback_ms: i64,
    project_id: Option<&str>,
    project_label: Option<&str>,
) -> Vec<Value> {
    let ts = parse_timestamp_ms(rec, fallback_ms);
    let rtype = rec.get("type").and_then(|v| v.as_str()).unwrap_or("");
    let ev_id = format!("l{line_no}");
    let mut out = Vec::new();

    match provider {
        "codex" => {
            let payload = rec.get("payload").unwrap_or(rec);
            let ptype = payload.get("type").and_then(|v| v.as_str()).unwrap_or(rtype);
            match ptype {
                "user_message" | "turn_started" | "task_started" => {
                    *turn_index += 1;
                    out.push(make_event(
                        &ev_id,
                        "task.started",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({}),
                    ));
                }
                "function_call" | "exec_command_begin" | "tool_call" => {
                    let tool = payload.get("name").and_then(|v| v.as_str());
                    out.push(make_event(
                        &ev_id,
                        "tool.started",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({ "tool": tool, "callId": payload.get("call_id").and_then(|v| v.as_str()) }),
                    ));
                }
                "task_complete" | "turn_complete" | "turn_completed" => {
                    out.push(make_event(
                        &ev_id,
                        "task.completed",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({}),
                    ));
                }
                "turn_aborted" | "task_cancelled" => {
                    out.push(make_event(
                        &ev_id,
                        "task.cancelled",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({}),
                    ));
                }
                _ => {}
            }
        }
        "claude" => match rtype {
            "user" => {
                *turn_index += 1;
                out.push(make_event(
                    &ev_id,
                    "task.started",
                    session_id,
                    &format!("t{}", *turn_index),
                    ts,
                    line_no,
                    project_id,
                    project_label,
                    json!({}),
                ));
            }
            "assistant" => {
                let stop = rec.pointer("/message/stop_reason").and_then(|v| v.as_str());
                if stop == Some("end_turn") {
                    out.push(make_event(
                        &ev_id,
                        "task.completed",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({}),
                    ));
                } else {
                    out.push(make_event(
                        &ev_id,
                        "task.updated",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({ "state": "WORKING" }),
                    ));
                }
            }
            _ => {}
        },
        "antigravity" => {
            let role = rec.get("role").and_then(|v| v.as_str()).unwrap_or(rtype);
            match role {
                "user" | "USER" | "user_input" => {
                    *turn_index += 1;
                    out.push(make_event(
                        &ev_id,
                        "task.started",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({ "taskTitle": "Antigravity task" }),
                    ));
                }
                "tool_call" | "tool" | "function_call" => {
                    let tool = rec.get("name").or_else(|| rec.get("tool")).and_then(|v| v.as_str());
                    out.push(make_event(
                        &ev_id,
                        "tool.started",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({ "tool": tool }),
                    ));
                }
                "task_complete" | "turn_complete" | "completed" => {
                    out.push(make_event(
                        &ev_id,
                        "task.completed",
                        session_id,
                        &format!("t{}", *turn_index),
                        ts,
                        line_no,
                        project_id,
                        project_label,
                        json!({}),
                    ));
                }
                _ => {
                    if rec.get("toolCalls").is_some() || rec.get("plannerResponse").is_some() {
                        out.push(make_event(
                            &ev_id,
                            "task.updated",
                            session_id,
                            &format!("t{}", *turn_index),
                            ts,
                            line_no,
                            project_id,
                            project_label,
                            json!({ "state": "WORKING" }),
                        ));
                    }
                }
            }
        }
        _ => {}
    }
    out
}

#[allow(clippy::too_many_arguments)]
fn make_event(
    id: &str,
    kind: &str,
    session_id: &str,
    turn_id: &str,
    time: i64,
    order: i64,
    project_id: Option<&str>,
    project_label: Option<&str>,
    mut data: Value,
) -> Value {
    if let Some(obj) = data.as_object_mut() {
        if let Some(pid) = project_id {
            obj.insert("projectId".into(), json!(pid));
        }
        if let Some(pl) = project_label {
            obj.insert("projectLabel".into(), json!(pl));
        }
    }
    json!({
        "version": 1,
        "id": id,
        "type": kind,
        "sessionId": session_id,
        "turnId": turn_id,
        "time": time,
        "order": order,
        "data": data,
    })
}

pub fn mtime_now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}
