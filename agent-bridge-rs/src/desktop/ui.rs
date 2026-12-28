use anyhow::Result;
use eframe::egui;
use qrcode::QrCode;
use serde_json::json;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use crate::config::{BridgeConfig, ManagedProviderConfig, resolve_codex_executable};
use crate::desktop::autostart;
use crate::desktop::network::{LanCandidate, detect_lan_ips};
use crate::desktop::{ensure_initialized, open_folder_in_explorer, send_control_command};
use crate::hooks::{default_claude_settings, manage_claude_hooks};
use crate::managed::{SCOPES, get_grants, set_grants};
use crate::store::{ClientInfo, Store};
use crate::tls::{ServerLock, cert_fingerprint, generate_tls};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Tab {
    Overview,
    Devices,
    Settings,
    Diagnostics,
}

struct PairModal {
    json_text: String,
    url: String,
    host_id: String,
    sha256: String,
    code: String,
    qr_texture: Option<egui::TextureHandle>,
    created_at: Instant,
    copied_msg: Option<String>,
}

struct GrantModal {
    client_id: String,
    client_label: String,
    projects: Vec<String>,
    selected_project: usize,
    scopes: [bool; 4],
}

pub struct BridgeApp {
    home: PathBuf,
    tab: Tab,
    open_pair_on_start: bool,
    running_cached: bool,

    // Live data
    config: Option<BridgeConfig>,
    host_id: String,
    fingerprint: String,
    lan_candidates: Vec<LanCandidate>,
    selected_lan_idx: usize,
    autostart_enabled: bool,
    pair_ack: bool,
    clients: Vec<ClientInfo>,
    status_banner: Option<(String, bool)>, // (message, is_error)

    // Editable settings form
    edit_host_label: String,
    edit_public_labels: bool,
    edit_public_queue: bool,
    edit_discover_roots: Vec<String>,
    edit_managed_enabled: bool,
    edit_relaxed_mode: bool,
    edit_auto_grant_all: bool,
    edit_ignore_version: bool,
    edit_allow_full_diff: bool,
    edit_require_boundary: bool,
    edit_use_existing: bool,
    edit_cmd_approval: bool,
    edit_structured_input: bool,
    edit_sandbox: String,
    edit_codex_exe: String,

    // Modals & diagnostics
    pair_modal: Option<PairModal>,
    grant_modal: Option<GrantModal>,
    diag_output: String,
    last_refresh: Instant,
}

impl BridgeApp {
    fn new(home: PathBuf, open_pair: bool) -> Self {
        let lan_candidates = detect_lan_ips();
        let autostart_enabled = autostart::is_enabled();

        let mut app = Self {
            home,
            tab: Tab::Overview,
            open_pair_on_start: open_pair,
            running_cached: false,
            config: None,
            host_id: String::new(),
            fingerprint: String::new(),
            lan_candidates,
            selected_lan_idx: 0,
            autostart_enabled,
            pair_ack: true,
            clients: Vec::new(),
            status_banner: None,
            edit_host_label: String::new(),
            edit_public_labels: true,
            edit_public_queue: false,
            edit_discover_roots: Vec::new(),
            edit_managed_enabled: false,
            edit_relaxed_mode: false,
            edit_auto_grant_all: false,
            edit_ignore_version: false,
            edit_allow_full_diff: false,
            edit_require_boundary: true,
            edit_use_existing: false,
            edit_cmd_approval: false,
            edit_structured_input: false,
            edit_sandbox: "workspace-write".to_string(),
            edit_codex_exe: String::new(),
            pair_modal: None,
            grant_modal: None,
            diag_output: String::new(),
            last_refresh: Instant::now(),
        };

        app.reload_state();
        app
    }

