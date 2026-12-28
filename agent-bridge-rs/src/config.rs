use anyhow::{Context, Result, bail};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};

pub const DEFAULT_PORT: u16 = 8765;
pub const MAX_GIT_PROJECTS: usize = 32;
pub const MAX_MANAGED_PROJECTS: usize = 16;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BridgeConfig {
    #[serde(default)]
    pub lan: Option<String>,
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default)]
    pub host_label: Option<String>,
    #[serde(default)]
    pub public_labels: bool,
    #[serde(default)]
    pub public_queue_count: bool,
    #[serde(default)]
    pub demo: bool,
    #[serde(default = "default_days")]
    pub days: u32,
    #[serde(default = "default_disk_mib")]
    pub disk_mib: u32,
    #[serde(default = "default_scan_seconds")]
    pub scan_seconds: u64,
    #[serde(default)]
    pub tls_slot: Option<String>,
    #[serde(default)]
    pub adapters: BTreeMap<String, String>,
    #[serde(default)]
    pub git_projects: BTreeMap<String, String>,
    /// Directories to auto-scan for first-level Git repositories (shared by Git observation & managed execution)
    #[serde(default)]
    pub auto_discover_roots: Vec<String>,
    /// One-click relaxed personal mode: unlocks all 7 artificial restrictions unless explicitly overridden
    #[serde(default)]
    pub relaxed_mode: bool,
    #[serde(default)]
    pub managed: Option<ManagedConfig>,
    /// Preserve unknown fields for forward/backward compatibility with Python Bridge
    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManagedConfig {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default = "default_one")]
    pub parallel: usize,
    #[serde(default)]
    pub provider_parallel: BTreeMap<String, usize>,
    /// Switch 1: auto-grant all 4 scopes (task_control, approval, session_content, git_write) to all paired devices
    #[serde(default)]
    pub auto_grant_all: Option<bool>,
    /// Switch 2a: ignore Codex/Claude exact version pinning
    #[serde(default)]
    pub ignore_version_check: Option<bool>,
    /// Switch 2b: allow full-repo diff when allowDiff is true and diffPaths is empty
    #[serde(default)]
    pub allow_full_diff: Option<bool>,
    /// Switch 2c: whether acceptExecutionBoundary is strictly required
    #[serde(default)]
    pub require_execution_boundary: Option<bool>,
    /// Switch 3: default useExisting=true for projects without explicit worktrees
    #[serde(default)]
    pub default_use_existing: Option<bool>,
    #[serde(default)]
    pub providers: BTreeMap<String, ManagedProviderConfig>,
    #[serde(default)]
    pub projects: BTreeMap<String, ManagedProjectConfig>,
    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManagedProviderConfig {
    #[serde(default)]
    pub executable: Option<String>,
    #[serde(default)]
    pub accept_execution_boundary: Option<bool>,
    #[serde(default)]
    pub command_approval: Option<bool>,
    #[serde(default)]
    pub structured_input: Option<bool>,
    #[serde(default)]
    pub default_model: Option<String>,
    #[serde(default)]
    pub approval_policy: Option<String>,
    /// Switch 5: "workspace-write" (default) or "danger-full-access"
    #[serde(default)]
    pub sandbox: Option<String>,
    #[serde(default)]
    pub ignore_version_check: Option<bool>,
    #[serde(default)]
    pub deny_tools: Vec<String>,
    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ManagedProjectConfig {
    pub root: String,
    #[serde(default)]
    pub worktrees: Option<String>,
    #[serde(default = "default_base")]
    pub base: String,
    #[serde(default)]
    pub providers: Vec<String>,
    #[serde(default)]
    pub use_existing: Option<bool>,
    #[serde(default)]
    pub allow_diff: Option<bool>,
    #[serde(default)]
    pub diff_paths: Vec<String>,
    #[serde(flatten)]
    pub extra: Map<String, Value>,
}

fn default_port() -> u16 {
    DEFAULT_PORT
}
fn default_days() -> u32 {
    30
}
fn default_disk_mib() -> u32 {
    128
}
fn default_scan_seconds() -> u64 {
    3
}
fn default_one() -> usize {
    1
}
fn default_base() -> String {
    "main".to_string()
}

impl Default for BridgeConfig {
    fn default() -> Self {
        Self {
            lan: None,
            port: DEFAULT_PORT,
            host_label: std::env::var("COMPUTERNAME")
                .or_else(|_| std::env::var("HOSTNAME"))
                .ok(),
            public_labels: true,
            public_queue_count: false,
            demo: false,
            days: 30,
            disk_mib: 128,
            scan_seconds: 3,
            tls_slot: None,
            adapters: default_adapters(),
            git_projects: BTreeMap::new(),
            auto_discover_roots: Vec::new(),
            relaxed_mode: false,
            managed: None,
            extra: Map::new(),
        }
    }
}

pub fn default_home() -> PathBuf {
    if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
        PathBuf::from(home).join(".dormpanel-agent")
    } else {
        PathBuf::from(".dormpanel-agent")
    }
}

