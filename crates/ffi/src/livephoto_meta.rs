//! 实况视频里的三样 Apple 元数据：`content.identifier`、`still-image-time` 轨、keys 表。
//!
//! # 为什么要有这个模块
//!
//! 2026-11-30：我们造出去的实况照片，iPhone **能播放、勾选实况发回却报「无法读取媒体」**。
//! 把一台真 iPhone 的实况视频逐 box 解开，Apple 的结构是：
//!
//! ```text
//! ftyp · wide · mdat
//! moov
//!  ├ mvhd
//!  ├ trak  vide (avc1)
//!  ├ trak  soun (lpcm)
//!  ├ trak  meta (mebx)   ←┐
//!  ├ trak  meta (mebx)   ←┼─ 三条 mebx 定时元数据轨
//!  ├ trak  meta (mebx)   ←┘
//!  └ meta                ← 键名表（keys / ilst）
//! ```
//!
//! 我们原来只往 moov/meta 写了一个 `content.identifier`，**没有 mebx 轨**。播放只要配对
//! UUID 加一段能解码的视频就够，导出却需要 `still-image-time` 指出静帧在哪一帧——缺它，
//! 系统只能报「无法读取媒体」。
//!
//! # 模板从哪来
//!
//! `livephoto_meta.bin` 是从真机实况里抽出来的（脚本见 `.workbuddy/tmp/extract_meta.py`）：
//! 三条 `trak` 的完整 box、它们的样本数据、以及 `moov/meta`（hdlr + keys + ilst）。**不要
//! 从零拼 box**——Apple 的 mebx 轨有大量我们读不懂的字段，照抄才是对的。
//!
//! 资源格式（`LPM2`）：
//!
//! ```text
//! "LPM2"  u16 trak 数  u32 样本总长
//! 样本数据（三条轨首尾相接）
//! 每条轨：u32 trak 长  u32 stco 相对偏移  u16 区块数  u32[] 每个区块在样本数据里的起点
//!         trak box（stco 的偏移已清零，由代码填）
//! moov/meta box（hdlr + keys + ilst，`content.identifier` 的值是 36 字节占位）
//! ```

/// 模板资源。
const TEMPLATE: &[u8] = include_bytes!("livephoto_meta.bin");

/// 原始的模板字节，给 `livephoto` 取其中那段 `meta` 用。
pub(crate) fn template_bytes() -> &'static [u8] {
    TEMPLATE
}

/// `content.identifier` 在 ilst 里的值长度：形如
/// `672FB079-402D-4E1E-AECE-67D388C64CE8`。
const IDENTIFIER_LEN: usize = 36;

/// `data` box 里 type 字段为 1 表示 UTF-8 文本——`content.identifier` 就是这种。
const DATA_UTF8: u32 = 1;

struct Track<'a> {
    trak: &'a [u8],
    /// `stco` 的 `chunk_offset` 数组相对 `trak` 起点的位置。
    stco_at: usize,
    /// 每个区块在样本数据里的起点。
    starts: Vec<u32>,
}

/// 一份解出来的模板。
struct Template<'a> {
    samples: &'a [u8],
    tracks: Vec<Track<'a>>,
    meta: &'a [u8],
}

fn read_u16(bytes: &[u8], at: usize) -> u16 {
    u16::from_be_bytes([bytes[at], bytes[at + 1]])
}

fn read_u32(bytes: &[u8], at: usize) -> u32 {
    u32::from_be_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]])
}

/// 解析模板；格式不对返回 `None`（宁可退回旧行为，也不要写出坏文件）。
fn template(bytes: &[u8]) -> Option<Template<'_>> {
    if bytes.len() < 16 || &bytes[..4] != b"LPM2" {
        return None;
    }
    let count = read_u16(bytes, 4) as usize;
    let samples_len = read_u32(bytes, 6) as usize;
    let samples_end = 10 + samples_len;
    if samples_end > bytes.len() || count == 0 {
        return None;
    }
    let samples = &bytes[10..samples_end];

    let mut at = samples_end;
    let mut tracks = Vec::with_capacity(count);
    for _ in 0..count {
        if at + 14 > bytes.len() {
            return None;
        }
        let trak_len = read_u32(bytes, at) as usize;
        let stco_at = read_u32(bytes, at + 4) as usize;
        let chunks = read_u16(bytes, at + 8) as usize;
        let starts_at = at + 10;
        let trak_at = starts_at + chunks * 4;
        if trak_at + trak_len > bytes.len() || stco_at + 16 + chunks * 4 > trak_len {
            return None;
        }
        let starts = (0..chunks)
            .map(|index| read_u32(bytes, starts_at + index * 4))
            .collect();
        tracks.push(Track {
            trak: &bytes[trak_at..trak_at + trak_len],
            stco_at,
            starts,
        });
        at = trak_at + trak_len;
    }
    Some(Template {
        samples,
        tracks,
        meta: &bytes[at..],
    })
}

