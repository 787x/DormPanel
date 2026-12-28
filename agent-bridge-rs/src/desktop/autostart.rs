use anyhow::Result;
use std::path::Path;

#[cfg(windows)]
const RUN_SUBKEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
#[cfg(windows)]
const VALUE_NAME: &str = "DormPanelAgentBridge";

pub fn autostart_command(home: &Path) -> Result<String> {
    let exe = std::env::current_exe()?;
    Ok(format!(
        "\"{}\" --home \"{}\" desktop --start-hidden",
        exe.display(),
        home.display()
    ))
}

#[cfg(windows)]
pub fn is_enabled() -> bool {
    use winreg::RegKey;
    use winreg::enums::HKEY_CURRENT_USER;
    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    let Ok(key) = hkcu.open_subkey(RUN_SUBKEY) else {
        return false;
    };
    key.get_value::<String, _>(VALUE_NAME)
        .map(|v| !v.trim().is_empty())
        .unwrap_or(false)
}

#[cfg(not(windows))]
pub fn is_enabled() -> bool {
    false
}

#[cfg(windows)]
pub fn set_enabled(home: &Path, enabled: bool) -> Result<()> {
    use winreg::RegKey;
    use winreg::enums::HKEY_CURRENT_USER;
    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    let (key, _) = hkcu.create_subkey(RUN_SUBKEY)?;
    if enabled {
        let cmd = autostart_command(home)?;
        key.set_value(VALUE_NAME, &cmd)?;
    } else {
        let _ = key.delete_value(VALUE_NAME);
    }
    Ok(())
}

#[cfg(not(windows))]
pub fn set_enabled(_home: &Path, _enabled: bool) -> Result<()> {
    Ok(())
}
