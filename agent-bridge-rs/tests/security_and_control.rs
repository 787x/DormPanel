use axum::body::Body;
use axum::extract::Extension;
use axum::http::{Request, StatusCode};
use dormpanel_bridge::config::{BridgeConfig, ManagedConfig, ManagedProjectConfig};
use dormpanel_bridge::git_projects::inspect_repo;
use dormpanel_bridge::hooks::parse_claude_hook_event;
use dormpanel_bridge::managed::{ManagedEngine, PendingDecision, set_grants};
use dormpanel_bridge::protocol::clock;
use dormpanel_bridge::server::{AppState, PeerAddr, build_router};
use dormpanel_bridge::store::Store;
use rusqlite::params;
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::net::SocketAddr;
use std::process::Command;
use std::sync::Arc;
use tempfile::tempdir;
use tokio::sync::{Notify, oneshot};
use tower::ServiceExt;
use uuid::Uuid;

fn make_expired_uuidv7() -> String {
    // Construct a UUIDv7 with timestamp 10 days in the past (well outside 3-day window)
    let ms = (clock() - 10 * 86_400_000).max(1) as u64;
    let mut bytes = [0u8; 16];
    bytes[0] = ((ms >> 40) & 0xff) as u8;
    bytes[1] = ((ms >> 32) & 0xff) as u8;
    bytes[2] = ((ms >> 24) & 0xff) as u8;
    bytes[3] = ((ms >> 16) & 0xff) as u8;
    bytes[4] = ((ms >> 8) & 0xff) as u8;
    bytes[5] = (ms & 0xff) as u8;
    bytes[6] = 0x70; // version 7
    bytes[8] = 0x80; // variant RFC4122
    bytes[15] = 0x42;
    Uuid::from_bytes(bytes).to_string()
}

