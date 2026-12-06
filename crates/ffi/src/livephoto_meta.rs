//! 实况视频的 Apple QuickTime 重建：单 `mdat` + `ftyp=qt  ` + 干净 `still-image-time` `mebx` 轨 + 干净 `moov/meta`。
//!
//! # 2026-12-05 重构背景（解决一加相机实况发 iPhone 长按播放完全透明）
//!
//! 旧版把 iPhone 15 Pro 模板（`livephoto_meta.bin`）里的 3 条 `mebx` 轨与 1008 字节 `moov/meta`
//! 原封不动嫁接到一加相机视频上，导致四个叠加缺陷：
//! 1. 强行塞入了别的 iPhone 1920×1440 视频的 `live-photo-info`（逐帧防抖）与 `still-image-transform`
//!    （3×3 单应性矩阵），iOS 相册长按走实况渲染管线时画面完全透明；
//! 2. 模板 `tref/cdsc` 写死指向 `track_ID=1`，而一加相机视频里 `id=1` 是 `soun`、`id=2` 才是 `vide`；
//! 3. 模板按 `mvhd.timescale=600` 写死 `tkhd/elst`，插进一加 `ts=10000` 后时基缩水 16.7 倍；
//! 4. 产物保留了 `mp42`、双 `mdat`、792 KB OPPO `comm` 私有段，且 `moov/meta` 夹带了模板原拍摄者的
//!    GPS `location.ISO6709`、机型与日期。
//!
//! 新版彻底弃用静态 `mebx` 模板，按目标视频自身的 `mvhd.timescale`、实际 `vide track_ID` 与
//! `MotionPhotoPresentationTimestampUs` 动态生成 1 条纯 `still-image-time` `mebx` 轨和仅含
//! `content.identifier` 的干净 `moov/meta`，并重组为标准单 `mdat` QuickTime（`ftyp(qt  ) · wide · mdat · moov`），
//! 丢弃 `comm`/`free`，精确重算所有原始轨道的 `stco`/`co64`。

const IDENTIFIER_LEN: usize = 36;

/// Apple `still-image-time` 样本（取自真机 `apple.mov` `trak5` 的第 1 项）：
/// `[u32 size=9][u32 local_key_id=1][i8 value=-1 (0xFF)]`。
const STILL_IMAGE_TIME_SAMPLE: [u8; 9] = [0, 0, 0, 9, 0, 0, 0, 1, 0xFF];

fn read_u32(bytes: &[u8], at: usize) -> u32 {
    u32::from_be_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]])
}

fn read_u64(bytes: &[u8], at: usize) -> u64 {
    u64::from_be_bytes([
        bytes[at],
        bytes[at + 1],
        bytes[at + 2],
        bytes[at + 3],
        bytes[at + 4],
        bytes[at + 5],
        bytes[at + 6],
        bytes[at + 7],
    ])
}

fn wrap_box(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + body.len());
    out.extend_from_slice(&((8 + body.len()) as u32).to_be_bytes());
    out.extend_from_slice(kind);
    out.extend_from_slice(body);
    out
}

/// 构造仅含 `com.apple.quicktime.content.identifier` 的干净 `moov/meta` box。
///
/// 不携带任何 GPS、Make、Model 或拍摄日期，避免污染或覆盖原片拍摄信息。
pub(crate) fn build_content_id_meta(uuid: &str) -> Option<Vec<u8>> {
    if uuid.len() != IDENTIFIER_LEN {
        return None;
    }
    // hdlr: fullbox(4) + pre_defined(4=0) + handler_type("mdta") + reserved(12=0) + name("")
    let mut hdlr_body = Vec::with_capacity(25);
    hdlr_body.extend_from_slice(&[0u8; 8]);
    hdlr_body.extend_from_slice(b"mdta");
    hdlr_body.extend_from_slice(&[0u8; 12]);
    hdlr_body.push(0);
    let hdlr = wrap_box(b"hdlr", &hdlr_body);

    // keys: fullbox(4=0) + entry_count(4=1) + [entry_size(4) + "mdta" + key_bytes]
    let key = b"com.apple.quicktime.content.identifier";
    let mut keys_body = Vec::with_capacity(8 + 8 + key.len());
    keys_body.extend_from_slice(&[0u8; 4]);
    keys_body.extend_from_slice(&1u32.to_be_bytes());
    keys_body.extend_from_slice(&((8 + key.len()) as u32).to_be_bytes());
    keys_body.extend_from_slice(b"mdta");
    keys_body.extend_from_slice(key);
    let keys = wrap_box(b"keys", &keys_body);

    // data: type=1 (UTF-8) + locale=0 + uuid(36 bytes)
    let mut data_body = Vec::with_capacity(8 + IDENTIFIER_LEN);
    data_body.extend_from_slice(&1u32.to_be_bytes());
    data_body.extend_from_slice(&0u32.to_be_bytes());
    data_body.extend_from_slice(uuid.as_bytes());
    let data = wrap_box(b"data", &data_body);

    // ilst item: key_index=1 (1-based) + data box
    let item = wrap_box(&1u32.to_be_bytes(), &data);
    let ilst = wrap_box(b"ilst", &item);

    // QuickTime moov/meta (non-FullBox, 直接跟 hdlr/keys/ilst，与 apple.mov 一致)
    let mut meta_body = Vec::with_capacity(hdlr.len() + keys.len() + ilst.len());
    meta_body.extend_from_slice(&hdlr);
    meta_body.extend_from_slice(&keys);
    meta_body.extend_from_slice(&ilst);
    Some(wrap_box(b"meta", &meta_body))
}

/// 给相机 MP4 重建标准单 `mdat` Apple QuickTime 实况视频（不指定静帧时刻时默认取视频中点）。
#[cfg(test)]
pub fn attach(video: &[u8], uuid: &str) -> Option<Vec<u8>> {
    attach_with_time(video, uuid, None)
}

