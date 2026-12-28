use anyhow::Result;
use axum::extract::ws::{CloseFrame, Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;
use tokio::net::TcpListener;
use tokio::sync::Notify;
use tokio_rustls::TlsAcceptor;

use crate::adapters::scan_all;
use crate::config::BridgeConfig;
use crate::git_projects::query_git_project;
use crate::managed::{ControlError, ManagedEngine};
use crate::protocol::{VERSION, clock, is_valid_identifier};
use crate::store::Store;
use crate::tls::build_rustls_config;

#[derive(Clone, Copy, Debug)]
pub struct PeerAddr(pub SocketAddr);

#[derive(Clone)]
pub struct AppState {
    pub store: Store,
    pub host_label: Option<String>,
    pub git_projects: Arc<BTreeMap<String, PathBuf>>,
    pub managed: Option<ManagedEngine>,
    pub notify: Arc<Notify>,
}

fn extract_bearer(headers: &HeaderMap) -> &str {
    headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .unwrap_or("")
}

fn check_origin(headers: &HeaderMap) -> Result<(), StatusCode> {
    if headers.contains_key("origin") {
        return Err(StatusCode::FORBIDDEN);
    }
    Ok(())
}

fn check_origin_control(headers: &HeaderMap) -> Result<(), ControlError> {
    if headers.contains_key("origin") {
        return Err(ControlError::new(403, "origin_rejected"));
    }
    Ok(())
}

impl IntoResponse for ControlError {
    fn into_response(self) -> Response {
        let status = StatusCode::from_u16(self.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
        let mut body = json!({ "detail": self.reason });
        if let Some(op) = self.not_admitted {
            if let Some(obj) = body.as_object_mut() {
                obj.insert("operationId".into(), json!(op));
                obj.insert("admission".into(), json!("notAccepted"));
            }
        }
        (status, Json(body)).into_response()
    }
}

pub fn build_router(state: AppState) -> Router {
    let mut app = Router::new()
        .route("/v1/health", get(health))
        .route("/v1/capabilities", get(capabilities))
        .route("/v1/pair", post(pair))
        .route("/v1/snapshot", get(snapshot))
        .route("/v1/events", get(ws_events).post(post_event))
        .route("/v1/tasks", get(list_tasks))
        .route("/v1/tasks/{task_id}", get(get_task))
        .route("/v1/statistics", get(get_statistics))
        .route("/v1/alerts", get(list_alerts))
        .route("/v1/alerts/{alert_id}/ack", post(ack_alert))
        .route("/v1/projects/{project_id}/git", get(project_git));

    if state.managed.is_some() {
        app = app
            .route("/v1/control", get(control_snapshot))
            .route("/v1/control/tasks", get(control_tasks_page))
            .route("/v1/control/tasks/{task_id}", get(control_task_detail))
            .route("/v1/control/observations/{obs_id}", get(control_observation))
            .route("/v1/control/audit", get(control_audit))
            .route("/v1/control/receipts", get(control_receipts))
            .route("/v1/control/receipts/{op_id}", get(control_receipt))
            .route("/v1/control/commands", post(control_command))
            .route("/v1/control/workspaces/{workspace}", get(control_workspace));
    }

    app.with_state(state)
}

async fn health(State(st): State<AppState>) -> impl IntoResponse {
    let healthy = st
        .store
        .with_conn(|db| {
            let v: i64 = db.query_row("SELECT 1", [], |r| r.get(0))?;
            Ok(v == 1)
        })
        .unwrap_or(false);
    Json(json!({
        "version": VERSION,
        "hostId": st.store.host_id,
        "healthy": healthy,
    }))
}

async fn capabilities(State(st): State<AppState>, headers: HeaderMap) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let snap = st
        .store
        .snapshot(&client.id)
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    Ok(Json(json!({
        "version": VERSION,
        "supportedVersions": [VERSION],
        "hostId": st.store.host_id,
        "hostLabel": st.host_label,
        "providers": snap["providers"],
        "features": {
            "history": true,
            "alerts": true,
            "fixedInitialBoundary": true,
            "activityProjection": true,
            "projectGit": !st.git_projects.is_empty(),
            "managedControl": st.managed.is_some(),
        },
        "controls": {
            "submit": false,
            "cancel": false,
            "continue": false,
            "remoteApproval": false,
        }
    })))
}

#[derive(Deserialize)]
struct PairRequest {
    code: String,
    label: String,
}

async fn pair(
    State(st): State<AppState>,
    headers: HeaderMap,
    Json(req): Json<PairRequest>,
) -> Result<Json<Value>, (StatusCode, Json<Value>)> {
    if headers.contains_key("origin") {
        return Err((StatusCode::FORBIDDEN, Json(json!({"detail": "request rejected"}))));
    }
    if !is_valid_identifier(&req.label) {
        return Err((StatusCode::BAD_REQUEST, Json(json!({"detail": "invalid device label"}))));
    }
    match st.store.pair(&req.code, &req.label) {
        Ok(Some(res)) => Ok(Json(res)),
        Ok(None) => Err((StatusCode::UNAUTHORIZED, Json(json!({"detail": "invalid or expired code"})))),
        Err(_) => Err((StatusCode::SERVICE_UNAVAILABLE, Json(json!({"detail": "storage error"})))),
    }
}

async fn snapshot(State(st): State<AppState>, headers: HeaderMap) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let mut snap = st
        .store
        .snapshot(&client.id)
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    if let Some(obj) = snap.as_object_mut() {
        obj.insert("hostLabel".into(), json!(st.host_label));
    }
    Ok(Json(snap))
}

