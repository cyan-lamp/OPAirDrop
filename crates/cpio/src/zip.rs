//! Streaming ZIP / ZIP64 codec for AirDrop `/Upload` payloads exceeding cpio's 8 GiB limit.
//!
//! Captured from iOS `sharingd` / `BOMCopier` on an 8.72 GiB transfer (2026-12-09):
//! when a single member exceeds `cpio odc`'s 8 GiB − 1 cap, Apple switches `/Upload` from
//! `Content-Type: application/x-dvzip` (DVZip + cpio) to `Content-Type: application/zip`
//! carrying a streaming ZIP64 archive (`version_needed = 45`, `flags = 0x0008` data
//! descriptor, ZIP64 extra field `0x0001`).

use std::io::{self, BufReader, Read, Write};

use flate2::bufread::DeflateDecoder;
use flate2::Crc;

use crate::{safe_name, Error, Sink, MODE_DIRECTORY, MODE_REGULAR, TYPE_DIRECTORY};

const SIG_LOCAL: [u8; 4] = *b"PK\x03\x04";
const SIG_DATA_DESC: [u8; 4] = *b"PK\x07\x08";
const SIG_CENTRAL: [u8; 4] = *b"PK\x01\x02";
const SIG_ZIP64_EOCD: [u8; 4] = *b"PK\x06\x06";
const SIG_ZIP64_LOC: [u8; 4] = *b"PK\x06\x07";
const SIG_EOCD: [u8; 4] = *b"PK\x05\x06";

const METHOD_STORE: u16 = 0;
const METHOD_DEFLATE: u16 = 8;

const FLAG_DATA_DESC: u16 = 0x0008;
const FLAG_UTF8: u16 = 0x0800;

const VERSION_ZIP64: u16 = 45;
const VERSION_MADE_BY_UNIX_ZIP64: u16 = (3 << 8) | VERSION_ZIP64;

const EXTRA_ZIP64: u16 = 0x0001;
const COPY_BUF: usize = 256 * 1024;

/// Cumulative uncompressed byte ceiling across an entire ZIP archive (64 GiB).
///
/// Large enough for multi-gigabyte AirDrop ZIP64 transfers (>8 GiB), while bounding
/// zip-bomb CPU/disk exhaustion even when members are skipped (`target` is `None`).
pub const MAX_UNCOMPRESSED_BYTES: u64 = 64 * 1024 * 1024 * 1024;

/// Returns `true` when `head` starts with a ZIP local file header (`PK\x03\x04`).
pub fn looks_like_zip(head: &[u8]) -> bool {
    head.len() >= 4 && head[..4] == SIG_LOCAL
}

/// Streams a ZIP or ZIP64 archive into `sink` and returns how many non-directory members
/// were stored.
///
/// Supports both `STORE` (0) and `DEFLATE` (8), with or without streaming Data Descriptors
/// (`flags & 0x0008`) and ZIP64 64-bit sizes. Stops cleanly once the Central Directory or
/// EOCD record is reached.
pub fn extract<R: Read>(raw: R, sink: &mut dyn Sink) -> Result<u64, Error> {
    extract_with_limit(raw, sink, MAX_UNCOMPRESSED_BYTES)
}

