# 实况照片：格式、判据与收发处理

2026-12-17 修订（补充 `Publish.tryBatchFastMove()` 按目录合并 `chown/chmod/chcon`（`450 → 54` forks）、4 线程并发 `prepare`/`commit`、`Listener` 异步收尾将 50 文件落盘总耗时由 `4,790 ms` 压至 `1,436 ms`，并收敛常规接收实况配对扫描日志；沿用 `QuickTimePcm` `lpcm` → AAC-LC、跨系统版本 MediaStore 扩展列回退与老款 iPhone `colr` 降级策略）。

**当前状态一句话**
- **接收**：iPhone 后置无损重封装、前置拍平与无 `ftyp`（`wide` 开头）MOV 自动补头均已落地，输出 ColorOS 17 相册与微信双兼容宽 `ftyp`（`major=isom, minor=512, compatible=[isom, iso2, avc1/hvc1, mp41]`）Motion Photo；`Publish.insert()` 自动识别并回退不支持的 Oplus MediaStore 扩展列，兼容不同系统版本落库；
- **发送**：干净单 `mdat` QuickTime（`ftyp=qt  `）+ 对齐时基与视频轨 ID 的单条 `still-image-time` `mebx` 轨 + 仅含 `content.identifier` 的干净 `moov/meta` + 标准 QuickTime `mp4a` v1 `wave` 音频头 + 保留静图 HDR GainMap；并通过 `/Discover` 能力表（`VTMaxDecodeLevel < 180`）对老款 A12 iPhone 的高像素 / 单关键帧 HLG 实况做 6 字节就地 `colr` 降级（BT.2020 HLG → BT.709），零转码消除长按透明，现代机型与常规分辨率实况完整保留 10-bit HLG HDR。

---

## 0. 一页速查

### 0.0 三端识别结构对照（2026-12-05 实机校准）

| 识别方 | 必须具备的结构 | 关键约束 |
| --- | --- | --- |
| **一加 ColorOS 17 系统相册** | 单文件 `[主图 JPEG][可选 GainMap JPEG][MP4]`；`APP1:Exif` 的 `UserComment(0x9286)` 以 `oplus_` 开头；`APP1:XMP` 含 `GCamera:MotionPhoto=1` + `OpCamera:OLivePhotoVersion=2` + `Container:Directory`（顺序 `Primary` → `GainMap` → `MotionPhoto`）；媒体库 `o_is_live_photo=1` | 无 GainMap 时必须删除 `APP2:MPF`；有 GainMap 时 MPF offset 与 XMP `GainMap Length` 必须严丝合缝 |
| **微信识别 ColorOS 17 实况** | 在上述 ColorOS 结构基础上增加三条硬门槛：① 嵌入视频必须是 **MP4** 且 `ftyp` 够宽（`major=isom, minor=512, compatible=[isom, iso2, avc1/hvc1, mp41]`）；② 封面 `Orientation ∈ {1,3,6,8}`（禁用 `5/7`）；③ `UserComment` 含 `oplus_` | 仅 `[isom, mp42]` 微信不认；`Orientation=5` 微信按 6 处理会偏 90° |
| **iPhone（iOS Photos）识别实况** | `.pvt` 目录三件：`xxx.JPG` + `xxx.MOV` + `metadata.plist`（**仅 1 个键** `PFVideoComplementMetadataVersionKey=1`）；图片 `EXIF MakerNote(0x927C)` 含 Apple 配对 UUID（tag `0x0011`），视频 `moov/meta` 含相同 `com.apple.quicktime.content.identifier`；视频为干净单 `mdat` `ftyp=qt  ` + 1 条 `still-image-time` `mebx` 轨（`tref/cdsc` 指向实际 `vide` 轨，时基与 `mvhd` 一致） | **严禁**照抄其他 iPhone 的 `live-photo-info` / `still-image-transform` / `video-orientation` 轨；`moov/meta` 严禁夹带模板 GPS/机型/日期 |

### 0.1 判据：这是不是实况、视频在哪、要不要拍平

| 问题 | 判据 | 可靠性 |
| --- | --- | --- |
| 是不是实况（接收，iPhone 对端） | **同目录 + 同 stem 的 `.MOV` 与图 + 该目录里有 `metadata.plist`**（三条同时成立） | 高（2026-12-02 起，见 §8.2） |
| 是不是实况（单文件，Android 式） | XMP 里有 `Container:Directory` 的 `MotionPhoto` 项，或 `GCamera:MicroVideo=1`，或 MPF `NumberOfImages ≥ 2` | 高（**尚未实现**，见 §5.5） |
| 视频在哪 | 按 §1.4 的阶梯逐级试（`Item:Length` → `MicroVideoOffset` → MPF 第二条目 → 尾部扫 `ftyp/moov`） | 高 |
| 增益图在哪 | XMP `Item:Semantic="GainMap"` 的 `Item:Length` | 高（仅国产 HDR 机型有） |
| 是不是前置（要拍平） | `EXIF Orientation ∈ {5,7}` **且** 视频 `tkhd` 矩阵 `det < 0` | 高（同时成立才动手；实现只支持 5，见 §6；**不看 `ftyp`、不看时长**） |
| 像素已镜像但元数据正常 | **无可靠判据** | —— |

### 0.2 四类实况收发处理矩阵与无损保真规则

| 类型 | 识别特征（只看几何与容器，不猜机型） | 收到本机（ColorOS + 微信） | 发往 iPhone（`.pvt`） |
| --- | --- | --- | --- |
| **iPhone 前置实况** | `.pvt` 成对；`EXIF Orientation ∈ {5,7}` **且** 视频 `tkhd` 矩阵 `det < 0` | 主图 + 增益图转置、`Orientation → 1`、重算 MPF；视频按逆矩阵重编码为正向 MP4（宽 `ftyp`） | 保留原图 EXIF/MakerNote 与正向视频，仅补干净 `still-image-time` + `content.identifier` |
| **iPhone 后置实况** | `.pvt` 成对；`Orientation ∈ {1,3,6,8}` 且 `tkhd det > 0` | 主图与增益图原样不动；MOV 无损重封装为 MP4（继承 `tkhd` 旋转角度，补宽 `ftyp`） | 已自带 Apple `mebx` 且 UUID 一致时**一字节不动**原样发回 |
| **非 iPhone 前置实况**（如一加相机） | 单文件 Motion Photo；`Orientation=1/6`、`tkhd det > 0`（像素已正向） | 不拍平；保留原图 + GainMap + 视频，补 `oplus_` 与宽 `ftyp` | 保留 `[主图 + GainMap]`（不丢 HDR），只切尾部 MP4；视频无损重组为单 `mdat` `qt` MOV + 1 条对齐时基的 `still-image-time` 轨 |
| **非 iPhone 后置实况**（如一加相机） | 单文件 Motion Photo；一加 13 实测 `hvc1` 10-bit BT.2020 HLG（`colr nclx 9/18/9`）+ 899 KB GainMap | 同上，保留原图 + GainMap + HDR 视频 | 同上（`qt` 容器原生支持 `hvc1` + HLG HDR，不重编码掉 HDR） |

