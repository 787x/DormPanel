use dormpanel_bridge::config::{BridgeConfig, ManagedConfig, ManagedProjectConfig, discover_git_repos};
use dormpanel_bridge::desktop::autostart::autostart_command;
use dormpanel_bridge::managed::{ManagedEngine, SCOPES, set_grants};
use dormpanel_bridge::store::Store;
use dormpanel_bridge::tls::{cert_fingerprint, generate_tls};
use serde_json::json;
use tempfile::tempdir;

#[test]
fn pairing_snapshot_ingest_and_tls_fingerprint() {
    let dir = tempdir().unwrap();
    let home = dir.path();

    let mut cfg = BridgeConfig::default();
    cfg.lan = Some("192.168.1.220".into());
    let sha = generate_tls(home, cfg.lan.as_deref()).unwrap();
    cfg.save(home).unwrap();
    assert_eq!(sha.len(), 64);
    assert_eq!(cert_fingerprint(home, &cfg).unwrap(), sha);

    let store = Store::open(&home.join("agent.sqlite"), 128).unwrap();
    let code = store.create_pair_code(true).unwrap();
    let paired = store.pair(&code, "DormPanel-X08E").unwrap().expect("pair should succeed");
    let token = paired["token"].as_str().unwrap();
    let client_id = paired["clientId"].as_str().unwrap();

    // Code is single-use
    assert!(store.pair(&code, "DormPanel-X08E").unwrap().is_none());

    let authed = store.auth(token).unwrap().expect("token should auth");
    assert_eq!(authed.id, client_id);
    assert!(authed.ack);

    let applied = store
        .ingest_raw(
            &json!({
                "version": 1,
                "id": "ev-1",
                "type": "task.started",
                "sessionId": "s1",
                "turnId": "t1",
                "time": 1796083200000i64,
                "order": 1,
                "data": {}
            }),
            "custom",
            "test",
            "live",
            "reported",
        )
        .unwrap();
    assert!(applied);

    let snap = store.snapshot(client_id).unwrap();
    assert_eq!(snap["tasks"].as_array().unwrap().len(), 1);
    assert_eq!(snap["hostId"], store.host_id);
}

#[tokio::test]
async fn strict_vs_relaxed_managed_switches_and_auto_discover() {
    let dir = tempdir().unwrap();
    let home = dir.path().join("home");
    let projects_root = dir.path().join("projects");
    let repo_a = projects_root.join("alpha-repo");
    std::fs::create_dir_all(repo_a.join(".git")).unwrap();
    std::fs::create_dir_all(&home).unwrap();

    let discovered = discover_git_repos(&[projects_root.to_string_lossy().into_owned()]);
    assert_eq!(discovered.len(), 1);
    assert_eq!(discovered[0].0, "alpha-repo");

    let store = Store::open(&home.join("agent.sqlite"), 128).unwrap();
    let code = store.create_pair_code(true).unwrap();
    let paired = store.pair(&code, "X08E").unwrap().unwrap();
    let client_id = paired["clientId"].as_str().unwrap();

    // 1. Strict mode: allowDiff=true without diffPaths should error; no autoGrantAll
    let mut strict_cfg = BridgeConfig::default();
    strict_cfg.relaxed_mode = false;
    let mut m = ManagedConfig::default();
    m.enabled = true;
    m.projects.insert(
        "alpha-repo".into(),
        ManagedProjectConfig {
            root: repo_a.to_string_lossy().into_owned(),
            allow_diff: Some(true),
            diff_paths: vec![],
            ..Default::default()
        },
    );
    strict_cfg.managed = Some(m);
    assert!(ManagedEngine::from_config(store.clone(), &strict_cfg).is_err());

    // Strict mode with allowDiff=false: client has 0 projects until explicit control-grant
    strict_cfg.managed.as_mut().unwrap().projects.get_mut("alpha-repo").unwrap().allow_diff = Some(false);
    let strict_engine = ManagedEngine::from_config(store.clone(), &strict_cfg).unwrap().unwrap();
    let strict_snap = strict_engine.snapshot(client_id).await.unwrap();
    assert_eq!(strict_snap["projects"].as_array().unwrap().len(), 0);

    // Explicit grant works in strict mode
    set_grants(&store, client_id, "alpha-repo", &["task_control".into()]).unwrap();
    let strict_snap2 = strict_engine.snapshot(client_id).await.unwrap();
    assert_eq!(strict_snap2["projects"].as_array().unwrap().len(), 1);

    // 2. Relaxed mode: autoDiscoverRoots + autoGrantAll + allowFullDiff + defaultUseExisting
    let mut relaxed_cfg = BridgeConfig::default();
    relaxed_cfg.relaxed_mode = true;
    relaxed_cfg.auto_discover_roots = vec![projects_root.to_string_lossy().into_owned()];
    let mut rm = ManagedConfig::default();
    rm.enabled = true;
    relaxed_cfg.managed = Some(rm);

    let relaxed_engine = ManagedEngine::from_config(store.clone(), &relaxed_cfg).unwrap().unwrap();
    let snap = relaxed_engine.snapshot(client_id).await.unwrap();
    let projs = snap["projects"].as_array().unwrap();
    assert_eq!(projs.len(), 1);
    assert_eq!(projs[0]["id"], "alpha-repo");
    assert_eq!(projs[0]["diff"], true);
    assert_eq!(projs[0]["scopes"].as_array().unwrap().len(), SCOPES.len());
    assert!(projs[0]["workspaces"].as_array().unwrap().contains(&json!("alpha-repo")));

    // Autostart command includes --start-hidden
    let cmd = autostart_command(&home).unwrap();
    assert!(cmd.contains("desktop --start-hidden"));
}