/// 给视频补上 Apple 的三条 mebx 轨与 `content.identifier`。
///
/// 返回新的视频字节；模板缺失或视频结构不认识时返回 `None`，调用方应当退回原样发送——
/// 少了元数据只是「iPhone 不能发回去」，写坏了却是整段视频打不开。
///
/// # 为什么不移动任何已有字节
///
/// Apple 的实况是 `ftyp, wide, mdat, moov`，相机的是 `ftyp, moov, free, mdat`。两种布局下
/// `moov` 都在不同位置，而 `moov` 里的 `stco/co64` 记录的是**绝对文件偏移**——只要把新
/// `moov` 插进去，后面所有 box 都要后移，已有轨道的偏移全部失效，重算就是几百行的坑。
///
/// 这里换成一套不移动的策略：
///
/// 1. 旧的 `moov` **原地**换成一个同样大小的 `free` 占位（长度不变，后面的字节位置不变）
/// 2. 三条 mebx 轨的样本装进一个**新的 `mdat`**，追加到文件末尾
/// 3. 新的 `moov`（原有轨道 + 三条 mebx 轨 + meta）也追加到末尾
///
/// 原有轨道的 `stco/co64` 指向的还是原来的 `mdat`，一个数都不用改；新轨道的 `stco` 指向
/// 末尾那个新 `mdat`。播放器只认 box 链，`free` 会被跳过。
pub fn attach(video: &[u8], uuid: &str) -> Option<Vec<u8>> {
    if uuid.len() != IDENTIFIER_LEN {
        return None;
    }
    let template = template(TEMPLATE)?;

    let (moov_at, moov_size) = crate::livephoto::top_box(video, b"moov")?;
    if moov_size < 8 {
        return None;
    }

    // iPhone 来源的视频已自带 mebx 轨，不应重复添加；调用者仅在安卓相机视频
    // 缺少 identifier 时使用本方法。这里仍检查，以免将来有其他调用方误用。
    let moov = &video[moov_at..moov_at + moov_size];
    if moov.windows(4).any(|window| window == b"mebx") {
        return None;
    }

    // 1. 新 moov 的子 box：原有轨道（去掉旧 meta）+ 三条 mebx 轨 + 新 meta。
    //
    //    顺序沿用 Apple 的：vide、soun、mebx × 3、meta。我们自己的 moov 里视频轨已经在最前
    //    （`with_identifier` 调过顺序）。
    let moov = &video[moov_at..moov_at + moov_size];
    let mut children = Vec::with_capacity(moov_size);
    let mut at = 8;
    while at + 8 <= moov.len() {
        let size = read_u32(moov, at) as usize;
        if size < 8 || at + size > moov.len() {
            return None;
        }
        if &moov[at + 4..at + 8] != b"meta" {
            children.extend_from_slice(&moov[at..at + size]);
        }
        at += size;
    }
    if at != moov.len() {
        return None;
    }

    // 2. 三条轨的样本装进新 mdat，紧跟在「旧文件的末尾」之后。
    //
    //    新 mdat 的头部先占位，等 moov 的长度定下来再回填？不需要——mdat 在最前，moov 在它
    //    后面，两者长度互不影响。
    let samples_at = video.len() + 8; // mdat 的 8 字节头之后
    let mut tracks = Vec::new();
    for track in &template.tracks {
        let mut trak = track.trak.to_vec();
        for (index, start) in track.starts.iter().enumerate() {
            let cell = track.stco_at + 16 + index * 4;
            let value = samples_at as u32 + *start;
            trak[cell..cell + 4].copy_from_slice(&value.to_be_bytes());
        }
        tracks.push(trak);
    }

    // 3. meta：把 `content.identifier` 的占位值换成本次的 UUID。
    let mut meta = template.meta.to_vec();
    let placeholder = identifier_value_at(&meta)?;
    meta[placeholder..placeholder + IDENTIFIER_LEN].copy_from_slice(uuid.as_bytes());

    for trak in &tracks {
        children.extend_from_slice(trak);
    }
    children.extend_from_slice(&meta);

    let fresh_len = 8 + children.len();
    let samples_len = template.samples.len();
    let mdat_len = 8 + samples_len;

    let mut out =
        Vec::with_capacity(video.len() + mdat_len + fresh_len + 8);
    // 旧 moov 原地变成等长的 free：后面的字节一个都不动，已有 stco 全部继续有效。
    out.extend_from_slice(&video[..moov_at]);
    out.extend_from_slice(&(moov_size as u32).to_be_bytes());
    out.extend_from_slice(b"free");
    out.resize(out.len() + moov_size - 8, 0);
    out.extend_from_slice(&video[moov_at + moov_size..]);

    // 新 mdat + 样本。
    out.extend_from_slice(&(mdat_len as u32).to_be_bytes());
    out.extend_from_slice(b"mdat");
    out.extend_from_slice(template.samples);

    // 新 moov。
    out.extend_from_slice(&(fresh_len as u32).to_be_bytes());
    out.extend_from_slice(b"moov");
    out.extend_from_slice(&children);
    Some(out)
}

