use anyhow::{Result, bail};
use serde_json::{Value, json};
use std::path::Path;

use crate::git_projects::{inspect_repo, run_git};

pub const DIFF_LIMIT: usize = 64 * 1024;

pub fn inspect_workspace(
    root: &Path,
    host_id: &str,
    public_labels: bool,
    want_diff: bool,
    allow_diff: bool,
    diff_paths: &[String],
) -> Result<Value> {
    let mut info = inspect_repo(root, host_id, public_labels)?;
    if want_diff {
        if !allow_diff {
            bail!("diff_not_authorized");
        }
        let mut args: Vec<&str> = vec!["diff", "HEAD"];
        if !diff_paths.is_empty() {
            args.push("--");
            for p in diff_paths {
                args.push(p.as_str());
            }
        }
        let mut text = run_git(root, &args).unwrap_or_default();
        let truncated = text.len() > DIFF_LIMIT;
        if truncated {
            let mut end = DIFF_LIMIT;
            while !text.is_char_boundary(end) && end > 0 {
                end -= 1;
            }
            text.truncate(end);
        }
        if let Some(obj) = info.as_object_mut() {
            obj.insert("diff".into(), json!(text));
            obj.insert("diffTruncated".into(), json!(truncated));
        }
    }
    Ok(info)
}

pub fn create_worktree(repo_root: &Path, worktrees_root: &Path, name: &str, base: &str) -> Result<std::path::PathBuf> {
    std::fs::create_dir_all(worktrees_root)?;
    let target = worktrees_root.join(name);
    if target.exists() {
        bail!("worktree target already exists");
    }
    let target_str = target.to_string_lossy().into_owned();
    let branch = format!("dormpanel/{name}");
    run_git(repo_root, &["worktree", "add", "-b", &branch, &target_str, base])?;
    Ok(target)
}

pub fn remove_worktree(repo_root: &Path, target: &Path) -> Result<()> {
    let target_str = target.to_string_lossy().into_owned();
    run_git(repo_root, &["worktree", "remove", "--force", &target_str])?;
    Ok(())
}
