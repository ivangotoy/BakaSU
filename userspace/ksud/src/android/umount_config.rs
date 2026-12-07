use std::{collections::HashMap, fs, io::Write, path::Path};

use anyhow::{Context, Result};
use log::{info, warn};
use serde::{Deserialize, Serialize};

use crate::{
    android::ksucalls,
    defs::{self, MountInfo},
};

#[derive(Serialize, Default, Deserialize)]
struct Config {
    paths: HashMap<String, u32>,
}

// two module scripts adding entries at once would both start from the same config and one entry
// would be lost: every command that reads or writes the config holds this lock
fn lock_config() -> Result<fs::File> {
    crate::file_lock::lock_exclusive(Path::new(defs::UMOUNT_CONFIG_LOCK_PATH))
        .context("Failed to lock the umount config")
}

// a config that does not parse is an error and is left as is: defaults written over it would drop every entry
fn read_config() -> Result<Config> {
    ensure_config()?;
    let content = fs::read_to_string(defs::UMOUNT_CONFIG_PATH)?;
    serde_json::from_str(&content)
        .with_context(|| format!("{} does not parse", defs::UMOUNT_CONFIG_PATH))
}

fn write_config(config: &Config) -> Result<()> {
    let content = serde_json::to_string_pretty(config)?;
    write_replace(&content)
}

/// Replace the config file atomically: an interrupted write never leaves a truncated file.
fn write_replace(content: &str) -> Result<()> {
    let path = Path::new(defs::UMOUNT_CONFIG_PATH);
    let mut temp = tempfile::NamedTempFile::new_in(path.parent().unwrap_or(Path::new(".")))?;
    temp.write_all(content.as_bytes())?;
    temp.as_file().sync_all()?;
    temp.persist(path)?;
    Ok(())
}

pub fn load_umount_config() -> Result<()> {
    let json_raw = {
        let _lock = lock_config()?;
        read_config()?
    };
    let mut count = 0;

    for (path, flags) in json_raw.paths {
        // one refused entry must not keep the others out of the umount list
        if let Err(e) = ksucalls::umount_list_add(path.as_str(), flags) {
            warn!("umount entry {path} not added: {e}");
            continue;
        }
        count += 1;
    }
    info!("Loaded {count} umount entries from config");
    Ok(())
}

pub fn list_umount() -> Result<()> {
    let _lock = lock_config()?;
    // the manager reads this output: a config that does not parse lists as empty, as before
    let json_raw = match read_config() {
        Ok(config) => config,
        Err(e) if e.downcast_ref::<serde_json::Error>().is_some() => {
            warn!("{e:#}");
            Config::default()
        }
        Err(e) => return Err(e),
    };

    let output: Vec<MountInfo> = json_raw
        .paths
        .into_iter()
        .map(|(path, flags)| MountInfo { path, flags })
        .collect();

    let json_output = serde_json::to_string(&output)?;
    println!("{json_output}");

    Ok(())
}

pub fn add_umount(target_path: &str, flags: u32) -> Result<()> {
    let _lock = lock_config()?;
    let mut json_raw = read_config()?;
    json_raw.paths.insert(target_path.to_string(), flags);
    write_config(&json_raw)
}

pub fn del_umount(target_path: &str) -> Result<()> {
    let _lock = lock_config()?;
    let mut json_raw = read_config()?;
    if json_raw.paths.remove(target_path).is_some() {
        write_config(&json_raw)?;
    }
    Ok(())
}

pub fn wipe_umount() -> Result<()> {
    let _lock = lock_config()?;
    // clearing needs nothing from the old config, so it also replaces one that does not parse
    write_config(&Config::default())
}

fn ensure_config() -> Result<()> {
    let path = Path::new(defs::UMOUNT_CONFIG_PATH);

    if !path.exists() {
        let content = serde_json::to_string_pretty(&Config::default())?;
        write_replace(&content)?;
        return Ok(());
    }

    let buf = fs::read_to_string(path)?;
    if buf.trim().is_empty() {
        let content = serde_json::to_string_pretty(&Config::default())?;
        write_replace(&content)?;
    }

    Ok(())
}
