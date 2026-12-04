//! 发送侧的实况照片：从一张 Motion Photo 里拆出图片与视频，并读出 Apple 的配对标识。
//!
//! # 为什么发送要拆
//!
//! 我们收到 iPhone 的实况时合成的是 **Android Motion Photo**（JPEG 尾部嵌视频，XMP 里
//! 带 `MotionPhoto=1`）。那是给 Android 相册看的格式，而 iPhone 认的是**两个文件**：
//! 一张图片 + 一个同名的 MOV，两者带**相同的 `ContentIdentifier`**（UUID）。所以把合成
//! 图原样发过去，iPhone 只会把它当成一张普通照片——视频就在里面，但它不会去找。
//!
//! 拆开之后还要把配对标识**补回图片一侧**：相机实况的 EXIF 里没有 Apple 的 MakerNote
//! （`ContentIdentifier` 写在 tag 0x0011），而 MOV 里 `com.apple.quicktime.content.identifier`
//! 得两边一致才配对。这一步是发送侧能成立的关键。
//!
//! 补 MakerNote 的方式是**整段换 EXIF 模板**（Apple 的 MakerNote 是一棵带偏移的私有
//! IFD 树，照着规范手写必错），而模板自带一套显示参数：它取自一张 iPhone 竖拍，
//! `Orientation=6`、4032×3024。本机相机正相反——像素已经摆正、标记留 1（3072×4096）。
//! 原样换上去等于给一张正立的图贴上「再顺时针转 90°」的标签，iPhone 照着转，封面就和
//! 本机相册差 90°。接收侧早就踩过这个坑（`MotionPhoto.make` 里"方向必须继承原图"），
//! 发送侧换 EXIF 时又丢了一次。所以换模板之后要把源图的**朝向与像素尺寸**写回去，
//! 见 [`with_makernote`]。
//!
//! # 为什么在 FFI 层而不是 Java 层
//!
//! 拆出来的视频字节不必落盘：`archive()` 已经按成员流式写归档，把「来源」从路径扩展成
//! 「路径或内存」就能直接把两段送进去。省掉一次写临时文件，也省掉清理。

/// 一次拆分的结果：图片（到 EOI 为止）与尾部视频。
pub struct LivePhoto {
    /// 主图，从 SOI 到 EOI，**不含**视频。
    pub image: Vec<u8>,
    /// EOI 之后的那段视频（原样，一个字节不动）。
    pub video: Vec<u8>,
    /// MOV 里 `com.apple.quicktime.content.identifier` 的值，形如
    /// `672FB079-402D-4E1E-AECE-67D388C64CE8`。缺这个就配不上对。
    pub identifier: Option<String>,
    /// MOV 自己的时间基（`mvhd` 的 timescale / duration）。`metadata.plist` 里那段
    /// 时间信息就是这两个数，读不到时按 600 / 0 写。
    /// MOV 的  时间基。
    pub timescale: u32,
    /// MOV 的  时长（以  为单位）。
    pub duration: u64,
}

/// 一个文件是不是 Motion Photo；是就拆成两半。
///
/// # 判据
///
/// 全部来自文件本身，不信扩展名：SOI 开头、XMP 里声明了 Motion Photo、声明的视频长度
/// 切出来的那一段**自己站得住**（`ftyp` 开头、box 链正好走到文件尾）、主图的 EOI 在它
/// 之前。三条都满足才拆——任何一条不满足，原文件照常作为一个成员发出去，宁可少配一次
/// 对，也不能把一个好文件切坏。
///
/// # 为什么不能要求「视频紧贴 EOI」
///
/// 上一版就是这么判的，2026-11-26 21:16 那张实况直接被打回普通照片。相机把 Motion Photo
/// 存成 `[主图][GainMap（另一张 JPEG）][填零][MP4]`：主图与视频之间还垫着几百 KB 的
/// HDR 增益图，有的机型甚至垫着一段**GainMap 视频**。紧贴判据在真机上一次都没成立过，
/// 于是所有相机实况都配不成对（iPhone 只显示一张普通照片）。
///
/// 现在图片按主图自己的 EOI 切：GainMap 是**另一张** JPEG，跟着发过去只会让 `.pvt` 变成
/// 一个套着两张图的怪文件。视频还是按 XMP 声明的长度从尾巴上量——六个真机样本上
/// `len - MotionPhoto 项长度` 全部精确落在 `ftyp` 上。
pub fn split(bytes: &[u8]) -> Option<LivePhoto> {
    if bytes.len() < 4 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return None;
    }
    let xmp = xmp_segment(bytes)?;
    if !is_motion_photo(xmp) {
        return None;
    }
    let length = motion_length(xmp)?;
    if length == 0 || length >= bytes.len() {
        return None;
    }
    let cut = bytes.len() - length;
    // 视频那一半必须是一段站得住的 MP4。这一条同时挡掉了「声明的长度不是这个意思」
    // 的旧情况：真机上它落在 `00 00 00 18 ftyp` 上，box 链一直走到文件尾。
    if !looks_like_movie(&bytes[cut..]) {
        return None;
    }
    // 图片只到主图的 EOI。主图之后的东西（GainMap、填零）两边都不要：它们既不属于
    // 图片，也不属于视频。
    let image_end = picture_end(bytes)?;
    if image_end > cut {
        return None;
    }
    let mut video = bytes[cut..].to_vec();
    let mut image = bytes[..image_end].to_vec();
    // 配对标识有两个来源：视频里的 `content.identifier`，与图片 MakerNote 的 0x0011。
    // iPhone 要求**两边都有且相同**。
    //
    // 2026-12-02 的故障就在这一步的取法上：我们自己合成的视频没有 mebx 轨（重封装时被
    // MediaMuxer 丢了），视频里读不到标识，于是这里新造一个写给视频——而图片的 MakerNote
    // 还是**苹果原来的那个 UUID**，两边对不上。发回 iPhone 的表现是「收到一个文件，
    // 不是实况」。所以**图片里的标识优先**：它是原配，动它才需要重排整棵 IFD。
    let from_image = makernote_identifier(&image);
    // Apple 的标识存在 mebx 轨的**样本数据**里（键名在 moov 的 `keys` 原子，值在 mdat），
    // 而 `content_identifier` 只在键名之后 512 字节内找值——苹果自己的视频因此读不到，
    // 于是我们误以为「视频没有标识」，给它补了一个新的 meta，视频从 5,024,726 长到
    // 5,040,377（2026-12-02 实测）。所以这里换成最直接的判据：**视频字节里出现过这个
    // UUID 就算两边一致**，一个字节都不动。
    let video_holds_image_id = from_image
        .as_ref()
        .map(|id| find(&video, id.as_bytes()).is_some())
        .unwrap_or(false);
    let from_video = content_identifier(&video);
    let (identifier, write_video) = if video_holds_image_id {
        (from_image.clone(), false)
    } else {
        match (from_image, from_video) {
            (Some(image_id), Some(video_id)) if image_id == video_id => (Some(image_id), false),
            (Some(image_id), _) => (Some(image_id), true),
            (None, Some(video_id)) => (Some(video_id), false),
            // 相机自己拍的实况两边都没有标识（OPPO 不写这套）：造一个，两边都补。
            (None, None) => (Some(fresh_uuid()), true),
        }
    };
    if write_video {
        if let Some(id) = &identifier {
            // **不改品牌了**（2026-12-02 18:1x）。原来这里把 ftyp 改成 `qt  `，理由是
            // 「QuickTime 容器微信才认」。但实况补片是给 iOS 的，而唯一能在 iPhone 上
            // **播放正常**的相机样本（`IMG_0529.JPG`，用户从 iPhone 发回来的）是
            // `ftyp isom` + `hvc1`；我们改成 `qt  ` + `hvc1` 的那几份在 iPhone 上是白屏。
            // 苹果自己的补片确实是 `qt  `，但那是配 avc1 的。品牌与编码要配套，
            // 不配套就不动——保持相机原样。
            let _ = as_quicktime;
            // **要的是 `attach`，不是 `with_identifier`**（2026-12-02 定位）。
            //
            // `with_identifier` 只往 moov 里塞一个 meta（键值对），没有任何 mebx 轨；
            // 而 iOS 判「这是不是实况」看的是 mebx 轨里的
            // `com.apple.quicktime.still-image-time`。少了它，`.pvt` 包发过去收到的
            // 永远是「一个文件」。`livephoto_meta::attach` 早就实现了三条 mebx 轨
            // （旧 moov 原地换 free、新 moov 追加到末尾，一个偏移都不动），
            // 但此前没有任何调用方——这段代码一直躺在那里没人接。
            //
            // 模板缺失时退回 `with_identifier`：至少标识在，比完全没有强。
            let rewritten =
                crate::livephoto_meta::attach(&video, id).or_else(|| with_identifier(&video, id));
            if let Some(rewritten) = rewritten {
                video = rewritten;
            }
        }
    }
    // 图片那一半：相机实况的 EXIF 里没有 Apple 的 MakerNote（0x0011 就是配对 UUID）。
    // 已经有 Apple MakerNote 的图原样不动——里面的 UUID 就是上面选定的那个。
    if let Some(id) = &identifier {
        if let Some(rewritten) = with_makernote(&image, id) {
            image = rewritten;
        }
    }
    let (timescale, duration) = timing(&video);
    Some(LivePhoto {
        image,
        identifier,
        timescale,
        duration,
        video,
    })
}