/// 给相机 MP4 重建标准单 `mdat` Apple QuickTime 实况视频。
///
/// `still_time_us` 为 XMP 中 `MotionPhotoPresentationTimestampUs`（微秒）；缺失或非法时回落到视频中点。
pub fn attach_with_time(video: &[u8], uuid: &str, still_time_us: Option<i64>) -> Option<Vec<u8>> {
    if uuid.len() != IDENTIFIER_LEN {
        crate::debug_log("OPAirDropLive", "attach: uuid 长度不对");
        return None;
    }

    let (moov_at, moov_hdr, moov_size) = find_top_box(video, b"moov")?;
    let (mdat_at, mdat_hdr, mdat_size) = find_top_box(video, b"mdat")?;
    if moov_size < moov_hdr || mdat_size < mdat_hdr {
        return None;
    }

    let moov = &video[moov_at..moov_at + moov_size];
    // 已含 mebx 轨的属于 Apple 原生实况，不重复改写。
    if moov.windows(4).any(|w| w == b"mebx") {
        crate::debug_log("OPAirDropLive", "attach: moov 已有 mebx，跳过");
        return None;
    }

    let orig_mdat_data_offset = mdat_at + mdat_hdr;
    let orig_mdat_payload = &video[orig_mdat_data_offset..mdat_at + mdat_size];

    // 拆解原 moov 的子 box：保留 mvhd、vide 轨、soun 轨及其他非 meta 子 box。
    let mut mvhd_box: Option<Vec<u8>> = None;
    let mut vide_traks: Vec<Vec<u8>> = Vec::new();
    let mut soun_traks: Vec<Vec<u8>> = Vec::new();
    let mut other_traks: Vec<Vec<u8>> = Vec::new();
    let mut other_children: Vec<Vec<u8>> = Vec::new();

    let mut at = moov_hdr;
    while at + 8 <= moov.len() {
        let size = read_u32(moov, at) as usize;
        if size < 8 || at + size > moov.len() {
            crate::debug_log("OPAirDropLive", "attach: moov 子 box 长度越界");
            return None;
        }
        let kind = &moov[at + 4..at + 8];
        let slice = &moov[at..at + size];
        match kind {
            b"mvhd" => mvhd_box = Some(slice.to_vec()),
            b"meta" | b"udta" => {
                // 丢掉旧 meta/udta（后面会写干净的 content.identifier meta）
            }
            b"trak" => match track_handler(slice) {
                Some(b"vide") => vide_traks.push(slice.to_vec()),
                Some(b"soun") => soun_traks.push(slice.to_vec()),
                _ => other_traks.push(slice.to_vec()),
            },
            _ => other_children.push(slice.to_vec()),
        }
        at += size;
    }
    if at != moov.len() || vide_traks.is_empty() {
        crate::debug_log("OPAirDropLive", "attach: moov 缺少 vide 轨或子 box 未走完");
        return None;
    }

    let mut mvhd = mvhd_box?;
    let (orig_mvhd_ts, orig_mvhd_dur) = parse_mvhd_timing(&mvhd)?;
    // 统一 movie timescale 为 Apple 原生 600（与 apple.mov 一致）：
    // 避免一加相机 ts=10000 导致 still-image-time 样本时长仅 0.1ms（Apple 为 1/600s ≈ 1.67ms）。
    const TARGET_MVHD_TS: u32 = 600;
    let mvhd_timescale = TARGET_MVHD_TS;
    let mvhd_duration = rescale_ticks(orig_mvhd_dur, orig_mvhd_ts, TARGET_MVHD_TS);
    if !rewrite_mvhd_timing(&mut mvhd, mvhd_timescale, mvhd_duration) {
        return None;
    }

    // 统一重排轨号对齐 Apple/后置实况：vide=1, soun=2, other=3.., still-image-time=最后。
    // 一加前置相机由 Android MediaMuxer 封装，原为 soun=1 / vide=2 + co64 + 3 巨块 stsc +
    // 无 vide edts + 无 pasp + hvcC(0x03) + ts=10000，全部归一化对齐 Apple QuickTime。
    let vide_track_id = 1u32;
    let total_orig_traks = (vide_traks.len() + soun_traks.len() + other_traks.len()) as u32;
    let meta_track_id = total_orig_traks + 1;
    if !rewrite_mvhd_next_track_id(&mut mvhd, meta_track_id + 1) {
        return None;
    }

    // 计算新单 mdat 布局：ftyp(20) + wide(8) + mdat(8 或 16 字节头 + 原样本 + 9 B still-image-time)
    const FTYP_QT: [u8; 20] = [
        0, 0, 0, 20, b'f', b't', b'y', b'p', b'q', b't', b' ', b' ', 0, 0, 0, 0, b'q', b't', b' ',
        b' ',
    ];
    const WIDE: [u8; 8] = [0, 0, 0, 8, b'w', b'i', b'd', b'e'];

    let new_mdat_payload_len = orig_mdat_payload.len() + STILL_IMAGE_TIME_SAMPLE.len();
    let new_mdat_hdr_len = if 8 + new_mdat_payload_len <= u32::MAX as usize {
        8
    } else {
        16
    };
    let new_mdat_data_offset = FTYP_QT.len() + WIDE.len() + new_mdat_hdr_len;
    let delta = (new_mdat_data_offset as i64) - (orig_mdat_data_offset as i64);
    let still_sample_offset = new_mdat_data_offset + orig_mdat_payload.len();

    // 归一化所有保留轨道：重排轨号、重算 600 时基 tkhd/elst、展开 1-sample/chunk stsc+stco、
    // 补 vide edts/elst 与 pasp(1:1)、清 compressorname 空格、修 mdhd 语言与 hvcC byte 21。
    let mut next_id = 1u32;
    let mut norm_traks: Vec<Vec<u8>> = Vec::with_capacity(total_orig_traks as usize);
    for t in &vide_traks {
        let nt = normalize_track(
            t,
            next_id,
            delta,
            true,
            orig_mvhd_ts,
            mvhd_timescale,
            mvhd_duration,
        )?;
        norm_traks.push(nt);
        next_id += 1;
    }
    for t in &soun_traks {
        let nt = normalize_track(
            t,
            next_id,
            delta,
            false,
            orig_mvhd_ts,
            mvhd_timescale,
            mvhd_duration,
        )?;
        norm_traks.push(nt);
        next_id += 1;
    }
    for t in &other_traks {
        let nt = normalize_track(
            t,
            next_id,
            delta,
            false,
            orig_mvhd_ts,
            mvhd_timescale,
            mvhd_duration,
        )?;
        norm_traks.push(nt);
        next_id += 1;
    }

    // 计算 still-image-time 在 mvhd.timescale 下的展示时刻
    let still_ticks = compute_still_ticks(still_time_us, mvhd_timescale, mvhd_duration);
    let still_trak = build_still_image_time_trak(
        meta_track_id,
        vide_track_id,
        mvhd_timescale,
        still_ticks,
        still_sample_offset as u64,
    )?;
    let meta_box = build_content_id_meta(uuid)?;

    // 组装新 moov（顺序对齐 Apple：mvhd、vide(id=1)、soun(id=2)、other、still-image-time mebx、meta）
    let mut moov_body = Vec::with_capacity(moov.len() + still_trak.len() + meta_box.len());
    moov_body.extend_from_slice(&mvhd);
    for t in &norm_traks {
        moov_body.extend_from_slice(t);
    }
    for c in &other_children {
        moov_body.extend_from_slice(c);
    }
    moov_body.extend_from_slice(&still_trak);
    moov_body.extend_from_slice(&meta_box);
    let new_moov = wrap_box(b"moov", &moov_body);

    let total_len =
        FTYP_QT.len() + WIDE.len() + new_mdat_hdr_len + new_mdat_payload_len + new_moov.len();
    let mut out = Vec::with_capacity(total_len);
    out.extend_from_slice(&FTYP_QT);
    out.extend_from_slice(&WIDE);
    if new_mdat_hdr_len == 8 {
        out.extend_from_slice(&((8 + new_mdat_payload_len) as u32).to_be_bytes());
        out.extend_from_slice(b"mdat");
    } else {
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(b"mdat");
        out.extend_from_slice(&((16 + new_mdat_payload_len) as u64).to_be_bytes());
    }
    out.extend_from_slice(orig_mdat_payload);
    out.extend_from_slice(&STILL_IMAGE_TIME_SAMPLE);
    out.extend_from_slice(&new_moov);
    Some(out)
}

fn compute_still_ticks(still_time_us: Option<i64>, timescale: u32, duration: u64) -> u32 {
    if duration <= 1 || timescale == 0 {
        return 0;
    }
    let max_ticks = duration.saturating_sub(1).min(u32::MAX as u64);
    match still_time_us {
        Some(us) if us > 0 => {
            let ticks = ((us as u128) * (timescale as u128) / 1_000_000u128) as u64;
            ticks.min(max_ticks) as u32
        }
        _ => (duration / 2).min(max_ticks) as u32,
    }
}

