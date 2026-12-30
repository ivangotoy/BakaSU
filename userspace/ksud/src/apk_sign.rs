use std::io::{Read, Seek, SeekFrom};

use anyhow::{Result, ensure};

pub fn get_apk_signature(apk: &str) -> Result<(u32, String)> {
    let mut buffer = [0u8; 0x10];
    let mut size4 = [0u8; 4];
    let mut size8 = [0u8; 8];
    let mut size_of_block = [0u8; 8];

    let mut f = std::fs::File::open(apk)?;

    let mut i = 0;
    loop {
        let mut n = [0u8; 2];
        f.seek(SeekFrom::End(-i - 2))?;
        f.read_exact(&mut n)?;

        let n = u16::from_le_bytes(n);
        if i64::from(n) == i {
            f.seek(SeekFrom::Current(-22))?;
            f.read_exact(&mut size4)?;

            if u32::from_le_bytes(size4) ^ 0xcafe_babe_u32 == 0xccfb_f1ee_u32 {
                if i > 0 {
                    println!("warning: comment length is {i}");
                }
                break;
            }
        }

        ensure!(i < 0xffff, "not a zip file");

        i += 1;
    }

    // the kernel (kernel/manager/apk_sign.c) and Android take no v2 signature when a ZIP64 locator
    // stands right before the end record or the central directory does not end at it
    let eocd = f.stream_position()? - 4;
    if let Some(locator) = eocd.checked_sub(20) {
        f.seek(SeekFrom::Start(locator))?;
        f.read_exact(&mut size4)?;
        ensure!(&size4 != b"PK\x06\x07", "ZIP64 APK not supported");
    }

    f.seek(SeekFrom::Start(eocd + 12))?;
    // size
    f.read_exact(&mut size4)?;
    let cd_size = u64::from(u32::from_le_bytes(size4));
    // offset
    f.read_exact(&mut size4)?;
    // central directory offset: the signing block (and its last pair) ends 0x18 bytes before it
    let cd_offset = u64::from(u32::from_le_bytes(size4));
    ensure!(
        cd_offset + cd_size == eocd,
        "central directory does not end at its end record"
    );
    let block_footer = cd_offset
        .checked_sub(0x18)
        .ok_or_else(|| anyhow::anyhow!("Can not found sig block"))?;
    f.seek(SeekFrom::Start(block_footer))?;

    f.read_exact(&mut size8)?;
    f.read_exact(&mut buffer)?;

    ensure!(&buffer == b"APK Sig Block 42", "Can not found sig block");

    let pos = u64::from_le_bytes(size8)
        .checked_add(0x8)
        .and_then(|len| cd_offset.checked_sub(len))
        .ok_or_else(|| anyhow::anyhow!("not a signed apk"))?;
    f.seek(SeekFrom::Start(pos))?;
    f.read_exact(&mut size_of_block)?;

    ensure!(size_of_block == size8, "not a signed apk");

    let mut v2_signing: Option<(u32, String)> = None;
    let mut v2_signing_blocks = 0;
    let mut v3_signing_exist = false;
    let mut v3_1_signing_exist = false;

    loop {
        let mut id = [0u8; 4];

        f.read_exact(&mut size8)?; // sequence length
        if size8 == size_of_block {
            break;
        }
        // a pair holds at least its id and ends inside the block (as kernel/manager/apk_sign.c)
        let pair_len = u64::from_le_bytes(size8);
        let pair_end = f
            .stream_position()?
            .checked_add(pair_len)
            .filter(|&end| pair_len >= 4 && end <= block_footer)
            .ok_or_else(|| anyhow::anyhow!("invalid APK signing block pair"))?;

        f.read_exact(&mut id)?; // id

        let id = u32::from_le_bytes(id);
        if id == 0x7109_871a_u32 {
            v2_signing_blocks += 1;
            v2_signing = Some(calc_cert_sha256(&mut f, &mut size4, pair_len)?);
        } else if id == 0xf053_68c0_u32 {
            // v3 signature scheme
            v3_signing_exist = true;
        } else if id == 0x1b93_ad61_u32 {
            // v3.1 signature scheme: credits to vvb2060
            v3_1_signing_exist = true;
        } else if id != 0x4272_6577_u32 {
            // any block but v2 and the APK verity padding: the kernel rejects it (kernel/manager/apk_sign.c)
            return Err(anyhow::anyhow!("Unexpected signature block id: {id:#010x}"));
        }

        f.seek(SeekFrom::Start(pair_end))?;
    }

    if v3_signing_exist || v3_1_signing_exist {
        return Err(anyhow::anyhow!("Unexpected v3 signature found!"));
    }

    // the kernel takes exactly one v2 block and no v1 signature (kernel/manager/apk_sign.c)
    ensure!(
        v2_signing_blocks <= 1,
        "Unexpected v2 signature count: {v2_signing_blocks}"
    );
    let sign = v2_signing.ok_or_else(|| anyhow::anyhow!("No signature found!"))?;
    ensure!(
        !has_v1_signature_file(&mut f)?,
        "Unexpected v1 signature scheme found!"
    );
    Ok(sign)
}