**无损保真硬约束**：
- **位置（GPS）与镜头信息**：写 `oplus_` 与注入 `MakerNote(0x927C)` 均走字节级 EXIF 修改，禁用 `ExifInterface.saveAttributes()`，禁用整段 EXIF 模板；视频 `moov/meta` 只写 `content.identifier`，严禁携带模板的 `location.ISO6709 / make / model / creationdate`。
- **HDR / SDR**：发送静图时保留 `[主图 + GainMap]`（切到最后一个 EOI 而非主图 EOI），视频保留原始 `hvc1/avc1` 不重编码；现代 iPhone（`/Discover` 上报 `VTMaxDecodeLevel >= 180`）原样保留 `colr(nclx)` HLG HDR，仅老款硬件（`VTMaxDecodeLevel < 180`）收到高像素大图（`> 8 MB`）或单关键帧（`stss <= 1`）HLG 实况时就地改 6 字节 `colr` 为 BT.709（`1/1/1`），避免实况合成层渲染透明。

> 一句话原则：**内部统一表示，出口按目标平台重构**。不要「收到什么就原样落什么，发的时候再猜」。

---

## 1. 实况是什么

### 1.1 抽象（代码里应该只有一个模型）

```
LivePhoto {
  still   : JPEG          主图，可能带 MPF（第二张是增益图或缩略图）
  gains   : JPEG[]        0~2 张 HDR 增益图（ProXDR / Ultra HDR）
  video   : MP4 | MOV     时长 1.5~3 s
  pairing : UUID          图与视频的配对标识
  at      : 时间戳        静帧在视频中的位置（presentation timestamp）
  pose    : 变换          { orientation, mirrored }
}
```

各家的区别只在**「怎么从一堆字节里切出这四样」**与**「怎么把这四样写回去」**，
中间的图像处理是同一套。

### 1.2 Apple（iPhone）

```
ftyp/qt · wide · mdat
moov
 ├ mvhd
 ├ trak  vide (avc1)
 ├ trak  soun (lpcm)
 ├ trak  meta (mebx)   ←┐
 ├ trak  meta (mebx)   ←┼─ 三条 mebx 定时元数据轨
 ├ trak  meta (mebx)   ←┘
 └ meta                ← 键名表（keys / ilst）
```

**关键**：`com.apple.quicktime.still-image-time` 与 `com.apple.quicktime.content.identifier`
**都是 mebx 轨里的样本**，字符串就在 `mdat` 内，不是普通的 moov/meta 项。

- 播放只需要「配对 UUID + 可解码视频」；
- **导出需要 `still-image-time` 指出静帧在哪一帧**。

我们只往 moov/meta 写了一个 `content.identifier`（`crates/ffi/src/livephoto.rs` 的
`with_identifier`），**没有任何 mebx 轨，也没有 still-image-time** —— 这就是「能播放、不能导出」的原因。

**参考样本**：`.work/tmp/live/apple.mov`（从 iPhone 15 Pro 实况里剥出的真 QuickTime，
4,150,780 字节，三条 mebx 轨齐全）。**造的时候直接复用它，不要从零拼 box。**

**音轨注意（2026-12-11 实机修复）**：iPhone 实况伴随 MOV 的 `soun` 轨常为 QuickTime v2
未压缩线性 PCM（`lpcm`，48 kHz 单声道 16-bit LE），Android `MediaExtractor` 不识别该
sample description，会将其报成 `application/octet-stream`；即便识别为 `audio/raw`，
`MediaMuxer` 的 MP4 输出也只接受 AAC。因此在 `MotionPhoto.remuxToMp4()`（后置重封装）与
`VideoMirror.transcode()`（前置翻转）中，若 `MediaExtractor` 未发现可直通的 AAC 音轨，
会自动回退至 `QuickTimePcm.tryEncode()` 纯字节解析 `lpcm`/`sowt`/`twos`/`in24`/`in32`/
`fl32`/`raw ` 并通过 `MediaCodec` 编码为 AAC-LC（128 kbps）混流进 MP4，确保相册播放保留原声。

### 1.3 Android / 通用 Motion Photo

```
JPEG (SOI ... EOI)
 ├ APP1 Exif
 ├ APP1 XMP  ← Container:Directory 在这里，逐项声明图/增益图/视频的 offset+length
 ├ APP2 MPF  ← 第二张图的入口
 └ ...
MP4 (ftyp ...)   ← 直接接在 EOI 后面
```

两代写法：

| 代 | 标记 | 视频位置怎么算 |
| --- | --- | --- |
| v1（Pixel 早期） | `GCamera:MicroVideo=1`、`GCamera:MicroVideoOffset` | **从文件末尾往前数**偏移 |
| v2（CIPA DC-007，主流） | `Container:Directory` + `Item:Semantic="MotionPhoto"` + `Item:Length` + `MotionPhotoPresentationTimestampUs` | 各类目顺序排列，按 `Item:Length` 依次切 |

有些机型把视频长度写进 MPF 第二条目而不是 XMP —— 两种都要认。

### 1.4 定位视频的阶梯（按顺序试，命中即停）

```
1. XMP Container:Directory → Item:Semantic="MotionPhoto" 的 Length   ← 最规范
2. XMP GCamera:MicroVideoOffset（从末尾倒数）
3. MPF 第二条目的 offset+length（相对 MPF TIFF 头，见 §9）
4. 尾部扫描：最后 64 MiB 里找 ftyp，且其后有 moov
5. 厂商私有段：SEFH/SEFT（三星）、OpCamera（OPPO）
```

第 4 步是兜底，代价是要扫一段字节，但**它不依赖任何元数据**——元数据写坏的样本只能靠它。

---

## 2. 镜像：从哪来、怎么判、怎么修

### 2.1 三个来源，处理方式完全不同

| 来源 | 表现 | 正确做法 |
| --- | --- | --- |
| **元数据标记镜像**（iPhone 前置） | `Orientation=5/7`，视频矩阵 `det<0` | **拍平**：`Orientation 5→6`、矩阵反射分量取反，像素不动 |
| **像素已镜像、元数据正常** | `Orientation=1`、矩阵恒等、`ftyp isom` | 只能**翻像素**（无标记可改） |
| **Android 前置** | 多数 `Orientation=1/6` 且**本来就不镜像** | **不动**（动了就反了） |

三者方向互斥。混为一谈会得到「翻转两次」——画面还是反的。

### 2.2 判据矩阵（2026-12-01 实测，四张样本）

| 样本 | EXIF Orientation | 视频矩阵行列式 | ftyp | 结论 |
| --- | --- | --- | --- | --- |
| `IMG_1793` | **5** | **< 0（镜像）** | `qt  ` | 前置，需拍平 |
| `IMG_0481`（15 Pro 前置） | **5** | **< 0（镜像）** | `qt  ` | 前置，需拍平 |
| `IMG_0202`（15 Pro 后置） | 6 | > 0（旋转） | `qt  ` | 后置，不该动 |
| `IMG_20261201_023335`（fixed8 底稿） | 1 | **恒等** | `isom` | **异类**，见 §2.3 |

**两个指示同时成立**才动手：`Orientation ∈ {5,7}` 且 `det < 0`。前两张满足，后置那张两条都不满足。

**冲突时以矩阵为准**：`Orientation` 只是封面的说法，矩阵才是视频的真相。

