use anyhow::{Result, bail};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use std::time::{SystemTime, UNIX_EPOCH};

pub const VERSION: i64 = 1;
pub const MAX_INPUT: usize = 16_384;
pub const MAX_ACTIVE: usize = 64;
pub const MAX_ALERTS: usize = 128;
pub const MAX_ACTIVITY: usize = 12;
pub const MAX_REQUESTS: usize = 8;
pub const WINDOW: i64 = 2048;
pub const MAX_NUMBER: i64 = 9_007_199_254_740_991;

pub const DISPLAY_FIELDS: &[&str] = &["projectLabel", "taskTitle", "actionLabel", "resultSummary"];

pub const TOOLS: &[&str] = &[
    "Read",
    "Write",
    "Edit",
    "Bash",
    "Grep",
    "Glob",
    "AskUserQuestion",
    "exec_command",
    "apply_patch",
    "update_plan",
    "request_user_input",
    "read_file",
    "write_file",
    "run_command",
    "ask_question",
    "update_steps",
];

pub fn clock() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

/// Compact ASCII JSON encoding matching Python json.dumps(..., ensure_ascii=True, separators=(",", ":"))
pub fn encode_ascii_json(value: &Value) -> String {
    let s = serde_json::to_string(value).unwrap_or_else(|_| "null".to_string());
    escape_non_ascii(&s)
}

fn escape_non_ascii(input: &str) -> String {
    if input.is_ascii() {
        return input.to_string();
    }
    let mut out = String::with_capacity(input.len() + 16);
    for ch in input.chars() {
        if ch.is_ascii() {
            out.push(ch);
        } else {
            let mut buf = [0u16; 2];
            for unit in ch.encode_utf16(&mut buf) {
                out.push_str(&format!("\\u{:04x}", unit));
            }
        }
    }
    out
}

pub fn stable(parts: &[&str]) -> String {
    let arr = Value::Array(parts.iter().map(|s| Value::String((*s).to_string())).collect());
    let encoded = encode_ascii_json(&arr);
    hex::encode(Sha256::digest(encoded.as_bytes()))
}

pub fn stable_values(parts: &[Value]) -> String {
    let arr = Value::Array(parts.to_vec());
    let encoded = encode_ascii_json(&arr);
    hex::encode(Sha256::digest(encoded.as_bytes()))
}

pub fn is_valid_identifier(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 128
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b':' | b'-'))
}

pub fn check_identifier(value: Option<&Value>) -> Result<String> {
    let Some(s) = value.and_then(|v| v.as_str()) else {
        bail!("invalid identifier");
    };
    if !is_valid_identifier(s) {
        bail!("invalid identifier");
    }
    Ok(s.to_string())
}

pub fn check_integer(value: Option<&Value>, minimum: i64) -> Result<i64> {
    let Some(n) = value.and_then(|v| v.as_i64()) else {
        bail!("invalid integer");
    };
    if n < minimum || n > MAX_NUMBER {
        bail!("invalid integer");
    }
    Ok(n)
}

pub fn display_text(value: Option<&Value>, limit: usize) -> Option<String> {
    let s = value?.as_str()?;
    let truncated: String = s
        .chars()
        .take(512)
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    let collapsed = truncated.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        None
    } else {
        Some(collapsed.chars().take(limit).collect())
    }
}

pub fn is_terminal_state(state: &str) -> bool {
    matches!(state, "COMPLETED" | "FAILED" | "CANCELLED")
}

pub fn is_task_event(kind: &str) -> bool {
    matches!(
        kind,
        "task.started"
            | "task.updated"
            | "task.completed"
            | "task.failed"
            | "task.cancelled"
            | "tool.started"
            | "tool.completed"
            | "plan.updated"
            | "usage.updated"
            | "approval.requested"
            | "approval.resolved"
    )
}

pub fn is_session_event(kind: &str) -> bool {
    matches!(kind, "session.started" | "session.updated" | "session.ended")
}

pub fn outcome_for_event(kind: &str) -> Option<&'static str> {
    match kind {
        "task.completed" => Some("COMPLETED"),
        "task.failed" => Some("FAILED"),
        "task.cancelled" => Some("CANCELLED"),
        _ => None,
    }
}

pub fn validate_tree(value: &Value, depth: usize) -> Result<()> {
    if depth > 8 {
        bail!("JSON depth");
    }
    match value {
        Value::Object(map) => {
            if map.len() > 32 || map.keys().any(|k| k.len() > 64) {
                bail!("JSON fields");
            }
            for v in map.values() {
                validate_tree(v, depth + 1)?;
            }
        }
        Value::Array(arr) => {
            if arr.len() > 64 {
                bail!("JSON items");
            }
            for v in arr {
                validate_tree(v, depth + 1)?;
            }
        }
        Value::String(s) => {
            if s.chars().count() > 256 {
                bail!("JSON string");
            }
        }
        _ => {}
    }
    Ok(())
}

