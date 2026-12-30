#[cfg(target_os = "android")]
mod android {
    use const_format::concatcp;
    use serde::Serialize;
    use std::time::Duration;

    pub const BOOT_STAGE_TIMEOUT: Duration = Duration::from_secs(35);
    /// What an uninstall.sh or metauninstall.sh gets when the boot stage has no time left
    pub const UNINSTALL_SCRIPT_MIN_TIME: Duration = Duration::from_secs(2);
    pub const HOT_INSTALL_SCRIPT_TIMEOUT: Duration = Duration::from_secs(30);
    pub const EMULATED_SOFT_REBOOT_TIMEOUT: Duration = Duration::from_secs(5);
    pub const WAITSYS_READY_TIMEOUT: Duration = Duration::from_secs(2);
    pub const WAITSYS_STOP_TIMEOUT: Duration = Duration::from_secs(5);
    pub const BOOTLOG_TIMEOUT: &str = "30s";

    pub const ADB_DIR: &str = "/data/adb/";
    pub const WORKING_DIR: &str = concatcp!(ADB_DIR, "ksu/");
    pub const BINARY_DIR: &str = concatcp!(WORKING_DIR, "bin/");
    pub const LIBRARY_DIR: &str = concatcp!(WORKING_DIR, "lib/");
    pub const LOG_DIR: &str = concatcp!(WORKING_DIR, "log/");
    pub const SULOGD_LOCK_PATH: &str = concatcp!(WORKING_DIR, "sulogd.lock");
    pub const MODULE_INSTALL_LOCK_PATH: &str = concatcp!(WORKING_DIR, ".module_install.lock");
    pub const ANYKERNEL3_LOCK_PATH: &str = concatcp!(WORKING_DIR, ".anykernel3.lock");
    pub const PREINIT_LOCK_PATH: &str = concatcp!(WORKING_DIR, ".preinit.lock");

    pub const PROFILE_DIR: &str = concatcp!(WORKING_DIR, "profile/");
    pub const PROFILE_SELINUX_DIR: &str = concatcp!(PROFILE_DIR, "selinux/");
    pub const PROFILE_TEMPLATE_DIR: &str = concatcp!(PROFILE_DIR, "templates/");

    pub const KSURC_PATH: &str = concatcp!(WORKING_DIR, ".ksurc");
    pub const DAEMON_PATH: &str = concatcp!(ADB_DIR, "ksud");
    pub const LIBADBROOT_PATH: &str = concatcp!(LIBRARY_DIR, "libadbroot.so");

    pub const DAEMON_LINK_PATH: &str = concatcp!(BINARY_DIR, "ksud");

    pub const MODULE_DIR: &str = concatcp!(ADB_DIR, "modules/");
    pub const MODULE_UPDATE_DIR: &str = concatcp!(ADB_DIR, "modules_update/");
    pub const METAMODULE_DIR: &str = concatcp!(ADB_DIR, "metamodule/");
    // An install sets the module's earlier staging aside here (staged_update::SetAside)
    pub const STAGED_UPDATE_DIR: &str = concatcp!(WORKING_DIR, ".staged_update/");
    // Replaced and removed module dirs are parked here, at the latest until the next boot
    pub const HOT_INSTALL_TRASH_DIR: &str = concatcp!(WORKING_DIR, "hot_install_trash/");

    // Preferred first: /metadata/vold (root:root 0700) hides best and does not
    // bump /metadata's nlink; else /metadata/watchdog (like Magisk); else /metadata.
    pub const PREINIT_DIR_VOLD: &str = "/metadata/vold/ksu/";
    pub const PREINIT_DIR_WATCHDOG: &str = "/metadata/watchdog/ksu/";
    pub const PREINIT_DIR_DEFAULT: &str = "/metadata/ksu/";
    pub const METADATA_FILE_CON: &str = "u:object_r:metadata_file:s0";
    pub const VOLD_METADATA_FILE_CON: &str = "u:object_r:vold_metadata_file:s0";
    pub const MODULES_RC_FILE: &str = "modules.rc";
    pub const MODULES_RC_TMP_FILE: &str = ".modules.rc.tmp";
    // Module preinit dirs are synced to PREINIT_DIR_*/preinit/<id>/ and run by the kernel's runner
    pub const PREINIT_SUBDIR: &str = "preinit";
    pub const PREINIT_MANIFEST_FILE: &str = ".manifest";
    pub const PREINIT_BOOTCOUNT_FILE: &str = ".preinit_bootcount";
    pub const PREINIT_STATUS_PATH: &str = concatcp!(WORKING_DIR, "preinit_status");

    pub const MODULE_WEB_DIR: &str = "webroot";
    pub const MODULE_ACTION_SH: &str = "action.sh";
    pub const DISABLE_FILE_NAME: &str = "disable";
    pub const UPDATE_FILE_NAME: &str = "update";
    pub const REMOVE_FILE_NAME: &str = "remove";
    pub const MODULE_INIT_RC_DIR: &str = "initrc";
    pub const MODULE_PREINIT_DIR: &str = "preinit";
    pub const PREINIT_CONF: &str = "preinit.conf";
    // Written by installer.sh when customize.sh requests a hot install
    pub const HOT_INSTALL_MARKER: &str = ".ksu_hot_install";