/// 构造 1 条纯 `com.apple.quicktime.still-image-time` `mebx` 轨（对齐 Apple `apple.mov` `trak5` 的 key1 结构）。
fn build_still_image_time_trak(
    track_id: u32,
    vide_track_id: u32,
    timescale: u32,
    still_ticks: u32,
    sample_offset: u64,
) -> Option<Vec<u8>> {
    // 1. tkhd (ver=0, flags=0x00000F, 92 bytes total -> 84 bytes body)
    let mut tkhd_body = vec![0u8; 84];
    tkhd_body[3] = 0x0F; // enabled | in_movie | in_preview | in_poster
    tkhd_body[12..16].copy_from_slice(&track_id.to_be_bytes());
    let track_dur = still_ticks.saturating_add(1);
    tkhd_body[20..24].copy_from_slice(&track_dur.to_be_bytes());
    // identity matrix at offset 40..76
    tkhd_body[40..44].copy_from_slice(&0x0001_0000u32.to_be_bytes());
    tkhd_body[56..60].copy_from_slice(&0x0001_0000u32.to_be_bytes());
    tkhd_body[72..76].copy_from_slice(&0x4000_0000u32.to_be_bytes());
    let tkhd = wrap_box(b"tkhd", &tkhd_body);

    // 2. edts -> elst
    let mut elst_body = Vec::with_capacity(32);
    elst_body.extend_from_slice(&[0u8; 4]); // version/flags
    if still_ticks > 0 {
        elst_body.extend_from_slice(&2u32.to_be_bytes());
        // empty edit: duration=still_ticks, media_time=-1, media_rate=1.0
        elst_body.extend_from_slice(&still_ticks.to_be_bytes());
        elst_body.extend_from_slice(&(-1i32).to_be_bytes());
        elst_body.extend_from_slice(&0x0001_0000u32.to_be_bytes());
        // sample edit: duration=1, media_time=0, media_rate=1.0
        elst_body.extend_from_slice(&1u32.to_be_bytes());
        elst_body.extend_from_slice(&0i32.to_be_bytes());
        elst_body.extend_from_slice(&0x0001_0000u32.to_be_bytes());
    } else {
        elst_body.extend_from_slice(&1u32.to_be_bytes());
        elst_body.extend_from_slice(&1u32.to_be_bytes());
        elst_body.extend_from_slice(&0i32.to_be_bytes());
        elst_body.extend_from_slice(&0x0001_0000u32.to_be_bytes());
    }
    let edts = wrap_box(b"edts", &wrap_box(b"elst", &elst_body));

    // 3. tref -> cdsc pointing to the actual vide track_id
    let tref = wrap_box(b"tref", &wrap_box(b"cdsc", &vide_track_id.to_be_bytes()));

    // 4. mdia
    // mdhd (ver=0, 24 bytes body)
    let mut mdhd_body = vec![0u8; 24];
    mdhd_body[12..16].copy_from_slice(&timescale.to_be_bytes());
    mdhd_body[16..20].copy_from_slice(&1u32.to_be_bytes()); // duration = 1 tick
    mdhd_body[20..22].copy_from_slice(&0x55C4u16.to_be_bytes()); // und
    let mdhd = wrap_box(b"mdhd", &mdhd_body);

    // hdlr (QuickTime Core Media Metadata)
    let mut hdlr_body = Vec::with_capacity(44);
    hdlr_body.extend_from_slice(&[0u8; 4]);
    hdlr_body.extend_from_slice(b"mhlr");
    hdlr_body.extend_from_slice(b"meta");
    hdlr_body.extend_from_slice(b"appl");
    hdlr_body.extend_from_slice(&1u32.to_be_bytes());
    hdlr_body.extend_from_slice(&0u32.to_be_bytes());
    let name = b"Core Media Metadata";
    hdlr_body.push(name.len() as u8);
    hdlr_body.extend_from_slice(name);
    let hdlr = wrap_box(b"hdlr", &hdlr_body);

    // minf -> gmhd(gmin) + hdlr(dhlr/alis) + dinf(dref/alis) + stbl
    let gmin_body: [u8; 16] = [
        0, 0, 0, 0, // version/flags
        0x00, 0x40, // graphicsMode = 64 (ditherCopy)
        0x80, 0x00, 0x80, 0x00, 0x80, 0x00, // opColor
        0x00, 0x00, // balance
        0x00, 0x00, // reserved
    ];
    let gmhd = wrap_box(b"gmhd", &wrap_box(b"gmin", &gmin_body));

    let mut dhlr_body = Vec::with_capacity(48);
    dhlr_body.extend_from_slice(&[0u8; 4]);
    dhlr_body.extend_from_slice(b"dhlr");
    dhlr_body.extend_from_slice(b"alis");
    dhlr_body.extend_from_slice(b"appl");
    dhlr_body.extend_from_slice(&[0u8; 8]);
    let dname = b"Core Media Data Handler";
    dhlr_body.push(dname.len() as u8);
    dhlr_body.extend_from_slice(dname);
    let dhlr = wrap_box(b"hdlr", &dhlr_body);

    let alis = wrap_box(b"alis", &[0, 0, 0, 1]);
    let mut dref_body = Vec::with_capacity(8 + alis.len());
    dref_body.extend_from_slice(&[0u8; 4]);
    dref_body.extend_from_slice(&1u32.to_be_bytes());
    dref_body.extend_from_slice(&alis);
    let dinf = wrap_box(b"dinf", &wrap_box(b"dref", &dref_body));

    // stsd -> mebx -> keys -> key #1 (com.apple.quicktime.still-image-time, dtyp=65 int8)
    let keyd_name = b"com.apple.quicktime.still-image-time";
    let mut keyd_body = Vec::with_capacity(4 + keyd_name.len());
    keyd_body.extend_from_slice(b"mdta");
    keyd_body.extend_from_slice(keyd_name);
    let keyd = wrap_box(b"keyd", &keyd_body);
    let dtyp = wrap_box(b"dtyp", &[0, 0, 0, 0, 0, 0, 0, 0x41]);
    let mut key1_body = Vec::with_capacity(keyd.len() + dtyp.len());
    key1_body.extend_from_slice(&keyd);
    key1_body.extend_from_slice(&dtyp);
    let key1 = wrap_box(&1u32.to_be_bytes(), &key1_body);
    let keys = wrap_box(b"keys", &key1);

    let mut mebx_body = Vec::with_capacity(8 + keys.len());
    mebx_body.extend_from_slice(&[0, 0, 0, 0, 0, 0, 0, 1]); // reserved(6) + data_ref_index(1)
    mebx_body.extend_from_slice(&keys);
    let mebx = wrap_box(b"mebx", &mebx_body);

    let mut stsd_body = Vec::with_capacity(8 + mebx.len());
    stsd_body.extend_from_slice(&[0u8; 4]);
    stsd_body.extend_from_slice(&1u32.to_be_bytes());
    stsd_body.extend_from_slice(&mebx);
    let stsd = wrap_box(b"stsd", &stsd_body);

    // stts: 1 entry (count=1, delta=1)
    let mut stts_body = Vec::with_capacity(16);
    stts_body.extend_from_slice(&[0u8; 4]);
    stts_body.extend_from_slice(&1u32.to_be_bytes());
    stts_body.extend_from_slice(&1u32.to_be_bytes());
    stts_body.extend_from_slice(&1u32.to_be_bytes());
    let stts = wrap_box(b"stts", &stts_body);

    // stsc: 1 entry (first_chunk=1, samples_per_chunk=1, sdi=1)
    let mut stsc_body = Vec::with_capacity(20);
    stsc_body.extend_from_slice(&[0u8; 4]);
    stsc_body.extend_from_slice(&1u32.to_be_bytes());
    stsc_body.extend_from_slice(&1u32.to_be_bytes());
    stsc_body.extend_from_slice(&1u32.to_be_bytes());
    stsc_body.extend_from_slice(&1u32.to_be_bytes());
    let stsc = wrap_box(b"stsc", &stsc_body);

    // stsz: sample_size=0, sample_count=1, entry[0]=9
    let mut stsz_body = Vec::with_capacity(16);
    stsz_body.extend_from_slice(&[0u8; 4]);
    stsz_body.extend_from_slice(&0u32.to_be_bytes());
    stsz_body.extend_from_slice(&1u32.to_be_bytes());
    stsz_body.extend_from_slice(&(STILL_IMAGE_TIME_SAMPLE.len() as u32).to_be_bytes());
    let stsz = wrap_box(b"stsz", &stsz_body);

    // stco (or co64 if > u32::MAX)
    let chunk_box = if sample_offset <= u32::MAX as u64 {
        let mut b = Vec::with_capacity(12);
        b.extend_from_slice(&[0u8; 4]);
        b.extend_from_slice(&1u32.to_be_bytes());
        b.extend_from_slice(&(sample_offset as u32).to_be_bytes());
        wrap_box(b"stco", &b)
    } else {
        let mut b = Vec::with_capacity(16);
        b.extend_from_slice(&[0u8; 4]);
        b.extend_from_slice(&1u32.to_be_bytes());
        b.extend_from_slice(&sample_offset.to_be_bytes());
        wrap_box(b"co64", &b)
    };

    let mut stbl_body = Vec::new();
    stbl_body.extend_from_slice(&stsd);
    stbl_body.extend_from_slice(&stts);
    stbl_body.extend_from_slice(&stsc);
    stbl_body.extend_from_slice(&stsz);
    stbl_body.extend_from_slice(&chunk_box);
    let stbl = wrap_box(b"stbl", &stbl_body);

    let mut minf_body = Vec::new();
    minf_body.extend_from_slice(&gmhd);
    minf_body.extend_from_slice(&dhlr);
    minf_body.extend_from_slice(&dinf);
    minf_body.extend_from_slice(&stbl);
    let minf = wrap_box(b"minf", &minf_body);

    let mut mdia_body = Vec::new();
    mdia_body.extend_from_slice(&mdhd);
    mdia_body.extend_from_slice(&hdlr);
    mdia_body.extend_from_slice(&minf);
    let mdia = wrap_box(b"mdia", &mdia_body);

    let mut trak_body = Vec::new();
    trak_body.extend_from_slice(&tkhd);
    trak_body.extend_from_slice(&edts);
    trak_body.extend_from_slice(&tref);
    trak_body.extend_from_slice(&mdia);
    Some(wrap_box(b"trak", &trak_body))
}

