#[cfg(unix)]
use std::os::unix::fs::PermissionsExt;
use std::{
    fs::File,
    io::{Cursor, Read, Seek, SeekFrom},
    path::PathBuf,
};

use android_bootimg::{
    cpio::{Cpio, CpioEntry},
    layouts::{AvbFooter, BOOT_HEADER_V2},
    parser::{BootHeader, BootImage, BootImageVersion, RamdiskImage},
    patcher::BootImagePatchOption,
};
use anyhow::{Context, Result, anyhow, bail, ensure};
use flate2::bufread::GzDecoder;
use memmap2::{Mmap, MmapOptions};
use regex_lite::Regex;

use crate::feature_id::{FeatureId, parse_feature_id};
use crate::{assets, banner};

const KSU_BLOCK_MODULES_CONFIG: &str = "ksu_block_modules";
const KSU_BLOCK_MODULES_MAX_LEN: usize = 255;
const DEFAULT_BLOCK_MODULES: &str =
    "vr,vklp,vklp_smaps_rollup,oplus_secure_guard,oplus_secure_guard_new,mkp";
/// Defaults written by earlier ksud versions: an image that still holds one of them was never
/// customised and gets the current default. Append the old value whenever the default changes.
const EARLIER_DEFAULT_BLOCK_MODULES: [&str; 2] = [
    "vr,vklp,oplus_secure_guard,oplus_secure_guard_new",
    "vr,vklp,oplus_secure_guard,oplus_secure_guard_new,mkp",
];

/// The ksu_block_modules list to write: the one asked for, else the valid list already in the
/// ramdisk (a re-patch without the option keeps it) unless it is an earlier default, else the
/// default.
fn block_modules_entry(requested: Option<String>, existing: Option<&[u8]>) -> String {
    requested.unwrap_or_else(|| {
        existing
            .and_then(|v| std::str::from_utf8(v).ok())
            .filter(|v| valid_block_modules(v) && !EARLIER_DEFAULT_BLOCK_MODULES.contains(v))
            .map_or_else(|| DEFAULT_BLOCK_MODULES.to_owned(), str::to_owned)
    })
}

fn valid_block_modules(modules: &str) -> bool {
    modules.len() <= KSU_BLOCK_MODULES_MAX_LEN
        && (modules.is_empty()
            || modules.split(',').all(|name| {
                !name.is_empty()
                    && name
                        .bytes()
                        .all(|ch| ch.is_ascii_alphanumeric() || ch == b'_' || ch == b'-')
            }))
}

#[cfg(target_os = "android")]
mod android {
    use rustix::process::getuid;
    use std::{
        fs::{File, OpenOptions},
        io::{Seek, SeekFrom, Write},
        os::fd::AsRawFd,
        path::{Path, PathBuf},
        process::Command,
    };

    use android_bootimg::cpio::{Cpio, CpioEntry};
    use anyhow::{Context, anyhow, bail, ensure};
    use regex_lite::Regex;

    use super::{PermissionsExt, Result};
    use crate::android::utils;
    pub(super) use crate::defs::{
        BACKUP_FILENAME, DEFAULT_PACKAGE_NAME, KSU_BACKUP_DIR, KSU_BACKUP_FILE_PREFIX,
        KSU_TEMP_BACKUP_DIR_NAME,
    };

    pub(super) fn ensure_gki_kernel() -> Result<()> {
        let version = get_kernel_version()?;
        ensure!(super::is_gki_version(version), "only support GKI kernel");
        Ok(())
    }

    pub fn get_kernel_version() -> Result<(i32, i32, i32)> {
        let uname = rustix::system::uname();
        let version = uname.release().to_string_lossy();
        let re = Regex::new(r"(\d+)\.(\d+)\.(\d+)")?;
        if let Some(captures) = re.captures(&version) {
            let major = captures
                .get(1)
                .and_then(|m| m.as_str().parse::<i32>().ok())
                .ok_or_else(|| anyhow!("Major version parse error"))?;
            let minor = captures
                .get(2)
                .and_then(|m| m.as_str().parse::<i32>().ok())
                .ok_or_else(|| anyhow!("Minor version parse error"))?;
            let patch = captures
                .get(3)
                .and_then(|m| m.as_str().parse::<i32>().ok())
                .ok_or_else(|| anyhow!("Patch version parse error"))?;
            Ok((major, minor, patch))
        } else {
            Err(anyhow!("Invalid kernel version string"))
        }
    }

    fn parse_kmi(version: &str) -> Result<String> {
        let re = Regex::new(r"(.* )?(\d+\.\d+)(\S+)?(android\d+)(?:-(\d+))?(.*)")?;
        let cap = re
            .captures(version)
            .ok_or_else(|| anyhow::anyhow!("Failed to get KMI from boot/modules"))?;
        let android_version = cap.get(4).map_or("", |m| m.as_str());
        let kernel_version = cap.get(2).map_or("", |m| m.as_str());
        let generation = cap.get(5).and_then(|m| m.as_str().parse().ok());
        Ok(super::format_kmi(
            android_version,
            kernel_version,
            generation,
        ))
    }

    fn parse_kmi_from_uname() -> Result<String> {
        let uname = rustix::system::uname();
        let version = uname.release().to_string_lossy();
        parse_kmi(&version)
    }

    fn parse_kmi_from_modules() -> Result<String> {
        use std::io::BufRead;
        // find a *.ko in /vendor/lib/modules
        let modfile = std::fs::read_dir("/vendor/lib/modules")?
            .filter_map(Result::ok)
            .find(|entry| entry.path().extension().is_some_and(|ext| ext == "ko"))
            .map(|entry| entry.path())
            .ok_or_else(|| anyhow!("No kernel module found"))?;
        let output = Command::new("modinfo").arg(modfile).output()?;
        for line in output.stdout.lines().map_while(Result::ok) {
            if line.starts_with("vermagic") {
                return parse_kmi(&line);
            }
        }
        bail!("Parse KMI from modules failed")
    }

    pub fn get_current_kmi() -> Result<String> {
        parse_kmi_from_uname().or_else(|_| parse_kmi_from_modules())
    }

    pub(super) fn calculate_sha1(file_path: impl AsRef<Path>) -> Result<String> {
        use sha1::Digest;
        use std::io::Read;
        let mut file = std::fs::File::open(file_path.as_ref())?;
        let mut hasher = sha1::Sha1::new();
        let mut buffer = [0; 1024];

        loop {
            let n = file.read(&mut buffer)?;
            if n == 0 {
                break;
            }
            hasher.update(&buffer[..n]);
        }

        let result = hasher.finalize();
        Ok(base16ct::lower::encode_string(&result))
    }

    /// Opens `<backup>.tmp` for writing and returns it with the final backup path: the copy is
    /// renamed over the final name only once it is complete.
    fn find_backup_location(sha1: &String) -> Result<(File, String)> {
        let filename = format!("{KSU_BACKUP_FILE_PREFIX}{sha1}");
        let target = format!("{KSU_BACKUP_DIR}{filename}");
        if let Ok(target_file) = OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .open(format!("{target}.tmp"))
        {
            return Ok((target_file, target));
        }

        // We have no permission to access /data/adb
        // Save it to /data/user_de/$USER/$PKG/boot_backup
        let user_id = getuid().as_raw() / 100_000;

        let backup_dir =
            format!("/data/user_de/{user_id}/{DEFAULT_PACKAGE_NAME}/{KSU_TEMP_BACKUP_DIR_NAME}");
        std::fs::remove_dir_all(&backup_dir).ok();
        std::fs::create_dir(&backup_dir)?;
        let backup_file = format!("{backup_dir}/{filename}");
        if let Ok(file) = OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .open(format!("{backup_file}.tmp"))
        {
            return Ok((file, backup_file));
        }
        bail!("Both /data/adb/ksu and {backup_dir} are not accessible!")
    }

    pub(super) fn do_backup(cpio: &mut Cpio, image: &Path) -> Result<()> {
        let sha1 = calculate_sha1(image)?;
        // open the source first: a failure here must not leave an empty <backup>.tmp behind
        let mut source = OpenOptions::new()
            .create(false)
            .truncate(false)
            .read(true)
            .write(false)
            .open(image)?;
        let (mut target_file, target) = find_backup_location(&sha1)?;
        println!("- Backup stock boot image");

        let tmp = format!("{target}.tmp");
        if let Err(e) = std::io::copy(&mut source, &mut target_file)
            .map(|_| ())
            .and_then(|()| target_file.sync_all())
            .and_then(|()| std::fs::rename(&tmp, &target))
        {
            let _ = std::fs::remove_file(&tmp);
            return Err(e).with_context(|| format!("backup to {target}"));
        }

        let backup_file = CpioEntry::regular(0o755, Box::new(sha1));
        cpio.add(BACKUP_FILENAME, backup_file)?;
        println!("- Stock image has been backup to");
        println!("- {target}");
        Ok(())
    }

    /// The sha1 of the stock backup that the patched image on `partition` names.
    fn named_backup(partition: &PathBuf) -> Result<String> {
        let data = super::map_file(partition)?;
        let image = super::parse_boot_image(&data)?;
        let ramdisk = image.get_blocks().get_ramdisk().context("no ramdisk")?;
        let (cpio, _) = super::extract_ramdisk(ramdisk)?;
        let sha1 = cpio
            .entry_by_name(BACKUP_FILENAME)
            .and_then(CpioEntry::data)
            .context("no backup info")?;
        Ok(std::str::from_utf8(sha1)?.trim().to_owned())
    }

    /// Removes the backups that neither `sha1` nor the image on any boot partition names.
    pub(super) fn clean_backup(sha1: &str) -> Result<()> {
        println!("- Clean up backup");
        let mut needed = vec![format!("{KSU_BACKUP_FILE_PREFIX}{sha1}")];
        let dir = std::fs::read_dir(KSU_BACKUP_DIR)?;
        for name in ["boot", "init_boot", "vendor_boot"] {
            for slot in ["", "_a", "_b"] {
                let partition = PathBuf::from(format!("/dev/block/by-name/{name}{slot}"));
                // an image that cannot be read here cannot be restored from a backup either
                if let Ok(sha1) = named_backup(&partition) {
                    needed.push(format!("{KSU_BACKUP_FILE_PREFIX}{sha1}"));
                }
            }
        }
        for entry in dir.flatten() {
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            if let Some(name) = path.file_name() {
                let name = name.to_string_lossy().to_string();
                if !needed.contains(&name)
                    && name.starts_with(KSU_BACKUP_FILE_PREFIX)
                    && std::fs::remove_file(path).is_ok()
                {
                    println!("- removed {name}");
                }
            }
        }
        Ok(())
    }