/// META-INF/MANIFEST.MF among the leading local file headers, as the kernel's check walks them
fn has_v1_signature_file(f: &mut std::fs::File) -> Result<bool> {
    const MANIFEST: &[u8] = b"META-INF/MANIFEST.MF";
    let mut pos = 0u64;
    loop {
        let mut header = [0u8; 30];
        f.seek(SeekFrom::Start(pos))?;
        if f.read_exact(&mut header).is_err() {
            return Ok(false);
        }
        if u32::from_le_bytes([header[0], header[1], header[2], header[3]]) != 0x0403_4b50 {
            return Ok(false);
        }
        let compressed_size = u64::from(u32::from_le_bytes([
            header[18], header[19], header[20], header[21],
        ]));
        let name_len = u64::from(u16::from_le_bytes([header[26], header[27]]));
        let extra_len = u64::from(u16::from_le_bytes([header[28], header[29]]));
        if name_len == MANIFEST.len() as u64 {
            let mut name = [0u8; 20];
            if f.read_exact(&mut name).is_err() {
                return Ok(false);
            }
            if name == MANIFEST {
                return Ok(true);
            }
        }
        pos += 30 + name_len + extra_len + compressed_size;
    }
}

fn calc_cert_sha256(
    f: &mut std::fs::File,
    size4: &mut [u8; 4],
    pair_len: u64,
) -> Result<(u32, String)> {
    f.read_exact(size4)?; // signer-sequence length
    f.read_exact(size4)?; // signer length
    f.read_exact(size4)?; // signed data length

    f.read_exact(size4)?; // digests-sequence length
    let pos = u32::from_le_bytes(*size4); // skip digests
    f.seek(SeekFrom::Current(i64::from(pos)))?;

    f.read_exact(size4)?; // certificates length
    f.read_exact(size4)?; // certificate length

    let cert_len = u32::from_le_bytes(*size4);
    ensure!(
        u64::from(cert_len) <= pair_len,
        "invalid certificate length"
    );
    let mut cert: Vec<u8> = vec![0; cert_len as usize];
    f.read_exact(&mut cert)?;

    Ok((cert_len, sha256::digest(&cert)))
}

#[cfg(test)]
mod tests {
    use std::io::Write;

    use super::get_apk_signature;

    fn lp(b: &[u8]) -> Vec<u8> {
        let mut v = u32::try_from(b.len()).unwrap().to_le_bytes().to_vec();
        v.extend_from_slice(b);
        v
    }

    /// A file with one signing block pair (`pair_len` overrides its length field), an empty
    /// central directory and an end of central directory record pointing at `cd_offset`
    /// (default: the real one).
    fn apk(cert: &[u8], pair_len: Option<u64>, cd_offset: Option<u32>) -> tempfile::NamedTempFile {
        let value = v2_value(cert);
        let len = 4 + value.len() as u64;
        let mut pairs = pair_len.unwrap_or(len).to_le_bytes().to_vec();
        pairs.extend(0x7109_871a_u32.to_le_bytes());
        pairs.extend(value);
        build(&[], &pairs, cd_offset)
    }

