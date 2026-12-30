use std::os::unix::prelude::{AsRawFd, MetadataExt, PermissionsExt};
use std::{
    ffi::{CStr, CString, c_char, c_void},
    fs::{File, OpenOptions, Permissions, create_dir_all, rename, set_permissions},
    io::{
        ErrorKind::{AlreadyExists, NotFound},
        Read, Seek, Write,
    },
    path::{Path, PathBuf},
    process::Command,
};

use anyhow::{Context, Error, Ok, Result, bail};
use rustix::{
    fs::{AtFlags, CWD, Mode, OFlags, linkat, open},
    io::Errno,
    process,
    process::setpgid,
    stdio::{dup2_stderr, dup2_stdin, dup2_stdout},
    thread::{LinkNameSpaceType, move_into_link_name_space},
};

use crate::{
    android::{ksucalls, module, restorecon},
    assets, boot_patch,
    boot_patch::BootRestoreArgs,
    defs,
    defs::KSU_TEMP_BACKUP_DIR_NAME,
};

type PropertyReadCallback = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, u32);

unsafe extern "C" {
    fn __system_property_find(name: *const c_char) -> *const c_void;
    fn __system_property_read_callback(
        property_info: *const c_void,
        callback: PropertyReadCallback,
        cookie: *mut c_void,
    );
}

#[macro_export]
macro_rules! debug_select {
    ($debug:expr, $release:expr) => {{
        #[cfg(debug_assertions)]
        {
            $debug
        }
        #[cfg(not(debug_assertions))]
        {
            $release
        }
    }};
}

pub fn ensure_clean_dir(dir: impl AsRef<Path>) -> Result<()> {
    let path = dir.as_ref();
    log::debug!("ensure_clean_dir: {}", path.display());
    if path.exists() {
        log::debug!("ensure_clean_dir: {} exists, remove it", path.display());
        std::fs::remove_dir_all(path)?;
    }
    Ok(std::fs::create_dir_all(path)?)
}

pub fn ensure_file_exists<T: AsRef<Path>>(file: T) -> Result<()> {
    match File::options().write(true).create_new(true).open(&file) {
        std::result::Result::Ok(_) => Ok(()),
        Err(err) => {
            if err.kind() == AlreadyExists && file.as_ref().is_file() {
                Ok(())
            } else {
                Err(Error::from(err))
                    .with_context(|| format!("{} is not a regular file", file.as_ref().display()))
            }
        }
    }
}

/// Write `data` to `path` and flush it to disk (for a temp file that is renamed over a state file
/// afterwards: the rename must not publish an empty file after a power loss).
pub fn write_synced<P: AsRef<Path>>(path: P, data: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    let mut file = File::create(path)?;
    file.write_all(data)?;
    file.sync_all()
}

pub fn ensure_dir_exists<T: AsRef<Path>>(dir: T) -> Result<()> {
    let result = create_dir_all(&dir);
    if dir.as_ref().is_dir() && result.is_ok() {
        Ok(())
    } else {
        bail!("{} is not a regular directory", dir.as_ref().display())
    }
}

pub fn ensure_binary<T: AsRef<Path>>(
    path: T,
    contents: &[u8],
    ignore_if_exist: bool,
) -> Result<()> {
    if ignore_if_exist && path.as_ref().exists() {
        return Ok(());
    }

    let parent = path.as_ref().parent().ok_or_else(|| {
        anyhow::anyhow!(
            "{} does not have parent directory",
            path.as_ref().to_string_lossy()
        )
    })?;
    // a bare file name has an empty parent: the current directory
    if !parent.as_os_str().is_empty() {
        ensure_dir_exists(parent)?;
    }

    replace_binary(path.as_ref(), contents, None)
}

fn is_up_to_date(path: &Path, contents: &[u8], con: Option<&str>) -> bool {
    std::fs::symlink_metadata(path).is_ok_and(|meta| {
        meta.is_file()
            && meta.mode() & 0o7777 == 0o755
            && meta.uid() == process::geteuid().as_raw()
            && meta.len() == contents.len() as u64
    }) && con.is_none_or(|con| {
        // the kernel counts the terminating NUL to the label
        restorecon::lgetfilecon(path).is_ok_and(|old| old.trim_end_matches('\0') == con)
    }) && std::fs::read(path).is_ok_and(|old| old == contents)
}