### 2.3 fixed8 的底稿不满足这个判据——不要把它的经验外推

`IMG_20261201_023335` 是 `Orientation=1` + 恒等矩阵 + `ftyp isom`，与另外三张的 `qt  ` 品牌都不同。
它的镜像**已经烧进像素、元数据上没有任何标记**，所以：

- fixed8 的输入是「像素已镜像、元数据显示正常」→ 要**翻转像素**
- 判据命中的输入是「像素未镜像、元数据标记为镜像」→ 要**把元数据拍平**

两者方向相反，不能共用一条代码路径。

| 输入 | 判据 | 处理（代码里实际是什么） |
| --- | --- | --- |
| 真 iPhone 前置（Ori∈{5,7} + det<0） | 可靠 | **像素转置 + `Orientation → 1`**（`MirrorCover.flattenFront`），不是改元数据 |
| 像素已镜像但元数据正常（Ori=1 + 恒等） | **不可靠** | 水平翻转像素（`MirrorCover.mirror`）——**这条路径没接线** |

**两条路是两种不同的几何变换**，不能互换：

```
Orientation=5 → 需要的变换是「转置」（rotate 90 + mirror 的合成，等价于沿主对角线翻）
Orientation=1 且像素已镜像 → 需要的变换是「左右翻转」（hflip）
```

`flattenFront` 做的是**转置**（`Matrix{0,1,0, 1,0,0, 0,0,1}`），随后把 `Orientation` 写 1、
并同步改写 `ImageWidth/ImageLength` 与 `PixelXDimension/YDimension`（尺寸对调）。
**不要以为它只是把 `5` 改成 `6`**——`6` 不含镜像，改标签修不好（见 §2.4）。

### 2.4 为什么「只改元数据」修不好（微信场景）

EXIF 八种取向里**微信只认 1/3/6/8**，遇 5 当 6 处理 → 偏 90°。改 `5→6` 只是换了说法，
像素没有真的镜像；视频镜像更必须重编码。所以「让微信正常」和「让相册正常」是两件事，
要分别验证。

### 2.5 增益图（ProXDR）也必须一起翻

fixed8 只翻了主图、**增益图整块照搬**，结果 ProXDR 光效仍朝反方向。**两张图都要翻。**

- 增益图**自己也是完整 JPEG**：自带 `JFIF / Exif / XMP / ICC(iso:ts:21496) / MPF(B000="0100")`；
- 它的 XMP 是 `hdrgm:` 那组（`GainMapMin/Max`、`Gamma`、`OffsetSDR/HDR`、`OplusScale`），
  **没有任何空间映射字段**（无 offset / crop / 尺寸），所以**翻像素即可，不必改元数据**；
- 增益图的 Exif 里**没有 Orientation 标签**，主图是 `1` —— 也不需要用朝向标签表达镜像。

两个必须跟着改的长度 / 偏移：

| 项 | 为什么 |
| --- | --- |
| 主图 MPF entry1 offset | 增益图重编码后长度变了，起点跟着变（新样本 `2271457`） |
| XMP `Item:Semantic="GainMap" Item:Length` | 必须等于**新的**增益图长度（`210208 → 270336`）；留着旧值就是「声明与字节不符」，正是 fixed6 缩略图串图的成因 |

校验判据（离线，已全部通过）：

```
图像部分 SOI 2 个  [0, 2274596]
MPF entry1 offset 2271457 -> 2274596，该处 ffd8
主图 (2316,3088) 可解码    增益图 (1158,1544) 可解码
XMP GainMap 270336 / 实际 270336
增益图 vs 旧增益图的水平镜像：灰度差 0.05（翻对了）
```

> **不要用「增益图与主图的相关度」判断方向。** 增益图不是预览图，像素本来就不与主图相关
> （fixed8 与 fixed9 上这组数字完全相同，55.11 / 43.63），那个指标无效。
> 正确判据是「新增益图 == 旧增益图的镜像」。

### 2.6 镜像矩阵这条路已被证伪

改 `tkhd` 矩阵的 `a` 为 `-65536`（水平镜像）**无效**：ffprobe 把它读成 `rotation=-180`，
播放器不按反射矩阵做镜像。**必须真的翻转像素。**

---

## 3. 接收：iPhone 实况怎么处理

**目标**：落到本机后，相册 + 微信 + 小红书 + 抖音都能显示封面并播放。

### 3.1 步骤

```
1. 切分：XMP Container:Directory 逐项切出
         - Item:Semantic="MotionPhoto" → 视频
         - Item:Semantic="GainMap"     → 增益图
         - 其余                        → 主图（可能带 MPF）
2. 判前置：Orientation ∈ {5,7} 且 视频 tkhd det<0
3. 坐标拍平（仅当前置）
   a. 主图：按 Orientation 做「旋转 + 翻转」得到正向像素，Orientation 改写为 6（或 1）
   b. 增益图：同一套几何变换，像素照翻，元数据不动
   c. 视频：按逆矩阵重编码（MediaCodec + OpenGL，见 §8）
4. 容器归一化：视频 V→ MP4（`+faststart`），`ftyp` 写成
   `major=isom, minor=512, compatible=[isom, iso2, avc1, mp41]`
5. 重算三处：主图 MPF entry1 offset、XMP 各项 Item:Length、视频尾部起点
6. 落盘 + 通知媒体库
```

### 3.2 三个易错点

1. **`ftyp` 的 `compatible` 不能只有 `isom/mp42`**。实测「微信不显示」的样本是
   `size=24 minor=0 compatible=[isom,mp42]`，而四家全通的样本是
   `size=32 minor=512 compatible=[isom,iso2,avc1,mp41]`。品牌够宽是硬条件（见 §7.3）。
2. **增益图重编码会改长度**，两处声明必须同步改，否则缩略图串图。
3. **视频必须重封装成 MP4**。QuickTime MOV 能让相册/抖音/小红书播，**微信不行**。
4. **重封装会把 `tkhd` 矩阵重建成恒等**——方向丢在这里，不在别处。

   iPhone 后置实况的视频是横着录的，靠 `tkhd` 矩阵站直（真机样本 `apple.mov`：
   `rotation=90, 1920×1440`）。用 `MediaExtractor` + `MediaMuxer` 换容器时，
   `MediaMuxer` 只写自己算出来的矩阵，**源里的旋转一律不继承**，于是落地后：
   封面 `Orientation=6` 是正的，视频却横着——播放器不转，用户看到的就是
   「视频需要顺时针转 90°」（2026-12-02 13:14 现场：封面 Ori=6，嵌入视频
   `a=1 b=0 c=0 d=1`）。

   修法：重封装前从源字节读 `tkhd` 矩阵算角度，**在 `muxer.start()` 之前**
   调 `muxer.setOrientationHint(degrees)`。这句晚了就没用。

### 3.3 这条路径的实际覆盖面（2026-12-02 复核代码）

拍照平只在一条路径上生效：**成对的 `.mov` + 图片**（`MotionPhoto.pairs` 按同 stem 配对，
视频扩展名**只认 `.mov`**）。因此：