/// Apple 的 MakerNote（tag `0x927C`），1455 字节，从真机实况里取。
///
/// <p># 为什么只留这一段，不再留整份 EXIF 模板（2026-12-02）
///
/// <p>原来这里放的是**一整段 12 KB 的 EXIF**，配套一个 `with_exif_template()`：只要源图
/// 缺 EXIF、或缺 `0x927C`，就把整段 EXIF 换成模板。代价是用户的 `Make/Model`、`LensModel`、
/// GPS 全部被模板里的值顶掉——相机拍的实况发到 iPhone 上「机型被改了、镜头和地址没了」，
/// 就是这条路径造成的。**照片是用户拍的，它的拍摄信息不该被我们改。**
///
/// <p>所以模板整段删掉，只留 MakerNote 本身。它是 Apple 的私有 IFD 树（UUID 埋在偏移
/// 1132 处），不是拍摄信息、也不含机型/GPS——手写这棵树错了没有任何东西会提示，而
/// 它作为一段固定字节搬来搬去没有副作用。其余标签一律原样保留。
const APPLE_MAKERNOTE: &[u8] = include_bytes!("apple_makernote.bin");

/// 模板里那条旧 UUID（模板来源照片的 ContentIdentifier）。
const TEMPLATE_UUID: &[u8] = b"672FB079-402D-4E1E-AECE-67D388C64CE8";

/// 模板里另外两条 UUID，也必须换掉。
///
/// <p>2026-11-30：`with_makernote` 原来只替换 [`TEMPLATE_UUID`] 那一处，而模板
/// （来源是一张真 iPhone 拍的照片）里还有两个别的 UUID 留在原处。于是发出去的图片带着
/// 「本次的 + 两个陌生人的」三个标识——iPhone 在勾选实况重发时要拿它去和视频对，多出来
/// 的候选只会把配对搅乱。
///
/// <p>这三条都换成同一个本次 UUID：它们本来就是同一次拍摄的标识，Apple 也写同一个值。
const TEMPLATE_UUIDS: [&[u8]; 3] = [
    TEMPLATE_UUID,
    b"D6932423-9B9A-4A7E-91E2-70525D93C25E",
    b"993755CE-5479-48E5-AF40-8D4A8A2E670D",
];

/// 把图片的 EXIF 换成模板（含 MakerNote），并写回源图的朝向与尺寸。
///
/// <p>只在图片自己**没有** MakerNote 时才动手：转发场景（iPhone 发来、我们合成、再发
/// 回去）的图片原样保留着 Apple 写的 EXIF，那份比模板更准——朝向也在里面，不用补。
fn with_makernote(jpeg: &[u8], uuid: &str) -> Option<Vec<u8>> {
    if uuid.len() != 36 || find(jpeg, b"Apple iOS").is_some() {
        return None;
    }

    // 从哪个 EXIF 段动手。相机原图带着自己的 EXIF（机型、焦距、GPS、时间……），
    // 那些**必须原样保留**：用户确认过它们不是实况失败的原因，而且改掉之后
    // 照片就不是他拍的那张了（2026-11-30 实测反馈）。
    let Some((segment_at, body_end)) = exif_segment(jpeg) else {
        // 完全没有 EXIF 段：不造。没有 EXIF 的图我们给不出「不丢信息」的版本，
        // 与其套一段别人的拍摄信息，不如原样发——iPhone 会当成普通照片，但照片是真的。
        return None;
    };
    let exif = &jpeg[segment_at + 4..body_end];
    if !exif.starts_with(b"Exif\x00\x00") {
        return None;
    }
    let mut tiff = exif[6..].to_vec();

    // Apple 的 MakerNote：一段固定的私有结构，只把配对 UUID 换成本次的。
    let mut apple = APPLE_MAKERNOTE.to_vec();
    let mut replaced = 0;
    for old in TEMPLATE_UUIDS {
        if let Some(at) = find(&apple, old) {
            apple[at..at + 36].copy_from_slice(uuid.as_bytes());
            replaced += 1;
        }
    }
    if replaced == 0 {
        return None;
    }

    // 源图没有 `0x927C`（少数机型）：把 ExifIFD 搬到 TIFF 末尾补一项，
    // 其余标签（机型、镜头、GPS、时间）一个字节不动。
    let Some(native) = maker_note_slot(&tiff) else {
        return insert_maker_note(jpeg, segment_at, body_end, &apple);
    };

    // 源图的 `0x927C` 指向原来那 329 字节 JSON。改成指向追加在 TIFF 末尾的
    // Apple MakerNote：只动这一个标签项（12 字节）与长度，其余标签、值区、
    // IFD1 全都不搬，所以机型、焦距、GPS、朝向、时间一个字节不变。
    let new_at = tiff.len() as u32;
    let tag_cell = native;
    let count_at = tag_cell + 4;
    let offset_at = tag_cell + 8;
    let big = tiff[0] == 0x4D;
    let write = |bytes: &mut [u8], at: usize, value: u32| {
        let raw = if big {
            value.to_be_bytes()
        } else {
            value.to_le_bytes()
        };
        bytes[at..at + 4].copy_from_slice(&raw);
    };
    write(&mut tiff, count_at, apple.len() as u32);
    write(&mut tiff, offset_at, new_at);
    tiff.extend_from_slice(&apple);
    if tiff.len() + 8 > u16::MAX as usize {
        return None;
    }

    let mut out = Vec::with_capacity(jpeg.len() + apple.len());
    out.extend_from_slice(&jpeg[..segment_at]);
    out.extend_from_slice(&[0xFF, 0xE1]);
    out.extend_from_slice(&((tiff.len() + 8) as u16).to_be_bytes());
    out.extend_from_slice(b"Exif\x00\x00");
    out.extend_from_slice(&tiff);
    out.extend_from_slice(&jpeg[body_end..]);
    Some(out)
}

/// 在「有 EXIF、但没有 `0x927C` 槽位」的图里补一条 MakerNote。
///
/// <p>做法：把 ExifIFD **整段搬到 TIFF 末尾**再补一项。已有条目逐条复制，它们指向的值区
/// 一个字节不动，所以机型、镜头、GPS、拍摄时间全部原样；IFD0 里的 `0x8769` 改成指向新位置。
/// 这比「整段换模板」多几十行，换来的正是用户要的那件事：**照片还是他拍的那张**。
///
/// <p>不做的情形：没有 ExifIFD、或加完超过单个 APP1 段的上限。两种都返回 `None`，
/// 调用方原样发送——宁可这次发不成实况，也不拿别人的拍摄信息去顶他的。
fn insert_maker_note(
    jpeg: &[u8],
    segment_at: usize,
    body_end: usize,
    note: &[u8],
) -> Option<Vec<u8>> {
    let body = jpeg.get(segment_at + 4..body_end)?;
    if !body.starts_with(b"Exif\x00\x00") {
        return None;
    }
    let source = &body[6..];
    let (ifd0_at, big) = ifd0(source)?;
    let rd16 = |at: usize| -> Option<u16> {
        let raw = [*source.get(at)?, *source.get(at + 1)?];
        Some(if big {
            u16::from_be_bytes(raw)
        } else {
            u16::from_le_bytes(raw)
        })
    };
    let rd32 = |at: usize| -> Option<u32> {
        let raw = [
            *source.get(at)?,
            *source.get(at + 1)?,
            *source.get(at + 2)?,
            *source.get(at + 3)?,
        ];
        Some(if big {
            u32::from_be_bytes(raw)
        } else {
            u32::from_le_bytes(raw)
        })
    };

    // IFD0 里的 ExifIFD 指针（0x8769）。没有就放弃：重建整棵树不是这里该做的事。
    let count0 = rd16(ifd0_at)? as usize;
    let mut sub_cell = None;
    for index in 0..count0 {
        let cell = ifd0_at + 2 + index * 12;
        if rd16(cell)? == 0x8769 {
            sub_cell = Some(cell);
            break;
        }
    }
    let sub_cell = sub_cell?;
    let sub = rd32(sub_cell + 8)? as usize;
    let count = rd16(sub)? as usize;
    let entries = count.checked_mul(12)?;
    if sub + 2 + entries + 4 > source.len() {
        return None;
    }

    let mut tiff = source.to_vec();
    let new_sub = tiff.len();
    let note_at = new_sub + 2 + (count + 1) * 12 + 4;
    let mut block = Vec::with_capacity(note_at - new_sub + note.len());
    push16(&mut block, (count + 1) as u16, big);
    block.extend_from_slice(&source[sub + 2..sub + 2 + entries]);
    push16(&mut block, 0x927C, big);
    push16(&mut block, 7, big); // UNDEFINED
    push32(&mut block, note.len() as u32, big);
    push32(&mut block, note_at as u32, big);
    push32(&mut block, 0, big); // 下一棵 IFD
    block.extend_from_slice(note);
    tiff.extend_from_slice(&block);
    let moved = if big {
        (new_sub as u32).to_be_bytes()
    } else {
        (new_sub as u32).to_le_bytes()
    };
    tiff[sub_cell + 8..sub_cell + 12].copy_from_slice(&moved);

    // 单个 APP1 段的长度字段是 u16；装不下就原样发。
    if tiff.len() + 8 > u16::MAX as usize {
        return None;
    }
    let mut out = Vec::with_capacity(jpeg.len() + note.len() + 32);
    out.extend_from_slice(&jpeg[..segment_at]);
    out.extend_from_slice(&[0xFF, 0xE1]);
    out.extend_from_slice(&((tiff.len() + 8) as u16).to_be_bytes());
    out.extend_from_slice(b"Exif\x00\x00");
    out.extend_from_slice(&tiff);
    out.extend_from_slice(&jpeg[body_end..]);
    Some(out)
}