fn extract_with_limit<R: Read>(
    raw: R,
    sink: &mut dyn Sink,
    max_uncompressed: u64,
) -> Result<u64, Error> {
    let mut reader = BufReader::with_capacity(COPY_BUF, raw);
    let mut stored = 0u64;
    let mut total_uncomp = 0u64;
    let mut copy_buf = vec![0u8; COPY_BUF];

    loop {
        let mut sig = [0u8; 4];
        if !read_sig_or_eof(&mut reader, &mut sig)? {
            return Ok(stored);
        }

        if sig == SIG_CENTRAL || sig == SIG_ZIP64_EOCD || sig == SIG_ZIP64_LOC || sig == SIG_EOCD {
            return Ok(stored);
        }
        if sig != SIG_LOCAL {
            return Err(Error::BadMagic(format!(
                "0x{:02x}{:02x}{:02x}{:02x}",
                sig[0], sig[1], sig[2], sig[3]
            )));
        }

        let mut hdr = [0u8; 26];
        read_exact_or_truncated(&mut reader, &mut hdr)?;

        let ver_needed = u16::from_le_bytes([hdr[0], hdr[1]]);
        let flags = u16::from_le_bytes([hdr[2], hdr[3]]);
        let method = u16::from_le_bytes([hdr[4], hdr[5]]);
        let crc32_hdr = u32::from_le_bytes([hdr[10], hdr[11], hdr[12], hdr[13]]);
        let comp32 = u32::from_le_bytes([hdr[14], hdr[15], hdr[16], hdr[17]]);
        let uncomp32 = u32::from_le_bytes([hdr[18], hdr[19], hdr[20], hdr[21]]);
        let name_len = u16::from_le_bytes([hdr[22], hdr[23]]) as usize;
        let extra_len = u16::from_le_bytes([hdr[24], hdr[25]]) as usize;

        let mut name_bytes = vec![0u8; name_len];
        read_exact_or_truncated(&mut reader, &mut name_bytes)?;
        let mut extra_bytes = vec![0u8; extra_len];
        read_exact_or_truncated(&mut reader, &mut extra_bytes)?;

        let (mut uncomp_size, mut comp_size, has_zip64_extra) =
            parse_zip64_extra(&extra_bytes, uncomp32, comp32);
        let has_dd = (flags & FLAG_DATA_DESC) != 0;
        let is_zip64 = has_zip64_extra
            || ver_needed >= VERSION_ZIP64
            || comp32 == u32::MAX
            || uncomp32 == u32::MAX;

        // If the header declared 0 for compressed size on STORE without data descriptor,
        // keep 0; if STORE with data descriptor had uncomp_size in ZIP64 extra, use it.
        if method == METHOD_STORE && comp_size == 0 && uncomp_size > 0 {
            comp_size = uncomp_size;
        }
        if method == METHOD_STORE && uncomp_size == 0 && comp_size > 0 {
            uncomp_size = comp_size;
        }

        let raw_name = String::from_utf8_lossy(&name_bytes).into_owned();
        let is_dir = raw_name.ends_with('/');
        let mode = if is_dir {
            TYPE_DIRECTORY | 0o755
        } else {
            MODE_REGULAR
        };

        let safe = safe_name(&raw_name);
        let mut crc = Crc::new();
        let mut actual_uncomp = 0u64;

        {
            let mut target = match safe.as_deref() {
                Some(clean) => sink.open(clean, uncomp_size, mode),
                None => None,
            };

            match method {
                METHOD_STORE => {
                    let mut left = comp_size;
                    while left > 0 {
                        let want = left.min(copy_buf.len() as u64) as usize;
                        let got = read_some(&mut reader, &mut copy_buf[..want])?;
                        if got == 0 {
                            return Err(Error::Truncated);
                        }
                        actual_uncomp = actual_uncomp
                            .checked_add(got as u64)
                            .ok_or(Error::OversizedMember)?;
                        total_uncomp = total_uncomp
                            .checked_add(got as u64)
                            .ok_or(Error::OversizedMember)?;
                        if total_uncomp > max_uncompressed {
                            return Err(Error::OversizedMember);
                        }
                        crc.update(&copy_buf[..got]);
                        if let Some(writer) = target.as_deref_mut() {
                            writer.write_all(&copy_buf[..got])?;
                        }
                        left -= got as u64;
                    }
                }
                METHOD_DEFLATE => {
                    let mut decoder = DeflateDecoder::new(&mut reader);
                    loop {
                        let got = read_some(&mut decoder, &mut copy_buf)?;
                        if got == 0 {
                            break;
                        }
                        actual_uncomp = actual_uncomp
                            .checked_add(got as u64)
                            .ok_or(Error::OversizedMember)?;
                        total_uncomp = total_uncomp
                            .checked_add(got as u64)
                            .ok_or(Error::OversizedMember)?;
                        if total_uncomp > max_uncompressed {
                            return Err(Error::OversizedMember);
                        }
                        crc.update(&copy_buf[..got]);
                        if let Some(writer) = target.as_deref_mut() {
                            writer.write_all(&copy_buf[..got])?;
                        }
                    }
                }
                other => {
                    return Err(Error::BadMagic(format!("unsupported zip method {other}")));
                }
            }
        }

        if has_dd {
            let mut first = [0u8; 4];
            read_exact_or_truncated(&mut reader, &mut first)?;
            let dd_crc = if first == SIG_DATA_DESC {
                read_u32_le(&mut reader)?
            } else {
                u32::from_le_bytes(first)
            };
            let (_dd_comp, dd_uncomp) = if is_zip64 {
                (read_u64_le(&mut reader)?, read_u64_le(&mut reader)?)
            } else {
                (
                    u64::from(read_u32_le(&mut reader)?),
                    u64::from(read_u32_le(&mut reader)?),
                )
            };
            if dd_crc != 0 && dd_crc != crc.sum() {
                return Err(Error::Io(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!(
                        "zip crc32 mismatch for {raw_name}: header {dd_crc:#010x} != actual {:#010x}",
                        crc.sum()
                    ),
                )));
            }
            if dd_uncomp != actual_uncomp {
                return Err(Error::Io(io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!(
                        "zip size mismatch for {raw_name}: descriptor {dd_uncomp} != actual {actual_uncomp}"
                    ),
                )));
            }
        } else if uncomp_size != actual_uncomp {
            return Err(Error::Io(io::Error::new(
                io::ErrorKind::InvalidData,
                format!("zip size mismatch for {raw_name}: header {uncomp_size} != actual {actual_uncomp}"),
            )));
        } else if crc32_hdr != 0 && crc32_hdr != crc.sum() {
            return Err(Error::Io(io::Error::new(
                io::ErrorKind::InvalidData,
                format!(
                    "zip crc32 mismatch for {raw_name}: header {crc32_hdr:#010x} != actual {:#010x}",
                    crc.sum()
                ),
            )));
        }

        if safe.is_some() {
            sink.close();
            if !is_dir {
                stored += 1;
            }
        }
    }
}