    fn reload_state(&mut self) {
        self.autostart_enabled = autostart::is_enabled();
        self.lan_candidates = detect_lan_ips();

        if let Ok(cfg) = BridgeConfig::load(&self.home) {
            if let Some(lan) = &cfg.lan {
                if let Some(idx) = self.lan_candidates.iter().position(|c| &c.ip == lan) {
                    self.selected_lan_idx = idx;
                }
            }
            self.fingerprint = cert_fingerprint(&self.home, &cfg).unwrap_or_default();
            if let Ok(store) = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib) {
                self.host_id = store.host_id.clone();
                self.clients = store.clients().unwrap_or_default();
            }
            self.load_form_from_config(&cfg);
            self.config = Some(cfg);
        } else {
            self.config = None;
        }
        self.sync_tray();
    }

    fn load_form_from_config(&mut self, cfg: &BridgeConfig) {
        self.edit_host_label = cfg.host_label.clone().unwrap_or_default();
        self.edit_public_labels = cfg.public_labels;
        self.edit_public_queue = cfg.public_queue_count;
        self.edit_discover_roots = cfg.auto_discover_roots.clone();
        self.edit_relaxed_mode = cfg.relaxed_mode;

        let m = cfg.managed.as_ref();
        self.edit_managed_enabled = m.map(|x| x.enabled).unwrap_or(false);
        self.edit_auto_grant_all = cfg.effective_auto_grant_all();
        self.edit_ignore_version = cfg.effective_ignore_version_check();
        self.edit_allow_full_diff = cfg.effective_allow_full_diff();
        self.edit_require_boundary = cfg.effective_require_execution_boundary();
        self.edit_use_existing = cfg.effective_default_use_existing();

        let codex = m.and_then(|x| x.providers.get("codex"));
        self.edit_cmd_approval = codex
            .and_then(|c| c.command_approval)
            .unwrap_or(cfg.relaxed_mode);
        self.edit_structured_input = codex
            .and_then(|c| c.structured_input)
            .unwrap_or(cfg.relaxed_mode);
        self.edit_sandbox = codex
            .and_then(|c| c.sandbox.clone())
            .unwrap_or_else(|| "workspace-write".to_string());
        self.edit_codex_exe = codex
            .and_then(|c| c.executable.clone())
            .or_else(|| resolve_codex_executable(None).map(|p| p.to_string_lossy().into_owned()))
            .unwrap_or_default();
    }

    fn is_running(&self) -> bool {
        self.running_cached
    }

    fn current_address(&self) -> String {
        self.config
            .as_ref()
            .map(|c| c.url())
            .unwrap_or_else(|| "未初始化".to_string())
    }

    fn sync_tray(&mut self) {
        self.running_cached = ServerLock::is_locked(&self.home);
        send_control_command(&self.home, "refresh");
    }

    fn start_server(&mut self) {
        if self.config.is_none() {
            let lan = self.lan_candidates.get(self.selected_lan_idx).map(|c| c.ip.as_str());
            if let Err(e) = ensure_initialized(&self.home, lan) {
                self.status_banner = Some((format!("初始化失败：{e}"), true));
                return;
            }
            self.reload_state();
        }
        send_control_command(&self.home, "start");
        std::thread::sleep(Duration::from_millis(350));
        self.running_cached = ServerLock::is_locked(&self.home);
        self.status_banner = Some((format!("已请求启动 Bridge：{}", self.current_address()), false));
    }

    fn stop_server(&mut self) {
        send_control_command(&self.home, "stop");
        std::thread::sleep(Duration::from_millis(350));
        self.running_cached = ServerLock::is_locked(&self.home);
        self.status_banner = Some(("Bridge 已停止".to_string(), false));
    }

    fn restart_server(&mut self) {
        send_control_command(&self.home, "restart");
        std::thread::sleep(Duration::from_millis(500));
        self.reload_state();
        self.status_banner = Some(("Bridge 已重启".to_string(), false));
    }

    fn apply_lan_ip(&mut self, lan_ip: Option<String>) {
        let was_running = self.is_running();
        if was_running {
            self.stop_server();
        }
        let res = (|| -> Result<()> {
            let mut cfg = if self.home.join("config.json").is_file() {
                BridgeConfig::load(&self.home)?
            } else {
                ensure_initialized(&self.home, lan_ip.as_deref())?
            };
            cfg.lan = lan_ip.clone();
            let slot = format!("slot-{}", uuid::Uuid::new_v4().simple());
            let dir = self.home.join("tls").join(&slot);
            generate_tls(&dir, cfg.lan.as_deref())?;
            cfg.tls_slot = Some(slot);
            cfg.save(&self.home)?;
            Ok(())
        })();
        match res {
            Ok(()) => {
                self.reload_state();
                self.status_banner = Some(("局域网地址与 TLS 证书已更新（已配对设备需重新核对指纹）".into(), false));
                if was_running {
                    self.start_server();
                }
            }
            Err(e) => {
                self.status_banner = Some((format!("更新局域网配置失败：{e}"), true));
            }
        }
    }

    fn open_pair_wizard(&mut self, ctx: &egui::Context) {
        // Auto-initialize with selected LAN IP if needed
        if self.config.is_none() {
            let lan = self.lan_candidates.get(self.selected_lan_idx).map(|c| c.ip.as_str());
            if let Err(e) = ensure_initialized(&self.home, lan) {
                self.status_banner = Some((format!("自动初始化失败：{e}"), true));
                return;
            }
            self.reload_state();
        }
        // Auto-start server if stopped
        if !self.is_running() {
            self.start_server();
        }
        let Some(cfg) = &self.config else { return };
        let res = (|| -> Result<PairModal> {
            let store = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib)?;
            let code = store.create_pair_code(self.pair_ack)?;
            let sha = cert_fingerprint(&self.home, cfg)?;
            let url = cfg.url();
            let payload = json!({
                "url": url,
                "sha256": sha,
                "hostId": store.host_id,
                "version": 1,
                "code": code,
                "expiresInSeconds": 300,
            });
            let json_text = serde_json::to_string(&payload)?;
            let qr_texture = render_qr_texture(ctx, &json_text);
            Ok(PairModal {
                json_text,
                url,
                host_id: store.host_id,
                sha256: sha,
                code,
                qr_texture,
                created_at: Instant::now(),
                copied_msg: None,
            })
        })();
        match res {
            Ok(modal) => {
                self.pair_modal = Some(modal);
            }
            Err(e) => {
                self.status_banner = Some((format!("生成配对码失败：{e}"), true));
            }
        }
    }

    fn toggle_autostart(&mut self, enabled: bool) {
        match autostart::set_enabled(&self.home, enabled) {
            Ok(()) => {
                self.autostart_enabled = enabled;
                self.status_banner = Some((
                    if enabled {
                        "已开启 Windows 登录时自动启动（静默托盘运行）".into()
                    } else {
                        "已关闭开机自启".into()
                    },
                    false,
                ));
            }
            Err(e) => {
                self.status_banner = Some((format!("修改开机自启失败：{e}"), true));
            }
        }
        self.sync_tray();
    }

    fn save_settings_and_apply(&mut self) {
        let was_running = self.is_running();
        if was_running {
            self.stop_server();
        }
        let res = (|| -> Result<()> {
            let mut cfg = if self.home.join("config.json").is_file() {
                BridgeConfig::load(&self.home)?
            } else {
                let lan = self.lan_candidates.get(self.selected_lan_idx).map(|c| c.ip.as_str());
                ensure_initialized(&self.home, lan)?
            };
            cfg.host_label = if self.edit_host_label.trim().is_empty() {
                None
            } else {
                Some(self.edit_host_label.trim().to_string())
            };
            cfg.public_labels = self.edit_public_labels;
            cfg.public_queue_count = self.edit_public_queue;
            cfg.auto_discover_roots = self.edit_discover_roots.clone();
            cfg.relaxed_mode = self.edit_relaxed_mode;

            let mut managed = cfg.managed.unwrap_or_default();
            managed.enabled = self.edit_managed_enabled;
            managed.auto_grant_all = Some(self.edit_auto_grant_all);
            managed.ignore_version_check = Some(self.edit_ignore_version);
            managed.allow_full_diff = Some(self.edit_allow_full_diff);
            managed.require_execution_boundary = Some(self.edit_require_boundary);
            managed.default_use_existing = Some(self.edit_use_existing);

            let mut codex = managed
                .providers
                .get("codex")
                .cloned()
                .unwrap_or_else(ManagedProviderConfig::default);
            codex.executable = if self.edit_codex_exe.trim().is_empty() {
                None
            } else {
                Some(self.edit_codex_exe.trim().to_string())
            };
            codex.accept_execution_boundary = Some(!self.edit_require_boundary || true);
            codex.command_approval = Some(self.edit_cmd_approval);
            codex.structured_input = Some(self.edit_structured_input);
            codex.sandbox = Some(self.edit_sandbox.clone());
            codex.ignore_version_check = Some(self.edit_ignore_version);
            managed.providers.insert("codex".to_string(), codex);

            cfg.managed = Some(managed);
            cfg.save(&self.home)?;
            Ok(())
        })();

        match res {
            Ok(()) => {
                self.reload_state();
                if was_running || self.config.is_some() {
                    self.start_server();
                }
                self.status_banner = Some(("设置已保存并生效".into(), false));
            }
            Err(e) => {
                self.status_banner = Some((format!("保存设置失败：{e}"), true));
            }
        }
    }

    fn run_doctor(&mut self) {
        let Some(cfg) = &self.config else {
            self.diag_output = "尚未初始化工作目录。".into();
            return;
        };
        let storage = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib)
            .and_then(|s| s.doctor_storage())
            .unwrap_or_else(|e| json!({"error": e.to_string()}));
        let git_projects: Vec<String> = cfg.effective_git_projects().keys().cloned().collect();
        let managed_projects: Vec<String> = cfg.effective_managed_projects().keys().cloned().collect();
        let codex_path = resolve_codex_executable(
            cfg.managed
                .as_ref()
                .and_then(|m| m.providers.get("codex"))
                .and_then(|c| c.executable.as_deref()),
        );
        let report = json!({
            "bridge": "dormpanel-bridge (Rust Native 0.2.0)",
            "url": cfg.url(),
            "hostId": self.host_id,
            "running": self.is_running(),
            "relaxedMode": cfg.relaxed_mode,
            "autoGrantAll": cfg.effective_auto_grant_all(),
            "ignoreVersionCheck": cfg.effective_ignore_version_check(),
            "allowFullDiff": cfg.effective_allow_full_diff(),
            "codexExecutable": codex_path.map(|p| p.to_string_lossy().into_owned()),
            "gitProjects": git_projects,
            "managedProjects": managed_projects,
            "storage": storage,
        });
        self.diag_output = serde_json::to_string_pretty(&report).unwrap_or_default();
    }
}

