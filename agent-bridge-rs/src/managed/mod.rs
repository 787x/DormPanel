pub mod codex;
pub mod git;

use anyhow::{Result, bail};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::Arc;
use tokio::sync::{Mutex, Notify, oneshot};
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
}

#[derive(Clone)]
pub struct ManagedEngine {
    pub store: Store,
    pub projects: BTreeMap<String, ResolvedProject>,
    pub codex: Option<CodexProvider>,
    pub diagnostics: BTreeMap<String, ProviderDiagnostic>,
    pub auto_grant_all: bool,
    pub parallel: usize,
    pub public_labels: bool,
    pub wake: Arc<Notify>,
    pub pending_requests: Arc<Mutex<HashMap<String, PendingDecision>>>,
    pub active_peers: Arc<Mutex<HashMap<String, Arc<codex::CodexPeer>>>>,
}

pub fn ensure_managed_schema(store: &Store) -> Result<()> {
    store.with_conn(|db| {
        db.execute_batch(MANAGED_SCHEMA)?;
        Ok(())
    })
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
        let mut stmt = db.prepare("SELECT scope FROM managed_grants WHERE client=?1 AND project=?2 ORDER BY scope")?;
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

        Ok(Some(Self {
            store,
            projects,
            codex: codex_prov,
            diagnostics,
            auto_grant_all,
            parallel: mcfg.parallel.clamp(1, 4),
            public_labels: cfg.public_labels,
            wake: Arc::new(Notify::new()),
            pending_requests: Arc::new(Mutex::new(HashMap::new())),
            active_peers: Arc::new(Mutex::new(HashMap::new())),
        }))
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

    pub fn snapshot(&self, client: &str) -> Result<Value, ControlError> {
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
                        .filter(|name| *name == "codex" && self.codex.is_some())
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
                    if !self.has_scope(db, client, &project, "task_control") {
                        continue;
                    }
                    let shared: bool = owner == client
                        || db
                            .query_row(
                                "SELECT 1 FROM managed_shares WHERE task=?1 AND client=?2",
                                params![id, client],
                                |_| Ok(true),
                            )
                            .optional()?
                            .unwrap_or(false);
                    if !shared {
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
                if let Some(c) = &self.codex {
                    providers_json.insert("codex".into(), c.capabilities_json());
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
                let Some((id, session, _owner, project, workspace, provider, model, prompt, title, priority, state, result, error, created, started, ended, generation)) = row else {
                    return Ok(None);
                };
                if !self.has_scope(db, client, &project, "task_control") {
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

    pub fn receipt(&self, client: &str, op_id: &str) -> Result<Value, ControlError> {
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
                Ok(row)
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?
            .ok_or_else(|| ControlError::new(404, "receipt unavailable"))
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
        let Some(proj) = self.projects.get(workspace) else {
            return Err(ControlError::new(404, "workspace unavailable"));
        };
        let allowed = self
            .store
            .with_conn(|db| {
                let ok_ctrl = self.has_scope(db, client, workspace, "task_control");
                let ok_diff = !want_diff || self.has_scope(db, client, workspace, "session_content");
                Ok(ok_ctrl && ok_diff)
            })
            .map_err(|e| ControlError::new(500, e.to_string()))?;
        if !allowed {
            return Err(ControlError::new(403, "workspace not authorized"));
        }
        git::inspect_workspace(
            &proj.root,
            &self.store.host_id,
            self.public_labels,
            want_diff,
            proj.allow_diff,
            &proj.diff_paths,
        )
        .map_err(|e| ControlError::new(400, e.to_string()))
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
                    .ok_or_else(|| ControlError::new(400, "missing project"))?;
                let prompt = body
                    .get("prompt")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::new(400, "missing prompt"))?;
                let provider = body
                    .get("provider")
                    .and_then(|v| v.as_str())
                    .unwrap_or("codex");
                let workspace = body
                    .get("workspace")
                    .and_then(|v| v.as_str())
                    .unwrap_or(project);
                let model = body.get("model").and_then(|v| v.as_str()).map(str::to_string);
                let Some(proj) = self.projects.get(project) else {
                    return Err(ControlError::new(404, "unknown project"));
                };
                if provider != "codex" || self.codex.is_none() {
                    return Err(ControlError::new(400, "provider unavailable"));
                }

                let task_id = Uuid::now_v7().to_string();
                let session_id = Uuid::now_v7().to_string();
                let title: String = prompt.chars().take(64).collect();
                let root_str = proj.root.to_string_lossy().into_owned();

                self.store
                    .with_conn(|db| {
                        if !self.has_scope(db, client, project, "task_control") {
                            bail!("forbidden");
                        }
                        let tx = db.transaction()?;
                        tx.execute(
                            "INSERT INTO managed_sessions(id,owner,project,workspace,provider,created) VALUES (?1,?2,?3,?4,?5,?6)",
                            params![session_id, client, project, workspace, provider, now],
                        )?;
                        tx.execute(
                            "INSERT INTO managed_jobs(id,session,owner,project,workspace,path,provider,model,prompt,title,priority,state,created,creation_operation)
                             VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,0,'queued',?11,?12)",
                            params![task_id, session_id, client, project, workspace, root_str, provider, model, prompt, title, now, op_id],
                        )?;
                        tx.execute(
                            "INSERT OR REPLACE INTO managed_receipts(owner,id,action,project,target,binding,state,updated)
                             VALUES (?1,?2,'create',?3,?4,'create','received',?5)",
                            params![client, op_id, project, task_id, now],
                        )?;
                        tx.commit()?;
                        Ok(())
                    })
                    .map_err(|e| ControlError::new(403, e.to_string()))?;

                let _ = self.store.publish_host_status(
                    json!({"type": "host.status", "controlChanged": true}),
                    Some(client),
                );

                // Spawn execution in background
                let engine = self.clone();
                let tid = task_id.clone();
                tokio::spawn(async move {
                    engine.execute_job(&tid).await;
                });

                Ok(json!({
                    "operationId": op_id,
                    "action": "create",
                    "target": task_id,
                    "state": "received",
                    "updatedAt": now,
                }))
            }
            "decide" | "answer" => {
                let req_id = body
                    .get("requestId")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::new(400, "missing requestId"))?;
                let decision = body.get("decision").cloned().unwrap_or(json!("decline"));
                let mut map = self.pending_requests.lock().await;
                if let Some(pending) = map.remove(req_id) {
                    let _ = pending.tx.send(decision);
                    let _ = self.store.with_conn(|db| {
                        db.execute("UPDATE managed_requests SET state='resolved' WHERE id=?1", params![req_id])?;
                        db.execute(
                            "INSERT OR REPLACE INTO managed_receipts(owner,id,action,target,binding,state,updated)
                             VALUES (?1,?2,?3,?4,'decide','accepted',?5)",
                            params![client, op_id, action, req_id, now],
                        )?;
                        Ok(())
                    });
                    Ok(json!({
                        "operationId": op_id,
                        "action": action,
                        "target": req_id,
                        "state": "accepted",
                        "updatedAt": now,
                    }))
                } else {
                    Err(ControlError::new(409, "request_expired"))
                }
            }
            "interrupt" | "cancel" => {
                let task_id = body
                    .get("taskId")
                    .and_then(|v| v.as_str())
                    .ok_or_else(|| ControlError::new(400, "missing taskId"))?;
                if let Some(peer) = self.active_peers.lock().await.remove(task_id) {
                    peer.close().await;
                }
                let _ = self.store.with_conn(|db| {
                    db.execute(
                        "UPDATE managed_jobs SET state='cancelled', ended=?1 WHERE id=?2 AND ended IS NULL",
                        params![now, task_id],
                    )?;
                    db.execute(
                        "INSERT OR REPLACE INTO managed_receipts(owner,id,action,target,binding,state,updated)
                         VALUES (?1,?2,?3,?4,'cancel','observed',?5)",
                        params![client, op_id, action, task_id, now],
                    )?;
                    Ok(())
                });
                Ok(json!({
                    "operationId": op_id,
                    "action": action,
                    "target": task_id,
                    "state": "observed",
                    "updatedAt": now,
                }))
            }
            _ => Err(ControlError::new(400, format!("unsupported action: {action}"))),
        }
    }

    async fn execute_job(&self, task_id: &str) {
        let Some(codex) = &self.codex else { return };
        let job_info = self.store.with_conn(|db| {
            db.query_row(
                "SELECT path, prompt, model, project FROM managed_jobs WHERE id=?1",
                params![task_id],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                        r.get::<_, String>(3)?,
                    ))
                },
            )
            .optional()
            .map_err(Into::into)
        });
        let Ok(Some((path_str, prompt, model, project))) = job_info else { return };

        let now = clock();
        let _ = self.store.with_conn(|db| {
            db.execute(
                "UPDATE managed_jobs SET state='running', started=?1 WHERE id=?2",
                params![now, task_id],
            )?;
            Ok(())
        });

        let cwd = PathBuf::from(&path_str);
        let Ok(peer) = codex.open_peer(&cwd).await else {
            let _ = self.store.with_conn(|db| {
                db.execute(
                    "UPDATE managed_jobs SET state='failed', error='failed_to_start_codex', ended=?1 WHERE id=?2",
                    params![clock(), task_id],
                )?;
                Ok(())
            });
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
                    let (tx, decision_rx) = oneshot::channel();
                    self.pending_requests
                        .lock()
                        .await
                        .insert(req_id.clone(), PendingDecision { tx });
                    let _ = self.store.with_conn(|db| {
                        db.execute(
                            "INSERT INTO managed_requests(id,task,generation,category,context,binding,state,expires)
                             VALUES (?1,?2,1,'permission',?3,'perm','pending',?4)",
                            params![req_id, task_id, msg.get("params").unwrap_or(&json!({})).to_string(), expires],
                        )?;
                        Ok(())
                    });
                    let _ = self.store.publish_host_status(
                        json!({"type": "host.status", "controlChanged": true, "project": project}),
                        None,
                    );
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
    }
}