/// 在顶层 box 链中找指定 box，返回 `(起点, 头长度 8 或 16, 总长度)`。
fn find_top_box(video: &[u8], want: &[u8; 4]) -> Option<(usize, usize, usize)> {
    let mut at = 0usize;
    while at + 8 <= video.len() {
        let raw = read_u32(video, at);
        if !video[at + 4..at + 8]
            .iter()
            .all(|b| (0x20..=0x7E).contains(b))
        {
            break;
        }
        let (hdr, size) = if raw == 1 {
            if at + 16 > video.len() {
                break;
            }
            let big = usize::try_from(read_u64(video, at + 8)).ok()?;
            (16, big)
        } else if raw == 0 {
            (8, video.len() - at)
        } else {
            (8, raw as usize)
        };
        if size < hdr || at.checked_add(size).map_or(true, |end| end > video.len()) {
            break;
        }
        if &video[at + 4..at + 8] == want {
            return Some((at, hdr, size));
        }
        at += size;
    }
    None
}

fn parse_mvhd_timing(mvhd: &[u8]) -> Option<(u32, u64)> {
    if mvhd.len() < 32 {
        return None;
    }
    let version = mvhd[8];
    if version == 0 {
        let ts = read_u32(mvhd, 20);
        let dur = read_u32(mvhd, 24) as u64;
        (ts > 0).then_some((ts, dur))
    } else if version == 1 && mvhd.len() >= 44 {
        let ts = read_u32(mvhd, 28);
        let dur = read_u64(mvhd, 32);
        (ts > 0).then_some((ts, dur))
    } else {
        None
    }
}

fn rescale_ticks(val: u64, from_ts: u32, to_ts: u32) -> u64 {
    if val == 0 || from_ts == 0 {
        return 0;
    }
    if from_ts == to_ts {
        return val;
    }
    let scaled = ((val as u128) * (to_ts as u128) + (from_ts as u128 / 2)) / (from_ts as u128);
    (scaled as u64).max(1)
}

fn rewrite_mvhd_timing(mvhd: &mut [u8], new_ts: u32, new_dur: u64) -> bool {
    let Some(&version) = mvhd.get(8) else {
        return false;
    };
    if version == 0 && mvhd.len() >= 28 {
        mvhd[20..24].copy_from_slice(&new_ts.to_be_bytes());
        mvhd[24..28].copy_from_slice(&(new_dur.min(u32::MAX as u64) as u32).to_be_bytes());
        true
    } else if version == 1 && mvhd.len() >= 40 {
        mvhd[28..32].copy_from_slice(&new_ts.to_be_bytes());
        mvhd[32..40].copy_from_slice(&new_dur.to_be_bytes());
        true
    } else {
        false
    }
}

fn rewrite_mvhd_next_track_id(mvhd: &mut [u8], id: u32) -> bool {
    let Some(&version) = mvhd.get(8) else {
        return false;
    };
    let cell = 8 + if version == 0 { 96 } else { 108 };
    if cell + 4 > mvhd.len() {
        return false;
    }
    mvhd[cell..cell + 4].copy_from_slice(&id.to_be_bytes());
    true
}

fn track_handler(trak: &[u8]) -> Option<&[u8]> {
    let (mdia_at, mdia_sz) = child(trak, 8, b"mdia")?;
    let mdia = &trak[mdia_at..mdia_at + mdia_sz];
    let (hdlr_at, hdlr_sz) = child(mdia, 8, b"hdlr")?;
    if hdlr_sz < 20 {
        return None;
    }
    Some(&mdia[hdlr_at + 16..hdlr_at + 20])
}

/// 归一化一条原始 `trak`：
/// 1. 改写 `tkhd.track_ID` 为 `new_id`、`tkhd.flags = 0x0F`、按新 movie timescale 重算 `tkhd.duration`；
/// 2. 重算已有 `edts/elst` 的 `segment_duration`；若 `is_video` 且缺 `edts`，补 `(dur=tkhd_dur, mt=0, rate=1.0)`；
/// 3. 归一化 `mdia/mdhd` 语言码（`0x0000 -> 0x55C4 und`）；
/// 4. 在 `mdia/minf/stbl` 中：把多样本大块 `stsc + co64/stco` 展开为 1-sample/chunk `stsc + stco`；
/// 5. 在视频 `stsd` 中：补 `pasp(1:1)`、清 `compressorname` 尾部空格、修 `hvcC` byte 21 `0x03 -> 0x0f`。
fn normalize_track(
    trak: &[u8],
    new_id: u32,
    delta: i64,
    is_video: bool,
    orig_mvhd_ts: u32,
    new_mvhd_ts: u32,
    new_mvhd_dur: u64,
) -> Option<Vec<u8>> {
    let has_edts = child(trak, 8, b"edts").is_some();
    let mut body = Vec::with_capacity(trak.len() + 64);
    let mut at = 8usize;
    while at + 8 <= trak.len() {
        let size = read_u32(trak, at) as usize;
        if size < 8 || at + size > trak.len() {
            return None;
        }
        let kind = &trak[at + 4..at + 8];
        let slice = &trak[at..at + size];
        match kind {
            b"tkhd" => {
                let mut tkhd = slice.to_vec();
                let ver = *tkhd.get(8)?;
                // flags = 0x00000F (enabled | in_movie | in_preview | in_poster)，对齐 Apple
                if tkhd.len() >= 12 {
                    tkhd[9] = 0;
                    tkhd[10] = 0;
                    tkhd[11] = 0x0F;
                }
                let id_pos = 8 + if ver == 0 { 12 } else { 20 };
                if id_pos + 4 > tkhd.len() {
                    return None;
                }
                tkhd[id_pos..id_pos + 4].copy_from_slice(&new_id.to_be_bytes());
                let new_tkhd_dur = if ver == 0 && tkhd.len() >= 32 {
                    let orig = read_u32(&tkhd, 28) as u64;
                    let scaled = rescale_ticks(orig, orig_mvhd_ts, new_mvhd_ts);
                    tkhd[28..32]
                        .copy_from_slice(&(scaled.min(u32::MAX as u64) as u32).to_be_bytes());
                    scaled
                } else if ver == 1 && tkhd.len() >= 44 {
                    let orig = read_u64(&tkhd, 36);
                    let scaled = rescale_ticks(orig, orig_mvhd_ts, new_mvhd_ts);
                    tkhd[36..44].copy_from_slice(&scaled.to_be_bytes());
                    scaled
                } else {
                    new_mvhd_dur
                };
                body.extend_from_slice(&tkhd);
                if is_video && !has_edts {
                    let dur = if new_tkhd_dur > 0 {
                        new_tkhd_dur
                    } else {
                        new_mvhd_dur
                    };
                    let mut elst_body = Vec::with_capacity(20);
                    elst_body.extend_from_slice(&[0u8; 4]);
                    elst_body.extend_from_slice(&1u32.to_be_bytes());
                    elst_body.extend_from_slice(&(dur.min(u32::MAX as u64) as u32).to_be_bytes());
                    elst_body.extend_from_slice(&0i32.to_be_bytes());
                    elst_body.extend_from_slice(&0x0001_0000u32.to_be_bytes());
                    body.extend_from_slice(&wrap_box(b"edts", &wrap_box(b"elst", &elst_body)));
                }
            }
            b"edts" => {
                // 对齐 Apple/可播样本：若 soun 的 elst 首条为负偏移空编辑（MediaMuxer 常见 30ms 空隙），
                // 归一化为单条 [dur, 0]；其余正常按新 movie timescale 重算。
                body.extend_from_slice(&normalize_edts(
                    slice,
                    orig_mvhd_ts,
                    new_mvhd_ts,
                    !is_video,
                )?);
            }
            b"mdia" => {
                let new_mdia = normalize_mdia(slice, delta, is_video)?;
                body.extend_from_slice(&new_mdia);
            }
            _ => body.extend_from_slice(slice),
        }
        at += size;
    }
    if at != trak.len() {
        return None;
    }
    Some(wrap_box(b"trak", &body))
}