    pub(super) fn flash_partition(partition: &str, data: &[u8]) -> Result<()> {
        let mut blk = std::fs::OpenOptions::new()
            .write(true)
            .truncate(false)
            .create(false)
            .open(partition)
            .with_context(|| format!("open {partition}"))?;
        unsafe {
            const BLKROSET: i32 = libc::_IO(0x12, 93);
            let mut val: libc::c_int = 0;
            if libc::ioctl(blk.as_raw_fd(), BLKROSET, &raw mut val) != 0 {
                bail!("Failed to set rw for {partition}: {}", *libc::__errno());
            }
        }
        // a block device takes what fits before it reports that the rest does not
        let size = blk
            .seek(SeekFrom::End(0))
            .with_context(|| format!("seek end of {partition}"))?;
        ensure!(
            data.len() as u64 <= size,
            "new boot image ({} bytes) does not fit into {partition} ({size} bytes)",
            data.len()
        );
        blk.rewind()?;
        blk.write_all(data).context("flash boot failed")?;
        blk.sync_all().context("sync boot failed")?;
        Ok(())
    }

    #[allow(clippy::ref_option)]
    pub fn choose_boot_partition(
        kmi: &str,
        is_replace_kernel: bool,
        partition: &Option<String>,
    ) -> String {
        let slot_suffix = get_slot_suffix(false);
        let skip_init_boot = kmi.starts_with("android12-");
        let init_boot_exist =
            Path::new(&format!("/dev/block/by-name/init_boot{slot_suffix}")).exists();

        // if specific partition is specified, use it
        if let Some(part) = partition {
            return match part.as_str() {
                "boot" | "init_boot" | "vendor_boot" => part.clone(),
                _ => "boot".to_string(),
            };
        }

        // if init_boot exists and not skipping it, use it
        if !is_replace_kernel && init_boot_exist && !skip_init_boot {
            return "init_boot".to_string();
        }

        "boot".to_string()
    }

    pub fn get_slot_suffix(ota: bool) -> String {
        let mut slot_suffix = utils::getprop("ro.boot.slot_suffix").unwrap_or_default();
        if !slot_suffix.is_empty() && ota {
            if slot_suffix == "_a" {
                slot_suffix = "_b".to_string();
            } else {
                slot_suffix = "_a".to_string();
            }
        }
        slot_suffix
    }

    pub fn list_available_partitions() -> Vec<String> {
        let slot_suffix = get_slot_suffix(false);
        let candidates = vec!["boot", "init_boot", "vendor_boot"];
        candidates
            .into_iter()
            .filter(|name| Path::new(&format!("/dev/block/by-name/{name}{slot_suffix}")).exists())
            .map(ToString::to_string)
            .collect()
    }

    pub(super) fn auto_boot_partition_path(
        kmi: &str,
        ota: bool,
        is_replace_kernel: bool,
        partition: &Option<String>,
    ) -> PathBuf {
        let slot_suffix = get_slot_suffix(ota);
        let name = choose_boot_partition(kmi, is_replace_kernel, partition);
        PathBuf::from(format!("/dev/block/by-name/{name}{slot_suffix}"))
    }

    fn is_patched(image: &PathBuf) -> Result<bool> {
        let data = super::map_file(image)?;
        let boot_image = super::parse_boot_image(&data)?;
        let ramdisk = boot_image.get_blocks().get_ramdisk();
        let (cpio, _) = super::extract_ramdisk(ramdisk.context("no ramdisk")?)?;
        Ok(cpio.exists("kernelsu.ko"))
    }

    /// The patched partition of the running slot: the default one, else another one that
    /// boot-patch offers (--partition).
    pub fn patched_boot_partition() -> Option<PathBuf> {
        let kmi = get_current_kmi().unwrap_or_default();
        std::iter::once(None)
            .chain(list_available_partitions().into_iter().map(Some))
            .map(|partition| auto_boot_partition_path(&kmi, false, false, &partition))
            .find(|path| is_patched(path).unwrap_or(false))
    }

    #[cfg(target_os = "android")]
    pub(super) fn post_ota() -> Result<()> {
        use crate::{assets::BOOTCTL_PATH, defs::ADB_DIR};
        // bootctl ships for arm64 only (bin/aarch64): elsewhere, as without a boot HAL, the slot
        // stays as it is
        if cfg!(not(target_arch = "aarch64")) {
            println!("- bootctl not available, active slot not switched");
            return Ok(());
        }
        let status = Command::new(BOOTCTL_PATH).arg("hal-info").status()?;
        if !status.success() {
            return Ok(());
        }

        let current_slot = Command::new(BOOTCTL_PATH)
            .arg("get-current-slot")
            .output()?;
        ensure!(
            current_slot.status.success(),
            "bootctl get-current-slot failed"
        );
        let current_slot = String::from_utf8(current_slot.stdout)?;
        let current_slot = current_slot.trim();
        let target_slot = i32::from(current_slot == "0");

        let status = Command::new(BOOTCTL_PATH)
            .args(["set-active-boot-slot", target_slot.to_string().as_str()])
            .status()?;
        ensure!(
            status.success(),
            "bootctl set-active-boot-slot {target_slot} failed"
        );

        let post_fs_data = Path::new(ADB_DIR).join("post-fs-data.d");
        utils::ensure_dir_exists(&post_fs_data)?;
        let post_ota_sh = post_fs_data.join("post_ota.sh");

        let sh_content = format!(
            r"
{BOOTCTL_PATH} mark-boot-successful
rm -f {BOOTCTL_PATH}
rm -f /data/adb/post-fs-data.d/post_ota.sh
"
        );

        // complete and executable before it appears in post-fs-data.d (the temp file sits outside
        // it, so a half-written copy is never run)
        let tmp = Path::new(ADB_DIR).join(".post_ota.sh.tmp");
        // synced before the rename: an empty script would never mark the new slot successful
        let written = crate::android::utils::write_synced(&tmp, sh_content.as_bytes())
            .and_then(|()| std::fs::set_permissions(&tmp, std::fs::Permissions::from_mode(0o755)))
            .and_then(|()| std::fs::rename(&tmp, &post_ota_sh));
        if let Err(e) = written {
            let _ = std::fs::remove_file(&tmp);
            return Err(e.into());
        }

        Ok(())
    }
}

#[cfg(target_os = "android")]
pub use android::*;

fn map_file(file: &PathBuf) -> Result<Mmap> {
    let mut f = File::open(file).with_context(|| format!("open {}", file.display()))?;
    let len = f
        .seek(SeekFrom::End(0))
        .with_context(|| format!("seek end of {}", file.display()))? as usize;
    let mmap = unsafe { MmapOptions::new().len(len).map(&f)? };
    Ok(mmap)
}

/// KMIs whose ABI broke within one Android release, so modules are built per
/// KMI generation (named `<kmi>-kg<generation>`). Generations are ascending.
const KMI_GENERATIONS: &[(&str, &[u32])] = &[("android17-6.18", &[5, 6])];

/// Formats a KMI name such as `android15-6.6`, appending `-kg<N>` for KMIs
/// listed in [`KMI_GENERATIONS`]. The newest generation not exceeding the
/// running one is chosen; an unknown generation selects the newest.
pub fn format_kmi(android_version: &str, kernel_version: &str, generation: Option<u32>) -> String {
    let kmi = format!("{android_version}-{kernel_version}");
    let Some((_, generations)) = KMI_GENERATIONS.iter().find(|(name, _)| *name == kmi) else {
        return kmi;
    };
    let chosen = generation
        .and_then(|current| generations.iter().rev().find(|g| **g <= current))
        .or_else(|| match generation {
            Some(_) => generations.first(),
            None => generations.last(),
        });
    match chosen {
        Some(g) => format!("{kmi}-kg{g}"),
        None => kmi,
    }
}

pub fn parse_kmi(buffer: &[u8]) -> Result<String> {
    let re = Regex::new(r"(\d+\.\d+)(?:\S+)?(android\d+)(?:-(\d+))?")
        .context("Failed to compile regex")?;
    buffer
        .windows(4)
        .enumerate()
        .filter(|(_, x)| {
            x[1] == b'.'
                && x[2].is_ascii_digit()
                && match x[0] {
                    b'5' => x[3].is_ascii_digit(),
                    b'6'..=b'9' => true,
                    _ => false,
                }
        })
        .find_map(|(i, _)| {
            let a = &buffer[i..buffer.len().min(i + 100)];
            if let Some(e) = a.iter().position(|c| *c == 0)
                && let Ok(s) = std::str::from_utf8(&a[..e])
                && let Some(caps) = re.captures(s)
                && let (Some(kernel_version), Some(android_version)) = (caps.get(1), caps.get(2))
            {
                let generation = caps.get(3).and_then(|m| m.as_str().parse().ok());
                Some(format_kmi(
                    android_version.as_str(),
                    kernel_version.as_str(),
                    generation,
                ))
            } else {
                None
            }
        })
        .ok_or_else(|| {
            println!("- Failed to get KMI version");
            anyhow!("Try to choose LKM manually")
        })
}

fn parse_kmi_from_kernel(kernel: &PathBuf) -> Result<String> {
    let data = std::fs::read(kernel).context("Failed to read kernel file")?;
    // android-bootimg panics when it is asked to unpack LZO
    ensure!(!data.starts_with(b"\x89LZO"), "LZO kernel is not supported");
    // it unpacks a file (Image.gz, Image.lz4) only when it is read as a ramdisk
    let file = BootImage::parse_raw_ramdisk(&data)?;
    let block = file.get_blocks().get_ramdisk().context("empty kernel")?;
    let mut output = Vec::<u8>::new();
    block.dump(&mut output, false)?;
    parse_kmi(&output)
}

fn parse_kmi_from_boot(image: &PathBuf) -> Result<String> {
    let image = map_file(image)?;
    let bootimage = parse_boot_image(&image)?;
    if let Some(kernel) = bootimage.get_blocks().get_kernel() {
        // android-bootimg panics when it is asked to unpack LZO
        ensure!(
            !kernel.get_data().starts_with(b"\x89LZO"),
            "LZO kernel is not supported"
        );
        let mut output = Vec::<u8>::new();
        kernel.dump(&mut output, false)?;
        parse_kmi(&output)
    } else {
        bail!("no kernel found in boot image")
    }
}

/// For vendor boot, prefer the `init_boot` ramdisk entry over the one with empty name,
/// matching the original magiskboot lookup order (init_boot.cpio before ramdisk.cpio).
fn extract_ramdisk(ramdisk_image: &RamdiskImage) -> Result<(Cpio, Option<usize>)> {
    // android-bootimg panics when it is asked to unpack LZO
    let ensure_not_lzo = |data: &[u8]| -> Result<()> {
        ensure!(
            !data.starts_with(b"\x89LZO"),
            "LZO ramdisk is not supported"
        );
        Ok(())
    };
    if ramdisk_image.is_vendor_ramdisk() {
        let (pos, target) = ramdisk_image
            .iter_vendor_ramdisk()
            .enumerate()
            .find(|e| e.1.get_name_raw() == b"init_boot")
            .or_else(|| {
                ramdisk_image
                    .iter_vendor_ramdisk()
                    .enumerate()
                    .find(|e| e.1.get_name_raw() == b"")
            })
            .ok_or_else(|| anyhow!("No suitable vendor ramdisk entry found"))?;
        ensure_not_lzo(target.get_data())?;
        let mut buf = Vec::<u8>::new();
        target.dump(&mut buf, false)?;
        Ok((Cpio::load_from_data(&buf)?, Some(pos)))
    } else {
        let mut buf = Vec::<u8>::new();
        let mut data = ramdisk_image.get_data();
        if data.starts_with(b"\x1f\x8b") {
            // android-bootimg fills a smaller --ramdisk result with zeros, but refuses to read them
            while data.iter().any(|b| *b != 0) {
                let mut part = GzDecoder::new(data);
                part.read_to_end(&mut buf)?;
                data = part.into_inner();
            }
        } else {
            ensure_not_lzo(data)?;
            ramdisk_image.dump(&mut buf, false)?;
        }
        Ok((Cpio::load_from_data(&buf)?, None))
    }
}