fn parse_zip64_extra(extra: &[u8], uncomp32: u32, comp32: u32) -> (u64, u64, bool) {
    let mut uncomp = u64::from(uncomp32);
    let mut comp = u64::from(comp32);
    let mut has_zip64 = false;
    let mut pos = 0;

    while pos + 4 <= extra.len() {
        let eid = u16::from_le_bytes([extra[pos], extra[pos + 1]]);
        let esz = u16::from_le_bytes([extra[pos + 2], extra[pos + 3]]) as usize;
        pos += 4;
        if pos + esz > extra.len() {
            break;
        }
        if eid == EXTRA_ZIP64 {
            has_zip64 = true;
            let data = &extra[pos..pos + esz];
            let mut off = 0;
            // Standard ZIP64 uses 0xFFFF_FFFF sentinels; Apple BOMCopier with bit-3 data
            // descriptor writes 0 in the 32-bit fields while still placing the 64-bit
            // uncompressed size in the 16-byte ZIP64 extra block.
            if (uncomp32 == u32::MAX || uncomp32 == 0) && off + 8 <= data.len() {
                uncomp = u64::from_le_bytes(data[off..off + 8].try_into().unwrap());
                off += 8;
            }
            if (comp32 == u32::MAX || comp32 == 0) && off + 8 <= data.len() {
                comp = u64::from_le_bytes(data[off..off + 8].try_into().unwrap());
            }
        }
        pos += esz;
    }

    (uncomp, comp, has_zip64)
}

fn read_sig_or_eof<R: Read>(reader: &mut R, out: &mut [u8; 4]) -> Result<bool, Error> {
    let mut filled = 0;
    while filled < 4 {
        let got = read_some(reader, &mut out[filled..])?;
        if got == 0 {
            return if filled == 0 {
                Ok(false)
            } else {
                Err(Error::Truncated)
            };
        }
        filled += got;
    }
    Ok(true)
}

fn read_exact_or_truncated<R: Read>(reader: &mut R, mut buf: &mut [u8]) -> Result<(), Error> {
    while !buf.is_empty() {
        let got = read_some(reader, buf)?;
        if got == 0 {
            return Err(Error::Truncated);
        }
        buf = &mut buf[got..];
    }
    Ok(())
}

fn read_some<R: Read>(reader: &mut R, buf: &mut [u8]) -> Result<usize, Error> {
    loop {
        match reader.read(buf) {
            Ok(n) => return Ok(n),
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(Error::Io(e)),
        }
    }
}