fn push16(out: &mut Vec<u8>, value: u16, big: bool) {
    let raw = if big {
        value.to_be_bytes()
    } else {
        value.to_le_bytes()
    };
    out.extend_from_slice(&raw);
}

fn push32(out: &mut Vec<u8>, value: u32, big: bool) {
    let raw = if big {
        value.to_be_bytes()
    } else {
        value.to_le_bytes()
    };
    out.extend_from_slice(&raw);
}

/// 源 JPEG 里那段 `Exif\x00\x00` 的 APP1：返回 `(段起点, 段终点)`。
fn exif_segment(jpeg: &[u8]) -> Option<(usize, usize)> {
    let mut at = 2;
    while at + 4 <= jpeg.len() {
        if jpeg[at] != 0xFF {
            return None;
        }
        let marker = jpeg[at + 1];
        if marker == 0xDA || marker == 0xD9 {
            return None;
        }
        let length = ((jpeg[at + 2] as usize) << 8) | jpeg[at + 3] as usize;
        if length < 2 || at + 2 + length > jpeg.len() {
            return None;
        }
        if marker == 0xE1 && jpeg[at + 4..].starts_with(b"Exif\x00\x00") {
            return Some((at, at + 2 + length));
        }
        at += 2 + length;
    }
    None
}

/// `0x927C` 标签项在 TIFF 里的位置（含 12 字节项本身）。
fn maker_note_slot(tiff: &[u8]) -> Option<usize> {
    let (ifd, big) = ifd0(tiff)?;
    if ifd.checked_add(2).map_or(true, |end| end > tiff.len()) {
        return None;
    }
    let read = |at: usize| -> u32 {
        let raw = [tiff[at], tiff[at + 1], tiff[at + 2], tiff[at + 3]];
        if big {
            u32::from_be_bytes(raw)
        } else {
            u32::from_le_bytes(raw)
        }
    };
    let count = if big {
        u16::from_be_bytes([tiff[ifd], tiff[ifd + 1]])
    } else {
        u16::from_le_bytes([tiff[ifd], tiff[ifd + 1]])
    };
    for index in 0..count as usize {
        let cell = ifd + 2 + index * 12;
        if cell + 12 > tiff.len() {
            return None;
        }
        let tag = if big {
            u16::from_be_bytes([tiff[cell], tiff[cell + 1]])
        } else {
            u16::from_le_bytes([tiff[cell], tiff[cell + 1]])
        };
        // ExifIFD 里才有 MakerNote。
        if tag == 0x8769 {
            let sub = read(cell + 8) as usize;
            if sub + 2 > tiff.len() {
                return None;
            }
            let sub_count = if big {
                u16::from_be_bytes([tiff[sub], tiff[sub + 1]])
            } else {
                u16::from_le_bytes([tiff[sub], tiff[sub + 1]])
            };
            for sub_index in 0..sub_count as usize {
                let sub_cell = sub + 2 + sub_index * 12;
                if sub_cell + 12 > tiff.len() {
                    return None;
                }
                let sub_tag = if big {
                    u16::from_be_bytes([tiff[sub_cell], tiff[sub_cell + 1]])
                } else {
                    u16::from_le_bytes([tiff[sub_cell], tiff[sub_cell + 1]])
                };
                if sub_tag == 0x927C {
                    return Some(sub_cell);
                }
            }
        }
    }
    None
}

/// 模板里的 MakerNote 数据起点与长度（以 TIFF 的 `tiff` 起点为 0）。
fn maker_note_offset(tiff: &[u8]) -> Option<usize> {
    let slot = maker_note_slot(tiff)?;
    let (_, big) = ifd0(tiff)?;
    let raw = [
        tiff[slot + 8],
        tiff[slot + 9],
        tiff[slot + 10],
        tiff[slot + 11],
    ];
    Some(if big as usize > 0 {
        u32::from_be_bytes(raw) as usize
    } else {
        u32::from_le_bytes(raw) as usize
    })
}

/// 模板里 MakerNote 的字节长度。
fn maker_note_len(tiff: &[u8]) -> Option<usize> {
    let slot = maker_note_slot(tiff)?;
    let (_, big) = ifd0(tiff)?;
    let raw = [
        tiff[slot + 4],
        tiff[slot + 5],
        tiff[slot + 6],
        tiff[slot + 7],
    ];
    Some(if big as usize > 0 {
        u32::from_be_bytes(raw) as usize
    } else {
        u32::from_le_bytes(raw) as usize
    })
}

/// TIFF 头的字节序与 IFD0 起点。
fn ifd0(tiff: &[u8]) -> Option<(usize, bool)> {
    if tiff.len() < 8 {
        return None;
    }
    let big = match &tiff[..2] {
        b"MM" => true,
        b"II" => false,
        _ => return None,
    };
    let raw = [tiff[4], tiff[5], tiff[6], tiff[7]];
    let offset = if big {
        u32::from_be_bytes(raw)
    } else {
        u32::from_le_bytes(raw)
    };
    Some((offset as usize, big))
}

/// 一个 v4 UUID，大写带连字符——和 Apple 写在 MOV 里、plist 里的形状一致。
fn fresh_uuid() -> String {
    let mut bytes = [0u8; 16];
    // 读不到 `/dev/urandom` 就退到「时间 + 地址」——**绝不能留全零**。
    //
    // 2026-11-30：在 Windows 上跑测试时发现，这条路读失败时 `bytes` 一直是全零，而后面
    // 的位掩码（版本 4、变体 10）动不了它们，于是产出一个 00000000-0000-4000-8000-...
    // 的「合法 v4」。安卓上有 `/dev/urandom`，真机不受影响，但标识符全零在语义上等于
    // 「没有配对」，真出一次就是实况发出去配不上。
    let read = std::fs::File::open("/dev/urandom").and_then(|mut source| {
        use std::io::Read as _;
        source.read_exact(&mut bytes)
    });
    if read.is_err() {
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|elapsed| elapsed.as_nanos() as u64)
            .unwrap_or(0)
            ^ (&bytes as *const [u8; 16] as usize as u64);
        // xorshift 混两轮，够把相邻调用的种子拉开。
        let mut state = seed | 1;
        for byte in bytes.iter_mut() {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            *byte = state as u8;
        }
    }
    bytes[6] = (bytes[6] & 0x0F) | 0x40;
    bytes[8] = (bytes[8] & 0x3F) | 0x80;
    format!(
        "{:02X}{:02X}{:02X}{:02X}-{:02X}{:02X}-{:02X}{:02X}-{:02X}{:02X}-\
         {:02X}{:02X}{:02X}{:02X}{:02X}{:02X}",
        bytes[0],
        bytes[1],
        bytes[2],
        bytes[3],
        bytes[4],
        bytes[5],
        bytes[6],
        bytes[7],
        bytes[8],
        bytes[9],
        bytes[10],
        bytes[11],
        bytes[12],
        bytes[13],
        bytes[14],
        bytes[15]
    )
}