fn v2_recovery_dtbo_offset(header: &BootHeader<'_>) -> u64 {
    if header.get_recovery_dtbo_size() == 0 {
        return 0;
    }
    let page = u64::from(header.get_page_size());
    let sizes = [
        header.get_kernel_size(),
        header.get_ramdisk_size(),
        header.get_second_size(),
    ];
    sizes.into_iter().fold(page, |offset, size| {
        offset + u64::from(size).next_multiple_of(page)
    })
}

/// An image without AVB data flashed over a larger part of a signed one leaves the old footer at
/// the end of the partition. android-bootimg refuses a footer that points to no vbmeta, so cut it
/// off: like magiskboot, take the image as one without AVB.
pub(crate) fn without_stale_avb_footer(data: &[u8]) -> &[u8] {
    let Some((image, footer)) = data.split_last_chunk::<{ AvbFooter::SIZE }>() else {
        return data;
    };
    let vbmeta = AvbFooter { data: footer }.get_vbmeta_offset() as usize;
    if footer.starts_with(b"AVBf") && !data.get(vbmeta..).is_some_and(|v| v.starts_with(b"AVB0")) {
        image
    } else {
        data
    }
}

fn parse_boot_image(data: &[u8]) -> Result<BootImage<'_>> {
    if data.starts_with(b"ANDROID!") {
        // android-bootimg slices the header and aligns blocks before returning.
        // The largest Android header (v2) fits in every supported first page.
        let header_size = usize::from(BOOT_HEADER_V2.total_size);
        ensure!(data.len() >= header_size, "Truncated Android boot header");
        let header = BootHeader::parse(data)?;
        let ver = header.get_header_version();
        ensure!(ver >= 2, "bootimage version {ver} is not supported!");
        if ver == 2 {
            let page = header.page_size();
            ensure!(
                page.is_power_of_two() && (header_size..=data.len()).contains(&page),
                "Invalid v2 boot page size: {page}"
            );
            // The parser reads blocks sequentially, ignoring the declared offset.
            ensure!(
                header.get_recovery_dtbo_size() == 0
                    || header.get_recovery_dtbo_offset() == v2_recovery_dtbo_offset(&header),
                "Unexpected v2 recovery DTBO offset"
            );
        }
    }
    BootImage::parse(without_stale_avb_footer(data))
}

// android-bootimg copies the v2 blocks and updates their sizes, but leaves
// recovery_dtbo_offset and id unchanged. Match AOSP mkbootimg on the new bytes.
pub fn update_v2_header(data: &mut [u8], cmdline: Option<&str>) -> Result<()> {
    use sha1::{Digest, Sha1};

    let header = BootHeader::parse(data)?;
    let page = header.page_size();
    let recovery_offset = v2_recovery_dtbo_offset(&header);
    let mut hash = Sha1::new();
    let mut pos = page;
    for size in [
        header.get_kernel_size(),
        header.get_ramdisk_size(),
        header.get_second_size(),
        header.get_recovery_dtbo_size(),
        header.get_dtb_size(),
    ] {
        let end = pos
            .checked_add(size as usize)
            .context("Invalid v2 block size")?;
        hash.update(data.get(pos..end).context("Truncated v2 boot image")?);
        // Even absent blocks contribute a little-endian zero length.
        hash.update(size.to_le_bytes());
        pos = end.next_multiple_of(page);
    }

    let offset = usize::from(BOOT_HEADER_V2.offset_recovery_dtbo_offset);
    data[offset..offset + 8].copy_from_slice(&recovery_offset.to_le_bytes());
    let id = usize::from(BOOT_HEADER_V2.offset_id);
    let digest = hash.finalize();
    data[id..id + digest.len()].copy_from_slice(&digest);
    data[id + digest.len()..id + usize::from(BOOT_HEADER_V2.size_id)].fill(0);

    // v2 splits the command line across two NUL-terminated fields around id.
    // The library only overrides the first, leaving any old suffix in place.
    if let Some(cmdline) = cmdline {
        let start = usize::from(BOOT_HEADER_V2.offset_cmdline);
        let end = usize::from(BOOT_HEADER_V2.offset_recovery_dtbo_size);
        let (first, rest) = data[start..end].split_at_mut(usize::from(BOOT_HEADER_V2.size_cmdline));
        let extra = &mut rest[usize::from(BOOT_HEADER_V2.size_id)..];
        let (prefix, suffix) = cmdline
            .as_bytes()
            .split_at(cmdline.len().min(first.len() - 1));
        ensure!(suffix.len() < extra.len(), "v2 boot cmdline is too long");
        first.fill(0);
        first[..prefix.len()].copy_from_slice(prefix);
        extra.fill(0);
        extra[..suffix.len()].copy_from_slice(suffix);
    }
    Ok(())
}

#[derive(clap::Args, Debug)]
#[allow(clippy::struct_excessive_bools)]
pub struct BootPatchArgs {
    /// boot image path, if not specified, will try to find the boot image automatically
    #[arg(short, long)]
    pub boot: Option<PathBuf>,

    /// kernel image path to replace
    #[arg(short, long)]
    pub kernel: Option<PathBuf>,

    /// LKM module path to replace, if not specified, will use the builtin one
    #[arg(short, long)]
    pub module: Option<PathBuf>,

    /// init to be replaced
    #[arg(short, long)]
    pub init: Option<PathBuf>,

    /// will use another slot when boot image is not specified
    #[cfg(target_os = "android")]
    #[arg(short = 'u', long, default_value = "false")]
    pub ota: bool,

    /// Flash it to boot partition after patch
    #[cfg(target_os = "android")]
    #[arg(short, long, default_value = "false")]
    pub flash: bool,

    /// Force backup source image as stock image
    #[cfg(target_os = "android")]
    #[arg(long, default_value = "false")]
    pub backup: bool,

    /// output path, if not specified, will use current directory
    #[arg(short, long, default_value = None)]
    pub out: Option<PathBuf>,

    /// KMI version, if specified, will use the specified KMI
    #[arg(long, default_value = None)]
    pub kmi: Option<String>,

    /// target partition override (init_boot | boot | vendor_boot)
    #[cfg(target_os = "android")]
    #[arg(long, default_value = None)]
    pub partition: Option<String>,

    /// File name of the output.
    #[arg(long, default_value = None)]
    pub out_name: Option<String>,

    #[command(flatten)]
    config: KsuConfigArgs,

    /// Force enable adbd and disable adbd auth
    #[arg(long, default_value = "false")]
    enable_adbd: bool,

    /// Extra cmdline to append to boot image header
    #[arg(long, default_value = None)]
    cmdline: Option<String>,

    /// Add more adb_debug prop
    #[arg(long, required = false)]
    adb_debug_prop: Option<String>,

    /// Do not (re-)install kernelsu, only modify configs (allow_shell, etc.)
    #[arg(long, default_value = "false")]
    no_install: bool,

    /// Block what module loading (default: keep the image's list, else
    /// vr,vklp,vklp_smaps_rollup,oplus_secure_guard,oplus_secure_guard_new,mkp)
    #[arg(long, value_name = "NAMES")]
    block_modules: Option<String>,

    #[cfg(not(target_os = "android"))]
    #[arg(long, default_value = "aarch64")]
    arch: String,

    /// Patching ramdisk instead of boot image. This is used for AVD ramdisk
    #[arg(long, default_value = "false")]
    ramdisk: bool,
}

/// KernelSU module params, stored in ramdisk `/ksu_config` (boot-patch) or the
/// injected capsule (boot-patch-v2).
#[derive(clap::Args, Debug, Default)]
pub struct KsuConfigArgs {
    /// Always allow shell to get root permission
    #[arg(long, default_value = "false")]
    allow_shell: bool,

    /// Do not load custom rc
    #[arg(long, default_value = "false")]
    no_custom_rc: bool,

    /// Do not run module preinit actions
    #[arg(long, default_value = "false")]
    no_preinit: bool,

    /// Force a kernel feature to a value at boot, e.g. `su_compat=0`.
    /// Forced features can not be changed or loaded by userspace. Can be repeated.
    #[arg(long, value_name = "FEATURE=VALUE", value_parser = parse_force_feature)]
    force_feature: Vec<(FeatureId, u64)>,
}

impl KsuConfigArgs {
    /// Set the full state of these options in `config`, other entries are kept.
    pub fn apply(&self, config: &mut Vec<String>) {
        set_config_flag(config, "no custom rc", "norc=1", self.no_custom_rc);
        set_config_flag(config, "allow shell", "allow_shell=1", self.allow_shell);
        set_config_flag(config, "no preinit", "preinit=0", self.no_preinit);

        config.retain(|v| !v.starts_with("force_feature="));
        if !self.force_feature.is_empty() {
            let mut entries = Vec::with_capacity(self.force_feature.len());
            for (feature_id, value) in &self.force_feature {
                println!("- Forcing feature {} to {value}", feature_id.name());
                entries.push(format!("{}:{value}", feature_id.name()));
            }
            config.push(format!("force_feature={}", entries.join(",")));
        }
    }
}

fn set_config_flag(config: &mut Vec<String>, name: &str, value: &str, add: bool) {
    let has_value = config.iter().any(|v| v == value);

    if add {
        println!("- Adding {name} config");
        if !has_value {
            config.push(value.to_owned());
        }
    } else if has_value {
        println!("- Removing {name} config");
        config.retain(|v| v != value);
    }
}

fn parse_force_feature(s: &str) -> Result<(FeatureId, u64)> {
    let (name, value) = s
        .split_once('=')
        .context("expected FEATURE=VALUE, e.g. su_compat=0")?;
    let value = value
        .parse()
        .with_context(|| format!("invalid value for feature {name}: {value}"))?;
    Ok((parse_feature_id(name)?, value))
}