pub fn decode_envelope(raw: &[u8]) -> Result<Value> {
    if raw.len() > MAX_INPUT {
        bail!("JSON size");
    }
    let value: Value = serde_json::from_slice(raw)?;
    validate_tree(&value, 0)?;
    if !value.is_object() {
        bail!("expected JSON object");
    }
    Ok(value)
}

/// Normalize an inbound event into the canonical Agent Protocol v1 event object.
pub fn normalize(
    raw: &Value,
    host: &str,
    provider: &str,
    source: &str,
    origin: &str,
    confidence: &str,
    display: bool,
) -> Result<Value> {
    let obj = raw.as_object().ok_or_else(|| anyhow::anyhow!("invalid envelope"))?;
    const ALLOWED: &[&str] = &[
        "version", "id", "type", "sessionId", "turnId", "taskKey", "time", "order", "data",
    ];
    if obj.keys().any(|k| !ALLOWED.contains(&k.as_str())) {
        bail!("invalid envelope");
    }
    if check_integer(obj.get("version"), 0)? != VERSION {
        bail!("invalid envelope");
    }
    let kind = obj
        .get("type")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow::anyhow!("invalid event type"))?;
    if !is_task_event(kind) && !is_session_event(kind) {
        bail!("invalid event type");
    }
    let session = check_identifier(obj.get("sessionId"))?;
    let upstream = check_identifier(obj.get("id"))?;
    let time = check_integer(obj.get("time"), 0)?;
    let order = check_integer(obj.get("order"), 0)?;

    let empty_map = Map::new();
    let data = match obj.get("data") {
        None => &empty_map,
        Some(Value::Object(m)) => m,
        Some(_) => bail!("invalid event data"),
    };

    let mut projected = Map::new();
    if display {
        for field in DISPLAY_FIELDS {
            if let Some(t) = display_text(data.get(*field), 96) {
                projected.insert((*field).to_string(), Value::String(t));
            }
        }
    }
    for field in ["projectId", "modelId", "providerVersion"] {
        if let Some(v) = data.get(field) {
            if v.is_null() {
                projected.insert(field.to_string(), Value::Null);
            } else {
                projected.insert(field.to_string(), Value::String(check_identifier(Some(v))?));
            }
        }
    }

    let (turn, task_key, task_id) = if is_task_event(kind) {
        let turn = check_identifier(obj.get("turnId"))?;
        let task_key = match obj.get("taskKey") {
            Some(v) => check_identifier(Some(v))?,
            None => turn.clone(),
        };
        let tid = stable(&[host, provider, source, &session, &turn, &task_key]);
        (Some(turn), Some(task_key), Some(tid))
    } else {
        (None, None, None)
    };

    if provider == "codex" && kind == "task.started" {
        if let Some(v) = data.get("tokenCounterBase") {
            if !v.is_null() {
                projected.insert(
                    "tokenCounterBase".to_string(),
                    Value::Number(check_integer(Some(v), 0)?.into()),
                );
            }
        }
    }

    if kind == "task.updated" {
        let state = data
            .get("state")
            .and_then(|v| v.as_str())
            .ok_or_else(|| anyhow::anyhow!("invalid task state"))?;
        if !matches!(state, "IDLE" | "THINKING" | "WORKING" | "WAITING_USER" | "UNKNOWN") {
            bail!("invalid task state");
        }
        projected.insert("state".to_string(), Value::String(state.to_string()));
        if state == "WAITING_USER" {
            if let Some(cid) = data.get("callId") {
                if !cid.is_null() {
                    projected.insert("callId".to_string(), Value::String(check_identifier(Some(cid))?));
                }
            }
        }
    }

    if matches!(
        kind,
        "tool.started" | "tool.completed" | "approval.requested" | "approval.resolved"
    ) {
        let call_id = match data.get("callId") {
            Some(v) if !v.is_null() => Value::String(check_identifier(Some(v))?),
            _ => Value::Null,
        };
        projected.insert("callId".to_string(), call_id.clone());
        if kind == "tool.completed" {
            if let Some(rk) = data.get("requestKind") {
                let rk_s = rk.as_str().ok_or_else(|| anyhow::anyhow!("invalid requestKind"))?;
                if !matches!(rk_s, "INPUT" | "PERMISSION") || call_id.is_null() {
                    bail!("invalid tool resolution identity");
                }
                projected.insert("requestKind".to_string(), Value::String(rk_s.to_string()));
            }
        }
        let tool = data
            .get("tool")
            .and_then(|v| v.as_str())
            .filter(|t| TOOLS.contains(t))
            .map(|t| Value::String(t.to_string()))
            .unwrap_or(Value::Null);
        projected.insert("tool".to_string(), tool);
        projected.insert(
            "error".to_string(),
            Value::Bool(data.get("error").and_then(|v| v.as_bool()) == Some(true)),
        );
        if let Some(access) = data.get("fileAccess").and_then(|v| v.as_str()) {
            if matches!(access, "READ" | "INTENDED_WRITE" | "REPORTED_WRITE") {
                projected.insert("fileAccess".to_string(), Value::String(access.to_string()));
                projected.insert(
                    "fileId".to_string(),
                    Value::String(check_identifier(data.get("fileId"))?),
                );
                if display {
                    if let Some(fl) = display_text(data.get("fileLabel"), 96) {
                        projected.insert("fileLabel".to_string(), Value::String(fl));
                    }
                }
            }
        }
    }

    if kind == "plan.updated" {
        let steps = data
            .get("steps")
            .and_then(|v| v.as_array())
            .ok_or_else(|| anyhow::anyhow!("invalid plan"))?;
        if steps.len() > 16 {
            bail!("invalid plan");
        }
        let mut out_steps = Vec::with_capacity(steps.len());
        for s in steps {
            let sm = s.as_object().ok_or_else(|| anyhow::anyhow!("invalid step"))?;
            let status = sm
                .get("status")
                .and_then(|v| v.as_str())
                .ok_or_else(|| anyhow::anyhow!("invalid step"))?;
            if !matches!(
                status,
                "pending" | "in_progress" | "completed" | "failed" | "skipped" | "unknown"
            ) {
                bail!("invalid step");
            }
            let mut item = Map::new();
            item.insert("id".to_string(), Value::String(check_identifier(sm.get("id"))?));
            item.insert("status".to_string(), Value::String(status.to_string()));
            if display {
                if let Some(title) = display_text(sm.get("title"), 96) {
                    item.insert("title".to_string(), Value::String(title));
                }
            }
            out_steps.push(Value::Object(item));
        }
        projected.insert("steps".to_string(), Value::Array(out_steps));
    }

    if kind == "usage.updated" {
        if let Some(mode) = data.get("mode").and_then(|v| v.as_str()) {
            if matches!(mode, "turn" | "session_total" | "delta") {
                projected.insert("mode".to_string(), Value::String(mode.to_string()));
            }
        }
        for key in ["input", "output", "cacheRead", "cacheWrite", "total"] {
            if let Some(v) = data.get(key) {
                if !v.is_null() {
                    projected.insert(key.to_string(), Value::Number(check_integer(Some(v), 0)?.into()));
                }
            }
        }
    }

    let event_id = stable(&[host, provider, source, &upstream]);
    let session_key = stable(&[host, provider, source, &session]);

    Ok(json!({
        "version": VERSION,
        "eventId": event_id,
        "providerEventId": upstream,
        "type": kind,
        "hostId": host,
        "provider": provider,
        "source": source,
        "sessionId": session,
        "sessionKey": session_key,
        "turnId": turn,
        "taskKey": task_key,
        "taskId": task_id,
        "time": time,
        "sourceOrder": order,
        "origin": origin,
        "confidence": confidence,
        "data": Value::Object(projected),
    }))
}