pub fn default_adapters() -> BTreeMap<String, String> {
    let mut map = BTreeMap::new();
    let user_home = std::env::var("USERPROFILE")
        .or_else(|_| std::env::var("HOME"))
        .map(PathBuf::from)
        .unwrap_or_else(|_| PathBuf::from("."));
    let codex_home = std::env::var("CODEX_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|_| user_home.join(".codex"));
    map.insert(
        "codex".to_string(),
        codex_home.join("sessions").to_string_lossy().into_owned(),
    );
    map.insert(
        "claude".to_string(),
        user_home
            .join(".claude")
            .join("projects")
            .to_string_lossy()
            .into_owned(),
    );
    map.insert(
        "antigravity".to_string(),
        user_home
            .join(".gemini")
            .join("antigravity")
            .join("brain")
            .to_string_lossy()
            .into_owned(),
    );
    map
}

impl BridgeConfig {
    pub fn load(home: &Path) -> Result<Self> {
        let path = home.join("config.json");
        let raw = fs::read_to_string(&path)
            .with_context(|| format!("failed to read {}", path.display()))?;
        let cfg: Self = serde_json::from_str(&raw)
            .with_context(|| format!("invalid JSON in {}", path.display()))?;
        Ok(cfg)
    }

    pub fn save(&self, home: &Path) -> Result<()> {
        fs::create_dir_all(home)?;
        let path = home.join("config.json");
        let tmp = home.join(format!(".config-{}.tmp", uuid::Uuid::new_v4().simple()));
        let text = serde_json::to_string_pretty(self)?;
        fs::write(&tmp, text.as_bytes())?;
        fs::rename(&tmp, &path)?;
        Ok(())
    }

    pub fn url(&self) -> String {
        let host = self.lan.as_deref().unwrap_or("127.0.0.1");
        if host.contains(':') {
            format!("https://[{}]:{}", host, self.port)
        } else {
            format!("https://{}:{}", host, self.port)
        }
    }

    /// Resolve effective Git projects (explicit gitProjects + autoDiscoverRoots)
    pub fn effective_git_projects(&self) -> BTreeMap<String, PathBuf> {
        let mut out = BTreeMap::new();
        for (id, p) in &self.git_projects {
            let pb = PathBuf::from(p);
            if pb.is_absolute() && pb.is_dir() {
                if let Ok(canon) = fs::canonicalize(&pb) {
                    out.insert(id.clone(), strip_verbatim(canon));
                }
            }
        }
        for (id, path) in discover_git_repos(&self.auto_discover_roots) {
            if out.len() >= MAX_GIT_PROJECTS {
                break;
            }
            out.entry(id).or_insert(path);
        }
        out
    }

    /// Effective autoGrantAll (defaults to true when relaxedMode is enabled)
    pub fn effective_auto_grant_all(&self) -> bool {
        self.managed
            .as_ref()
            .and_then(|m| m.auto_grant_all)
            .unwrap_or(self.relaxed_mode)
    }

    pub fn effective_ignore_version_check(&self) -> bool {
        self.managed
            .as_ref()
            .and_then(|m| m.ignore_version_check)
            .unwrap_or(self.relaxed_mode)
    }

    pub fn effective_allow_full_diff(&self) -> bool {
        self.managed
            .as_ref()
            .and_then(|m| m.allow_full_diff)
            .unwrap_or(self.relaxed_mode)
    }

    pub fn effective_require_execution_boundary(&self) -> bool {
        self.managed
            .as_ref()
            .and_then(|m| m.require_execution_boundary)
            .unwrap_or(!self.relaxed_mode)
    }

    pub fn effective_default_use_existing(&self) -> bool {
        self.managed
            .as_ref()
            .and_then(|m| m.default_use_existing)
            .unwrap_or(self.relaxed_mode)
    }

    /// Resolve effective managed projects (explicit managed.projects + autoDiscoverRoots)
    pub fn effective_managed_projects(&self) -> BTreeMap<String, ManagedProjectConfig> {
        let mut out = BTreeMap::new();
        if let Some(m) = &self.managed {
            for (k, v) in &m.projects {
                out.insert(k.clone(), v.clone());
            }
        }
        let default_use_existing = self.effective_default_use_existing();
        let allow_full_diff = self.effective_allow_full_diff();
        for (id, path) in discover_git_repos(&self.auto_discover_roots) {
            if out.len() >= MAX_MANAGED_PROJECTS {
                break;
            }
            out.entry(id).or_insert_with(|| ManagedProjectConfig {
                root: path.to_string_lossy().into_owned(),
                worktrees: None,
                base: detect_default_branch(&path),
                providers: vec!["codex".to_string()],
                use_existing: Some(default_use_existing || true),
                allow_diff: Some(allow_full_diff),
                diff_paths: Vec::new(),
                extra: Map::new(),
            });
        }
        out
    }
}

pub fn strip_verbatim(path: PathBuf) -> PathBuf {
    #[cfg(windows)]
    {
        let s = path.to_string_lossy();
        if let Some(stripped) = s.strip_prefix(r"\\?\") {
            return PathBuf::from(stripped);
        }
    }
    path
}

pub fn sanitize_project_id(name: &str) -> String {
    let mut out = String::with_capacity(name.len());
    for ch in name.chars() {
        if ch.is_ascii_alphanumeric() || matches!(ch, '_' | '.' | ':' | '-') {
            out.push(ch);
        } else if ch.is_whitespace() {
            out.push('-');
        }
    }
    let trimmed = out.trim_matches('-').to_string();
    if trimmed.is_empty() {
        "project".to_string()
    } else if trimmed.len() > 64 {
        trimmed[..64].to_string()
    } else {
        trimmed
    }
}

/// Discover Git repositories directly inside each root (or the root itself if it is a Git repo)
pub fn discover_git_repos(roots: &[String]) -> Vec<(String, PathBuf)> {
    let mut found = Vec::new();
    let mut seen_paths = std::collections::HashSet::new();
    for root_str in roots {
        let root = PathBuf::from(root_str);
        if !root.is_absolute() || !root.is_dir() {
            continue;
        }
        if is_git_repo(&root) {
            if let Ok(canon) = fs::canonicalize(&root) {
                let canon = strip_verbatim(canon);
                if seen_paths.insert(canon.clone()) {
                    let id = sanitize_project_id(
                        canon
                            .file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("repo"),
                    );
                    found.push((id, canon));
                }
            }
            continue;
        }
        let Ok(entries) = fs::read_dir(&root) else {
            continue;
        };
        let mut children: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir() && is_git_repo(p))
            .collect();
        children.sort();
        for child in children {
            if let Ok(canon) = fs::canonicalize(&child) {
                let canon = strip_verbatim(canon);
                if seen_paths.insert(canon.clone()) {
                    let id = sanitize_project_id(
                        canon
                            .file_name()
                            .and_then(|n| n.to_str())
                            .unwrap_or("repo"),
                    );
                    found.push((id, canon));
                }
            }
        }
    }
    found
}