impl eframe::App for BridgeApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        if self.open_pair_on_start {
            self.open_pair_on_start = false;
            self.open_pair_wizard(ctx);
        }

        if self.last_refresh.elapsed() >= Duration::from_secs(2) {
            self.last_refresh = Instant::now();
            self.running_cached = ServerLock::is_locked(&self.home);
            self.autostart_enabled = autostart::is_enabled();
            if let Some(cfg) = &self.config {
                if let Ok(store) = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib) {
                    self.clients = store.clients().unwrap_or_default();
                }
            }
        }

        // Top navigation bar
        egui::TopBottomPanel::top("top_bar").show(ctx, |ui| {
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.heading("DormPanel Agent Bridge");
                ui.label(egui::RichText::new("Rust 原生版").weak());
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let running = self.is_running();
                    let (dot, color, text) = if running {
                        ("●", egui::Color32::from_rgb(0x2E, 0xCC, 0x71), "运行中")
                    } else {
                        ("●", egui::Color32::from_rgb(0xE6, 0x7E, 0x22), "已停止")
                    };
                    ui.label(egui::RichText::new(format!("{dot} {text}")).color(color).strong());
                });
            });
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.selectable_value(&mut self.tab, Tab::Overview, "概览与快速连接");
                ui.selectable_value(&mut self.tab, Tab::Devices, format!("已配对设备 ({})", self.clients.len()));
                ui.selectable_value(&mut self.tab, Tab::Settings, "设置与宽松开关");
                ui.selectable_value(&mut self.tab, Tab::Diagnostics, "诊断与工具");
            });
            ui.add_space(4.0);
        });

        // Bottom footer with native autostart toggle
        egui::TopBottomPanel::bottom("footer").show(ctx, |ui| {
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                let mut auto = self.autostart_enabled;
                if ui.checkbox(&mut auto, "登录 Windows 时自动启动（静默驻留托盘）").changed() {
                    self.toggle_autostart(auto);
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    if ui.button("完全退出服务").clicked() {
                        send_control_command(&self.home, "quit");
                        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                    }
                    if ui.button("关闭窗口（保留托盘后台）").clicked() {
                        ctx.send_viewport_cmd(egui::ViewportCommand::Close);
                    }
                });
            });
            ui.add_space(4.0);
        });

        egui::CentralPanel::default().show(ctx, |ui| {
            if let Some((msg, is_err)) = &self.status_banner {
                let color = if *is_err {
                    egui::Color32::from_rgb(0xE7, 0x4C, 0x3C)
                } else {
                    egui::Color32::from_rgb(0x2E, 0xCC, 0x71)
                };
                ui.horizontal(|ui| {
                    ui.label(egui::RichText::new(msg).color(color));
                });
                ui.separator();
            }

            egui::ScrollArea::vertical().show(ui, |ui| match self.tab {
                Tab::Overview => self.draw_overview(ui, ctx),
                Tab::Devices => self.draw_devices(ui),
                Tab::Settings => self.draw_settings(ui),
                Tab::Diagnostics => self.draw_diagnostics(ui),
            });
        });

        self.draw_pair_modal(ctx);
        self.draw_grant_modal(ctx);
    }
}