| 输入形态 | 走哪条路 | 结果 |
| --- | --- | --- |
| iPhone 实况包（`.pvt` 目录：JPG + MOV + metadata.plist） | 配对 → 前置判定 → 拍平 / 重封装 | ✅ 真机验过（`IMG_8755` 拍平、`IMG_8757` 重封装） |
| iPhone 给的是 `.mp4` 而不是 `.mov` | **配不上对**（`pairs()` 不认 mp4） | 图、视频各落一份，不合成、不判前置 |
| Android / 单文件 Motion Photo（视频已嵌在 JPEG 尾部） | 配对为空 → 走普通落库 | **完全不处理**：不判前置、不补 `o_is_live_photo` 列 |

`isom` + Ori=1 + 恒等矩阵那一类（像素已镜像）**没有判据**，而它和「真后置」在元数据上
长得一模一样。所以触发方式必须由用户决定，见 §6。

### 3.4 四种输入的现状（2026-12-02 按代码逐分支核对）

代码里**没有「iPhone / 非 iPhone」这个维度**，只有「成不成对」与「Ori + 矩阵」。
把它摊成四格，实际行为是这样：

| 输入 | 判据命中 | 图像 | 视频 | `o_is_live_photo` |
| --- | --- | --- | --- | --- |
| iPhone 前置 | Ori=5 且 det<0 | **转置 + Ori→1** | 逆矩阵重编码 | ✅ |
| iPhone 后置 | 不命中 | 原样（不碰字节） | MOV→MP4 重封装 | ✅ |
| 非 iPhone 前置（成对 .mov） | 视 Ori 而定，见 §5.4 | 一般不动 | 一般不动（已 MP4） | ✅ |
| 非 iPhone 后置（成对 .mov） | 不命中 | 原样 | 原样 | ✅ |
| 任何单文件 Motion Photo | 配不上对，不进这条路径 | 原样 | 原样（已内嵌） | ❌ **不标** |

也就是说：**「iPhone 前置 vs iPhone 后置」是真正分开处理的**；**「非 iPhone 前置 vs 后置」
在代码里没有分开**——两者都走「不动」这条路。见 §5.4 与 §5.5。

---

### 3.5 接收侧三处「声明必须等于字节」（2026-12-02 全部真机验证过）

这三处的共同点：文件里有个**声明**说「后面还有这么多字节」，而**实际字节**并不支持它。
按声明去处理，就会把一个完整的东西处理坏，而且坏得很隐蔽（照片能开、播放器不报错）。

| # | 声明 | 实际 | 后果 | 现在的做法 |
| --- | --- | --- | --- | --- |
| 1 | MPF 说第二张图（增益图）206,062 字节 | EOI 之后一个字节都没有 | 按声明切图 → 切点落进主图 → `ExifInterface` 报「JPEG 缺少 EOI」→ `oplus_` 没写上 → 微信不显示实况 | `MotionPhoto.primaryEnd()` 只认 EOI；`gainMapLength()` = 真实剩余字节 |
| 2 | XMP 里有 `Item:Semantic="GainMap"` 项 | 增益图不存在 | 合成时又写了一条不存在的声明 | 同上，长度按真实字节算；为 0 就不写这一项 |
| 3 | MPF 说「两张图」，第二张在偏移 X | X 正好是视频起点 | 播放器按 MPF 取「第二张图」→ 拿到视频前 206 KB 当 JPEG → 「显示实况但播不动」 | 没有增益图时**整段丢掉 MPF**（`make()` 里 `gainLength == 0 && isMpf(...)` 跳过） |

**为什么是间歇性的**：第 1 条踩不踩到，取决于 MPF 那条声明与真实字节差多少。`IMG_0539` 那次
切点落进主图、`ExifInterface` 抛异常、原字节被留下，于是 `oplus_` 没写但镜头信息还在；
`IMG_0540` 那次切点刚好没抛，重写成功，`LensModel` 反而被 `ExifInterface` 丢了。同一段代码，
两个不一样的结果——所以不要用「上一次是好的」来推断这一次。

**写 `oplus_` 不要用 `ExifInterface.saveAttributes()`**：它重写 JPEG 时只往回写自己那张标签
清单，`LensModel(0xA434)`、`LensMake`、`LensSerialNumber` 都会被静默丢掉。现在走 `ExifTag`：
只重建 EXIF 段，把 `ExifIFD` 搬到 TIFF 末尾补/换一条 `0x9286`，其余标签逐字节不动。

### 3.6 `.pvt` 的 200 必须由解码线程发出（2026-12-02 21:5x，`32311a5`）

收 `.pvt` 走的还是同一条 `/Upload`，但它的结束方式和一张照片不同：**iPhone 送完正文后
既不发 0 长度终止块，也不关连接**——它停在原地等我们的 `200`。

原来的顺序是 `decode_behind(正文) → 返回 → send(200)`。`decode_behind` 要等读线程退出
才能返回，而读线程正卡在 `socketRead0` 等一个永远不来的结尾，于是 `200` 一直发不出去；
4.7 秒后对端自己超时 abort，我们才被叫醒，把一份已经完整落盘的归档判成
「传输在中途被中断，已收到 6.9 MiB，没有存下」。

那次 `recv-debug.txt` 写得很清楚（文件时间 19:30:59.32，正是解完的时刻）：

```
total_bytes=Some(7198154)  read=7193862  elapsed_ms=13704
outcome=ok names=6 bytes=7200241
```

**现在的分工**：`Server::upload` 把 `output` 交给解码线程，解码线程拿到
`receiver.upload` 的 `Ok` 之后**当场写 200**；主线程不再重写（`answered` 为真就跳过），
并且 200 已经发出之后读侧再出什么事都不影响这次的结果——文件在盘上才是结果。

判据不要写成「字节数到齐」：`.pvt` 的 `TotalBytes`(7,198,154) 比线上字节(7,193,862) 大、
比解出来的 payload(7,200,241) 小，三个数各不相同，它只是发送端自己的账。唯一可靠的
「归档完整」是 `inbox` 见过 cpio 的结束标记之后返回的那个 `Ok`。

连带的一条：读写从此**可以**同时发生（解码线程写 200 时读线程还在读），所以
`jni::read_connection` / `write_connection` 按字段投影（读只借 `reader`、写只借 `sink`），
**不要再回到先造 `&mut Connection` 再取字段的写法**。

### 3.7 前置实况可能只有一张图，也就没有 MPF（2026-12-02 22:43，`e487824`）

`IMG_0518.JPG` 是一张 iPhone **前置**实况的静图：Orientation=5、视频带反射矩阵，但**没有
增益图、也没有 MPF**——`grep MPF` 零命中，主图 EOI 就是文件尾。

`flattenFront` 当时一进门就 `parseFront` 找 APP2 的 `MPF\0`，于是：

```
实况配对输入：names=[IMG_0518.pvt, IMG_0518.pvt/IMG_0518.JPG, IMG_0518.pvt/._IMG_0518.JPG,
              IMG_0518.pvt/IMG_0518.MOV, IMG_0518.pvt/metadata.plist, ._IMG_0518.pvt]
              -> pairs={IMG_0518.pvt/IMG_0518.MOV=IMG_0518.pvt/IMG_0518.JPG}
Motion Photo 合成失败，图按原图落库：java.io.IOException: MPF 缺失
```

