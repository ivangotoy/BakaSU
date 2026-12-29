//! Refuse what every start would refuse, before it is saved. A missing file passes: it may come back.

use std::{fs, path::Path};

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
