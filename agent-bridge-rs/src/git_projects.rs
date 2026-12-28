use anyhow::{Result, bail};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::process::Command;

use crate::protocol::{clock, stable};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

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
    let mut cmd = Command::new("git");
    cmd.arg("--no-pager")
        .arg("--no-optional-locks")
        .arg("-C")
        .arg(root)
        .args(args)
        .env("GIT_TERMINAL_PROMPT", "0")
        .env("GIT_OPTIONAL_LOCKS", "0")
        .env("LC_ALL", "C");
    #[cfg(windows)]
    cmd.creation_flags(CREATE_NO_WINDOW);

    let out = cmd.output()?;
    if !out.status.success() {
        bail!("git exited with status {}", out.status);
    }
    Ok(String::from_utf8_lossy(&out.stdout).trim_end().to_string())
}