impl BridgeApp {
    fn draw_overview(&mut self, ui: &mut egui::Ui, ctx: &egui::Context) {
        ui.group(|ui| {
            ui.heading("1. 服务与局域网监听");
            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.label("当前地址：");
                ui.monospace(self.current_address());
            });
            if !self.host_id.is_empty() {
                ui.horizontal(|ui| {
                    ui.label("主机 ID：");
                    ui.monospace(&self.host_id);
                });
            }
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                ui.label("检测到的局域网 IP：");
                if self.lan_candidates.is_empty() {
                    ui.label("未检测到私网 IPv4");
                } else {
                    let current = &self.lan_candidates[self.selected_lan_idx.min(self.lan_candidates.len() - 1)];
                    let label = format!(
                        "{} ({}{})",
                        current.ip,
                        current.interface,
                        if current.is_virtual { " - 虚拟网卡" } else { "" }
                    );
                    egui::ComboBox::from_id_salt("lan_ip_combo")
                        .selected_text(label)
                        .width(280.0)
                        .show_ui(ui, |ui| {
                            for (i, cand) in self.lan_candidates.iter().enumerate() {
                                let text = format!(
                                    "{} ({}{})",
                                    cand.ip,
                                    cand.interface,
                                    if cand.is_virtual { " - 虚拟网卡" } else { "" }
                                );
                                ui.selectable_value(&mut self.selected_lan_idx, i, text);
                            }
                        });
                    if ui.button("设为局域网监听").clicked() {
                        if let Some(c) = self.lan_candidates.get(self.selected_lan_idx) {
                            self.apply_lan_ip(Some(c.ip.clone()));
                        }
                    }
                }
            });
            ui.add_space(6.0);
            ui.horizontal(|ui| {
                if ui.add_enabled(!self.is_running(), egui::Button::new("▶ 启动服务")).clicked() {
                    self.start_server();
                }
                if ui.add_enabled(self.is_running(), egui::Button::new("■ 停止服务")).clicked() {
                    self.stop_server();
                }
                if ui.button("↻ 重启服务").clicked() {
                    self.restart_server();
                }
                if ui.button("📂 打开数据目录").clicked() {
                    open_folder_in_explorer(&self.home);
                }
            });
        });

        ui.add_space(10.0);

        ui.group(|ui| {
            ui.heading("2. 一键连接 X08E / 手机");
            ui.add_space(4.0);
            ui.label("只需点击下方按钮，将自动确保局域网服务就绪并生成 5 分钟有效的配对二维码与 JSON。");
            ui.checkbox(&mut self.pair_ack, "允许设备确认提醒已读（推荐勾选，对应 pair --ack）");
            ui.add_space(6.0);
            if ui.button(egui::RichText::new("🔗 连接 X08E / 手机（生成配对二维码）").size(15.0).strong()).clicked() {
                self.open_pair_wizard(ctx);
            }
            ui.add_space(6.0);
            ui.label(egui::RichText::new("X08E 连接步骤：首页右滑打开「AI 智能体中心」→ 点右上角「AI 设置」开启监控 → 切到「主机」→ 点「添加主机」粘贴 JSON 或扫码即可。").weak());
        });
    }

    fn draw_devices(&mut self, ui: &mut egui::Ui) {
        let auto_grant = self
            .config
            .as_ref()
            .map(|c| c.effective_auto_grant_all())
            .unwrap_or(false);

        ui.horizontal(|ui| {
            if ui.button("刷新列表").clicked() {
                self.reload_state();
            }
            if auto_grant {
                ui.label(
                    egui::RichText::new("当前已开启「自动全授权」：下列所有已配对设备均自动拥有全部托管项目的完整权限")
                        .color(egui::Color32::from_rgb(0x2E, 0xCC, 0x71)),
                );
            }
        });
        ui.add_space(6.0);

        if self.clients.is_empty() {
            ui.label("暂无已配对设备。请切到「概览与快速连接」点击「连接 X08E / 手机」。");
            return;
        }

        let mut revoke_target = None;
        let mut grant_target = None;

        for client in &self.clients {
            ui.group(|ui| {
                ui.horizontal(|ui| {
                    ui.vertical(|ui| {
                        ui.strong(&client.label);
                        ui.monospace(&client.id);
                        ui.label(format!(
                            "提醒已读：{}   |   托管权限：{}",
                            if client.ack { "允许" } else { "仅观察" },
                            if auto_grant {
                                "全部项目（自动全授权）"
                            } else {
                                "按项目单独授权"
                            }
                        ));
                    });
                    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                        if ui.button("撤销设备").clicked() {
                            revoke_target = Some(client.id.clone());
                        }
                        if ui.button("配置项目权限").clicked() {
                            grant_target = Some((client.id.clone(), client.label.clone()));
                        }
                    });
                });
            });
            ui.add_space(4.0);
        }

        if let Some(cid) = revoke_target {
            if let Some(cfg) = &self.config {
                if let Ok(store) = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib) {
                    let _ = store.revoke_client(&cid);
                }
            }
            self.reload_state();
            self.status_banner = Some((format!("已撤销设备 {cid}"), false));
        }

        if let Some((cid, label)) = grant_target {
            if let Some(cfg) = &self.config {
                let projects: Vec<String> = cfg.effective_managed_projects().keys().cloned().collect();
                let mut scopes = [false; 4];
                if let Some(first) = projects.first() {
                    if let Ok(store) = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib) {
                        if let Ok(existing) = get_grants(&store, &cid, first) {
                            for (i, s) in SCOPES.iter().enumerate() {
                                scopes[i] = existing.iter().any(|x| x == s);
                            }
                        }
                    }
                }
                self.grant_modal = Some(GrantModal {
                    client_id: cid,
                    client_label: label,
                    projects,
                    selected_project: 0,
                    scopes,
                });
            }
        }
    }

    fn draw_settings(&mut self, ui: &mut egui::Ui) {
        ui.group(|ui| {
            ui.heading("基础与显示");
            ui.horizontal(|ui| {
                ui.label("主机显示名称：");
                ui.text_edit_singleline(&mut self.edit_host_label);
            });
            ui.checkbox(&mut self.edit_public_labels, "向 X08E 显示项目名称、任务标题与 Git 分支（publicLabels）");
            ui.checkbox(&mut self.edit_public_queue, "公开全局排队数量统计（publicQueueCount）");
        });

        ui.add_space(8.0);

        ui.group(|ui| {
            ui.heading("工作区自动发现（无需手写每个项目路径）");
            ui.label("添加你的项目总目录（如 D:\\Projects），Bridge 会自动扫描底下所有 Git 仓库供 X08E 查看与托管：");
            let mut remove_idx = None;
            for (i, root) in self.edit_discover_roots.iter().enumerate() {
                ui.horizontal(|ui| {
                    ui.monospace(root);
                    if ui.small_button("移除").clicked() {
                        remove_idx = Some(i);
                    }
                });
            }
            if let Some(i) = remove_idx {
                self.edit_discover_roots.remove(i);
            }
            if ui.button("➕ 选择文件夹添加").clicked() {
                if let Some(folder) = rfd::FileDialog::new().pick_folder() {
                    let s = folder.to_string_lossy().into_owned();
                    if !self.edit_discover_roots.contains(&s) {
                        self.edit_discover_roots.push(s);
                    }
                }
            }
        });

        ui.add_space(8.0);

        ui.group(|ui| {
            ui.heading("托管执行与限制开关（全部 7 项均可关闭）");
            ui.checkbox(&mut self.edit_managed_enabled, "启用托管执行（允许从 X08E 发起任务、查看 Diff 与远程审批）");
            ui.add_space(4.0);

            let prev_relaxed = self.edit_relaxed_mode;
            ui.checkbox(
                &mut self.edit_relaxed_mode,
                egui::RichText::new("🚀 个人宽松模式（一键关闭以下繁琐限制，适合个人局域网自用）").strong(),
            );
            if self.edit_relaxed_mode && !prev_relaxed {
                self.edit_auto_grant_all = true;
                self.edit_ignore_version = true;
                self.edit_allow_full_diff = true;
                self.edit_require_boundary = false;
                self.edit_use_existing = true;
                self.edit_cmd_approval = true;
                self.edit_structured_input = true;
            }

            ui.separator();
            ui.label(egui::RichText::new("逐项细粒度开关：").weak());
            ui.checkbox(&mut self.edit_auto_grant_all, "1. 自动授予已配对设备全部项目完整权限（免逐条 control-grant）");
            ui.checkbox(&mut self.edit_ignore_version, "2. 忽略 Codex / Claude 版本号锁死（升级不中断）");
            ui.checkbox(&mut self.edit_allow_full_diff, "3. 允许读取整仓 Diff（无需手写 diffPaths 白名单）");
            let mut skip_boundary = !self.edit_require_boundary;
            if ui.checkbox(&mut skip_boundary, "4. 免强制手写 acceptExecutionBoundary 确认项").changed() {
                self.edit_require_boundary = !skip_boundary;
            }
            ui.checkbox(&mut self.edit_use_existing, "5. 直接使用现有仓库目录（免强制新建独立 Worktree 目录）");
            ui.checkbox(&mut self.edit_cmd_approval, "6. 允许在 X08E 审批受支持的命令请求（commandApproval）");
            ui.checkbox(&mut self.edit_structured_input, "7. 允许在 X08E 回答结构化提问（structuredInput）");

            ui.add_space(4.0);
            ui.horizontal(|ui| {
                ui.label("Codex 沙箱模式：");
                egui::ComboBox::from_id_salt("sandbox_combo")
                    .selected_text(&self.edit_sandbox)
                    .show_ui(ui, |ui| {
                        ui.selectable_value(&mut self.edit_sandbox, "workspace-write".into(), "workspace-write（推荐，限定工作区可写）");
                        ui.selectable_value(&mut self.edit_sandbox, "danger-full-access".into(), "danger-full-access（无沙箱全权限，谨慎）");
                    });
            });
            ui.horizontal(|ui| {
                ui.label("Codex 可执行路径（留空自动查找）：");
                ui.text_edit_singleline(&mut self.edit_codex_exe);
                if ui.button("自动检测").clicked() {
                    if let Some(p) = resolve_codex_executable(None) {
                        self.edit_codex_exe = p.to_string_lossy().into_owned();
                    }
                }
            });
        });

        ui.add_space(10.0);
        if ui.button(egui::RichText::new("💾 保存设置并重启服务生效").size(15.0).strong()).clicked() {
            self.save_settings_and_apply();
        }
    }

    fn draw_diagnostics(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            if ui.button("运行诊断 (doctor)").clicked() {
                self.run_doctor();
            }
            if ui.button("检查 Claude Hooks").clicked() {
                self.run_claude_hook("check");
            }
            if ui.button("安装 Claude Hooks").clicked() {
                self.run_claude_hook("install");
            }
            if ui.button("卸载 Claude Hooks").clicked() {
                self.run_claude_hook("uninstall");
            }
            if ui.button("打开数据目录").clicked() {
                open_folder_in_explorer(&self.home);
            }
        });
        ui.add_space(6.0);
        ui.add(
            egui::TextEdit::multiline(&mut self.diag_output)
                .code_editor()
                .desired_rows(18)
                .desired_width(f32::INFINITY),
        );
    }

    fn run_claude_hook(&mut self, action: &str) {
        let Some(cfg) = &self.config else { return };
        match Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib)
            .and_then(|s| manage_claude_hooks(&self.home, &default_claude_settings(), action, &s))
        {
            Ok(v) => {
                self.diag_output = serde_json::to_string_pretty(&v).unwrap_or_default();
            }
            Err(e) => {
                self.diag_output = format!("Claude Hook 操作失败：{e}");
            }
        }
    }

    fn draw_pair_modal(&mut self, ctx: &egui::Context) {
        let mut close = false;
        if let Some(modal) = &mut self.pair_modal {
            let elapsed = modal.created_at.elapsed().as_secs();
            let remain = 300u64.saturating_sub(elapsed);
            egui::Window::new("连接 X08E / 手机（配对向导）")
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    ui.horizontal(|ui| {
                        if let Some(tex) = &modal.qr_texture {
                            ui.image((tex.id(), egui::vec2(210.0, 210.0)));
                        }
                        ui.add_space(10.0);
                        ui.vertical(|ui| {
                            ui.strong(format!("短期配对材料 · 剩余 {remain} 秒"));
                            ui.add_space(4.0);
                            ui.label(format!("HTTPS 地址：{}", modal.url));
                            ui.label(format!("Host ID：{}", modal.host_id));
                            ui.label(format!("配对码：{}", modal.code));
                            ui.label(egui::RichText::new(format!("SHA-256：{}", modal.sha256)).small().monospace());
                            ui.add_space(8.0);
                            if ui.button("📋 一键复制完整配对 JSON").clicked() {
                                if let Ok(mut cb) = arboard::Clipboard::new() {
                                    if cb.set_text(modal.json_text.clone()).is_ok() {
                                        modal.copied_msg = Some("已复制到剪贴板！".into());
                                    }
                                }
                            }
                            if let Some(m) = &modal.copied_msg {
                                ui.label(egui::RichText::new(m).color(egui::Color32::from_rgb(0x2E, 0xCC, 0x71)));
                            }
                        });
                    });
                    ui.separator();
                    ui.horizontal(|ui| {
                        if ui.button("关闭").clicked() {
                            close = true;
                        }
                    });
                });
            if remain == 0 {
                close = true;
            }
        }
        if close {
            self.pair_modal = None;
        }
    }

    fn draw_grant_modal(&mut self, ctx: &egui::Context) {
        let mut close = false;
        let mut do_save = None;
        if let Some(modal) = &mut self.grant_modal {
            egui::Window::new(format!("项目权限 · {}", modal.client_label))
                .collapsible(false)
                .resizable(false)
                .anchor(egui::Align2::CENTER_CENTER, [0.0, 0.0])
                .show(ctx, |ui| {
                    if modal.projects.is_empty() {
                        ui.label("尚未配置或自动发现任何托管项目。请先在「设置与宽松开关」添加工作区目录。");
                    } else {
                        let cur = modal.projects[modal.selected_project.min(modal.projects.len() - 1)].clone();
                        egui::ComboBox::from_label("选择项目")
                            .selected_text(&cur)
                            .show_ui(ui, |ui| {
                                for (i, p) in modal.projects.iter().enumerate() {
                                    ui.selectable_value(&mut modal.selected_project, i, p);
                                }
                            });
                        ui.add_space(6.0);
                        ui.checkbox(&mut modal.scopes[0], "task_control（发起、中断、取消任务）");
                        ui.checkbox(&mut modal.scopes[1], "approval（远程批准/拒绝权限请求）");
                        ui.checkbox(&mut modal.scopes[2], "session_content（查看会话内容与 Diff）");
                        ui.checkbox(&mut modal.scopes[3], "git_write（创建/移除受管 Worktree）");
                        ui.add_space(6.0);
                        ui.horizontal(|ui| {
                            if ui.button("一键全选").clicked() {
                                modal.scopes = [true; 4];
                            }
                            if ui.button("清空（撤销）").clicked() {
                                modal.scopes = [false; 4];
                            }
                            if ui.button("保存权限").clicked() {
                                let chosen: Vec<String> = SCOPES
                                    .iter()
                                    .enumerate()
                                    .filter(|(i, _)| modal.scopes[*i])
                                    .map(|(_, s)| (*s).to_string())
                                    .collect();
                                do_save = Some((modal.client_id.clone(), cur, chosen));
                                close = true;
                            }
                        });
                    }
                    ui.separator();
                    if ui.button("关闭").clicked() {
                        close = true;
                    }
                });
        }
        if let Some((cid, proj, scopes)) = do_save {
            if let Some(cfg) = &self.config {
                if let Ok(store) = Store::open(&self.home.join("agent.sqlite"), cfg.disk_mib) {
                    match set_grants(&store, &cid, &proj, &scopes) {
                        Ok(_) => self.status_banner = Some((format!("已更新项目 {proj} 权限"), false)),
                        Err(e) => self.status_banner = Some((format!("更新权限失败：{e}"), true)),
                    }
                }
            }
        }
        if close {
            self.grant_modal = None;
        }
    }
}