fn read_u32_le<R: Read>(reader: &mut R) -> Result<u32, Error> {
    let mut b = [0u8; 4];
    read_exact_or_truncated(reader, &mut b)?;
    Ok(u32::from_le_bytes(b))
}

fn read_u64_le<R: Read>(reader: &mut R) -> Result<u64, Error> {
    let mut b = [0u8; 8];
    read_exact_or_truncated(reader, &mut b)?;
    Ok(u64::from_le_bytes(b))
}

struct CentralEntry {
    name: String,
    mode: u32,
    method: u16,
    crc: u32,
    comp_size: u64,
    uncomp_size: u64,
    local_offset: u64,
    flags: u16,
}

/// Streaming ZIP64 archive builder (`DEFLATE` RFC 1951 stored blocks + single-pass CRC32
/// Data Descriptor).
///
/// Uses `method = 8` (DEFLATE) with direct RFC 1951 §3.2.4 stored blocks (`BTYPE=00`, up to
/// 65,535 bytes per block) so the wire header matches Apple `BOMCopier`'s streaming ZIP64
/// format (`ver=45, flags=0x0008, method=8, crc=0, csz=0, usz=0, extra 0x0001`) without
/// `miniz_oxide`'s 32 KiB sliding-window copy overhead on multi-gigabyte uploads.
pub struct Zip64Builder<W: Write> {
    out: W,
    offset: u64,
    entries: Vec<CentralEntry>,
}

impl<W: Write> Zip64Builder<W> {
    pub fn new(out: W) -> Self {
        Self {
            out,
            offset: 0,
            entries: Vec::new(),
        }
    }

    fn write_all(&mut self, bytes: &[u8]) -> Result<(), Error> {
        self.out.write_all(bytes)?;
        self.offset += bytes.len() as u64;
        Ok(())
    }

    /// Normalizes a cpio-style member path (`./foo/bar`) to a clean ZIP path (`foo/bar`).
    fn zip_name(raw: &str, is_dir: bool) -> String {
        let mut s = raw;
        while let Some(rest) = s.strip_prefix("./") {
            s = rest;
        }
        while let Some(rest) = s.strip_prefix('/') {
            s = rest;
        }
        let mut out = s.to_string();
        if is_dir && !out.is_empty() && !out.ends_with('/') {
            out.push('/');
        }
        out
    }

    /// Adds a directory entry.
    pub fn add_dir(&mut self, name: &str) -> Result<(), Error> {
        let zip_name = Self::zip_name(name, true);
        if zip_name.is_empty() || zip_name == "./" || zip_name == "/" {
            return Ok(());
        }
        let local_offset = self.offset;
        let flags = FLAG_UTF8;
        let name_bytes = zip_name.as_bytes();
        let name_len = u16::try_from(name_bytes.len())
            .map_err(|_| Error::ImplausibleNameSize(name_bytes.len() as u64))?;

        let mut hdr = Vec::with_capacity(30 + name_bytes.len());
        hdr.extend_from_slice(&SIG_LOCAL);
        hdr.extend_from_slice(&VERSION_ZIP64.to_le_bytes());
        hdr.extend_from_slice(&flags.to_le_bytes());
        hdr.extend_from_slice(&METHOD_STORE.to_le_bytes());
        hdr.extend_from_slice(&0u16.to_le_bytes()); // mtime
        hdr.extend_from_slice(&0x5821u16.to_le_bytes()); // mdate (2024-01-01)
        hdr.extend_from_slice(&0u32.to_le_bytes()); // crc
        hdr.extend_from_slice(&0u32.to_le_bytes()); // comp
        hdr.extend_from_slice(&0u32.to_le_bytes()); // uncomp
        hdr.extend_from_slice(&name_len.to_le_bytes());
        hdr.extend_from_slice(&0u16.to_le_bytes()); // extra len
        hdr.extend_from_slice(name_bytes);
        self.write_all(&hdr)?;

        self.entries.push(CentralEntry {
            name: zip_name,
            mode: MODE_DIRECTORY,
            method: METHOD_STORE,
            crc: 0,
            comp_size: 0,
            uncomp_size: 0,
            local_offset,
            flags,
        });
        Ok(())
    }

