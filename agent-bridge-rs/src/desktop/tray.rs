use anyhow::Result;
use muda::{CheckMenuItem, Menu, MenuEvent, MenuId, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder, TrayIconEvent};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TrayAction {
    ShowWindow,
    StartServer,
    StopServer,
    RestartServer,
    OpenPair,
    ToggleAutoStart,
    OpenDataDir,
    Quit,
}

pub struct TrayController {
    _tray: TrayIcon,
    pub status_item: MenuItem,
    pub show_item: MenuItem,
    pub start_item: MenuItem,
    pub stop_item: MenuItem,
    pub restart_item: MenuItem,
    pub pair_item: MenuItem,
    pub autostart_item: CheckMenuItem,
    pub open_dir_item: MenuItem,
    pub quit_item: MenuItem,
}

impl TrayController {
    pub fn new(autostart_checked: bool) -> Result<Self> {
        let status_item = MenuItem::new("DormPanel Bridge · 初始化中...", false, None);
        let show_item = MenuItem::new("显示管理窗口", true, None);
        let start_item = MenuItem::new("启动服务", true, None);
        let stop_item = MenuItem::new("停止服务", false, None);
        let restart_item = MenuItem::new("重启服务", false, None);
        let pair_item = MenuItem::new("连接新设备（配对二维码）", true, None);
        let autostart_item = CheckMenuItem::new("登录时自动启动", true, autostart_checked, None);
        let open_dir_item = MenuItem::new("打开数据与配置目录", true, None);
        let quit_item = MenuItem::new("退出", true, None);

        let menu = Menu::new();
        menu.append(&status_item)?;
        menu.append(&show_item)?;
        menu.append(&PredefinedMenuItem::separator())?;
        menu.append(&start_item)?;
        menu.append(&stop_item)?;
        menu.append(&restart_item)?;
        menu.append(&PredefinedMenuItem::separator())?;
        menu.append(&pair_item)?;
        menu.append(&autostart_item)?;
        menu.append(&open_dir_item)?;
        menu.append(&PredefinedMenuItem::separator())?;
        menu.append(&quit_item)?;

        let icon = build_tray_icon()?;
        let tray = TrayIconBuilder::new()
            .with_menu(Box::new(menu))
            .with_menu_on_left_click(false)
            .with_tooltip("DormPanel Agent Bridge")
            .with_icon(icon)
            .build()?;

        Ok(Self {
            _tray: tray,
            status_item,
            show_item,
            start_item,
            stop_item,
            restart_item,
            pair_item,
            autostart_item,
            open_dir_item,
            quit_item,
        })
    }

    pub fn update_status(&self, running: bool, address: &str, autostart_checked: bool) {
        let label = if running {
            format!("运行中 · {address}")
        } else {
            format!("已停止 · {address}")
        };
        self.status_item.set_text(&label);
        self.start_item.set_enabled(!running);
        self.stop_item.set_enabled(running);
        self.restart_item.set_enabled(running);
        self.autostart_item.set_checked(autostart_checked);
    }

    pub fn poll_action(&self) -> Option<TrayAction> {
        if let Ok(ev) = MenuEvent::receiver().try_recv() {
            return self.map_menu_id(&ev.id);
        }
        if let Ok(ev) = TrayIconEvent::receiver().try_recv() {
            if matches!(
                ev,
                TrayIconEvent::DoubleClick { .. }
                    | TrayIconEvent::Click {
                        button: tray_icon::MouseButton::Left,
                        button_state: tray_icon::MouseButtonState::Up,
                        ..
                    }
            ) {
                return Some(TrayAction::ShowWindow);
            }
        }
        None
    }

    fn map_menu_id(&self, id: &MenuId) -> Option<TrayAction> {
        if id == self.show_item.id() {
            Some(TrayAction::ShowWindow)
        } else if id == self.start_item.id() {
            Some(TrayAction::StartServer)
        } else if id == self.stop_item.id() {
            Some(TrayAction::StopServer)
        } else if id == self.restart_item.id() {
            Some(TrayAction::RestartServer)
        } else if id == self.pair_item.id() {
            Some(TrayAction::OpenPair)
        } else if id == self.autostart_item.id() {
            Some(TrayAction::ToggleAutoStart)
        } else if id == self.open_dir_item.id() {
            Some(TrayAction::OpenDataDir)
        } else if id == self.quit_item.id() {
            Some(TrayAction::Quit)
        } else {
            None
        }
    }
}

fn build_tray_icon() -> Result<Icon> {
    let size = 32usize;
    let mut rgba = vec![0u8; size * size * 4];
    for y in 0..size {
        for x in 0..size {
            let idx = (y * size + x) * 4;
            let dx = x as f32 - 15.5;
            let dy = y as f32 - 15.5;
            let dist = (dx * dx + dy * dy).sqrt();
            if dist <= 14.5 {
                if dist <= 6.5 {
                    // Mint inner dot
                    rgba[idx] = 0x7E;
                    rgba[idx + 1] = 0xD9;
                    rgba[idx + 2] = 0xBE;
                    rgba[idx + 3] = 0xFF;
                } else if dist >= 12.2 {
                    // Light blue border
                    rgba[idx] = 0xD7;
                    rgba[idx + 1] = 0xE9;
                    rgba[idx + 2] = 0xFF;
                    rgba[idx + 3] = 0xFF;
                } else {
                    // Deep navy background
                    rgba[idx] = 0x1B;
                    rgba[idx + 1] = 0x2B;
                    rgba[idx + 2] = 0x48;
                    rgba[idx + 3] = 0xFF;
                }
            }
        }
    }
    Ok(Icon::from_rgba(rgba, size as u32, size as u32)?)
}
