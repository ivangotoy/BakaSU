use crate::android::susfs::{
    api::features::validate,
    config::model::{Config, OpenRedirectItem, SusKstatItem, SusKstatStatically, SusPathItem},
    enums::{SusKstatType, UidScheme},
    macros::ensure_path_exists,
};
use anyhow::Result;
use std::{fs, mem::take, path::Path};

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

    /// For a config that comes from outside: leaves out what no start could apply, so that it does
    /// not cost the other settings, and redirects to files that an app can change. Returns what was left out.
    pub fn drop_unusable(&mut self) -> Vec<anyhow::Error> {
        let mut dropped = Vec::new();
        let mut usable = |path: &mut String, check: fn(&str) -> Result<()>| {
            // earlier versions saved relative paths; the starts run in `/`
            let from_root = format!("/{path}");
            if !path.is_empty() && !path.starts_with('/') && Path::new(&from_root).exists() {
                *path = from_root;
            }
            check(path)
                .map_err(|e| dropped.push(e.context(path.clone())))
                .is_ok()
        };

        if !usable(
            &mut self.cmdline_or_bootconfig,
            validate::validate_cmdline_or_bootconfig,
        ) {
            self.cmdline_or_bootconfig.clear();
        }
        self.sus_path = take(&mut self.sus_path)
            .into_iter()
            .filter_map(|mut i| usable(&mut i.path, validate::validate_path).then_some(i))
            .collect();
        self.sus_kstat = take(&mut self.sus_kstat)
            .into_iter()
            .filter_map(|mut i| usable(&mut i.path, validate::validate_path).then_some(i))
            .collect();
        self.sus_map = take(&mut self.sus_map)
            .into_iter()
            .filter_map(|mut path| usable(&mut path, validate::validate_path).then_some(path))
            .collect();
        self.open_redirect = take(&mut self.open_redirect)
            .into_iter()
            .filter_map(|mut i| {
                // without links: whoever owns one could point it elsewhere later
                if !i.redirected_path.is_empty()
                    && let Ok(real) = fs::canonicalize(Path::new("/").join(&i.redirected_path))
                {
                    i.redirected_path = real.to_string_lossy().into_owned();
                }
                (usable(&mut i.target_path, validate::validate_open_redirect_path)
                    && usable(&mut i.redirected_path, validate::validate_redirect_source))
                .then_some(i)
            })
            .collect();
        if let Err(e) = validate::validate_uname(&self.uname.release, &self.uname.version) {
            dropped.push(e.context("uname"));
            self.uname = Self::default().uname;
        }
        dropped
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

    // this test does not run as root, so its own files stand for those of an app
    #[test]
    fn leaves_redirects_to_files_others_can_change_out_of_a_config_from_outside() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("file");
        fs::write(&file, "").unwrap();
        std::os::unix::fs::symlink("nowhere", dir.path().join("link")).unwrap();
        let dir = dir.path().to_str().unwrap();

        for (i, path) in [
            String::new(),
            "/proc/version".to_string(),
            format!("{dir}/file"),
            format!("{dir}/not/there/now"),
            format!("{dir}/link"),
            format!("/not/there/now/../../..{dir}/file"),
        ]
        .into_iter()
        .enumerate()
        {
            let mut config = Config::default();
            config.open_redirect.insert(super::OpenRedirectItem {
                target_path: "/data/adb/ksud".to_string(),
                redirected_path: path.clone(),
                uid_scheme: [super::UidScheme::NonApp, super::UidScheme::UnmountedApp][i % 2],
            });

            let dropped = config.drop_unusable();

            assert!(config.open_redirect.is_empty(), "{path}");
            assert_eq!(dropped.len(), 1, "{dropped:?}");
        }
    }

    #[test]
    fn leaves_only_unusable_values_out_of_a_config_from_outside() {
        let dir = tempfile::tempdir().unwrap();
        let file = dir.path().join("file");
        fs::write(&file, "").unwrap();
        let file = file.to_str().unwrap();
        let long = format!("/{}", "x".repeat(300));

        let mut config = Config::default();
        config.logging = true;
        config.uname.release = "a".repeat(65);
        config.cmdline_or_bootconfig = "no/such/file".to_string();
        // saved in `/`, where the starts run too
        config.sus_map.insert(file[1..].to_string());
        config.sus_map.insert("/not/there/now".to_string());
        config.sus_map.insert(long.clone());
        config.sus_map.insert(String::new());

        let dropped = config.drop_unusable();

        assert_eq!(dropped.len(), 4, "{dropped:?}");
        assert!(dropped.iter().any(|e| format!("{e:#}").contains(&long)));
        assert!(config.logging);
        assert_eq!(config.uname.release, "default");
        assert_eq!(config.cmdline_or_bootconfig, "");
        let kept = [file.to_string(), "/not/there/now".to_string()];
        assert_eq!(config.sus_map, kept.into());
        assert!(config.drop_unusable().is_empty());
    }
}