/// Puts an executable with `contents` (and the SELinux label `con`) at `path`. The old file is
/// replaced only when the new one is complete and on disk: an interrupted write keeps the old one.
fn replace_binary(path: &Path, contents: &[u8], con: Option<&str>) -> Result<()> {
    // needs no free space for a second copy
    if is_up_to_date(path, contents, con) {
        return Ok(());
    }

    let parent = path
        .parent()
        .filter(|parent| !parent.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    // without a name until it is complete: the kernel frees it when the write is cut off
    let (mut file, named) = match open(
        parent,
        OFlags::TMPFILE | OFlags::WRONLY | OFlags::CLOEXEC,
        Mode::RUSR | Mode::WUSR,
    ) {
        // not every filesystem can do that (/sdcard)
        Err(Errno::OPNOTSUPP) => {
            let (file, named) = tempfile::NamedTempFile::new_in(parent)?.into_parts();
            (file, Some(named))
        }
        unnamed => (File::from(unnamed?), None),
    };
    let fd_path = format!("/proc/self/fd/{}", file.as_raw_fd());
    file.write_all(contents)?;
    set_permissions(&fd_path, Permissions::from_mode(0o755))?;
    if let Some(con) = con {
        restorecon::fsetfilecon(&file, con)?;
    }
    file.sync_all()?;

    let failed = || format!("failed to replace {}", path.display());
    if let Some(named) = named {
        return named.persist(path).with_context(failed);
    }

    // A link cannot replace a file, so it takes a rename from a second name. That name is the same
    // for all installs and always holds a complete file, so nobody has to delete a foreign one:
    // one that is there (cut off before its rename, or about to do it) is moved on to `path`.
    let name = path.file_name().unwrap_or_default().to_string_lossy();
    let temp = parent.join(format!(".{name}.tmp"));
    while let Err(e) = linkat(CWD, &fd_path, CWD, &temp, AtFlags::SYMLINK_FOLLOW) {
        if e != Errno::EXIST {
            return Err(e).with_context(failed);
        }
        if let Err(e) = rename(&temp, path)
            && e.kind() != NotFound
        {
            return Err(e).with_context(failed);
        }
    }
    // a file that is open for writing cannot be executed
    drop(file);
    if let Err(e) = rename(&temp, path)
        // NotFound: another install has moved it to `path` already
        && e.kind() != NotFound
    {
        let _ = std::fs::remove_file(&temp);
        return Err(e).with_context(failed);
    }
    Ok(())
}

unsafe extern "C" fn property_read_callback(
    cookie: *mut c_void,
    _name: *const c_char,
    value: *const c_char,
    _serial: u32,
) {
    if cookie.is_null() || value.is_null() {
        return;
    }

    let result = unsafe { &mut *cookie.cast::<Option<String>>() };
    let value = unsafe { CStr::from_ptr(value) };
    *result = Some(value.to_string_lossy().into_owned());
}

pub fn getprop(name: &str) -> Option<String> {
    let name = CString::new(name).ok()?;
    let property_info = unsafe { __system_property_find(name.as_ptr()) };
    if property_info.is_null() {
        return None;
    }

    let mut value = None;
    unsafe {
        __system_property_read_callback(
            property_info,
            property_read_callback,
            std::ptr::addr_of_mut!(value).cast(),
        );
    }
    value
}

pub fn read_boot_id() -> Result<String> {
    let boot_id = std::fs::read_to_string("/proc/sys/kernel/random/boot_id")
        .context("failed to read /proc/sys/kernel/random/boot_id")?;
    Ok(boot_id.trim().to_string())
}

pub fn is_safe_mode() -> bool {
    let safemode = getprop("persist.sys.safemode")
        .as_ref()
        .is_some_and(|prop| prop == "1")
        || getprop("ro.sys.safemode")
            .as_ref()
            .is_some_and(|prop| prop == "1");
    log::info!("safemode: {safemode}");
    if safemode {
        return true;
    }
    let safemode = ksucalls::check_kernel_safemode();
    log::info!("kernel_safemode: {safemode}");
    safemode
}

/// Calculate the total uncompressed size of all entries in an open archive.
pub fn get_zip_uncompressed_size<R>(zip: &mut zip::ZipArchive<R>) -> Result<u64>
where
    R: Read + Seek,
{
    let total = (0..zip.len())
        .map(|i| zip.by_index(i).map(|f| f.size()))
        .sum::<zip::result::ZipResult<u64>>()?;
    Ok(total)
}

pub fn switch_mnt_ns(pid: i32) -> Result<()> {
    use rustix::{
        fd::AsFd,
        fs::{Mode, OFlags, open},
    };
    let path = format!("/proc/{pid}/ns/mnt");
    let fd = open(path, OFlags::RDONLY, Mode::from_raw_mode(0))?;
    let current_dir = std::env::current_dir();
    move_into_link_name_space(fd.as_fd(), Some(LinkNameSpaceType::Mount))?;
    if let std::result::Result::Ok(current_dir) = current_dir {
        let _ = std::env::set_current_dir(current_dir);
    }
    Ok(())
}

fn switch_cgroup(grp: &str, pid: u32) {
    let path = Path::new(grp).join("cgroup.procs");
    if !path.exists() {
        return;
    }

    let fp = OpenOptions::new().append(true).open(path);
    if let std::result::Result::Ok(mut fp) = fp {
        let _ = write!(fp, "{pid}");
    }
}

pub fn switch_cgroups() {
    let pid = std::process::id();
    switch_cgroup("/acct", pid);
    switch_cgroup("/dev/cg2_bpf", pid);
    switch_cgroup("/sys/fs/cgroup", pid);

    if getprop("ro.config.per_app_memcg")
        .as_ref()
        .is_none_or(|prop| prop != "false")
    {
        switch_cgroup("/dev/memcg/apps", pid);
    }
}

pub fn umask(mask: u32) {
    process::umask(rustix::fs::Mode::from_raw_mode(mask));
}

pub fn has_magisk() -> bool {
    which::which("magisk").is_ok()
}

fn link_ksud_to_bin() -> Result<()> {
    let ksu_bin = PathBuf::from(defs::DAEMON_PATH);
    let ksu_bin_link = PathBuf::from(defs::DAEMON_LINK_PATH);
    if ksu_bin.exists() && !ksu_bin_link.exists() {
        std::os::unix::fs::symlink(&ksu_bin, &ksu_bin_link)?;
    }
    Ok(())
}

pub fn install(libadbroot: Option<PathBuf>, data_path: Option<PathBuf>) -> Result<()> {
    ensure_dir_exists(defs::ADB_DIR)?;
    // We should use /proc/self/exe, DO NOT resolve the real path
    // So that if someone execute /data/adb/ksud install, ksud won't be removed unexpectedly
    let ksud = std::fs::read("/proc/self/exe")?;
    replace_binary(
        Path::new(defs::DAEMON_PATH),
        &ksud,
        Some(restorecon::KSU_CON),
    )?;
    // install binary assets
    assets::ensure_binaries(false).with_context(|| "Failed to extract assets")?;

    link_ksud_to_bin()?;

    if let Some(libadbroot) = libadbroot {
        ensure_dir_exists(defs::LIBRARY_DIR)?;
        std::fs::read(libadbroot)
            .map_err(Into::into)
            .and_then(|lib| replace_binary(Path::new(defs::LIBADBROOT_PATH), &lib, None))
            .with_context(|| format!("Failed to install {}", defs::LIBADBROOT_PATH))?;
    }

    if let Some(data_path) = data_path {
        let backup_path = data_path.join(KSU_TEMP_BACKUP_DIR_NAME);
        if backup_path.is_dir() {
            for ent in backup_path.read_dir()? {
                let ent = ent?;
                if ent.file_type().is_ok_and(|v| v.is_file()) {
                    let name = ent.file_name().to_string_lossy().to_string();
                    let target = format!("{}{name}", defs::KSU_BACKUP_DIR);
                    if name.starts_with(defs::KSU_BACKUP_FILE_PREFIX)
                        && std::fs::rename(ent.path(), &target).is_err()
                    {
                        std::fs::copy(ent.path(), &target).with_context(|| {
                            format!("failed to move {} -> {target}", ent.path().display())
                        })?;
                        log::info!("move boot backup {name}");
                    }
                }
            }
            std::fs::remove_dir_all(&backup_path)?;
        }
    }

    Ok(())
}

pub fn uninstall(package_name: &str) -> Result<()> {
    // checked before the modules go: without a patched image the restore below fails
    boot_patch::patched_boot_partition().context("boot image is not patched by KernelSU")?;
    if Path::new(defs::MODULE_DIR).exists() {
        println!("- Uninstall modules..");
        module::uninstall_all_modules()?;
        module::prune_modules(module::ScriptWait::Forever)?;
    }
    // restore first: the stock boot backup lives in WORKING_DIR
    println!("- Restore boot image..");
    boot_patch::restore(BootRestoreArgs {
        boot: None,
        flash: true,
        out_name: None,
        out: None,
    })?;
    println!("- Removing directories..");
    std::fs::remove_dir_all(defs::WORKING_DIR).ok();
    std::fs::remove_file(defs::DAEMON_PATH).ok();
    std::fs::remove_dir_all(defs::MODULE_DIR).ok();
    std::fs::remove_dir_all(defs::MODULE_UPDATE_DIR).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_VOLD).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_WATCHDOG).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_DEFAULT).ok();
    println!("- Uninstall KernelSU manager..");
    Command::new("pm")
        .args(["uninstall", package_name])
        .spawn()?;
    println!("- Rebooting in 5 seconds..");
    std::thread::sleep(std::time::Duration::from_secs(5));
    Command::new("reboot").spawn()?;
    Ok(())
}

