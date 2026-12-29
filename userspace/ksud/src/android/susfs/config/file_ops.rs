use crate::{
    android::susfs::config::model::{CURRENT_VERSION, Config, VersionProbe},
    defs::SUSFS_CONFIG,
};
use anyhow::{Result, bail};
use std::{
    fs::{File, Permissions, create_dir_all, set_permissions},
    io::{BufReader, Seek, SeekFrom, Write},
    os::unix::fs::PermissionsExt,
    path::Path,
};
use tempfile::NamedTempFile;

impl Config {
    pub fn read() -> Result<Self> {
        Self::read_from(SUSFS_CONFIG)
    }

    pub fn read_from(path: impl AsRef<Path>) -> Result<Self> {
        let file = File::open(path)?;
        let mut reader = BufReader::new(file);

        // 1. Parse the version
        let probe: VersionProbe = serde_json::from_reader(&mut reader)?;

        // 2. Check the version
        if probe.version != CURRENT_VERSION {
            bail!("Incompatible SUSFS config version: {}", probe.version);
        }

        // 3. Extract and rewind the file
        let mut file = reader.into_inner();
        file.seek(SeekFrom::Start(0))?;

        // 4. Rewrap BufReader and parse entire structure
        let reader = BufReader::new(file);
        let config: Self = serde_json::from_reader(reader)?;

        Ok(config)
    }

    pub fn read_or_default() -> Self {
        Self::read().unwrap_or_default()
    }

    pub fn save(&self) -> Result<()> {
        let target_path = Path::new(SUSFS_CONFIG);

        // 1. Ensure the directory exists
        if let Some(parent) = target_path.parent() {
            create_dir_all(parent)?;
        }

        // 2. Create a NamedTempFile in the same directory as the target file
        let target_dir = target_path.parent().unwrap_or_else(|| Path::new("."));
        let mut temp_file = NamedTempFile::new_in(target_dir)?;

        // 3. Serialize the config into the temp file
        serde_json::to_writer_pretty(&mut temp_file, self)?;
        temp_file.flush()?;

        // 4. Set permissions
        set_permissions(temp_file.path(), Permissions::from_mode(0o600))?;

        // 5. Sync to disk
        temp_file.as_file().sync_all()?;

        // 6. Persist & replace original file
        temp_file.persist(target_path)?;

        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::Config;
    use std::fs;

    const SAVED: &str = r#"{
        "version": 2,
        "cmdline_or_bootconfig": "",
        "avc_log_spoofing": false,
        "logging": true,
        "hide_sus_mnts_for_non_su_procs": false,
        "uname": {"version": "default", "release": "RELEASE"},
        "sus_path": [],
        "sus_kstat": [{"path": "file", "spoof_type": "Normal", "statically": null}],
        "open_redirect": [],
        "sus_map": ["/system/lib64/libc.so"]
    }"#;

    // an earlier version saved values that cannot be applied: they must not cost the other settings
    #[test]
    fn reads_saved_values_that_cannot_be_applied() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("susfs.json");
        let release = "a".repeat(65);
        fs::write(&path, SAVED.replace("RELEASE", &release)).unwrap();

        let config = Config::read_from(&path).unwrap();

        assert_eq!(config.uname.release, release);
        assert!(config.sus_kstat.contains("file"));
        assert!(config.sus_map.contains("/system/lib64/libc.so"));
        assert!(config.logging);
        // fields that came later
        assert!(config.enabled);
        assert!(config.priority_uid_filter.is_empty() && config.sus_path_uid_filter.is_empty());
    }

    #[test]
    fn refuses_a_damaged_or_incompatible_file() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("susfs.json");
        assert!(Config::read_from(&path).is_err());

        for damaged in [
            "",
            &SAVED[..SAVED.len() / 2],
            &SAVED[..SAVED.len() - 1],
            &SAVED.replace("\"version\": 2", "\"version\": 1"),
        ] {
            fs::write(&path, damaged).unwrap();
            assert!(Config::read_from(&path).is_err(), "{damaged}");
        }
    }
}