/// 给视频的 `moov` 写进配对标识（`meta` box），并把因此挪动的采样偏移补回来。
///
/// <p>结构照抄真机（`IMG_7603.MOV` 的 moov/meta：hdlr + keys + ilst，keys 的命名空间是
/// `mdta`，ilst 里每项是一个 `data` box）。只写 `content.identifier` 这一条：make /
/// model / software 说的是拍摄设备，我们不是那台设备，写进去就是假话。
///
/// <p># 相机的 moov 在 mdat 前面
///
/// <p>上一版只认「mdat 在 moov 前面」，可 OPPO 相机的六个真机样本清一色是
/// `ftyp, moov, free, mdat`——于是相机实况**一次都没写成过标识**（2026-11-26 21:16 那张
/// 就这么被打回普通照片）。
///
/// <p>现在把 moov 整个挪到文件尾，原地留一个**同样长度**的 `free` 占位：采样数据一个
/// 字节都不动，`stco`/`co64` 里的绝对偏移原样有效，文件和 Apple 的实况视频同一个形状
/// （`ftyp, free, mdat, moov`）。
///
/// <p># 为什么非要 moov 在尾部
///
/// <p>2026-11-26 22:16 用户实测：同一段视频（moov 在前）当**普通文件**发到 iPhone 能播，
/// 放进 `.pvt` 当实况反而只有黑屏。而能正常播放的那份实况视频（iPhone 来源）恰好 moov 在
/// 尾部。iOS 的实况播放器取这段视频的方式比 AVPlayer 挑：moov 在前它就不出画面。
/// 挪位置不动任何采样偏移，是最省事又最贴近真机的做法。
/// 把视频的 `ftyp` 品牌改成 QuickTime。
///
/// <p>2026-11-30 对照：iPhone 自己录的实况视频是 `ftyp qt  `，而安卓相机（OPPO/OnePlus）
/// 写的是 `ftyp mp42` + `isom`。播放器两种都认，但 iOS 在**勾选实况重新导出**时走的是
/// QuickTime 那条分支，`mp42` 品牌可能让它按普通 MP4 处理——表现正是「能播、不能作为
/// 实况发回」。
///
/// <p>只改品牌字段（4 字节），不动编码、不动采样表：这段视频的编解码器仍是相机原来的，
/// 换品牌不影响解码，只是把容器宣告成 QuickTime 的写法。`compatible_brands` 一并写成
/// `qt  `，否则播放器仍会按第一名之外的那条线索判成 MP4。
fn as_quicktime(video: &[u8]) -> Option<Vec<u8>> {
    let (ftyp_at, ftyp_size) = top_box(video, b"ftyp")?;
    // `ftyp` 的结构：size(4) + "ftyp"(4) + major_brand(4) + minor_version(4) + compatible(4n)
    if ftyp_size < 16 || ftyp_at + ftyp_size > video.len() {
        return None;
    }
    let mut out = video.to_vec();
    out[ftyp_at + 8..ftyp_at + 12].copy_from_slice(b"qt  ");
    // compatible_brands：全部写成 qt  ，长度保持不变。
    let mut at = ftyp_at + 16;
    while at + 4 <= ftyp_at + ftyp_size {
        out[at..at + 4].copy_from_slice(b"qt  ");
        at += 4;
    }
    Some(out)
}

fn with_identifier(video: &[u8], uuid: &str) -> Option<Vec<u8>> {
    let (moov_at, moov_size) = top_box(video, b"moov")?;
    // mdat 在 moov 前面时，往后追加不会移动任何采样数据，偏移一个都不用改。
    let (mdat_at, _) = top_box(video, b"mdat")?;
    let moves = mdat_at > moov_at;
    let moov = &video[moov_at..moov_at + moov_size];
    // 相机自己写的 meta（里面只有 `com.android.version`）整段换掉：合并 keys 表要重排
    // 两张表，收益只是省 172 字节，而那条版本号对 iPhone 没有意义。
    //
    // 顺手把 **视频轨排到最前**。OPPO 相机把音频轨写在前面（`smhd` 在前、`vmhd` 在后），
    // 而 iPhone 的实况播放器按第一条 trak 搭画面：照片显示得出来、一播放就黑屏——2026-11-26
    // 21:37 用户实测「显示实况但是播放黑屏」。能正常播放的那份（iPhone 来源的实况）恰好
    // 就是视频轨在前。调换 trak 的顺序不动任何字节位置，`stco`/`co64` 全都不受影响。
    let mut head = Vec::with_capacity(moov_size);
    let mut video_trak: Option<&[u8]> = None;
    let mut other_traks: Vec<&[u8]> = Vec::new();
    let mut at = 8;
    while at + 8 <= moov.len() {
        let size = read_u32(moov, at) as usize;
        if size < 8 || at + size > moov.len() {
            return None;
        }
        let child = &moov[at..at + size];
        match &moov[at + 4..at + 8] {
            b"meta" => {}
            b"trak" => {
                if video_trak.is_none() && is_video_trak(child) {
                    video_trak = Some(child);
                } else {
                    other_traks.push(child);
                }
            }
            _ => head.extend_from_slice(child),
        }
        at += size;
    }
    if at != moov.len() {
        return None;
    }
    let mut children = head;
    children.extend_from_slice(video_trak.unwrap_or(&[]));
    for trak in other_traks {
        children.extend_from_slice(trak);
    }
    let meta = meta_box(uuid)?;
    children.extend_from_slice(&meta);
    let grown = 8 + children.len();
    let mut fresh = Vec::with_capacity(grown);
    fresh.extend_from_slice(&(grown as u32).to_be_bytes());
    fresh.extend_from_slice(b"moov");
    fresh.extend_from_slice(&children);

    let tail_at = moov_at + moov_size;
    let mut out = Vec::with_capacity(video.len() + fresh.len());
    out.extend_from_slice(&video[..moov_at]);
    if moves {
        // 原地留个占位，长度和原来的 moov 一样：mdat 的位置不变，偏移全部有效。
        out.extend_from_slice(&(moov_size as u32).to_be_bytes());
        out.extend_from_slice(b"free");
        out.resize(out.len() + moov_size - 8, 0);
        out.extend_from_slice(&video[tail_at..]);
        out.extend_from_slice(&fresh);
    } else {
        // moov 本来就在最后，原地换掉即可。
        out.extend_from_slice(&fresh);
        out.extend_from_slice(&video[tail_at..]);
    }
    Some(out)
}

/// 这条 `trak` 是不是视频轨：`mdia/hdlr` 的 handler_type 是 `vide`。
fn is_video_trak(trak: &[u8]) -> bool {
    let mut at = 8;
    while at + 8 <= trak.len() {
        let Some(size) = box_at(trak, at) else {
            return false;
        };
        if &trak[at + 4..at + 8] == b"mdia" {
            let mut inner = at + 8;
            while inner + 8 <= at + size {
                let Some(child) = box_at(trak, inner) else {
                    return false;
                };
                if &trak[inner + 4..inner + 8] == b"hdlr" {
                    return inner + 20 <= trak.len() && &trak[inner + 16..inner + 20] == b"vide";
                }
                inner += child;
            }
            return false;
        }
        at += size;
    }
    false
}

/// `at` 处那个 box 的总长度（含头）。不搜索、不跳步：不在 `at` 就不是 box。
fn box_at(bytes: &[u8], at: usize) -> Option<usize> {
    if at + 8 > bytes.len() {
        return None;
    }
    let raw = read_u32(bytes, at);
    let (size, min_size) = if raw == 1 {
        if at + 16 > bytes.len() {
            return None;
        }
        let mut big = [0u8; 8];
        big.copy_from_slice(&bytes[at + 8..at + 16]);
        (usize::try_from(u64::from_be_bytes(big)).ok()?, 16)
    } else if raw == 0 {
        (bytes.len() - at, 8)
    } else {
        (raw as usize, 8)
    };
    (size >= min_size && at.checked_add(size).is_some_and(|end| end <= bytes.len())).then_some(size)
}

/// 真机的 `meta` 里的 hdlr：34 字节，组件子类型是 `mdta`（元数据）。
const HDLR: &[u8] = &[
    0x00, 0x00, 0x00, 0x22, b'h', b'd', b'l', b'r', 0, 0, 0, 0, 0, 0, 0, 0, b'm', b'd', b't', b'a',
    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
];

const IDENTIFIER_KEY: &[u8] = b"com.apple.quicktime.content.identifier";

