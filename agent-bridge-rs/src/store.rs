use anyhow::{Context, Result, bail};
use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use chrono::{Datelike, TimeZone, Utc};
use chrono_tz::Tz;
use rand::RngCore;
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use uuid::Uuid;

use crate::protocol::{
    MAX_ACTIVE, MAX_ALERTS, VERSION, WINDOW, clock, is_session_event, is_terminal_state, normalize,
    outcome_for_event, reduce_task,
};

pub const DAY_MS: i64 = 86_400_000;
pub const ACTIVE_AGE_MS: i64 = 120_000;
pub const RECENT_AGE_MS: i64 = DAY_MS;
pub const WAIT_AGE_MS: i64 = 3 * DAY_MS;
pub const PAIR_TTL_MS: i64 = 300_000;

const SCHEMA_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS seen (id TEXT PRIMARY KEY, event_time INTEGER, native_tool INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS pending (id TEXT PRIMARY KEY, task TEXT NOT NULL, body TEXT NOT NULL, received INTEGER);
CREATE TABLE IF NOT EXISTS publishers_history (task TEXT PRIMARY KEY, source_order INTEGER NOT NULL, retired INTEGER);
CREATE TABLE IF NOT EXISTS stream (seq INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS tasks (
    id TEXT PRIMARY KEY, provider TEXT NOT NULL, project TEXT, state TEXT NOT NULL,
    started INTEGER NOT NULL, ended INTEGER, body TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS tasks_page ON tasks (started DESC, id DESC);
CREATE INDEX IF NOT EXISTS tasks_ended ON tasks (ended);
CREATE TABLE IF NOT EXISTS sessions (id TEXT PRIMARY KEY, updated INTEGER, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS alerts (
    id TEXT PRIMARY KEY, task TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    created INTEGER NOT NULL, body TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS clients (
    id TEXT PRIMARY KEY, token TEXT UNIQUE NOT NULL, label TEXT NOT NULL, ack INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS acknowledgements (
    alert TEXT REFERENCES alerts(id) ON DELETE CASCADE,
    client TEXT REFERENCES clients(id) ON DELETE CASCADE,
    time INTEGER NOT NULL, PRIMARY KEY (alert, client)
);
CREATE TABLE IF NOT EXISTS pairing (
    digest TEXT PRIMARY KEY, expiry INTEGER NOT NULL, attempts INTEGER NOT NULL, ack INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS sources (id TEXT PRIMARY KEY, body TEXT NOT NULL, touched INTEGER, file_id TEXT);
CREATE TABLE IF NOT EXISTS providers (id TEXT PRIMARY KEY, body TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS publishers (id TEXT PRIMARY KEY, token TEXT UNIQUE NOT NULL);
CREATE TABLE IF NOT EXISTS active_tasks (
    task TEXT PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
    observed INTEGER NOT NULL,
    stale INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS active_age ON active_tasks(observed);
CREATE TABLE IF NOT EXISTS diagnostics (id TEXT PRIMARY KEY, count INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS claude_refs (
    session TEXT NOT NULL, ref TEXT NOT NULL, turn TEXT, touched INTEGER NOT NULL,
    PRIMARY KEY(session,ref)
);
CREATE TABLE IF NOT EXISTS claude_hooks (
    id TEXT PRIMARY KEY, session TEXT NOT NULL, received INTEGER NOT NULL, body TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS request_receipts (
    task TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
    request TEXT NOT NULL, kind TEXT NOT NULL, legacy INTEGER NOT NULL DEFAULT 1,
    PRIMARY KEY(task,request,kind)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS request_receipt_filters (
    task TEXT PRIMARY KEY REFERENCES tasks(id) ON DELETE CASCADE,
    bits BLOB NOT NULL
) WITHOUT ROWID;
"#;

pub fn sha256_hex(secret: &str) -> String {
    hex::encode(Sha256::digest(secret.as_bytes()))
}

pub fn random_token(bytes: usize) -> String {
    let mut buf = vec![0u8; bytes];
    rand::rng().fill_bytes(&mut buf);
    URL_SAFE_NO_PAD.encode(buf)
}

#[derive(Debug, Clone)]
pub struct ClientInfo {
    pub id: String,
    pub label: String,
    pub ack: bool,
}

#[derive(Clone)]
pub struct Store {
    pub path: PathBuf,
    pub host_id: String,
    pub public_labels: bool,
    pub public_queue_count: bool,
    pub disk_bytes: u64,
    conn: Arc<Mutex<Connection>>,
}

impl Store {
    pub fn open(path: &Path, disk_mib: u32) -> Result<Self> {
        if let Some(parent) = path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let conn = Connection::open(path)
            .with_context(|| format!("failed to open SQLite database {}", path.display()))?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.pragma_update(None, "busy_timeout", 5000)?;

        let user_version: i64 = conn.pragma_query_value(None, "user_version", |r| r.get(0))?;
        if user_version == 0 {
            let has_tables: bool = conn
                .query_row(
                    "SELECT 1 FROM sqlite_master WHERE type='table' LIMIT 1",
                    [],
                    |_| Ok(true),
                )
                .optional()?
                .unwrap_or(false);
            if has_tables {
                bail!("unsupported unversioned database schema");
            }
            conn.execute_batch(SCHEMA_SQL)?;
            conn.pragma_update(None, "user_version", 4)?;
        } else if user_version != 4 {
            bail!("unsupported database schema version {user_version}; expected 4");
        }

        let host_id: String = match conn
            .query_row("SELECT value FROM meta WHERE key='host'", [], |r| r.get(0))
            .optional()?
        {
            Some(v) => v,
            None => {
                let id = Uuid::new_v4().to_string();
                conn.execute("INSERT INTO meta(key,value) VALUES ('host',?1)", params![id])?;
                id
            }
        };

        let has_epoch: bool = conn
            .query_row("SELECT 1 FROM meta WHERE key='boot'", [], |_| Ok(true))
            .optional()?
            .unwrap_or(false);
        if !has_epoch {
            conn.execute(
                "INSERT INTO meta(key,value) VALUES ('boot',?1)",
                params![Uuid::new_v4().to_string()],
            )?;
        }

        Ok(Self {
            path: path.to_path_buf(),
            host_id,
            public_labels: false,
            public_queue_count: false,
            disk_bytes: (disk_mib as u64) * 1024 * 1024,
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    pub fn with_conn<F, T>(&self, f: F) -> Result<T>
    where
        F: FnOnce(&mut Connection) -> Result<T>,
    {
        let mut guard = self.conn.lock().map_err(|_| anyhow::anyhow!("store lock poisoned"))?;
        f(&mut guard)
    }

    pub fn epoch(&self) -> Result<String> {
        self.with_conn(|db| {
            let e: String = db.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            Ok(e)
        })
    }

    pub fn restart(&self) -> Result<()> {
        self.with_conn(|db| {
            let tx = db.transaction()?;
            tx.execute(
                "INSERT OR REPLACE INTO meta(key,value) VALUES ('boot',?1)",
                params![Uuid::new_v4().to_string()],
            )?;
            tx.execute("DELETE FROM stream", [])?;
            tx.execute("UPDATE active_tasks SET stale=1", [])?;
            tx.commit()?;
            Ok(())
        })
    }

    pub fn set_provider_status(&self, provider: &str, status: &str, capabilities: &[&str]) -> Result<()> {
        let body = json!({
            "id": provider,
            "state": status,
            "capabilities": capabilities,
        });
        self.with_conn(|db| {
            db.execute(
                "INSERT OR REPLACE INTO providers(id, body) VALUES (?1, ?2)",
                params![provider, body.to_string()],
            )?;
            Ok(())
        })
    }

    pub fn create_pair_code(&self, ack: bool) -> Result<String> {
        let code = random_token(18);
        let dig = sha256_hex(&code);
        let expiry = clock() + PAIR_TTL_MS;
        self.with_conn(|db| {
            let tx = db.transaction()?;
            tx.execute("DELETE FROM pairing", [])?;
            tx.execute(
                "INSERT INTO pairing(digest, expiry, attempts, ack) VALUES (?1, ?2, 0, ?3)",
                params![dig, expiry, if ack { 1 } else { 0 }],
            )?;
            tx.commit()?;
            Ok(code)
        })
    }

    pub fn pair(&self, code: &str, label: &str) -> Result<Option<Value>> {
        let dig = sha256_hex(code);
        let now = clock();
        self.with_conn(|db| {
            let tx = db.transaction()?;
            let row: Option<(String, i64, i64, i64)> = tx
                .query_row(
                    "SELECT digest, expiry, attempts, ack FROM pairing LIMIT 1",
                    [],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
                )
                .optional()?;
            let Some((stored_digest, expiry, attempts, ack)) = row else {
                return Ok(None);
            };
            if now > expiry || attempts >= 5 {
                tx.execute("DELETE FROM pairing", [])?;
                tx.commit()?;
                return Ok(None);
            }
            if stored_digest != dig {
                tx.execute(
                    "UPDATE pairing SET attempts = attempts + 1 WHERE digest=?1",
                    params![stored_digest],
                )?;
                tx.commit()?;
                return Ok(None);
            }
            tx.execute("DELETE FROM pairing", [])?;
            let client_id = Uuid::new_v4().to_string();
            let raw_token = random_token(32);
            let token_digest = sha256_hex(&raw_token);
            tx.execute(
                "INSERT INTO clients(id, token, label, ack) VALUES (?1, ?2, ?3, ?4)",
                params![client_id, token_digest, label, ack],
            )?;
            tx.commit()?;
            let scopes = if ack != 0 {
                json!(["observe", "acknowledge"])
            } else {
                json!(["observe"])
            };
            Ok(Some(json!({
                "version": VERSION,
                "hostId": self.host_id,
                "clientId": client_id,
                "token": raw_token,
                "scopes": scopes,
            })))
        })
    }

    pub fn auth(&self, raw_token: &str) -> Result<Option<ClientInfo>> {
        if raw_token.is_empty() {
            return Ok(None);
        }
        let dig = sha256_hex(raw_token);
        self.with_conn(|db| {
            let row: Option<(String, String, i64)> = db
                .query_row(
                    "SELECT id, label, ack FROM clients WHERE token=?1",
                    params![dig],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            Ok(row.map(|(id, label, ack)| ClientInfo {
                id,
                label,
                ack: ack != 0,
            }))
        })
    }

    pub fn clients(&self) -> Result<Vec<ClientInfo>> {
        self.with_conn(|db| {
            let mut stmt = db.prepare("SELECT id, label, ack FROM clients ORDER BY label, id")?;
            let rows = stmt.query_map([], |r| {
                Ok(ClientInfo {
                    id: r.get(0)?,
                    label: r.get(1)?,
                    ack: r.get::<_, i64>(2)? != 0,
                })
            })?;
            let mut out = Vec::new();
            for row in rows {
                out.push(row?);
            }
            Ok(out)
        })
    }

    pub fn revoke_client(&self, client_id: &str) -> Result<bool> {
        self.with_conn(|db| {
            let count = db.execute("DELETE FROM clients WHERE id=?1", params![client_id])?;
            Ok(count > 0)
        })
    }

    pub fn ensure_publisher(&self, name: &str) -> Result<String> {
        let token = random_token(24);
        let dig = sha256_hex(&token);
        self.with_conn(|db| {
            db.execute(
                "INSERT OR REPLACE INTO publishers(id, token) VALUES (?1, ?2)",
                params![name, dig],
            )?;
            Ok(token)
        })
    }

    pub fn auth_publisher(&self, raw_token: &str) -> Result<Option<String>> {
        if raw_token.is_empty() {
            return Ok(None);
        }
        let dig = sha256_hex(raw_token);
        self.with_conn(|db| {
            db.query_row(
                "SELECT id FROM publishers WHERE token=?1",
                params![dig],
                |r| r.get(0),
            )
            .optional()
            .map_err(Into::into)
        })
    }

    pub fn remove_publisher(&self, name: &str) -> Result<bool> {
        self.with_conn(|db| {
            let count = db.execute("DELETE FROM publishers WHERE id=?1", params![name])?;
            Ok(count > 0)
        })
    }

    pub fn get_source_state(&self, source_id: &str) -> Result<Option<Value>> {
        self.with_conn(|db| {
            let raw: Option<String> = db
                .query_row(
                    "SELECT body FROM sources WHERE id=?1",
                    params![source_id],
                    |r| r.get(0),
                )
                .optional()?;
            match raw {
                Some(s) => Ok(Some(serde_json::from_str(&s)?)),
                None => Ok(None),
            }
        })
    }

    pub fn set_source_state(&self, source_id: &str, file_id: Option<&str>, body: &Value) -> Result<()> {
        let now = clock();
        self.with_conn(|db| {
            db.execute(
                "INSERT OR REPLACE INTO sources(id, body, touched, file_id) VALUES (?1, ?2, ?3, ?4)",
                params![source_id, body.to_string(), now, file_id],
            )?;
            Ok(())
        })
    }

    pub fn ingest_raw(
        &self,
        raw: &Value,
        provider: &str,
        source: &str,
        origin: &str,
        confidence: &str,
    ) -> Result<bool> {
        let event = normalize(
            raw,
            &self.host_id,
            provider,
            source,
            origin,
            confidence,
            self.public_labels,
        )?;
        self.ingest_normalized(&event)
    }

    pub fn ingest_normalized(&self, event: &Value) -> Result<bool> {
        let event_id = event["eventId"].as_str().unwrap_or("");
        let kind = event["type"].as_str().unwrap_or("");
        let ev_time = event["time"].as_i64().unwrap_or_else(clock);
        let origin = event["origin"].as_str().unwrap_or("live");
        let now = clock();

        self.with_conn(|db| {
            let tx = db.transaction()?;
            let already: bool = tx
                .query_row("SELECT 1 FROM seen WHERE id=?1", params![event_id], |_| Ok(true))
                .optional()?
                .unwrap_or(false);
            if already {
                return Ok(false);
            }
            tx.execute(
                "INSERT INTO seen(id, event_time, native_tool) VALUES (?1, ?2, 0)",
                params![event_id, ev_time],
            )?;

            if is_session_event(kind) {
                let sk = event["sessionKey"].as_str().unwrap_or("");
                tx.execute(
                    "INSERT OR REPLACE INTO sessions(id, updated, body) VALUES (?1, ?2, ?3)",
                    params![sk, ev_time, event.to_string()],
                )?;
                tx.commit()?;
                return Ok(true);
            }

            let task_id = event["taskId"].as_str().unwrap_or("");
            let existing: Option<Value> = tx
                .query_row("SELECT body FROM tasks WHERE id=?1", params![task_id], |r| {
                    r.get::<_, String>(0)
                })
                .optional()?
                .and_then(|s| serde_json::from_str(&s).ok());

            let updated = reduce_task(existing.as_ref(), event, now);
            let provider = updated["provider"].as_str().unwrap_or("custom");
            let project = updated.get("projectId").and_then(|v| v.as_str());
            let state = updated["state"].as_str().unwrap_or("THINKING");
            let started = updated["startedAt"].as_i64().unwrap_or(ev_time);
            let ended = updated.get("endedAt").and_then(|v| v.as_i64());

            tx.execute(
                "INSERT OR REPLACE INTO tasks(id, provider, project, state, started, ended, body) VALUES (?1,?2,?3,?4,?5,?6,?7)",
                params![task_id, provider, project, state, started, ended, updated.to_string()],
            )?;

            let active = if ended.is_some() {
                tx.execute("DELETE FROM active_tasks WHERE task=?1", params![task_id])?;
                false
            } else if origin == "live" {
                tx.execute(
                    "INSERT OR REPLACE INTO active_tasks(task, observed, stale) VALUES (?1, ?2, 0)",
                    params![task_id, now],
                )?;
                true
            } else {
                false
            };

            let mut new_alert: Option<Value> = None;
            if origin == "live" {
                let alert_kind = if kind == "approval.requested" {
                    Some(("PERMISSION", event["data"].get("callId").and_then(|v| v.as_str()).unwrap_or("permission")))
                } else if kind == "task.updated" && event["data"].get("state").and_then(|v| v.as_str()) == Some("WAITING_USER") {
                    Some(("INPUT", event["data"].get("callId").and_then(|v| v.as_str()).unwrap_or("input")))
                } else if let Some(outcome) = outcome_for_event(kind) {
                    Some((outcome, event_id))
                } else {
                    None
                };

                if let Some((ak, req_id)) = alert_kind {
                    let alert_id = crate::protocol::stable(&[task_id, ak, req_id]);
                    let alert = json!({
                        "id": alert_id,
                        "taskId": task_id,
                        "hostId": self.host_id,
                        "provider": provider,
                        "kind": ak,
                        "requestId": req_id,
                        "time": now,
                        "acknowledged": false,
                    });
                    tx.execute(
                        "INSERT OR IGNORE INTO alerts(id, task, created, body) VALUES (?1, ?2, ?3, ?4)",
                        params![alert_id, task_id, now, alert.to_string()],
                    )?;
                    new_alert = Some(alert);
                }
            }

            let epoch: String = tx.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            let frame = json!({
                "version": VERSION,
                "hostId": self.host_id,
                "epoch": epoch,
                "type": kind,
                "event": event,
                "task": updated,
                "alert": new_alert,
                "active": active,
                "referenceTime": now,
            });
            tx.execute("INSERT INTO stream(body) VALUES (?1)", params![frame.to_string()])?;
            tx.execute(
                "DELETE FROM stream WHERE seq <= (SELECT COALESCE(MAX(seq),0) - ?1 FROM stream)",
                params![WINDOW],
            )?;

            tx.commit()?;
            Ok(true)
        })
    }

    pub fn publish_host_status(&self, payload: Value, target_client: Option<&str>) -> Result<()> {
        let now = clock();
        self.with_conn(|db| {
            let epoch: String = db.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            let mut frame = payload;
            if let Some(obj) = frame.as_object_mut() {
                obj.insert("version".into(), json!(VERSION));
                obj.insert("hostId".into(), json!(self.host_id));
                obj.insert("epoch".into(), json!(epoch));
                obj.insert("referenceTime".into(), json!(now));
                if let Some(c) = target_client {
                    obj.insert("_targetClient".into(), json!(c));
                }
            }
            db.execute("INSERT INTO stream(body) VALUES (?1)", params![frame.to_string()])?;
            Ok(())
        })
    }

    pub fn snapshot(&self, client_id: &str) -> Result<Value> {
        let now = clock();
        self.with_conn(|db| {
            let epoch: String = db.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            let cursor: i64 = db.query_row("SELECT COALESCE(MAX(seq), 0) FROM stream", [], |r| r.get(0))?;

            let mut task_stmt = db.prepare(
                "SELECT t.body, a.stale FROM active_tasks a JOIN tasks t ON t.id = a.task ORDER BY a.observed DESC LIMIT ?1",
            )?;
            let mut tasks = Vec::new();
            let rows = task_stmt.query_map(params![MAX_ACTIVE as i64], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
            })?;
            for row in rows {
                let (raw, stale) = row?;
                if let Ok(mut v) = serde_json::from_str::<Value>(&raw) {
                    if stale != 0 {
                        if let Some(obj) = v.as_object_mut() {
                            obj.insert("observation".into(), json!("STALE"));
                            obj.insert("fresh".into(), json!(false));
                        }
                    }
                    tasks.push(v);
                }
            }

            let cutoff = now - RECENT_AGE_MS;
            let mut recent_stmt = db.prepare(
                "SELECT body FROM tasks WHERE ended IS NOT NULL AND ended >= ?1 ORDER BY ended DESC, id DESC LIMIT 16",
            )?;
            let mut recent_results = Vec::new();
            let rrows = recent_stmt.query_map(params![cutoff], |r| r.get::<_, String>(0))?;
            for row in rrows {
                if let Ok(v) = serde_json::from_str::<Value>(&row?) {
                    recent_results.push(v);
                }
            }

            let mut alert_stmt = db.prepare(
                "SELECT a.body, EXISTS(SELECT 1 FROM acknowledgements k WHERE k.alert=a.id AND k.client=?1)
                 FROM alerts a ORDER BY a.created DESC LIMIT ?2",
            )?;
            let mut alerts = Vec::new();
            let arows = alert_stmt.query_map(params![client_id, MAX_ALERTS as i64], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
            })?;
            for row in arows {
                let (raw, acked) = row?;
                if let Ok(mut v) = serde_json::from_str::<Value>(&raw) {
                    if let Some(obj) = v.as_object_mut() {
                        obj.insert("acknowledged".into(), json!(acked != 0));
                    }
                    alerts.push(v);
                }
            }

            let mut prov_stmt = db.prepare("SELECT body FROM providers ORDER BY id")?;
            let mut providers = Vec::new();
            let prows = prov_stmt.query_map([], |r| r.get::<_, String>(0))?;
            for row in prows {
                if let Ok(v) = serde_json::from_str::<Value>(&row?) {
                    if v.get("id").and_then(|x| x.as_str()).is_some()
                        && v.get("state").and_then(|x| x.as_str()).is_some()
                    {
                        providers.push(v);
                    }
                }
            }

            Ok(json!({
                "version": VERSION,
                "hostId": self.host_id,
                "epoch": epoch,
                "cursor": cursor,
                "referenceTime": now,
                "tasks": tasks,
                "recentResults": recent_results,
                "alerts": alerts,
                "providers": providers,
            }))
        })
    }

    pub fn stream_boundary(&self) -> Result<(String, i64, i64)> {
        self.with_conn(|db| {
            let epoch: String = db.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            let min_seq: i64 = db.query_row("SELECT COALESCE(MIN(seq), 0) FROM stream", [], |r| r.get(0))?;
            let max_seq: i64 = db.query_row("SELECT COALESCE(MAX(seq), 0) FROM stream", [], |r| r.get(0))?;
            Ok((epoch, min_seq, max_seq))
        })
    }

    pub fn read_stream_frames(&self, after_seq: i64, max_seq: Option<i64>, client_id: &str) -> Result<Vec<(i64, Value)>> {
        self.with_conn(|db| {
            let mut out = Vec::new();
            let sql = if max_seq.is_some() {
                "SELECT seq, body FROM stream WHERE seq > ?1 AND seq <= ?2 ORDER BY seq ASC LIMIT 64"
            } else {
                "SELECT seq, body FROM stream WHERE seq > ?1 ORDER BY seq ASC LIMIT 64"
            };
            let mut stmt = db.prepare(sql)?;
            let rows = if let Some(hi) = max_seq {
                stmt.query_map(params![after_seq, hi], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?
                    .collect::<std::result::Result<Vec<_>, _>>()?
            } else {
                stmt.query_map(params![after_seq], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?
                    .collect::<std::result::Result<Vec<_>, _>>()?
            };
            for (seq, raw) in rows {
                if let Ok(mut v) = serde_json::from_str::<Value>(&raw) {
                    if let Some(target) = v.get("_targetClient").and_then(|t| t.as_str()) {
                        if target != client_id {
                            let epoch = v["epoch"].clone();
                            out.push((
                                seq,
                                json!({
                                    "version": VERSION,
                                    "hostId": self.host_id,
                                    "epoch": epoch,
                                    "seq": seq,
                                    "type": "cursor",
                                    "referenceTime": clock(),
                                }),
                            ));
                            continue;
                        }
                    }
                    if let Some(obj) = v.as_object_mut() {
                        obj.remove("_targetClient");
                        obj.insert("seq".into(), json!(seq));
                    }
                    out.push((seq, v));
                }
            }
            Ok(out)
        })
    }

    pub fn tasks_page(
        &self,
        provider: Option<&str>,
        project: Option<&str>,
        state: Option<&str>,
        start: Option<i64>,
        end: Option<i64>,
        before: Option<&str>,
        limit: usize,
    ) -> Result<Value> {
        let limit = limit.clamp(1, 50);
        let cursor: Option<(i64, String)> = match before {
            Some(b) if !b.is_empty() => {
                let raw = URL_SAFE_NO_PAD.decode(b)?;
                let val: Value = serde_json::from_slice(&raw)?;
                let arr = val
                    .as_array()
                    .filter(|a| a.len() == 2)
                    .ok_or_else(|| anyhow::anyhow!("invalid cursor"))?;
                let ts = arr[0]
                    .as_i64()
                    .ok_or_else(|| anyhow::anyhow!("invalid cursor"))?;
                let id = arr[1]
                    .as_str()
                    .ok_or_else(|| anyhow::anyhow!("invalid cursor"))?
                    .to_string();
                Some((ts, id))
            }
            _ => None,
        };
        let fetch_limit = (limit + 1) as i64;
        self.with_conn(|db| {
            let (before_started, before_id) = match &cursor {
                Some((ts, id)) => (Some(*ts), Some(id.as_str())),
                None => (None, None),
            };
            let mut stmt = db.prepare(
                "SELECT started, id, body FROM tasks
                 WHERE (?1 IS NULL OR provider=?1)
                   AND (?2 IS NULL OR project=?2)
                   AND (?3 IS NULL OR state=?3)
                   AND (?4 IS NULL OR started>=?4)
                   AND (?5 IS NULL OR started<?5)
                   AND (?6 IS NULL OR started<?6 OR (started=?6 AND id<?7))
                 ORDER BY started DESC, id DESC LIMIT ?8",
            )?;
            let rows = stmt.query_map(
                params![provider, project, state, start, end, before_started, before_id, fetch_limit],
                |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                    ))
                },
            )?;
            let mut entries = Vec::new();
            for row in rows {
                let (st, id, body) = row?;
                if let Ok(v) = serde_json::from_str::<Value>(&body) {
                    entries.push((st, id, v));
                }
            }
            let has_more = entries.len() > limit;
            if has_more {
                entries.truncate(limit);
            }
            let next = if has_more {
                entries.last().map(|(st, id, _)| {
                    let encoded = serde_json::to_vec(&json!([st, id])).unwrap_or_default();
                    Value::String(URL_SAFE_NO_PAD.encode(encoded))
                })
            } else {
                None
            };
            let items: Vec<Value> = entries.into_iter().map(|(_, _, v)| v).collect();
            Ok(json!({ "items": items, "next": next }))
        })
    }

    pub fn task_by_id(&self, task_id: &str) -> Result<Option<Value>> {
        self.with_conn(|db| {
            let raw: Option<String> = db
                .query_row("SELECT body FROM tasks WHERE id=?1", params![task_id], |r| r.get(0))
                .optional()?;
            match raw {
                Some(s) => Ok(Some(serde_json::from_str(&s)?)),
                None => Ok(None),
            }
        })
    }

    pub fn alerts_page(&self, client_id: &str, limit: usize) -> Result<Value> {
        let limit = limit.clamp(1, 50) as i64;
        self.with_conn(|db| {
            let mut stmt = db.prepare(
                "SELECT a.body, EXISTS(SELECT 1 FROM acknowledgements k WHERE k.alert=a.id AND k.client=?1)
                 FROM alerts a ORDER BY a.created DESC LIMIT ?2",
            )?;
            let rows = stmt.query_map(params![client_id, limit], |r| {
                Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))
            })?;
            let mut items = Vec::new();
            for row in rows {
                let (raw, acked) = row?;
                if let Ok(mut v) = serde_json::from_str::<Value>(&raw) {
                    if let Some(obj) = v.as_object_mut() {
                        obj.insert("acknowledged".into(), json!(acked != 0));
                    }
                    items.push(v);
                }
            }
            Ok(json!({ "items": items }))
        })
    }

    pub fn ack_alert(&self, client_id: &str, alert_id: &str) -> Result<bool> {
        let now = clock();
        self.with_conn(|db| {
            let exists: bool = db
                .query_row("SELECT 1 FROM alerts WHERE id=?1", params![alert_id], |_| Ok(true))
                .optional()?
                .unwrap_or(false);
            if !exists {
                return Ok(false);
            }
            db.execute(
                "INSERT OR REPLACE INTO acknowledgements(alert, client, time) VALUES (?1, ?2, ?3)",
                params![alert_id, client_id, now],
            )?;
            let epoch: String = db.query_row("SELECT value FROM meta WHERE key='boot'", [], |r| r.get(0))?;
            let frame = json!({
                "version": VERSION,
                "hostId": self.host_id,
                "epoch": epoch,
                "type": "alert.acknowledged",
                "alertId": alert_id,
                "referenceTime": now,
                "_targetClient": client_id,
            });
            db.execute("INSERT INTO stream(body) VALUES (?1)", params![frame.to_string()])?;
            Ok(true)
        })
    }

    pub fn statistics(&self, period: &str, zone_str: Option<&str>, start: Option<i64>, end: Option<i64>) -> Result<Value> {
        let now_ms = clock();
        let tz: Tz = zone_str
            .and_then(|z| z.parse::<Tz>().ok())
            .unwrap_or(chrono_tz::UTC);
        let now_dt = Utc.timestamp_millis_opt(now_ms).single().unwrap_or_else(Utc::now).with_timezone(&tz);

        let (range_start, range_end) = match period {
            "today" => {
                let s = tz.with_ymd_and_hms(now_dt.year(), now_dt.month(), now_dt.day(), 0, 0, 0)
                    .single()
                    .map(|d| d.timestamp_millis())
                    .unwrap_or(now_ms - DAY_MS);
                (s, now_ms + 1)
            }
            "week" => (now_ms - 7 * DAY_MS, now_ms + 1),
            "month" => (now_ms - 30 * DAY_MS, now_ms + 1),
            "range" => (start.unwrap_or(now_ms - DAY_MS), end.unwrap_or(now_ms + 1)),
            _ => (now_ms - DAY_MS, now_ms + 1),
        };

        self.with_conn(|db| {
            let mut stmt = db.prepare("SELECT body FROM tasks WHERE started >= ?1 AND started < ?2")?;
            let rows = stmt.query_map(params![range_start, range_end], |r| r.get::<_, String>(0))?;
            let mut total = 0i64;
            let mut completed = 0i64;
            let mut failed = 0i64;
            let mut cancelled = 0i64;
            let mut active = 0i64;
            let mut duration_ms = 0i64;
            let mut tokens_total = 0i64;
            let mut token_samples = 0i64;
            let mut tool_calls = 0i64;
            let mut tool_samples = 0i64;

            for row in rows {
                let Ok(v) = serde_json::from_str::<Value>(&row?) else { continue };
                total += 1;
                match v["state"].as_str().unwrap_or("") {
                    "COMPLETED" => completed += 1,
                    "FAILED" => failed += 1,
                    "CANCELLED" => cancelled += 1,
                    _ => active += 1,
                }
                let st = v["startedAt"].as_i64().unwrap_or(0);
                let en = v["endedAt"].as_i64().unwrap_or(v["updatedAt"].as_i64().unwrap_or(st));
                duration_ms += (en - st).max(0);
                if let Some(t) = v.pointer("/tokens/total").and_then(|x| x.as_i64()) {
                    tokens_total += t;
                    token_samples += 1;
                }
                if let Some(tc) = v.get("toolCalls").and_then(|x| x.as_i64()) {
                    tool_calls += tc;
                    tool_samples += 1;
                }
            }

            Ok(json!({
                "version": VERSION,
                "hostId": self.host_id,
                "period": period,
                "start": range_start,
                "end": range_end,
                "total": {
                    "tasks": total,
                    "completed": completed,
                    "failed": failed,
                    "cancelled": cancelled,
                    "active": active,
                    "unknownOutcome": 0,
                    "durationMs": duration_ms,
                    "tokens": if token_samples > 0 { json!(tokens_total) } else { Value::Null },
                    "tokenSamples": token_samples,
                    "toolCalls": if tool_samples > 0 { json!(tool_calls) } else { Value::Null },
                    "toolSamples": tool_samples,
                    "endedInRange": completed + failed + cancelled,
                    "failedInRange": failed,
                },
                "byProvider": {},
                "byProject": {},
            }))
        })
    }

    pub fn sweep_activity(&self) -> Result<bool> {
        let now = clock();
        let stale_before = now - ACTIVE_AGE_MS;
        let remove_before = now - RECENT_AGE_MS;
        self.with_conn(|db| {
            let tx = db.transaction()?;
            let changed1 = tx.execute(
                "UPDATE active_tasks SET stale=1 WHERE stale=0 AND observed < ?1",
                params![stale_before],
            )?;
            let changed2 = tx.execute(
                "DELETE FROM active_tasks WHERE observed < ?1",
                params![remove_before],
            )?;
            tx.commit()?;
            Ok(changed1 > 0 || changed2 > 0)
        })
    }

    pub fn prune(&self, days: u32) -> Result<()> {
        let cutoff = clock() - (days as i64) * DAY_MS;
        self.with_conn(|db| {
            let tx = db.transaction()?;
            tx.execute(
                "DELETE FROM tasks WHERE ended IS NOT NULL AND ended < ?1",
                params![cutoff],
            )?;
            tx.execute("DELETE FROM seen WHERE event_time < ?1", params![cutoff])?;
            tx.commit()?;
            Ok(())
        })
    }

    pub fn doctor_storage(&self) -> Result<Value> {
        let sqlite_bytes = std::fs::metadata(&self.path).map(|m| m.len()).unwrap_or(0);
        let wal_bytes = std::fs::metadata(format!("{}-wal", self.path.display()))
            .map(|m| m.len())
            .unwrap_or(0);
        self.with_conn(|db| {
            let tasks: i64 = db.query_row("SELECT COUNT(*) FROM tasks", [], |r| r.get(0))?;
            let active: i64 = db.query_row("SELECT COUNT(*) FROM active_tasks", [], |r| r.get(0))?;
            let clients: i64 = db.query_row("SELECT COUNT(*) FROM clients", [], |r| r.get(0))?;
            let alerts: i64 = db.query_row("SELECT COUNT(*) FROM alerts", [], |r| r.get(0))?;
            Ok(json!({
                "sqliteBytes": sqlite_bytes,
                "walBytes": wal_bytes,
                "sqliteLimitBytes": self.disk_bytes,
                "counts": {
                    "tasks": tasks,
                    "activeTasks": active,
                    "clients": clients,
                    "alerts": alerts,
                }
            }))
        })
    }
}

pub fn is_terminal(state: &str) -> bool {
    is_terminal_state(state)
}
