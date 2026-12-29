use crate::android::susfs::{
    api::features::validate,
    config::model::{Config, OpenRedirectItem, SusKstatItem, SusKstatStatically, SusPathItem},
    enums::{SusKstatType, UidScheme},
    macros::ensure_path_exists,
};
use anyhow::Result;

impl Config {
    pub fn set_priority_uid_filter(&mut self, apps: &str) -> Result<&mut Self> {
        crate::android::susfs::api::features::package_list::validate_app_strings(apps)?;
        self.priority_uid_filter = apps
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect();
        Ok(self)
    }

    pub fn set_sus_path_uid_filter(&mut self, apps: &str) -> Result<&mut Self> {
        crate::android::susfs::api::features::package_list::validate_app_strings(apps)?;
        self.sus_path_uid_filter = apps
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
            .collect();
        Ok(self)
    }

    pub fn set_enabled(&mut self, enabled: bool) -> &mut Self {
        self.enabled = enabled;
        self
    }

    pub fn set_cmdline_or_bootconfig(&mut self, path: &str) -> Result<&mut Self> {
        if !path.is_empty() {
            ensure_path_exists!(path);
            validate::validate_cmdline_or_bootconfig(path)?;
        }
        self.cmdline_or_bootconfig = path.to_string();
        Ok(self)
    }

    pub fn set_avc_log_spoofing(&mut self, enabled: bool) -> &mut Self {
        self.avc_log_spoofing = enabled;
        self
    }

    pub fn set_logging(&mut self, enabled: bool) -> &mut Self {
        self.logging = enabled;
        self
    }

    pub fn set_hide_sus_mnts_for_non_su_procs(&mut self, enabled: bool) -> &mut Self {
        self.hide_sus_mnts_for_non_su_procs = enabled;
        self
    }

    pub fn set_uname(&mut self, release: &str, version: &str) -> Result<&mut Self> {
        validate::validate_uname(release, version)?;
        self.uname.version = version.to_string();
        self.uname.release = release.to_string();

        Ok(self)
    }

    pub fn add_sus_path(&mut self, path: &str, is_loop: bool) -> Result<&mut Self> {
        ensure_path_exists!(path);
        validate::validate_path(path)?;
        self.sus_path.replace(SusPathItem {
            path: path.to_string(),
            is_loop,
        });
        Ok(self)
    }

    pub fn remove_sus_path(&mut self, path: &str) -> &mut Self {
        self.sus_path.remove(path);
        self
    }

    pub fn add_sus_kstat(&mut self, path: &str, full_clone: bool) -> Result<&mut Self> {
        ensure_path_exists!(path);
        validate::validate_path(path)?;
        self.sus_kstat.replace(SusKstatItem {
            path: path.to_string(),
            spoof_type: if full_clone {
                SusKstatType::FullClone
            } else {
                SusKstatType::Normal
            },
            statically: None,
        });
        Ok(self)
    }

    #[allow(clippy::too_many_arguments)]
    pub fn add_sus_kstat_statically(
        &mut self,
        path: &str,
        ino: Option<i64>,
        dev: Option<i64>,
        nlink: Option<i64>,
        size: Option<i64>,
        atime: Option<i64>,
        atime_nsec: Option<i64>,
        mtime: Option<i64>,
        mtime_nsec: Option<i64>,
        ctime: Option<i64>,
        ctime_nsec: Option<i64>,
        blocks: Option<i64>,
        blksize: Option<i64>,
    ) -> Result<&mut Self> {
        ensure_path_exists!(path);
        validate::validate_path(path)?;
        self.sus_kstat.replace(SusKstatItem {
            path: path.to_string(),
            spoof_type: SusKstatType::Statically,
            statically: Some(SusKstatStatically {
                ino,
                dev,
                nlink,
                size,
                atime,
                atime_nsec,
                mtime,
                mtime_nsec,
                ctime,
                ctime_nsec,
                blocks,
                blksize,
            }),
        });
        Ok(self)
    }

    pub fn remove_sus_kstat(&mut self, path: &str) -> &mut Self {
        self.sus_kstat.remove(path);
        self
    }

    pub fn add_open_redirect(
        &mut self,
        target_path: &str,
        redirected_path: &str,
        uid_scheme: &UidScheme,
    ) -> Result<&mut Self> {
        ensure_path_exists!(target_path);
        ensure_path_exists!(redirected_path);
        validate::validate_open_redirect_path(target_path)?;
        validate::validate_open_redirect_path(redirected_path)?;
        self.open_redirect.replace(OpenRedirectItem {
            target_path: target_path.to_string(),
            redirected_path: redirected_path.to_string(),
            uid_scheme: *uid_scheme,
        });
        Ok(self)
    }

    pub fn remove_open_redirect(&mut self, target_path: &str) -> &mut Self {
        self.open_redirect.remove(target_path);
        self
    }

    pub fn add_sus_map(&mut self, path: &str) -> Result<&mut Self> {
        ensure_path_exists!(path);
        validate::validate_path(path)?;
        self.sus_map.insert(path.to_string());
        Ok(self)
    }

    pub fn remove_sus_map(&mut self, path: &str) -> &mut Self {
        self.sus_map.remove(path);
        self
    }

    /// The checks of the setters for a config that comes from outside
    pub fn validate(&self) -> Result<()> {
        validate::validate_uname(&self.uname.release, &self.uname.version)?;
        validate::validate_cmdline_or_bootconfig(&self.cmdline_or_bootconfig)?;
        for path in (self.sus_path.iter().map(|i| &i.path))
            .chain(self.sus_kstat.iter().map(|i| &i.path))
            .chain(&self.sus_map)
        {
            validate::validate_path(path)?;
        }
        for item in &self.open_redirect {
            validate::validate_open_redirect_path(&item.target_path)?;
            validate::validate_open_redirect_path(&item.redirected_path)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::Config;
    use std::fs;

    // the kernel takes 64 bytes for each field, whatever the letters
    #[test]
    fn accepts_a_uname_that_just_fits() {
        for value in ["default".to_string(), "a".repeat(64), "é".repeat(32)] {
            let mut config = Config::default();
            assert!(config.set_uname(&value, &value).is_ok(), "{value}");
            assert_eq!(config.uname.release, value);
            assert_eq!(config.uname.version, value);
        }
    }

    #[test]
    fn accepts_a_cmdline_file_that_just_fits() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("cmdline");
        fs::write(&path, vec![b'c'; 8191]).unwrap();
        let path = path.to_str().unwrap();

        let mut config = Config::default();
        assert!(config.set_cmdline_or_bootconfig(path).is_ok());
        assert_eq!(config.cmdline_or_bootconfig, path);
        assert!(config.set_cmdline_or_bootconfig("").is_ok());
        assert_eq!(config.cmdline_or_bootconfig, "");
    }
}