fn render_qr_texture(ctx: &egui::Context, text: &str) -> Option<egui::TextureHandle> {
    let code = QrCode::new(text.as_bytes()).ok()?;
    let width = code.width();
    let quiet = 4usize;
    let scale = 4usize;
    let img_size = (width + quiet * 2) * scale;
    let mut pixels = vec![egui::Color32::WHITE; img_size * img_size];
    for y in 0..width {
        for x in 0..width {
            if code[(x, y)] == qrcode::Color::Dark {
                for dy in 0..scale {
                    for dx in 0..scale {
                        let px = (x + quiet) * scale + dx;
                        let py = (y + quiet) * scale + dy;
                        pixels[py * img_size + px] = egui::Color32::BLACK;
                    }
                }
            }
        }
    }
    let color_img = egui::ColorImage {
        size: [img_size, img_size],
        pixels,
    };
    Some(ctx.load_texture("pair_qr", color_img, egui::TextureOptions::NEAREST))
}

fn configure_cjk_fonts(ctx: &egui::Context) {
    let mut fonts = egui::FontDefinitions::default();
    let candidates = [
        r"C:\Windows\Fonts\msyh.ttc",
        r"C:\Windows\Fonts\msyh.ttf",
        r"C:\Windows\Fonts\simhei.ttf",
        "/System/Library/Fonts/PingFang.ttc",
        "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
    ];
    for path in candidates {
        if let Ok(bytes) = std::fs::read(path) {
            fonts
                .font_data
                .insert("cjk".to_owned(), std::sync::Arc::new(egui::FontData::from_owned(bytes)));
            fonts
                .families
                .entry(egui::FontFamily::Proportional)
                .or_default()
                .insert(0, "cjk".to_owned());
            fonts
                .families
                .entry(egui::FontFamily::Monospace)
                .or_default()
                .push("cjk".to_owned());
            ctx.set_fonts(fonts);
            return;
        }
    }
}

pub fn launch(home: PathBuf, open_pair: bool) -> Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("DormPanel Agent Bridge")
            .with_inner_size([720.0, 620.0])
            .with_min_inner_size([620.0, 520.0]),
        ..Default::default()
    };
    eframe::run_native(
        "DormPanel Agent Bridge",
        options,
        Box::new(move |cc| {
            configure_cjk_fonts(&cc.egui_ctx);
            Ok(Box::new(BridgeApp::new(home, open_pair)))
        }),
    )
    .map_err(|e| anyhow::anyhow!("desktop UI error: {e}"))?;
    Ok(())
}