fn normalize_edts(
    edts: &[u8],
    orig_ts: u32,
    new_ts: u32,
    flatten_leading_empty: bool,
) -> Option<Vec<u8>> {
    let mut body = Vec::with_capacity(edts.len());
    let mut at = 8usize;
    while at + 8 <= edts.len() {
        let size = read_u32(edts, at) as usize;
        if size < 8 || at + size > edts.len() {
            return None;
        }
        let slice = &edts[at..at + size];
        if &edts[at + 4..at + 8] == b"elst" && size >= 16 {
            let ver = slice[8];
            let count = read_u32(slice, 12) as usize;
            if flatten_leading_empty
                && ver == 0
                && count == 2
                && size >= 16 + 24
                && (read_u32(slice, 20) as i32) < 0
            {
                let d0 = read_u32(slice, 16) as u64;
                let d1 = read_u32(slice, 28) as u64;
                let total = rescale_ticks(d0 + d1, orig_ts, new_ts).min(u32::MAX as u64) as u32;
                let mt1 = read_u32(slice, 32);
                let rate1 = read_u32(slice, 36);
                let mut elst_body = Vec::with_capacity(20);
                elst_body.extend_from_slice(&[0u8; 4]);
                elst_body.extend_from_slice(&1u32.to_be_bytes());
                elst_body.extend_from_slice(&total.to_be_bytes());
                elst_body.extend_from_slice(&mt1.to_be_bytes());
                elst_body.extend_from_slice(&rate1.to_be_bytes());
                body.extend_from_slice(&wrap_box(b"elst", &elst_body));
            } else if orig_ts != new_ts {
                let mut out = slice.to_vec();
                if ver == 0 && 16 + count * 12 <= out.len() {
                    for i in 0..count {
                        let pos = 16 + i * 12;
                        let orig = read_u32(&out, pos) as u64;
                        let scaled =
                            rescale_ticks(orig, orig_ts, new_ts).min(u32::MAX as u64) as u32;
                        out[pos..pos + 4].copy_from_slice(&scaled.to_be_bytes());
                    }
                } else if ver == 1 && 16 + count * 20 <= out.len() {
                    for i in 0..count {
                        let pos = 16 + i * 20;
                        let orig = read_u64(&out, pos);
                        let scaled = rescale_ticks(orig, orig_ts, new_ts);
                        out[pos..pos + 8].copy_from_slice(&scaled.to_be_bytes());
                    }
                }
                body.extend_from_slice(&out);
            } else {
                body.extend_from_slice(slice);
            }
        } else {
            body.extend_from_slice(slice);
        }
        at += size;
    }
    (at == edts.len()).then(|| wrap_box(b"edts", &body))
}

fn normalize_mdia(mdia: &[u8], delta: i64, is_video: bool) -> Option<Vec<u8>> {
    // 预读 mdhd timescale/duration 供视频 btrt 码率与 stts 平滑计算
    let (mdhd_ts, mdhd_dur) = child(mdia, 8, b"mdhd")
        .and_then(|(a, s)| parse_mvhd_timing(&mdia[a..a + s]))
        .unwrap_or((90_000, 0));

    // 先处理 minf，获取平滑后的精确 stts 总时长（保证 mdhd.duration === sum(stts)，绝不差 1 tick！）
    let mut new_minf_and_dur: Option<(Vec<u8>, Option<u64>)> = None;
    if let Some((a, s)) = child(mdia, 8, b"minf") {
        new_minf_and_dur = Some(normalize_minf(
            &mdia[a..a + s],
            delta,
            is_video,
            mdhd_ts,
            mdhd_dur,
        )?);
    }
    let exact_stts_dur = new_minf_and_dur.as_ref().and_then(|(_, d)| *d);

    let mut body = Vec::with_capacity(mdia.len() + 64);
    let mut at = 8usize;
    while at + 8 <= mdia.len() {
        let size = read_u32(mdia, at) as usize;
        if size < 8 || at + size > mdia.len() {
            return None;
        }
        let kind = &mdia[at + 4..at + 8];
        let slice = &mdia[at..at + size];
        match kind {
            b"mdhd" => {
                let mut out = slice.to_vec();
                let ver = *out.get(8)?;
                if let Some(exact_dur) = exact_stts_dur {
                    if ver == 0 && out.len() >= 28 {
                        out[24..28].copy_from_slice(
                            &(exact_dur.min(u32::MAX as u64) as u32).to_be_bytes(),
                        );
                    } else if ver == 1 && out.len() >= 40 {
                        out[32..40].copy_from_slice(&exact_dur.to_be_bytes());
                    }
                }
                let lang_pos = 8 + if ver == 0 { 20 } else { 32 };
                if lang_pos + 2 <= out.len() && out[lang_pos] == 0 && out[lang_pos + 1] == 0 {
                    // 0x55C4 = ISO-639-2 "und"
                    out[lang_pos..lang_pos + 2].copy_from_slice(&0x55C4u16.to_be_bytes());
                }
                body.extend_from_slice(&out);
            }
            b"hdlr" => {
                // Android MediaMuxer 写 "VideoHandle\0"，对齐标准 "VideoHandler\0"
                if is_video && slice.ends_with(b"VideoHandle\0") && slice.len() >= 32 {
                    let mut hbody = slice[8..slice.len() - 1].to_vec();
                    hbody.extend_from_slice(b"r\0");
                    body.extend_from_slice(&wrap_box(b"hdlr", &hbody));
                } else {
                    body.extend_from_slice(slice);
                }
            }
            b"minf" => {
                if let Some((ref m, _)) = new_minf_and_dur {
                    body.extend_from_slice(m);
                } else {
                    body.extend_from_slice(slice);
                }
            }
            _ => body.extend_from_slice(slice),
        }
        at += size;
    }
    (at == mdia.len()).then(|| wrap_box(b"mdia", &body))
}

fn normalize_minf(
    minf: &[u8],
    delta: i64,
    is_video: bool,
    mdhd_ts: u32,
    mdhd_dur: u64,
) -> Option<(Vec<u8>, Option<u64>)> {
    let mut body = Vec::with_capacity(minf.len() + 64);
    let mut exact_dur: Option<u64> = None;
    let mut at = 8usize;
    while at + 8 <= minf.len() {
        let size = read_u32(minf, at) as usize;
        if size < 8 || at + size > minf.len() {
            return None;
        }
        let slice = &minf[at..at + size];
        if &minf[at + 4..at + 8] == b"stbl" {
            let (stbl_box, stts_dur) = normalize_stbl(slice, delta, is_video, mdhd_ts, mdhd_dur)?;
            body.extend_from_slice(&stbl_box);
            exact_dur = stts_dur;
        } else {
            body.extend_from_slice(slice);
        }
        at += size;
    }
    (at == minf.len()).then(|| (wrap_box(b"minf", &body), exact_dur))
}

