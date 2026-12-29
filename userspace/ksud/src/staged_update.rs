use std::{
    fs::{self, File, OpenOptions, TryLockError},
    io,
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
};

/// An earlier staged install of a module (`modules_update/<id>`), moved aside while a new install
/// of that module stages into the same dir: a failed install puts it back, a successful one drops it.
///
/// While the install runs, a trace file next to the set-aside dir (`.<id>.install`; module ids
/// start with a letter) is kept locked. An install that was killed leaves the trace unlocked: its
/// partial staging is undone by the next install of the module or by [`undo_killed_installs`] at
/// boot, before the staging could go live.
pub struct SetAside {
    staged: PathBuf,
    saved: Option<PathBuf>,
    trace: PathBuf,
    _lock: File,
}

fn trace_path(saved: &Path) -> io::Result<PathBuf> {
    match (saved.parent(), saved.file_name()) {
        (Some(parent), Some(name)) => {
            let mut trace = std::ffi::OsString::from(".");
            trace.push(name);
            trace.push(".install");
            Ok(parent.join(trace))
        }
        _ => Err(io::Error::other(format!(
            "bad set-aside path {}",
            saved.display()
        ))),
    }
}

enum Trace {
    Locked(File),
    /// locked by the install that holds it: still running
    Busy,
    /// not there (any more)
    Missing,
}

/// Opens `trace` (a new one, 0600, with `create_new`) and takes its lock without waiting.
fn lock_trace(trace: &Path, create_new: bool) -> io::Result<Trace> {
    let file = match OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(create_new)
        .mode(0o600)
        .open(trace)
    {
        Ok(file) => file,
        Err(e) if !create_new && e.kind() == io::ErrorKind::NotFound => return Ok(Trace::Missing),
        Err(e) => return Err(e),
    };
    match file.try_lock() {
        Ok(()) => Ok(Trace::Locked(file)),
        Err(TryLockError::WouldBlock) => Ok(Trace::Busy),
        Err(TryLockError::Error(e)) => Err(e),
    }
}

/// Undoes a killed install: its partial `staged` goes and the earlier staging it had set aside
/// comes back. Without a staging dir the install may have ended in a hot install that is live
/// now: an older staging is then dropped, never brought back over it. Returns whether an earlier
/// staging was restored.
fn undo_killed(staged: &Path, saved: &Path) -> io::Result<bool> {
    let staging = staged.exists();
    if staging {
        fs::remove_dir_all(staged)?;
    }
    if saved.is_dir() {
        if staging {
            fs::rename(saved, staged)?;
            return Ok(true);
        }
        fs::remove_dir_all(saved)?;
    }
    Ok(false)
}

fn busy(staged: &Path) -> io::Error {
    io::Error::other(format!(
        "another install of {} is running",
        staged.display()
    ))
}