/// `moov/meta`：**整段照抄**真机实况里的那一份，只换里面的配对 UUID。
///
/// <p>2026-12-01 真机对照结论：这就是「能往返」的唯一关键。
///
/// <p>原来这里是自己拼一个最小 meta（172 字节，只有一个 `content.identifier` 键）。
/// 相机实况这样发出去，iPhone 能显示、能播放，但勾选「实况」重新发送时报「无法读取
/// 媒体」。把同一份文件里的 meta 换成真机那份 1008 字节的（`hdlr` + 11 个键的 `keys`
/// 表 + `ilst`），**其它一切都不动**（轨道、编码、顺序、mebx 轨都不加），往返立刻成功。
/// 单独加三条 mebx 轨但用最小 meta，仍然失败——所以关键就是这份 meta 本身。
///
/// <p>那份模板在 `livephoto_meta.bin` 里（和三条 mebx 轨放在同一个资源里，此处只取
/// 末尾的 meta）。里面的旧 UUID 必须换掉：留着就是两个不同的配对标识。
fn meta_box(uuid: &str) -> Option<Vec<u8>> {
    let meta = meta_template()?;
    let mut out = meta.to_vec();
    // 模板里的旧 UUID 形状固定（8-4-4-4-12），逐个字符找，替换成本次的。
    let mut replaced = false;
    for index in 0..out.len() {
        if out[index].is_ascii_hexdigit() && uuid_at(&out[index..]).is_some() {
            out[index..index + 36].copy_from_slice(uuid.as_bytes());
            replaced = true;
            break;
        }
    }
    replaced.then_some(out)
}

/// 模板里的 `meta` box（`livephoto_meta.bin` 末尾那 1008 字节）。
fn meta_template() -> Option<&'static [u8]> {
    let blob = crate::livephoto_meta::template_bytes();
    if blob.len() < 16 || &blob[..4] != b"LPM2" {
        return None;
    }
    let count = u16::from_be_bytes([blob[4], blob[5]]) as usize;
    let cursor = 10 + u32::from_be_bytes([blob[6], blob[7], blob[8], blob[9]]) as usize;
    let mut at = cursor;
    for _ in 0..count {
        if at + 10 > blob.len() {
            return None;
        }
        let trak_len =
            u32::from_be_bytes([blob[at], blob[at + 1], blob[at + 2], blob[at + 3]]) as usize;
        let chunks = u16::from_be_bytes([blob[at + 8], blob[at + 9]]) as usize;
        at += 10 + chunks * 4 + trak_len;
    }
    (at < blob.len()).then_some(&blob[at..])
}

/// 顶层 box 的位置与大小。/// 顶层 box 的位置与大小。
///
/// <p>长度一律走 [`box_at`]：相机视频的 `mdat` 用的是 64 位长度（`size=1` 再跟一个
/// `largesize`），按 32 位读会得到 1，然后被判成「坏的 box」——上一版就是这么在真机上
/// 一直找不到 mdat 的。
pub(crate) fn top_box(bytes: &[u8], kind: &[u8]) -> Option<(usize, usize)> {
    let mut at = 0;
    while at + 8 <= bytes.len() {
        let size = box_at(bytes, at)?;
        if &bytes[at + 4..at + 8] == kind {
            return Some((at, size));
        }
        at += size;
    }
    None
}

impl LivePhoto {
    /// iPhone 的 `.pvt` 包里那张 `metadata.plist`，逐字段照抄真机样本。
    ///
    /// 样本（`IMG_7603.pvt/metadata.plist`，2026-11-26 从暂存目录取到）：三个键——
    /// 配对用的 UUID、一段时间信息、版本号 1。少了它，收到的那一端把 `.pvt` 当成一个
    /// 装着两个文件的普通目录：图能看、视频能放，但不是实况。没有 UUID 就配不成对，
    /// 这时不出 plist，让对端至少还能当两个文件用。
    /// `.pvt` 包里那张 `metadata.plist`——**和苹果一字不差，只有一个键**。
    ///
    /// <p># 为什么不是三个键（2026-12-02）
    ///
    /// <p>原来写 `PairidIdentifier` + `TimingInfo`（带 epoch/flags/timescale/value）+ `Version`，
    /// 610 字节。而真机 iPhone 发出来的那张是 **256 字节、一个键**：
    ///
    /// <pre>
    /// &lt;key&gt;PFVideoComplementMetadataVersionKey&lt;/key&gt;
    /// &lt;string&gt;1&lt;/string&gt;
    /// </pre>
    ///
    /// <p>配对信息本来就由**视频 mebx 轨的 `content.identifier`** 与**图片 MakerNote 的
    /// 0x0011** 承担，plist 里再声明一遍是 iOS 没有的写法。最硬的证据：把 iPhone 发来的
    /// 实况原样发回去，图与视频一个字节都没改，唯一被我们换掉的就是这张 plist，
    /// 而它照样被当成「一个文件」。
    ///
    /// <p>缩进用 tab、末尾一个换行，都与样本逐字对齐。
    pub fn plist(&self) -> Option<String> {
        Some(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n\
<plist version=\"1.0\">\n\
<dict>\n\
\t<key>PFVideoComplementMetadataVersionKey</key>\n\
\t<string>1</string>\n\
</dict>\n\
</plist>\n"
                .to_string(),
        )
    }
}

/// `moov/mvhd` 的 timescale 与 duration。两样都读不到时按 600 / 0 报——plist 里那段
/// 时间信息不是配对依据，值不精确顶多让「从第几秒开始播」有点偏。
fn timing(video: &[u8]) -> (u32, u64) {
    fn walk(bytes: &[u8], start: usize, end: usize, out: &mut (u32, u64)) {
        let mut at = start;
        while at + 8 <= end {
            let Some(size) = box_at(&bytes[..end], at) else {
                return;
            };
            let kind = &bytes[at + 4..at + 8];
            let header = if read_u32(bytes, at) == 1 { 16 } else { 8 };
            let body = at + header;
            if kind == b"moov" {
                walk(bytes, body, at + size, out);
            } else if kind == b"mvhd" {
                let Some(&version) = bytes.get(body) else {
                    return;
                };
                if body >= at + size {
                    return;
                }
                if version == 0 && body + 20 <= at + size {
                    let timescale = read_u32(bytes, body + 12);
                    let duration = read_u32(bytes, body + 16) as u64;
                    *out = (timescale, duration);
                } else if version == 1 && body + 32 <= at + size {
                    let timescale = read_u32(bytes, body + 20);
                    let duration = u64::from_be_bytes([
                        bytes[body + 24],
                        bytes[body + 25],
                        bytes[body + 26],
                        bytes[body + 27],
                        bytes[body + 28],
                        bytes[body + 29],
                        bytes[body + 30],
                        bytes[body + 31],
                    ]);
                    *out = (timescale, duration);
                }
                return;
            }
            at += size;
        }
    }
    let mut out = (600u32, 0u64);
    walk(video, 0, video.len(), &mut out);
    if out.0 == 0 {
        out.0 = 600;
    }
    out
}

fn read_u32(bytes: &[u8], at: usize) -> u32 {
    u32::from_be_bytes([bytes[at], bytes[at + 1], bytes[at + 2], bytes[at + 3]])
}

/// 主图到哪里结束：走完段链找到真正的 SOS，再找它之后的第一个 `FF D9`。
///
/// <p>不能直接 `find(0xFFD9)`：EXIF 里内嵌的缩略图也是一张完整 JPEG，开头几 KB 就能撞上
/// 好几个 EOI（真机样本前 100 KB 里有三个）。也不能用「第一个 SOS」——APP1 段里的缩略图
/// 自己也有 SOS。只有按 marker+长度 跳过所有段之后遇到的那个 SOS，才是主图的。
///
/// <p>渐进式 JPEG 会有多段扫描，但每段的熵编码数据里 `FF` 后面只能跟 `00`（字节填充）或
/// 重启标记，`FF D9` 不会出现在中间。
fn picture_end(jpeg: &[u8]) -> Option<usize> {
    let mut at = 2;
    while at + 4 <= jpeg.len() {
        if jpeg[at] != 0xFF {
            return None;
        }
        let marker = jpeg[at + 1];
        if marker == 0xD9 {
            return None;
        }
        if marker == 0xDA {
            let end = find(&jpeg[at..], &[0xFF, 0xD9])? + at + 2;
            return (end <= jpeg.len()).then_some(end);
        }
        // 无长度的独立标记（TEM / RSTn），段链里不该出现；真出现就跳两字节。
        if marker == 0x01 || (0xD0..=0xD7).contains(&marker) {
            at += 2;
            continue;
        }
        let length = ((jpeg[at + 2] as usize) << 8) | jpeg[at + 3] as usize;
        if length < 2 || at + 2 + length > jpeg.len() {
            return None;
        }
        at += 2 + length;
    }
    None
}