#[derive(Deserialize)]
struct WsQuery {
    epoch: Option<String>,
    cursor: Option<i64>,
}

async fn ws_events(
    ws: WebSocketUpgrade,
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<WsQuery>,
) -> Result<Response, StatusCode> {
    check_origin(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    Ok(ws
        .max_message_size(1024)
        .on_upgrade(move |socket| handle_ws(socket, st, client.id, q.epoch, q.cursor.unwrap_or(0))))
}

async fn handle_ws(
    mut socket: WebSocket,
    st: AppState,
    client_id: String,
    req_epoch: Option<String>,
    mut cursor: i64,
) {
    let Ok((epoch, min_seq, boundary_seq)) = st.store.stream_boundary() else {
        return;
    };

    if let Some(re) = &req_epoch {
        if re != &epoch || (cursor > 0 && min_seq > 0 && cursor + 1 < min_seq) {
            let _ = socket
                .send(Message::Text(
                    json!({
                        "version": VERSION,
                        "hostId": st.store.host_id,
                        "epoch": epoch,
                        "type": "reset",
                        "referenceTime": clock(),
                    })
                    .to_string()
                    .into(),
                ))
                .await;
            let _ = socket
                .send(Message::Close(Some(CloseFrame {
                    code: 4409,
                    reason: "reset".into(),
                })))
                .await;
            return;
        }
    }

    // 1. Replay up to fixed initial boundary
    while cursor < boundary_seq {
        let Ok(frames) = st.store.read_stream_frames(cursor, Some(boundary_seq), &client_id) else {
            return;
        };
        if frames.is_empty() {
            break;
        }
        for (seq, mut frame) in frames {
            if let Some(obj) = frame.as_object_mut() {
                obj.insert("delivery".into(), json!("replay"));
            }
            if socket.send(Message::Text(frame.to_string().into())).await.is_err() {
                return;
            }
            cursor = seq;
        }
    }

    // 2. Send initial ready frame
    let ready = json!({
        "version": VERSION,
        "hostId": st.store.host_id,
        "epoch": epoch,
        "cursor": cursor,
        "type": "ready",
        "initial": true,
        "referenceTime": clock(),
    });
    if socket.send(Message::Text(ready.to_string().into())).await.is_err() {
        return;
    }

    // 3. Live loop (register notified BEFORE draining stream to prevent TOCTOU missed wakes)
    let mut heartbeat = tokio::time::interval(std::time::Duration::from_secs(15));
    heartbeat.tick().await;
    loop {
        // Register wake interest before checking DB so concurrent writes cannot slip through.
        let notified = st.notify.notified();
        tokio::pin!(notified);

        let still_valid = st
            .store
            .with_conn(|db| {
                let ok = db
                    .query_row(
                        "SELECT 1 FROM clients WHERE id=?1",
                        rusqlite::params![client_id],
                        |_| Ok(true),
                    )
                    .ok()
                    .unwrap_or(false);
                Ok(ok)
            })
            .unwrap_or(false);
        if !still_valid {
            let _ = socket
                .send(Message::Close(Some(CloseFrame {
                    code: 4401,
                    reason: "revoked".into(),
                })))
                .await;
            return;
        }

        if let Ok(frames) = st.store.read_stream_frames(cursor, None, &client_id) {
            if !frames.is_empty() {
                for (seq, mut frame) in frames {
                    if let Some(obj) = frame.as_object_mut() {
                        obj.insert("delivery".into(), json!("live"));
                    }
                    if socket.send(Message::Text(frame.to_string().into())).await.is_err() {
                        return;
                    }
                    cursor = seq;
                }
                continue;
            }
        }

        tokio::select! {
            _ = &mut notified => {}
            _ = heartbeat.tick() => {
                let hb = json!({
                    "version": VERSION,
                    "hostId": st.store.host_id,
                    "epoch": epoch,
                    "cursor": cursor,
                    "type": "ready",
                    "initial": false,
                    "referenceTime": clock(),
                });
                if socket.send(Message::Text(hb.to_string().into())).await.is_err() {
                    return;
                }
            }
            msg = socket.recv() => {
                match msg {
                    Some(Ok(Message::Close(_))) | None => return,
                    Some(Ok(Message::Ping(p))) => {
                        if socket.send(Message::Pong(p)).await.is_err() { return; }
                    }
                    _ => {}
                }
            }
        }
    }
}

async fn post_event(
    State(st): State<AppState>,
    peer: Option<Extension<PeerAddr>>,
    headers: HeaderMap,
    Json(payload): Json<Value>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    // Local publisher endpoint must only accept loopback connections.
    if let Some(Extension(PeerAddr(addr))) = peer {
        if !addr.ip().is_loopback() {
            return Err(StatusCode::FORBIDDEN);
        }
    } else {
        return Err(StatusCode::FORBIDDEN);
    }
    let pub_id = st
        .store
        .auth_publisher(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let provider = if pub_id == "claude-hook" { "claude" } else { "custom" };
    let applied = st
        .store
        .ingest_raw(&payload, provider, &pub_id, "live", "reported")
        .map_err(|_| StatusCode::BAD_REQUEST)?;
    if applied {
        st.notify.notify_waiters();
    }
    Ok(Json(json!({ "applied": applied })))
}

#[derive(Deserialize)]
struct TasksQuery {
    provider: Option<String>,
    project: Option<String>,
    state: Option<String>,
    start: Option<i64>,
    end: Option<i64>,
    before: Option<String>,
    limit: Option<usize>,
}

async fn list_tasks(
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<TasksQuery>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    st.store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let page = st
        .store
        .tasks_page(
            q.provider.as_deref(),
            q.project.as_deref(),
            q.state.as_deref(),
            q.start,
            q.end,
            q.before.as_deref(),
            q.limit.unwrap_or(20),
        )
        .map_err(|_| StatusCode::BAD_REQUEST)?;
    Ok(Json(page))
}

async fn get_task(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(task_id): AxumPath<String>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    st.store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let task = st
        .store
        .task_by_id(&task_id)
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::NOT_FOUND)?;
    Ok(Json(task))
}

#[derive(Deserialize)]
struct StatsQuery {
    period: Option<String>,
    zone: Option<String>,
    start: Option<i64>,
    end: Option<i64>,
}

async fn get_statistics(
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<StatsQuery>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    st.store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let stats = st
        .store
        .statistics(
            q.period.as_deref().unwrap_or("today"),
            q.zone.as_deref(),
            q.start,
            q.end,
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    Ok(Json(stats))
}

#[derive(Deserialize)]
struct AlertsQuery {
    limit: Option<usize>,
}

async fn list_alerts(
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<AlertsQuery>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    let page = st
        .store
        .alerts_page(&client.id, q.limit.unwrap_or(50))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    Ok(Json(page))
}

async fn ack_alert(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(alert_id): AxumPath<String>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    if !client.ack {
        return Err(StatusCode::FORBIDDEN);
    }
    let ok = st
        .store
        .ack_alert(&client.id, &alert_id)
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    if !ok {
        return Err(StatusCode::NOT_FOUND);
    }
    st.notify.notify_waiters();
    Ok(Json(json!({ "acknowledged": true })))
}

async fn project_git(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(project_id): AxumPath<String>,
) -> Result<Json<Value>, StatusCode> {
    check_origin(&headers)?;
    st.store
        .auth(extract_bearer(&headers))
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        .ok_or(StatusCode::UNAUTHORIZED)?;
    match query_git_project(&st.git_projects, &project_id, &st.store.host_id, st.store.public_labels) {
        Ok(Some(v)) => Ok(Json(v)),
        Ok(None) => Err(StatusCode::NOT_FOUND),
        Err(_) => Err(StatusCode::SERVICE_UNAVAILABLE),
    }
}

// --- Managed Control endpoints ---

async fn control_snapshot(State(st): State<AppState>, headers: HeaderMap) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.snapshot(&client.id).await?))
}