配对是对的，合成在拍平这一步就死了，异常抛回 `Publish` 之后按失败回退成「照片 + 一个 MOV」。

**现在的判据**：先看主图 EOI 是否就是文件尾。

| 结构 | 走哪条 | 做什么 |
| --- | --- | --- |
| EOI 之后还有字节 | `parseFront` + `rebuildFront` | 两张图（或八张图）逐张转置，MPF 的偏移与长度按新字节重算 |
| EOI 就是文件尾 | `rebuildSingle` | 只转置主图；APP 段（EXIF/ICC/XMP）照抄，`patchFrontExif` 把 Orientation 归一、尺寸换成 SOF 那份；**不碰 MPF** |

两条路共用 `patchFrontExif`，所以「方向与尺寸」只有一处改写逻辑。

**顺带放宽**：EXIF 的 `ImageWidth/ImageLength`(0x0100/0x0101) 与 `PixelX/YDimension`
(0xA002/0xA003) 允许 SHORT 也允许 LONG。原来只认 LONG，遇到 SHORT 一样会把配好的实况
拆散；认不出类型就跳过——尺寸的真值是 SOF，EXIF 里那两条只是给查看器看的。

真机结果：`前置实况已拍平` → `实况照片已合成`（4576 KiB，视频 2965 ms 1440×1920），
媒体库 `o_is_live_photo=1`，没有独立 MOV 落库。

## 4. 发送：iPhone 实况怎么处理

**目标**：iPhone 认这是实况，并且**能再发回去**（导出）。

### 4.1 步骤（2026-12-02 已真机验证通过）

```
1. 拆：XMP 的 MotionPhoto 长度定出视频起点，图片只到主图 EOI
2. 视频改品牌：ftyp → qt  （原地改 4 字节，不动任何偏移）
3. 视频补三条 mebx trak + meta：livephoto_meta::attach
4. 配对标识：图片 MakerNote 的 0x0011 优先，视频按它写
5. 组目录：<name>.pvt/ 下 image + .MOV + metadata.plist
```

### 4.2 三条「和苹果不一样就不被认」的硬判据

这三条都是 2026-12-02 实测出来的，每条都单独造成过「iPhone 只收到一个文件」。

| # | 判据 | 苹果的 | 我们曾经的 |
| --- | --- | --- | --- |
| 1 | `metadata.plist` 只有一个键 | 256 B，`PFVideoComplementMetadataVersionKey=1` | **610 B，还写了 `PairidIdentifier` 与 `TimingInfo`** |
| 2 | 视频**已经是苹果的**就一个字节都别动 | — | 读不到 mebx 里的标识 → 补一个新 meta，5,024,726 → 5,040,377 |
| 3 | box 链必须走到文件尾，不留杂数据 | `ftyp · wide · mdat · moov`，剩余 0 | 新 mdat/moov 接在**杂数据之后**，链中间多出 137~1449 字节垃圾 |

第 2 条的根因值得记：Apple 把 `content.identifier` 存在 **mebx 轨的样本数据**里（键名在 moov 的 `keys`，值在 mdat），只在键名之后 512 字节内找值必然读不到。判据换成「**视频字节里出现过图片那个 UUID**」即可——一致就别碰。

第 3 条的根因同样具体：相机视频尾巴上挂着私有 `comm` box 之后剩下的 137 字节（后置）或 `moov` 之后的 1449 字节（前置）。新 mdat 接在 `video.len()` 后面，顺序解析的播放器走到杂数据就停，永远看不到追加的 moov。**改成接在最后一个完整 box 之后**，并把 `mdat` 的 64 位长度（`size==1` + largesize）一并处理。

验证方式（不用肉眼）：

```
video.mov 顶层 box 逐个走完 → 剩 0 字节才算过
mebx 出现 3 次、content.identifier 1 次、still-image-time 1 次
metadata.plist 与 apple-metadata.plist 逐字节相同
```

### 4.3 MakerNote 的差距（次要）

Apple 原件的 MakerNote 有 53 个标签，我们搬的那段（`apple_makernote.bin`，1455 B）只有 38 个：

```
Apple 有、我们缺：001D 0030 0038 0039 003A 003D 003F 0040 0042 0043 0044 0045 0046
                  0048 0049 0052 0055 0058 005E 0060
我们有、Apple 没有：000C 000D 0010 0028 004F
```

配对用的 `0011` 两边都有，所以不影响配对；是否影响导出**未验证**，优先级低于上面的三条判据。

**模板已整段删除**（2026-12-02）：原来缺 EXIF 或缺 `0x927C` 时会套一整段 12 KB 的 iPhone EXIF，把用户的机型、镜头、GPS 全顶掉。现在的规矩是——有 `0x927C` 就只换它的值，没有就把 ExifIFD 搬到 TIFF 末尾补一项，**连 ExifIFD 都没有就不改**（这次发不成实况，但照片是他拍的那张）。

---

### 4.4 已定位与修复：相机实况在 iPhone 上「白屏 / 长按完全透明」（2026-12-05 实锤）

**现象**：一加相机拍的前置/后置实况发到 iPhone，**能识别成实况、长按播放时画面完全透明（白屏）**；再从 iPhone 发回本机却能正常播放。

**2026-12-05 逐字节对比 `IMG20261205145641.jpg` 与 `apple.mov` 实锤的四大根因**：

1. **强行嫁接了 iPhone 15 Pro 的防抖与变换 `mebx` 轨**：旧模板 `livephoto_meta.bin` 把 iPhone 15 Pro（1920×1440）的 `trak 3`（`video-orientation`）、`trak 4`（`live-photo-info` 逐帧防抖数据）以及 `trak 5` 里的 `live-photo-still-image-transform`（3×3 单应性矩阵）整块塞进了一加（1296×1728）视频。iOS 相册长按走实况防抖管线时渲染失败变透明；发回 Android 时播放器忽略这些 Apple `mebx` 轨直接解 `hvc1`，所以反而能播。
2. **`tref/cdsc` 指向了音频轨**：模板三条 `mebx` 轨的 `tref` 写死指向 `track_ID=1`。iPhone 里 `id=1` 是 `vide`，但一加相机视频里 **`id=1` 是 `soun`（`mp4a`），`id=2` 才是 `vide`（`hvc1`）**。
3. **`mvhd.timescale` 16.7× 错位**：模板按 `ts=600` 写死 `tkhd/elst`（`1328` / `832`），塞进一加 `ts=10000` 后时间缩水到 `0.083 s`，且未读取 XMP 真实的 `MotionPhotoPresentationTimestampUs`。
4. **容器脏 + 元数据污染 + 截断 GainMap**：旧产物为 `ftyp(mp42) · free · free · mdat · comm(792 KB OPPO 私有段) · mdat(mebx) · moov`（双 `mdat` + 私有 `comm`），模板 `moov/meta` 还夹带了原拍摄者的 `location.ISO6709 / make / model / creationdate`；且 `livephoto.rs` 切图只切到主图 EOI，丢掉了 899 KB 的 HDR GainMap。