impl SetAside {
    /// Moves `staged` to `saved` (same filesystem) when it exists; a leftover `saved` goes first.
    /// A killed earlier install of the module (its trace left behind) is undone first.
    pub fn take(staged: &Path, saved: &Path) -> io::Result<Self> {
        let trace = trace_path(saved)?;
        if let Some(parent) = saved.parent() {
            fs::create_dir_all(parent)?;
        }
        // without a trace: the rest of a dropped staging, which a new trace would bring back
        if !trace.exists() && saved.exists() {
            fs::remove_dir_all(saved)?;
        }
        // a trace that is already there was left by a killed install
        let (lock, killed) = match lock_trace(&trace, true) {
            Ok(Trace::Locked(lock)) => (lock, false),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
                match lock_trace(&trace, false)? {
                    Trace::Locked(lock) => (lock, true),
                    Trace::Busy | Trace::Missing => return Err(busy(staged)),
                }
            }
            Ok(Trace::Busy | Trace::Missing) => return Err(busy(staged)),
            Err(e) => return Err(e),
        };
        // an undo that fails keeps the trace: the next boot or install undoes it again
        if killed {
            undo_killed(staged, saved)?;
        }
        let set_aside = || -> io::Result<Option<PathBuf>> {
            if !staged.is_dir() {
                return Ok(None);
            }
            fs::rename(staged, saved)?;
            Ok(Some(saved.to_path_buf()))
        };
        match set_aside() {
            Ok(saved) => Ok(Self {
                staged: staged.to_path_buf(),
                saved,
                trace,
                _lock: lock,
            }),
            // nothing was set aside: the staging in place is not a killed install's
            Err(e) => {
                let _ = fs::remove_file(&trace);
                Err(e)
            }
        }
    }

    /// The new install failed: its staging goes and the earlier one comes back.
    /// Returns whether an earlier staged install was restored (once; later calls return false).
    pub fn restore(&self) -> bool {
        let restored = match self.saved.as_ref().filter(|saved| saved.is_dir()) {
            Some(saved) => {
                let _ = fs::remove_dir_all(&self.staged);
                fs::rename(saved, &self.staged).is_ok()
            }
            None => false,
        };
        let _ = fs::remove_file(&self.trace);
        restored
    }

    /// The new install succeeded: the earlier staged install is dropped. The trace goes first and
    /// for good: with it, a cut from here on would undo the complete new install.
    pub fn discard(&self) {
        let _ = fs::remove_file(&self.trace);
        if let Some(parent) = self.trace.parent() {
            let _ = File::open(parent).and_then(|dir| dir.sync_all());
        }
        if let Some(saved) = &self.saved {
            let _ = fs::remove_dir_all(saved);
        }
    }
}

/// Whether the install that sets the module's earlier staging aside in `saved` was killed or still
/// runs.
pub fn is_unfinished(saved: &Path) -> bool {
    trace_path(saved).is_ok_and(|trace| trace.exists())
}

/// What [`undo_killed_installs`] did for one module id.
#[derive(Debug)]
pub enum KilledInstall {
    /// partial staging removed; `true`: the earlier staging it had set aside is back
    Undone(bool),
    /// the install is still running: its staging must not be applied now
    Running,
    /// the staging could not be undone: it must not be applied
    Failed(io::Error),
}

/// Before staged updates are applied (`update_dir`/<id>): every install that set its earlier
/// staging aside in `saved_dir` and was killed before it finished is undone. A set-aside staging
/// without a trace is the rest of one that a finished install was dropping: it goes too.
pub fn undo_killed_installs(update_dir: &Path, saved_dir: &Path) -> Vec<(String, KilledInstall)> {
    let Ok(entries) = fs::read_dir(saved_dir) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in entries.flatten() {
        let name = entry.file_name();
        let saved = entry.path();
        if saved.is_dir() && !is_unfinished(&saved) {
            let _ = fs::remove_dir_all(&saved);
            continue;
        }
        let Some(id) = name
            .to_str()
            .and_then(|n| n.strip_prefix('.'))
            .and_then(|n| n.strip_suffix(".install"))
            .filter(|id| id.starts_with(|c: char| c.is_ascii_alphabetic()))
        else {
            continue;
        };
        if let Some(result) = undo_killed_install(update_dir, saved_dir, id) {
            out.push((id.to_string(), result));
        }
    }
    out
}

/// The install of `id` if it left a trace: `None` when there is none (any more), e.g. an
/// install that finished since the trace was listed; its staging is then left as it is.
fn undo_killed_install(update_dir: &Path, saved_dir: &Path, id: &str) -> Option<KilledInstall> {
    let trace = saved_dir.join(format!(".{id}.install"));
    Some(match lock_trace(&trace, false) {
        Ok(Trace::Missing) => return None,
        Ok(Trace::Busy) => KilledInstall::Running,
        Ok(Trace::Locked(_lock)) => match undo_killed(&update_dir.join(id), &saved_dir.join(id)) {
            Ok(restored) => {
                let _ = fs::remove_file(&trace);
                KilledInstall::Undone(restored)
            }
            Err(e) => KilledInstall::Failed(e),
        },
        Err(e) => KilledInstall::Failed(e),
    })
}