pub fn patch(args: BootPatchArgs) -> Result<()> {
    let inner = move || {
        let BootPatchArgs {
            boot: image,
            init,
            kernel,
            module: kmod,
            out,
            kmi,
            out_name,
            config,
            enable_adbd,
            adb_debug_prop,
            cmdline,
            no_install,
            block_modules,
            #[cfg(target_os = "android")]
            ota,
            #[cfg(target_os = "android")]
            flash,
            #[cfg(target_os = "android")]
            backup,
            #[cfg(target_os = "android")]
            partition,
            #[cfg(not(target_os = "android"))]
            arch,
            ramdisk,
        } = args;

        if let Some(modules) = &block_modules {
            ensure!(
                valid_block_modules(modules),
                "blocked preset module list must be at most 255 bytes and contain only letters, digits, '_' or '-'"
            );
        }

        println!("{}", banner::print_banner());

        #[cfg(target_os = "android")]
        let patch_file = image.is_some();

        #[cfg(target_os = "android")]
        if !patch_file {
            ensure_gki_kernel()?;
        }

        let is_replace_kernel = kernel.is_some();

        if ramdisk && is_replace_kernel {
            bail!("incompatiable option: --ramdisk and --kernel")
        }

        #[cfg(target_os = "android")]
        if ramdisk && flash {
            bail!("incompatiable option: --ramdisk and --flash")
        }

        if is_replace_kernel {
            ensure!(
                init.is_none() && kmod.is_none(),
                "init and module must not be specified."
            );
        }

        // None means --no-install: preserve the marker for the existing LKM.
        let bundled_lkm = (!no_install).then_some(kmod.is_none());

        let kmi = kmi.map_or_else(
            || -> Result<_> {
                if kmod.is_some() || (no_install && image.is_some()) {
                    return Ok(String::new());
                }
                // the module has to fit the kernel of the new image, not the running one
                if let Some(image_path) = &image
                    && !ramdisk
                {
                    let source = kernel.as_ref().unwrap_or(image_path);
                    println!(
                        "- Trying to auto detect KMI version for {}",
                        source.display()
                    );
                    let detected = if is_replace_kernel {
                        parse_kmi_from_kernel(source)
                    } else {
                        parse_kmi_from_boot(source)
                    };
                    if detected.is_ok() {
                        return detected;
                    }
                }
                #[cfg(target_os = "android")]
                if ota {
                    let slot_suffix = get_slot_suffix(true);
                    println!("- Trying to auto detect KMI version from boot");
                    return parse_kmi_from_boot(&PathBuf::from(&format!(
                        "/dev/block/by-name/boot{slot_suffix}"
                    )));
                }
                #[cfg(target_os = "android")]
                match get_current_kmi() {
                    Ok(value) => {
                        return Ok(value);
                    }
                    Err(e) => {
                        println!("- {e}");
                    }
                }
                Ok(if ramdisk {
                    bail!("please specify kmi manually")
                } else if let Some(image_path) = &image {
                    println!(
                        "- Trying to auto detect KMI version for {}",
                        image_path.display()
                    );
                    parse_kmi_from_boot(image_path)?
                } else if let Some(kernel_path) = &kernel {
                    println!(
                        "- Trying to auto detect KMI version for {}",
                        kernel_path.display()
                    );
                    parse_kmi_from_kernel(kernel_path)?
                } else {
                    String::new()
                })
            },
            Ok,
        )?;

        let boot_image_file = if let Some(image) = image {
            ensure!(image.exists(), "boot image not found");
            std::fs::canonicalize(image)?
        } else {
            #[cfg(target_os = "android")]
            {
                auto_boot_partition_path(&kmi, ota, is_replace_kernel, &partition)
            }
            #[cfg(not(target_os = "android"))]
            {
                bail!("Please specify a boot image");
            }
        };

        #[cfg(target_os = "android")]
        println!("- Bootdevice: {}", boot_image_file.display());

        // try extract bootctl
        #[cfg(target_os = "android")]
        let _ = assets::ensure_binaries(false);

        println!("- Parsing boot image");

        let boot_image_data = map_file(&boot_image_file)?;
        let boot_image = match if ramdisk {
            BootImage::parse_raw_ramdisk(&boot_image_data)
        } else {
            parse_boot_image(&boot_image_data)
        } {
            Ok(b) => b,
            Err(e) => bail!("Failed to parse boot image: {e}"),
        };

        let kernel_data = kernel.as_ref().map(map_file).transpose()?;

        let kernelsu_ko: Box<dyn AsRef<[u8]>> = if no_install {
            Box::new(Vec::<u8>::new())
        } else if let Some(kmod_path) = kmod {
            Box::new(map_file(&kmod_path)?)
        } else {
            #[cfg(target_os = "android")]
            {
                println!("- KMI: {kmi}");
                let name = format!("{kmi}_kernelsu.ko");
                Box::new(
                    assets::get_asset(&name).with_context(|| format!("Failed to load {name}"))?,
                )
            }
            #[cfg(not(target_os = "android"))]
            {
                println!("- KMI: {kmi}");
                println!("- Arch: {arch}");
                let name = format!("{arch}/{kmi}_kernelsu.ko");
                Box::new(
                    assets::get_asset(&name).with_context(|| format!("Failed to load {name}"))?,
                )
            }
        };

        let ksu_init: Box<dyn AsRef<[u8]>> = if no_install {
            Box::new(Vec::<u8>::new())
        } else if let Some(init_path) = init {
            Box::new(map_file(&init_path)?)
        } else {
            #[cfg(not(target_os = "android"))]
            {
                Box::new(
                    assets::get_asset(&format!("{arch}/ksuinit"))
                        .context("Failed to load ksuinit")?,
                )
            }
            #[cfg(target_os = "android")]
            {
                Box::new(assets::get_asset("ksuinit").context("Failed to load ksuinit")?)
            }
        };

        let (mut cpio, vendor_ramdisk_idx) =
            if let Some(ramdisk_image) = boot_image.get_blocks().get_ramdisk() {
                extract_ramdisk(ramdisk_image)?
            } else {
                println!("- No ramdisk, create by default");
                (Cpio::new(), None)
            };

        if !no_install {
            ensure!(
                !cpio.is_magisk_patched(),
                "Cannot work with Magisk patched image"
            );

            println!("- Adding KernelSU LKM");
            let is_kernelsu_patched = cpio.exists("kernelsu.ko");

            if !is_kernelsu_patched && cpio.exists("init") {
                cpio.mv("init", "init.real")?;
            }

            cpio.add("init", CpioEntry::regular(0o755, ksu_init))?;
            cpio.add("kernelsu.ko", CpioEntry::regular(0o755, kernelsu_ko))?;

            #[cfg(target_os = "android")]
            if (backup || (!is_kernelsu_patched && flash))
                && let Err(e) = do_backup(&mut cpio, &boot_image_file)
            {
                println!("- Backup stock image failed: {e:?}");
                // a backup asked for with --backup must exist before anything is flashed
                if backup {
                    return Err(e);
                }
            }
        }

        let mut ksu_config: Vec<String> = cpio
            .entry_by_name("ksu_config")
            .and_then(CpioEntry::data)
            .and_then(|v| str::from_utf8(v).ok())
            .map(|v| v.split(' ').map(std::borrow::ToOwned::to_owned).collect())
            .unwrap_or_default();

        config.apply(&mut ksu_config);
        if let Some(bundled) = bundled_lkm {
            set_config_flag(&mut ksu_config, "bundled LKM", "bundled=1", bundled);
        }

        if ksu_config.is_empty() {
            cpio.rm("ksu_config", false);
        } else {
            let data = ksu_config.join(" ").into_bytes();
            cpio.add("ksu_config", CpioEntry::regular(0o644, Box::new(data)))?;
        }

        // remove legacy config file
        cpio.rm("allow_shell", false);

        {
            let modules = block_modules_entry(
                block_modules,
                // an empty file (block nothing) has no data
                cpio.entry_by_name(KSU_BLOCK_MODULES_CONFIG)
                    .map(|entry| entry.data().unwrap_or_default()),
            );
            if !modules.is_empty() {
                println!("- Blocking modules: {modules}");
            }
            cpio.add(
                KSU_BLOCK_MODULES_CONFIG,
                CpioEntry::regular(0o644, Box::new(modules.into_bytes())),
            )?;
        }

        if enable_adbd || adb_debug_prop.is_some() {
            println!("- Adding adb_debug props");
            cpio.add(
                "force_debuggable",
                CpioEntry::regular(0o644, Box::new(Vec::<u8>::new())),
            )?;

            let mut prop = Vec::<u8>::new();
            if enable_adbd {
                println!("- Adding props to enable adbd");
                prop.extend_from_slice(
                    b"ro.debuggable=1\nro.force.debuggable=1\nro.adb.secure=0\n",
                );
            }
            if let Some(extra) = adb_debug_prop {
                println!("- Adding custom props");
                prop.extend_from_slice(extra.as_bytes());
            }
            cpio.add("adb_debug.prop", CpioEntry::regular(0o644, Box::new(prop)))?;
        } else {
            if cpio.exists("force_debuggable") {
                println!("- Removing /force_debuggable");
                cpio.rm("force_debuggable", false);
            }
            if cpio.exists("adb_debug.prop") {
                println!("- Removing /adb_debug.prop");
                cpio.rm("adb_debug.prop", false);
            }
        }

        let new_boot_bytes = repack_with_ramdisk(
            &boot_image,
            &cpio,
            vendor_ramdisk_idx,
            kernel_data,
            cmdline.as_deref(),
        )?;

        // Free the source mmap so the boot partition is no longer mapped read-only,
        // otherwise some kernels reject the subsequent write.
        drop(boot_image);
        drop(boot_image_data);

        #[cfg(target_os = "android")]
        if flash {
            println!("- Flashing new boot image");
            let bootdevice = boot_image_file.display().to_string();
            flash_partition(&bootdevice, &new_boot_bytes)?;
            if ota {
                post_ota()?;
            }
        }

        #[cfg(target_os = "android")]
        let should_write_output = patch_file || !flash || out_name.is_some() || out.is_some();
        #[cfg(not(target_os = "android"))]
        let should_write_output = true;

        if should_write_output {
            let output_dir = out.map_or_else(std::env::current_dir, Ok)?;
            let output_image = match out_name {
                Some(name) => output_dir.join(name),
                None => create_default_output(&output_dir, "kernelsu_patched")
                    .context("write out new boot failed")?,
            };
            write_output_image(&output_image, &new_boot_bytes)
                .context("write out new boot failed")?;
            println!("- Output file is written to");
            println!("- {}", output_image.display().to_string().trim_matches('"'));
        }

        println!("- Done!");
        Ok(())
    };

    let result = inner();
    if let Err(ref e) = result {
        println!("- Patch Error: {e}");
    }
    result
}

#[derive(clap::Args, Debug)]
pub struct BootRestoreArgs {
    /// boot image path, if not specified, will try to find the boot image automatically
    #[arg(short, long)]
    pub boot: Option<PathBuf>,

    /// Flash it to boot partition after restore
    #[cfg(target_os = "android")]
    #[arg(short, long, default_value = "false")]
    pub flash: bool,

    /// Output path. If not specified, will use current directory.
    /// If specified, the boot image will be written to the directory
    /// even if --flash is specified.
    #[cfg(target_os = "android")]
    #[arg(short, long, default_value = None)]
    pub out: Option<PathBuf>,

    /// Output path. If not specified, will use current directory.
    #[cfg(not(target_os = "android"))]
    #[arg(short, long, default_value = None)]
    pub out: Option<PathBuf>,

    /// File name of the output.
    #[arg(long, default_value = None)]
    pub out_name: Option<String>,
}