**重构方案（`livephoto_meta.rs` + `livephoto.rs`）**：
- 放弃 `livephoto_meta.bin` 静态模板，动态按目标视频自身的 `mvhd.timescale`、实际 `vide track_ID` 与 `MotionPhotoPresentationTimestampUs` 生成 **1 条纯 `still-image-time` `mebx` 轨**（9 字节样本）+ **仅含 `content.identifier` 的干净 `moov/meta`**；
- 重建为标准单 `mdat` QuickTime：`ftyp(qt  ) · wide · mdat(原样本 + 9 B still-image-time) · moov`（`vide` 在前、`soun` 在后、丢弃 `comm`/`free`、精确重算所有 `stco`/`co64`）；
- 静图保留 `[主图 + GainMap]`（切到视频前最后一个 EOI，保留 ProXDR / Ultra HDR GainMap 与完整 EXIF）。

### 4.5 补轨时必须重排轨号（已修）

`livephoto_meta::attach` 原来把模板里三条 mebx 轨按固定 3/4/5 塞进去，而相机视频只有 2 条轨、
`mvhd.next_track_ID = 3`。规范要求 `next_track_ID` 大于所有轨号，AVFoundation 比 ffmpeg 严格，
这种不一致会让它丢轨。现在改成：先取源视频最大轨号 `base_id`，模板轨排成 `base_id+1…`，
最后把 `next_track_ID` 写成 `base_id+n+1`。

**踩到的坑**：`child()` 在一串**子 box 拼接**里从 0 扫描是对的，但传进去的是**完整 `trak` box**，
从 0 会先读到 `trak` 自己的头、`at += size` 直接越界退出，于是永远找不到 `tkhd`，
`attach()` 整体返回 `None` —— 表现为日志里 `mebx=false`、iPhone 那边连实况都不认。
现在 `child(bytes, from, kind)` 显式带起点：子 box 串传 0，完整 box 传 8。

## 5. 非 iPhone 实况

### 5.1 家族与现状

| 家族 | 视频定位 | 增益图 | 已实测 |
| --- | --- | --- | --- |
| Google / Pixel（v1） | `GCamera:MicroVideoOffset`（末尾倒数） | 无 | ✗ |
| 通用 CIPA / Android 13+ | `Container:Directory` + `MotionPhoto` | Ultra HDR 的 `Item:Semantic="GainMap"` | 部分 |
| OPPO / 一加 | `Container:Directory` + `OpCamera` 段 | ✅ 有，`hdrgm:` + `OplusScale` | ✅ 本机样本 |
| 小米 / 华为 | 多为 MPF 第二条目或私有尾部 | 有（各家写法不同） | ✗ |
| 三星 | `SEFH` / `SEFT` 私有段 | 无 | ✗ |
| 大疆 | App 导出，产物多是 Apple 兼容（`qt` + `content.identifier`）或独立 MP4 | 无 | ✗ |

> 标 ✗ 的**不要凭印象写分支**。先按 §1.4 的阶梯走，能命中就不需要机型特判；
> 命中不了再收样本补。

### 5.2 接收（非 iPhone 进本机）

与 §3 同一条流水线，只有两处不同：

1. **视频本来就是 MP4**，第 4 步只做品牌统一（`isom` + 宽 `compatible`），不必重封装；
2. **前置判定按 §5.4** —— Android 前置**多数不需要拍平**，判据命中才动。

落盘格式选 **Android Motion Photo（`Container:Directory`）**，不要统一改写成 Apple 的 `qt`：
本机相册原生支持前者，改成 `qt` 反而要额外解析。

### 5.3 发送（非 iPhone 出去）

按**目标设备**分叉，不是按来源分叉：

| 目标 | 输出结构 |
| --- | --- |
| iPhone | Apple 结构：JPEG + `qt` MOV（3 条 mebx 轨 + `still-image-time` + 配对 UUID）+ `Orientation` 1/6 |
| Android | `Container:Directory` + MP4；`Item:Length` 与实际字节一致 |
| 未知 / 走系统分享 | 保留原始结构，只做「品牌 + 长度」的一致性修复（最小改动，风险最低） |

**跨平台必须先归一化**：先得到「无变换图 + MP4 视频 + 配对 ID」，再按目标重构。
直接在原结构上打补丁，会在「OPPO → iPhone」这种路径上同时踩两套元数据的坑。

### 5.4 前置 / 后置：Android 与 iPhone 不一样

这是最容易搞错的一处：

| 来源 | 落盘像素 | `Orientation` | 该不该动 |
| --- | --- | --- | --- |
| iPhone 前置 | 未镜像 | **5 / 7** | 转置 + Ori→1 |
| iPhone 后置 | 未镜像 | 6 / 8 | 不动 |
| Android 原生相机前置 | **未镜像** | 1 / 6 | **不动** |
| Android 部分 ROM / 第三方相机自拍 | **已镜像** | 1 | 无标记，判不出来 |
| Android 后置 | 未镜像 | 6 / 8 | 不动 |

结论：
- **iPhone 前置靠元数据判，Android 前置基本不用管**；
- 「Android 自拍已镜像但 Ori=1」这一类**没有可靠判据**，只能靠用户开关（与 §2.3 第二条同一类问题）；
- 不要用机型 + 焦距白名单（换机就失效，同一机型前后置焦距可能写成同值）。

### 5.5 非 iPhone 的前置/后置，现在的代码什么都没做

**必须说清楚**：§5.4 是「应该怎么判」的模型，不是现状。现状是——

| 环节 | 现状 |
| --- | --- |
| 单文件 Motion Photo 的识别 | ❌ 没有。`MotionPhoto.pairs()` 只按「同 stem 的 `.mov` + 图」配对，单文件永远配不上 |
| 单文件实况的 `o_is_live_photo` 列 | ❌ 不写，相册不显示实况角标 |
| 成对 `.mov` 的 Android 前置 | ⚠️ 走通用判据：Ori∈{5,7} 且 det<0 才拍平，否则不动 |
| Android 的 MP4 视频 | ⚠️ `pairs()` 不认 `.mp4`，配不上对 → 图和视频各落一份 |

要补的最小改动（按顺序）：

```
1. pairs() 的视频扩展名加上 mp4 / m4v          ← 一行，先让 Android 互传能配对
2. 落库前嗅探「图自己是不是已经带视频」          ← Container:Directory 有 MotionPhoto 项
   → 命中则跳过合成、只补 o_is_live_photo 与 o_video_* 列
3. 前置判定保持现有几何判据，不加机型分支
```

第 2 步是关键：**Android 实况进来时视频已经嵌在 JPEG 尾部**，再做一次 `MotionPhoto.make`
等于嵌第二份视频，文件会变大、XMP 会冲突。

---

## 6. 拍平判定与触发方式（需要决定）

判定逻辑（与代码一致，见 `MirrorCover.looksLikeFrontCamera`）：

```
needFlatten = (orientation ∈ {5,7}) && (videoTkhdMatrix.det < 0)
```

两个证据**必须同时成立**：只有 Ori=5 而没有镜像矩阵，说明像素本来就是正的；
只有镜像矩阵而没有 Ori 标记，说明元数据不可信。

**注意一处代码与判据不齐**：判定放行 `{5,7}`，但 `flattenFront`/`parseFront` 只接受
`Orientation == 5`。Ori=7 会抛 `IOException`，合成整段回退成「图 + mov 两个文件」。
要支持 7，得在 `transposeJpeg` 里换成反对角线矩阵，不是改判据。