    /// The value of a v2 signing block pair with one signer holding `cert`.
    fn v2_value(cert: &[u8]) -> Vec<u8> {
        let digests = lp(&lp(&[0u8; 8]));
        let mut signed_data = digests;
        signed_data.extend(lp(&lp(cert)));
        signed_data.extend(lp(&[]));
        let mut signer = lp(&signed_data);
        signer.extend(lp(&[]));
        signer.extend(lp(&[]));
        lp(&lp(&signer))
    }

    /// One signing block pair: its length, `id` and `value`.
    fn pair(id: u32, value: &[u8]) -> Vec<u8> {
        let mut v = (4 + value.len() as u64).to_le_bytes().to_vec();
        v.extend(id.to_le_bytes());
        v.extend(value);
        v
    }

    /// `prefix` (local file entries), a signing block of `pairs`, an empty central directory and
    /// an end of central directory record pointing at `cd_offset` (default: the real one).
    fn build(prefix: &[u8], pairs: &[u8], cd_offset: Option<u32>) -> tempfile::NamedTempFile {
        let block_size = (pairs.len() + 8 + 16) as u64;
        let mut data = prefix.to_vec();
        data.extend(block_size.to_le_bytes());
        data.extend(pairs);
        data.extend(block_size.to_le_bytes());
        data.extend(b"APK Sig Block 42");
        let cd = cd_offset.unwrap_or(u32::try_from(data.len()).unwrap());
        data.extend(0x0605_4b50_u32.to_le_bytes());
        data.extend([0u8; 12]);
        data.extend(cd.to_le_bytes());
        data.extend([0u8; 2]);
        let mut f = tempfile::NamedTempFile::new().unwrap();
        f.write_all(&data).unwrap();
        f
    }

    fn sign_of(f: &tempfile::NamedTempFile) -> anyhow::Result<(u32, String)> {
        get_apk_signature(f.path().to_str().unwrap())
    }

    #[test]
    fn reads_first_v2_certificate() {
        let cert: Vec<u8> = (0..735u32).map(|i| (i * 7 + 3) as u8).collect();
        let (size, hash) = sign_of(&apk(&cert, None, None)).unwrap();
        assert_eq!(size, 735);
        assert_eq!(hash, sha256::digest(&cert));
    }

    #[test]
    fn rejects_pair_length_that_points_backwards() {
        // -8: the old loop sought back to the same pair forever
        assert!(sign_of(&apk(&[1u8; 16], Some(u64::MAX - 7), None)).is_err());
    }

    #[test]
    fn rejects_pair_longer_than_the_block() {
        assert!(sign_of(&apk(&[1u8; 16], Some(1 << 20), None)).is_err());
    }

    #[test]
    fn rejects_central_directory_offset_inside_the_header() {
        assert!(sign_of(&apk(&[1u8; 16], None, Some(4))).is_err());
    }

    // the kernel takes only v2 and APK verity padding blocks, one v2 block and no v1 signature
    // (kernel/manager/apk_sign.c): an APK it rejects is not given a signature

    #[test]
    fn accepts_verity_padding_next_to_v2() {
        let cert = vec![1u8; 16];
        let mut pairs = pair(0x7109_871a, &v2_value(&cert));
        pairs.extend(pair(0x4272_6577, &[0u8; 8]));
        let (size, hash) = sign_of(&build(&[], &pairs, None)).unwrap();
        assert_eq!((size, hash), (16, sha256::digest(&cert)));
    }

    #[test]
    fn rejects_an_unknown_signing_block() {
        let mut pairs = pair(0x7109_871a, &v2_value(&[1u8; 16]));
        pairs.extend(pair(0x1234_5678, &[0u8; 8]));
        assert!(sign_of(&build(&[], &pairs, None)).is_err());
    }