pub fn reset_std() -> Result<()> {
    let null_fd = open("/dev/null", OFlags::RDWR, Mode::empty())?;
    dup2_stdin(&null_fd)?;
    dup2_stdout(&null_fd)?;
    dup2_stderr(&null_fd)?;
    Ok(())
}

pub fn daemonize_with<F: FnOnce() -> Result<()>>(use_init_pgrp: bool, configure: F) -> Result<()> {
    if !create_daemon_impl(use_init_pgrp, configure)? {
        unsafe { libc::_exit(0) }
    }
    Ok(())
}

pub fn daemonize(use_init_pgrp: bool) -> Result<()> {
    daemonize_with(use_init_pgrp, || Ok(()))
}

pub fn create_daemon(use_init_pgrp: bool) -> Result<bool> {
    create_daemon_with(use_init_pgrp, || Ok(()))
}

pub fn create_daemon_with<F: FnOnce() -> Result<()>>(
    use_init_pgrp: bool,
    configure: F,
) -> Result<bool> {
    create_daemon_impl(use_init_pgrp, configure)
}

fn create_daemon_impl<F: FnOnce() -> Result<()>>(
    use_init_pgrp: bool,
    configure: F,
) -> Result<bool> {
    unsafe {
        let pid = libc::fork();
        if pid < 0 {
            bail!("fork error {}", std::io::Error::last_os_error());
        } else if pid > 0 {
            let mut status: i32 = -1;
            loop {
                if libc::waitpid(pid, &raw mut status, 0) < 0 {
                    if *libc::__errno() != libc::EINTR {
                        libc::_exit(1);
                    }
                } else {
                    break;
                }
            }
            if !libc::WIFEXITED(status) || libc::WEXITSTATUS(status) != 0 {
                bail!("child exited with unexpected status {status}")
            }
            return Ok(false);
        }
    }

    let do_configure = || -> Result<()> {
        detach_process_group(use_init_pgrp);
        switch_cgroups();
        configure()?;
        reset_std()?;

        unsafe {
            let pid = libc::fork();
            if pid < 0 {
                bail!("fork error {}", std::io::Error::last_os_error());
            } else if pid > 0 {
                libc::_exit(0);
            }
        }
        Ok(())
    };

    if let Err(e) = do_configure() {
        log::error!("failed to configure daemon: {e:?}");
        unsafe {
            libc::_exit(1);
        }
    }

    Ok(true)
}