**没有 `ftyp` 条件**。`isom` 品牌上出现的「Ori=1 + 恒等矩阵」是另一类（像素已镜像），
它连判据都命不中，因此不会被误拍平——不需要再加品牌闸门。

触发方式仍要用户选：

### 选项 A：显式开关（推荐）

接收设置里加「前置实况自动翻转」，默认关。开启后对满足上述判据的实况执行拍平。

- 优点：不猜、不会误伤后置；行为可预期
- 缺点：需要用户知情并主动开启

### 选项 B：按机型 + 焦距白名单

只对「Apple + 焦距 2.69mm」这类组合生效。

- 优点：接近自动
- 缺点：白名单永远不全；同一机型前后置焦距可能同值

### 选项 C：只提供手动处理

接收保持原样，需要时对单张触发。

- 优点：零误伤
- 缺点：不是「自动适配」

---

## 7. 验收基准与现状

### 7.1 mirror-fixed8 做了什么（2026-12-01 真机通过）

以 iPhone 15 Pro 前置实况 `IMG_20261201_023335.JPG` 为底稿：

| 项 | 处理 | 判据 |
| --- | --- | --- |
| 封面主图像素 | 水平翻转（重编码主图扫描数据） | 与原图镜像版逐像素比对，RGB 差 0.04 |
| 增益图 | 见 §2.5（fixed8 时是「整块照搬」，**已确认为缺陷**） | 可独立解码，1158×1544 |
| MPF entry1 偏移 | `2224438` → `2382971` | 该位置实测是 `FFD8` |
| 视频像素 | 水平翻转（ffmpeg hflip 重编码 H.264） | 与翻转封面相关度 0.7558 |
| 视频容器 | QuickTime → **MP4**（`mp4` 重封装，`+faststart`） | 微信能播放的决定因素 |
| XMP 长度 | Container 项写视频实际长度；`OpCamera` 保留原厂 1908 字节差值 | 声明与实际一致 |

**真机验收四项全过**：封面翻转正确、缩略图正常、相册/微信/小红书/抖音四 App 都能显示并播放。

### 7.2 验收时必须重测的点

结构测试只证明「字节结构对」，**没有证明像素翻转对**——那条在桌面 JVM 上没法测
（`Bitmap` 是空实现）。真机上要确认：

1. 封面左右真的反了（不是上下反）
2. 缩略图仍正常（GainMap 没坏）
3. 四个 App 都能播放（视频容器是 MP4）
4. 机身参数、GPS、拍摄时间没变

### 7.3 微信仍不显示的待查项

```
fixed10（四家全通）  size=32  minor=512  compatible=[isom, iso2, avc1, mp41]
当前版本             size=24  minor=0    compatible=[isom, mp42]
```

`major=isom` 已生效，微信仍不认 → 品牌不是唯一判据，`compatible` 的宽度与 `minor` 都可能参与。
**待做一次对照实验定，不要猜**（改 `ftyp` 字节成本极低，可做三组：只补 `compatible`、
只改 `minor`、两者都改）。

---

## 8. 代码结构与状态

### 8.1 一个包只管实况：`com.oshare.airdrop.live`

2026-12-02 把散在 `com.oshare.airdrop` 根下的实况代码收进独立包（`android/app/src/main/java/com/oshare/airdrop/live/`）：

| 文件 | 职责 |
| --- | --- |
| `MotionPhoto` | 格式层：配对判据 `pairs()`、合成 `make()`、重封装 `remuxBytes()`、`gainMapLength()`、`isQuickTime/ isPlistMarker / isAppleDouble` |
| `MirrorCover` | 静图：前置判据 `looksLikeFrontCamera()`、转置 `flattenFront()`、`orientationOf()`、MPF 偏重算 |
| `VideoMirror` | 视频：按逆矩阵重编码 `flattenTransposeBytes()` |
| `LivePhoto` | **编排**：`fuse(图, 视频)` —— 决定「拍平 / 只换容器 / 原样」→ 打 oplus_ 标记 → 合成 → 写回 |
| `ExifTag` | 字节级写 `UserComment`：只重建 EXIF 段、只加/换一条 `0x9286`，其余标签逐字节不动 |
| `QuickTimePcm` | 纯字节解析 QuickTime v2 线性 PCM 音轨（`lpcm`/`sowt`/`twos`/`in24`/`in32`/`fl32`/`raw `），经 `MediaCodec` 编码为 AAC-LC（128 kbps）混流进 MP4，修复 iPhone 实况接收播放无声 |

`Publish` 不再参与任何实况判断，只做「搬进公共目录 + 插媒体库」，实况那一支现在只有一句：
`liveMotion.put(name, LivePhoto.fuse(source, new File(staged, videoName)))`。

包外只暴露必要的方法（`public`），其余仍是包内可见——跨包调用面就这些：
`MotionPhoto.pairs/make/gainMapLength/primaryEnd/hasAttachedPictures/isQuickTime/isPlistMarker/isAppleDouble/remuxBytes/videoCodec/isAvc`、
`MirrorCover.looksLikeFrontCamera/orientationOf`、`VideoMirror.flattenTransposeBytes`、`LivePhoto.fuse`。

配套改了两处可见性：`com.oshare.airdrop.Log` 类与它的 `v/d/i/w/e` 改为 `public`（跨包要用）。

测试跟着搬进 `app/src/test/java/com/oshare/airdrop/live/`，涵盖 `MirrorCoverTest` / `VideoMirrorTest` / `MotionPhotoPairTest` / `MotionPhotoTkhdTest` / `MotionPhotoGainTest` / `ExifTagTest` / `MotionPhotoCodecTest` / `QuickTimePcmTest`（2026-12-02 分包初期全量 88 条中 `LivenessFloorTest` 曾为既有失败，后续主线已全部修绿）。

### 8.2 配对判据（2026-12-02 改）

原来只按 stem 配，三个坑：同名无关视频被当实况嵌进去、跨目录同 stem 只合成一对、AppleDouble 混进配对表。
现在的判据是**三条同时成立**：同目录、同 stem、目录里有 `metadata.plist`。**不看时长**（用户决定）。

`MotionPhotoPairTest` 8 条覆盖：整包配对、无 plist 不配、两包同名各配各的、AppleDouble 不配、
同包不同 stem 不配、只有 plist、扩展名大小写、HEIC 也算图。

### 8.3 历史快照（2026-12-02 分包迁移记录，现已全部提交并完成实机验收）

> 注：下表保留为 2026-12-02 拆分 `com.oshare.airdrop.live` 包时的现场快照；`live/` 包、单 `mdat` QuickTime 重建（`38cd011`）、老机型 `colr` 零转码降级（`99f3353`）与 MediaStore 扩展列兼容（`8dc94b8`）均已合入主线并完成实机双向验证。

