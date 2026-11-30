# 实况照片：收发两个方向的差异与修法

2026-11-30 实测。当前状态：**接收正常，发出去的实况 iPhone 能播放、但无法再发回**（勾选实况时提示「无法读取媒体」）。

## 已确认的事实

### 我们造出去的那一份缺什么

对同一台 iPhone 的实况视频（真实样本见下）逐 box 解开，Apple 的结构是：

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

**`com.apple.quicktime.still-image-time` 和 `com.apple.quicktime.content.identifier`
都是 mebx 轨里的样本**，字符串就在 mdat 内，不是普通的 moov/meta 项。

我们只往 moov/meta 写了一个 `content.identifier`（`crates/ffi/src/livephoto.rs` 的
`with_identifier`），**没有任何 mebx 轨，也没有 still-image-time** —— 这就是「能播放、不能导出」
的原因：播放只需要配对 UUID + 可解码的视频；导出需要 still-image-time 指出静帧在哪一帧。

### 参考样本

`.workbuddy/tmp/live/apple.mov` —— 从一台 iPhone 15 Pro 拍的实况里剥出来的真 QuickTime
（4150780 字节），三条 mebx 轨齐全。**造的时候直接复用它，不要从零拼 box。**

### MakerNote 的差距（次要）

Apple 原件的 MakerNote 有 53 个标签，`livephoto_exif.bin` 模板只有 38 个：

```
Apple 有、我们缺：001D 0030 0038 0039 003A 003D 003F 0040 0042 0043 0044 0045 0046
                  0048 0049 0052 0055 0058 005E 0060
我们有、Apple 没有：000C 000D 0010 0028 004F
```

配对用的 `0011` 两边都有，所以不影响配对；是否影响导出未验证，优先级低于 mebx 轨。

### 接收方向：前置实况的镜像/旋转

`IMG_0481.JPG`（15 Pro 前置自拍）EXIF `Orientation = 5`（transpose：水平镜像 + 旋转），
视频轨的 tkhd 矩阵含负行列式。现象：相册正常，微信封面逆时针偏 90°。

后置（`IMG_0200.JPG`）是 `Orientation = 6`，各处都正常。

EXIF 8 种取向里微信只认 1/3/6/8，遇 5 当 6 处理 → 偏 90°。**改元数据修不好**：5→6 只是换了
说法，像素没有真的镜像；视频镜像更必须重编码。

pandora 的做法是正解（`compat/.../MotionPhoto.java` + `OrientTranscoder.java`）：

> 前置镜头视频的显示矩阵含镜像，小米相册播放时会忽略镜像。视频用 MediaCodec + OpenGL
> 按逆矩阵重新编码成无变换的画面；后置镜头视频只有旋转，原样保留。

即：**收前置实况时，把封面按 EXIF 拍平、把视频按逆矩阵重编码**，输出一对「无变换」的图与视频。
属于 Java 侧的媒体转码模块，不在 Rust 核心。

## 实现路径（发出去的实况）

1. 从 `apple.mov` 抽出 3 条 mebx `trak` 与 moov/meta 的样本数据
2. 追加到我们视频的 `mdat` 末尾，重算 `stco`（必要时 `co64`）
3. 把 `content.identifier` 的样本值换成本次的配对 UUID
4. `still-image-time` 的样本值置 0（第一帧）
5. 轨道顺序保持 `vide` 在前（现有 `with_identifier` 已经这么做）

自验方式：造出来之后再解析回来，逐 box 比对与 `apple.mov` 的结构是否同构；真机验证靠
「发到 iPhone → 勾选实况发回」。

## 构建环境注意

这台机器上 `cargo` 会因**残留进程占着 target 目录锁**而空转（`rustc` 0 秒 CPU、持续几十分钟）。
判断方法：`Get-Process rustc | Select CPU`，CPU 不涨就是卡在等锁。处理：杀掉全部 `cargo`/`rustc`
后**只在前台跑单条命令**。