pub fn detach_process_group(use_init_pgrp: bool) {
    if use_init_pgrp {
        if let Err(e) = ksucalls::set_init_pgrp() {
            log::error!("failed to switch to init group: {e:?}");
        } else {
            return;
        }
    }
    if let Err(e2) = setpgid(None, None) {
        log::error!("failed to set process group: {e2:?}");
    }
}

#[cfg(test)]
mod tests {
    use super::{Permissions, PermissionsExt, ensure_binary, set_permissions};
    use std::{fs, io::Read, path::Path};

    const EARLIER: &[u8] = b"earlier version";

    fn mode(path: &Path) -> u32 {
        fs::metadata(path).unwrap().permissions().mode() & 0o7777
    }

    /// Runs `write` in a child process that cannot write a file beyond `limit` bytes, like on a
    /// full disk. Returns whether `write` succeeded.
    fn with_file_size_limit(limit: libc::rlim_t, write: impl FnOnce() -> bool) -> bool {
        unsafe {
            let pid = libc::fork();
            assert!(pid >= 0);
            if pid == 0 {
                let limit = libc::rlimit {
                    rlim_cur: limit,
                    rlim_max: limit,
                };
                // without the signal the write fails with EFBIG
                libc::signal(libc::SIGXFSZ, libc::SIG_IGN);
                if libc::setrlimit(libc::RLIMIT_FSIZE, &raw const limit) != 0 {
                    libc::_exit(2);
                }
                libc::_exit(i32::from(!write()));
            }
            let mut status = 0;
            assert_eq!(libc::waitpid(pid, &raw mut status, 0), pid);
            assert!(libc::WIFEXITED(status) && libc::WEXITSTATUS(status) < 2);
            libc::WEXITSTATUS(status) == 0
        }
    }