pub fn is_git_repo(dir: &Path) -> bool {
    let git = dir.join(".git");
    git.is_dir() || git.is_file()
}

fn detect_default_branch(dir: &Path) -> String {
    let head = dir.join(".git").join("HEAD");
    if let Ok(text) = fs::read_to_string(head) {
        if let Some(branch) = text.trim().strip_prefix("ref: refs/heads/") {
            if !branch.is_empty() && branch.len() <= 64 {
                return branch.to_string();
            }
        }
    }
    "main".to_string()
}

/// Auto-locate Codex executable on Windows/POSIX, resolving npm .cmd/.ps1 wrappers to native codex.exe when available
pub fn resolve_codex_executable(configured: Option<&str>) -> Option<PathBuf> {
    let candidate = configured
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(find_codex_in_path)?;

    if !candidate.exists() {
        return None;
    }

    #[cfg(windows)]
    {
        if candidate
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("exe"))
            .unwrap_or(false)
        {
            return Some(candidate);
        }
        // npm installs codex.cmd / codex.ps1 in %APPDATA%\npm alongside node_modules\@openai\codex\...
        if let Some(parent) = candidate.parent() {
            let vendor_candidates = [
                parent.join(r"node_modules\@openai\codex\vendor\x86_64-pc-windows-msvc\codex\codex.exe"),
                parent.join(r"node_modules\@openai\codex\node_modules\@openai\codex-win32-x64\vendor\x86_64-pc-windows-msvc\codex\codex.exe"),
                parent.join(r"node_modules\@openai\codex\bin\codex.exe"),
            ];
            for vc in vendor_candidates {
                if vc.is_file() {
                    return Some(vc);
                }
            }
        }
        // Fallback: allow .cmd/.exe directly (will be invoked via cmd /c or direct)
        if candidate
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.eq_ignore_ascii_case("cmd"))
            .unwrap_or(false)
        {
            return Some(candidate);
        }
        let cmd_sibling = candidate.with_extension("cmd");
        if cmd_sibling.is_file() {
            return Some(cmd_sibling);
        }
        Some(candidate)
    }

    #[cfg(not(windows))]
    {
        Some(candidate)
    }
}

fn find_codex_in_path() -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    #[cfg(windows)]
    let names = ["codex.exe", "codex.cmd", "codex"];
    #[cfg(not(windows))]
    let names = ["codex"];

    for dir in std::env::split_paths(&path_var) {
        for name in names {
            let full = dir.join(name);
            if full.is_file() {
                return Some(full);
            }
        }
    }
    #[cfg(windows)]
    if let Ok(appdata) = std::env::var("APPDATA") {
        let npm_cmd = PathBuf::from(appdata).join("npm").join("codex.cmd");
        if npm_cmd.is_file() {
            return Some(npm_cmd);
        }
    }
    None
}

pub fn validate_lan_ip(ip_str: &str) -> Result<std::net::IpAddr> {
    let ip: std::net::IpAddr = ip_str
        .trim()
        .parse()
        .with_context(|| format!("invalid IP address: {ip_str}"))?;
    if ip.is_loopback() || ip.is_unspecified() {
        bail!("LAN address must be a non-loopback private IP");
    }
    Ok(ip)
}
