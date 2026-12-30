//! Refuse what every start would refuse, before it is saved. A missing file passes: it may come back.

use std::{
    fs,
    os::unix::fs::MetadataExt,
    path::{Component, Path},
};

use anyhow::{Context, Result, ensure};

use crate::android::susfs::{
    api::magic::{NEW_UTS_LEN, SUSFS_FAKE_CMDLINE_OR_BOOTCONFIG_SIZE, SUSFS_MAX_LEN_PATHNAME},
    utils::str_to_c_array,
};

pub fn validate_uname(release: &str, version: &str) -> Result<()> {
    str_to_c_array(release, &mut [0; NEW_UTS_LEN + 1])?;
    str_to_c_array(version, &mut [0; NEW_UTS_LEN + 1])
}

// the start stages do not run in the folder the path was typed in
fn ensure_absolute(path: &str) -> Result<()> {
    ensure!(path.starts_with('/'), "Path is not absolute: {path}");
    Ok(())
}

pub fn validate_path(path: &str) -> Result<()> {
    ensure_absolute(path)?;
    str_to_c_array(path, &mut [0; SUSFS_MAX_LEN_PATHNAME])
}

pub fn validate_cmdline_or_bootconfig(path: &str) -> Result<()> {
    if path.is_empty() {
        return Ok(());
    }
    ensure_absolute(path)?;
    ensure!(
        !Path::new(path).exists() || fs::read(path)?.len() < SUSFS_FAKE_CMDLINE_OR_BOOTCONFIG_SIZE,
        "file_size too long: {path}"
    );
    Ok(())
}

/// The kernel gets the resolved path, so only its length counts.
pub fn validate_open_redirect_path(path: &str) -> Result<()> {
    ensure_absolute(path)?;
    if let Ok(resolved) = fs::canonicalize(path) {
        validate_path(resolved.to_str().context("Invalid path!")?)?;
    }
    Ok(())
}

/// For a redirect that comes from outside, its path without links: no app may be able to change the file
/// the others are sent to.
pub fn validate_redirect_source(path: &str) -> Result<()> {
    validate_open_redirect_path(path)?;
    let path = Path::new(path);
    let own = Path::new("/data/adb");
    let there = path
        .ancestors()
        .find(|p| p.symlink_metadata().is_ok())
        .context("Invalid path!")?;
    // elsewhere a card that is put in, or an app, may bring the missing file
    ensure!(there == path || there.starts_with(own), "missing file");
    ensure!(
        fs::canonicalize(there)? == there && !path.components().any(|c| c == Component::ParentDir),
        "link or '..' in the path"
    );
    // the read-only images of the system, and the file that is always empty
    if there.starts_with("/apex") || there == Path::new("/dev/null") {
        return Ok(());
    }
    // the kernel shows names there that apps choose, and shared storage as root's
    ensure!(
        !["/proc", "/sys", "/mnt"]
            .iter()
            .any(|p| there.starts_with(p)),
        "apps can change what is read there"
    );
    // nobody else gets into the private folder of root, whoever owns what was moved there
    let private = there.starts_with(own) && fs::metadata(own)?.mode() & 0o077 == 0;
    for part in if private { own } else { there }.ancestors() {
        // these two belong to the system, apps cannot write there
        if part == Path::new("/") || part == Path::new("/data") {
            continue;
        }
        let meta = fs::metadata(part)?;
        let mode = meta.mode();
        ensure!(
            meta.uid() == 0 && mode & 0o002 == 0 && (mode & 0o020 == 0 || meta.gid() == 0),
            "not only root can change {}",
            part.display()
        );
    }
    Ok(())
}