#[tokio::test]
async fn managed_authorization_blocks_unauthorized_devices() {
    let dir = tempdir().unwrap();
    let repo = dir.path().join("demo-repo");
    std::fs::create_dir_all(repo.join(".git")).unwrap();

    let store = Store::open(&dir.path().join("agent.sqlite"), 128).unwrap();
    let code_a = store.create_pair_code(true).unwrap();
    let dev_a = store.pair(&code_a, "Owner-X08E").unwrap().unwrap();
    let client_a = dev_a["clientId"].as_str().unwrap().to_string();

    let code_b = store.create_pair_code(false).unwrap();
    let dev_b = store.pair(&code_b, "Observer-Only").unwrap().unwrap();
    let client_b = dev_b["clientId"].as_str().unwrap().to_string();

    let mut cfg = BridgeConfig::default();
    cfg.relaxed_mode = false;
    let mut m = ManagedConfig::default();
    m.enabled = true;
    m.projects.insert(
        "demo-repo".into(),
        ManagedProjectConfig {
            root: repo.to_string_lossy().into_owned(),
            use_existing: Some(true),
            allow_diff: Some(false),
            ..Default::default()
        },
    );
    cfg.managed = Some(m);

    let engine = ManagedEngine::from_config(store.clone(), &cfg)
        .unwrap()
        .unwrap();
    set_grants(
        &store,
        &client_a,
        "demo-repo",
        &["task_control".into(), "approval".into(), "session_content".into()],
    )
    .unwrap();

    // Seed a job owned by client_a and a pending approval request
    let task_id = Uuid::now_v7().to_string();
    let req_id = Uuid::now_v7().to_string();
    let now = clock();
    store
        .with_conn(|db| {
            db.execute(
                "INSERT INTO managed_sessions(id,owner,project,workspace,provider,created) VALUES ('s1',?1,'demo-repo','demo-repo','codex',?2)",
                params![client_a, now],
            )?;
            db.execute(
                "INSERT INTO managed_jobs(id,session,owner,project,workspace,path,provider,prompt,title,priority,state,created,generation)
                 VALUES (?1,'s1',?2,'demo-repo','demo-repo',?3,'codex','hi','hi',0,'running',?4,1)",
                params![task_id, client_a, repo.to_string_lossy().as_ref(), now],
            )?;
            db.execute(
                "INSERT INTO managed_requests(id,task,generation,category,context,binding,state,expires)
                 VALUES (?1,?2,1,'permission','{}','fp-expected','pending',?3)",
                params![req_id, task_id, now + 60_000],
            )?;
            Ok(())
        })
        .unwrap();

    let (tx, mut rx) = oneshot::channel();
    engine
        .pending_requests
        .lock()
        .await
        .insert(req_id.clone(), PendingDecision { tx });

    // Unauthorized client_b cannot view task_detail
    let err = engine.task_detail(&client_b, &task_id).unwrap_err();
    assert_eq!(err.status, 404);

    // Unauthorized client_b cannot decide on client_a's approval request
    let err = engine
        .handle_command(
            &client_b,
            json!({
                "operationId": Uuid::now_v7().to_string(),
                "action": "decide",
                "taskId": task_id,
                "requestId": req_id,
                "fingerprint": "fp-expected",
                "decision": "accept"
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, 403);
    assert!(rx.try_recv().is_err(), "unauthorized decide must not resolve request");

    // Unauthorized client_b cannot cancel client_a's task
    let err = engine
        .handle_command(
            &client_b,
            json!({
                "operationId": Uuid::now_v7().to_string(),
                "action": "cancel",
                "taskId": task_id
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, 403);

    // Authorized client_a with wrong fingerprint is rejected (409)
    let err = engine
        .handle_command(
            &client_a,
            json!({
                "operationId": Uuid::now_v7().to_string(),
                "action": "decide",
                "taskId": task_id,
                "requestId": req_id,
                "fingerprint": "fp-wrong",
                "decision": "accept"
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, 409);

    // Authorized client_a with matching fingerprint succeeds and is idempotent on retry
    let op_id = Uuid::now_v7().to_string();
    let body = json!({
        "operationId": op_id,
        "action": "decide",
        "taskId": task_id,
        "requestId": req_id,
        "fingerprint": "fp-expected",
        "decision": "accept"
    });
    let res1 = engine.handle_command(&client_a, body.clone()).await.unwrap();
    assert_eq!(res1["state"], "accepted");
    assert_eq!(rx.await.unwrap(), json!("accept"));

    // Exact retry returns original receipt idempotently
    let res2 = engine.handle_command(&client_a, body).await.unwrap();
    assert_eq!(res2["operationId"], res1["operationId"]);
    assert_eq!(res2["state"], "accepted");

    // Conflicting parameters with same operationId return 409
    let err = engine
        .handle_command(
            &client_a,
            json!({
                "operationId": op_id,
                "action": "decide",
                "taskId": task_id,
                "requestId": req_id,
                "fingerprint": "fp-expected",
                "decision": "decline"
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, 409);

    // Expired UUIDv7 (>3 days old) returns 410 operation_window_closed
    let err = engine
        .handle_command(
            &client_a,
            json!({
                "operationId": make_expired_uuidv7(),
                "action": "cancel",
                "taskId": task_id
            }),
        )
        .await
        .unwrap_err();
    assert_eq!(err.status, 410);
    assert_eq!(err.reason, "operation_window_closed");
}

#[tokio::test]
async fn router_enforces_loopback_on_post_events_and_origin_on_control() {
    let dir = tempdir().unwrap();
    let repo = dir.path().join("r");
    std::fs::create_dir_all(repo.join(".git")).unwrap();

    let store = Store::open(&dir.path().join("agent.sqlite"), 128).unwrap();
    let pub_token = store.ensure_publisher("claude-hook").unwrap();
    let code = store.create_pair_code(true).unwrap();
    let paired = store.pair(&code, "X08E").unwrap().unwrap();
    let client_token = paired["token"].as_str().unwrap().to_string();

    let mut cfg = BridgeConfig::default();
    cfg.relaxed_mode = true;
    let mut m = ManagedConfig::default();
    m.enabled = true;
    m.projects.insert(
        "r".into(),
        ManagedProjectConfig {
            root: repo.to_string_lossy().into_owned(),
            ..Default::default()
        },
    );
    cfg.managed = Some(m);
    let notify = Arc::new(Notify::new());
    let engine = ManagedEngine::from_config_with_notify(store.clone(), &cfg, notify.clone())
        .unwrap()
        .unwrap();

    let state = AppState {
        store: store.clone(),
        host_label: Some("TestHost".into()),
        git_projects: Arc::new(BTreeMap::new()),
        managed: Some(engine),
        notify,
    };

    let event_body = json!({
        "version": 1,
        "id": "ev-loopback-1",
        "type": "task.started",
        "sessionId": "s1",
        "turnId": "t1",
        "time": clock(),
        "order": 1,
        "data": {}
    })
    .to_string();

    // 1. Non-loopback peer to POST /v1/events must be rejected with 403
    let app_lan = build_router(state.clone())
        .layer(Extension(PeerAddr(SocketAddr::from(([192, 168, 1, 50], 54321)))));
    let resp = app_lan
        .oneshot(
            Request::builder()
                .method("POST")
                .uri("/v1/events")
                .header("authorization", format!("Bearer {pub_token}"))
                .header("content-type", "application/json")
                .body(Body::from(event_body.clone()))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::FORBIDDEN);

    // 2. Loopback peer to POST /v1/events succeeds
    let app_lo = build_router(state.clone())
        .layer(Extension(PeerAddr(SocketAddr::from(([127, 0, 0, 1], 54321)))));
    let resp = app_lo
        .oneshot(
            Request::builder()
                .method("POST")
                .uri("/v1/events")
                .header("authorization", format!("Bearer {pub_token}"))
                .header("content-type", "application/json")
                .body(Body::from(event_body))
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::OK);

    // 3. Control endpoints must reject requests carrying Origin header
    let app_ctrl = build_router(state.clone());
    let resp = app_ctrl
        .oneshot(
            Request::builder()
                .method("GET")
                .uri("/v1/control")
                .header("authorization", format!("Bearer {client_token}"))
                .header("origin", "https://evil.example")
                .body(Body::empty())
                .unwrap(),
        )
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::FORBIDDEN);
}

#[test]
fn tasks_page_cursor_pagination_and_claude_hook_and_git_inspect() {
    let dir = tempdir().unwrap();
    let store = Store::open(&dir.path().join("agent.sqlite"), 128).unwrap();

    // Insert 3 tasks with distinct timestamps and paginate 2 + 1
    for i in 1..=3i64 {
        let ok = store
            .ingest_raw(
                &json!({
                    "version": 1,
                    "id": format!("ev-page-{i}"),
                    "type": "task.started",
                    "sessionId": format!("s{i}"),
                    "turnId": format!("t{i}"),
                    "time": 1796083200000i64 + i * 1000,
                    "order": 1,
                    "data": {}
                }),
                "custom",
                "test",
                "live",
                "reported",
            )
            .unwrap();
        assert!(ok);
    }

    let page1 = store.tasks_page(None, None, None, None, None, None, 2).unwrap();
    assert_eq!(page1["items"].as_array().unwrap().len(), 2);
    let next = page1["next"].as_str().expect("first page should have next cursor");

    let page2 = store
        .tasks_page(None, None, None, None, None, Some(next), 2)
        .unwrap();
    assert_eq!(page2["items"].as_array().unwrap().len(), 1);
    assert!(page2["next"].is_null());

    // Claude Hook parsing
    let perm_ev = parse_claude_hook_event(
        &json!({
            "hook_event_name": "PermissionRequest",
            "session_id": "sess-1",
            "prompt_id": "p-1",
            "tool_use_id": "call-1",
            "tool_name": "Bash"
        })
        .to_string(),
        true,
    )
    .expect("should parse PermissionRequest");
    assert_eq!(perm_ev["type"], "approval.requested");
    assert_eq!(perm_ev["data"]["requestId"], "call-1");
    assert_eq!(perm_ev["data"]["kind"], "PERMISSION");

    // Git isolated inspection on a real temp repo
    let repo = dir.path().join("git-test");
    std::fs::create_dir_all(&repo).unwrap();
    assert!(Command::new("git").args(["init"]).current_dir(&repo).status().unwrap().success());
    let _ = Command::new("git").args(["config", "user.email", "t@t.local"]).current_dir(&repo).status();
    let _ = Command::new("git").args(["config", "user.name", "Test"]).current_dir(&repo).status();
    std::fs::write(repo.join("a.txt"), "hello\n").unwrap();
    assert!(Command::new("git").args(["add", "a.txt"]).current_dir(&repo).status().unwrap().success());
    assert!(Command::new("git").args(["commit", "-m", "init"]).current_dir(&repo).status().unwrap().success());
    std::fs::write(repo.join("b.txt"), "untracked\n").unwrap();

    let info: Value = inspect_repo(&repo, &store.host_id, true).unwrap();
    assert_eq!(info["dirty"], true);
    assert_eq!(info["untracked"], 1);
    assert!(info["head"].as_str().is_some());
    assert!(info["branch"].as_str().is_some());
}
