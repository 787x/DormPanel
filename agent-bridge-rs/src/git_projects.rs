use anyhow::{Result, bail};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use crate::protocol::{clock, stable};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const GIT_OUTPUT_LIMIT: usize = 256 * 1024;
const GIT_TIMEOUT: Duration = Duration::from_secs(5);

pub fn query_git_project(
    projects: &BTreeMap<String, PathBuf>,
    project_id: &str,
    host_id: &str,
    public_labels: bool,
) -> Result<Option<Value>> {
    let Some(root) = projects.get(project_id) else {
        return Ok(None);
    };
    Ok(Some(inspect_repo(root, host_id, public_labels)?))
}

pub fn inspect_repo(root: &Path, host_id: &str, public_labels: bool) -> Result<Value> {
    if !root.is_dir() {
        bail!("repository unavailable");
    }
    let head = run_git(root, &["rev-parse", "--short=12", "HEAD"]).ok();
    let branch = if public_labels {
        run_git(root, &["symbolic-ref", "--short", "HEAD"]).ok()
    } else {
        None
    };

    let status_out = run_git(root, &["status", "--porcelain=v2", "-z"])?;
    let mut changed = 0i64;
    let mut staged = 0i64;
    let mut untracked = 0i64;
    let mut conflicted = 0i64;
    for entry in status_out.split('\0') {
        if entry.starts_with("? ") {
            untracked += 1;
        } else if entry.starts_with("u ") {
            conflicted += 1;
        } else if entry.starts_with("1 ") || entry.starts_with("2 ") {
            changed += 1;
            if entry.as_bytes().get(2).copied().unwrap_or(b'.') != b'.' {
                staged += 1;
            }
        }
    }

    let mut insertions = 0i64;
    let mut deletions = 0i64;
    let mut binary = 0i64;
    let mut diff_available = false;
    if let Ok(numstat) = run_git(root, &["diff", "--numstat", "HEAD"]) {
        diff_available = true;
        for line in numstat.lines() {
            let mut cols = line.split('\t');
            let Some(a) = cols.next() else { continue };
            let Some(d) = cols.next() else { continue };
            if a == "-" || d == "-" {
                binary += 1;
            } else {
                insertions += a.parse::<i64>().unwrap_or(0);
                deletions += d.parse::<i64>().unwrap_or(0);
            }
        }
    }

    let repo_id = stable(&[host_id, "git", &root.to_string_lossy()]);
    Ok(json!({
        "repositoryId": repo_id,
        "worktreeId": repo_id,
        "checkedAt": clock(),
        "head": head,
        "branch": branch,
        "dirty": changed > 0 || untracked > 0 || conflicted > 0,
        "changed": changed,
        "staged": staged,
        "untracked": untracked,
        "conflicted": conflicted,
        "diffAvailable": diff_available,
        "insertions": if diff_available { json!(insertions) } else { Value::Null },
        "deletions": if diff_available { json!(deletions) } else { Value::Null },
        "binary": if diff_available { json!(binary) } else { Value::Null },
        "verification": "UNKNOWN",
    }))
}

pub fn run_git(root: &Path, args: &[&str]) -> Result<String> {
    let devnull = if cfg!(windows) { "NUL" } else { "/dev/null" };
    let mut cmd = Command::new("git");
    cmd.arg("--no-pager")
        .arg("--no-optional-locks")
        .arg("-c")
        .arg("core.hooksPath=")
        .arg("-c")
        .arg("diff.external=")
        .arg("-c")
        .arg("core.fsmonitor=false")
        .arg("-C")
        .arg(root)
        .args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .env("GIT_CONFIG_NOSYSTEM", "1")
        .env("GIT_CONFIG_GLOBAL", devnull)
        .env("GIT_TERMINAL_PROMPT", "0")
        .env("GIT_OPTIONAL_LOCKS", "0")
        .env("GIT_NO_LAZY_FETCH", "1")
        .env("GIT_LITERAL_PATHSPECS", "1")
        .env("LC_ALL", "C");
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let mut child = cmd.spawn()?;
    let mut stdout = child
        .stdout
        .take()
        .ok_or_else(|| anyhow::anyhow!("missing git stdout"))?;

    let reader_handle = std::thread::spawn(move || -> std::io::Result<(Vec<u8>, bool)> {
        let mut buf = Vec::new();
        let mut limited = stdout.by_ref().take((GIT_OUTPUT_LIMIT + 1) as u64);
        limited.read_to_end(&mut buf)?;
        let exceeded = buf.len() > GIT_OUTPUT_LIMIT;
        Ok((buf, exceeded))
    });

    let deadline = Instant::now() + GIT_TIMEOUT;
    let status = loop {
        if let Some(st) = child.try_wait()? {
            break st;
        }
        if Instant::now() >= deadline {
            let _ = child.kill();
            let _ = child.wait();
            bail!("git timed out");
        }
        std::thread::sleep(Duration::from_millis(15));
    };

    let (buf, exceeded) = reader_handle
        .join()
        .map_err(|_| anyhow::anyhow!("git reader panicked"))??;
    if exceeded {
        bail!("git output exceeded limit");
    }
    if !status.success() {
        bail!("git exited with status {}", status);
    }
    Ok(String::from_utf8_lossy(&buf).trim_end().to_string())
}