pub fn restore(args: BootRestoreArgs) -> Result<()> {
    let BootRestoreArgs {
        boot: image,
        out_name,
        out,
        #[cfg(target_os = "android")]
        flash,
    } = args;

    #[cfg(target_os = "android")]
    let kmi = get_current_kmi().unwrap_or_default();

    #[cfg(target_os = "android")]
    let image_supplied = image.is_some();

    let boot_image_file = if let Some(image) = image {
        ensure!(image.exists(), "boot image not found");
        std::fs::canonicalize(image)?
    } else {
        #[cfg(target_os = "android")]
        {
            patched_boot_partition()
                .unwrap_or_else(|| auto_boot_partition_path(&kmi, false, false, &None))
        }
        #[cfg(not(target_os = "android"))]
        {
            bail!("Please specify a boot image");
        }
    };

    #[cfg(target_os = "android")]
    println!("- Bootdevice: {}", boot_image_file.display());

    println!("- Unpacking boot image");
    let bootimage_data = map_file(&boot_image_file)?;
    let boot_image = parse_boot_image(&bootimage_data)?;

    let (mut cpio, vendor_ramdisk_idx) =
        if let Some(ramdisk_image) = boot_image.get_blocks().get_ramdisk() {
            extract_ramdisk(ramdisk_image)?
        } else {
            bail!("No compatible ramdisk found.")
        };

    ensure!(
        cpio.exists("kernelsu.ko"),
        "boot image is not patched by KernelSU"
    );

    #[cfg(target_os = "android")]
    let mut stock_boot: Option<PathBuf> = None;

    #[cfg(target_os = "android")]
    if let Some(backup_file) = cpio.entry_by_name(BACKUP_FILENAME) {
        let sha = String::from_utf8(backup_file.data().unwrap_or_default().to_vec())?;
        let sha = sha.trim();
        let backup_path =
            PathBuf::from(KSU_BACKUP_DIR).join(format!("{KSU_BACKUP_FILE_PREFIX}{sha}"));
        if backup_path.is_file() {
            // flash only a backup whose content still matches the sha1 in its name
            if calculate_sha1(&backup_path).is_ok_and(|actual| backup_sha1_matches(sha, &actual)) {
                println!("- Using backup file {}", backup_path.display());
                stock_boot = Some(backup_path);
            } else {
                println!(
                    "- Warning: backup {} does not match its sha1, not using it",
                    backup_path.display()
                );
            }
        } else {
            println!("- Warning: no backup {} found!", backup_path.display());
        }
        // an image file says nothing about the backups that are still needed
        if !(image_supplied && boot_image_file.is_file())
            && let Err(e) = clean_backup(sha)
        {
            println!("- Warning: Cleanup backup image failed: {e}");
        }
    } else {
        println!("- Backup info is absent!");
    }

    #[cfg(target_os = "android")]
    let mut stock_source: Option<PathBuf> = None;

    let new_boot_bytes: Vec<u8> = {
        #[cfg(target_os = "android")]
        {
            if let Some(stock_path) = stock_boot {
                let bytes = std::fs::read(&stock_path)
                    .with_context(|| format!("read stock boot {}", stock_path.display()))?;
                stock_source = Some(stock_path);
                bytes
            } else {
                rebuild_without_ksu(&boot_image, &mut cpio, vendor_ramdisk_idx)?
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            rebuild_without_ksu(&boot_image, &mut cpio, vendor_ramdisk_idx)?
        }
    };

    drop(boot_image);
    drop(bootimage_data);

    #[cfg(target_os = "android")]
    if flash {
        if let Some(ref source) = stock_source {
            println!("- Flashing new boot image from {}", source.display());
        } else {
            println!("- Flashing new boot image");
        }
        let bootdevice = boot_image_file.display().to_string();
        flash_partition(&bootdevice, &new_boot_bytes)?;
    }

    #[cfg(target_os = "android")]
    let should_write_output = image_supplied || !flash || out_name.is_some() || out.is_some();
    #[cfg(not(target_os = "android"))]
    let should_write_output = true;

    if should_write_output {
        let output_dir = out.map_or_else(std::env::current_dir, Ok)?;
        let output_image = match out_name {
            Some(name) => output_dir.join(name),
            None => create_default_output(&output_dir, "kernelsu_restore")
                .context("copy out new boot failed")?,
        };
        write_output_image(&output_image, &new_boot_bytes).context("copy out new boot failed")?;
        println!("- Output file is written to");
        println!("- {}", output_image.display().to_string().trim_matches('"'));
    }

    println!("- Done!");
    Ok(())
}

/// `expected` is the sha1 named by the ramdisk (and in the backup file name): a 40-digit
/// lowercase hex string equal to the backup's actual sha1
#[cfg(any(target_os = "android", test))]
fn backup_sha1_matches(expected: &str, actual: &str) -> bool {
    expected.len() == 40
        && expected
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        && expected == actual
}

/// GKI kernels are 5.10 and later (major, minor, patch)
#[cfg(any(target_os = "android", test))]
fn is_gki_version((major, minor, _patch): (i32, i32, i32)) -> bool {
    major > 5 || (major == 5 && minor >= 10)
}

/// Undo what boot-patch adds to the ramdisk: the module, ksud's configs and the adb debug props
/// (boot-patch itself drops those two unless --enable-adbd/--adb-debug-prop asks for them), and
/// put the original init back.
fn remove_ksu_entries(cpio: &mut Cpio) -> Result<()> {
    for name in [
        "kernelsu.ko",
        "ksu_config",
        KSU_BLOCK_MODULES_CONFIG,
        "force_debuggable",
        "adb_debug.prop",
    ] {
        cpio.rm(name, false);
    }
    if cpio.exists("init.real") {
        cpio.mv("init.real", "init")?;
    } else if cpio
        .entry_by_name("init")
        .and_then(CpioEntry::data)
        .is_some_and(is_ksuinit)
    {
        // the stock ramdisk had no /init (boot-patch adds one without moving anything): drop
        // ksuinit, but never an /init that is not ksuinit's
        cpio.rm("init", false);
    }
    Ok(())
}

/// ksuinit logs "Hello, KernelSU!" at start (userspace/ksuinit/src/init.rs, unchanged since
/// ksuinit was added); no stock init carries that string.
fn is_ksuinit(data: &[u8]) -> bool {
    const MARKER: &[u8] = b"Hello, KernelSU!";
    data.windows(MARKER.len()).any(|w| w == MARKER)
}

fn rebuild_without_ksu(
    boot_image: &BootImage<'_>,
    cpio: &mut Cpio,
    vendor_ramdisk_idx: Option<usize>,
) -> Result<Vec<u8>> {
    println!("- Removing KernelSU from boot image");
    remove_ksu_entries(cpio)?;

    repack_with_ramdisk(boot_image, cpio, vendor_ramdisk_idx, None, None)
}

fn repack_with_ramdisk(
    boot_image: &BootImage<'_>,
    cpio: &Cpio,
    vendor_ramdisk_idx: Option<usize>,
    kernel: Option<Mmap>,
    cmdline: Option<&str>,
) -> Result<Vec<u8>> {
    let mut patcher = BootImagePatchOption::new(boot_image);
    let v2 = matches!(
        boot_image.get_header().get_version(),
        BootImageVersion::Android(2)
    );
    if let Some(value) = cmdline {
        if !v2 {
            patcher.override_cmdline(value.as_bytes());
        }
        println!("- Set cmdline to: {value}");
    }
    if let Some(kernel) = kernel {
        println!("- Adding Kernel");
        // android-bootimg tells the packing of a file only when it is read as a ramdisk
        let packing = |data: &[u8]| -> Result<_> {
            let file = BootImage::parse_raw_ramdisk(data)?;
            let block = file.get_blocks().get_ramdisk();
            Ok(block.map(RamdiskImage::get_compress_format))
        };
        let old = boot_image
            .get_blocks()
            .get_kernel()
            .context("no kernel found in boot image")?;
        let (old, new, plain) = (packing(old.get_data())?, packing(&kernel)?, packing(b"\0")?);
        // it does not know zstd (Image.zst) and takes it for a plain kernel
        let zstd = kernel.starts_with(b"\x28\xb5\x2f\xfd");
        ensure!(
            new == old || (new == plain && !zstd) || old == plain,
            "the new kernel is compressed in another format than the kernel in the boot image, decompress it first"
        );
        // only a plain kernel is compressed like the old one
        patcher.replace_kernel(Box::new(Cursor::new(kernel)), new == old);
    }

    let mut new_cpio = Vec::<u8>::new();
    cpio.dump(&mut new_cpio)?;

    println!("- Repacking boot image");
    if let Some(idx) = vendor_ramdisk_idx {
        patcher.replace_vendor_ramdisk(idx, Box::new(Cursor::new(new_cpio)), false);
    } else {
        patcher.replace_ramdisk(Box::new(Cursor::new(new_cpio)), false);
    }

    let mut buf = Cursor::new(Vec::<u8>::new());
    patcher.patch(&mut buf)?;
    let mut data = buf.into_inner();
    if v2 {
        update_v2_header(&mut data, cmdline)?;
    }
    Ok(data)
}

/// Create the file for an image whose name was not given. The name holds whole seconds only: when
/// it is in use, a number is added.
fn create_default_output(dir: &std::path::Path, kind: &str) -> std::io::Result<PathBuf> {
    let name = format!("{kind}_{}", chrono::Utc::now().format("%Y%m%d_%H%M%S"));
    let mut path = dir.join(format!("{name}.img"));
    let mut n = 0;
    while let Err(e) = File::create_new(&path) {
        if e.kind() != std::io::ErrorKind::AlreadyExists {
            return Err(e);
        }
        n += 1;
        path = dir.join(format!("{name}_{n}.img"));
    }
    Ok(path)
}

/// Write an output image; a failed (e.g. short) write removes the partial file instead of
/// leaving a truncated image under the final name. A file that cannot be opened is left alone, and
/// one that has content (it may be the input image) is replaced only by a complete image.
fn write_output_image(path: &std::path::Path, data: &[u8]) -> std::io::Result<()> {
    use std::io::Write;
    let mut file = File::options()
        .write(true)
        .create(true)
        .truncate(false)
        .open(path)?;
    let old = file.metadata()?;
    if old.is_file() && old.len() > 0 {
        // a link keeps pointing to the file
        let target = path.canonicalize()?;
        let dir = target.parent().unwrap_or(&target);
        let mut temp = tempfile::NamedTempFile::new_in(dir)?;
        temp.write_all(data)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            // only root can give a file away
            let _ = std::os::unix::fs::fchown(temp.as_file(), Some(old.uid()), Some(old.gid()));
        }
        // shared storage has no owners and modes of its own
        let _ = temp.as_file().set_permissions(old.permissions());
        temp.as_file().sync_all()?;
        temp.persist(target)?;
        return Ok(());
    }
    file.write_all(data).inspect_err(|_| {
        let _ = std::fs::remove_file(path);
    })
}

#[cfg(test)]
mod tests {
    use std::io::Cursor;

    use android_bootimg::{
        cpio::{Cpio, CpioEntry},
        parser::BootImage,
        patcher::BootImagePatchOption,
    };
    use sha1::{Digest, Sha1};

    use super::{
        DEFAULT_BLOCK_MODULES, EARLIER_DEFAULT_BLOCK_MODULES, KSU_BLOCK_MODULES_CONFIG,
        backup_sha1_matches, block_modules_entry, format_kmi, is_gki_version, parse_boot_image,
        parse_kmi, parse_kmi_from_boot, remove_ksu_entries, repack_with_ramdisk,
        valid_block_modules,
    };