    /// Streams `size` bytes from `reader` as a `DEFLATE` (level-0 stored blocks) ZIP64
    /// entry, computing CRC32 on the fly and writing it in the trailing ZIP64 Data
    /// Descriptor.
    pub fn add_reader<R: Read>(
        &mut self,
        name: &str,
        mode: u32,
        size: u64,
        reader: &mut R,
    ) -> Result<(), Error> {
        let zip_name = Self::zip_name(name, false);
        let local_offset = self.offset;
        let flags = FLAG_DATA_DESC | FLAG_UTF8;
        let name_bytes = zip_name.as_bytes();
        let name_len = u16::try_from(name_bytes.len())
            .map_err(|_| Error::ImplausibleNameSize(name_bytes.len() as u64))?;

        // Match Apple BOMCopier's streaming ZIP64 local header:
        // ver=45, flags=0x0808, method=8 (DEFLATE), crc=0, csz=0, usz=0,
        // extra 0x0001 (16 bytes: uncompressed u64, compressed 0u64).
        let mut extra = [0u8; 20];
        extra[0..2].copy_from_slice(&EXTRA_ZIP64.to_le_bytes());
        extra[2..4].copy_from_slice(&16u16.to_le_bytes());
        extra[4..12].copy_from_slice(&size.to_le_bytes());
        extra[12..20].copy_from_slice(&0u64.to_le_bytes());

        let mut hdr = Vec::with_capacity(30 + name_bytes.len() + extra.len());
        hdr.extend_from_slice(&SIG_LOCAL);
        hdr.extend_from_slice(&VERSION_ZIP64.to_le_bytes());
        hdr.extend_from_slice(&flags.to_le_bytes());
        hdr.extend_from_slice(&METHOD_DEFLATE.to_le_bytes());
        hdr.extend_from_slice(&0u16.to_le_bytes()); // mtime
        hdr.extend_from_slice(&0x5821u16.to_le_bytes()); // mdate
        hdr.extend_from_slice(&0u32.to_le_bytes()); // crc in data descriptor
        hdr.extend_from_slice(&0u32.to_le_bytes()); // comp size in data descriptor
        hdr.extend_from_slice(&0u32.to_le_bytes()); // uncomp size in ZIP64 extra + data descriptor
        hdr.extend_from_slice(&name_len.to_le_bytes());
        hdr.extend_from_slice(&(extra.len() as u16).to_le_bytes());
        hdr.extend_from_slice(name_bytes);
        hdr.extend_from_slice(&extra);
        self.write_all(&hdr)?;

        let mut crc = Crc::new();
        let mut buf = vec![0u8; COPY_BUF];
        let mut comp_size = 0u64;
        if size == 0 {
            // RFC 1951 §3.2.4: an empty DEFLATE stream still carries one final 0-byte stored block.
            let empty_block = [0x01u8, 0x00, 0x00, 0xff, 0xff];
            self.out.write_all(&empty_block)?;
            comp_size = empty_block.len() as u64;
        } else {
            const MAX_STORED_BLOCK: usize = u16::MAX as usize;
            let mut left = size;
            while left > 0 {
                let want = (left as usize).min(buf.len());
                let got = read_some(reader, &mut buf[..want])?;
                if got == 0 {
                    return Err(Error::Truncated);
                }
                crc.update(&buf[..got]);
                left -= got as u64;
                let mut pos = 0;
                while pos < got {
                    let block_len = (got - pos).min(MAX_STORED_BLOCK);
                    let is_final = left == 0 && pos + block_len == got;
                    let len16 = block_len as u16;
                    let nlen16 = !len16;
                    let mut bh = [0u8; 5];
                    bh[0] = u8::from(is_final);
                    bh[1..3].copy_from_slice(&len16.to_le_bytes());
                    bh[3..5].copy_from_slice(&nlen16.to_le_bytes());
                    self.out.write_all(&bh)?;
                    self.out.write_all(&buf[pos..pos + block_len])?;
                    comp_size += 5 + block_len as u64;
                    pos += block_len;
                }
            }
        }
        self.offset += comp_size;

        let checksum = crc.sum();
        let mut dd = [0u8; 24];
        dd[0..4].copy_from_slice(&SIG_DATA_DESC);
        dd[4..8].copy_from_slice(&checksum.to_le_bytes());
        dd[8..16].copy_from_slice(&comp_size.to_le_bytes());
        dd[16..24].copy_from_slice(&size.to_le_bytes());
        self.write_all(&dd)?;

        self.entries.push(CentralEntry {
            name: zip_name,
            mode,
            method: METHOD_DEFLATE,
            crc: checksum,
            comp_size,
            uncomp_size: size,
            local_offset,
            flags,
        });
        Ok(())
    }