    #[test]
    fn rejects_two_v2_blocks() {
        let mut pairs = pair(0x7109_871a, &v2_value(&[1u8; 16]));
        pairs.extend(pair(0x7109_871a, &v2_value(&[2u8; 16])));
        assert!(sign_of(&build(&[], &pairs, None)).is_err());
    }

    #[test]
    fn rejects_a_v1_signed_apk() {
        let name = b"META-INF/MANIFEST.MF";
        let mut entry = 0x0403_4b50_u32.to_le_bytes().to_vec();
        entry.extend([0u8; 22]);
        entry.extend(u16::try_from(name.len()).unwrap().to_le_bytes());
        entry.extend([0u8; 2]);
        entry.extend(name);
        let pairs = pair(0x7109_871a, &v2_value(&[1u8; 16]));
        assert!(sign_of(&build(&entry, &pairs, None)).is_err());
    }

    // Android looks for a v2 signature only when the central directory ends exactly at the end of
    // central directory record and no ZIP64 locator stands right before that record

    /// A v2 signed file with `directory` as its central directory, `gap` between that and the end
    /// of central directory record, `size` in the record's size field and `comment` behind it.
    fn apk_with_end(
        cert: &[u8],
        directory: &[u8],
        gap: &[u8],
        size: usize,
        comment: &[u8],
    ) -> tempfile::NamedTempFile {
        let signed = build(&[], &pair(0x7109_871a, &v2_value(cert)), None);
        let mut data = std::fs::read(signed.path()).unwrap();
        let mut end = data.split_off(data.len() - 22);
        end[12..16].copy_from_slice(&u32::try_from(size).unwrap().to_le_bytes());
        end[20..22].copy_from_slice(&u16::try_from(comment.len()).unwrap().to_le_bytes());
        for part in [directory, gap, &end, comment] {
            data.extend(part);
        }
        let mut f = tempfile::NamedTempFile::new().unwrap();
        f.write_all(&data).unwrap();
        f
    }

    /// A ZIP64 end of central directory locator.
    fn zip64_locator() -> Vec<u8> {
        let mut v = b"PK\x06\x07".to_vec();
        v.extend([0u8; 16]);
        v
    }

    #[test]
    fn accepts_a_directory_that_ends_at_the_end_record() {
        let cert = [1u8; 16];
        for comment in [0, 1, 20, 0xffff] {
            let f = apk_with_end(&cert, &[b'd'; 60], &[], 60, &vec![b'c'; comment]);
            let sign = sign_of(&f).unwrap();
            assert_eq!(sign, (16, sha256::digest(&cert[..])), "comment {comment}");
        }
    }

    #[test]
    fn accepts_a_locator_signature_away_from_the_end_record() {
        for back in [19, 21, 40] {
            let mut directory = [b'd'; 60];
            directory[60 - back..][..4].copy_from_slice(b"PK\x06\x07");
            let f = apk_with_end(&[1u8; 16], &directory, &[], 60, &zip64_locator());
            assert!(sign_of(&f).is_ok(), "{back} bytes before the end record");
        }
    }

    #[test]
    fn rejects_a_gap_before_the_end_record() {
        for gap in [1, 4, 22] {
            let f = apk_with_end(&[1u8; 16], &[b'd'; 60], &vec![0u8; gap], 60, &[]);
            assert!(sign_of(&f).is_err(), "gap {gap}");
        }
    }

    #[test]
    fn rejects_a_wrong_directory_size() {
        for size in [0, 59, 61] {
            let f = apk_with_end(&[1u8; 16], &[b'd'; 60], &[], size, &[]);
            assert!(sign_of(&f).is_err(), "size {size}");
        }
    }

    #[test]
    fn rejects_a_zip64_locator() {
        let mut directory = vec![b'd'; 60];
        directory.extend(zip64_locator());
        for comment in [&b""[..], b"comment"] {
            let f = apk_with_end(&[1u8; 16], &directory, &[], 80, comment);
            assert!(sign_of(&f).is_err());
        }
    }
}