    fn sha1_hex(data: &[u8]) -> String {
        base16ct::lower::encode_string(&Sha1::digest(data))
    }

    #[test]
    fn stock_backup_must_match_the_sha1_in_its_name() {
        let stock = sha1_hex(b"stock boot image");
        assert!(backup_sha1_matches(&stock, &sha1_hex(b"stock boot image")));
        // altered (truncated, overwritten) backup
        assert!(!backup_sha1_matches(&stock, &sha1_hex(b"stock boot imag")));
        // a name without a valid sha1
        let upper = stock.to_uppercase();
        for name in ["", "../../ksud", upper.as_str(), &stock[..39]] {
            assert!(!backup_sha1_matches(name, name));
        }
    }

    #[test]
    fn gki_versions() {
        assert!(is_gki_version((6, 1, 2)));
        assert!(is_gki_version((5, 10, 0)));
        assert!(is_gki_version((6, 12, 30)));
        assert!(!is_gki_version((5, 4, 200)));
        assert!(!is_gki_version((4, 19, 191)));
    }

    #[test]
    fn block_modules_list_to_write() {
        assert_eq!(block_modules_entry(None, None), DEFAULT_BLOCK_MODULES);
        assert_eq!(block_modules_entry(None, Some(b"custom_a,b")), "custom_a,b");
        assert_eq!(
            block_modules_entry(None, Some(b"bad name")),
            DEFAULT_BLOCK_MODULES
        );
        assert_eq!(block_modules_entry(Some(String::new()), Some(b"a")), "");
        assert_eq!(block_modules_entry(Some("x".into()), Some(b"a")), "x");
    }

    #[test]
    fn block_modules_list_limits() {
        let longest = "a".repeat(255);
        for list in ["", "a", "vr,my_mod2", longest.as_str()] {
            assert!(valid_block_modules(list), "{list:?} refused");
        }
        let too_long = "a".repeat(256);
        for list in [
            too_long.as_str(),
            ",",
            ",a",
            "a,",
            "a,,b",
            "a b",
            "a.ko",
            "a\n",
        ] {
            assert!(!valid_block_modules(list), "{list:?} accepted");
        }
    }

    #[test]
    fn list_with_a_dash_is_kept_by_a_repatch() {
        // '-' and '_' name the same module, either may be written
        let kept = block_modules_entry(None, Some(b"foo-bar,baz"));
        assert_eq!(kept.replace('-', "_"), "foo_bar,baz");
    }