/// 尝试将多样本大块（如 Android MediaMuxer 的 3 个 ~1.4 MB 巨块）展开为标准 1-sample/chunk：
/// 返回 `Some((stsc_box, chunk_offset_box))`，不移动任何 `mdat` 字节。
fn try_expand_chunks_to_single_sample(
    stsc: &[u8],
    stsz: &[u8],
    co: &[u8],
    is_co64: bool,
    delta: i64,
) -> Option<(Vec<u8>, Vec<u8>)> {
    if stsc.len() < 16 || stsz.len() < 20 || co.len() < 16 {
        return None;
    }
    let stsc_cnt = read_u32(stsc, 12) as usize;
    if stsc_cnt == 0 || 16 + stsc_cnt * 12 > stsc.len() {
        return None;
    }
    let mut stsc_entries = Vec::with_capacity(stsc_cnt);
    for i in 0..stsc_cnt {
        let p = 16 + i * 12;
        let first_chunk = read_u32(stsc, p);
        let spc = read_u32(stsc, p + 4);
        let sdi = read_u32(stsc, p + 8);
        if first_chunk == 0 || spc == 0 || sdi != 1 {
            return None;
        }
        stsc_entries.push((first_chunk, spc));
    }
    // 已经是 1-sample/chunk 就不展开
    if stsc_entries.len() == 1 && stsc_entries[0] == (1, 1) {
        return None;
    }

    let def_sz = read_u32(stsz, 12);
    let sample_cnt = read_u32(stsz, 16) as usize;
    if sample_cnt == 0 {
        return None;
    }
    if def_sz == 0 && 20 + sample_cnt * 4 > stsz.len() {
        return None;
    }

    let chunk_cnt = read_u32(co, 12) as usize;
    let elem_sz = if is_co64 { 8 } else { 4 };
    if chunk_cnt == 0 || 16 + chunk_cnt * elem_sz > co.len() {
        return None;
    }

    let mut sample_offsets = Vec::with_capacity(sample_cnt);
    let mut fits_u32 = true;
    let mut si = 0usize;
    for ci in 0..chunk_cnt {
        let chunk_num = (ci + 1) as u32;
        let mut spc = 1u32;
        for &(fc, n) in &stsc_entries {
            if chunk_num >= fc {
                spc = n;
            }
        }
        let raw_off = if is_co64 {
            read_u64(co, 16 + ci * 8) as i128
        } else {
            read_u32(co, 16 + ci * 4) as i128
        };
        let mut cur = raw_off + (delta as i128);
        if cur < 0 {
            return None;
        }
        for _ in 0..spc {
            if si >= sample_cnt {
                break;
            }
            if cur > u64::MAX as i128 {
                return None;
            }
            if cur > u32::MAX as i128 {
                fits_u32 = false;
            }
            sample_offsets.push(cur as u64);
            let ssz = if def_sz != 0 {
                def_sz
            } else {
                read_u32(stsz, 20 + si * 4)
            };
            cur += ssz as i128;
            si += 1;
        }
    }
    if sample_offsets.len() != sample_cnt {
        return None;
    }

    let mut new_stsc_body = Vec::with_capacity(20);
    new_stsc_body.extend_from_slice(&[0u8; 4]);
    new_stsc_body.extend_from_slice(&1u32.to_be_bytes());
    new_stsc_body.extend_from_slice(&1u32.to_be_bytes());
    new_stsc_body.extend_from_slice(&1u32.to_be_bytes());
    new_stsc_body.extend_from_slice(&1u32.to_be_bytes());
    let new_stsc = wrap_box(b"stsc", &new_stsc_body);

    let new_co = if fits_u32 {
        let mut b = Vec::with_capacity(8 + sample_cnt * 4);
        b.extend_from_slice(&[0u8; 4]);
        b.extend_from_slice(&(sample_cnt as u32).to_be_bytes());
        for off in sample_offsets {
            b.extend_from_slice(&(off as u32).to_be_bytes());
        }
        wrap_box(b"stco", &b)
    } else {
        let mut b = Vec::with_capacity(8 + sample_cnt * 8);
        b.extend_from_slice(&[0u8; 4]);
        b.extend_from_slice(&(sample_cnt as u32).to_be_bytes());
        for off in sample_offsets {
            b.extend_from_slice(&off.to_be_bytes());
        }
        wrap_box(b"co64", &b)
    };
    Some((new_stsc, new_co))
}

fn normalize_video_stsd(slice: &[u8], avg_bitrate: u32) -> Vec<u8> {
    if slice.len() < 16 {
        return slice.to_vec();
    }
    let entry_count = read_u32(slice, 12);
    if entry_count != 1 || slice.len() < 16 + 86 {
        return slice.to_vec();
    }
    let entry_sz = read_u32(slice, 16) as usize;
    let entry_kind = &slice[20..24];
    if (entry_kind != b"hvc1" && entry_kind != b"avc1")
        || entry_sz < 86
        || 16 + entry_sz > slice.len()
    {
        return slice.to_vec();
    }
    let mut entry = slice[16..16 + entry_sz].to_vec();
    // 1. 清掉 Android MediaMuxer 在 compressorname(50..82) 留下的 0x20 空格填充
    if entry[50] == 0 {
        for b in &mut entry[51..82] {
            *b = 0;
        }
    }
    // 2. 一加相机 MediaMuxer 写出的 hvcC byte 21 为 0x03（numTemporalLayers=0）且 Main10 Level 5.0
    //    写成 tier=0 (0x02)，归一化为 0x0f 与 High tier (0x22) 与可播样本一致。
    if let Some(pos) = entry[86..].windows(4).position(|w| w == b"hvcC") {
        let hvcc = 86 + pos + 4;
        if hvcc + 22 < entry.len() {
            if entry[hvcc + 21] == 0x03 {
                entry[hvcc + 21] = 0x0f;
            }
            if entry[hvcc + 1] == 0x02 && entry[hvcc + 12] == 150 {
                entry[hvcc + 1] = 0x22;
                // 同步更新 hvcC 内部 VPS (nt=32) 与 SPS (nt=33) 的 general_tier_flag 保持一致
                let num_arrays = entry[hvcc + 22] as usize;
                let mut p = hvcc + 23;
                for _ in 0..num_arrays {
                    if p + 3 > entry.len() {
                        break;
                    }
                    let nt = entry[p] & 0x3F;
                    let cnt = u16::from_be_bytes([entry[p + 1], entry[p + 2]]) as usize;
                    p += 3;
                    for _ in 0..cnt {
                        if p + 2 > entry.len() {
                            break;
                        }
                        let nl = u16::from_be_bytes([entry[p], entry[p + 1]]) as usize;
                        p += 2;
                        if p + nl > entry.len() {
                            break;
                        }
                        // VPS: offset 6; SPS: offset 3
                        if nt == 32 && nl > 6 && entry[p + 6] == 0x02 {
                            entry[p + 6] = 0x22;
                        } else if nt == 33 && nl > 3 && entry[p + 3] == 0x02 {
                            entry[p + 3] = 0x22;
                        }
                        p += nl;
                    }
                }
            }
        }
    }
    // 3. 若缺少 pasp(1:1)，补齐标准 16 字节 pasp box
    if child(&entry, 86, b"pasp").is_none() {
        const PASP_1_1: [u8; 16] = [0, 0, 0, 16, b'p', b'a', b's', b'p', 0, 0, 0, 1, 0, 0, 0, 1];
        entry.extend_from_slice(&PASP_1_1);
    }
    // 4. 若缺少 btrt(20)，补齐标准码率 box（与可播样本一致）
    if child(&entry, 86, b"btrt").is_none() {
        let br = avg_bitrate.max(1_000_000);
        let max_br = br.saturating_add(br / 10);
        let mut btrt_body = [0u8; 12];
        btrt_body[4..8].copy_from_slice(&max_br.to_be_bytes());
        btrt_body[8..12].copy_from_slice(&br.to_be_bytes());
        entry.extend_from_slice(&wrap_box(b"btrt", &btrt_body));
    }
    let new_entry_sz = entry.len() as u32;
    entry[0..4].copy_from_slice(&new_entry_sz.to_be_bytes());

    let mut stsd_body = Vec::with_capacity(8 + entry.len());
    stsd_body.extend_from_slice(&slice[8..16]);
    stsd_body.extend_from_slice(&entry);
    wrap_box(b"stsd", &stsd_body)
}