    // every module script needs busybox: a rewrite that runs out of space must not cost it
    #[test]
    fn failed_rewrite_leaves_the_earlier_binary() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("busybox");
        fs::write(&path, EARLIER).unwrap();
        set_permissions(&path, Permissions::from_mode(0o755)).unwrap();

        let contents = vec![7u8; 64 * 1024];
        assert!(!with_file_size_limit(32 * 1024, || {
            ensure_binary(&path, &contents, false).is_ok()
        }));
        assert!(
            fs::read(&path).is_ok_and(|left| left == EARLIER),
            "the earlier binary is gone"
        );
        assert_eq!(mode(&path), 0o755);
    }

    #[test]
    fn rewrite_that_just_fits_succeeds() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("busybox");
        fs::write(&path, EARLIER).unwrap();

        let contents = vec![7u8; 32 * 1024];
        assert!(with_file_size_limit(32 * 1024, || {
            ensure_binary(&path, &contents, false).is_ok()
        }));
        assert_eq!(fs::read(&path).unwrap(), contents);
        assert_eq!(mode(&path), 0o755);
    }

    // what a cut-off write or another version left: only the whole content with mode 755 will do
    #[test]
    fn rewrite_replaces_whatever_was_there() {
        let contents = b"bundled version";
        for (earlier, earlier_mode) in [
            (&contents[..], 0o755),
            (&contents[..], 0o644),
            (&contents[..contents.len() - 1], 0o755),
            (b"bundled versioN", 0o755),
            (b"bundled version and more", 0o755),
            (b"", 0o644),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("busybox");
            fs::write(&path, earlier).unwrap();
            set_permissions(&path, Permissions::from_mode(earlier_mode)).unwrap();

            ensure_binary(&path, contents, false).unwrap();
            assert_eq!(fs::read(&path).unwrap(), contents);
            assert_eq!(mode(&path), 0o755);
            // bin/ is in the PATH of the scripts: no second copy may stay in it
            let files = fs::read_dir(dir.path()).unwrap();
            let with_content = files.filter(|file| {
                let file = file.as_ref().unwrap();
                file.metadata().unwrap().len() > 0
            });
            assert_eq!(with_content.count(), 1);
        }
    }

    // a script may still run from the earlier file
    #[test]
    fn rewrite_leaves_an_open_earlier_binary_alone() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("busybox");
        fs::write(&path, EARLIER).unwrap();
        let mut running = fs::File::open(&path).unwrap();

        ensure_binary(&path, b"bundled version", false).unwrap();

        let mut content = Vec::new();
        running.read_to_end(&mut content).unwrap();
        assert_eq!(content, EARLIER);
    }

    // the app installs at every start, also when there is no room for a second copy
    #[test]
    fn same_binary_needs_no_room() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("busybox");
        let contents = vec![7u8; 64 * 1024];
        ensure_binary(&path, &contents, false).unwrap();

        assert!(with_file_size_limit(0, || {
            ensure_binary(&path, &contents, false).is_ok()
        }));
        assert_eq!(fs::read(&path).unwrap(), contents);
        assert_eq!(mode(&path), 0o755);
    }

    #[test]
    fn killed_rewrite_leaves_only_the_earlier_binary() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("busybox");
        fs::write(&path, EARLIER).unwrap();
        let contents = vec![7u8; 64 * 1024];

        unsafe {
            let pid = libc::fork();
            assert!(pid >= 0);
            if pid == 0 {
                let limit = libc::rlimit {
                    rlim_cur: 32 * 1024,
                    rlim_max: 32 * 1024,
                };
                // the write that passes the limit kills the process
                libc::signal(libc::SIGXFSZ, libc::SIG_DFL);
                libc::setrlimit(libc::RLIMIT_FSIZE, &raw const limit);
                let _ = ensure_binary(&path, &contents, false);
                libc::_exit(0);
            }
            let mut status = 0;
            assert_eq!(libc::waitpid(pid, &raw mut status, 0), pid);
            assert!(libc::WIFSIGNALED(status));
        }
        assert_eq!(fs::read(&path).unwrap(), EARLIER);
        assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 1);
    }

    #[test]
    fn missing_binary_is_unpacked_with_its_directory() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("ksu/bin/busybox");

        ensure_binary(&path, b"bundled version", true).unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"bundled version");
        assert_eq!(mode(&path), 0o755);
    }
}
