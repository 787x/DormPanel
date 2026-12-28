pub mod autostart;
pub mod network;
pub mod tray;
pub mod ui;

use anyhow::Result;
use std::path::{Path, PathBuf};
use std::process::{Child, Command};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;
use tokio::sync::watch;

use crate::config::BridgeConfig;
use crate::desktop::tray::{TrayAction, TrayController};
use crate::server::run_https_server;
use crate::store::Store;
use crate::tls::{ServerLock, generate_tls};

pub struct ServerHandle {
    shutdown_tx: watch::Sender<bool>,
    thread: Option<JoinHandle<()>>,
    pub last_error: Arc<Mutex<Option<String>>>,
}

impl ServerHandle {
    pub fn start(home: PathBuf) -> Result<Self> {
        let cfg = BridgeConfig::load(&home)?;
        let store = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
        let lock = ServerLock::acquire(&home)?;
        let (tx, rx) = watch::channel(false);
        let err_slot = Arc::new(Mutex::new(None));
        let err_clone = err_slot.clone();

        let thread = std::thread::Builder::new()
            .name("bridge-server".into())
            .spawn(move || {
                let _guard = lock;
                let rt = tokio::runtime::Builder::new_multi_thread()
                    .enable_all()
                    .build();
                match rt {
                    Ok(rt) => {
                        if let Err(e) = rt.block_on(run_https_server(home, cfg, store, rx)) {
                            if let Ok(mut g) = err_clone.lock() {
                                *g = Some(e.to_string());
                            }
                        }
                    }
                    Err(e) => {
                        if let Ok(mut g) = err_clone.lock() {
                            *g = Some(e.to_string());
                        }
                    }
                }
            })?;

        Ok(Self {
            shutdown_tx: tx,
            thread: Some(thread),
            last_error: err_slot,
        })
    }

    pub fn is_running(&self) -> bool {
        self.thread
            .as_ref()
            .map(|h| !h.is_finished())
            .unwrap_or(false)
    }

    pub fn stop(&mut self) {
        let _ = self.shutdown_tx.send(true);
        if let Some(h) = self.thread.take() {
            let _ = h.join();
        }
    }
}

impl Drop for ServerHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn ensure_initialized(home: &Path, lan_ip: Option<&str>) -> Result<BridgeConfig> {
    if home.join("config.json").is_file() {
        return BridgeConfig::load(home);
    }
    std::fs::create_dir_all(home)?;
    let mut cfg = BridgeConfig::default();
    cfg.lan = lan_ip.map(|s| s.to_string());
    let _ = generate_tls(home, cfg.lan.as_deref())?;
    cfg.save(home)?;
    let _ = Store::open(&home.join("agent.sqlite"), cfg.disk_mib)?;
    Ok(cfg)
}

pub fn open_folder_in_explorer(path: &Path) {
    #[cfg(windows)]
    {
        let _ = Command::new("explorer.exe").arg(path).spawn();
    }
    #[cfg(target_os = "macos")]
    {
        let _ = Command::new("open").arg(path).spawn();
    }
    #[cfg(target_os = "linux")]
    {
        let _ = Command::new("xdg-open").arg(path).spawn();
    }
}

pub fn control_file(home: &Path) -> PathBuf {
    home.join(".bridge-control")
}

pub fn send_control_command(home: &Path, cmd: &str) {
    let _ = std::fs::create_dir_all(home);
    let _ = std::fs::write(control_file(home), cmd.as_bytes());
}

#[cfg(windows)]
fn focus_existing_ui_window() {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        FindWindowW, SW_RESTORE, SetForegroundWindow, ShowWindow,
    };
    let title: Vec<u16> = "DormPanel Agent Bridge\0".encode_utf16().collect();
    unsafe {
        let hwnd = FindWindowW(std::ptr::null(), title.as_ptr());
        if !hwnd.is_null() {
            ShowWindow(hwnd, SW_RESTORE);
            SetForegroundWindow(hwnd);
        }
    }
}

#[cfg(not(windows))]
fn focus_existing_ui_window() {}

fn spawn_ui_process(home: &Path, open_pair: bool) -> Option<Child> {
    let exe = std::env::current_exe().ok()?;
    let mut cmd = Command::new(exe);
    cmd.arg("--home").arg(home).arg("ui");
    if open_pair {
        cmd.arg("--open-pair");
    }
    cmd.spawn().ok()
}