/// 将 ISO-MP4 音频 `stsd/mp4a`（version=0 + 裸 `esds`）升级为标准 Apple QuickTime
/// Sound Sample Description v1（`version=1`, `compression_id=-2`, 16B v1 扩展 + `wave(frma/mp4a/esds/0)`），
/// 解决挑剔 iOS 机型在 `ftyp=qt  ` 容器下拒绝裸 ISO `mp4a` 导致实况长按播放透明的问题。
fn normalize_sound_stsd(slice: &[u8]) -> Vec<u8> {
    if slice.len() < 16 {
        return slice.to_vec();
    }
    let entry_count = read_u32(slice, 12);
    if entry_count != 1 || slice.len() < 16 + 36 {
        return slice.to_vec();
    }
    let entry_sz = read_u32(slice, 16) as usize;
    let entry_kind = &slice[20..24];
    if entry_kind != b"mp4a" || entry_sz < 36 || 16 + entry_sz > slice.len() {
        return slice.to_vec();
    }
    let entry = &slice[16..16 + entry_sz];
    let version = u16::from_be_bytes([entry[16], entry[17]]);
    if version != 0 || child(entry, 36, b"wave").is_some() {
        return slice.to_vec();
    }
    let Some((esds_at, esds_sz)) = child(entry, 36, b"esds") else {
        return slice.to_vec();
    };
    let esds = &entry[esds_at..esds_at + esds_sz];

    let mut wave_body = Vec::with_capacity(12 + 12 + esds.len() + 8);
    wave_body.extend_from_slice(&[0, 0, 0, 12, b'f', b'r', b'm', b'a', b'm', b'p', b'4', b'a']);
    wave_body.extend_from_slice(&[0, 0, 0, 12, b'm', b'p', b'4', b'a', 0, 0, 0, 0]);
    wave_body.extend_from_slice(esds);
    wave_body.extend_from_slice(&[0, 0, 0, 8, 0, 0, 0, 0]);
    let wave = wrap_box(b"wave", &wave_body);

    let mut new_entry_body = Vec::with_capacity(44 + wave.len());
    new_entry_body.extend_from_slice(&entry[8..16]); // reserved(6) + data_ref_index(2)
    new_entry_body.extend_from_slice(&1u16.to_be_bytes()); // version = 1
    new_entry_body.extend_from_slice(&0u16.to_be_bytes()); // revision = 0
    new_entry_body.extend_from_slice(&0u32.to_be_bytes()); // vendor = 0
    new_entry_body.extend_from_slice(&entry[24..28]); // channels(2) + sample_size(2)
    new_entry_body.extend_from_slice(&(-2i16).to_be_bytes()); // compression_id = -2 (VBR)
    new_entry_body.extend_from_slice(&0u16.to_be_bytes()); // packet_size = 0
    new_entry_body.extend_from_slice(&entry[32..36]); // sample_rate (16.16 fixed)
                                                      // Sound Sample Description Version 1 extension (16 bytes)
    new_entry_body.extend_from_slice(&1024u32.to_be_bytes()); // samples_per_packet
    new_entry_body.extend_from_slice(&0u32.to_be_bytes()); // bytes_per_packet
    new_entry_body.extend_from_slice(&0u32.to_be_bytes()); // bytes_per_frame
    new_entry_body.extend_from_slice(&2u32.to_be_bytes()); // bytes_per_sample
    new_entry_body.extend_from_slice(&wave);

    let new_entry = wrap_box(b"mp4a", &new_entry_body);
    let mut stsd_body = Vec::with_capacity(8 + new_entry.len());
    stsd_body.extend_from_slice(&slice[8..16]);
    stsd_body.extend_from_slice(&new_entry);
    wrap_box(b"stsd", &stsd_body)
}

fn sum_stsz_bytes(stsz: &[u8]) -> (u32, u64) {
    if stsz.len() < 20 {
        return (0, 0);
    }
    let def_sz = read_u32(stsz, 12);
    let cnt = read_u32(stsz, 16);
    if def_sz != 0 {
        return (cnt, (cnt as u64) * (def_sz as u64));
    }
    let mut sum = 0u64;
    for i in 0..cnt as usize {
        let p = 20 + i * 4;
        if p + 4 > stsz.len() {
            break;
        }
        sum += read_u32(stsz, p) as u64;
    }
    (cnt, sum)
}

/// 将变帧率/跳帧的 `stts`（如 MediaMuxer 写出的 13 条含 80ms 跳帧项）平滑为恒定平均帧间隔，
/// 并返回 `(新 stts box, 精确总时长)`，由调用方同步更新 `mdhd.duration`，保证 `sum(stts) === mdhd.duration`。
fn smooth_video_stts(stts: &[u8]) -> Option<(Vec<u8>, u64)> {
    if stts.len() < 16 {
        return None;
    }
    let cnt = read_u32(stts, 12) as usize;
    if cnt <= 1 || 16 + cnt * 8 > stts.len() {
        return None;
    }
    let mut total_samples = 0u64;
    let mut total_dur = 0u64;
    let mut min_d = u32::MAX;
    let mut max_d = 0u32;
    for i in 0..cnt {
        let sc = read_u32(stts, 16 + i * 8);
        let sd = read_u32(stts, 20 + i * 8);
        total_samples += sc as u64;
        total_dur += (sc as u64) * (sd as u64);
        if sd > 0 {
            min_d = min_d.min(sd);
            max_d = max_d.max(sd);
        }
    }
    if total_samples == 0 || total_dur == 0 || min_d == u32::MAX {
        return None;
    }
    // 只有明显存在跳帧/剧烈 VFR 抖动（max_d > min_d * 1.2）时才平滑
    if (max_d as u64) * 10 <= (min_d as u64) * 12 {
        return None;
    }
    let avg_delta = ((total_dur + total_samples / 2) / total_samples).max(1) as u32;
    let exact_total = total_samples * (avg_delta as u64);
    let mut body = Vec::with_capacity(16);
    body.extend_from_slice(&[0u8; 4]);
    body.extend_from_slice(&1u32.to_be_bytes());
    body.extend_from_slice(&(total_samples.min(u32::MAX as u64) as u32).to_be_bytes());
    body.extend_from_slice(&avg_delta.to_be_bytes());
    Some((wrap_box(b"stts", &body), exact_total))
}

fn normalize_stbl(
    stbl: &[u8],
    delta: i64,
    is_video: bool,
    mdhd_ts: u32,
    mdhd_dur: u64,
) -> Option<(Vec<u8>, Option<u64>)> {
    // 预扫描 stsc / stsz / stco|co64，判断是否需要展开为 1-sample/chunk，并估算视频码率供 btrt 使用
    let stsc_slice = child(stbl, 8, b"stsc").map(|(a, s)| &stbl[a..a + s]);
    let stsz_slice = child(stbl, 8, b"stsz").map(|(a, s)| &stbl[a..a + s]);
    let avg_bitrate = if is_video && mdhd_ts > 0 && mdhd_dur > 0 {
        let (_, total_bytes) = stsz_slice.map(sum_stsz_bytes).unwrap_or((0, 0));
        ((total_bytes as u128) * 8 * (mdhd_ts as u128) / (mdhd_dur as u128)).min(u32::MAX as u128)
            as u32
    } else {
        0
    };
    let (co_slice, is_co64) = if let Some((a, s)) = child(stbl, 8, b"co64") {
        (Some(&stbl[a..a + s]), true)
    } else if let Some((a, s)) = child(stbl, 8, b"stco") {
        (Some(&stbl[a..a + s]), false)
    } else {
        (None, false)
    };
    let expanded = match (stsc_slice, stsz_slice, co_slice) {
        (Some(sc), Some(sz), Some(co)) => {
            try_expand_chunks_to_single_sample(sc, sz, co, is_co64, delta)
        }
        _ => None,
    };

    let mut body = Vec::with_capacity(stbl.len() + 256);
    let mut at = 8usize;
    let mut found_chunk_table = false;
    let mut exact_stts_dur: Option<u64> = None;
    while at + 8 <= stbl.len() {
        let size = read_u32(stbl, at) as usize;
        if size < 8 || at + size > stbl.len() {
            return None;
        }
        let kind = &stbl[at + 4..at + 8];
        let slice = &stbl[at..at + size];
        match kind {
            b"stts" => {
                if is_video {
                    if let Some((smoothed, exact_total)) = smooth_video_stts(slice) {
                        body.extend_from_slice(&smoothed);
                        exact_stts_dur = Some(exact_total);
                    } else {
                        body.extend_from_slice(slice);
                    }
                } else {
                    body.extend_from_slice(slice);
                }
            }
            b"stsc" => {
                if let Some((ref new_stsc, _)) = expanded {
                    body.extend_from_slice(new_stsc);
                } else {
                    body.extend_from_slice(slice);
                }
            }
            b"stco" => {
                if let Some((_, ref new_co)) = expanded {
                    body.extend_from_slice(new_co);
                } else {
                    if size < 16 {
                        return None;
                    }
                    let count = read_u32(slice, 12) as usize;
                    if 16 + count * 4 > size {
                        return None;
                    }
                    let mut out = slice.to_vec();
                    for i in 0..count {
                        let pos = 16 + i * 4;
                        let shifted = (read_u32(&out, pos) as i64) + delta;
                        if shifted < 0 || shifted > u32::MAX as i64 {
                            return None;
                        }
                        out[pos..pos + 4].copy_from_slice(&(shifted as u32).to_be_bytes());
                    }
                    body.extend_from_slice(&out);
                }
                found_chunk_table = true;
            }
            b"co64" => {
                if let Some((_, ref new_co)) = expanded {
                    body.extend_from_slice(new_co);
                } else {
                    if size < 16 {
                        return None;
                    }
                    let count = read_u32(slice, 12) as usize;
                    if 16 + count * 8 > size {
                        return None;
                    }
                    let mut shifted_vals = Vec::with_capacity(count);
                    let mut fits_u32 = true;
                    for i in 0..count {
                        let pos = 16 + i * 8;
                        let shifted = (read_u64(slice, pos) as i128) + (delta as i128);
                        if shifted < 0 || shifted > u64::MAX as i128 {
                            return None;
                        }
                        if shifted > u32::MAX as i128 {
                            fits_u32 = false;
                        }
                        shifted_vals.push(shifted as u64);
                    }
                    if fits_u32 {
                        let mut stco_body = Vec::with_capacity(8 + count * 4);
                        stco_body.extend_from_slice(&[0u8; 4]);
                        stco_body.extend_from_slice(&(count as u32).to_be_bytes());
                        for v in shifted_vals {
                            stco_body.extend_from_slice(&(v as u32).to_be_bytes());
                        }
                        body.extend_from_slice(&wrap_box(b"stco", &stco_body));
                    } else {
                        let mut co64_body = Vec::with_capacity(8 + count * 8);
                        co64_body.extend_from_slice(&[0u8; 4]);
                        co64_body.extend_from_slice(&(count as u32).to_be_bytes());
                        for v in shifted_vals {
                            co64_body.extend_from_slice(&v.to_be_bytes());
                        }
                        body.extend_from_slice(&wrap_box(b"co64", &co64_body));
                    }
                }
                found_chunk_table = true;
            }
            b"stsd" => {
                if is_video {
                    body.extend_from_slice(&normalize_video_stsd(slice, avg_bitrate));
                } else {
                    body.extend_from_slice(&normalize_sound_stsd(slice));
                }
            }
            _ => body.extend_from_slice(slice),
        }
        at += size;
    }
    (at == stbl.len() && found_chunk_table).then(|| (wrap_box(b"stbl", &body), exact_stts_dur))
}