#[cfg(test)]
mod tests {
    use super::{
        KilledInstall, SetAside, is_unfinished, undo_killed_install, undo_killed_installs,
    };
    use std::{fs, path::Path};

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

    // an install killed while it staged v3 (no restore, no discard): the retry that fails too
    // must bring back the good v2 staging, never the killed install's partial one
    #[test]
    fn retry_after_a_killed_install_keeps_the_earlier_staging() {
        let dir = tempfile::tempdir().unwrap();
        let staged = dir.path().join("modules_update/m");
        let saved = dir.path().join("ksu/.staged_update/m");
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v2").unwrap();

        let killed = SetAside::take(&staged, &saved).unwrap();
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v3 partial").unwrap();
        drop(killed);

        let retry = SetAside::take(&staged, &saved).unwrap();
        fs::create_dir_all(&staged).unwrap();
        fs::write(staged.join("module.prop"), "version=v4 partial").unwrap();
        assert!(retry.restore());
        assert_eq!(
            fs::read_to_string(staged.join("module.prop")).unwrap(),
            "version=v2"
        );
    }

    // a take that fails (here: a stale set-aside dir that cannot be removed) leaves no trace:
    // the staging it left in place is never undone as a killed install's
    #[test]
    fn failed_take_leaves_the_staging_alone() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v2").unwrap();
        fs::create_dir_all(saved_dir.join("m/locked")).unwrap();
        fs::write(saved_dir.join("m/locked/f"), "").unwrap();
        fs::set_permissions(
            saved_dir.join("m/locked"),
            fs::Permissions::from_mode(0o555),
        )
        .unwrap();
        if fs::remove_file(saved_dir.join("m/locked/f")).is_ok() {
            return; // root ignores the mode: nothing to test here
        }