pub fn reduce_task(existing: Option<&Value>, event: &Value, observed_at: i64) -> Value {
    let kind = event["type"].as_str().unwrap_or("");
    let time = event["time"].as_i64().unwrap_or(observed_at);
    let order = event["sourceOrder"].as_i64().unwrap_or(0);
    let origin = event["origin"].as_str().unwrap_or("live");
    let data = event["data"].as_object();

    let mut task = match existing.and_then(|v| v.as_object()) {
        Some(m) => m.clone(),
        None => {
            let mut m = Map::new();
            m.insert("taskId".into(), event["taskId"].clone());
            m.insert("hostId".into(), event["hostId"].clone());
            m.insert("provider".into(), event["provider"].clone());
            m.insert("sessionId".into(), event["sessionId"].clone());
            m.insert("sessionKey".into(), event["sessionKey"].clone());
            m.insert("turnId".into(), event["turnId"].clone());
            m.insert("taskKey".into(), event["taskKey"].clone());
            m.insert("state".into(), json!("THINKING"));
            m.insert("startedOrder".into(), json!(order));
            m.insert("startedAt".into(), json!(time));
            m.insert("endedAt".into(), Value::Null);
            m.insert("wait".into(), Value::Null);
            m.insert("waitingSince".into(), Value::Null);
            m.insert("waitingMs".into(), Value::Null);
            m.insert("tokens".into(), Value::Null);
            m.insert("usageMode".into(), Value::Null);
            m.insert("toolCalls".into(), Value::Null);
            m.insert("plan".into(), Value::Null);
            m.insert("activity".into(), json!([]));
            m.insert("files".into(), json!([]));
            m.insert("verification".into(), json!("UNKNOWN"));
            m.insert("projectId".into(), Value::Null);
            m.insert("modelId".into(), Value::Null);
            m.insert("providerVersion".into(), Value::Null);
            m.insert("action".into(), Value::Null);
            m.insert("sourceOrder".into(), json!(order));
            m.insert("updatedAt".into(), json!(time));
            m.insert("origin".into(), json!(origin));
            m.insert("confidence".into(), event["confidence"].clone());
            m.insert("fresh".into(), json!(origin == "live"));
            m.insert("waitCallId".into(), Value::Null);
            m.insert("requests".into(), json!([]));
            m.insert(
                "observation".into(),
                json!(if origin == "live" { "ACTIVE" } else { "HISTORICAL" }),
            );
            m.insert("observedAt".into(), json!(observed_at));
            m.insert("taskTitle".into(), json!("Agent task"));
            m.insert("actionLabel".into(), Value::Null);
            m.insert("phase".into(), json!("reasoning"));
            m
        }
    };

    if let Some(d) = data {
        for field in [
            "projectId",
            "modelId",
            "providerVersion",
            "projectLabel",
            "taskTitle",
            "actionLabel",
            "resultSummary",
        ] {
            if let Some(v) = d.get(field) {
                if !v.is_null() {
                    task.insert(field.into(), v.clone());
                }
            }
        }
    }

    if order >= task.get("sourceOrder").and_then(|v| v.as_i64()).unwrap_or(0) {
        task.insert("sourceOrder".into(), json!(order));
    }
    if time >= task.get("updatedAt").and_then(|v| v.as_i64()).unwrap_or(0) {
        task.insert("updatedAt".into(), json!(time));
    }
    if origin == "live" {
        task.insert("observedAt".into(), json!(observed_at));
        task.insert("fresh".into(), json!(true));
        if task.get("endedAt").map(|v| v.is_null()).unwrap_or(true) {
            task.insert("observation".into(), json!("ACTIVE"));
        }
    }

    match kind {
        "task.started" => {
            if task.get("endedAt").map(|v| v.is_null()).unwrap_or(true) {
                task.insert("state".into(), json!("THINKING"));
                task.insert("phase".into(), json!("reasoning"));
            }
        }
        "task.updated" => {
            if let Some(st) = data.and_then(|d| d.get("state")).and_then(|v| v.as_str()) {
                if task.get("endedAt").map(|v| v.is_null()).unwrap_or(true) {
                    task.insert("state".into(), json!(st));
                    if st == "WAITING_USER" {
                        let req_id = data
                            .and_then(|d| d.get("callId"))
                            .and_then(|v| v.as_str())
                            .unwrap_or("input");
                        add_wait_request(&mut task, req_id, "INPUT", time);
                    }
                }
            }
        }
        "tool.started" => {
            if task.get("endedAt").map(|v| v.is_null()).unwrap_or(true) {
                task.insert("state".into(), json!("WORKING"));
                task.insert("phase".into(), json!("executing"));
            }
            let calls = task.get("toolCalls").and_then(|v| v.as_i64()).unwrap_or(0) + 1;
            task.insert("toolCalls".into(), json!(calls));
            if let Some(tool) = data.and_then(|d| d.get("tool")).and_then(|v| v.as_str()) {
                task.insert("action".into(), json!(tool));
                let mut activity = task
                    .get("activity")
                    .and_then(|v| v.as_array())
                    .cloned()
                    .unwrap_or_default();
                activity.push(json!({"tool": tool, "time": time, "status": "running"}));
                if activity.len() > MAX_ACTIVITY {
                    let drop_n = activity.len() - MAX_ACTIVITY;
                    activity.drain(0..drop_n);
                }
                task.insert("activity".into(), Value::Array(activity));
            }
        }
        "tool.completed" => {
            if let Some(cid) = data.and_then(|d| d.get("callId")).and_then(|v| v.as_str()) {
                remove_wait_request(&mut task, cid, data.and_then(|d| d.get("requestKind")).and_then(|v| v.as_str()), time);
            }
        }
        "approval.requested" => {
            let req_id = data
                .and_then(|d| d.get("callId"))
                .and_then(|v| v.as_str())
                .unwrap_or("permission");
            add_wait_request(&mut task, req_id, "PERMISSION", time);
        }
        "approval.resolved" => {
            let req_id = data
                .and_then(|d| d.get("callId"))
                .and_then(|v| v.as_str())
                .unwrap_or("permission");
            remove_wait_request(&mut task, req_id, Some("PERMISSION"), time);
        }
        "plan.updated" => {
            if let Some(steps) = data.and_then(|d| d.get("steps")) {
                task.insert("plan".into(), steps.clone());
            }
        }
        "usage.updated" => {
            if let Some(d) = data {
                let input = d.get("input").and_then(|v| v.as_i64()).unwrap_or(0);
                let output = d.get("output").and_then(|v| v.as_i64()).unwrap_or(0);
                let total = d
                    .get("total")
                    .and_then(|v| v.as_i64())
                    .unwrap_or(input + output);
                task.insert("tokens".into(), json!(total));
                if let Some(mode) = d.get("mode") {
                    task.insert("usageMode".into(), mode.clone());
                }
            }
        }
        "task.completed" | "task.failed" | "task.cancelled" => {
            if let Some(outcome) = outcome_for_event(kind) {
                task.insert("state".into(), json!(outcome));
                task.insert("endedAt".into(), json!(time));
                task.insert("observation".into(), json!("TERMINAL"));
                task.insert("fresh".into(), json!(false));
                task.insert("requests".into(), json!([]));
                task.insert("wait".into(), Value::Null);
                task.insert("waitCallId".into(), Value::Null);
                if let Some(since) = task.get("waitingSince").and_then(|v| v.as_i64()) {
                    let prev = task.get("waitingMs").and_then(|v| v.as_i64()).unwrap_or(0);
                    task.insert("waitingMs".into(), json!(prev + (time - since).max(0)));
                    task.insert("waitingSince".into(), Value::Null);
                }
                task.insert("phase".into(), json!("terminal"));
            }
        }
        _ => {}
    }

    Value::Object(task)
}