    // Module config system
    pub const MODULE_CONFIG_DIR: &str = concatcp!(WORKING_DIR, "module_configs/");
    pub const PERSIST_CONFIG_NAME: &str = "persist.config";
    pub const TEMP_CONFIG_NAME: &str = "tmp.config";

    // Metamodule support
    pub const METAMODULE_MOUNT_SCRIPT: &str = "metamount.sh";
    pub const METAMODULE_METAINSTALL_SCRIPT: &str = "metainstall.sh";
    pub const METAMODULE_METAUNINSTALL_SCRIPT: &str = "metauninstall.sh";
    pub const METAMODULE_MOUNT_SCRIPT_LOG: &str = concatcp!(LOG_DIR, "metamodule_mount");
    pub const METAMODULE_METAUNINSTALL_SCRIPT_LOG: &str =
        concatcp!(LOG_DIR, "metamodule_metauninstall");
    pub const METAMODULE_DEBUG: &str = concatcp!(WORKING_DIR, "metamodule.debug");

    pub const KSU_BACKUP_DIR: &str = WORKING_DIR;
    pub const KSU_BACKUP_FILE_PREFIX: &str = "ksu_backup_";
    pub const BACKUP_FILENAME: &str = "stock_image.sha1";
    pub const KSU_TEMP_BACKUP_DIR_NAME: &str = "boot_backup";

    pub const DEFAULT_PACKAGE_NAME: &str = env!("KSU_PACKAGE_NAME");

    pub const UMOUNT_CONFIG_PATH: &str = concatcp!(WORKING_DIR, ".umount");
    pub const UMOUNT_CONFIG_LOCK_PATH: &str = concatcp!(WORKING_DIR, ".umount.lock");

    pub const DYNAMIC_MANAGER: &str = concatcp!(WORKING_DIR, ".dynamic_manager");
    pub const SUSFS_CONFIG: &str = concatcp!(WORKING_DIR, ".susfs.json");
    pub const SUSFS_CONFIG_LOCK_PATH: &str = concatcp!(WORKING_DIR, ".susfs.json.lock");

    #[derive(Serialize)]
    pub struct MountInfo {
        pub path: String,
        pub flags: u32,
    }
}

pub const VERSION_CODE: &str = env!("VERSION_CODE");
pub const VERSION_NAME: &str = env!("VERSION_NAME");
#[cfg(target_os = "android")]
pub const FULL_VERSION: &str = const_format::formatcp!(
    "{VERSION_NAME} (uapi: {})",
    crate::android::uapi::KERNEL_SU_UAPI_VERSION
);

/// Entries of a KSU_UMOUNT_GETLIST buffer: a NUL-terminated path, then its u32 flags (native endian)
#[cfg(any(target_os = "android", test))]
pub fn parse_umount_list(buffer: &[u8]) -> anyhow::Result<Vec<(String, u32)>> {
    use anyhow::Context;
    const FLAGS_SIZE: usize = std::mem::size_of::<u32>();

    let mut list = Vec::new();
    let mut cursor = 0;
    let len = buffer.len();

    while cursor < len {
        let null_pos = buffer[cursor..]
            .iter()
            .position(|&b| b == 0)
            .context("Malformed buffer: missing null terminator")?;

        let end_str = cursor + null_pos;
        // the kernel never stores an empty path: an empty one is the zeroed tail of a list that
        // shrank between GETSIZE and GETLIST
        if null_pos == 0 {
            break;
        }

        let path = String::from_utf8_lossy(&buffer[cursor..end_str]).into_owned();

        cursor = end_str + 1;

        if cursor + 4 > len {
            break;
        }

        let flags_bytes: [u8; FLAGS_SIZE] = buffer[cursor..cursor + FLAGS_SIZE]
            .try_into()
            .expect("Slice length matches");

        let flags = u32::from_ne_bytes(flags_bytes);

        cursor += FLAGS_SIZE;

        list.push((path, flags));
    }

    Ok(list)
}

#[cfg(target_os = "android")]
pub use android::*;

#[cfg(test)]
mod tests {
    use super::parse_umount_list;

    fn entry(path: &str, flags: u32) -> Vec<u8> {
        let mut bytes = path.as_bytes().to_vec();
        bytes.push(0);
        bytes.extend_from_slice(&flags.to_ne_bytes());
        bytes
    }

    #[test]
    fn umount_list_stops_at_the_zeroed_tail_of_a_shrunk_list() {
        // sized for three entries, the list lost one before GETLIST: the rest is zeroed
        let mut buffer = entry("/system/app", 2);
        buffer.extend(entry("/vendor", 0));
        buffer.resize(buffer.len() + entry("/product", 0).len(), 0);

        let list = parse_umount_list(&buffer).unwrap();

        assert_eq!(
            list,
            vec![("/system/app".to_string(), 2), ("/vendor".to_string(), 0)]
        );
    }
}
