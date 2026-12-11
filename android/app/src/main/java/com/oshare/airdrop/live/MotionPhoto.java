package com.oshare.airdrop.live;

import com.oshare.airdrop.App;

import com.oshare.airdrop.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * iPhone 实况照片的接收适配（2026-11-26，基于真机取证：IMG_0232.JPG + IMG_0232.MOV
 * + metadata.plist 三件平级成员）。
 *
 * <p># iPhone 实际发来什么
 *
 * <p>一张实况照片在 CPIO 归档里是三个平级成员：{@code IMG_0232.JPG}（静图，JPEG，
 * 尾部干净无任何 Motion Photo 标记）、{@code IMG_0232.MOV}（配对视频，5.6 MB）、
 * {@code metadata.plist}（内容只有
 * {@code PFVideoComplementMetadataVersionKey=1}，是 Live Photo 包的标记文件）。
 * 配对关系靠「同一个 stem」成立（iPhone 侧二者共享 ContentIdentifier，我们无需改写）。
 *
 * <p># 接收侧怎么落库
 *
 * <p>Android 没有原生 Live Photo 概念，相册认的是 Google/三星的 Motion Photo：
 * JPEG 尾部嵌入视频 + XMP 里声明 {@code GCamera:MotionPhoto}。这里把 MOV 追加到
 * JPG 的 EOI 之后、注入 MotionPhoto（v2）与 MicroVideo（v1，兼容旧解析器）双标记
 * 的 XMP APP1 段，合成一张「动态照片」入库——相册长按即播，不再是两条独立条目。
 * 视频与 plist 因此不再单独落库（plist 本就是包标记，落进 Download 是垃圾）。
 *
 * <p># JPEG 的段操作
 *
 * <p>合成只动两处：在第一个段（SOI 之后的 APP0/EXIF）之后插入新 APP1 XMP 段；
 * 视频追加到文件尾（JPEG 以 EOI 结束，直接 append）。已有的 XMP 段会被替换
 * （内容重新生成为 MotionPhoto 版）。段遍历按 marker+length 走，遇到 SOS 后
 * 不再逐段（压缩数据里的 FF 有字节填充），EOI 以文件末尾两字节为准。
 */
public final class MotionPhoto {

    private MotionPhoto() {}

    /** 视频的 MIME（XMP Container:Item 里声明）。 */
    private static final String VIDEO_MIME = "video/quicktime";
    /** Adobe XMP 段的标识 URI（APP1 payload 的前缀，NUL 结尾）。 */
    private static final String XAP_URI = "http://ns.adobe.com/xap/1.0/\0";

    /**
     * 把一张 JPEG 与一段配对视频合成 Google Motion Photo。
     *
     * @param jpeg  静图（完整 JPEG 文件字节，以 FFD8 开头、FFD9 结尾）
     * @param video 配对视频（完整文件字节，直接追加到 EOI 之后）
     * @return 合成后的文件字节
     */
    /** 合成结果：Motion Photo 字节 + 视频元信息（Oplus MediaStore 扩展列要用的）。 */
    public static final class Motion {
        public final byte[] data;
        public final int durationMs;
        public final int width;
        public final int height;