        assert!(SetAside::take(&update.join("m"), &saved_dir.join("m")).is_err());
        let undone = undo_killed_installs(&update, &saved_dir);
        fs::set_permissions(
            saved_dir.join("m/locked"),
            fs::Permissions::from_mode(0o755),
        )
        .unwrap();
        assert!(undone.is_empty(), "{undone:?}");
        assert_eq!(
            fs::read_to_string(update.join("m/module.prop")).unwrap(),
            "version=v2"
        );
    }

    // killed after a hot install had moved its staging over the live module: the update staged
    // before it is older than what is live now and must not come back
    #[test]
    fn older_staging_is_dropped_after_a_killed_hot_install() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        let live = dir.path().join("modules/m");
        fs::create_dir_all(live.parent().unwrap()).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v2").unwrap();

        let killed = SetAside::take(&update.join("m"), &saved_dir.join("m")).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v3").unwrap();
        fs::rename(update.join("m"), &live).unwrap();
        drop(killed);

        let undone = undo_killed_installs(&update, &saved_dir);
        assert!(
            matches!(undone.as_slice(), [(id, KilledInstall::Undone(false))] if id == "m"),
            "{undone:?}"
        );
        assert!(!update.join("m").exists());
        assert!(!saved_dir.join("m").exists());
        assert_eq!(
            fs::read_to_string(live.join("module.prop")).unwrap(),
            "version=v3"
        );
    }

    // an install that finished after its trace was listed: its trace is gone, so its staging
    // is no killed install's and stays
    #[test]
    fn finished_install_found_without_its_trace_is_left_alone() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        let aside = SetAside::take(&update.join("m"), &saved_dir.join("m")).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v1").unwrap();
        aside.discard();

        assert!(undo_killed_install(&update, &saved_dir, "m").is_none());
        assert!(!saved_dir.join(".m.install").exists());
        assert_eq!(
            fs::read_to_string(update.join("m/module.prop")).unwrap(),
            "version=v1"
        );
    }

    // boot after killed installs: their partial stagings are never applied, an earlier staging
    // comes back; a running install (trace locked) is left as it is
    #[test]
    fn boot_undoes_killed_installs_and_skips_running_ones() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        let staging = |id: &str, prop: &str| {
            fs::create_dir_all(update.join(id)).unwrap();
            fs::write(update.join(id).join("module.prop"), prop).unwrap();
        };
        let prop = |id: &str| fs::read_to_string(update.join(id).join("module.prop")).ok();

        // a: earlier staging v2, killed while staging v3
        staging("a", "v2");
        let a = SetAside::take(&update.join("a"), &saved_dir.join("a")).unwrap();
        staging("a", "v3 partial");
        drop(a);
        // b: first staging, killed
        let b = SetAside::take(&update.join("b"), &saved_dir.join("b")).unwrap();
        staging("b", "v1 partial");
        drop(b);
        // c: still running
        let c = SetAside::take(&update.join("c"), &saved_dir.join("c")).unwrap();
        staging("c", "v1 in progress");
        // d: finished normally
        let d = SetAside::take(&update.join("d"), &saved_dir.join("d")).unwrap();
        staging("d", "v1");
        d.discard();

        let mut got = undo_killed_installs(&update, &saved_dir);
        got.sort_by(|x, y| x.0.cmp(&y.0));
        let got: Vec<String> = got.iter().map(|(id, r)| format!("{id} {r:?}")).collect();
        assert_eq!(got, ["a Undone(true)", "b Undone(false)", "c Running"]);
        assert_eq!(prop("a").as_deref(), Some("v2"));
        assert_eq!(prop("b"), None);
        assert_eq!(prop("c").as_deref(), Some("v1 in progress"));
        assert_eq!(prop("d").as_deref(), Some("v1"));
        assert!(!saved_dir.join("a").exists());
        assert!(!saved_dir.join(".a.install").exists());
        assert!(saved_dir.join(".c.install").exists());

        // done once: the next boot finds nothing to undo
        drop(c);
        let again = undo_killed_installs(&update, &saved_dir);
        assert!(
            matches!(again.as_slice(), [(id, KilledInstall::Undone(false))] if id == "c"),
            "{again:?}"
        );
    }

    // a hot install moves its staging live before it ends: killed after that, the older staging
    // it had set aside is dropped, never brought back over the newer live module
    #[test]
    fn install_killed_after_its_staging_went_live_drops_the_older_staging() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        let live = dir.path().join("modules/m");
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "v2").unwrap();
        let hot = SetAside::take(&update.join("m"), &saved_dir.join("m")).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "v3").unwrap();
        fs::create_dir_all(live.parent().unwrap()).unwrap();
        fs::rename(update.join("m"), &live).unwrap();
        drop(hot);

        let undone = undo_killed_installs(&update, &saved_dir);

        assert!(
            matches!(undone.as_slice(), [(id, KilledInstall::Undone(false))] if id == "m"),
            "{undone:?}"
        );
        assert!(!update.join("m").exists());
        assert!(!saved_dir.join("m").exists());
        assert_eq!(fs::read_to_string(live.join("module.prop")).unwrap(), "v3");
    }

    // module ids may contain dots: a killed install only undoes the staging of its own id
    #[test]
    fn killed_install_leaves_modules_with_a_similar_id_alone() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        for id in ["m", "m.install.install"] {
            fs::create_dir_all(update.join(id)).unwrap();
        }
        let killed =
            SetAside::take(&update.join("m.install"), &saved_dir.join("m.install")).unwrap();
        fs::create_dir_all(update.join("m.install")).unwrap();
        drop(killed);

        let undone = undo_killed_installs(&update, &saved_dir);

        assert!(
            matches!(undone.as_slice(), [(id, KilledInstall::Undone(false))] if id == "m.install"),
            "{undone:?}"
        );
        assert!(!update.join("m.install").exists());
        assert!(update.join("m").is_dir());
        assert!(update.join("m.install.install").is_dir());
    }

    #[test]
    fn install_is_unfinished_while_it_runs_and_after_it_was_killed() {
        let dir = tempfile::tempdir().unwrap();
        let staged = dir.path().join("modules_update/m");
        let saved = dir.path().join("ksu/.staged_update/m");
        assert!(!is_unfinished(&saved));

        let running = SetAside::take(&staged, &saved).unwrap();
        assert!(is_unfinished(&saved));
        drop(running);
        assert!(is_unfinished(&saved));

        SetAside::take(&staged, &saved).unwrap().discard();
        assert!(!is_unfinished(&saved));
    }

    // what is left of a dropped earlier staging, without a trace, is no killed install's: the
    // complete staging next to it stays, also when the next install of the module fails
    #[test]
    fn leftover_of_a_dropped_staging_never_comes_back() {
        let dir = tempfile::tempdir().unwrap();
        let update = dir.path().join("modules_update");
        let saved_dir = dir.path().join("ksu/.staged_update");
        let prop = || fs::read_to_string(update.join("m/module.prop")).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v3").unwrap();
        fs::create_dir_all(saved_dir.join("m")).unwrap();
        fs::write(saved_dir.join("m/service.sh"), "# v2").unwrap();

        let undone = undo_killed_installs(&update, &saved_dir);
        assert!(undone.is_empty(), "{undone:?}");
        assert_eq!(prop(), "version=v3");
        assert!(!saved_dir.join("m").exists());

        fs::create_dir_all(saved_dir.join("m")).unwrap();
        fs::write(saved_dir.join("m/service.sh"), "# v2").unwrap();
        let next = SetAside::take(&update.join("m"), &saved_dir.join("m")).unwrap();
        fs::create_dir_all(update.join("m")).unwrap();
        fs::write(update.join("m/module.prop"), "version=v4 partial").unwrap();
        assert!(next.restore());
        assert_eq!(prop(), "version=v3");
        assert!(!update.join("m/service.sh").exists());
    }

    // an install that is complete and is killed while it drops the earlier staging: the next boot
    // keeps the complete staging. The test runs itself as that install and kills it when the
    // first file of the earlier staging is gone; one that ends before the kill must pass as well
    #[test]
    fn install_killed_while_it_drops_the_earlier_staging_stays_complete() {
        const CHILD: &str = "KSUD_TEST_DROP_EARLIER_STAGING";
        const NAME: &str = "install_killed_while_it_drops_the_earlier_staging_stays_complete";
        let paths = |dir: &Path| (dir.join("modules_update"), dir.join("ksu/.staged_update"));

        if let Some(dir) = std::env::var_os(CHILD) {
            let (update, saved_dir) = paths(Path::new(&dir));
            let install = SetAside::take(&update.join("m"), &saved_dir.join("m")).unwrap();
            fs::create_dir_all(update.join("m")).unwrap();
            fs::write(update.join("m/module.prop"), "version=v3").unwrap();
            install.discard();
            return;
        }

        for _ in 0..5 {
            let dir = tempfile::tempdir().unwrap();
            let (update, saved_dir) = paths(dir.path());
            fs::create_dir_all(update.join("m/system")).unwrap();
            for i in 0..3000 {
                fs::write(update.join(format!("m/system/{i}")), "").unwrap();
            }
            // deleted in the order in which they are listed
            let first = fs::read_dir(update.join("m/system")).unwrap().next();
            let first = saved_dir
                .join("m/system")
                .join(first.unwrap().unwrap().file_name());

            let mut install = std::process::Command::new(std::env::current_exe().unwrap())
                .args([NAME, "--test-threads=1"])
                .env(CHILD, dir.path())
                .stdout(std::process::Stdio::null())
                .spawn()
                .unwrap();
            let mut set_aside = false;
            while install.try_wait().unwrap().is_none() {
                let there = first.exists();
                if set_aside && !there {
                    let _ = install.kill();
                    break;
                }
                set_aside |= there;
            }
            install.wait().unwrap();

            let undone = undo_killed_installs(&update, &saved_dir);
            assert_eq!(
                fs::read_to_string(update.join("m/module.prop"))
                    .ok()
                    .as_deref(),
                Some("version=v3"),
                "{undone:?}"
            );
        }
    }
}