/// Ultra-lightweight native tray daemon (~10-15 MB idle RAM; zero OpenGL/font overhead).
/// Spawns the native egui window on demand as a child process that frees all GPU/font RAM on close.
pub fn run_tray_daemon(home: PathBuf, start_hidden: bool) -> Result<()> {
    let tray = TrayController::new(autostart::is_enabled())?;
    let mut server: Option<ServerHandle> = None;
    let mut ui_child: Option<Child> = None;

    // Auto-start server if already initialized
    if home.join("config.json").is_file() {
        server = ServerHandle::start(home.clone()).ok();
    }

    if !start_hidden {
        ui_child = spawn_ui_process(&home, false);
    }

    let update_tray = |server: &Option<ServerHandle>| {
        let running = server.as_ref().map(|s| s.is_running()).unwrap_or(false);
        let addr = BridgeConfig::load(&home)
            .map(|c| c.url())
            .unwrap_or_else(|_| "未初始化".to_string());
        tray.update_status(running, &addr, autostart::is_enabled());
    };
    update_tray(&server);

    let ctrl_path = control_file(&home);
    let _ = std::fs::remove_file(&ctrl_path);

    loop {
        // Pump Windows messages so tray icon & right-click menu respond instantly
        #[cfg(windows)]
        unsafe {
            use windows_sys::Win32::UI::WindowsAndMessaging::{
                DispatchMessageW, MSG, PM_REMOVE, PeekMessageW, TranslateMessage,
            };
            let mut msg: MSG = std::mem::zeroed();
            while PeekMessageW(&mut msg, std::ptr::null_mut(), 0, 0, PM_REMOVE) != 0 {
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }

        // Clean up exited UI child
        if let Some(ref mut child) = ui_child {
            if matches!(child.try_wait(), Ok(Some(_))) {
                ui_child = None;
            }
        }

        // Handle tray actions
        while let Some(action) = tray.poll_action() {
            match action {
                TrayAction::ShowWindow => {
                    if ui_child.is_none() {
                        ui_child = spawn_ui_process(&home, false);
                    } else {
                        focus_existing_ui_window();
                    }
                }
                TrayAction::OpenPair => {
                    if let Some(mut c) = ui_child.take() {
                        let _ = c.kill();
                        let _ = c.wait();
                    }
                    ui_child = spawn_ui_process(&home, true);
                }
                TrayAction::StartServer => {
                    if server.as_ref().map(|s| !s.is_running()).unwrap_or(true) {
                        if !home.join("config.json").is_file() {
                            let lan = network::detect_lan_ips().first().map(|c| c.ip.clone());
                            let _ = ensure_initialized(&home, lan.as_deref());
                        }
                        server = ServerHandle::start(home.clone()).ok();
                    }
                    update_tray(&server);
                }
                TrayAction::StopServer => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                    update_tray(&server);
                }
                TrayAction::RestartServer => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                    server = ServerHandle::start(home.clone()).ok();
                    update_tray(&server);
                }
                TrayAction::ToggleAutoStart => {
                    let next = !autostart::is_enabled();
                    let _ = autostart::set_enabled(&home, next);
                    update_tray(&server);
                }
                TrayAction::OpenDataDir => {
                    open_folder_in_explorer(&home);
                }
                TrayAction::Quit => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                    if let Some(mut c) = ui_child.take() {
                        let _ = c.kill();
                    }
                    return Ok(());
                }
            }
        }

        // Poll control commands sent by the on-demand UI process
        if let Ok(cmd) = std::fs::read_to_string(&ctrl_path) {
            let _ = std::fs::remove_file(&ctrl_path);
            match cmd.trim() {
                "start" => {
                    if server.as_ref().map(|s| !s.is_running()).unwrap_or(true) {
                        server = ServerHandle::start(home.clone()).ok();
                    }
                }
                "stop" => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                }
                "restart" => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                    server = ServerHandle::start(home.clone()).ok();
                }
                "refresh" => {}
                "quit" => {
                    if let Some(mut s) = server.take() {
                        s.stop();
                    }
                    return Ok(());
                }
                _ => {}
            }
            update_tray(&server);
        }

        std::thread::sleep(Duration::from_millis(60));
    }
}

pub fn run_ui_window(home: PathBuf, open_pair: bool) -> Result<()> {
    ui::launch(home, open_pair)
}