/// 这一段字节是不是一段像样的 MP4：`ftyp` 开头，box 链里能走到 `moov` 与 `mdat`。
///
/// <p>**不要求链正好收在文件尾**。我们自己接收 iPhone 实况时合成的那些文件，尾巴上就拖着
/// 1449 字节的杂数据（XMP 声明的长度把一段填零算了进去）；相机视频后面也挂着一个私有
/// box（`comm`，几百 KB 的 OPPO 元数据）。2026-11-26 21:37 那一版要求「一步不差走到末尾」，
/// 结果把 `IMG_20261125_210213.JPG` 这种上一轮还能当实况发的文件打回了普通照片。
///
/// <p>真正要挡的是「声明的长度不是视频起点」：那种情况下 `cut` 会落在图像数据里，开头
/// 四个字节后面不会是 `ftyp`，第一条判据就挡掉了。
fn looks_like_movie(bytes: &[u8]) -> bool {
    if bytes.len() < 24 || &bytes[4..8] != b"ftyp" {
        return false;
    }
    let mut at = 0;
    let mut moov = false;
    let mut mdat = false;
    while at + 8 <= bytes.len() {
        let Some(size) = box_at(bytes, at) else {
            // 尾巴上的杂数据（不到一个 box，或者长度对不上）：停在这里，不再往下走。
            break;
        };
        match &bytes[at + 4..at + 8] {
            b"moov" => moov = true,
            b"mdat" => mdat = true,
            _ => {}
        }
        at += size;
    }
    moov && mdat
}

/// XMP 包本身（`http://ns.adobe.com/xap/1.0/\0` 之后到段尾）。
///
/// 只找 APP1 段：Motion Photo 的 XMP 按规范就在那里，别的段里出现同样的字符串只可能是
/// 图像数据碰巧撞上。
fn xmp_segment(bytes: &[u8]) -> Option<&[u8]> {
    const URI: &[u8] = b"http://ns.adobe.com/xap/1.0/\x00";
    let mut at = 2;
    while at + 4 <= bytes.len() {
        if bytes[at] != 0xFF {
            return None;
        }
        let marker = bytes[at + 1];
        // SOS 之后是压缩数据，段链到此为止；EOI 同理。
        if marker == 0xDA || marker == 0xD9 {
            return None;
        }
        let length = ((bytes[at + 2] as usize) << 8) | bytes[at + 3] as usize;
        if length < 2 || at + 2 + length > bytes.len() {
            return None;
        }
        let body = &bytes[at + 4..at + 2 + length];
        if marker == 0xE1 && body.starts_with(URI) {
            return Some(&body[URI.len()..]);
        }
        at += 2 + length;
    }
    None
}

/// XMP 里有没有「这是一张动图」的声明。
///
/// 两种写法都要认：Google 的 `GCamera:MotionPhoto="1"`（多数 Android 相册），以及我们
/// 合成时照抄的 OPPO 私有命名空间 `OpCamera:OLivePhotoVersion`（ColorOS 相机）。
fn is_motion_photo(xmp: &[u8]) -> bool {
    contains(xmp, b"MotionPhoto=\"1\"") || contains(xmp, b"OLivePhotoVersion")
}

/// XMP 声明的视频字节数。
///
/// 先找 `Semantic="MotionPhoto"` 那一项自己的 `Item:Length`——Container 里第一项是
/// Primary（长度 0），拿错了就会切出 0 字节的视频。找不到再退回 OPPO 的
/// `OpCamera:VideoLength`（它只有一个）。
fn motion_length(xmp: &[u8]) -> Option<usize> {
    if let Some(at) = find(xmp, b"Semantic=\"MotionPhoto\"") {
        if let Some(length) = number_after(&xmp[at..], b"Item:Length=\"") {
            return Some(length);
        }
    }
    number_after(xmp, b"OpCamera:VideoLength=\"")
}

/// `key` 之后第一段十进制数字。
fn number_after(haystack: &[u8], key: &[u8]) -> Option<usize> {
    let at = find(haystack, key)? + key.len();
    let mut value: usize = 0;
    let mut digits = 0;
    for &byte in &haystack[at..] {
        if !byte.is_ascii_digit() {
            break;
        }
        value = value.checked_mul(10)?.checked_add((byte - b'0') as usize)?;
        digits += 1;
    }
    if digits == 0 {
        None
    } else {
        Some(value)
    }
}

/// MOV 里的 `com.apple.quicktime.content.identifier`。
///
/// 值是一个 36 字符的 UUID 字符串，装在 `moov/meta/ilst` 的 data box 里。这里不解析整棵
/// box 树：先找到键名，再在它之后找第一个形状正确的 UUID——键名和值在同一个 ilst 里，
/// 中间只隔几十字节，而逐个 box 解析要跟着 `keys` 的索引表跳，出错的方式反而更多。
/// 静图的段结构，形如 `FFD8 E1(21501) E2(1716) E4(65535) C0 DB DD DA`。
///
/// <p>只用来打诊断：2026-12-02 相机后置实况发到 iPhone 仍是「一个文件」，而前置那张正常，
/// 二者源图唯一的差别是**段结构**（后置带一个满长 65,535 的 APP4、EXIF 大 25 倍）。
/// 把产物静图逐段列出来，就能分清是我们拼坏了还是 iOS 不认这种结构。
pub(crate) fn segment_markers(jpeg: &[u8]) -> String {
    let mut out = String::from("FFD8");
    let mut at = 2usize;
    while at + 4 <= jpeg.len() {
        if jpeg[at] != 0xFF {
            out.push_str(&format!(" <non-marker {at}>"));
            break;
        }
        let marker = jpeg[at + 1];
        if marker == 0xD9 {
            out.push_str(" FFD9");
            break;
        }
        if marker == 0xDA {
            out.push_str(" DA");
            break;
        }
        let len = usize::from(u16::from_be_bytes([jpeg[at + 2], jpeg[at + 3]]));
        out.push_str(&format!(" {marker:02X}({len})"));
        if len < 2 {
            break;
        }
        at += 2 + len;
    }
    out
}

/// 视频里还残留着几条**模板自带的** UUID。
///
/// <p>`meta_box()` 只替换模板里**第一处** UUID。若模板的 `keys`/`ilst` 里还有第二处没换，
/// iOS 可能读到旧的那个，配对就失败——而 `content_identifier()` 读的是键名之后的第一处，
/// 看起来是对的。这条计数专门用来抓这种「看起来对、实际没换干净」。
pub(crate) fn stale_template_uuids(video: &[u8]) -> usize {
    TEMPLATE_UUIDS
        .iter()
        .filter(|old| find(video, old).is_some())
        .count()
}

/// 从图片的 MakerNote（ExifIFD 的 `0x927C`）里读出配对标识。
///
/// <p>Apple 把它埋在 MakerNote 的私有 IFD 树里，位置随机型变（模板那张在偏移 1132）。
/// 不按偏移取，而是在整段 MakerNote 里找一个严格的 `8-4-4-4-12` 十六进制 UUID——
/// 这棵树的其余内容没有这个形状的字符串。
///
/// <p>2026-12-02：这张图里的 UUID 才是「原配」，视频那一半丢了标识时应该用它，
/// 而不是另造一个（另造会导致两边对不上，iPhone 只显示一个文件）。
pub(crate) fn makernote_identifier(jpeg: &[u8]) -> Option<String> {
    let (segment_at, body_end) = exif_segment(jpeg)?;
    let body = jpeg.get(segment_at + 4..body_end)?;
    if !body.starts_with(b"Exif\x00\x00") {
        return None;
    }
    let tiff = &body[6..];
    let at = maker_note_offset(tiff)?;
    let len = maker_note_len(tiff)?;
    let note = tiff.get(at..at.checked_add(len)?)?;
    for start in 0..note.len().saturating_sub(35) {
        if let Some(text) = uuid_at(&note[start..]) {
            return Some(text);
        }
    }
    None
}

pub(crate) fn content_identifier(video: &[u8]) -> Option<String> {
    const KEY: &[u8] = b"com.apple.quicktime.content.identifier";
    let at = find(video, KEY)?;
    // 值在键名之后；文件名等其它字符串也在附近，所以只认严格 UUID 形状。
    let tail = &video[at + KEY.len()..];
    let end = tail.len().min(512);
    for start in 0..end {
        if let Some(text) = uuid_at(&tail[start..]) {
            return Some(text);
        }
    }
    None
}