        public Motion(byte[] data, int durationMs, int width, int height) {
            this.data = data;
            this.durationMs = durationMs;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * OPPO 实况专用 EXIF APP1 模板（116 字节，照抄 motion-live-photo 的
     * "oppo full-support" 实现，逐字节）：0x0100 宽 / 0x0101 高 / 0x0112 方向 /
     * 0x8769 ExifIFD 指针 / 0x9286 UserComment="oplus_8388608" / 0x9208 闪光灯。
     * 宽高与方向按原图动态改（2026-11-26 实测：模板固定 Orientation=0 会让封面
     * 横竖颠倒——原图 iPhone 竖拍 Orientation=6，必须继承）。
     */
    private static final String OPPO_EXIF_HEX = "FFE100724578696600004D4D002A000000080004"
            + "0100000400000001000005A001010004000000010000043C87690004000000010000003E"
            + "011200030000000100000000000000000002928600020000000E0000005C"
            + "920800040000000100000000000000006F706C75735F3833383836303800";

    /** OPPO 实况的 XMP 模板（照抄同一实现；timestamp=0、无 GainMap 项）。 */
    private static final String OPPO_XMP = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" "
            + "x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">\n"
            + "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
            + "    <rdf:Description rdf:about=\"\"\n"
            + "        xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\"\n"
            + "        xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n"
            + "        xmlns:OpCamera=\"http://ns.oplus.com/photos/1.0/camera/\"\n"
            + "        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
            + "        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n"
            + "      hdrgm:Version=\"1.0\"\n"
            + "      GCamera:MotionPhoto=\"1\"\n"
            + "      GCamera:MotionPhotoVersion=\"1\"\n"
            + "      GCamera:MotionPhotoPresentationTimestampUs=\"0\"\n"
            + "      OpCamera:MotionPhotoPrimaryPresentationTimestampUs=\"0\"\n"
            + "      OpCamera:MotionPhotoOwner=\"oplus\"\n"
            + "      OpCamera:OLivePhotoVersion=\"2\"\n"
            + "      OpCamera:VideoLength=\"{LEN}\">\n"
            + "      <Container:Directory>\n"
            + "        <rdf:Seq>\n"
            + "          <rdf:li rdf:parseType=\"Resource\">\n"
            + "            <Container:Item\n"
            + "              Item:Mime=\"image/jpeg\"\n"
            + "              Item:Semantic=\"Primary\"\n"
            + "              Item:Length=\"0\"\n"
            + "              Item:Padding=\"0\"/>\n"
            + "          </rdf:li>\n"
            + "          <rdf:li rdf:parseType=\"Resource\">\n"
            + "            <Container:Item\n"
            + "              Item:Mime=\"video/mp4\"\n"
            + "              Item:Semantic=\"MotionPhoto\"\n"
            + "              Item:Length=\"{LEN}\"/>\n"
            + "          </rdf:li>\n"
            + "        </rdf:Seq>\n"
            + "      </Container:Directory>\n"
            + "    </rdf:Description>\n"
            + "  </rdf:RDF>\n"
            + "</x:xmpmeta>";

    public static Motion make(byte[] jpeg, byte[] video) throws IOException {
        return make(jpeg, video, 0);
    }

    /**
     * @param gainLength 增益图（第二张 JPEG）的长度；0 表示按普通实况处理。
     *                   前置拍平的图带一张 HDR 增益图，XMP 里必须同时列出它，
     *                   否则第三方只找到主图与视频，增益图成了孤儿数据。
     */
    public static Motion make(byte[] jpeg, byte[] video, int gainLength) throws IOException {
        if (jpeg == null || jpeg.length < 4 || (jpeg[0] & 0xFF) != 0xFF
                || (jpeg[1] & 0xFF) != 0xD8) {
            throw new IOException("不是 JPEG（缺 SOI）");
        }
        if ((jpeg[jpeg.length - 2] & 0xFF) != 0xFF || (jpeg[jpeg.length - 1] & 0xFF) != 0xD9) {
            throw new IOException("不是完整 JPEG（结尾不是 EOI）");
        }

        // XMP：OPPO 模板（照抄 motion-live-photo 的 "oppo full-support"，四家实测通）。
        // 有增益图时在 Primary 与 MotionPhoto 之间补一项，与 fixed10 的目录顺序一致。
        byte[] xmp = xmpWithGainMap(video.length, gainLength);
        byte[] xmpSeg = new byte[2 + 2 + 29 + xmp.length];
        xmpSeg[0] = (byte) 0xFF;
        xmpSeg[1] = (byte) 0xE1;
        int xmpLen = 2 + 29 + xmp.length;
        xmpSeg[2] = (byte) ((xmpLen >> 8) & 0xFF);
        xmpSeg[3] = (byte) (xmpLen & 0xFF);
        System.arraycopy(XAP_URI.getBytes(StandardCharsets.US_ASCII), 0, xmpSeg, 4, 29);
        System.arraycopy(xmp, 0, xmpSeg, 4 + 29, xmp.length);

        // EXIF：**保留原图那一份**，不再换成固定模板（2026-11-26 实验 E1 定论）。
        //
        // 原来这里用 OPPO 的 116 字节模板整段替换，理由是"相机样本就是那样"。但那个模板
        // 只有一个 UserComment，**没有 Apple 的 MakerNote**——而 MakerNote 里装着 Live
        // Photo 的 ContentIdentifier（EXIF tag 0x0011，与 MOV 的
        // com.apple.quicktime.content.identifier 同为那个 UUID）。把它换掉，等于把配对
        // 标识的图片那一半删了：本地相册照样认（它只读 XMP 与 UserComment 前缀），但把这张
        // 图发回 iPhone 就配不成对——视频还在文件里，iPhone 却不会去找。
        //
        // 保留原 EXIF 同样满足 ColorOS 的硬条件：扫描器要的是「UserComment 以 oplus_ 开头」
        // （checkOplusTag），而这一条由发布流程在合成前用 ExifInterface 写入，不需要整段
        // 换模板。E1 实测（原 EXIF + OPPO XMP + 原 MOV）在相册、微信、抖音、小红书全部
        // 正常显示并播放。
        java.io.ByteArrayOutputStream rest = new java.io.ByteArrayOutputStream();
        boolean hasExif = false;
        for (int at = 2; at + 4 <= jpeg.length; ) {
            if ((jpeg[at] & 0xFF) != 0xFF) {
                break;
            }
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) {
                break;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            if (length < 2) {
                break;
            }
            if (marker == 0xE1 && isExif(jpeg, at, length)) {
                hasExif = true;
                break;
            }
            at += 2 + length;
        }

        int pos = 2;
        boolean exifKept = false;
        boolean xmpWritten = false;
        if (!hasExif) {
            // 没有 EXIF 的图（不是 iPhone 来的）没有 MakerNote 可保，XMP 放最前面即可。
            rest.write(xmpSeg, 0, xmpSeg.length);
            xmpWritten = true;
        }
        while (pos + 4 <= jpeg.length) {
            if ((jpeg[pos] & 0xFF) != 0xFF) {
                break;
            }
            int marker = jpeg[pos + 1] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) {
                rest.write(jpeg, pos, jpeg.length - pos);
                break;
            }
            int length = ((jpeg[pos + 2] & 0xFF) << 8) | (jpeg[pos + 3] & 0xFF);
            if (length < 2 || length > jpeg.length - pos - 2) {
                break;
            }
            if (marker == 0xE1 && isExif(jpeg, pos, length) && !exifKept) {
                // 原 EXIF 原样留下，OPPO 的 XMP 紧随其后（标准顺序：EXIF 在前、XMP 在后）。
                rest.write(jpeg, pos, 2 + length);
                rest.write(xmpSeg, 0, xmpSeg.length);
                exifKept = true;
                xmpWritten = true;
            } else if (marker == 0xE1 && isXmp(jpeg, pos, length)) {
                // 原 XMP 丢掉：它声明的是"这段视频有多长"，而长度由我们重新算过。
            } else if (marker == 0xE2 && gainLength == 0 && isMpf(jpeg, pos, length)) {
                // **没有增益图时，MPF 必须整段丢掉**（2026-12-02 17:02 的故障）。
                //
                // 那张 iPhone 前置实况的 MPF 写着「两张图」：图1 2,034,795、图2 206,062。
                // 而文件里根本没有第二张图——图2 声明的落点正好是**视频开头**。播放器按 MPF
                // 去找「第二张图/视频」，拿到的是视频的前 206 KB 当 JPEG 解，必然失败。
                // 用户看到的就是「显示实况但播不动」；同一天的后置那张没有 MPF，一切正常。
                //
                // MPF 只描述「主图之外还有哪些图」（增益图、景深图）。一张都没有时它就是
                // 过期声明，留着只会误导。视频位置由 XMP 的 MotionPhoto 项声明，不靠它。
            } else {
                rest.write(jpeg, pos, 2 + length);
            }
            pos += 2 + length;
        }
        if (!xmpWritten) {
            // 段链没走通（截断的图）：退回把 XMP 写在最前面，至少不丢它。
            rest.write(xmpSeg, 0, xmpSeg.length);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(
                jpeg.length + video.length + 256);
        out.write(0xFF);
        out.write(0xD8);
        rest.writeTo(out);
        // 品牌统一成 isom：微信按 major_brand 选解析器，只认这个（见 withIsomBrand）。
        out.write(withIsomBrand(video));

        long[] info = new long[3];
        walkMoov(video, 0, video.length, info);
        // 宽高要从 trak 里的 tkhd 取，walkMoov 到不了那一层（见 videoTkhd 的注释）。
        int[] tkhd = videoTkhd(video);
        if (tkhd != null) {
            info[1] = tkhd[1];
            info[2] = tkhd[2];
        }
        return new Motion(out.toByteArray(), (int) info[0], (int) info[1], (int) info[2]);
    }

    /**
     * OPPO 模板 + 可选的 GainMap 目录项。
     *
     * <p>目录顺序照 fixed10（四个 App 与 ProXDR 都通过的那份）：Primary、GainMap、
     * MotionPhoto。GainMap 的长度必须等于那张图的字节数，否则渲染器按错误长度
     * 取数据，SDR 会错位——这条在 2026-12-01 的 flat2 上踩过一次。
     */
    private static byte[] xmpWithGainMap(int videoLength, int gainLength)
            throws IOException {
        String xmp = OPPO_XMP.replace("{LEN}", Integer.toString(videoLength));
        if (gainLength > 0) {
            String anchor = "          <rdf:li rdf:parseType=\"Resource\">\n"
                    + "            <Container:Item\n              Item:Mime=\"video/mp4\"";
            int at = xmp.indexOf(anchor);
            if (at < 0) throw new IOException("XMP 模板缺少视频项");
            String item = "          <rdf:li rdf:parseType=\"Resource\">\n"
                    + "            <Container:Item\n              Item:Mime=\"image/jpeg\"\n"
                    + "              Item:Semantic=\"GainMap\"\n"
                    + "              Item:Length=\"" + gainLength + "\"\n"
                    + "              Item:Padding=\"0\"/>\n          </rdf:li>\n";
            xmp = xmp.substring(0, at) + item + xmp.substring(at);
        }
        return xmp.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 图里第二张 JPEG（增益图）的长度；没有就返回 0。
     *
     * <p>只认「MPF 声明两张图、entry1 不是 0」的情形——这是前置拍平的输出形态。
     * 普通相机实况（1 图）返回 0，走原模板。
     */
    /**
     * 主图结束的位置（正好在 EOI 之后）。结构不认识时返回 -1。
     *
     * <p>这是「主图 / 附图」唯一可靠的分界线：EOI 在哪，主图就在哪结束。MPF 里那个
     * 第二张图的长度**不能**当分界用——2026-12-02 收到的一张 iPhone 前置实况，MPF 声明
     * 第二张图 206,062 字节，而文件里 EOI 之后一个字节都没有（Apple 打包时把增益图丢了，
     * 声明却留着）。按声明去切，切点落进主图内部，`ExifInterface` 直接报「JPEG 缺少 EOI」，
     * `oplus_` 标记没写上，微信就不显示实况。
     */
    public static int primaryEnd(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4) return -1;
        try {
            int at = 2;
            while (at + 4 <= jpeg.length) {
                if ((jpeg[at] & 0xFF) != 0xFF) return -1;
                int marker = jpeg[at + 1] & 0xFF;
                if (marker == 0xD9) return at + 2;
                int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
                if (length < 2 || at + 2 + length > jpeg.length) return -1;
                if (marker == 0xDA) {
                    int scan = at + 2 + length;
                    while (scan + 1 < jpeg.length) {
                        if ((jpeg[scan] & 0xFF) != 0xFF) {
                            scan++;
                            continue;
                        }
                        int next = jpeg[scan + 1] & 0xFF;
                        // 扫描数据里的 FF00 是字节填充，FFD0..FFD7 是重启标记，都不结束扫描。
                        if (next == 0x00 || next >= 0xD0 && next <= 0xD7) {
                            scan += 2;
                            continue;
                        }
                        return next == 0xD9 ? scan + 2 : -1;
                    }
                    return -1;
                }
                at += 2 + length;
            }
        } catch (RuntimeException ignored) {
            // 结构不认识就当作「没有附图」，绝不因此写坏实况。
        }
        return -1;
    }

    /**
     * 主图之后还挂着多少字节（增益图、附图）。0 表示没有。
     *
     * <p>**按真实字节算，不读 MPF 的声明**（原因见 {@link #primaryEnd}）。
     */
    public static int gainMapLength(byte[] jpeg) {
        int end = primaryEnd(jpeg);
        if (end <= 0 || end >= jpeg.length) return 0;
        return jpeg.length - end;
    }

    private static int tiff16(byte[] data, int at, boolean big) {
        return big ? ((data[at] & 0xFF) << 8) | (data[at + 1] & 0xFF)
                : ((data[at + 1] & 0xFF) << 8) | (data[at] & 0xFF);
    }

    private static long tiff32(byte[] data, int at, boolean big) {
        if (big) {
            return ((long) (data[at] & 0xFF) << 24) | ((data[at + 1] & 0xFF) << 16)
                    | ((data[at + 2] & 0xFF) << 8) | (data[at + 3] & 0xFF);
        }
        return (long) (data[at] & 0xFF) | ((long) (data[at + 1] & 0xFF) << 8)
                | ((long) (data[at + 2] & 0xFF) << 16) | ((long) (data[at + 3] & 0xFF) << 24);
    }

    /**
     * 主图 EOI 之后是否还有内容（iPhone 多图实况的附图）。
     *
     * <p>2026-12-01 的真实故障：`IMG_8707.JPG` 收到时是「主图 + 7 张附图」的 8 图实况，
     * 但落库后只剩主图（1,781,761 字节，EOI 之后 0 字节），而 MPF 里
     * `NumberOfImages` 仍是 8、entry1 指向的 1781761 已经越界。附图是被
     * {@code ExifInterface.saveAttributes()} 截掉的——它重写 JPEG 时只保留到 EOI。
     *
     * <p>截断之后有两个后果，都会让用户看见：多图结构自相矛盾（照片显示错乱/颠倒），
     * 以及 MPF 指向越界导致后续解析失败。
     *
     * <p>所以调用方要先用这个方法判断：**EOI 之后还有字节就不要重写 EXIF**。
     * 标记（UserComment=oplus_）只是 ColorOS 扫描器的加分项，附图是内容，不能拿内容换标记。
     */
    public static boolean hasAttachedPictures(byte[] jpeg) {
        if (jpeg == null || jpeg.length < 4) return false;
        try {
            int at = 2;
            while (at + 4 <= jpeg.length) {
                if ((jpeg[at] & 0xFF) != 0xFF) return false;
                int marker = jpeg[at + 1] & 0xFF;
                if (marker == 0xD9) {
                    return at + 2 < jpeg.length;
                }
                int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
                if (length < 2 || at + 2 + length > jpeg.length) return false;
                if (marker == 0xDA) {
                    // 扫描数据里的 FF00 是字节填充，FFD0..FFD7 是重启标记，都不结束扫描。
                    int scan = at + 2 + length;
                    while (scan + 1 < jpeg.length) {
                        if ((jpeg[scan] & 0xFF) != 0xFF) {
                            scan++;
                            continue;
                        }
                        int next = jpeg[scan + 1] & 0xFF;
                        if (next == 0x00 || next >= 0xD0 && next <= 0xD7) {
                            scan += 2;
                            continue;
                        }
                        if (next == 0xD9) {
                            return scan + 2 < jpeg.length;
                        }
                        return false;
                    }
                    return false;
                }
                at += 2 + length;
            }
        } catch (RuntimeException ignored) {
            // 结构不认识就当作「没有附图」，行为与旧代码一致。
        }
        return false;
    }

    /**
     * 把视频 ftyp 的 major_brand 改成 `isom`。
     *
     * <p>2026-12-01 的三组真机对照，差异只在品牌字段：
     *
     * <pre>
     *   fixed10（相册/微信/小红书/抖音全通）  major=isom  compatible=[isom,iso2,avc1,mp41]
     *   前置实况（相册正常，微信不显示实况）  major=mp42  compatible=[isom,mp42]
     *   OPPO 往返（只能相册播放）              major=qt    compatible=[qt,qt]
     * </pre>
     *
     * <p>微信按 major_brand 选解析器，只认 `isom`。我们自己的 MediaMuxer 输出的是
     * `mp42`，所以合成出来的实况在相册里好、在微信里不成实况。
     *
     * <p>只在 compatible_brands 里**已经**含 `isom` 时才改——否则就是拿一个 qt 容器
     * 硬贴 MP4 招牌，那属于伪装，应该走重封装（{@link #remuxBytes}）。
     */
    public static byte[] withIsomBrand(byte[] video) {
        if (video == null || video.length < 16) return video;
        if (video[4] != 'f' || video[5] != 't' || video[6] != 'y' || video[7] != 'p') return video;
        int oldSize = ((video[0] & 0xFF) << 24) | ((video[1] & 0xFF) << 16)
                | ((video[2] & 0xFF) << 8) | (video[3] & 0xFF);
        if (oldSize < 16 || oldSize > video.length) return video;
        // 仅改 MP4 容器，绝不给 QuickTime (qt  ) 硬贴 MP4 招牌。
        if (video[8] == 'q' && video[9] == 't') return video;

        boolean hasIsom = (video[8] == 'i' && video[9] == 's' && video[10] == 'o' && video[11] == 'm');
        boolean hasIso2 = false;
        boolean hasMp41 = false;
        for (int at = 16; at + 4 <= oldSize; at += 4) {
            if (video[at] == 'i' && video[at + 1] == 's' && video[at + 2] == 'o' && video[at + 3] == 'm') {
                hasIsom = true;
            } else if (video[at] == 'i' && video[at + 1] == 's' && video[at + 2] == 'o' && video[at + 3] == '2') {
                hasIso2 = true;
            } else if (video[at] == 'm' && video[at + 1] == 'p' && video[at + 2] == '4' && video[at + 3] == '1') {
                hasMp41 = true;
            }
        }
        if (!hasIsom) return video;
        int minor = ((video[12] & 0xFF) << 24) | ((video[13] & 0xFF) << 16)
                | ((video[14] & 0xFF) << 8) | (video[15] & 0xFF);
        if (video[8] == 'i' && video[9] == 's' && video[10] == 'o' && video[11] == 'm'
                && minor == 512 && hasIso2 && hasMp41) {
            return video;
        }

        // 微信识别 ColorOS 实况要求宽 ftyp：major=isom, minor=512, compatible=[isom, iso2, hvc1/avc1, mp41]。
        boolean isHevc = containsFourCC(video, oldSize, video.length, 'h', 'v', 'c', '1')
                || containsFourCC(video, oldSize, video.length, 'h', 'e', 'v', '1');
        byte[] ftyp = new byte[] {
                0, 0, 0, 32,
                'f', 't', 'y', 'p',
                'i', 's', 'o', 'm',
                0, 0, 2, 0, // minor_version = 512
                'i', 's', 'o', 'm',
                'i', 's', 'o', '2',
                isHevc ? (byte) 'h' : (byte) 'a',
                isHevc ? (byte) 'v' : (byte) 'v',
                'c', '1',
                'm', 'p', '4', '1',
        };
        int delta = ftyp.length - oldSize;
        byte[] out = new byte[video.length + delta];
        System.arraycopy(ftyp, 0, out, 0, ftyp.length);
        System.arraycopy(video, oldSize, out, ftyp.length, video.length - oldSize);
        if (delta != 0) {
            shiftChunkOffsets(out, ftyp.length, out.length, delta);
        }
        return out;
    }

    private static boolean containsFourCC(byte[] buf, int from, int to,
            char a, char b, char c, char d) {
        int limit = Math.min(to, buf.length) - 4;
        for (int i = Math.max(0, from); i <= limit; i++) {
            if (buf[i] == (byte) a && buf[i + 1] == (byte) b
                    && buf[i + 2] == (byte) c && buf[i + 3] == (byte) d) {
                return true;
            }
        }
        return false;
    }

    /** ftyp 长度变化后，同步平移 moov 内全部 stco/co64 绝对偏移，保持 MP4 100% 合法。 */
    private static void shiftChunkOffsets(byte[] buf, int from, int to, int delta) {
        int pos = from;
        while (pos + 8 <= to) {
            long size = (((long) (buf[pos] & 0xFF)) << 24)
                    | (((long) (buf[pos + 1] & 0xFF)) << 16)
                    | (((long) (buf[pos + 2] & 0xFF)) << 8)
                    | ((long) (buf[pos + 3] & 0xFF));
            int hdr = 8;
            if (size == 1 && pos + 16 <= to) {
                size = 0;
                for (int k = 0; k < 8; k++) {
                    size = (size << 8) | (buf[pos + 8 + k] & 0xFFL);
                }
                hdr = 16;
            } else if (size == 0) {
                size = to - pos;
            }
            if (size < hdr || pos + size > to) break;
            int end = (int) (pos + size);
            byte t0 = buf[pos + 4], t1 = buf[pos + 5], t2 = buf[pos + 6], t3 = buf[pos + 7];
            if ((t0 == 'm' && t1 == 'o' && t2 == 'o' && t3 == 'v')
                    || (t0 == 't' && t1 == 'r' && t2 == 'a' && t3 == 'k')
                    || (t0 == 'm' && t1 == 'd' && t2 == 'i' && t3 == 'a')
                    || (t0 == 'm' && t1 == 'i' && t2 == 'n' && t3 == 'f')
                    || (t0 == 's' && t1 == 't' && t2 == 'b' && t3 == 'l')) {
                shiftChunkOffsets(buf, pos + hdr, end, delta);
            } else if (t0 == 's' && t1 == 't' && t2 == 'c' && t3 == 'o' && pos + hdr + 8 <= end) {
                int count = ((buf[pos + hdr + 4] & 0xFF) << 24)
                        | ((buf[pos + hdr + 5] & 0xFF) << 16)
                        | ((buf[pos + hdr + 6] & 0xFF) << 8)
                        | (buf[pos + hdr + 7] & 0xFF);
                int off = pos + hdr + 8;
                for (int i = 0; i < count && off + 4 <= end; i++, off += 4) {
                    long v = (((long) (buf[off] & 0xFF)) << 24)
                            | (((long) (buf[off + 1] & 0xFF)) << 16)
                            | (((long) (buf[off + 2] & 0xFF)) << 8)
                            | ((long) (buf[off + 3] & 0xFF));
                    long nv = v + delta;
                    buf[off] = (byte) (nv >>> 24);
                    buf[off + 1] = (byte) (nv >>> 16);
                    buf[off + 2] = (byte) (nv >>> 8);
                    buf[off + 3] = (byte) nv;
                }
            } else if (t0 == 'c' && t1 == 'o' && t2 == '6' && t3 == '4' && pos + hdr + 8 <= end) {
                int count = ((buf[pos + hdr + 4] & 0xFF) << 24)
                        | ((buf[pos + hdr + 5] & 0xFF) << 16)
                        | ((buf[pos + hdr + 6] & 0xFF) << 8)
                        | (buf[pos + hdr + 7] & 0xFF);
                int off = pos + hdr + 8;
                for (int i = 0; i < count && off + 8 <= end; i++, off += 8) {
                    long v = 0;
                    for (int k = 0; k < 8; k++) v = (v << 8) | (buf[off + k] & 0xFFL);
                    long nv = v + delta;
                    for (int k = 0; k < 8; k++) buf[off + k] = (byte) (nv >>> (56 - 8 * k));
                }
            }
            pos = end;
        }
    }

    /**
     * 部分 iPhone 前置实况 MOV 不带 ftyp（直接以 {@code wide} / {@code mdat} 开头），
     * Android {@code MediaExtractor} 会直接报 {@code Failed to instantiate extractor}。
     * 检测到缺 ftyp 时在文件头补标准 20 字节 {@code ftyp(qt  )} 并平移 moov 内 stco/co64。
     */
    public static byte[] ensureFtyp(byte[] video) {
        if (video == null || video.length < 12) return video;
        if (video[4] == 'f' && video[5] == 't' && video[6] == 'y' && video[7] == 'p') {
            return video;
        }
        boolean isQtHead = (video[4] == 'w' && video[5] == 'i' && video[6] == 'd' && video[7] == 'e')
                || (video[4] == 'm' && video[5] == 'd' && video[6] == 'a' && video[7] == 't')
                || (video[4] == 'm' && video[5] == 'o' && video[6] == 'o' && video[7] == 'v')
                || (video[4] == 'f' && video[5] == 'r' && video[6] == 'e' && video[7] == 'e');
        if (!isQtHead) return video;
        byte[] ftyp = new byte[] {
                0, 0, 0, 20,
                'f', 't', 'y', 'p',
                'q', 't', ' ', ' ',
                0, 0, 0, 0,
                'q', 't', ' ', ' ',
        };
        byte[] out = new byte[ftyp.length + video.length];
        System.arraycopy(ftyp, 0, out, 0, ftyp.length);
        System.arraycopy(video, 0, out, ftyp.length, video.length);
        shiftChunkOffsets(out, ftyp.length, out.length, ftyp.length);
        return out;
    }

    /** 视频是不是 QuickTime（iPhone 发来的 MOV），需要重封装成 MP4 才能被第三方播。 */
    public static boolean isQuickTime(byte[] video) {
        if (video == null || video.length < 12) return false;
        if (video[4] == 'f' && video[5] == 't' && video[6] == 'y' && video[7] == 'p') {
            return video[8] == 'q' && video[9] == 't';
        }
        return video[4] == 'w' && video[5] == 'i' && video[6] == 'd' && video[7] == 'e';
    }

    /** 字节进出的重封装：写临时文件、passthrough 换容器、读回并统一品牌。 */
    public static byte[] remuxBytes(byte[] input, String tempPath) throws IOException {
        File source = new File(tempPath + ".in");
        File target = new File(tempPath);
        try {
            byte[] normalized = ensureFtyp(input);
            Files.write(source.toPath(), normalized);
            // 方向在 MOV/MP4 里是 tkhd 矩阵，MediaMuxer 重封装会把它重建成恒等。
            // 不显式带过去，iPhone 后置实况落下来视频就是横的（2026-12-02 13:14 实测：
            // 封面 Orientation=6，而视频 tkhd 是 a=1 b=0 c=0 d=1）。
            remuxToMp4(source, target, rotationOf(normalized), normalized);
            return withIsomBrand(Files.readAllBytes(target.toPath()));
        } finally {
            source.delete();
            target.delete();
        }
    }

    /** 这个 APP1 段是不是 EXIF（"Exif\0\0" 开头）。 */
    private static boolean isExif(byte[] jpeg, int at, int length) {
        return length >= 8 && at + 10 <= jpeg.length
                && jpeg[at + 4] == 'E' && jpeg[at + 5] == 'x' && jpeg[at + 6] == 'i'
                && jpeg[at + 7] == 'f' && jpeg[at + 8] == 0 && jpeg[at + 9] == 0;
    }

    /** 这个 APP1 段是不是 XMP（XAP 命名空间串开头）。 */
    /** 这一段是不是 MPF（APP2 里的 `MPF\0`）。 */
    private static boolean isMpf(byte[] jpeg, int at, int length) {
        return length > 12 && at + 8 <= jpeg.length
                && jpeg[at + 4] == 'M' && jpeg[at + 5] == 'P'
                && jpeg[at + 6] == 'F' && jpeg[at + 7] == 0;
    }

    private static boolean isXmp(byte[] jpeg, int at, int length) {
        int need = 2 + XAP_URI.length();
        if (length < need || at + 2 + need > jpeg.length) {
            return false;
        }
        byte[] uri = XAP_URI.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < uri.length; i++) {
            if (jpeg[at + 4 + i] != uri[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[] hex(String value) {
        int n = value.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /** 将视频画面逐帧水平翻转并编码为 H.264 MP4；AAC 音频样本原样复制。 */
    public static File mirrorVideo(File input, File output) throws IOException {
        return VideoMirror.mirrorVideo(input, output);
    }

    /** MOV/MP4 → 标准 MP4：视频与 AAC 音轨 passthrough，QuickTime PCM 音轨转 AAC，元数据轨丢弃。 */
    private static void remuxToMp4(File mov, File mp4, int rotation, byte[] rawBytes) throws IOException {
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        android.media.MediaMuxer muxer = null;
        String step = "A:setDataSource";
        try {
            extractor.setDataSource(mov.getPath());
            step = "B:tracks";
            java.util.Map<Integer, Integer> trackMap = new java.util.HashMap<>();
            int maxInput = 1 << 20;
            int kept = 0;
            boolean hasMuxableAudio = false;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                boolean isVideo = mime != null && mime.startsWith("video/");
                boolean isAac = android.media.MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime);
                boolean keep = isVideo || isAac;
                Log.i("MotionPhoto", "remux track " + i + " " + mime + (keep ? " 保留" : " 丢弃"));
                if (!keep) {
                    continue;
                }
                if (isAac) {
                    hasMuxableAudio = true;
                }
                extractor.selectTrack(i);
                if (format.containsKey(android.media.MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxInput = Math.max(maxInput, format.getInteger(
                            android.media.MediaFormat.KEY_MAX_INPUT_SIZE));
                }
                muxer = muxer == null ? new android.media.MediaMuxer(mp4.getPath(),
                        android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) : muxer;
                int muxTrack = muxer.addTrack(format);
                if (muxTrack >= 0) {
                    trackMap.put(i, muxTrack);
                }
                kept++;
            }
            if (kept == 0) {
                throw new IOException("MOV 里没有可保留的音视频轨");
            }
            QuickTimePcm.EncodedAudio pcmAudio = null;
            int pcmOutTrack = -1;
            if (!hasMuxableAudio && muxer != null) {
                step = "B2:pcm-aac";
                pcmAudio = QuickTimePcm.tryEncode(rawBytes);
                if (pcmAudio != null) {
                    pcmOutTrack = muxer.addTrack(pcmAudio.format);
                    Log.i("MotionPhoto", "remux track soun(" + pcmAudio.sourceFourcc
                            + ") -> AAC 保留 (" + pcmAudio.samples.size() + " frames)");
                }
            }
            step = "C:start";
            // 必须赶在 start() 之前：MediaMuxer 只在这时接受方向提示。
            if (rotation != 0 && muxer != null) {
                muxer.setOrientationHint(rotation);
            }
            muxer.start();
            step = "D:copy";
            java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(maxInput);
            android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
            long samples = 0;
            int lastTrack = -1;
            while (true) {
                int index = extractor.getSampleTrackIndex();
                if (index < 0) {
                    break;
                }
                lastTrack = index;
                Integer outTrack = trackMap.get(index);
                int size = extractor.readSampleData(buffer, 0);
                if (size < 0) {
                    extractor.advance();
                    continue;
                }
                if (outTrack != null) {
                    info.offset = 0;
                    info.size = size;
                    info.presentationTimeUs = extractor.getSampleTime();
                    info.flags = extractor.getSampleFlags();
                    muxer.writeSampleData(outTrack, buffer, info);
                }
                samples++;
                extractor.advance();
            }
            if (pcmAudio != null && pcmOutTrack >= 0) {
                step = "D2:write-pcm-aac";
                pcmAudio.writeTo(muxer, pcmOutTrack);
            }
            Log.i("MotionPhoto", "remux copied " + samples + " samples, last track " + lastTrack);
            step = "E:stop";
            muxer.stop();
        } catch (Throwable failure) {
            throw new IOException("remux[" + step + "]：" + failure, failure);
        } finally {
            extractor.release();
            if (muxer != null) {
                try {
                    muxer.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * MOV/MP4 的 box 遍历：取 mvhd 的时长（换算毫秒）与 tkhd 的宽高（16.16 定点）。
     * 只找 moov 里的两个 box，够用即止；解析不出的字段保持 0（落库为 NULL）。
     */
    private static void walkMoov(byte[] v, int start, int end, long[] out) {
        int i = start;
        while (i + 8 <= end) {
            long size = u32(v, i);
            int header = 8;
            if (size == 1 && i + 16 <= end) {
                size = u64(v, i + 8);
                header = 16;
            } else if (size == 0) {
                size = end - i;
            }
            if (size < header || size > (long) (end - i)) {
                return;
            }
            String type = new String(v, i + 4, 4, StandardCharsets.US_ASCII);
            int body = i + header;
            int next = i + (int) size;
            if (type.equals("moov")) {
                walkMoov(v, body, next, out);
            } else if (type.equals("mvhd") && body < next) {
                int version = v[body] & 0xFF;
                if (version == 0 && body + 20 <= next) {
                    long timescale = u32(v, body + 12);
                    long duration = u32(v, body + 16);
                    if (timescale > 0) {
                        out[0] = duration * 1000 / timescale;
                    }
                } else if (version == 1 && body + 32 <= next) {
                    long timescale = u32(v, body + 20);
                    long duration = u64(v, body + 24);
                    if (timescale > 0) {
                        out[0] = duration * 1000 / timescale;
                    }
                }
            }
            // 原来这里还有一个 tkhd 分支，永远不会命中：tkhd 在 moov/trak 下，
            // 而这个循环只递归 moov。宽高改由 videoTkhd 单独取（2026-12-02）。
            
            i = next;
        }
    }

    /**
     * 视频轨的 tkhd：{@code [旋转角度, 宽, 高]}；找不到返回 {@code null}。
     *
     * <p>为什么要单独走一遍：{@link #walkMoov} 只递归 {@code moov}，而 {@code tkhd} 在
     * {@code moov/trak/tkhd}，隔着两层。它那个 tkhd 分支从来没命中过，所以落库的
     * {@code o_video_width/height} 一直是 0（2026-12-02 日志 {@code 视频 2435ms 0x0}）。
     *
     * <p>方向也在这里读：iPhone 后置实况的旋转**只写在 tkhd 矩阵里**，界面上那个
     * 「顺时针 90°」不是元数据以外的东西。
     */
    public static int[] videoTkhd(byte[] v) {
        int moovAt = -1;
        int moovEnd = -1;
        for (int i = 0; i + 8 <= v.length; ) {
            long size = u32(v, i);
            int header = 8;
            if (size == 1) {
                if (i + 16 > v.length) {
                    return null;
                }
                size = u64(v, i + 8);
                header = 16;
            } else if (size == 0) {
                size = v.length - i;
            }
            if (size < header || size > (long) (v.length - i)) {
                return null;
            }
            if (u32(v, i + 4) == 0x6D6F6F76L) {
                moovAt = i + header;
                moovEnd = i + (int) size;
                break;
            }
            i += (int) size;
        }
        if (moovAt < 0) {
            return null;
        }
        for (int t = moovAt; t + 8 <= moovEnd; ) {
            long size = u32(v, t);
            if (size < 8 || size > (long) (moovEnd - t)) {
                return null;
            }
            int end = t + (int) size;
            if (u32(v, t + 4) == 0x7472616BL && isVideoTrak(v, t + 8, end)) {
                int k = findBox(v, t + 8, end, "tkhd");
                if (k < 0) {
                    return null;
                }
                int body = k + 8;
                if (body >= end) {
                    return null;
                }
                int version = v[body] & 0xFF;
                int matrix = body + (version == 0 ? 40 : version == 1 ? 52 : -1);
                if (matrix < 0 || matrix + 44 > end) {
                    return null;
                }
                int a = (int) u32(v, matrix);
                int b = (int) u32(v, matrix + 4);
                int c = (int) u32(v, matrix + 12);
                int d = (int) u32(v, matrix + 16);
                int width = (int) (u32(v, matrix + 36) >>> 16);
                int height = (int) (u32(v, matrix + 40) >>> 16);
                return new int[] {rotationOfMatrix(a, b, c, d), width, height};
            }
            t += (int) size;
        }
        return null;
    }

    /** 视频轨的旋转角度（0/90/180/270）。读不到就当 0——没方向总比转错好。 */
    public static int rotationOf(byte[] video) {
        int[] tkhd = videoTkhd(video);
        return tkhd == null ? 0 : tkhd[0];
    }

    /**
     * tkhd 矩阵的左上 2×2 → 旋转角度。
     *
     * <p>16.16 定点，只比量级与符号，不乘 3×3（乘 w=1073741824 会让 long 溢出，
     * 结果正负不可信——同一处坑在 {@code MirrorCover} 里踩过）。
     */
    public static int rotationOfMatrix(int a, int b, int c, int d) {
        if (Math.abs(a) > Math.abs(b)) {
            return a > 0 ? 0 : 180;
        }
        return b > 0 ? 90 : 270;
    }

    /**
     * 视频轨的样本格式是不是 `avc1`/`avc3`（H.264）。
     *
     * <p>2026-12-02 的真机故障：相机拍的实况（HEVC `hvc1`）发到 iPhone，**播放时是白屏**。
     * 把发出去的那段拿回来验：ffmpeg 完整解码无错、首帧平均 RGB 131/140/135（不是白帧），
     * 说明样本数据没问题，是 iOS 不认这段 HEVC 补片。而苹果自己的实况视频一律是 `avc1`。
     *
     * <p>所以要发出去之前先转成 H.264。判据只看样本条目里的格式四字码，不猜：
     * `avc1`/`avc3` 什么都不用做，其余（`hvc1`/`hev1`/`vp09`/`av01`）一律转。
     */
    public static boolean isAvc(byte[] video) {
        String codec = videoCodec(video);
        return "avc1".equals(codec) || "avc3".equals(codec);
    }

    /** 视频轨的样本格式四字码（`avc1`/`hvc1`…）；读不到返回空串。 */
    public static String videoCodec(byte[] video) {
        if (video == null || video.length < 32) return "";
        int moov = findBox(video, 0, video.length, "moov");
        if (moov < 0) return "";
        int moovEnd = moov + (int) u32(video, moov);
        for (int t = moov + 8; t + 8 <= moovEnd; ) {
            int size = (int) u32(video, t);
            if (size < 8 || t + size > moovEnd) return "";
            if (u32(video, t + 4) == 0x7472616BL && isVideoTrak(video, t + 8, t + size)) {
                int mdia = findBox(video, t + 8, t + size, "mdia");
                if (mdia < 0) return "";
                int minf = findBox(video, mdia + 8, mdia + (int) u32(video, mdia), "minf");
                if (minf < 0) return "";
                int stbl = findBox(video, minf + 8, minf + (int) u32(video, minf), "stbl");
                if (stbl < 0) return "";
                int stsd = findBox(video, stbl + 8, stbl + (int) u32(video, stbl), "stsd");
                if (stsd < 0 || stsd + 24 > video.length) return "";
                // stsd：8 字节头 + 4 版本/标志 + 4 条目数，然后第一条目的 4 字节长度 + 4 字节格式。
                return new String(video, stsd + 20, 4, StandardCharsets.US_ASCII);
            }
            t += size;
        }
        return "";
    }

    /** 在 [from, to) 的直接子 box 里找指定类型，返回它的起点；没有返回 -1。 */
    private static int findBox(byte[] v, int from, int to, String type) {
        for (int i = from; i + 8 <= to; ) {
            long size = u32(v, i);
            int header = 8;
            if (size == 1) {
                if (i + 16 > to) {
                    return -1;
                }
                size = u64(v, i + 8);
                header = 16;
            } else if (size == 0) {
                size = to - i;
            }
            if (size < header || size > (long) (to - i)) {
                return -1;
            }
            if (type.equals(new String(v, i + 4, 4, StandardCharsets.US_ASCII))) {
                return i;
            }
            i += (int) size;
        }
        return -1;
    }

    /** 这条 trak 的 handler_type 是不是 {@code vide}。 */
    private static boolean isVideoTrak(byte[] v, int from, int to) {
        int mdia = findBox(v, from, to, "mdia");
        if (mdia < 0) {
            return false;
        }
        int e = mdia + (int) u32(v, mdia);
        int hdlr = findBox(v, mdia + 8, Math.min(e, v.length), "hdlr");
        return hdlr >= 0 && hdlr + 20 <= v.length && u32(v, hdlr + 16) == 0x76696465L;
    }

    private static long u32(byte[] v, int at) {
        return ((v[at] & 0xFFL) << 24) | ((v[at + 1] & 0xFFL) << 16)
                | ((v[at + 2] & 0xFFL) << 8) | (v[at + 3] & 0xFFL);
    }

    private static long u64(byte[] v, int at) {
        return (u32(v, at) << 32) | u32(v, at + 4);
    }

    /**
     * XMP：模板 = Oplus 相机实况的 XMP 全段（2026-11-26 逐字对照 + 实验 X 验证：
     * 这台相册的解析对 XMP 字节格式敏感——语义相同的单行构造版不认，相机原样的
     * 缩进换行版认）。动态的只有三处视频长度（MotionPhoto 项、OpCamera:VideoLength、
     * MicroVideoOffset）。GainMap 项的长度是相机样本原值（我们没有 gain map 数据段，
     * 判定阶段不校验）。
     */
    private static String xmp(int videoLength) {
        // 相机 XMP 段的原样字节（2026-11-26 从 PJZ110 相机实况样本逐字节提取，只把
        // 三处视频长度改成动态）。相册/微信/抖音/小红书的实况识别对 XMP 的**字节
        // 格式**敏感——语义相同的单行构造版会被相册解析器拒绝（Y1 实验：相机原样
        // 段四家全显示；单行模板全军覆没）。换行、缩进、x:xmptk、xpacket 全部保留。
        String template = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core Test.SNAPSHOT\">\n  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n    <rdf:Description rdf:about=\"\"\n        xmlns:hdrgm=\"http://ns.adobe.com/hdr-gain-map/1.0/\"\n        xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\"\n        xmlns:OpCamera=\"http://ns.oplus.com/photos/1.0/camera/\"\n        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\"\n      hdrgm:Version=\"1.0\"\n      GCamera:MotionPhoto=\"1\"\n      GCamera:MotionPhotoVersion=\"1\"\n      GCamera:MotionPhotoPresentationTimestampUs=\"1065000\"\n      OpCamera:MotionPhotoPrimaryPresentationTimestampUs=\"1065000\"\n      OpCamera:MotionPhotoOwner=\"oplus\"\n      OpCamera:OLivePhotoVersion=\"2\"\n      OpCamera:VideoLength=\"4671312\"\n      OpCamera:MotionPhotoEnable=\"True\"\n      OpCamera:MotionPhotoEditorFlag=\"8\">\n      <Container:Directory>\n        <rdf:Seq>\n          <rdf:li rdf:parseType=\"Resource\">\n            <Container:Item\n              Item:Mime=\"image/jpeg\"\n              Item:Semantic=\"Primary\"\n              Item:Length=\"0\"\n              Item:Padding=\"0\"/>\n          </rdf:li>\n          <rdf:li rdf:parseType=\"Resource\">\n            <Container:Item\n              Item:Mime=\"image/jpeg\"\n              Item:Semantic=\"GainMap\"\n              Item:Length=\"263537\"\n              Item:Padding=\"0\"/>\n          </rdf:li>\n          <rdf:li rdf:parseType=\"Resource\">\n            <Container:Item\n              Item:Mime=\"video/mp4\"\n              Item:Semantic=\"MotionPhoto\"\n              Item:Length=\"4672761\"\n              Item:Padding=\"0\"/>\n          </rdf:li>\n        </rdf:Seq>\n      </Container:Directory>\n    </rdf:Description>\n  </rdf:RDF>\n</x:xmpmeta>\n";
        String len = String.valueOf(videoLength);
        return template.replace("4672761", len).replace("4671312", len);
    }

    /** 把 XMP 文本包成 APP1 段（FF E1 + 长度 + XAP URI + 内容）。 */
    private static byte[] app1(String xmp) {
        byte[] uri = XAP_URI.getBytes(StandardCharsets.US_ASCII);
        byte[] body = xmp.getBytes(StandardCharsets.UTF_8);
        int length = 2 + uri.length + body.length; // 长度字段含自身两字节
        byte[] out = new byte[4 + uri.length + body.length];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xE1;
        out[2] = (byte) ((length >> 8) & 0xFF);
        out[3] = (byte) (length & 0xFF);
        System.arraycopy(uri, 0, out, 4, uri.length);
        System.arraycopy(body, 0, out, 4 + uri.length, body.length);
        return out;
    }

    private static boolean startsWith(byte[] data, int at, String prefix) {
        byte[] head = prefix.getBytes(StandardCharsets.US_ASCII);
        if (at + head.length > data.length) {
            return false;
        }
        for (int i = 0; i < head.length; i++) {
            if (data[at + i] != head[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * 一批成员里找出实况照片的配对：同 stem 的一张图（jpg/jpeg/heic）+ 一段视频
     * （mov）。返回视频名集合（配对成功、将并入图片的），无配对返回空——独立的
     * 视频照常按视频落库，不误伤。
     */
    /**
     * 实况配对：视频名 -> 图名。
     *
     * <p>判据三条**同时**成立（2026-12-02 用户定）：
     * ① 同一个目录；② 同 stem；③ 该目录里有 {@code metadata.plist}。
     *
     * <p># 为什么要 plist
     *
     * <p>只按 stem 配会错配：用户可能同时选了一张照片和一条同名但无关的视频（几十秒那种），
     * 按 stem 会把它当实况嵌进图片，文件白白膨胀。Apple 的实况包是一个 {@code IMG_x.pvt}
     * 目录，里面图、视频、{@code metadata.plist} 三件平级——**plist 是这个包的身份证**，
     * 没有它的同名图 + 视频不是实况。
     *
     * <p># 为什么要按目录分组
     *
     * <p>原来用 stem 做全局 key（{@code putIfAbsent}），一次投递里两个批次各有一份同名实况时
     * 只有一对能配上，另一对退化成「照片 + 一个 mov」。键里带目录就各配各的。
     *
     * <p># 为什么不看时长
     *
     * <p>用户明确要求不做时长判据：实况视频长度各家不一致，拿它当闸门会误杀合法的实况。
     *
     * <p>AppleDouble（{@code ._IMG_x.JPG}）是扩展属性载体，不是内容，既不参与配对，
     * 也不提供 plist 信号。
     */
    public static java.util.Map<String, String> pairs(java.util.List<String> names) {
        java.util.Set<String> packaged = new java.util.HashSet<>();
        java.util.Map<String, String> videos = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> images = new java.util.LinkedHashMap<>();
        for (String name : names) {
            if (isAppleDouble(name)) {
                continue;
            }
            if (isPlistMarker(name)) {
                packaged.add(dirOf(name));
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            String file = lower.substring(lower.lastIndexOf('/') + 1);
            int dot = file.lastIndexOf('.');
            if (dot <= 0) {
                continue;
            }
            String stem = file.substring(0, dot);
            String ext = file.substring(dot + 1);
            String key = dirOf(name) + "/" + stem;
            if (ext.equals("mov")) {
                videos.putIfAbsent(key, name);
            } else if (ext.equals("jpg") || ext.equals("jpeg") || ext.equals("heic")
                    || ext.equals("heif")) {
                images.putIfAbsent(key, name);
            }
        }
        java.util.Map<String, String> map = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, String> video : videos.entrySet()) {
            String image = images.get(video.getKey());
            if (image != null && packaged.contains(dirOf(video.getValue()))) {
                map.put(video.getValue(), image);
            }
        }
        return map;
    }

    /** 名字所在的目录，根目录返回空串。配对要按目录分组，所以单独抽出来。 */
    private static String dirOf(String name) {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? "" : name.substring(0, slash);
    }

    /** Live Photo 包的标记文件（metadata.plist），不落库。 */
    public static boolean isPlistMarker(String name) {
        String file = name.toLowerCase(Locale.ROOT);
        return file.endsWith("/metadata.plist") || file.equals("metadata.plist");
    }

    /**
     * AppleDouble 元数据成员（.{@code _IMG_xxx.JPG}、{@code ._IMG_xxx.pvt}）：
     * .pvt 包里 macOS/iOS 的扩展属性载体，不是内容，不落库（会变成 Download 里的
     * 垃圾文件）。
     */
    public static boolean isAppleDouble(String name) {
        String file = name.toLowerCase(Locale.ROOT);
        int slash = file.lastIndexOf('/');
        String base = file.substring(slash + 1);
        return base.startsWith("._");
    }
}