#[derive(Deserialize)]
struct ControlTasksQuery {
    group: Option<String>,
    project: Option<String>,
    provider: Option<String>,
    state: Option<String>,
    before: Option<String>,
    limit: Option<usize>,
}

async fn control_tasks_page(
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<ControlTasksQuery>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.tasks_page(
        &client.id,
        q.group.as_deref(),
        q.project.as_deref(),
        q.provider.as_deref(),
        q.state.as_deref(),
        q.before.as_deref(),
        q.limit.unwrap_or(20),
    )?))
}

async fn control_task_detail(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(task_id): AxumPath<String>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.task_detail(&client.id, &task_id)?))
}

async fn control_observation(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(obs_id): AxumPath<String>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.task_by_observation(&client.id, &obs_id)?))
}

#[derive(Deserialize)]
struct AuditQuery {
    limit: Option<usize>,
}

async fn control_audit(
    State(st): State<AppState>,
    headers: HeaderMap,
    Query(q): Query<AuditQuery>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.audit_page(&client.id, q.limit.unwrap_or(50))?))
}

async fn control_receipts(State(st): State<AppState>, headers: HeaderMap) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.receipts_page(&client.id, 64)?))
}

async fn control_receipt(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(op_id): AxumPath<String>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.receipt(&client.id, &op_id)?))
}