/// 从 `at` 开始能不能读出一个 `8-4-4-4-12` 的十六进制 UUID。
fn uuid_at(bytes: &[u8]) -> Option<String> {
    const DASHES: [usize; 4] = [8, 13, 18, 23];
    let mut out = String::with_capacity(36);
    let mut read = 0;
    for (index, &byte) in bytes.iter().enumerate() {
        if index >= 36 {
            break;
        }
        let dash = DASHES.contains(&index);
        let ok = if dash {
            byte == b'-'
        } else {
            byte.is_ascii_hexdigit()
        };
        if !ok {
            return None;
        }
        out.push(byte as char);
        read += 1;
    }
    if read == 36 {
        Some(out)
    } else {
        None
    }
}

fn contains(haystack: &[u8], needle: &[u8]) -> bool {
    find(haystack, needle).is_some()
}

fn find(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || haystack.len() < needle.len() {
        return None;
    }
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 造一张最小的 Motion Photo：APP1（XMP）+ SOS + 数据 + EOI + 视频。
    fn motion_photo(xmp: &str, video: &[u8]) -> Vec<u8> {
        let mut out = vec![0xFF, 0xD8];
        let body = format!("http://ns.adobe.com/xap/1.0/\x00{xmp}");
        let length = body.len() + 2;
        out.extend_from_slice(&[0xFF, 0xE1]);
        out.extend_from_slice(&(length as u16).to_be_bytes());
        out.extend_from_slice(body.as_bytes());
        out.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x01, 0x02, 0x03, 0xFF, 0xD9]);
        out.extend_from_slice(video);
        out
    }

    fn boxed(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend_from_slice(&((8 + body.len()) as u32).to_be_bytes());
        out.extend_from_slice(kind);
        out.extend_from_slice(body);
        out
    }

    /// 相机形状的视频：`ftyp, moov(trak/stbl/co64), [free], mdat`，mdat 用 64 位长度。
    /// `free_size` 为 0 时不放 free；`with_meta` 时 moov 里先有一份相机自己的 meta。
    fn camera_movie(free_size: usize, with_meta: bool) -> Vec<u8> {
        let mut co64 = vec![0u8; 4];
        co64.extend_from_slice(&1u32.to_be_bytes());
        co64.extend_from_slice(&4096u64.to_be_bytes());
        let stbl = boxed(b"stbl", &boxed(b"co64", &co64));
        let minf = boxed(b"minf", &stbl);
        let mdia = boxed(b"mdia", &minf);
        let mut moov = boxed(b"trak", &mdia);
        if with_meta {
            moov.extend_from_slice(
                &meta_box("11111111-2222-4333-8444-555555555555").expect("template meta"),
            );
        }
        let mut out = boxed(b"ftyp", b"mp42\x00\x00\x00\x00mp42");
        out.extend_from_slice(&boxed(b"moov", &moov));
        if free_size > 0 {
            out.extend_from_slice(&boxed(b"free", &vec![0u8; free_size - 8]));
        }
        let payload = b"sample-bytes";
        out.extend_from_slice(&1u32.to_be_bytes());
        out.extend_from_slice(b"mdat");
        out.extend_from_slice(&((16 + payload.len()) as u64).to_be_bytes());
        out.extend_from_slice(payload);
        out
    }

    /// 视频里所有 `co64` 的偏移值（按出现顺序）。
    fn chunk_offsets(video: &[u8]) -> Vec<u64> {
        let at = find(video, b"co64").expect("样本里有一张 co64") + 8;
        let count = read_u32(video, at) as usize;
        (0..count)
            .map(|index| {
                let cell = at + 4 + index * 8;
                ((read_u32(video, cell) as u64) << 32) | read_u32(video, cell + 4) as u64
            })
            .collect()
    }

    fn xmp_for(video: &[u8]) -> String {
        format!(
            "GCamera:MotionPhoto=\"1\" <Container:Item Item:Mime=\"video/mp4\" \
             Item:Semantic=\"MotionPhoto\" Item:Length=\"{}\"/>",
            video.len()
        )
    }

    #[test]
    fn splits_a_motion_photo_at_its_eoi() {
        let video = camera_movie(0, false);
        let file = motion_photo(&xmp_for(&video), &video);
        let live = split(&file).expect("this is a motion photo");
        assert_eq!(live.image.last(), Some(&0xD9));
        assert_eq!(&live.video[4..8], b"ftyp");
        assert!(
            live.video.len() > video.len(),
            "moov 挪到尾部又补了 meta，只会变长"
        );
        assert_eq!(
            content_identifier(&live.video).as_deref(),
            live.identifier.as_deref(),
            "写进去的标识要能读回来"
        );
    }

    /// Primary 项的 `Item:Length="0"` 排在前面；拿它就会切出 0 字节的视频。
    #[test]
    fn takes_the_motion_photo_item_not_the_primary_one() {
        let video = camera_movie(0, false);
        let xmp = format!(
            "GCamera:MotionPhoto=\"1\" \
             <Container:Item Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" \
             Item:Length=\"0\"/><Container:Item Item:Mime=\"video/mp4\" \
             Item:Semantic=\"MotionPhoto\" Item:Length=\"{}\"/>",
            video.len()
        );
        let file = motion_photo(&xmp, &video);
        assert!(split(&file).expect("still a motion photo").video.len() > video.len());
    }

    /// 相机实况：主图之后垫着一张 GainMap（另一张 JPEG）和一段填零，视频还在更后面。
    /// 图片只能切到主图自己的 EOI——把 GainMap 一起塞进 `.pvt`，那是**另一张**图。
    #[test]
    fn cuts_the_picture_at_its_eoi_even_with_a_gain_map_in_between() {
        let video = camera_movie(1004, false);
        let mut file = {
            let mut jpeg = vec![0xFF, 0xD8];
            let body = format!("http://ns.adobe.com/xap/1.0/\x00{}", xmp_for(&video));
            jpeg.extend_from_slice(&[0xFF, 0xE1]);
            jpeg.extend_from_slice(&((body.len() + 2) as u16).to_be_bytes());
            jpeg.extend_from_slice(body.as_bytes());
            jpeg.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x01, 0x02, 0x03, 0xFF, 0xD9]);
            jpeg
        };
        let mut gain = vec![0xFF, 0xD8, 0xFF, 0xE2];
        gain.extend_from_slice(&((b"GAINMAP".len() + 2) as u16).to_be_bytes());
        gain.extend_from_slice(b"GAINMAP");
        gain.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x09, 0xFF, 0xD9]);
        file.extend_from_slice(&gain);
        file.extend_from_slice(&[0u8; 16]);
        file.extend_from_slice(&video);

        let live = split(&file).expect("相机实况要能拆");
        assert_eq!(live.image.last(), Some(&0xD9));
        assert!(
            find(&live.image, b"GAINMAP").is_none(),
            "GainMap 不属于这张图"
        );
        assert_eq!(
            &live.video[4..8],
            b"ftyp",
            "视频从 ftyp 开始，不带前面的填零"
        );
        assert!(live.identifier.is_some(), "相机实况要造一个配对标识");
    }

    #[test]
    fn refuses_a_plain_photo() {
        let file = motion_photo("<xmpmeta/>", b"");
        assert!(split(&file).is_none());
    }

    /// 声明的长度没落在一段站得住的视频上：不是这个意思，不能拆。
    #[test]
    fn refuses_when_the_declared_length_misses_the_video() {
        let video = camera_movie(0, false);
        let mut wrong = motion_photo(&xmp_for(&video), &video);
        // 尾巴上多了一个字节：声明的长度从末尾往前量，就量到了 `ftyp` 里面。
        wrong.push(0x00);
        assert!(split(&wrong).is_none());
    }

    #[test]
    fn reads_a_uuid_out_of_the_mov() {
        let mut video = b"...com.apple.quicktime.content.identifier..".to_vec();
        video.extend_from_slice(b"672FB079-402D-4E1E-AECE-67D388C64CE8");
        assert_eq!(
            content_identifier(&video).as_deref(),
            Some("672FB079-402D-4E1E-AECE-67D388C64CE8")
        );
    }

    /// 相机实况：视频里没有配对标识时补一个，而且补完能读回来（否则等于没写）。
    #[test]
    fn adds_an_identifier_to_a_moov_without_one() {
        let uuid = "58485A87-1AEA-41A5-B94D-630384319DA5";
        let mut video = Vec::new();
        video.extend_from_slice(&16u32.to_be_bytes());
        video.extend_from_slice(b"ftyp");
        video.extend_from_slice(b"qt  ");
        video.extend_from_slice(&0u32.to_be_bytes());
        video.extend_from_slice(&12u32.to_be_bytes());
        video.extend_from_slice(b"mdat");
        video.extend_from_slice(b"data");
        video.extend_from_slice(&8u32.to_be_bytes());
        video.extend_from_slice(b"moov");

        let out = with_identifier(&video, uuid).expect("moov without meta gets one");
        // 用的是真机那一份完整 meta（1008 字节），不是只写一个 identifier 的最小版。
        assert_eq!(out.len(), video.len() + 1008);
        assert_eq!(content_identifier(&out).as_deref(), Some(uuid));
        // moov 自己的 size 要跟着长（28 是 moov 的起点）。
        assert_eq!(
            u32::from_be_bytes([out[28], out[29], out[30], out[31]]),
            (8 + 1008) as u32
        );
    }

    /// 相机视频的真实布局：`ftyp, moov(带它自己的 meta), free, mdat`。标识要写进去，
    /// 而且 **moov 要挪到文件尾**：原地留一个同样长的 `free` 占位，mdat 一个字节不动、
    /// `co64` 的偏移原样有效。形状与 iPhone 来源的那份实况视频一致。
    #[test]
    fn moves_moov_to_the_tail_without_touching_mdat() {
        let uuid = "58485A87-1AEA-41A5-B94D-630384319DA5";
        let video = camera_movie(1004, true);
        let mdat_before = top_box(&video, b"mdat").expect("样本有 mdat").0;
        let offsets = chunk_offsets(&video);

        let out = with_identifier(&video, uuid).expect("相机视频要能写进标识");
        assert_eq!(content_identifier(&out).as_deref(), Some(uuid));
        assert_eq!(
            top_box(&out, b"mdat").expect("还在").0,
            mdat_before,
            "mdat 挪了，co64 里的绝对偏移就成了错的"
        );
        assert_eq!(chunk_offsets(&out), offsets, "偏移不用改");
        assert_eq!(
            out.windows(4).filter(|window| *window == b"meta").count(),
            1,
            "相机那份 meta 要整段换掉，不许留两份"
        );
        assert!(
            find(&out, b"11111111-2222-4333-8444-555555555555").is_none(),
            "模板里那条旧 UUID 不能留着"
        );
        let (moov_at, moov_size) = top_box(&out, b"moov").expect("有 moov");
        assert_eq!(moov_at + moov_size, out.len(), "moov 要挂在文件尾");
    }

    /// 没有 free 也一样：占位用的是 moov 自己的长度，与有没有 free 无关。
    #[test]
    fn relocating_moov_does_not_need_a_free_box() {
        let uuid = "58485A87-1AEA-41A5-B94D-630384319DA5";
        let video = camera_movie(0, false);
        let mdat_before = top_box(&video, b"mdat").expect("样本有 mdat").0;
        let offsets = chunk_offsets(&video);

        let out = with_identifier(&video, uuid).expect("没有 free 也要写成");
        assert_eq!(top_box(&out, b"mdat").expect("还在").0, mdat_before);
        assert_eq!(chunk_offsets(&out), offsets);
        let (moov_at, moov_size) = top_box(&out, b"moov").expect("有 moov");
        assert_eq!(moov_at + moov_size, out.len());
    }

    /// mdat 在 moov 前面时不用补偏移：往后追加不移动任何采样数据。
    #[test]
    fn appends_without_touching_offsets_when_mdat_comes_first() {
        let mut video = Vec::new();
        video.extend_from_slice(&16u32.to_be_bytes());
        video.extend_from_slice(b"ftyp");
        video.extend_from_slice(b"qt  ");
        video.extend_from_slice(&0u32.to_be_bytes());
        video.extend_from_slice(&12u32.to_be_bytes());
        video.extend_from_slice(b"mdat");
        video.extend_from_slice(b"data");
        video.extend_from_slice(&8u32.to_be_bytes());
        video.extend_from_slice(b"moov");
        assert!(with_identifier(&video, "58485A87-1AEA-41A5-B94D-630384319DA5").is_some());
    }

    /// 没有 EXIF 的图：**不造**。
    ///
    /// <p>旧行为是套一段 12 KB 的模板 EXIF，代价是把用户照片的机型、镜头、GPS 全换成
    /// 别人的（2026-12-02 实测反馈「机型被改了、镜头和地址没了」）。现在宁可这次发不成
    /// 实况，也不改他照片里的拍摄信息。
    #[test]
    fn refuses_to_fabricate_exif() {
        let jpeg = b"\xFF\xD8\xFF\xDA\x00\x02\x01\xFF\xD9".to_vec();
        assert!(with_makernote(&jpeg, "58485A87-1AEA-41A5-B94D-630384319DA5").is_none());
    }

    /// 转发场景：图片自己带着 Apple 的 MakerNote，原样不动。
    #[test]
    fn leaves_a_picture_that_already_has_one() {
        let mut jpeg = b"\xFF\xD8".to_vec();
        jpeg.extend_from_slice(b"Apple iOS");
        assert!(with_makernote(&jpeg, "58485A87-1AEA-41A5-B94D-630384319DA5").is_none());
    }

    /// 有 EXIF、但没有 ExifIFD（极端简化图）：同样不造。
    ///
    /// <p>补一条 `0x927C` 需要把 ExifIFD 搬到末尾，连 ExifIFD 都建不出来的时候，
    /// 能给的只有「一段别人的 EXIF」——那条路已经删掉了。
    #[test]
    fn refuses_when_there_is_no_exif_ifd_to_extend() {
        let source = camera_picture();
        assert!(with_makernote(&source, "58485A87-1AEA-41A5-B94D-630384319DA5").is_none());
    }

    /// 一张和相机输出同形的图：EXIF 里只有 `Orientation=1`，SOF0 里 3072×4096。
    fn camera_picture() -> Vec<u8> {
        let mut jpeg = b"\xFF\xD8".to_vec();
        let mut exif = b"Exif\x00\x00MM\x00\x2A\x00\x00\x00\x08".to_vec();
        exif.extend_from_slice(&1u16.to_be_bytes()); // IFD0 条目数
        exif.extend_from_slice(&0x0112u16.to_be_bytes());
        exif.extend_from_slice(&3u16.to_be_bytes()); // SHORT
        exif.extend_from_slice(&1u32.to_be_bytes()); // count
        exif.extend_from_slice(&[0x00, 0x01, 0x00, 0x00]); // 值 1
        exif.extend_from_slice(&0u32.to_be_bytes()); // 没有下一层 IFD
        jpeg.extend_from_slice(&[0xFF, 0xE1]);
        jpeg.extend_from_slice(&((exif.len() + 2) as u16).to_be_bytes());
        jpeg.extend_from_slice(&exif);
        // SOF0：精度 8、高 4096、宽 3072、三个分量。
        jpeg.extend_from_slice(&[0xFF, 0xC0, 0x00, 0x11, 0x08, 0x10, 0x00, 0x0C, 0x00, 0x03]);
        jpeg.extend_from_slice(&[0x01, 0x22, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01]);
        jpeg.extend_from_slice(&[0xFF, 0xDA, 0x00, 0x02, 0x01, 0xFF, 0xD9]);
        jpeg
    }

    #[test]
    fn no_identifier_is_not_an_error() {
        assert_eq!(content_identifier(b"no keys here"), None);
    }

    /// 调试用：把合成结果写到 `OPAIRDROP_LIVE_OUT`，用来和 Apple 原件逐项对比。
    ///
    /// 只在设了环境变量时跑，平时是一条被跳过的用例。
    #[test]
    /// 相机实况拆出来的视频**必须带上三条 mebx 轨**（2026-12-02 白屏排查用）。
    ///
    /// <p>`OPAIRDROP_LIVE_IN` 指向一张相机拍的实况；没设就跳过。
    #[test]
    fn camera_video_gets_the_mebx_tracks() {
        let Ok(src) = std::env::var("OPAIRDROP_LIVE_IN") else {
            return;
        };
        let bytes = std::fs::read(&src).expect("read the source");
        let live = split(&bytes).expect("it is a motion photo");
        assert!(
            live.video.windows(4).any(|w| w == b"mebx"),
            "没有 mebx 轨：iPhone 会当成普通视频（白屏）"
        );
        let tail = &live.video[live.video.len().saturating_sub(5000)..];
        assert!(tail.windows(4).any(|w| w == b"moov"), "moov 不在文件末尾");
    }

    fn dump_synthesis_for_comparison() {
        let (Ok(src), Ok(dst)) = (
            std::env::var("OPAIRDROP_LIVE_IN"),
            std::env::var("OPAIRDROP_LIVE_OUT"),
        ) else {
            return;
        };
        let bytes = std::fs::read(&src).expect("read the source");
        let live = split(&bytes).expect("it is a motion photo");
        std::fs::write(format!("{dst}.image"), &live.image).expect("write the image half");
        std::fs::write(format!("{dst}.video"), &live.video).expect("write the video half");
        eprintln!(
            "image={} video={} identifier={:?} timescale={} duration={}",
            live.image.len(),
            live.video.len(),
            live.identifier,
            live.timescale,
            live.duration
        );
    }
}