    #[test]
    fn output_image_that_cannot_be_opened_is_kept() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("kernelsu_patched.img");
        std::fs::write(&path, b"earlier image").unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o444)).unwrap();
        if super::write_output_image(&path, b"new").is_ok() {
            // running as root: the read-only mode does not stop the open
            return;
        }
        assert_eq!(std::fs::read(&path).unwrap(), b"earlier image");
        let new = dir.path().join("new.img");
        super::write_output_image(&new, b"new image").unwrap();
        assert_eq!(std::fs::read(&new).unwrap(), b"new image");
    }

    #[test]
    fn output_over_a_file_keeps_its_mode_and_the_link_to_it() {
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        let (image, link) = (dir.path().join("boot.img"), dir.path().join("link.img"));
        std::fs::write(&image, b"earlier, longer image").unwrap();
        std::fs::set_permissions(&image, std::fs::Permissions::from_mode(0o640)).unwrap();
        std::os::unix::fs::symlink("boot.img", &link).unwrap();
        super::write_output_image(&link, b"new image").unwrap();
        assert!(std::fs::symlink_metadata(&link).unwrap().is_symlink());
        assert_eq!(std::fs::read(&image).unwrap(), b"new image");
        let mode = std::fs::metadata(&image).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o640);
        assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 2);
    }

    #[test]
    fn output_image_whose_write_fails_is_removed() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("kernelsu_patched.img");
        // /dev/full opens and fails every write (ENOSPC); the link in the temp dir is what goes
        std::os::unix::fs::symlink("/dev/full", &path).unwrap();
        assert!(super::write_output_image(&path, b"new image").is_err());
        assert!(std::fs::symlink_metadata(&path).is_err());
    }

    #[test]
    fn earlier_default_block_list_follows_the_current_default() {
        for old in EARLIER_DEFAULT_BLOCK_MODULES {
            assert_eq!(
                block_modules_entry(None, Some(old.as_bytes())),
                DEFAULT_BLOCK_MODULES
            );
        }
        assert_eq!(
            block_modules_entry(None, Some(DEFAULT_BLOCK_MODULES.as_bytes())),
            DEFAULT_BLOCK_MODULES
        );
        // a custom list, also one close to a default, stays
        assert_eq!(block_modules_entry(None, Some(b"vr,vklp")), "vr,vklp");
    }

    fn add(cpio: &mut Cpio, name: &str, data: &[u8]) {
        cpio.add(name, CpioEntry::regular(0o644, Box::new(data.to_vec())))
            .unwrap();
    }

    #[test]
    fn restore_removes_patch_entries_and_restores_init() {
        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"ksuinit");
        add(&mut cpio, "init.real", b"stock init");
        for name in [
            "kernelsu.ko",
            "ksu_config",
            KSU_BLOCK_MODULES_CONFIG,
            "force_debuggable",
            "adb_debug.prop",
        ] {
            add(&mut cpio, name, b"x");
        }
        add(&mut cpio, "fstab.example", b"keep");
        remove_ksu_entries(&mut cpio).unwrap();
        for name in [
            "init.real",
            "kernelsu.ko",
            "ksu_config",
            KSU_BLOCK_MODULES_CONFIG,
            "force_debuggable",
            "adb_debug.prop",
        ] {
            assert!(!cpio.exists(name), "{name} left in the restored ramdisk");
        }
        assert_eq!(
            cpio.entry_by_name("init").and_then(CpioEntry::data),
            Some(&b"stock init"[..])
        );
        assert!(cpio.exists("fstab.example"));
    }

    #[test]
    fn restore_without_init_real_drops_only_ksuinit() {
        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"\x7fELF..log: Hello, KernelSU!..");
        add(&mut cpio, "kernelsu.ko", b"x");
        remove_ksu_entries(&mut cpio).unwrap();
        assert!(!cpio.exists("init"), "ksuinit left as /init");

        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"\x7fELF..stock init..");
        add(&mut cpio, "kernelsu.ko", b"x");
        remove_ksu_entries(&mut cpio).unwrap();
        assert!(cpio.exists("init"), "a stock /init must never be removed");
    }

    #[test]
    fn restore_of_a_ramdisk_without_patch_entries_is_a_no_op() {
        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"stock init");
        remove_ksu_entries(&mut cpio).unwrap();
        assert!(cpio.exists("init"));
    }

    const PAGE: usize = 2048;

    fn android_header(version: u32) -> Vec<u8> {
        let mut data = vec![0; PAGE];
        data[..8].copy_from_slice(b"ANDROID!");
        data[36..40].copy_from_slice(&(PAGE as u32).to_le_bytes());
        data[40..44].copy_from_slice(&version.to_le_bytes());
        data[1644..1648].copy_from_slice(&1660u32.to_le_bytes());
        data
    }

    #[test]
    fn accepts_v2_but_rejects_older_or_malformed_headers() {
        for version in 0..=1 {
            assert!(parse_boot_image(&android_header(version)).is_err());
        }
        let mut data = android_header(2);
        assert!(parse_boot_image(&data).is_ok());
        assert!(parse_boot_image(&data[..100]).is_err());
        for page in [0u32, 1024, 2000, 4096] {
            data[36..40].copy_from_slice(&page.to_le_bytes());
            assert!(parse_boot_image(&data).is_err());
        }
    }

    #[test]
    fn v2_cmdline_override_replaces_both_fields_without_a_recovery_dtbo() {
        let mut data = android_header(2);
        data[608..1632].fill(b'x');
        let boot = parse_boot_image(&data).unwrap();
        let cmdline = "a".repeat(511) + "tail";
        let output = repack_with_ramdisk(&boot, &Cpio::new(), None, None, Some(&cmdline)).unwrap();
        assert_eq!(&output[64..575], &[b'a'; 511]);
        assert_eq!(output[575], 0);
        assert_eq!(&output[608..612], b"tail");
        assert!(output[612..1632].iter().all(|&b| b == 0));
        let image = parse_boot_image(&output).unwrap();
        assert_eq!(image.get_header().get_recovery_dtbo_offset(), 0);
    }

    #[test]
    fn repacks_v2_with_modern_kernel_and_relocates_recovery_dtbo() {
        let kernel = b"Linux version 6.18.65-android17-6-gabcdef012345\0";
        let mut data = android_header(2);
        // Start with a two-page ramdisk so replacing it moves the following blocks.
        for (field, block) in [
            (8, kernel.as_slice()),
            (16, &[b'r'; PAGE + 1]),
            (24, b"second"),
            (1632, b"dtbo"),
            (1648, b"dtb"),
        ] {
            data[field..field + 4].copy_from_slice(&(block.len() as u32).to_le_bytes());
            data.extend_from_slice(block);
            data.resize(data.len().next_multiple_of(PAGE), 0);
        }
        assert!(parse_boot_image(&data).is_err());
        data[1636..1644].copy_from_slice(&(5 * PAGE as u64).to_le_bytes());
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("boot.img");
        std::fs::write(&path, &data).unwrap();
        assert_eq!(parse_kmi_from_boot(&path).unwrap(), "android17-6.18-kg6");

        let boot = parse_boot_image(&data).unwrap();
        let output = repack_with_ramdisk(&boot, &Cpio::new(), None, None, None).unwrap();
        let repacked = parse_boot_image(&output).unwrap();
        let header = repacked.get_header();
        assert_eq!(header.get_recovery_dtbo_offset(), 4 * PAGE as u64);
        assert_eq!(&output[3 * PAGE..][..6], b"second");
        assert_eq!(&output[4 * PAGE..][..4], b"dtbo");
        assert_eq!(&output[5 * PAGE..][..3], b"dtb");

        let ramdisk = repacked.get_blocks().get_ramdisk().unwrap().get_data();
        let mut hash = Sha1::new();
        for block in [kernel.as_slice(), ramdisk, b"second", b"dtbo", b"dtb"] {
            hash.update(block);
            hash.update((block.len() as u32).to_le_bytes());
        }
        assert_eq!(&header.get_id()[..20], &hash.finalize()[..]);
        assert_eq!(&header.get_id()[20..], &[0; 12]);
    }

    /// Runs `patch` with the given options. No module exists for the architecture "none", so it
    /// stops with an error that names the module it wanted.
    #[cfg(not(target_os = "android"))]
    fn module_wanted(args: &[&str]) -> String {
        #[derive(clap::Parser)]
        struct Cli {
            #[command(flatten)]
            args: super::BootPatchArgs,
        }
        let args = ["ksud", "--arch", "none"].iter().chain(args);
        let cli = <Cli as clap::Parser>::try_parse_from(args).unwrap();
        super::patch(cli.args).unwrap_err().to_string()
    }

    #[test]
    #[cfg(not(target_os = "android"))]
    fn patch_takes_the_kmi_of_the_packed_kernel_unless_one_is_given() {
        let dir = tempfile::tempdir().unwrap();
        let kernel = dir.path().join("kernel");
        let banner = b"\0androidboot\0\x006.6.50-android15-8-gabcdef012345 SMP preempt aarch64\0";
        std::fs::write(&kernel, [&[0; PAGE][..], banner].concat()).unwrap();
        let path = dir.path().join("boot.img");
        let image = path.to_str().unwrap();

        // not packed, gzip, LZ4 legacy: the new kernel is packed like the one it replaces
        for magic in [&b"MZ"[..], b"\x1f\x8b", b"\x02\x21\x4c\x18"] {
            let mut data = android_header(2);
            data[8..12].copy_from_slice(&(magic.len() as u32).to_le_bytes());
            data.extend_from_slice(magic);
            data.resize(2 * PAGE, 0);
            let boot = parse_boot_image(&data).unwrap();
            let kernel = super::map_file(&kernel).unwrap();
            let packed =
                repack_with_ramdisk(&boot, &Cpio::new(), None, Some(kernel), None).unwrap();
            assert!(packed[PAGE..].starts_with(magic) || magic == b"MZ");
            std::fs::write(&path, packed).unwrap();

            assert_eq!(
                module_wanted(&["-b", image]),
                "Failed to load none/android15-6.6_kernelsu.ko"
            );
            assert_eq!(
                module_wanted(&["-b", image, "--kmi", "android14-6.1"]),
                "Failed to load none/android14-6.1_kernelsu.ko"
            );
        }
    }

    #[test]
    #[cfg(not(target_os = "android"))]
    fn patch_takes_the_kmi_of_a_packed_new_kernel() {
        let banner = |release: &str| format!("\0{release} SMP preempt aarch64\0").into_bytes();
        let dir = tempfile::tempdir().unwrap();
        let file = |name: &str| dir.path().join(name).to_str().unwrap().to_owned();
        let mut data = android_header(2);
        let old = banner("6.1.99-android14-11-gabc");
        data[8..12].copy_from_slice(&(old.len() as u32).to_le_bytes());
        data.extend(old);
        data.resize(2 * PAGE, 0);
        std::fs::write(file("boot.img"), data).unwrap();

        let new = banner("6.6.50-android15-8-gabcdef012345");
        let mut gzip = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        std::io::Write::write_all(&mut gzip, &new).unwrap();
        for (name, kernel) in [("Image", new), ("Image.gz", gzip.finish().unwrap())] {
            std::fs::write(file(name), kernel).unwrap();
            assert_eq!(
                module_wanted(&["-b", &file("boot.img"), "--kernel", &file(name)]),
                "Failed to load none/android15-6.6_kernelsu.ko"
            );
        }
    }

    #[derive(clap::Parser)]
    struct PatchCommand {
        #[command(flatten)]
        args: super::BootPatchArgs,
    }

    #[derive(clap::Parser)]
    struct RestoreCommand {
        #[command(flatten)]
        args: super::BootRestoreArgs,
    }

    /// Runs boot-patch or boot-restore on an image file with these output options.
    fn run_command(command: &str, image: &[u8], output: &[&str]) -> anyhow::Result<()> {
        use clap::Parser;
        let dir = tempfile::tempdir().unwrap();
        let file = |name: &str| dir.path().join(name).to_str().unwrap().to_owned();
        std::fs::write(file("boot.img"), image).unwrap();
        std::fs::write(file("module.ko"), [b'm'; AVB_PAGE]).unwrap();
        std::fs::write(file("ksuinit"), b"Hello, KernelSU!").unwrap();
        let boot = file("boot.img");
        let mut args = vec![command, "-b", &boot];
        args.extend(output);
        let (module, init) = (file("module.ko"), file("ksuinit"));
        if command == "boot-patch" {
            args.extend(["-m", &module, "-i", &init]);
            super::patch(PatchCommand::parse_from(args).args)
        } else {
            super::restore(RestoreCommand::parse_from(args).args)
        }
    }

    /// Runs boot-patch or boot-restore on an image file; None when it is refused.
    fn run_on_file(command: &str, image: &[u8]) -> Option<Vec<u8>> {
        let dir = tempfile::tempdir().unwrap();
        let out = dir.path().to_str().unwrap();
        let result = run_command(command, image, &["-o", out, "--out-name", "new.img"]);
        let output = std::fs::read(dir.path().join("new.img")).ok();
        assert_eq!(result.is_ok(), output.is_some());
        output
    }

    #[test]
    fn default_output_name_in_use_is_not_written_over() {
        let stock = unsigned_v4_image(1);
        let patched = run_on_file("boot-patch", &stock).unwrap();
        for (command, name, image) in [
            ("boot-patch", "kernelsu_patched", &stock),
            ("boot-restore", "kernelsu_restore", &patched),
        ] {
            let dir = tempfile::tempdir().unwrap();
            // the names of this minute are taken by images of earlier runs
            let now = chrono::Utc::now();
            let earlier: Vec<_> = (0..60)
                .map(|second| {
                    let time = now + std::time::Duration::from_secs(second);
                    let name = format!("{name}_{}.img", time.format("%Y%m%d_%H%M%S"));
                    dir.path().join(name)
                })
                .collect();
            for path in &earlier {
                std::fs::write(path, b"earlier image").unwrap();
            }
            let result = run_command(command, image, &["-o", dir.path().to_str().unwrap()]);
            for path in &earlier {
                let kept = std::fs::read(path).unwrap() == b"earlier image";
                assert!(kept, "{command} wrote over {}", path.display());
            }
            // a run that reports success leaves a file of its own
            let files = std::fs::read_dir(dir.path()).unwrap().count();
            assert_eq!(files, earlier.len() + usize::from(result.is_ok()));
        }
    }

    #[test]
    fn given_output_name_replaces_the_file() {
        let stock = unsigned_v4_image(1);
        let patched = run_on_file("boot-patch", &stock).unwrap();
        for (command, image) in [("boot-patch", &stock), ("boot-restore", &patched)] {
            let dir = tempfile::tempdir().unwrap();
            let path = dir.path().join("my.img");
            // longer than the new image: nothing of it may be left at the end
            std::fs::write(&path, vec![b'x'; PARTITION]).unwrap();
            let out = dir.path().to_str().unwrap();
            run_command(command, image, &["-o", out, "--out-name", "my.img"]).unwrap();
            assert!(std::fs::read(&path).ok() == run_on_file(command, image));
            assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 1);
        }
    }

    const AVB_PAGE: usize = 4096;
    const PARTITION: usize = 32 * AVB_PAGE;

    /// A v4 image without AVB data: a kernel of `kernel_pages` pages and a small ramdisk.
    fn unsigned_v4_image(kernel_pages: usize) -> Vec<u8> {
        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"stock init");
        let mut ramdisk = Vec::new();
        cpio.dump(&mut ramdisk).unwrap();
        let mut data = vec![0; AVB_PAGE];
        data[..8].copy_from_slice(b"ANDROID!");
        data[8..12].copy_from_slice(&((kernel_pages * AVB_PAGE) as u32).to_le_bytes());
        data[12..16].copy_from_slice(&(ramdisk.len() as u32).to_le_bytes());
        data[20..24].copy_from_slice(&1584u32.to_le_bytes());
        data[40..44].copy_from_slice(&4u32.to_le_bytes());
        data.resize((1 + kernel_pages) * AVB_PAGE, b'k');
        data.extend_from_slice(&ramdisk);
        data.resize(data.len().next_multiple_of(AVB_PAGE), 0);
        data
    }

    /// An unsigned vbmeta that libavb accepts: a header for version 1.0 without further blocks.
    fn vbmeta() -> Vec<u8> {
        let mut data = vec![0; 256];
        data[..8].copy_from_slice(b"AVB0\0\0\0\x01");
        data[128..141].copy_from_slice(b"avbtool 1.3.0");
        data
    }

    /// Adds a vbmeta right behind the image and the footer at the end of the partition.
    fn sign(mut data: Vec<u8>, partition: usize) -> Vec<u8> {
        let end = data.len() as u64;
        data.extend_from_slice(&vbmeta());
        data.resize(partition - 64, 0);
        data.extend_from_slice(b"AVBf\0\0\0\x01\0\0\0\0");
        for value in [end, end, 256] {
            data.extend_from_slice(&value.to_be_bytes());
        }
        data.resize(partition, 0);
        data
    }

    fn ramdisk_has(image: &[u8], name: &str) -> bool {
        // a left-over AVB footer is not what these images are checked for
        let blocks = &image[..image.len() - 64];
        let boot = parse_boot_image(blocks).unwrap();
        let ramdisk = boot.get_blocks().get_ramdisk().unwrap();
        super::extract_ramdisk(ramdisk).unwrap().0.exists(name)
    }

    #[test]
    fn avb_footer_follows_the_patched_image() {
        let output = run_on_file("boot-patch", &sign(unsigned_v4_image(4), PARTITION)).unwrap();
        assert_eq!(output.len(), PARTITION);
        assert!(ramdisk_has(&output, "kernelsu.ko"));
        let footer = &output[PARTITION - 64..];
        assert!(footer.starts_with(b"AVBf"));
        let field = |at: usize| u64::from_be_bytes(footer[at..at + 8].try_into().unwrap()) as usize;
        let (image_size, vbmeta_at, vbmeta_size) = (field(12), field(20), field(28));
        assert!(image_size <= vbmeta_at && vbmeta_size == 256);
        assert_eq!(&output[vbmeta_at..vbmeta_at + 256], vbmeta());
    }

    #[test]
    fn signed_image_without_room_for_the_patch_is_refused() {
        let image = unsigned_v4_image(4);
        let roomy = run_on_file("boot-patch", &sign(image.clone(), PARTITION)).unwrap();
        // where the vbmeta of the patched image begins is all the room that its blocks need
        let field = &roomy[PARTITION - 44..PARTITION - 36];
        let blocks = u64::from_be_bytes(field.try_into().unwrap()) as usize;
        assert!(blocks > image.len());
        let exact = blocks + 256 + 64;
        assert!(run_on_file("boot-patch", &sign(image.clone(), exact)).is_some());
        assert!(run_on_file("boot-patch", &sign(image, exact - 1)).is_none());
    }

    #[test]
    fn larger_unsigned_image_over_a_signed_one_is_patched_and_restored() {
        let signed = sign(unsigned_v4_image(4), PARTITION);
        let mut partition = unsigned_v4_image(8);
        // the old footer stays at the end, the vbmeta it points to is overwritten
        partition.extend_from_slice(&signed[partition.len()..]);
        assert!(partition[PARTITION - 64..].starts_with(b"AVBf"));
        let patched = run_on_file("boot-patch", &partition).expect("patch refused");
        assert!(ramdisk_has(&patched, "kernelsu.ko"));

        // the patched image on the same partition, the old footer still in its place
        let end = patched.len().min(PARTITION - 64);
        partition[..end].copy_from_slice(&patched[..end]);
        let restored = run_on_file("boot-restore", &partition).expect("restore refused");
        assert!(!ramdisk_has(&restored, "kernelsu.ko"));
        assert!(ramdisk_has(&restored, "init"));
    }

    /// boot-patch with these options in `dir`; the image it writes
    fn boot_patch(dir: &std::path::Path, options: &[&str]) -> anyhow::Result<Vec<u8>> {
        use clap::Parser;
        let path = |name: &str| dir.join(name).display().to_string();
        let mut line = vec!["boot-patch".to_owned()];
        for option in options {
            // a name without a dash is a file in `dir`
            line.push(if option.starts_with('-') {
                (*option).to_owned()
            } else {
                path(option)
            });
        }
        line.extend(["--out".into(), dir.display().to_string()]);
        line.extend(["--out-name".into(), "out.img".into()]);
        super::patch(PatchCommand::try_parse_from(line)?.args)?;
        Ok(std::fs::read(path("out.img"))?)
    }

    /// The block list ksuinit finds in the ramdisk; None without the file (ksuinit then takes its
    /// default), empty when nothing is to be blocked.
    fn block_list(image: &[u8]) -> Option<String> {
        let boot = parse_boot_image(image).unwrap();
        let ramdisk = boot.get_blocks().get_ramdisk().unwrap();
        let (cpio, _) = super::extract_ramdisk(ramdisk).unwrap();
        let entry = cpio.entry_by_name(KSU_BLOCK_MODULES_CONFIG)?;
        Some(String::from_utf8(entry.data().unwrap_or_default().to_vec()).unwrap())
    }

    /// Patches a stock image with `--block-modules=<list>`, then the result without the option,
    /// once with the module and once with --no-install; the lists of the three images.
    fn block_lists_of_repatches(list: &str) -> [Option<String>; 3] {
        let dir = tempfile::tempdir().unwrap();
        let write = |name: &str, data: &[u8]| std::fs::write(dir.path().join(name), data).unwrap();
        write("boot.img", &unsigned_v4_image(1));
        write("module.ko", b"module");
        write("ksuinit", b"Hello, KernelSU!");
        let install = ["-b", "boot.img", "-m", "module.ko", "-i", "ksuinit"];
        let option = format!("--block-modules={list}");
        let first = boot_patch(dir.path(), &[&install[..], &[&option]].concat()).unwrap();
        write("boot.img", &first);
        let second = boot_patch(dir.path(), &install).unwrap();
        let config_only = boot_patch(dir.path(), &["--no-install", "-b", "boot.img"]).unwrap();
        [first, second, config_only].map(|image| block_list(&image))
    }

    #[test]
    fn empty_block_list_is_kept_by_a_repatch() {
        let empty = || Some(String::new());
        assert_eq!(block_lists_of_repatches(""), [empty(), empty(), empty()]);
    }

    #[test]
    fn own_block_list_is_kept_by_a_repatch() {
        let longest = "a".repeat(255);
        for list in ["a", "vr,vklp", "my_module,other", longest.as_str()] {
            let own = || Some(list.to_owned());
            assert_eq!(block_lists_of_repatches(list), [own(), own(), own()]);
        }
    }

    #[test]
    fn restore_forgets_the_block_list() {
        let default = Some(DEFAULT_BLOCK_MODULES.to_owned());
        let patched = run_on_file("boot-patch", &unsigned_v4_image(1)).unwrap();
        assert_eq!(block_list(&patched), default);
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("boot.img"), &patched).unwrap();
        let options = ["--no-install", "-b", "boot.img", "--block-modules="];
        let unblocked = boot_patch(dir.path(), &options).unwrap();
        assert_eq!(block_list(&unblocked), Some(String::new()));

        let restored = run_on_file("boot-restore", &unblocked).unwrap();
        assert_eq!(block_list(&restored), None);
        let patched = run_on_file("boot-patch", &restored).unwrap();
        assert_eq!(block_list(&patched), default);
    }

    const GZIP: &[u8] = b"\x1f\x8b";
    const LZ4_LEGACY: &[u8] = b"\x02\x21\x4c\x18";

    /// `data` in the packing that begins with `magic`
    fn pack(magic: &[u8], data: &[u8]) -> Vec<u8> {
        let source = BootImage::parse_raw_ramdisk(magic).unwrap();
        let mut patcher = BootImagePatchOption::new(&source);
        patcher.replace_ramdisk(Box::new(Cursor::new(data.to_vec())), false);
        let mut packed = Cursor::new(Vec::new());
        patcher.patch(&mut packed).unwrap();
        packed.into_inner()
    }

    fn arm64_image(release: &str) -> Vec<u8> {
        let mut image = vec![0; 56];
        image.extend_from_slice(b"ARM\x64\0\0\0\0");
        image.extend_from_slice(format!("Linux version {release}\0").as_bytes());
        image.resize(3 * PAGE + 100, 0);
        image
    }

    fn image_with_kernel(kernel: &[u8]) -> Vec<u8> {
        let mut data = android_header(2);
        data[8..12].copy_from_slice(&(kernel.len() as u32).to_le_bytes());
        data.extend_from_slice(kernel);
        data.resize(data.len().next_multiple_of(PAGE), 0);
        data
    }

    /// the kernel block of a boot image, and what is in it after unpacking it once
    fn kernel_of(image: &[u8]) -> (Vec<u8>, Vec<u8>) {
        let image = parse_boot_image(image).unwrap();
        let kernel = image.get_blocks().get_kernel().unwrap();
        let mut unpacked = Vec::new();
        kernel.dump(&mut unpacked, false).unwrap();
        (kernel.get_data().to_vec(), unpacked)
    }

    #[test]
    fn plain_kernel_takes_the_packing_of_the_image() {
        let dir = tempfile::tempdir().unwrap();
        let (old, new) = (arm64_image("6.1.1"), arm64_image("6.1.2"));
        std::fs::write(dir.path().join("Image"), &new).unwrap();
        for magic in [GZIP, LZ4_LEGACY, b""] {
            let boot = image_with_kernel(&pack(magic, &old));
            std::fs::write(dir.path().join("boot.img"), boot).unwrap();
            let options = ["--no-install", "-b", "boot.img", "-k", "Image"];
            let (block, unpacked) = kernel_of(&boot_patch(dir.path(), &options).unwrap());
            assert!(block.starts_with(magic));
            assert!(unpacked == new);
        }
    }

    #[test]
    fn packed_kernel_is_not_packed_again() {
        let dir = tempfile::tempdir().unwrap();
        let (old, new) = (arm64_image("6.1.1"), arm64_image("6.1.2"));
        for magic in [GZIP, LZ4_LEGACY] {
            std::fs::write(dir.path().join("Image.packed"), pack(magic, &new)).unwrap();
            for in_image in [GZIP, LZ4_LEGACY] {
                let boot = image_with_kernel(&pack(in_image, &old));
                std::fs::write(dir.path().join("boot.img"), boot).unwrap();
                let options = ["--no-install", "-b", "boot.img", "-k", "Image.packed"];
                // to refuse the file is fine, an image that does not start is not
                if let Ok(image) = boot_patch(dir.path(), &options) {
                    assert!(kernel_of(&image).1 == new, "{magic:x?} on {in_image:x?}");
                }
            }
        }
    }

    /// boot-patch --ramdisk on this file, with a module that makes the result the larger one
    fn patch_ramdisk(ramdisk: &[u8]) -> anyhow::Result<Cpio> {
        let dir = tempfile::tempdir().unwrap();
        let module: Vec<u8> = (0..1000u32)
            .flat_map(|i| Sha1::digest(i.to_le_bytes()).to_vec())
            .collect();
        assert!(ramdisk.len() < module.len());
        for (name, data) in [
            ("ramdisk.img", ramdisk),
            ("module.ko", &module),
            ("ksuinit", b"Hello, KernelSU!"),
        ] {
            std::fs::write(dir.path().join(name), data).unwrap();
        }
        let options = "--ramdisk -b ramdisk.img -m module.ko -i ksuinit";
        let options: Vec<&str> = options.split(' ').collect();
        let output = boot_patch(dir.path(), &options)?;
        let image = BootImage::parse_raw_ramdisk(&output)?;
        let mut unpacked = Vec::new();
        let block = image.get_blocks().get_ramdisk().unwrap();
        block.dump(&mut unpacked, false)?;
        let cpio = Cpio::load_from_data(&unpacked)?;
        let file = |name| cpio.entry_by_name(name).and_then(CpioEntry::data);
        assert!(file("init.real") == Some(b"stock init"));
        assert!(file("kernelsu.ko") == Some(module.as_slice()));
        Ok(cpio)
    }

    fn gzip_ramdisk() -> Vec<u8> {
        let mut cpio = Cpio::new();
        add(&mut cpio, "init", b"stock init");
        let mut data = Vec::new();
        cpio.dump(&mut data).unwrap();
        pack(GZIP, &data)
    }

    #[test]
    fn gzip_ramdisk_is_patched_only_as_a_whole() {
        let ramdisk = gzip_ramdisk();
        assert!(patch_ramdisk(&ramdisk).is_ok());
        assert!(patch_ramdisk(&ramdisk[..ramdisk.len() - 9]).is_err());
        assert!(patch_ramdisk(&[&ramdisk[..], b"other data"].concat()).is_err());
        assert!(patch_ramdisk(&[&ramdisk[..], &[0; 512], b"other data"].concat()).is_err());
    }

    /// boot-patch fills a result that is smaller than its source with zeros
    #[test]
    fn gzip_ramdisk_with_zeros_behind_it_is_patched() {
        for zeros in [1, 4, 511, 4096] {
            let ramdisk = [gzip_ramdisk(), vec![0; zeros]].concat();
            if let Err(e) = patch_ramdisk(&ramdisk) {
                panic!("{zeros} zeros: {e}");
            }
        }
    }

    #[test]
    fn kmi_without_generation_split_is_unchanged() {
        assert_eq!(format_kmi("android15", "6.6", Some(1)), "android15-6.6");
        assert_eq!(format_kmi("android16", "6.12", None), "android16-6.12");
    }

    #[test]
    fn kmi_generation_split_picks_matching_build() {
        assert_eq!(
            format_kmi("android17", "6.18", Some(5)),
            "android17-6.18-kg5"
        );
        assert_eq!(
            format_kmi("android17", "6.18", Some(6)),
            "android17-6.18-kg6"
        );
        assert_eq!(
            format_kmi("android17", "6.18", Some(7)),
            "android17-6.18-kg6"
        );
        assert_eq!(
            format_kmi("android17", "6.18", Some(0)),
            "android17-6.18-kg5"
        );
        assert_eq!(format_kmi("android17", "6.18", None), "android17-6.18-kg6");
    }

    #[test]
    fn kmi_generation_parsed_from_kernel_banner() {
        let banner =
            b"\0Linux version 6.18.32-android17-5-g0123456789ab-4k (build-user@build-host)\0";
        assert_eq!(parse_kmi(banner).unwrap(), "android17-6.18-kg5");
        let banner = b"\0Linux version 6.18.65-android17-6-gabcdef012345 (build-user@build-host)\0";
        assert_eq!(parse_kmi(banner).unwrap(), "android17-6.18-kg6");
        let banner = b"\0Linux version 6.6.50-android15-8-gabcdef012345 (build-user@build-host)\0";
        assert_eq!(parse_kmi(banner).unwrap(), "android15-6.6");
    }
}