async fn control_command(
    State(st): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    let res = engine.handle_command(&client.id, body).await?;
    st.notify.notify_waiters();
    Ok(Json(res))
}

#[derive(Deserialize)]
struct WorkspaceQuery {
    diff: Option<bool>,
}

async fn control_workspace(
    State(st): State<AppState>,
    headers: HeaderMap,
    AxumPath(workspace): AxumPath<String>,
    Query(q): Query<WorkspaceQuery>,
) -> Result<Json<Value>, ControlError> {
    check_origin_control(&headers)?;
    let client = st
        .store
        .auth(extract_bearer(&headers))
        .map_err(|_| ControlError::new(503, "storage"))?
        .ok_or_else(|| ControlError::new(401, "unauthorized"))?;
    let engine = st.managed.as_ref().ok_or_else(|| ControlError::new(404, "disabled"))?;
    Ok(Json(engine.inspect_workspace_for_client(
        &client.id,
        &workspace,
        q.diff.unwrap_or(false),
    )?))
}

pub async fn run_https_server(
    home: PathBuf,
    cfg: BridgeConfig,
    mut store: Store,
    mut shutdown_rx: tokio::sync::watch::Receiver<bool>,
) -> Result<()> {
    store.public_labels = cfg.public_labels || cfg.demo;
    store.public_queue_count = cfg.public_queue_count;
    store.restart()?;
    let _ = store.set_provider_status(
        "custom",
        "AVAILABLE",
        &["state", "tools", "plan", "tokens", "waitInput", "permissionObservation"],
    );

    let tls_cfg = build_rustls_config(&home, &cfg)?;
    let acceptor = TlsAcceptor::from(tls_cfg);
    let git_projects = Arc::new(cfg.effective_git_projects());
    let notify = Arc::new(Notify::new());
    let managed = ManagedEngine::from_config_with_notify(store.clone(), &cfg, notify.clone())?;

    // Discover Codex models asynchronously in background so listener startup is never blocked
    if let Some(ref eng) = managed {
        let eng_c = eng.clone();
        let probe_cwd = eng
            .projects
            .values()
            .next()
            .map(|p| p.root.clone())
            .unwrap_or_else(|| home.clone());
        tokio::spawn(async move {
            eng_c.discover_codex_models(probe_cwd).await;
        });
    }

    let host_label = if store.public_labels {
        Some(cfg.host_label.clone().unwrap_or_else(|| "DormPanel Agent".to_string()))
    } else {
        None
    };

    let state = AppState {
        store: store.clone(),
        host_label,
        git_projects,
        managed,
        notify: notify.clone(),
    };
    let router = build_router(state);

    // Background log scanner & maintenance task
    let scan_adapters = cfg.adapters.clone();
    let scan_store = store.clone();
    let scan_notify = notify.clone();
    let scan_interval = cfg.scan_seconds.max(1);
    let retain_days = cfg.days;
    let mut scan_shutdown = shutdown_rx.clone();
    let scanner = tokio::spawn(async move {
        let mut tick = 0u64;
        loop {
            let adapters_c = scan_adapters.clone();
            let store_c = scan_store.clone();
            let changed = tokio::task::spawn_blocking(move || scan_all(&adapters_c, &store_c))
                .await
                .ok()
                .and_then(|r| r.ok())
                .unwrap_or(false);
            if changed {
                scan_notify.notify_waiters();
            }
            if tick % 20 == 0 {
                let s = scan_store.clone();
                let _ = tokio::task::spawn_blocking(move || s.prune(retain_days)).await;
            } else if tick % 4 == 0 {
                let s = scan_store.clone();
                if tokio::task::spawn_blocking(move || s.sweep_activity())
                    .await
                    .ok()
                    .and_then(|r| r.ok())
                    .unwrap_or(false)
                {
                    scan_notify.notify_waiters();
                }
            }
            tick += 1;
            tokio::select! {
                _ = tokio::time::sleep(std::time::Duration::from_secs(scan_interval)) => {}
                _ = scan_shutdown.changed() => { if *scan_shutdown.borrow() { break; } }
            }
        }
    });

    let mut addrs: Vec<SocketAddr> = vec![SocketAddr::from(([127, 0, 0, 1], cfg.port))];
    if let Some(lan) = &cfg.lan {
        if let Ok(ip) = lan.parse::<std::net::IpAddr>() {
            let sa = SocketAddr::new(ip, cfg.port);
            if !addrs.contains(&sa) {
                addrs.push(sa);
            }
        }
    }

    let mut listeners = Vec::new();
    for addr in addrs {
        listeners.push(TcpListener::bind(addr).await?);
    }

    let conn_limit = Arc::new(tokio::sync::Semaphore::new(64));
    let mut handles = Vec::new();
    for listener in listeners {
        let app = router.clone();
        let acc = acceptor.clone();
        let limit = conn_limit.clone();
        let mut sd = shutdown_rx.clone();
        handles.push(tokio::spawn(async move {
            loop {
                tokio::select! {
                    res = listener.accept() => {
                        let Ok((stream, peer)) = res else { continue };
                        let Ok(permit) = limit.clone().try_acquire_owned() else {
                            drop(stream);
                            continue;
                        };
                        let acc_c = acc.clone();
                        let app_c = app.clone().layer(Extension(PeerAddr(peer)));
                        tokio::spawn(async move {
                            let _permit = permit;
                            let Ok(tls_stream) = acc_c.accept(stream).await else { return };
                            let io = hyper_util::rt::TokioIo::new(tls_stream);
                            let service = hyper_util::service::TowerToHyperService::new(app_c);
                            let _ = hyper::server::conn::http1::Builder::new()
                                .serve_connection(io, service)
                                .with_upgrades()
                                .await;
                        });
                    }
                    _ = sd.changed() => {
                        if *sd.borrow() { break; }
                    }
                }
            }
        }));
    }

    let _ = shutdown_rx.wait_for(|v| *v).await;
    scanner.abort();
    for h in handles {
        h.abort();
    }
    Ok(())
}
