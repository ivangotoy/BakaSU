use std::{
    fs, io,
    path::{Path, PathBuf},
};

/// An earlier staged install of a module (`modules_update/<id>`), moved aside while a new install
/// of that module stages into the same dir: a failed install puts it back, a successful one drops it.
pub struct SetAside {
    staged: PathBuf,
    saved: Option<PathBuf>,
}

impl SetAside {
    /// Moves `staged` to `saved` (same filesystem) when it exists; a leftover `saved` goes first.
    pub fn take(staged: &Path, saved: &Path) -> io::Result<Self> {
        if saved.exists() {
            fs::remove_dir_all(saved)?;
        }
        if !staged.is_dir() {
            return Ok(Self {
                staged: staged.to_path_buf(),
                saved: None,
            });
        }
        if let Some(parent) = saved.parent() {
            fs::create_dir_all(parent)?;
        }
        fs::rename(staged, saved)?;
        Ok(Self {
            staged: staged.to_path_buf(),
            saved: Some(saved.to_path_buf()),
        })
    }

    /// The new install failed: its staging goes and the earlier one comes back.
    /// Returns whether an earlier staged install was restored (once; later calls return false).
    pub fn restore(&self) -> bool {
        let Some(saved) = self.saved.as_ref().filter(|saved| saved.is_dir()) else {
            return false;
        };
        let _ = fs::remove_dir_all(&self.staged);
        fs::rename(saved, &self.staged).is_ok()
    }

    /// The new install succeeded: the earlier staged install is dropped.
    pub fn discard(&self) {
        if let Some(saved) = &self.saved {
            let _ = fs::remove_dir_all(saved);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::SetAside;
    use std::fs;

    #[test]
    fn failed_install_gets_the_earlier_staging_back() {
        let dir = tempfile::tempdir().unwrap();
        let staged = dir.path().join("modules_update/m");
        let saved = dir.path().join("ksu/.staged_update/m");
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v2").unwrap();

        let aside = SetAside::take(&staged, &saved).unwrap();
        assert!(!staged.exists());
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v3 partial").unwrap();

        assert!(aside.restore());
        assert_eq!(
            fs::read_to_string(staged.join("module.prop")).unwrap(),
            "version=v2"
        );
        assert!(!saved.exists());
        // a second restore keeps the restored staging
        assert!(!aside.restore());
        assert!(staged.join("module.prop").is_file());
    }

    #[test]
    fn successful_install_drops_the_earlier_staging() {
        let dir = tempfile::tempdir().unwrap();
        let staged = dir.path().join("modules_update/m");
        let saved = dir.path().join("ksu/.staged_update/m");
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v2").unwrap();

        let aside = SetAside::take(&staged, &saved).unwrap();
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v3").unwrap();
        aside.discard();

        assert_eq!(
            fs::read_to_string(staged.join("module.prop")).unwrap(),
            "version=v3"
        );
        assert!(!saved.exists());
    }

    #[test]
    fn without_an_earlier_staging_nothing_is_restored() {
        let dir = tempfile::tempdir().unwrap();
        let staged = dir.path().join("modules_update/m");
        let saved = dir.path().join("ksu/.staged_update/m");
        fs::create_dir_all(&saved).unwrap();

        let aside = SetAside::take(&staged, &saved).unwrap();
        assert!(!saved.exists());
        fs::create_dir_all(&staged).unwrap();

        assert!(!aside.restore());
    }
}