    /// Writes the Central Directory, ZIP64 EOCD, ZIP64 Locator, and EOCD, returning `W`.
    pub fn finish(mut self) -> Result<W, Error> {
        let cd_offset = self.offset;
        let entries = std::mem::take(&mut self.entries);
        let count = entries.len() as u64;

        for entry in &entries {
            let name_bytes = entry.name.as_bytes();
            let name_len = name_bytes.len() as u16;
            let mut extra = [0u8; 28];
            extra[0..2].copy_from_slice(&EXTRA_ZIP64.to_le_bytes());
            extra[2..4].copy_from_slice(&24u16.to_le_bytes());
            extra[4..12].copy_from_slice(&entry.uncomp_size.to_le_bytes());
            extra[12..20].copy_from_slice(&entry.comp_size.to_le_bytes());
            extra[20..28].copy_from_slice(&entry.local_offset.to_le_bytes());

            let external_attr = entry.mode << 16;
            let mut cd = Vec::with_capacity(46 + name_bytes.len() + extra.len());
            cd.extend_from_slice(&SIG_CENTRAL);
            cd.extend_from_slice(&VERSION_MADE_BY_UNIX_ZIP64.to_le_bytes());
            cd.extend_from_slice(&VERSION_ZIP64.to_le_bytes());
            cd.extend_from_slice(&entry.flags.to_le_bytes());
            cd.extend_from_slice(&entry.method.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes()); // mtime
            cd.extend_from_slice(&0x5821u16.to_le_bytes()); // mdate
            cd.extend_from_slice(&entry.crc.to_le_bytes());
            cd.extend_from_slice(&u32::MAX.to_le_bytes());
            cd.extend_from_slice(&u32::MAX.to_le_bytes());
            cd.extend_from_slice(&name_len.to_le_bytes());
            cd.extend_from_slice(&(extra.len() as u16).to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes()); // comment len
            cd.extend_from_slice(&0u16.to_le_bytes()); // disk start
            cd.extend_from_slice(&0u16.to_le_bytes()); // internal attr
            cd.extend_from_slice(&external_attr.to_le_bytes());
            cd.extend_from_slice(&u32::MAX.to_le_bytes()); // local offset in ZIP64 extra
            cd.extend_from_slice(name_bytes);
            cd.extend_from_slice(&extra);
            self.write_all(&cd)?;
        }

        let cd_size = self.offset - cd_offset;
        let zip64_eocd_offset = self.offset;

        // ZIP64 End of Central Directory Record (56 bytes)
        let mut z64 = [0u8; 56];
        z64[0..4].copy_from_slice(&SIG_ZIP64_EOCD);
        z64[4..12].copy_from_slice(&44u64.to_le_bytes()); // remaining size
        z64[12..14].copy_from_slice(&VERSION_MADE_BY_UNIX_ZIP64.to_le_bytes());
        z64[14..16].copy_from_slice(&VERSION_ZIP64.to_le_bytes());
        z64[16..20].copy_from_slice(&0u32.to_le_bytes()); // disk number
        z64[20..24].copy_from_slice(&0u32.to_le_bytes()); // cd start disk
        z64[24..32].copy_from_slice(&count.to_le_bytes());
        z64[32..40].copy_from_slice(&count.to_le_bytes());
        z64[40..48].copy_from_slice(&cd_size.to_le_bytes());
        z64[48..56].copy_from_slice(&cd_offset.to_le_bytes());
        self.write_all(&z64)?;

        // ZIP64 End of Central Directory Locator (20 bytes)
        let mut loc = [0u8; 20];
        loc[0..4].copy_from_slice(&SIG_ZIP64_LOC);
        loc[4..8].copy_from_slice(&0u32.to_le_bytes());
        loc[8..16].copy_from_slice(&zip64_eocd_offset.to_le_bytes());
        loc[16..20].copy_from_slice(&1u32.to_le_bytes()); // total disks
        self.write_all(&loc)?;

        // Standard EOCD (22 bytes) with ZIP64 sentinels
        let mut eocd = [0u8; 22];
        eocd[0..4].copy_from_slice(&SIG_EOCD);
        eocd[4..6].copy_from_slice(&0u16.to_le_bytes());
        eocd[6..8].copy_from_slice(&0u16.to_le_bytes());
        let count16 = u16::try_from(count).unwrap_or(u16::MAX);
        eocd[8..10].copy_from_slice(&count16.to_le_bytes());
        eocd[10..12].copy_from_slice(&count16.to_le_bytes());
        let cd_size32 = u32::try_from(cd_size).unwrap_or(u32::MAX);
        let cd_off32 = u32::try_from(cd_offset).unwrap_or(u32::MAX);
        eocd[12..16].copy_from_slice(&cd_size32.to_le_bytes());
        eocd[16..20].copy_from_slice(&cd_off32.to_le_bytes());
        eocd[20..22].copy_from_slice(&0u16.to_le_bytes()); // comment len
        self.write_all(&eocd)?;

        self.out.flush()?;
        Ok(self.out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::MemorySink;
    use flate2::write::DeflateEncoder;
    use flate2::Compression;

    #[test]
    fn zip64_store_roundtrip() {
        let mut buf = Vec::new();
        let mut b = Zip64Builder::new(&mut buf);
        b.add_dir("./photos").unwrap();
        let payload = b"hello zip64 world over 8 GiB format".as_slice();
        let mut r = payload;
        b.add_reader(
            "./photos/big.bin",
            MODE_REGULAR,
            payload.len() as u64,
            &mut r,
        )
        .unwrap();
        b.finish().unwrap();

        let mut sink = MemorySink::default();
        let count = extract(buf.as_slice(), &mut sink).unwrap();
        assert_eq!(count, 1);
        let entries = sink.into_entries();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].name, "photos");
        assert!(entries[0].is_directory());
        assert_eq!(entries[1].name, "photos/big.bin");
        assert_eq!(entries[1].data, payload);
    }

