pub mod codex;
pub mod git;

use anyhow::{Result, bail};
use base64::Engine;
use base64::engine::general_purpose::URL_SAFE_NO_PAD;
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::{Mutex, Notify, RwLock, Semaphore, oneshot};
use uuid::Uuid;

use crate::config::{BridgeConfig, strip_verbatim};
use crate::protocol::{VERSION, clock, is_valid_identifier};
use crate::store::Store;
use codex::{CodexProvider, ProviderDiagnostic};

pub const SCOPES: &[&str] = &["task_control", "approval", "session_content", "git_write"];
pub const COMMAND_TTL_MS: i64 = 3 * 86_400_000;

const MANAGED_SCHEMA: &str = r#"
CREATE TABLE IF NOT EXISTS managed_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS managed_grants (
    client TEXT NOT NULL REFERENCES clients(id) ON DELETE CASCADE,
    project TEXT NOT NULL, scope TEXT NOT NULL,
    PRIMARY KEY(client,project,scope)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS managed_workspaces (
    id TEXT PRIMARY KEY, project TEXT NOT NULL, path TEXT NOT NULL,
    branch TEXT, base TEXT NOT NULL, state TEXT NOT NULL, created INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS managed_sessions (
    id TEXT PRIMARY KEY, owner TEXT NOT NULL, project TEXT NOT NULL,
    workspace TEXT NOT NULL, provider TEXT NOT NULL, native TEXT, created INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS managed_jobs (
    id TEXT PRIMARY KEY, session TEXT NOT NULL, owner TEXT NOT NULL,
    project TEXT NOT NULL, workspace TEXT NOT NULL, path TEXT NOT NULL,
    provider TEXT NOT NULL, model TEXT, prompt TEXT NOT NULL, title TEXT,
    priority INTEGER NOT NULL DEFAULT 0, state TEXT NOT NULL,
    result TEXT, error TEXT, created INTEGER NOT NULL, started INTEGER,
    ended INTEGER, generation INTEGER NOT NULL DEFAULT 1,
    creation_operation TEXT, observation TEXT
);
CREATE TABLE IF NOT EXISTS managed_shares (
    task TEXT NOT NULL, client TEXT NOT NULL, PRIMARY KEY(task,client)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS managed_receipts (
    owner TEXT NOT NULL, id TEXT NOT NULL, action TEXT NOT NULL,
    project TEXT, target TEXT, binding TEXT NOT NULL,
    state TEXT NOT NULL, reason TEXT, updated INTEGER NOT NULL,
    PRIMARY KEY(owner,id)
) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS managed_requests (
    id TEXT PRIMARY KEY, task TEXT NOT NULL, generation INTEGER NOT NULL,
    category TEXT NOT NULL, context TEXT, binding TEXT NOT NULL,
    state TEXT NOT NULL, expires INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS managed_audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT, actor TEXT NOT NULL, action TEXT NOT NULL,
    project TEXT, target TEXT, operation TEXT, binding TEXT, outcome TEXT, time INTEGER NOT NULL
);
"#;

#[derive(Debug, Clone)]
pub struct ResolvedProject {
    pub id: String,
    pub root: PathBuf,
    pub worktrees: Option<PathBuf>,
    pub base: String,
    pub providers: Vec<String>,
    pub use_existing: bool,
    pub allow_diff: bool,
    pub diff_paths: Vec<String>,
}

pub struct PendingDecision {
    pub tx: oneshot::Sender<Value>,
}

#[derive(Debug)]
pub struct ControlError {
    pub status: u16,
    pub reason: String,
    pub not_admitted: Option<String>,
}

impl ControlError {
    pub fn new(status: u16, reason: impl Into<String>) -> Self {
        Self {
            status,
            reason: reason.into(),
            not_admitted: None,
        }
    }

    pub fn not_admitted(status: u16, reason: impl Into<String>, op_id: impl Into<String>) -> Self {
        Self {
            status,
            reason: reason.into(),
            not_admitted: Some(op_id.into()),
        }
    }
}

#[derive(Clone)]
pub struct ManagedEngine {
    pub store: Store,
    pub projects: BTreeMap<String, ResolvedProject>,
    pub codex: Arc<RwLock<Option<CodexProvider>>>,
    pub diagnostics: BTreeMap<String, ProviderDiagnostic>,
    pub auto_grant_all: bool,
    pub parallel: usize,
    pub public_labels: bool,
    pub slots: Arc<Semaphore>,
    pub notify: Arc<Notify>,
    pub pending_requests: Arc<Mutex<HashMap<String, PendingDecision>>>,
    pub active_peers: Arc<Mutex<HashMap<String, Arc<codex::CodexPeer>>>>,
}

pub fn ensure_managed_schema(store: &Store) -> Result<()> {
    store.with_conn(|db| {
        db.execute_batch(MANAGED_SCHEMA)?;
        Ok(())
    })
}

fn binding_hash(parts: &[&str]) -> String {
    let payload = serde_json::to_string(parts).unwrap_or_default();
    hex::encode(Sha256::digest(payload.as_bytes()))
}

fn parse_operation_time(op_id: &str) -> Result<Option<i64>, ControlError> {
    if op_id != op_id.to_ascii_lowercase() {
        return Err(ControlError::new(400, "invalid operation identity"));
    }
    let parsed = Uuid::parse_str(op_id)
        .map_err(|_| ControlError::new(400, "invalid operation identity"))?;
    match parsed.get_version_num() {
        7 => {
            let bytes = parsed.as_bytes();
            let ms = ((bytes[0] as i64) << 40)
                | ((bytes[1] as i64) << 32)
                | ((bytes[2] as i64) << 24)
                | ((bytes[3] as i64) << 16)
                | ((bytes[4] as i64) << 8)
                | (bytes[5] as i64);
            Ok(Some(ms))
        }
        4 => Ok(None),
        _ => Err(ControlError::new(400, "invalid operation identity")),
    }
}

fn advance_command_clock(db: &Connection, now: i64, write: bool) -> Result<i64> {
    let existing: Option<String> = db
        .query_row(
            "SELECT value FROM managed_settings WHERE key='command-clock'",
            [],
            |r| r.get(0),
        )
        .optional()?;
    let prev = existing
        .and_then(|s| s.parse::<i64>().ok())
        .unwrap_or(0);
    let current = now.max(prev);
    if write && current > prev {
        db.execute(
            "INSERT OR REPLACE INTO managed_settings(key, value) VALUES ('command-clock', ?1)",
            params![current.to_string()],
        )?;
    }
    Ok(current)
}

fn is_owner_or_shared(db: &Connection, client: &str, task_id: &str, owner: &str) -> bool {
    if owner == client {
        return true;
    }
    db.query_row(
        "SELECT 1 FROM managed_shares WHERE task=?1 AND client=?2",
        params![task_id, client],
        |_| Ok(true),
    )
    .optional()
    .ok()
    .flatten()
    .unwrap_or(false)
}

fn record_audit(
    db: &Connection,
    actor: &str,
    action: &str,
    project: Option<&str>,
    target: Option<&str>,
    operation: Option<&str>,
    binding: Option<&str>,
    outcome: &str,
) {
    let _ = db.execute(
        "INSERT INTO managed_audit(actor,action,project,target,operation,binding,outcome,time)
         VALUES (?1,?2,?3,?4,?5,?6,?7,?8)",
        params![actor, action, project, target, operation, binding, outcome, clock()],
    );
}

pub fn set_grants(store: &Store, client: &str, project: &str, scopes: &[String]) -> Result<Value> {
    ensure_managed_schema(store)?;
    if !is_valid_identifier(project) {
        bail!("invalid project identifier");
    }
    for s in scopes {
        if !SCOPES.contains(&s.as_str()) {
            bail!("unknown control scope: {s}");
        }
    }
    store.with_conn(|db| {
        let exists: bool = db
            .query_row("SELECT 1 FROM clients WHERE id=?1", params![client], |_| Ok(true))
            .optional()?
            .unwrap_or(false);
        if !exists {
            bail!("unknown device");
        }
        let tx = db.transaction()?;
        tx.execute(
            "DELETE FROM managed_grants WHERE client=?1 AND project=?2",
            params![client, project],
        )?;
        for s in scopes {
            tx.execute(
                "INSERT INTO managed_grants(client,project,scope) VALUES (?1,?2,?3)",
                params![client, project, s],
            )?;
        }
        let joined = scopes.join(",");
        record_audit(
            &tx,
            "local-admin",
            "grants",
            Some(project),
            Some(client),
            None,
            None,
            &joined,
        );
        tx.commit()?;
        Ok(())
    })?;
    let _ = store.publish_host_status(
        json!({"type": "host.status", "controlChanged": true}),
        Some(client),
    );
    Ok(json!({ "client": client, "project": project, "scopes": scopes }))
}

pub fn get_grants(store: &Store, client: &str, project: &str) -> Result<Vec<String>> {
    ensure_managed_schema(store)?;
    store.with_conn(|db| {
        let mut stmt = db.prepare(
            "SELECT scope FROM managed_grants WHERE client=?1 AND project=?2 ORDER BY scope",
        )?;
        let rows = stmt.query_map(params![client, project], |r| r.get::<_, String>(0))?;
        let mut out = Vec::new();
        for r in rows {
            out.push(r?);
        }
        Ok(out)
    })
}

impl ManagedEngine {
    pub fn from_config(store: Store, cfg: &BridgeConfig) -> Result<Option<Self>> {
        Self::from_config_with_notify(store, cfg, Arc::new(Notify::new()))
    }

    pub fn from_config_with_notify(
        store: Store,
        cfg: &BridgeConfig,
        notify: Arc<Notify>,
    ) -> Result<Option<Self>> {
        let Some(mcfg) = &cfg.managed else {
            return Ok(None);
        };
        if !mcfg.enabled {
            return Ok(None);
        }
        ensure_managed_schema(&store)?;

        let auto_grant_all = cfg.effective_auto_grant_all();
        let allow_full_diff = cfg.effective_allow_full_diff();
        let default_use_existing = cfg.effective_default_use_existing();

        let mut projects = BTreeMap::new();
        let effective = cfg.effective_managed_projects();
        for (id, pcfg) in effective {
            if !is_valid_identifier(&id) {
                continue;
            }
            let root = PathBuf::from(&pcfg.root);
            if !root.is_absolute() || !root.is_dir() {
                continue;
            }
            let canon_root = strip_verbatim(std::fs::canonicalize(&root)?);
            let worktrees = match &pcfg.worktrees {
                Some(w) if !w.trim().is_empty() => {
                    let wp = PathBuf::from(w);
                    if wp.is_absolute() && wp.is_dir() {
                        Some(strip_verbatim(std::fs::canonicalize(&wp)?))
                    } else {
                        None
                    }
                }
                _ => None,
            };
            let allow_diff = pcfg.allow_diff.unwrap_or(allow_full_diff);
            if allow_diff && pcfg.diff_paths.is_empty() && !allow_full_diff {
                bail!("configure diffPaths or enable allowFullDiff for project {id}");
            }
            let use_existing = pcfg
                .use_existing
                .unwrap_or(default_use_existing || worktrees.is_none());
            let providers = if pcfg.providers.is_empty() {
                vec!["codex".to_string()]
            } else {
                pcfg.providers.clone()
            };
            projects.insert(
                id.clone(),
                ResolvedProject {
                    id,
                    root: canon_root,
                    worktrees,
                    base: pcfg.base.clone(),
                    providers,
                    use_existing,
                    allow_diff,
                    diff_paths: pcfg.diff_paths.clone(),
                },
            );
        }

        let mut diagnostics = BTreeMap::new();
        let codex_opts = mcfg.providers.get("codex").cloned().unwrap_or_default();
        let (codex_prov, codex_diag) = CodexProvider::load(cfg, &codex_opts);
        diagnostics.insert("codex".to_string(), codex_diag);

        let parallel = mcfg.parallel.clamp(1, 4);
        Ok(Some(Self {
            store,
            projects,
            codex: Arc::new(RwLock::new(codex_prov)),
            diagnostics,
            auto_grant_all,
            parallel,
            public_labels: cfg.public_labels,
            slots: Arc::new(Semaphore::new(parallel)),
            notify,
            pending_requests: Arc::new(Mutex::new(HashMap::new())),
            active_peers: Arc::new(Mutex::new(HashMap::new())),
        }))
    }

    pub async fn has_codex(&self) -> bool {
        self.codex.read().await.is_some()
    }

    pub async fn discover_codex_models(&self, cwd: PathBuf) {
        let mut guard = self.codex.write().await;
        if let Some(ref mut codex) = *guard {
            let _ = codex.discover_models(&cwd).await;
        }
    }

    pub fn has_scope(&self, db: &Connection, client: &str, project: &str, scope: &str) -> bool {
        if self.auto_grant_all {
            let valid_client: bool = db
                .query_row("SELECT 1 FROM clients WHERE id=?1", params![client], |_| Ok(true))
                .optional()
                .ok()
                .flatten()
                .unwrap_or(false);
            if valid_client && self.projects.contains_key(project) {
                return true;
            }
        }
        db.query_row(
            "SELECT 1 FROM managed_grants WHERE client=?1 AND project=?2 AND scope=?3",
            params![client, project, scope],
            |_| Ok(true),
        )
        .optional()
        .ok()
        .flatten()
        .unwrap_or(false)
    }

    pub fn is_paused(&self, db: &Connection) -> bool {
        db.query_row("SELECT 1 FROM managed_settings WHERE key='paused'", [], |_| Ok(true))
            .optional()
            .ok()
            .flatten()
            .unwrap_or(false)
    }

    pub async fn snapshot(&self, client: &str) -> Result<Value, ControlError> {
        let codex_cap = self
            .codex
            .read()
            .await
            .as_ref()
            .map(|c| c.capabilities_json());
        let has_codex = codex_cap.is_some();

        self.store
            .with_conn(|db| {
                let mut proj_list = Vec::new();
                for (pid, p) in &self.projects {
                    let scopes: Vec<&str> = SCOPES
                        .iter()
                        .copied()
                        .filter(|s| self.has_scope(db, client, pid, s))
                        .collect();
                    if scopes.is_empty() {
                        continue;
                    }
                    let mut spaces = Vec::new();
                    if p.use_existing {
                        spaces.push(pid.clone());
                    }
                    let mut ws_stmt = db.prepare(
                        "SELECT id FROM managed_workspaces WHERE project=?1 AND state='ready' ORDER BY id",
                    )?;
                    for row in ws_stmt.query_map(params![pid], |r| r.get::<_, String>(0))? {
                        spaces.push(row?);
                    }
                    let avail_providers: Vec<String> = p
                        .providers
                        .iter()
                        .filter(|name| *name == "codex" && has_codex)
                        .cloned()
                        .collect();
                    proj_list.push(json!({
                        "id": pid,
                        "scopes": scopes,
                        "workspaces": spaces,
                        "providers": avail_providers,
                        "worktree": p.worktrees.is_some(),
                        "base": p.base,
                        "diff": p.allow_diff,
                    }));
                }

                let mut tasks = Vec::new();
                let mut tstmt = db.prepare(
                    "SELECT id, session, owner, project, workspace, provider, model, title, priority, state, created, started, ended, error
                     FROM managed_jobs ORDER BY (ended IS NULL) DESC, priority DESC, created DESC LIMIT 64",
                )?;
                let rows = tstmt.query_map([], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, String>(5)?,
                        r.get::<_, Option<String>>(6)?,
                        r.get::<_, Option<String>>(7)?,
                        r.get::<_, i64>(8)?,
                        r.get::<_, String>(9)?,
                        r.get::<_, i64>(10)?,
                        r.get::<_, Option<i64>>(11)?,
                        r.get::<_, Option<i64>>(12)?,
                        r.get::<_, Option<String>>(13)?,
                    ))
                })?;
                for row in rows {
                    let (id, session, owner, project, workspace, provider, model, title, priority, state, created, started, ended, error) = row?;
                    if !self.projects.contains_key(&project)
                        || !self.has_scope(db, client, &project, "task_control")
                        || !is_owner_or_shared(db, client, &id, &owner)
                    {
                        continue;
                    }
                    let show_title = if self.has_scope(db, client, &project, "session_content") {
                        title
                    } else {
                        None
                    };
                    tasks.push(json!({
                        "id": id,
                        "sessionId": session,
                        "project": project,
                        "workspace": workspace,
                        "provider": provider,
                        "model": model,
                        "title": show_title,
                        "priority": priority,
                        "state": state,
                        "createdAt": created,
                        "startedAt": started,
                        "endedAt": ended,
                        "error": error,
                    }));
                }

                let mut providers_json = serde_json::Map::new();
                if let Some(cap) = codex_cap {
                    providers_json.insert("codex".into(), cap);
                }

                Ok(json!({
                    "version": VERSION,
                    "hostId": self.store.host_id,
                    "projects": proj_list,
                    "tasks": tasks,
                    "providers": providers_json,
                    "parallel": self.parallel,
                    "providerParallel": {"codex": self.parallel},
                    "paused": self.is_paused(db),
                    "operationIdFormat": "uuidv7",
                }))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))
    }

    pub fn tasks_page(
        &self,
        client: &str,
        group: Option<&str>,
        project: Option<&str>,
        provider: Option<&str>,
        state: Option<&str>,
        before: Option<&str>,
        limit: usize,
    ) -> Result<Value, ControlError> {
        let limit = limit.clamp(1, 50);
        let cursor: Option<(i64, String)> = match before {
            Some(b) if !b.is_empty() => {
                let raw = URL_SAFE_NO_PAD
                    .decode(b)
                    .map_err(|_| ControlError::new(400, "invalid cursor"))?;
                let val: Value = serde_json::from_slice(&raw)
                    .map_err(|_| ControlError::new(400, "invalid cursor"))?;
                let arr = val
                    .as_array()
                    .filter(|a| a.len() == 2)
                    .ok_or_else(|| ControlError::new(400, "invalid cursor"))?;
                let ts = arr[0]
                    .as_i64()
                    .ok_or_else(|| ControlError::new(400, "invalid cursor"))?;
                let id = arr[1]
                    .as_str()
                    .ok_or_else(|| ControlError::new(400, "invalid cursor"))?
                    .to_string();
                Some((ts, id))
            }
            _ => None,
        };

        self.store
            .with_conn(|db| {
                let mut stmt = db.prepare(
                    "SELECT id, session, owner, project, workspace, provider, model, title, priority, state, created, started, ended, error
                     FROM managed_jobs ORDER BY created DESC, id DESC",
                )?;
                let rows = stmt.query_map([], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, String>(5)?,
                        r.get::<_, Option<String>>(6)?,
                        r.get::<_, Option<String>>(7)?,
                        r.get::<_, i64>(8)?,
                        r.get::<_, String>(9)?,
                        r.get::<_, i64>(10)?,
                        r.get::<_, Option<i64>>(11)?,
                        r.get::<_, Option<i64>>(12)?,
                        r.get::<_, Option<String>>(13)?,
                    ))
                })?;

                let mut matched = Vec::new();
                for row in rows {
                    let item = row?;
                    let (ref id, _, ref owner, ref proj, _, ref prov, _, _, _, ref st, _, _, _, _) = item;
                    if !self.projects.contains_key(proj)
                        || !self.has_scope(db, client, proj, "task_control")
                        || !is_owner_or_shared(db, client, id, owner)
                    {
                        continue;
                    }
                    if let Some(p) = project {
                        if proj != p {
                            continue;
                        }
                    }
                    if let Some(pr) = provider {
                        if prov != pr {
                            continue;
                        }
                    }
                    if let Some(s) = state {
                        if st != s {
                            continue;
                        }
                    }
                    if let Some(g) = group {
                        let ok = match g {
                            "queued" => matches!(st.as_str(), "queued" | "dependency" | "resource"),
                            "active" | "running" => matches!(st.as_str(), "running" | "waiting"),
                            "history" => matches!(st.as_str(), "completed" | "failed" | "cancelled" | "unknown"),
                            _ => true,
                        };
                        if !ok {
                            continue;
                        }
                    }
                    matched.push(item);
                }

                let total = matched.len();
                let filtered: Vec<_> = matched
                    .into_iter()
                    .filter(|item| match &cursor {
                        Some((cts, cid)) => (item.10, item.0.as_str()) < (*cts, cid.as_str()),
                        None => true,
                    })
                    .collect();

                let has_more = filtered.len() > limit;
                let page_slice = &filtered[..filtered.len().min(limit)];
                let next = if has_more {
                    page_slice.last().map(|last| {
                        let encoded = serde_json::to_vec(&json!([last.10, last.0])).unwrap_or_default();
                        Value::String(URL_SAFE_NO_PAD.encode(encoded))
                    })
                } else {
                    None
                };

                let items: Vec<Value> = page_slice
                    .iter()
                    .map(|(id, session, _owner, proj, workspace, prov, model, title, priority, st, created, started, ended, error)| {
                        let show_title = if self.has_scope(db, client, proj, "session_content") {
                            title.clone()
                        } else {
                            None
                        };
                        json!({
                            "id": id,
                            "sessionId": session,
                            "project": proj,
                            "workspace": workspace,
                            "provider": prov,
                            "model": model,
                            "title": show_title,
                            "priority": priority,
                            "state": st,
                            "createdAt": created,
                            "startedAt": started,
                            "endedAt": ended,
                            "error": error,
                        })
                    })
                    .collect();

                Ok(json!({
                    "items": items,
                    "total": total,
                    "limit": limit,
                    "next": next,
                }))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))
    }

    pub fn task_detail(&self, client: &str, task_id: &str) -> Result<Value, ControlError> {
        self.store
            .with_conn(|db| {
                let row = db
                    .query_row(
                        "SELECT id, session, owner, project, workspace, provider, model, prompt, title, priority, state, result, error, created, started, ended, generation
                         FROM managed_jobs WHERE id=?1",
                        params![task_id],
                        |r| {
                            Ok((
                                r.get::<_, String>(0)?,
                                r.get::<_, String>(1)?,
                                r.get::<_, String>(2)?,
                                r.get::<_, String>(3)?,
                                r.get::<_, String>(4)?,
                                r.get::<_, String>(5)?,
                                r.get::<_, Option<String>>(6)?,
                                r.get::<_, String>(7)?,
                                r.get::<_, Option<String>>(8)?,
                                r.get::<_, i64>(9)?,
                                r.get::<_, String>(10)?,
                                r.get::<_, Option<String>>(11)?,
                                r.get::<_, Option<String>>(12)?,
                                r.get::<_, i64>(13)?,
                                r.get::<_, Option<i64>>(14)?,
                                r.get::<_, Option<i64>>(15)?,
                                r.get::<_, i64>(16)?,
                            ))
                        },
                    )
                    .optional()?;
                let Some((id, session, owner, project, workspace, provider, model, prompt, title, priority, state, result, error, created, started, ended, generation)) = row else {
                    return Ok(None);
                };
                if !self.has_scope(db, client, &project, "task_control")
                    || !is_owner_or_shared(db, client, &id, &owner)
                {
                    return Ok(None);
                }
                let has_content = self.has_scope(db, client, &project, "session_content");
                let mut messages = Vec::new();
                if has_content {
                    messages.push(json!({"role": "user", "text": prompt}));
                    if let Some(res) = result {
                        messages.push(json!({"role": "assistant", "text": res}));
                    }
                }
                let now = clock();
                let mut req_stmt = db.prepare(
                    "SELECT id, category, context, binding, expires FROM managed_requests
                     WHERE task=?1 AND generation=?2 AND state='pending' AND expires>?3 ORDER BY expires",
                )?;
                let mut requests = Vec::new();
                for rr in req_stmt.query_map(params![id, generation, now], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, i64>(4)?,
                    ))
                })? {
                    let (rid, cat, ctx, binding, expires) = rr?;
                    let needed = if cat == "permission" { "approval" } else { "task_control" };
                    if self.has_scope(db, client, &project, needed) {
                        requests.push(json!({
                            "id": rid,
                            "kind": cat,
                            "context": ctx.and_then(|s| serde_json::from_str::<Value>(&s).ok()).unwrap_or(json!({})),
                            "fingerprint": binding,
                            "expires": expires,
                        }));
                    }
                }
                Ok(Some(json!({
                    "id": id,
                    "sessionId": session,
                    "project": project,
                    "workspace": workspace,
                    "provider": provider,
                    "model": model,
                    "title": if has_content { title } else { None },
                    "priority": priority,
                    "state": state,
                    "error": error,
                    "createdAt": created,
                    "startedAt": started,
                    "endedAt": ended,
                    "messages": messages,
                    "requests": requests,
                    "historicalGit": {},
                })))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?
            .ok_or_else(|| ControlError::new(404, "task unavailable"))
    }

    pub fn task_by_observation(&self, client: &str, obs_id: &str) -> Result<Value, ControlError> {
        let task_id = self
            .store
            .with_conn(|db| {
                db.query_row(
                    "SELECT id FROM managed_jobs WHERE observation=?1",
                    params![obs_id],
                    |r| r.get::<_, String>(0),
                )
                .optional()
                .map_err(Into::into)
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?
            .ok_or_else(|| ControlError::new(404, "task unavailable"))?;
        self.task_detail(client, &task_id)
    }

    pub fn audit_page(&self, client: &str, limit: usize) -> Result<Value, ControlError> {
        let limit = limit.clamp(1, 100) as i64;
        self.store
            .with_conn(|db| {
                let mut stmt = db.prepare(
                    "SELECT id, actor, action, project, target, operation, outcome, time
                     FROM managed_audit ORDER BY id DESC LIMIT ?1",
                )?;
                let mut items = Vec::new();
                for row in stmt.query_map(params![limit], |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, Option<String>>(3)?,
                        r.get::<_, Option<String>>(4)?,
                        r.get::<_, Option<String>>(5)?,
                        r.get::<_, Option<String>>(6)?,
                        r.get::<_, i64>(7)?,
                    ))
                })? {
                    let (id, actor, action, project, target, operation, outcome, time) = row?;
                    let allowed = match &project {
                        Some(p) => self.has_scope(db, client, p, "task_control"),
                        None => actor == client,
                    };
                    if allowed {
                        items.push(json!({
                            "id": id,
                            "actor": actor,
                            "action": action,
                            "project": project,
                            "target": target,
                            "operationId": operation,
                            "outcome": outcome,
                            "time": time,
                        }));
                    }
                }
                Ok(json!({ "items": items }))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))
    }

    pub fn receipt(&self, client: &str, op_id: &str) -> Result<Value, ControlError> {
        let stamp = parse_operation_time(op_id)?;
        let now = clock();
        self.store
            .with_conn(|db| {
                let row = db
                    .query_row(
                        "SELECT id, action, target, state, reason, updated FROM managed_receipts WHERE owner=?1 AND id=?2",
                        params![client, op_id],
                        |r| {
                            Ok(json!({
                                "operationId": r.get::<_, String>(0)?,
                                "action": r.get::<_, String>(1)?,
                                "target": r.get::<_, Option<String>>(2)?,
                                "state": r.get::<_, String>(3)?,
                                "reason": r.get::<_, Option<String>>(4)?,
                                "updatedAt": r.get::<_, i64>(5)?,
                            }))
                        },
                    )
                    .optional()?;
                if let Some(found) = row {
                    return Ok(Ok(found));
                }
                let persisted = advance_command_clock(db, now, false)?;
                if let Some(s) = stamp {
                    if s > persisted - COMMAND_TTL_MS {
                        return Ok(Err(ControlError::new(404, "receipt unavailable")));
                    }
                }
                let target: Option<String> = db
                    .query_row(
                        "SELECT id FROM managed_jobs WHERE owner=?1 AND creation_operation=?2",
                        params![client, op_id],
                        |r| r.get(0),
                    )
                    .optional()?;
                if let Some(tid) = target {
                    return Ok(Ok(json!({
                        "operationId": op_id,
                        "action": "create",
                        "state": "received",
                        "target": tid,
                        "reason": "retained_creation_identity",
                    })));
                }
                let _ = advance_command_clock(db, now, true)?;
                Ok(Err(ControlError::new(410, "operation_window_closed")))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?
    }

    pub fn receipts_page(&self, client: &str, limit: usize) -> Result<Value, ControlError> {
        let limit = limit.clamp(1, 64) as i64;
        self.store
            .with_conn(|db| {
                let mut stmt = db.prepare(
                    "SELECT id, action, target, state, reason, updated FROM managed_receipts
                     WHERE owner=?1 ORDER BY updated DESC, id DESC LIMIT ?2",
                )?;
                let mut items = Vec::new();
                for r in stmt.query_map(params![client, limit], |r| {
                    Ok(json!({
                        "operationId": r.get::<_, String>(0)?,
                        "action": r.get::<_, String>(1)?,
                        "target": r.get::<_, Option<String>>(2)?,
                        "state": r.get::<_, String>(3)?,
                        "reason": r.get::<_, Option<String>>(4)?,
                        "updatedAt": r.get::<_, i64>(5)?,
                    }))
                })? {
                    items.push(r?);
                }
                Ok(json!({ "items": items, "next": Value::Null }))
            })
            .map_err(|e| ControlError::new(500, e.to_string()))
    }

    pub fn inspect_workspace_for_client(
        &self,
        client: &str,
        workspace: &str,
        want_diff: bool,
    ) -> Result<Value, ControlError> {
        let (project_id, target_root) = if let Some(proj) = self.projects.get(workspace) {
            (workspace.to_string(), proj.root.clone())
        } else {
            let ws_row = self
                .store
                .with_conn(|db| {
                    db.query_row(
                        "SELECT project, path FROM managed_workspaces WHERE id=?1 AND state='ready'",
                        params![workspace],
                        |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                    )
                    .optional()
                    .map_err(Into::into)
                })
                .map_err(|e| ControlError::new(500, e.to_string()))?;
            match ws_row {
                Some((pid, p)) => (pid, PathBuf::from(p)),
                None => return Err(ControlError::new(404, "workspace unavailable")),
            }
        };

        let Some(proj) = self.projects.get(&project_id) else {
            return Err(ControlError::new(404, "workspace unavailable"));
        };
        let allowed = self
            .store
            .with_conn(|db| {
                let ok_ctrl = self.has_scope(db, client, &project_id, "task_control");
                let ok_diff = !want_diff || self.has_scope(db, client, &project_id, "session_content");
                Ok(ok_ctrl && ok_diff)
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?;
        if !allowed {
            return Err(ControlError::new(403, "workspace not authorized"));
        }
        git::inspect_workspace(
            &target_root,
            &self.store.host_id,
            self.public_labels,
            want_diff,
            proj.allow_diff,
            &proj.diff_paths,
        )
        .map_err(|e| ControlError::new(400, e.to_string()))
    }

    fn check_idempotency_and_window(
        &self,
        db: &Connection,
        client: &str,
        op_id: &str,
        action: &str,
        binding: &str,
        now: i64,
    ) -> Result<Option<Value>, ControlError> {
        let stamp = parse_operation_time(op_id)?;
        let existing = db
            .query_row(
                "SELECT action, target, binding, state, reason, updated FROM managed_receipts WHERE owner=?1 AND id=?2",
                params![client, op_id],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, Option<String>>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, Option<String>>(4)?,
                        r.get::<_, i64>(5)?,
                    ))
                },
            )
            .optional()
            .map_err(|e| ControlError::new(500, e.to_string()))?;

        if let Some((old_action, target, old_binding, state, reason, updated)) = existing {
            if old_action != action || old_binding != binding {
                return Err(ControlError::new(409, "operation_conflict"));
            }
            return Ok(Some(json!({
                "operationId": op_id,
                "action": old_action,
                "target": target,
                "state": state,
                "reason": reason,
                "updatedAt": updated,
            })));
        }

        let persisted = advance_command_clock(db, now, true)
            .map_err(|e| ControlError::new(500, e.to_string()))?;
        match stamp {
            Some(s) if s > persisted - COMMAND_TTL_MS => Ok(None),
            _ => Err(ControlError::new(410, "operation_window_closed")),
        }
    }

    pub async fn handle_command(&self, client: &str, body: Value) -> Result<Value, ControlError> {
        let op_id = body
            .get("operationId")
            .and_then(|v| v.as_str())
            .ok_or_else(|| ControlError::new(400, "missing operationId"))?
            .to_string();
        let action = body
            .get("action")
            .and_then(|v| v.as_str())
            .ok_or_else(|| ControlError::new(400, "missing action"))?
            .to_string();
        let now = clock();

        match action.as_str() {
            "create" => {
                let project = body
                    .get("project")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing project", &op_id))?;
                let prompt = body
                    .get("prompt")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing prompt", &op_id))?;
                let provider = body
                    .get("provider")
                    .and_then(|v| v.as_str())
                    .unwrap_or("codex");
                let workspace = body
                    .get("workspace")
                    .and_then(|v| v.as_str())
                    .unwrap_or(project);
                let model = body.get("model").and_then(|v| v.as_str()).map(str::to_string);
                let priority = body
                    .get("priority")
                    .and_then(|v| v.as_i64())
                    .unwrap_or(0)
                    .clamp(-10, 10);

                let Some(proj) = self.projects.get(project) else {
                    return Err(ControlError::not_admitted(404, "unknown project", &op_id));
                };
                if provider != "codex" || !self.has_codex().await {
                    return Err(ControlError::not_admitted(400, "provider unavailable", &op_id));
                }

                let binding = binding_hash(&[
                    "create",
                    project,
                    workspace,
                    provider,
                    model.as_deref().unwrap_or(""),
                    prompt,
                ]);
                let task_id = Uuid::now_v7().to_string();
                let session_id = Uuid::now_v7().to_string();
                let title: String = prompt.chars().take(64).collect();

                let outcome = self
                    .store
                    .with_conn(|db| -> Result<Result<(Value, bool), ControlError>> {
                        if let Some(existing) = self
                            .check_idempotency_and_window(db, client, &op_id, "create", &binding, now)
                            .transpose()
                        {
                            return match existing {
                                Ok(v) => Ok(Ok((v, false))),
                                Err(e) => Ok(Err(e)),
                            };
                        }
                        if !self.has_scope(db, client, project, "task_control") {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        if self.is_paused(db) {
                            return Ok(Err(ControlError::not_admitted(409, "queue_paused", &op_id)));
                        }

                        // Resolve workspace path (either existing project root or ready managed worktree)
                        let run_path = if workspace == project {
                            if !proj.use_existing {
                                return Ok(Err(ControlError::not_admitted(
                                    400,
                                    "existing_workspace_disabled",
                                    &op_id,
                                )));
                            }
                            proj.root.to_string_lossy().into_owned()
                        } else {
                            let ws_path: Option<String> = db
                                .query_row(
                                    "SELECT path FROM managed_workspaces WHERE id=?1 AND project=?2 AND state='ready'",
                                    params![workspace, project],
                                    |r| r.get(0),
                                )
                                .optional()?;
                            match ws_path {
                                Some(p) => p,
                                None => {
                                    return Ok(Err(ControlError::not_admitted(
                                        404,
                                        "workspace_unavailable",
                                        &op_id,
                                    )));
                                }
                            }
                        };

                        let tx = db.transaction()?;
                        tx.execute(
                            "INSERT INTO managed_sessions(id,owner,project,workspace,provider,created) VALUES (?1,?2,?3,?4,?5,?6)",
                            params![session_id, client, project, workspace, provider, now],
                        )?;
                        tx.execute(
                            "INSERT INTO managed_jobs(id,session,owner,project,workspace,path,provider,model,prompt,title,priority,state,created,creation_operation)
                             VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,'queued',?12,?13)",
                            params![task_id, session_id, client, project, workspace, run_path, provider, model, prompt, title, priority, now, op_id],
                        )?;
                        tx.execute(
                            "INSERT INTO managed_receipts(owner,id,action,project,target,binding,state,updated)
                             VALUES (?1,?2,'create',?3,?4,?5,'received',?6)",
                            params![client, op_id, project, task_id, binding, now],
                        )?;
                        record_audit(
                            &tx,
                            client,
                            "create",
                            Some(project),
                            Some(&task_id),
                            Some(&op_id),
                            Some(&binding),
                            "received",
                        );
                        tx.commit()?;
                        Ok(Ok((
                            json!({
                                "operationId": op_id,
                                "action": "create",
                                "target": task_id,
                                "state": "received",
                                "updatedAt": now,
                            }),
                            true,
                        )))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;

                let (receipt_json, is_new) = outcome;
                if is_new {
                    let _ = self.store.publish_host_status(
                        json!({"type": "host.status", "controlChanged": true}),
                        Some(client),
                    );
                    self.notify.notify_waiters();

                    let engine = self.clone();
                    let tid = task_id.clone();
                    tokio::spawn(async move {
                        engine.execute_job(&tid).await;
                    });
                }

                Ok(receipt_json)
            }
            "decide" | "answer" => {
                let req_id = body
                    .get("requestId")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing requestId", &op_id))?;
                let expected_task = body.get("taskId").and_then(|v| v.as_str());
                let expected_fp = body.get("fingerprint").and_then(|v| v.as_str());
                let decision = body.get("decision").cloned().unwrap_or(json!("decline"));
                let decision_str = decision.to_string();
                let binding = binding_hash(&[
                    &action,
                    req_id,
                    expected_task.unwrap_or(""),
                    expected_fp.unwrap_or(""),
                    &decision_str,
                ]);

                // Authorize & check idempotency/window BEFORE touching pending_requests
                let auth_res = self
                    .store
                    .with_conn(|db| -> Result<Result<Option<Value>, ControlError>> {
                        if let Some(existing) = self
                            .check_idempotency_and_window(db, client, &op_id, &action, &binding, now)
                            .transpose()
                        {
                            return match existing {
                                Ok(v) => Ok(Ok(Some(v))),
                                Err(e) => Ok(Err(e)),
                            };
                        }
                        let row = db
                            .query_row(
                                "SELECT r.task, r.category, r.binding, r.state, r.expires, j.owner, j.project
                                 FROM managed_requests r JOIN managed_jobs j ON j.id=r.task
                                 WHERE r.id=?1",
                                params![req_id],
                                |r| {
                                    Ok((
                                        r.get::<_, String>(0)?,
                                        r.get::<_, String>(1)?,
                                        r.get::<_, String>(2)?,
                                        r.get::<_, String>(3)?,
                                        r.get::<_, i64>(4)?,
                                        r.get::<_, String>(5)?,
                                        r.get::<_, String>(6)?,
                                    ))
                                },
                            )
                            .optional()?;
                        let Some((task_id, category, req_fp, req_state, expires, owner, project)) = row else {
                            return Ok(Err(ControlError::not_admitted(404, "request_not_found", &op_id)));
                        };
                        let needed_scope = if category == "permission" {
                            "approval"
                        } else {
                            "task_control"
                        };
                        if !self.has_scope(db, client, &project, needed_scope)
                            || !is_owner_or_shared(db, client, &task_id, &owner)
                        {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        if let Some(tid) = expected_task {
                            if tid != task_id {
                                return Ok(Err(ControlError::not_admitted(409, "task_mismatch", &op_id)));
                            }
                        }
                        if let Some(fp) = expected_fp {
                            if !fp.is_empty() && fp != req_fp {
                                return Ok(Err(ControlError::not_admitted(409, "fingerprint_mismatch", &op_id)));
                            }
                        }
                        if req_state != "pending" || expires <= now {
                            return Ok(Err(ControlError::not_admitted(409, "request_expired", &op_id)));
                        }
                        Ok(Ok(None))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;

                if let Some(existing) = auth_res {
                    return Ok(existing);
                }

                let mut map = self.pending_requests.lock().await;
                if let Some(pending) = map.remove(req_id) {
                    let _ = pending.tx.send(decision);
                    let _ = self.store.with_conn(|db| {
                        let tx = db.transaction()?;
                        tx.execute(
                            "UPDATE managed_requests SET state='resolved' WHERE id=?1",
                            params![req_id],
                        )?;
                        tx.execute(
                            "INSERT INTO managed_receipts(owner,id,action,target,binding,state,updated)
                             VALUES (?1,?2,?3,?4,?5,'accepted',?6)",
                            params![client, op_id, action, req_id, binding, now],
                        )?;
                        record_audit(
                            &tx,
                            client,
                            &action,
                            None,
                            Some(req_id),
                            Some(&op_id),
                            Some(&binding),
                            "accepted",
                        );
                        tx.commit()?;
                        Ok(())
                    });
                    self.notify.notify_waiters();
                    Ok(json!({
                        "operationId": op_id,
                        "action": action,
                        "target": req_id,
                        "state": "accepted",
                        "updatedAt": now,
                    }))
                } else {
                    Err(ControlError::not_admitted(409, "request_expired", &op_id))
                }
            }
            "interrupt" | "cancel" => {
                let task_id = body
                    .get("taskId")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing taskId", &op_id))?;
                let binding = binding_hash(&[&action, task_id]);

                let auth_res = self
                    .store
                    .with_conn(|db| -> Result<Result<Option<Value>, ControlError>> {
                        if let Some(existing) = self
                            .check_idempotency_and_window(db, client, &op_id, &action, &binding, now)
                            .transpose()
                        {
                            return match existing {
                                Ok(v) => Ok(Ok(Some(v))),
                                Err(e) => Ok(Err(e)),
                            };
                        }
                        let row = db
                            .query_row(
                                "SELECT owner, project FROM managed_jobs WHERE id=?1",
                                params![task_id],
                                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                            )
                            .optional()?;
                        let Some((owner, project)) = row else {
                            return Ok(Err(ControlError::not_admitted(404, "task unavailable", &op_id)));
                        };
                        if !self.has_scope(db, client, &project, "task_control")
                            || !is_owner_or_shared(db, client, task_id, &owner)
                        {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        Ok(Ok(None))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;

                if let Some(existing) = auth_res {
                    return Ok(existing);
                }

                if let Some(peer) = self.active_peers.lock().await.remove(task_id) {
                    peer.close().await;
                }
                let _ = self.store.with_conn(|db| {
                    let tx = db.transaction()?;
                    tx.execute(
                        "UPDATE managed_jobs SET state='cancelled', ended=?1 WHERE id=?2 AND ended IS NULL",
                        params![now, task_id],
                    )?;
                    tx.execute(
                        "INSERT INTO managed_receipts(owner,id,action,target,binding,state,updated)
                         VALUES (?1,?2,?3,?4,?5,'observed',?6)",
                        params![client, op_id, action, task_id, binding, now],
                    )?;
                    record_audit(
                        &tx,
                        client,
                        &action,
                        None,
                        Some(task_id),
                        Some(&op_id),
                        Some(&binding),
                        "observed",
                    );
                    tx.commit()?;
                    Ok(())
                });
                let _ = self.store.publish_host_status(
                    json!({"type": "host.status", "controlChanged": true}),
                    Some(client),
                );
                self.notify.notify_waiters();
                Ok(json!({
                    "operationId": op_id,
                    "action": action,
                    "target": task_id,
                    "state": "observed",
                    "updatedAt": now,
                }))
            }
            "priority" => {
                let task_id = body
                    .get("taskId")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing taskId", &op_id))?;
                let priority = body
                    .get("priority")
                    .and_then(|v| v.as_i64())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing priority", &op_id))?
                    .clamp(-10, 10);
                let prio_s = priority.to_string();
                let binding = binding_hash(&["priority", task_id, &prio_s]);

                let res = self
                    .store
                    .with_conn(|db| -> Result<Result<Value, ControlError>> {
                        if let Some(existing) = self
                            .check_idempotency_and_window(db, client, &op_id, "priority", &binding, now)
                            .transpose()
                        {
                            return Ok(existing);
                        }
                        let row = db
                            .query_row(
                                "SELECT owner, project FROM managed_jobs WHERE id=?1",
                                params![task_id],
                                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                            )
                            .optional()?;
                        let Some((owner, project)) = row else {
                            return Ok(Err(ControlError::not_admitted(404, "task unavailable", &op_id)));
                        };
                        if !self.has_scope(db, client, &project, "task_control")
                            || !is_owner_or_shared(db, client, task_id, &owner)
                        {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        let tx = db.transaction()?;
                        tx.execute(
                            "UPDATE managed_jobs SET priority=?1 WHERE id=?2",
                            params![priority, task_id],
                        )?;
                        tx.execute(
                            "INSERT INTO managed_receipts(owner,id,action,project,target,binding,state,updated)
                             VALUES (?1,?2,'priority',?3,?4,?5,'observed',?6)",
                            params![client, op_id, project, task_id, binding, now],
                        )?;
                        record_audit(
                            &tx,
                            client,
                            "priority",
                            Some(&project),
                            Some(task_id),
                            Some(&op_id),
                            Some(&binding),
                            "observed",
                        );
                        tx.commit()?;
                        Ok(Ok(json!({
                            "operationId": op_id,
                            "action": "priority",
                            "target": task_id,
                            "state": "observed",
                            "updatedAt": now,
                        })))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;
                self.notify.notify_waiters();
                Ok(res)
            }
            "worktreeCreate" => {
                let project = body
                    .get("project")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing project", &op_id))?;
                let name = body
                    .get("name")
                    .and_then(|v| v.as_str())
                    .filter(|n| is_valid_identifier(n))
                    .ok_or_else(|| ControlError::not_admitted(400, "invalid worktree name", &op_id))?;
                let Some(proj) = self.projects.get(project) else {
                    return Err(ControlError::not_admitted(404, "unknown project", &op_id));
                };
                let Some(wt_root) = &proj.worktrees else {
                    return Err(ControlError::not_admitted(400, "worktrees_not_configured", &op_id));
                };
                let binding = binding_hash(&["worktreeCreate", project, name]);
                let existing = self
                    .store
                    .with_conn(|db| -> Result<Result<Option<Value>, ControlError>> {
                        if let Some(ex) = self
                            .check_idempotency_and_window(db, client, &op_id, "worktreeCreate", &binding, now)
                            .transpose()
                        {
                            return match ex {
                                Ok(v) => Ok(Ok(Some(v))),
                                Err(e) => Ok(Err(e)),
                            };
                        }
                        if !self.has_scope(db, client, project, "git_write") {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        Ok(Ok(None))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;
                if let Some(v) = existing {
                    return Ok(v);
                }
                let created_path = git::create_worktree(&proj.root, wt_root, name, &proj.base)
                    .map_err(|e| ControlError::not_admitted(400, e.to_string(), &op_id))?;
                let ws_id = format!("{project}:{name}");
                let branch = format!("dormpanel/{name}");
                let path_str = created_path.to_string_lossy().into_owned();
                let _ = self.store.with_conn(|db| {
                    let tx = db.transaction()?;
                    tx.execute(
                        "INSERT INTO managed_workspaces(id,project,path,branch,base,state,created)
                         VALUES (?1,?2,?3,?4,?5,'ready',?6)",
                        params![ws_id, project, path_str, branch, proj.base, now],
                    )?;
                    tx.execute(
                        "INSERT INTO managed_receipts(owner,id,action,project,target,binding,state,updated)
                         VALUES (?1,?2,'worktreeCreate',?3,?4,?5,'observed',?6)",
                        params![client, op_id, project, ws_id, binding, now],
                    )?;
                    tx.commit()?;
                    Ok(())
                });
                self.notify.notify_waiters();
                Ok(json!({
                    "operationId": op_id,
                    "action": "worktreeCreate",
                    "target": ws_id,
                    "state": "observed",
                    "updatedAt": now,
                }))
            }
            "worktreeRemove" => {
                let ws_id = body
                    .get("workspace")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::not_admitted(400, "missing workspace", &op_id))?;
                let binding = binding_hash(&["worktreeRemove", ws_id]);
                let lookup = self
                    .store
                    .with_conn(|db| -> Result<Result<Result<Value, (String, String)>, ControlError>> {
                        if let Some(ex) = self
                            .check_idempotency_and_window(db, client, &op_id, "worktreeRemove", &binding, now)
                            .transpose()
                        {
                            return match ex {
                                Ok(v) => Ok(Ok(Ok(v))),
                                Err(e) => Ok(Err(e)),
                            };
                        }
                        let row = db
                            .query_row(
                                "SELECT project, path FROM managed_workspaces WHERE id=?1 AND state='ready'",
                                params![ws_id],
                                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                            )
                            .optional()?;
                        let Some((project, path)) = row else {
                            return Ok(Err(ControlError::not_admitted(404, "workspace_unavailable", &op_id)));
                        };
                        if !self.has_scope(db, client, &project, "git_write") {
                            return Ok(Err(ControlError::not_admitted(403, "forbidden", &op_id)));
                        }
                        Ok(Ok(Err((project, path))))
                    })
                    .map_err(|e| ControlError::new(500, e.to_string()))??;
                let (project, path_str) = match lookup {
                    Ok(existing) => return Ok(existing),
                    Err(pair) => pair,
                };
                let Some(proj) = self.projects.get(&project) else {
                    return Err(ControlError::not_admitted(404, "unknown project", &op_id));
                };
                git::remove_worktree(&proj.root, &PathBuf::from(&path_str))
                    .map_err(|e| ControlError::not_admitted(400, e.to_string(), &op_id))?;
                let _ = self.store.with_conn(|db| {
                    let tx = db.transaction()?;
                    tx.execute("DELETE FROM managed_workspaces WHERE id=?1", params![ws_id])?;
                    tx.execute(
                        "INSERT INTO managed_receipts(owner,id,action,project,target,binding,state,updated)
                         VALUES (?1,?2,'worktreeRemove',?3,?4,?5,'observed',?6)",
                        params![client, op_id, project, ws_id, binding, now],
                    )?;
                    tx.commit()?;
                    Ok(())
                });
                self.notify.notify_waiters();
                Ok(json!({
                    "operationId": op_id,
                    "action": "worktreeRemove",
                    "target": ws_id,
                    "state": "observed",
                    "updatedAt": now,
                }))
            }
            _ => Err(ControlError::not_admitted(
                400,
                format!("unsupported action: {action}"),
                &op_id,
            )),
        }
    }

    async fn execute_job(&self, task_id: &str) {
        let Ok(_permit) = self.slots.clone().acquire_owned().await else {
            return;
        };
        let codex = match self.codex.read().await.clone() {
            Some(c) => c,
            None => return,
        };

        let job_info = self.store.with_conn(|db| {
            db.query_row(
                "SELECT path, prompt, model, project, state FROM managed_jobs WHERE id=?1",
                params![task_id],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                    ))
                },
            )
            .optional()
            .map_err(Into::into)
        });
        let Ok(Some((path_str, prompt, model, project, state))) = job_info else {
            return;
        };
        if state != "queued" {
            return;
        }

        let now = clock();
        let _ = self.store.with_conn(|db| {
            db.execute(
                "UPDATE managed_jobs SET state='running', started=?1 WHERE id=?2 AND state='queued'",
                params![now, task_id],
            )?;
            Ok(())
        });
        let _ = self.store.publish_host_status(
            json!({"type": "host.status", "controlChanged": true}),
            None,
        );
        self.notify.notify_waiters();

        let cwd = PathBuf::from(&path_str);
        let Ok(peer) = codex.open_peer(&cwd).await else {
            let _ = self.store.with_conn(|db| {
                db.execute(
                    "UPDATE managed_jobs SET state='failed', error='failed_to_start_codex', ended=?1 WHERE id=?2",
                    params![clock(), task_id],
                )?;
                Ok(())
            });
            self.notify.notify_waiters();
            return;
        };

        let peer = Arc::new(peer);
        self.active_peers
            .lock()
            .await
            .insert(task_id.to_string(), peer.clone());

        let startup = json!({
            "cwd": path_str,
            "approvalPolicy": codex.approval_policy,
            "sandbox": codex.sandbox,
        });
        let thread_res = peer.rpc("thread/start", startup).await;
        let Ok(thread_val) = thread_res else {
            peer.close().await;
            self.active_peers.lock().await.remove(task_id);
            let _ = self.store.with_conn(|db| {
                db.execute(
                    "UPDATE managed_jobs SET state='failed', error='thread_start_failed', ended=?1 WHERE id=?2",
                    params![clock(), task_id],
                )?;
                Ok(())
            });
            self.notify.notify_waiters();
            return;
        };
        let thread_id = thread_val
            .pointer("/thread/id")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();

        let mut turn_params = json!({
            "threadId": thread_id,
            "cwd": path_str,
            "approvalPolicy": codex.approval_policy,
            "input": [{"type": "text", "text": prompt}],
        });
        if let Some(m) = model.or_else(|| codex.default_model.clone()) {
            if let Some(obj) = turn_params.as_object_mut() {
                obj.insert("model".into(), json!(m));
            }
        }
        let _ = peer.rpc("turn/start", turn_params).await;

        let mut final_text = String::new();
        let mut final_state = "completed";
        {
            let mut rx = peer.incoming_rx.lock().await;
            while let Some(msg) = rx.recv().await {
                let method = msg.get("method").and_then(|v| v.as_str()).unwrap_or("");
                if method.contains("approval") || method.contains("requestApproval") {
                    let rpc_id = msg.get("id").cloned().unwrap_or(Value::Null);
                    let req_id = Uuid::now_v7().to_string();
                    let expires = clock() + 180_000;
                    let params_str = msg.get("params").unwrap_or(&json!({})).to_string();
                    let req_fp = binding_hash(&[task_id, &req_id, &params_str]);
                    let (tx, decision_rx) = oneshot::channel();
                    self.pending_requests
                        .lock()
                        .await
                        .insert(req_id.clone(), PendingDecision { tx });
                    let _ = self.store.with_conn(|db| {
                        db.execute(
                            "INSERT INTO managed_requests(id,task,generation,category,context,binding,state,expires)
                             VALUES (?1,?2,1,'permission',?3,?4,'pending',?5)",
                            params![req_id, task_id, params_str, req_fp, expires],
                        )?;
                        Ok(())
                    });
                    let _ = self.store.publish_host_status(
                        json!({"type": "host.status", "controlChanged": true, "project": project}),
                        None,
                    );
                    self.notify.notify_waiters();
                    let decision = tokio::time::timeout(std::time::Duration::from_secs(180), decision_rx)
                        .await
                        .ok()
                        .and_then(|r| r.ok())
                        .unwrap_or(json!("decline"));
                    let _ = peer.reply(rpc_id, json!({"decision": decision})).await;
                } else if method == "item/agentMessage/delta" {
                    if let Some(delta) = msg.pointer("/params/delta").and_then(|v| v.as_str()) {
                        final_text.push_str(delta);
                    }
                } else if method == "turn/completed" {
                    break;
                } else if method == "turn/failed" {
                    final_state = "failed";
                    break;
                }
            }
        }

        peer.close().await;
        self.active_peers.lock().await.remove(task_id);
        let _ = self.store.with_conn(|db| {
            db.execute(
                "UPDATE managed_jobs SET state=?1, result=?2, ended=?3 WHERE id=?4 AND ended IS NULL",
                params![final_state, final_text, clock(), task_id],
            )?;
            Ok(())
        });
        let _ = self
            .store
            .publish_host_status(json!({"type": "host.status", "controlChanged": true}), None);
        self.notify.notify_waiters();
    }
}