/// `content.identifier` 在 ilst 里的值（UTF-8 文本）所在位置。
///
/// `ilst` 里每一项是 `[u32 长][u32 索引][data box]`，`data` 是
/// `[u32 长][u32 type][u32 locale][值]`。找 type 为 [`DATA_UTF8`] 且长度为
/// [`IDENTIFIER_LEN`] 的那一项——键名已由 `keys` 表保证。
fn identifier_value_at(meta: &[u8]) -> Option<usize> {
    // meta 的 body 从第 8 字节开始（4 字节版本 + 4 字节标志）；子 box 在这里之后。
    let mut at = 8;
    while at + 8 <= meta.len() {
        let size = read_u32(meta, at) as usize;
        if size < 8 || at + size > meta.len() {
            return None;
        }
        if &meta[at + 4..at + 8] == b"ilst" {
            // 每一项：`[u32 长][u32 index][data box]`，data 是
            // `[u32 长]["data"][u32 type][u32 locale][值]`。
            let mut item = at + 8;
            while item + 8 <= at + size {
                let item_size = read_u32(meta, item) as usize;
                if item_size < 8 || item + item_size > at + size {
                    return None;
                }
                let data = item + 8;
                // data box 自己也有 8 字节头：长 + "data"。
                if data + 16 <= item + item_size && &meta[data + 4..data + 8] == b"data" {
                    let kind = read_u32(meta, data + 8);
                    let data_size = read_u32(meta, data) as usize;
                    if kind == DATA_UTF8
                        && data_size == 16 + IDENTIFIER_LEN
                        && data + data_size == item + item_size
                    {
                        return Some(data + 16);
                    }
                }
                item += item_size;
            }
            return None;
        }
        at += size;
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 模板本身必须能解开，且三个字段都在。
    #[test]
    fn the_template_parses() {
        let template = template(TEMPLATE).expect("the embedded template is well formed");
        assert_eq!(template.tracks.len(), 3, "Apple 的实况有三条 mebx 轨");
        assert!(!template.samples.is_empty());
        assert!(
            identifier_value_at(template.meta).is_some(),
            "meta 里必须有 content.identifier 的值"
        );
    }

    /// 三条轨的 `stco` 偏移必须落在样本数据之内：越界就是照抄错了。
    #[test]
    fn every_chunk_offset_lands_inside_the_samples() {
        let template = template(TEMPLATE).expect("well formed");
        for track in &template.tracks {
            for start in &track.starts {
                assert!(
                    (*start as usize) < template.samples.len(),
                    "chunk offset {start} outside {} bytes of samples",
                    template.samples.len()
                );
            }
        }
    }

    /// UUID 长度不对就不动视频——写进去 35 或 37 字节会把 ilst 弄坏。
    #[test]
    fn a_wrong_sized_identifier_is_refused() {
        assert!(attach(b"not a movie", "too-short").is_none());
    }

    /// 真实样本往返：拿一台 iPhone 的实况视频，补上三条轨，再解析回来逐项核对。
    ///
    /// 读的是 `OPAIRDROP_LIVE_MOV` 指向的文件（真机样本不进仓库）；没设就跳过。
    /// 1. 三条 mebx 轨都在
    /// 2. `content.identifier` 换成了新的 UUID
    /// 3. 原视频的 mdat 一个字节都没动（偏移仍有效）
    #[test]
    fn a_real_movie_keeps_its_bytes_and_gains_three_tracks() {
        let Ok(path) = std::env::var("OPAIRDROP_LIVE_MOV") else {
            return;
        };
        let video = std::fs::read(&path).expect("read the sample");
        // 这条用例只对**相机视频**有意义：iPhone 来源的实况自带 mebx 轨，attach 会拒绝。
        assert!(
            !video.windows(4).any(|window| window == b"mebx"),
            "this sample already has mebx tracks; use a camera movie"
        );
        let uuid = "AAAAAAAA-BBBB-4CCC-8DDD-EEEEEEEEEEEE";
        let out = attach(&video, uuid).expect("the sample is a movie we understand");

        // 原有字节必须原样保留：老 mdat 的内容一段不差地还在。
        let (mdat_at, mdat_size) = crate::livephoto::top_box(&video, b"mdat").expect("has mdat");
        let (out_mdat_at, out_mdat_size) =
            crate::livephoto::top_box(&out, b"mdat").expect("still has the original mdat");
        assert_eq!(mdat_at, out_mdat_at, "old mdat must not move");
        assert_eq!(mdat_size, out_mdat_size, "old mdat must not change size");
        assert_eq!(
            &video[mdat_at..mdat_at + mdat_size],
            &out[out_mdat_at..out_mdat_at + out_mdat_size],
            "old mdat bytes must be identical"
        );

        // 三条轨与 meta 都要在新 moov 里。
        let (moov_at, moov_size) = crate::livephoto::top_box(&out, b"moov").expect("has moov");
        let moov = &out[moov_at..moov_at + moov_size];
        let tracks = moov
            .windows(4)
            .filter(|window| *window == b"mebx")
            .count();
        assert_eq!(tracks, 3, "three mebx tracks, found {tracks}");
        assert!(
            moov.windows(36).any(|window| window == uuid.as_bytes()),
            "the identifier value is the new UUID"
        );
    }
}
