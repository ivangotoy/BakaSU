use std::{
    fs::{File, OpenOptions, TryLockError},
    io,
    os::unix::fs::OpenOptionsExt,
    path::Path,
};

/// Takes an exclusive, non-blocking flock on `path` (created 0600 if missing).
/// Returns `None` when another process holds it; the lock lasts until the returned file is dropped.
pub fn try_lock_exclusive(path: &Path) -> io::Result<Option<File>> {
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path)?;
    match file.try_lock() {
        Ok(()) => Ok(Some(file)),
        Err(TryLockError::WouldBlock) => Ok(None),
        Err(TryLockError::Error(e)) => Err(e),
    }
}

/// The module install lock (`path`) for a soft reboot, which makes every staged module update
/// live: held, no install can start until the returned file is dropped; an install that holds
/// it now is refused, because its partial staging would go live.
pub fn lock_for_soft_reboot(path: &Path) -> anyhow::Result<File> {
    use anyhow::Context;
    try_lock_exclusive(path)
        .with_context(|| format!("failed to lock {}", path.display()))?
        .context("a module install is running; soft reboot refused, retry when it has finished")
}

/// Takes an exclusive flock on `path` (created 0600 with its directory if missing), waiting for
/// another holder: read-modify-write updates by concurrent ksud processes run one after the other.
/// The lock lasts until the returned file is dropped.
pub fn lock_exclusive(path: &Path) -> io::Result<File> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path)?;
    file.lock()?;
    Ok(file)
}

#[cfg(test)]
mod tests {
    use super::{lock_exclusive, lock_for_soft_reboot, try_lock_exclusive};
    use std::{fs, io::Write, path::Path, thread, time::Duration};

    #[test]
    fn second_lock_is_busy_until_the_first_is_dropped() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(".module_install.lock");

        let first = try_lock_exclusive(&path).unwrap();
        assert!(first.is_some());
        assert!(try_lock_exclusive(&path).unwrap().is_none());

        drop(first);
        assert!(try_lock_exclusive(&path).unwrap().is_some());
    }

    // a soft reboot during a module install would make its partial staging live: refused while
    // the install holds the lock; otherwise it holds the lock, so no install starts meanwhile
    #[test]
    fn soft_reboot_is_refused_during_an_install_and_keeps_installs_out() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join(".module_install.lock");

        let install = try_lock_exclusive(&path).unwrap();
        assert!(install.is_some());
        let refused = lock_for_soft_reboot(&path).unwrap_err().to_string();
        assert!(
            refused.contains("a module install is running; soft reboot refused"),
            "{refused}"
        );

        drop(install);
        let soft_reboot = lock_for_soft_reboot(&path).unwrap();
        assert!(try_lock_exclusive(&path).unwrap().is_none());
        drop(soft_reboot);
        assert!(try_lock_exclusive(&path).unwrap().is_some());
    }

    // two processes regenerate one output through the same fixed temp file (create, write, rename):
    // under the lock the output is one whole rewrite, never a mix of both
    #[test]
    fn rewrites_through_one_temp_file_stay_whole_under_the_lock() {
        let dir = tempfile::tempdir().unwrap();
        let lock = dir.path().join("ksu/.preinit.lock");
        let (tmp, out) = (
            dir.path().join(".modules.rc.tmp"),
            dir.path().join("modules.rc"),
        );
        let rewrite = |line: &'static str| {
            let (lock, tmp, out) = (lock.clone(), tmp.clone(), out.clone());
            thread::spawn(move || {
                let _lock = lock_exclusive(&lock).unwrap();
                let mut file = fs::File::create(&tmp).unwrap();
                for _ in 0..20 {
                    file.write_all(line.as_bytes()).unwrap();
                    thread::sleep(Duration::from_millis(2));
                }
                fs::rename(&tmp, &out).unwrap();
            })
        };
        let (a, b) = (rewrite("a\n"), rewrite("b\n"));
        a.join().unwrap();
        b.join().unwrap();

        let content = fs::read_to_string(&out).unwrap();
        assert!(
            content == "a\n".repeat(20) || content == "b\n".repeat(20),
            "{content:?}"
        );
        assert!(!Path::new(&tmp).exists());
    }

    // two module scripts add an entry to one config at once (read, change, write back): under the
    // lock both entries are kept
    #[test]
    fn concurrent_config_writers_keep_both_entries_under_the_lock() {
        let dir = tempfile::tempdir().unwrap();
        let lock = dir.path().join("ksu/.umount.lock");
        let config = dir.path().join(".umount");
        fs::write(&config, "").unwrap();
        let add = |entry: &'static str| {
            let (lock, config) = (lock.clone(), config.clone());
            thread::spawn(move || {
                let _lock = lock_exclusive(&lock).unwrap();
                let mut paths: Vec<String> = fs::read_to_string(&config)
                    .unwrap()
                    .lines()
                    .map(str::to_string)
                    .collect();
                thread::sleep(Duration::from_millis(50));
                paths.push(entry.to_string());
                paths.sort();
                fs::write(&config, paths.join("\n")).unwrap();
            })
        };
        let (a, b) = (add("/system/a"), add("/vendor/b"));
        a.join().unwrap();
        b.join().unwrap();

        assert_eq!(fs::read_to_string(&config).unwrap(), "/system/a\n/vendor/b");
    }
}
