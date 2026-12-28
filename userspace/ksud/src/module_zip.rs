use std::{
    io::{Read, Seek},
    path::Path,
};

use zip::{
    ZipArchive,
    read::{ExtractOptions, SymlinkExtractAction},
    result::ZipResult,
};

/// Extract a module zip. Modules ship symlinks to absolute paths (/system/bin/toybox,
/// /data/adb/modules/<id>/...), which `ZipArchive::extract` refuses since zip 9.
pub fn extract<R: Read + Seek>(archive: &mut ZipArchive<R>, dir: &Path) -> ZipResult<()> {
    archive.extract_with_options(
        dir,
        ExtractOptions::default().symlink_action(SymlinkExtractAction::ExtractNoRestrictions),
    )
}

#[cfg(test)]
mod tests {
    use std::{
        fs::{read, read_link},
        io::{Cursor, Write},
        path::Path,
    };

    use zip::{CompressionMethod, ZipArchive, ZipWriter, write::SimpleFileOptions};

    #[test]
    fn module_symlinks_are_extracted_as_shipped() {
        let links = [
            ("system/bin/inside", "../../tool"),
            ("system/bin/module", "/data/adb/modules/demo/tool"),
            ("system/bin/system", "/system/bin/toybox"),
            ("system/bin/outside", "../../../other/tool"),
        ];
        let stored = SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
        let mut writer = ZipWriter::new(Cursor::new(Vec::new()));
        writer.start_file("tool", stored).unwrap();
        writer.write_all(b"tool").unwrap();
        for (name, target) in links {
            writer.add_symlink(name, target, stored).unwrap();
        }
        let mut archive = ZipArchive::new(writer.finish().unwrap()).unwrap();

        let dir = tempfile::tempdir().unwrap();
        super::extract(&mut archive, dir.path()).unwrap();

        assert_eq!(read(dir.path().join("tool")).unwrap(), b"tool");
        for (name, target) in links {
            assert_eq!(
                read_link(dir.path().join(name)).unwrap(),
                Path::new(target),
                "{name}"
            );
        }
    }
}