    #[test]
    fn zip64_empty_and_multiblock_stored_deflate_roundtrip() {
        let mut buf = Vec::new();
        let mut b = Zip64Builder::new(&mut buf);

        let mut empty: &[u8] = &[];
        b.add_reader("./empty.bin", MODE_REGULAR, 0, &mut empty)
            .unwrap();

        // Spans 4 RFC 1951 stored blocks (3 * 65,535 + 3,395 = 200,000 bytes).
        let big: Vec<u8> = (0..200_000usize).map(|i| ((i * 31) & 0xff) as u8).collect();
        let mut big_r = big.as_slice();
        b.add_reader("./multi.bin", MODE_REGULAR, big.len() as u64, &mut big_r)
            .unwrap();
        b.finish().unwrap();

        let mut sink = MemorySink::default();
        let count = extract(buf.as_slice(), &mut sink).unwrap();
        assert_eq!(count, 2);
        let entries = sink.into_entries();
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].name, "empty.bin");
        assert!(entries[0].data.is_empty());
        assert_eq!(entries[1].name, "multi.bin");
        assert_eq!(entries[1].data, big);
    }

    #[test]
    fn apple_bomcopier_deflate_zip64_streaming_extract() {
        // Reproduces the exact wire shape captured from iOS 26 sharingd/BOMCopier:
        // ver=45, flags=0x0008, method=8 (DEFLATE), crc=0, csz=0, usz=0,
        // extra 0x0001 (16 bytes: uncomp_size u64, 0u64), trailing PK\x07\x08 + crc + 64-bit sizes.
        let payload = b"Apple AirDrop >8 GiB streaming DEFLATE ZIP64 test payload!".repeat(200);
        let mut crc = Crc::new();
        crc.update(&payload);
        let checksum = crc.sum();

        let mut enc = DeflateEncoder::new(Vec::new(), Compression::fast());
        enc.write_all(&payload).unwrap();
        let compressed = enc.finish().unwrap();

        let name = b"bigfile.zip";
        let mut extra = Vec::new();
        extra.extend_from_slice(&EXTRA_ZIP64.to_le_bytes());
        extra.extend_from_slice(&16u16.to_le_bytes());
        extra.extend_from_slice(&(payload.len() as u64).to_le_bytes());
        extra.extend_from_slice(&0u64.to_le_bytes());

        let mut wire = Vec::new();
        wire.extend_from_slice(&SIG_LOCAL);
        wire.extend_from_slice(&VERSION_ZIP64.to_le_bytes());
        wire.extend_from_slice(&FLAG_DATA_DESC.to_le_bytes());
        wire.extend_from_slice(&METHOD_DEFLATE.to_le_bytes());
        wire.extend_from_slice(&0u16.to_le_bytes());
        wire.extend_from_slice(&0x5821u16.to_le_bytes());
        wire.extend_from_slice(&0u32.to_le_bytes());
        wire.extend_from_slice(&0u32.to_le_bytes());
        wire.extend_from_slice(&0u32.to_le_bytes());
        wire.extend_from_slice(&(name.len() as u16).to_le_bytes());
        wire.extend_from_slice(&(extra.len() as u16).to_le_bytes());
        wire.extend_from_slice(name);
        wire.extend_from_slice(&extra);
        wire.extend_from_slice(&compressed);
        // ZIP64 Data Descriptor
        wire.extend_from_slice(&SIG_DATA_DESC);
        wire.extend_from_slice(&checksum.to_le_bytes());
        wire.extend_from_slice(&(compressed.len() as u64).to_le_bytes());
        wire.extend_from_slice(&(payload.len() as u64).to_le_bytes());
        // Central Directory marker
        wire.extend_from_slice(&SIG_CENTRAL);

        let mut sink = MemorySink::default();
        let count = crate::extract(wire.as_slice(), &mut sink).unwrap();
        assert_eq!(count, 1);
        let entries = sink.into_entries();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "bigfile.zip");
        assert_eq!(entries[0].data, payload);
    }

    #[test]
    fn stored_member_with_inconsistent_sizes_is_not_published() {
        let mut wire = vec![0u8; 30];
        wire[..4].copy_from_slice(&SIG_LOCAL);
        wire[18..22].copy_from_slice(&1u32.to_le_bytes());
        wire[22..26].copy_from_slice(&2u32.to_le_bytes());
        wire[26..28].copy_from_slice(&1u16.to_le_bytes());
        wire.extend_from_slice(b"ab");
        let mut sink = MemorySink::default();
        assert!(matches!(extract(&wire[..], &mut sink), Err(Error::Io(_))));
    }

    #[test]
    fn skipped_deflate_member_hits_uncompressed_limit() {
        // Traversal name `../bomb.bin` makes `safe_name` return `None` (`target` is `None`),
        // yet the cumulative uncompressed cap must still abort before inflating unboundedly.
        let payload = vec![b'A'; 16 * 1024];
        let mut crc = Crc::new();
        crc.update(&payload);
        let checksum = crc.sum();

        let mut enc = DeflateEncoder::new(Vec::new(), Compression::best());
        enc.write_all(&payload).unwrap();
        let compressed = enc.finish().unwrap();

        let name = b"../bomb.bin";
        let mut wire = Vec::new();
        wire.extend_from_slice(&SIG_LOCAL);
        wire.extend_from_slice(&20u16.to_le_bytes()); // version_needed
        wire.extend_from_slice(&0u16.to_le_bytes()); // flags
        wire.extend_from_slice(&METHOD_DEFLATE.to_le_bytes());
        wire.extend_from_slice(&0u16.to_le_bytes());
        wire.extend_from_slice(&0u16.to_le_bytes());
        wire.extend_from_slice(&checksum.to_le_bytes());
        wire.extend_from_slice(&(compressed.len() as u32).to_le_bytes());
        wire.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        wire.extend_from_slice(&(name.len() as u16).to_le_bytes());
        wire.extend_from_slice(&0u16.to_le_bytes()); // extra_len
        wire.extend_from_slice(name);
        wire.extend_from_slice(&compressed);
        wire.extend_from_slice(&SIG_CENTRAL);

        let mut sink = MemorySink::default();
        let err = extract_with_limit(wire.as_slice(), &mut sink, 4096).unwrap_err();
        assert!(matches!(err, Error::OversizedMember), "got {err:?}");
    }
}