fn child(bytes: &[u8], from: usize, kind: &[u8; 4]) -> Option<(usize, usize)> {
    let mut at = from;
    while at + 8 <= bytes.len() {
        let size = read_u32(bytes, at) as usize;
        if size < 8 || at + size > bytes.len() {
            return None;
        }
        if &bytes[at + 4..at + 8] == kind {
            return Some((at, size));
        }
        at += size;
    }
    None
}

/// 读取 `moov` 内视频轨 `stss`（关键帧表）的条目数；找不到 `stss` 时返回 `None`。
pub fn video_keyframe_count(video: &[u8]) -> Option<u32> {
    let (moov_at, moov_sz) = crate::livephoto::top_box(video, b"moov")?;
    let moov = &video[moov_at..moov_at + moov_sz];
    let mut at = 8usize;
    while at + 8 <= moov.len() {
        let size = read_u32(moov, at) as usize;
        if size < 8 || at + size > moov.len() {
            break;
        }
        let slice = &moov[at..at + size];
        if &moov[at + 4..at + 8] == b"trak" && track_handler(slice) == Some(b"vide") {
            let (mdia_at, mdia_sz) = child(slice, 8, b"mdia")?;
            let mdia = &slice[mdia_at..mdia_at + mdia_sz];
            let (minf_at, minf_sz) = child(mdia, 8, b"minf")?;
            let minf = &mdia[minf_at..minf_at + minf_sz];
            let (stbl_at, stbl_sz) = child(minf, 8, b"stbl")?;
            let stbl = &minf[stbl_at..stbl_at + stbl_sz];
            let (stss_at, stss_sz) = child(stbl, 8, b"stss")?;
            if stss_sz >= 16 {
                return Some(read_u32(stbl, stss_at + 12));
            }
            return None;
        }
        at += size;
    }
    None
}

/// 将 MOV 视频 `moov` 内的 HDR `colr nclx`（如 BT.2020 HLG `9/18/9` 或 PQ `9/16/9`）
/// 就地覆写为 SDR BT.709（`1/1/1`），零转码、零分配、文件字节数完全不变。
///
/// 仅在 `/Discover` 的 `ReceiverMediaCapabilities` 表明对端不支持 HDR 时调用，
/// 以解决老机型（如 A12）实况合成层拒收 HLG `colr` 导致长按播放透明的问题。
pub fn downgrade_hdr_colr_to_bt709(video: &mut [u8]) -> bool {
    let Some((moov_at, moov_sz)) = crate::livephoto::top_box(video, b"moov") else {
        return false;
    };
    let moov = &mut video[moov_at..moov_at + moov_sz];
    let mut patched = false;
    let mut i = 4usize;
    while i + 14 <= moov.len() {
        if &moov[i..i + 8] == b"colrnclx" {
            let box_sz = read_u32(moov, i - 4) as usize;
            if (18..=24).contains(&box_sz) && i - 4 + box_sz <= moov.len() {
                let primaries = u16::from_be_bytes([moov[i + 8], moov[i + 9]]);
                let transfer = u16::from_be_bytes([moov[i + 10], moov[i + 11]]);
                let matrix = u16::from_be_bytes([moov[i + 12], moov[i + 13]]);
                let is_hdr = primaries == 9 || transfer == 16 || transfer == 18 || matrix == 9;
                if is_hdr {
                    moov[i + 8..i + 14].copy_from_slice(&[0, 1, 0, 1, 0, 1]);
                    patched = true;
                }
            }
            i += 8;
        } else {
            i += 1;
        }
    }
    patched
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clean_meta_contains_only_content_identifier() {
        let uuid = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE";
        let meta = build_content_id_meta(uuid).expect("builds clean meta");
        assert!(meta
            .windows(38)
            .any(|w| w == b"com.apple.quicktime.content.identifier"));
        assert!(meta.windows(36).any(|w| w == uuid.as_bytes()));
        assert!(!meta.windows(8).any(|w| w == b"location"));
        assert!(!meta.windows(5).any(|w| w == b"Apple"));
    }

    #[test]
    fn downgrade_hdr_colr_rewrites_hlg_in_place_only_inside_moov() {
        // Minimal movie: ftyp + moov containing a 19-byte colr nclx (9/18/9, full_range=0)
        let mut mov = Vec::new();
        mov.extend_from_slice(&wrap_box(b"ftyp", b"qt  \0\0\0\0qt  "));
        let colr = wrap_box(b"colr", &[b'n', b'c', b'l', b'x', 0, 9, 0, 18, 0, 9, 0]);
        mov.extend_from_slice(&wrap_box(b"moov", &colr));
        let orig_len = mov.len();
        assert!(downgrade_hdr_colr_to_bt709(&mut mov));
        assert_eq!(mov.len(), orig_len);
        let pos = mov.windows(8).position(|w| w == b"colrnclx").unwrap();
        assert_eq!(&mov[pos + 8..pos + 14], &[0, 1, 0, 1, 0, 1]);
        // Running a second time is a no-op (already BT.709)
        assert!(!downgrade_hdr_colr_to_bt709(&mut mov));
    }

    #[test]
    fn a_wrong_sized_identifier_is_refused() {
        assert!(attach(b"not a movie", "too-short").is_none());
    }

    #[test]
    fn real_camera_sample_rebuilds_into_clean_single_mdat_qt() {
        let Ok(sample) = std::env::var("OPAIRDROP_LIVE_MOV") else {
            return;
        };
        let Ok(raw) = std::fs::read(&sample) else {
            return;
        };
        let video = if raw.starts_with(&[0xFF, 0xD8]) {
            let Some(pos) = raw.windows(4).position(|w| w == b"ftyp") else {
                return;
            };
            &raw[pos - 4..]
        } else {
            &raw[..]
        };
        if video.windows(4).any(|w| w == b"mebx") {
            return;
        }
        let uuid = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE";
        let out = attach_with_time(video, uuid, Some(1_086_126)).expect("rebuilt cleanly");
        assert_eq!(&out[4..12], b"ftypqt  ");
        assert_eq!(&out[24..28], b"wide");
        assert_eq!(&out[32..36], b"mdat");
        assert!(!out.windows(4).any(|w| w == b"comm"));
        assert_eq!(out.windows(4).filter(|w| *w == b"mebx").count(), 1);
        assert!(out
            .windows(36)
            .any(|w| w == b"com.apple.quicktime.still-image-time"));
        assert!(out.windows(36).any(|w| w == uuid.as_bytes()));
        assert!(out.windows(4).any(|w| w == b"pasp"));
        assert!(!out.windows(4).any(|w| w == b"co64"));
        if let Ok(dump) = std::env::var("OPAIRDROP_DUMP_OUT") {
            let _ = std::fs::write(dump, &out);
        }
    }
}