| 项 | 状态 |
| --- | --- |
| `MirrorCover` / `VideoMirror` / `MotionPhoto` / `LivePhoto` | ✅ 已进 `live` 包，编译通过 |
| `Publish` 里的实况编排 | ✅ 已抽出成 `LivePhoto.fuse()` |
| release / debug 构建 | ✅ `BUILD SUCCESSFUL` |
| 全量 JVM 单测 | **66 条，1 条失败**；失败的是 `LivenessFloorTest.the_list_only_shows_devices_it_can_name`，**改动前就红**（见 §8.4） |
| `MirrorCover.mirror()` / `rebuild()`（fixed8 的 hflip 路径） | ⚠️ **生产代码零调用**，只有测试引用 |
| `MotionPhoto.mirrorVideo()` | ⚠️ 已接线到 `VideoMirror`，但生产路径没人调它 |
| git | ❌ `live/` 整个目录 untracked，`Publish`/`Listener`/`Log` 改动未提交 |
| 真机 | 未验（判据改动需要真实投递验证一次） |

### 8.4 `LivenessFloorTest` 那条失败

`the_list_only_shows_devices_it_can_name` 断言失败在 `LivenessFloorTest.java:149`。
它在**本次改动之前**就已经红（2026-11-27 的首次全量就有），与实况无关，属设备存活判定的既有问题。
不要拿它当「这次改坏了」的证据。

### `MirrorCover` 的契约

```java
byte[] mirror(byte[] jpeg)   // 输入「主图 + GainMap」，末尾不能有视频
```

三件事：主图像素翻转、APP 段照抄、MPF entry1 偏移重算。
**不可安全处理就抛 `IOException`**，不写「大概能用」的结果。拒绝的情形：
渐进式 / 多扫描 JPEG、缺 MPF/XMP、MPF 不是两张图、GainMap 长度与 XMP 不符、
GainMap 之后还有字节、**EXIF Orientation ≠ 1**。

### `VideoMirror` 做什么

解码 → SurfaceTexture → GL 画一个水平翻转的四边形 → H.264 编码 → MP4 封装，
AAC 音频样本原样复制。

---

## 9. 踩坑清单

1. **`MirrorCover.mirror()` 的输入不能带视频**。实况是「主图 + GainMap + 视频」，
   传进去前要按 XMP 的 `Item:Length` 切掉视频尾巴。
2. **MPF 的 offset 相对 MPF TIFF 头**，不是段头、不是文件头。写成别的基准，缩略图就会串到别的地方。
3. **视频必须重封装成 MP4**，只翻像素不够。MOV 能播但微信不播。
4. **整图重编码会丢掉 GainMap**，而 MPF 仍写 `NumberOfImages=2`、条目仍指向旧偏移。
   微信/抖音/小红书按条目去取「第二张图」，读到主图里的任意字节 → 显示成别的图。
5. **增益图的方向不能用「与主图相关度」判断**（见 §2.5）。
6. **`ftyp` 的 `compatible` 必须够宽**（见 §3.2 与 §7.3）。
7. **`Orientation=5` 禁用**：微信只认 1/3/6/8，见 5 当 6 处理。
8. **`tkhd` 在 `moov/trak/tkhd`，隔着两层**。只递归 `moov` 的 box 遍历永远读不到它——
   那正是 `o_video_width/height` 长期是 0 的原因（日志里 `视频 2435ms 0x0`）。
   要读它必须先进 `trak`，并且用 `mdia/hdlr == "vide"` 确认是视频轨，否则会把音轨的
   `tkhd` 当成视频（音轨的宽高是 0）。
9. **不同系统版本的 MediaStore 扩展列差异**：部分旧版 ColorOS 或非 Oplus 系统的
   MediaStore 并不存在 `o_video_width` / `o_video_height` 等扩展列，直接 `insert` 会抛
   `IllegalArgumentException: Invalid column ...`。`Publish.insert()` 捕获后逐列剔除不被
   当前系统识别的扩展列并重试（保留受支持列，必要时回退标准列），确保已合成的 Motion
   Photo 仍可正常落库。
10. **`metadata.plist` 只能有一个键**（256 B）。多写 `PairidIdentifier` / `TimingInfo` 会让
    iOS 不认这个补充包，表现是「iPhone 只收到一个文件」。
11. **`next_track_ID` 必须大于所有轨号**。补完 mebx 轨不抬它，AVFoundation 会丢轨。
12. **遍历 box 时，`child()` 扫完整 box 从 8 开始、扫子 box 拼接从 0**。写错的后果不是报错，
    而是「找不到 → 静默返回 None → 整段功能悄悄没生效」（日志里只看到 `mebx=false`）。
13. **box 链校验不能只看长度**：相机私有段那 8 字节可能是「长度刚好到文件尾、类型是浮点字节」，
    只看长度会把它当合法 box，新追加的东西就落在它后面。类型必须是四个可打印 ASCII。
14. **`ffmpeg` 能解码 ≠ iOS 能播**。ffmpeg 会扫着找 box、对不一致很宽容；AVFoundation 顺序解析、
    遇到可疑就停。今天有三次都是「ffmpeg 说没问题」而 iPhone 白屏。

---

## 10. 构建环境注意

### 10.1 cargo 的 target 目录锁（踩过五次以上）

`cargo` 会因**别的构建占着同一个 `target`** 而空转。判据不是「时间久」，是**CPU 不涨**：

```text
Get-Process rustc,cargo | Select Id,ProcessName,CPU,StartTime
rustc 跑了 11 分钟、CPU 只有 2.9 秒  → 在等锁，不是在算
```

处理：`Stop-Process` 掉全部 `cargo`/`rustc`，然后**串行**跑——Android 构建与主机
`cargo test` 不要同时开，它们共用 `target`。

**别用 `grep` 把 stderr 一起滤掉**：`Blocking waiting for file lock on build directory`
就打在 stderr 上，滤掉之后只剩「构建怎么这么慢」的错觉。今天为此白等了两轮各十分钟。

### 10.2 adb 守护会自己重启

`adb` 打印 `daemon not running; starting now` 时，所有 `logcat` 抓取进程会一起 exit 255。
抓取死了要重挂，别误判成设备掉线或应用崩溃。抓取建议用追加重定向（`>>`），
否则重挂时会把之前那段的现场覆盖掉。

### 10.3 Rust 侧不能用 `debug_assertions` 区分构建类型

`android/build.sh` 里永远是 `cargo build --release`，debug 变体也关着它。
要按构建类型分流只能用**开关文件**（例如发送产物留档看 `files/dump-send` 是否存在）。

---

## 附：待办（按可验证性排序）

| 优先级 | 项 | 判据 |
| --- | --- | --- |
| 1 | ~~**相机实况白屏：按 Apple 形状整体重建视频**~~ | **已完成（`38cd011`）**：单 `mdat`（原样本 + mebx 样本）、`moov` 在末尾、丢掉 `comm`、`stco/co64` 按位移重算 + QuickTime `mp4a` v1 音频头，实机发往 iPhone 可播 |
| 2 | `ftyp` 三组对照实验（`compatible` / `minor`） | 发微信，看能否显示实况 |
| 3 | 发送侧 AVC 转码（若要统一成苹果的 `qt` + `avc1`） | 前置 Main10 会掉 HDR，需先确认取舍 |
| 4 | 接收侧：`Ori=7` 会抛异常退化成图 + mov | 收一张多图实况，四个 App 都验 |
| 5 | 三星 / 小米 / 大疆样本补进 §5.1 | 按 §1.4 阶梯能否命中 |