fn add_wait_request(task: &mut Map<String, Value>, req_id: &str, kind: &str, time: i64) {
    let mut requests = task
        .get("requests")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();
    let exists = requests.iter().any(|r| {
        r.get("requestId").and_then(|v| v.as_str()) == Some(req_id)
            && r.get("kind").and_then(|v| v.as_str()) == Some(kind)
    });
    if !exists && requests.len() < MAX_REQUESTS {
        requests.push(json!({
            "requestId": req_id,
            "kind": kind,
            "ambiguous": false,
            "since": time,
        }));
    }
    task.insert("requests".into(), Value::Array(requests));
    task.insert("state".into(), json!("WAITING_USER"));
    task.insert("wait".into(), json!(kind));
    task.insert("waitCallId".into(), json!(req_id));
    if task.get("waitingSince").map(|v| v.is_null()).unwrap_or(true) {
        task.insert("waitingSince".into(), json!(time));
    }
}

fn remove_wait_request(
    task: &mut Map<String, Value>,
    req_id: &str,
    kind: Option<&str>,
    time: i64,
) {
    let mut requests = task
        .get("requests")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();
    let before = requests.len();
    requests.retain(|r| {
        let same_id = r.get("requestId").and_then(|v| v.as_str()) == Some(req_id);
        let same_kind = kind
            .map(|k| r.get("kind").and_then(|v| v.as_str()) == Some(k))
            .unwrap_or(true);
        !(same_id && same_kind)
    });
    if requests.len() != before {
        if requests.is_empty() {
            task.insert("wait".into(), Value::Null);
            task.insert("waitCallId".into(), Value::Null);
            if let Some(since) = task.get("waitingSince").and_then(|v| v.as_i64()) {
                let prev = task.get("waitingMs").and_then(|v| v.as_i64()).unwrap_or(0);
                task.insert("waitingMs".into(), json!(prev + (time - since).max(0)));
                task.insert("waitingSince".into(), Value::Null);
            }
            if task.get("endedAt").map(|v| v.is_null()).unwrap_or(true) {
                task.insert("state".into(), json!("WORKING"));
            }
        } else if let Some(first) = requests.first() {
            task.insert("wait".into(), first["kind"].clone());
            task.insert("waitCallId".into(), first["requestId"].clone());
        }
        task.insert("requests".into(), Value::Array(requests));
    }
}
