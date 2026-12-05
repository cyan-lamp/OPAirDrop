package com.oshare.airdrop.live;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 封面 JPEG 的水平镜像：只重编码主图的扫描像素，其余结构一个字节不动。
 *
 * <p># 输入是什么
 *
 * <p>相机/相册交出来的 OPPO-HDR 静图：一个 SOI，段链
 * （APP1 EXIF、APP1 XMP、APP0、APP2 ICC、APP2 MPF、DQT、SOF、DHT、SOS+扫描、EOI），
 * 紧接着**第二张完整 JPEG**（GainMap，增益图），主图尾部没有任何附加视频。
 * MPF 的 entry1 指向那张增益图，XMP 的 {@code Container:Item[Semantic=GainMap]}
 * 用 {@code Item:Length} 声明它的长度。
 *
 * <p># 为什么不能整图重编码
 *
 * <p>2026-12-01 的 mirror-fixed6 就是这么坏的：PIL 把整张图重新编码，只留下主图，
 * MPF 里 {@code NumberOfImages=2} 和指向旧偏移的条目却还在。微信/抖音/小红书按那条
 * 失效条目去找「缩略图」，读到的是主图里的任意一段字节，显示成另一张图；播放器按
 * 损坏的多图结构解析，能显示实况却播不了。所以这一版只做三件事：
 *
 * <ol>
 *   <li>主图像素水平翻转并重编码——DQT/DHT/SOF/SOS 与扫描数据**用编码器新生成的**，
 *       不能把新扫描数据接在旧表后面（量化表/霍夫曼表对不上，解码器出来的是一团噪点）；</li>
 *   <li>APP 段（EXIF/XMP/ICC/MPF）逐字节照抄，GainMap 那段整块照搬；</li>
 *   <li>MPF entry1 的 offset 按 TIFF 字节序重算成「增益图 SOI 相对 MPF TIFF 头」
 *       ——TIFF 字节序是 MM 或 II，都按各自的字节序写。</li>
 * </ol>
 *
 * <p># 什么时候拒绝
 *
 * <p>「不可安全处理就返回失败」是这里的硬约束，因为没有一条兜底路径能写出一个
 * 「大概能用」的结果：写坏的实况会以「相册里显示另一张图」的形式交付给用户，
 * 比失败难查得多。下列情形一律 {@link IOException}：
 * 主图不是单扫描 baseline（渐进式/多扫描的扫描数据没法整段搬）、主图或增益图段链
 * 里出现不认识的结构、缺 MPF 或 XMP、MPF 不是「两张图」的描述、entry1 与 XMP 声明的
 * 长度和实际增益图不一致、增益图之后还有别的字节（尾随视频不归这里管）、
 * EXIF 方向不是 1（像素镜像没法用方向标签表达，改了就是错）。
 *
 * <p># 桌面测试的边界
 *
 * <p>{@link #mirror} 走 Android {@code Bitmap}，桌面 JVM 上 {@code android.jar} 是
 * 空实现，调用会抛 {@code RuntimeException("Stub!")}。所以纯结构层拆在
 * {@link #rebuild} 上：输入「原图字节 + 已镜像的编码结果」，输出最终字节，不碰
 * Bitmap；`MirrorCoverTest` 在桌面上逐条覆盖它。像素是否真的左右对调、编码质量
 * 这些只能靠真机/仪器测试——那不是结构测试能替代的部分，见测试类的类注释。
 */
public final class MirrorCover {

    private MirrorCover() {}

    /** XMP 段的命名空间前缀（APP1 payload 开头，NUL 结尾）。 */
    private static final String XAP = "http://ns.adobe.com/xap/1.0/\0";

    /**
     * 把封面主图水平镜像，保住 GainMap、EXIF/XMP/ICC 与 MPF 偏移。
     *
     * @param jpeg 输入：主图 + 紧随其后的 GainMap，末尾没有视频
     * @return 镜像后的同构 JPEG 字节
     * @throws IOException 结构不受支持或无法安全处理（不返回写坏的结果）
     */
    public static byte[] mirror(byte[] jpeg) throws IOException {
        Pair source = parsePair(jpeg);
        Bitmap original = BitmapFactory.decodeByteArray(jpeg, 0, source.primaryEnd);
        if (original == null) {
            throw new IOException("主图无法解码");
        }
        Bitmap flipped = null;
        try {
            Matrix mirror = new Matrix();
            mirror.setScale(-1, 1);
            // 过一遍 Matrix 而不是逐像素循环：同样的结果，且滤镜参数走硬件路径。
            flipped = Bitmap.createBitmap(original, 0, 0, original.getWidth(),
                    original.getHeight(), mirror, true);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream(jpeg.length);
            if (!flipped.compress(Bitmap.CompressFormat.JPEG, 95, encoded)) {
                throw new IOException("镜像图无法编码为 JPEG");
            }
            return rebuild(jpeg, encoded.toByteArray());
        } catch (RuntimeException failure) {
            // BitmapFactory/Matrix 在内存不足、尺寸超限时抛的是 RuntimeException；
            // 调用方只需要一种失败，别让它猜是 IOException 还是别的。
            throw new IOException("镜像主图失败：" + failure, failure);
        } finally {
            if (flipped != null && flipped != original) {
                flipped.recycle();
            }
            original.recycle();
        }
    }

    /**
     * fixed10 路径：主图已是正确方向，只翻增益图。输入不得带尾部视频。
     * 主图像素和视频不经此方法处理；MPF entry1 的 size、offset 与 XMP 长度须同时匹配。
     */
    public static byte[] mirrorGainOnly(byte[] jpeg) throws IOException {
        Pair pair = parsePair(jpeg);
        byte[] gain = java.util.Arrays.copyOfRange(jpeg, pair.primaryEnd, pair.gainEnd);
        Bitmap source = BitmapFactory.decodeByteArray(gain, 0, gain.length);
        if (source == null) throw new IOException("增益图无法解码");
        Bitmap flipped = null;
        try {
            Matrix mirror = new Matrix();
            mirror.setScale(-1, 1);
            flipped = Bitmap.createBitmap(source, 0, 0, source.getWidth(),
                    source.getHeight(), mirror, true);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream(gain.length);
            if (!flipped.compress(Bitmap.CompressFormat.JPEG, 95, encoded)) {
                throw new IOException("增益图无法编码");
            }
            return rebuildGainOnly(jpeg, encoded.toByteArray());
        } catch (RuntimeException failure) {
            throw new IOException("翻转增益图失败", failure);
        } finally {
            if (flipped != null && flipped != source) flipped.recycle();
            source.recycle();
        }
    }

    /** 纯字节层：给已翻转的增益图接回原 APP 元数据并同步主图 MPF/XMP。 */
    public static byte[] rebuildGainOnly(byte[] jpeg, byte[] encodedGain) throws IOException {
        Pair pair = parsePair(jpeg);
        Jpeg encoded = parse(encodedGain, 0);
        if (!encoded.baseline || encoded.primaryEnd != encodedGain.length) {
            throw new IOException("编码结果不是单张 baseline JPEG");
        }
        int oldGainLength = pair.gainEnd - pair.primaryEnd;
        byte[] originalGain = java.util.Arrays.copyOfRange(jpeg, pair.primaryEnd, pair.gainEnd);
        Jpeg gain = parse(originalGain, 0);
        ByteArrayOutputStream rebuilt = new ByteArrayOutputStream(encodedGain.length + 1024);
        rebuilt.write(0xFF);
        rebuilt.write(0xD8);
        for (Segment segment : gain.segments) {
            if ((segment.marker >= 0xE0 && segment.marker <= 0xEF) || segment.marker == 0xFE) {
                rebuilt.write(originalGain, segment.start, segment.end - segment.start);
            }
        }
        for (Segment segment : encoded.segments) {
            if (segment.marker < 0xE0 || segment.marker > 0xEF) {
                if (segment.marker != 0xFE) {
                    rebuilt.write(encodedGain, segment.start, segment.end - segment.start);
                }
            }
        }
        rebuilt.write(encodedGain, encoded.sos, encoded.primaryEnd - encoded.sos);
        byte[] newGain = rebuilt.toByteArray();
        if (newGain.length == 0 || newGain.length > 0xFFFFFFFFL) {
            throw new IOException("增益图长度异常");
        }
        byte[] result = new byte[pair.primaryEnd + newGain.length];
        System.arraycopy(jpeg, 0, result, 0, pair.primaryEnd);
        System.arraycopy(newGain, 0, result, pair.primaryEnd, newGain.length);
        for (Segment segment : pair.jpeg.segments) {
            if (segment.marker == 0xE2 && matches(result, segment.start + 4, "MPF\0")) {
                int tiff = segment.start + 8;
                int entry = mpEntry(result, tiff, segment.end);
                write32(result, entry + 16 + 4, newGain.length, tiff);
                write32(result, entry + 16 + 8, pair.primaryEnd - (long) tiff, tiff);
            } else if (segment.marker == 0xE1 && matches(result, segment.start + 4, XAP)) {
                int start = segment.start + 4 + 29;
                String xmp = new String(result, start, segment.end - start, StandardCharsets.UTF_8);
                Matcher item = Pattern.compile("<Container:Item\\b[^>]*/>", Pattern.DOTALL).matcher(xmp);
                int hits = 0;
                while (item.find()) {
                    if (!item.group().contains("Item:Semantic=\"GainMap\"")) continue;
                    Matcher length = Pattern.compile("Item:Length=\"([0-9]+)\"").matcher(item.group());
                    if (!length.find()) throw new IOException("XMP 增益图缺长度");
                    String before = length.group(1);
                    String after = Integer.toString(newGain.length);
                    if (before.length() != after.length()) {
                        throw new IOException("增益图长度位数变化，需要重建 XMP APP1");
                    }
                    int digitAt = start + item.start() + length.start(1);
                    System.arraycopy(after.getBytes(StandardCharsets.US_ASCII), 0,
                            result, digitAt, after.length());
                    hits++;
                }
                if (hits != 1) throw new IOException("XMP GainMap 项数量异常：" + hits);
            }
        }
        Pair checked = parsePair(result);
        if (checked.primaryEnd != pair.primaryEnd || oldGainLength == 0) {
            throw new IOException("增益图翻转后结构不一致");
        }
        return result;
    }

    /**
     * 判断一份「iPhone 发来的实况静图」是不是**前置自拍**，需要拍平镜像。
     *
     * <p>2026-12-01 用四张真机样本定下的判据，两个条件**必须同时成立**：
     *
     * <pre>
     *   EXIF Orientation ∈ {5, 7}   —— 这两种都含「水平镜像」
     *   视频 tkhd 矩阵行列式 &lt; 0 —— 反射矩阵，同样表示镜像
     * </pre>
     *
     * <p>实测对照：
     * <ul>
     *   <li>{@code IMG_1793}（iPhone 前置）：Orientation 5 + det&lt;0 → 命中</li>
     *   <li>{@code IMG_0481}（iPhone 前置）：Orientation 5 + det&lt;0 → 命中</li>
     *   <li>{@code IMG_0202}（iPhone 后置）：Orientation 6 + det&gt;0 → 不命中</li>
     * </ul>
     *
     * <p>为什么要求两个都成立：单看 Orientation 会把「带旋转的后置」也算进来（6 和 8
     * 也是常见值），单看矩阵则对没有矩阵变化的样本失效。两个一起才把后置排除掉。
     *
     * @param jpeg  静图字节（含 EXIF）
     * @param video 配对视频字节（可为 null，此时只看 Orientation，仍要求它是 5 或 7）
     */
    public static boolean looksLikeFrontCamera(byte[] jpeg, byte[] video) {
        int orientation = orientationOf(jpeg);
        if (orientation != 5 && orientation != 7) {
            return false;
        }
        if (video == null || video.length < 8) {
            // 没有视频就只剩一个证据，够不上「同时成立」；交给调用方决定要不要处理。
            return false;
        }
        return videoMatrixMirrored(video);
    }

    /** 读 EXIF 的 Orientation，读不到返回 -1。 */
    public static int orientationOf(byte[] jpeg) {
        try {
            int at = 2;
            while (at + 4 <= jpeg.length) {
                if ((jpeg[at] & 0xFF) != 0xFF) {
                    return -1;
                }
                int marker = jpeg[at + 1] & 0xFF;
                if (marker == 0xDA || marker == 0xD9) {
                    return -1;
                }
                int length = be16(jpeg, at + 2);
                if (length < 2 || at + 2 + length > jpeg.length) {
                    return -1;
                }
                if (marker == 0xE1 && matches(jpeg, at + 4, "Exif\0\0")) {
                    int tiff = at + 10;
                    if (tiff + 8 > jpeg.length) {
                        return -1;
                    }
                    if (read16(jpeg, tiff + 2, tiff) != 42) {
                        return -1;
                    }
                    long ifdOffset = read32OrMinus(jpeg, tiff + 4, tiff);
                    if (ifdOffset < 0) {
                        return -1;
                    }
                    int ifd = tiff + (int) ifdOffset;
                    if (ifd < 0 || ifd + 2 > jpeg.length) {
                        return -1;
                    }
                    int count = read16(jpeg, ifd, tiff);
                    if (count > (jpeg.length - ifd - 2) / 12) {
                        return -1;
                    }
                    for (int i = 0; i < count; i++) {
                        int cell = ifd + 2 + i * 12;
                        if (cell + 12 > jpeg.length) {
                            return -1;
                        }
                        if (read16(jpeg, cell, tiff) == 0x0112) {
                            return read16(jpeg, cell + 8, tiff);
                        }
                    }
                    return -1;
                }
                at += 2 + length;
            }
        } catch (RuntimeException ignored) {
            // 结构不认识就当「不知道」，不猜。
        }
        return -1;
    }

    /** 视频轨 tkhd 矩阵的行列式是否为负（反射 = 镜像）。 */
    public static boolean videoMatrixMirrored(byte[] video) {
        try {
            int moov = -1;
            int at = 0;
            while (at + 8 <= video.length) {
                long size = be32(video, at);
                int header = 8;
                if (size == 1) {
                    if (at + 16 > video.length) {
                        return false;
                    }
                    size = ((long) be32(video, at + 8) << 32) | be32(video, at + 12);
                    header = 16;
                } else if (size == 0) {
                    size = video.length - at;
                }
                if (size < header || size > (long) (video.length - at)) {
                    return false;
                }
                if (matches(video, at + 4, "moov")) {
                    moov = at;
                    break;
                }
                at += (int) size;
            }
            if (moov < 0) {
                return false;
            }
            int body = moov + 8;
            int end = moov + (int) be32(video, moov);
            for (int t = body; t + 8 <= end; ) {
                long size = be32(video, t);
                if (size < 8 || t + size > end) {
                    return false;
                }
                if (matches(video, t + 4, "trak") && handlerOf(video, t, (int) size, end)) {
                    int k = indexOfIn(video, t, (int) (t + size), "tkhd");
                    if (k < 0) {
                        return false;
                    }
                    int version = video[k + 4] & 0xFF;
                    int matrix = k + 4 + (version == 0 ? 40 : version == 1 ? 52 : -1);
                    if (version > 1 || matrix < 0 || matrix + 36 > t + size) {
                        return false;
                    }
                    // 只需左上 2×2 的符号。固定点数值通常为 ±65536；完整 3×3
                    // 再乘 w=1073741824 会让 long 溢出，结果的正负不可信。
                    long a = (int) be32(video, matrix);
                    long b = (int) be32(video, matrix + 4);
                    long c = (int) be32(video, matrix + 12);
                    long d = (int) be32(video, matrix + 16);
                    return a * d - b * c < 0;
                }
                t += (int) size;
            }
        } catch (RuntimeException ignored) {
            // 同上：结构不认识就不动这张图。
        }
        return false;
    }

    /** 这条 trak 的 handler_type 是不是 `vide`。 */
    private static boolean handlerOf(byte[] video, int trak, int size, int end) {
        int mdia = indexOfIn(video, trak, trak + size, "mdia");
        if (mdia < 0) {
            return false;
        }
        int hdlr = indexOfIn(video, mdia, trak + size, "hdlr");
        return hdlr > 0 && hdlr + 16 <= end && matches(video, hdlr + 12, "vide");
    }

    /** 在 [from, to) 里找 4 字节标记，返回其位置（-1 表示没有）。 */
    private static int indexOfIn(byte[] data, int from, int to, String text) {
        byte[] key = text.getBytes(StandardCharsets.US_ASCII);
        for (int at = Math.max(0, from); at + key.length <= Math.min(to, data.length); at++) {
            boolean same = true;
            for (int i = 0; i < key.length; i++) {
                if (data[at + i] != key[i]) {
                    same = false;
                    break;
                }
            }
            if (same) {
                return at;
            }
        }
        return -1;
    }

    private static long be32(byte[] data, int at) {
        return ((data[at] & 0xFFL) << 24) | ((data[at + 1] & 0xFFL) << 16)
                | ((data[at + 2] & 0xFFL) << 8) | (data[at + 3] & 0xFFL);
    }

    /** read32 的「读不到就 -1」版本，供不抛异常判据方法使用。 */
    private static long read32OrMinus(byte[] data, int at, int tiff) {
        try {
            return read32(data, at, tiff, data.length);
        } catch (IOException | RuntimeException unreadable) {
            return -1;
        }
    }

    /**
     * 结构层：把「已镜像的编码结果」的表与扫描数据接到原图的 APP 段后面，并修正 MPF。
     *
     * <p>拆出来是为了让桌面 JVM 能测：这条路径只用字节，不碰 Android 图形栈。
     *
     * @param source  原图（主图 + GainMap）
     * @param encoded 已完成像素镜像的完整 JPEG（单扫描 baseline）
     */
    public static byte[] rebuild(byte[] source, byte[] encoded) throws IOException {
        Pair input = parsePair(source);
        Jpeg fresh = parse(encoded, 0);
        if (fresh.primaryEnd != encoded.length) {
            throw new IOException("编码结果不是单张 JPEG");
        }
        if (!fresh.baseline) {
            throw new IOException("编码结果不是单扫描 baseline JPEG");
        }

        // 顺序：APP/COM 照抄 → 编码器的表与扫描数据 → 原 GainMap。
        ByteArrayOutputStream primary = new ByteArrayOutputStream(encoded.length);
        primary.write(0xFF);
        primary.write(0xD8);
        for (Segment segment : input.jpeg.segments) {
            if (segment.marker >= 0xE0 && segment.marker <= 0xEF || segment.marker == 0xFE) {
                primary.write(source, segment.start, segment.end - segment.start);
            }
        }
        for (Segment segment : fresh.segments) {
            if (segment.marker < 0xE0 || segment.marker > 0xEF) {
                if (segment.marker != 0xFE) {
                    primary.write(encoded, segment.start, segment.end - segment.start);
                }
            }
        }
        primary.write(encoded, fresh.sos, fresh.primaryEnd - fresh.sos);
        byte[] head = primary.toByteArray();

        // MPF 的 TIFF 起点由拼出来的字节决定（段长会随编码器变），不手算。
        int tiffAt = -1;
        for (int at = 2; at + 4 <= head.length; ) {
            if (u8(head, at) != 0xFF) {
                throw new IOException("拼接后段链损坏");
            }
            int marker = u8(head, at + 1);
            if (marker == 0xDA) {
                break;
            }
            int length = be16(head, at + 2);
            if (length < 2 || length > head.length - at - 2) {
                throw new IOException("拼接后段越界");
            }
            if (marker == 0xE2 && matches(head, at + 4, "MPF\0")) {
                if (tiffAt >= 0) {
                    throw new IOException("拼出了两个 MPF 段");
                }
                tiffAt = at + 8;
                patchMpf(head, tiffAt, at + 2 + length, head.length);
            }
            at += 2 + length;
        }
        if (tiffAt < 0) {
            throw new IOException("拼接后 MPF 段消失");
        }

        int gain = input.primaryEnd;
        byte[] out = new byte[head.length + input.gainEnd - gain];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(source, gain, out, head.length, input.gainEnd - gain);

        // 自校验：偏移、长度、段数都要在最终字节上成立，否则这张图不能交出去。
        Pair checked = parsePair(out);
        if (checked.primaryEnd != head.length) {
            throw new IOException("输出主图长度与 MPF 计算不符");
        }
        return out;
    }

    /** iPhone 前置 EXIF=5/7：两张图同做对角线转置（5=transpose，7=transverse），并丢弃其余 MPF 辅助图。输入不含视频。 */
    public static byte[] flattenFront(byte[] image) throws IOException {
        boolean transverse = orientationOf(image) == 7;
        // 单张主图也要能拍平：iPhone 前置实况里有一类**没有增益图、也没有 MPF**的
        // （2026-12-02 22:21 的 IMG_0518.JPG 就是：`grep MPF` 零命中，主图 EOI 就是文件尾）。
        // 只按「两张图」写死，这类会以 `MPF 缺失` 抛出去，配对好的实况又被拆成图 + 视频两份。
        // 没有第二张图就没有偏移要重算，转置像素、把方向与尺寸归一即可。
        Jpeg primary = parse(image, 0);
        if (primary.primaryEnd == image.length) {
            return rebuildSingle(image, transposeJpeg(image, transverse));
        }
        Front front = parseFront(image);
        byte[] main = java.util.Arrays.copyOf(image, front.primaryEnd);
        byte[] gain = java.util.Arrays.copyOfRange(image, front.primaryEnd, front.gainEnd);
        return rebuildFront(image, transposeJpeg(main, transverse), transposeJpeg(gain, transverse));
    }

    /**
     * 单图拍平的字节级部分：APP 段（含 EXIF）照抄原图，扫描数据用转置后的那一份，
     * 然后把 EXIF 里还写着的 {@code Orientation=5} 与旧尺寸改掉。
     *
     * <p>不碰 MPF——这张图本来就没有；增益图整段不存在，所以也没有偏移要重算。
     * 与[双图那条](#rebuild(byte[], byte[]))共用 {@link #patchFrontExif} 的目的是
     * 「方向与尺寸只有一处改写逻辑」，两边不可能说出不同的数。
     */
    public static byte[] rebuildSingle(byte[] source, byte[] encoded) throws IOException {
        Jpeg fresh = parse(encoded, 0);
        if (fresh.primaryEnd != encoded.length) {
            throw new IOException("编码结果不是单张 JPEG");
        }
        if (!fresh.baseline) {
            throw new IOException("编码结果不是单扫描 baseline JPEG");
        }
        Jpeg original = parse(source, 0);

        ByteArrayOutputStream out = new ByteArrayOutputStream(encoded.length);
        out.write(0xFF);
        out.write(0xD8);
        for (Segment segment : original.segments) {
            if (segment.marker >= 0xE0 && segment.marker <= 0xEF || segment.marker == 0xFE) {
                out.write(source, segment.start, segment.end - segment.start);
            }
        }
        for (Segment segment : fresh.segments) {
            if (segment.marker < 0xE0 || segment.marker > 0xEF) {
                if (segment.marker != 0xFE) {
                    out.write(encoded, segment.start, segment.end - segment.start);
                }
            }
        }
        out.write(encoded, fresh.sos, fresh.primaryEnd - fresh.sos);
        byte[] result = out.toByteArray();

        // EXIF 现在在结果里的位置由拼接决定，不按原偏移推算。
        Segment exif = null;
        for (int at = 2; at + 4 <= result.length; ) {
            if (u8(result, at) != 0xFF) {
                throw new IOException("拼接后段链损坏");
            }
            int marker = u8(result, at + 1);
            if (marker == 0xDA) {
                break;
            }
            int length = be16(result, at + 2);
            if (length < 2 || length > result.length - at - 2) {
                throw new IOException("拼接后段越界");
            }
            if (marker == 0xE1 && matches(result, at + 4, "Exif\0\0")) {
                exif = new Segment(at, at + 2 + length, marker);
                break;
            }
            at += 2 + length;
        }
        if (exif == null) {
            throw new IOException("拍平后 EXIF 缺失");
        }
        // 传进去的必须是**结果里**那张 JPEG：`patchFrontExif` 从 SOF 取尺寸，而段的偏移
        // 都相对于它拿到的那个缓冲。用编码结果的原偏移会在拼好的图上读错位置。
        patchFrontExif(result, exif, parse(result, 0));
        return result;
    }

    private static byte[] transposeJpeg(byte[] jpeg, boolean transverse) throws IOException {
        Bitmap source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        if (source == null) throw new IOException("前置图无法解码");
        Bitmap flat = null;
        try {
            Matrix transpose = new Matrix();
            transpose.setValues(transverse
                    ? new float[] {0, -1, 0, -1, 0, 0, 0, 0, 1}
                    : new float[] {0, 1, 0, 1, 0, 0, 0, 0, 1});
            flat = Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(),
                    transpose, true);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            if (!flat.compress(Bitmap.CompressFormat.JPEG, 95, encoded)) {
                throw new IOException("前置图无法编码");
            }
            return encoded.toByteArray();
        } catch (RuntimeException failure) {
            throw new IOException("前置图转置失败", failure);
        } finally {
            if (flat != null && flat != source) flat.recycle();
            source.recycle();
        }
    }

    /**
     * 拍平输出的自校验：两张图、边界对齐、MPF 指向增益图、方向已归一。
     *
     * <p>不看 XMP——拍平不负责它，{@link MotionPhoto} 会在合成时重建。
     */
    private static void checkTwoPictureStructure(byte[] data) throws IOException {
        Jpeg primary = parse(data, 0);
        if (!primary.baseline) throw new IOException("拍平后主图不是 baseline JPEG");
        if (primary.primaryEnd >= data.length)
            throw new IOException("拍平后主图之后没有增益图");
        Jpeg gain = parse(data, primary.primaryEnd);
        if (!gain.baseline) throw new IOException("拍平后增益图不是 baseline JPEG");
        if (gain.primaryEnd != data.length)
            throw new IOException("拍平后增益图之后还有 "
                    + (data.length - gain.primaryEnd) + " 字节");

        int tiff = -1;
        int end = -1;
        for (Segment segment : primary.segments) {
            if (segment.marker == 0xE2 && matches(data, segment.start + 4, "MPF\0")) {
                if (tiff >= 0) throw new IOException("拍平后 MPF 重复");
                tiff = segment.start + 8;
                end = segment.end;
            }
        }
        if (tiff < 0) throw new IOException("拍平后 MPF 缺失");
        int entry = mpEntry(data, tiff, end);
        long size = read32(data, entry + 16 + 4, tiff, end);
        long offset = read32(data, entry + 16 + 8, tiff, end);
        int gainLength = data.length - primary.primaryEnd;
        if (size != gainLength)
            throw new IOException("拍平后 MPF 长度 " + size + "，实际 " + gainLength);
        if (offset != primary.primaryEnd - (long) tiff)
            throw new IOException("拍平后 MPF 偏移 " + offset + "，应为 "
                    + (primary.primaryEnd - (long) tiff));
        int orientation = orientationOf(data);
        if (orientation != 1 && orientation != -1)
            throw new IOException("拍平后 EXIF 方向仍是 " + orientation);
    }

    /** JVM 可测结构层；encodedPrimary/encodedGain 均已做 EXIF=5 的像素转置。 */
    public static byte[] rebuildFront(byte[] image, byte[] encodedPrimary, byte[] encodedGain)
            throws IOException {
        Front front = parseFront(image);
        Jpeg fresh = parse(encodedPrimary, 0);
        Jpeg gainFresh = parse(encodedGain, 0);
        if (!fresh.baseline || fresh.primaryEnd != encodedPrimary.length
                || !gainFresh.baseline || gainFresh.primaryEnd != encodedGain.length) {
            throw new IOException("编码结果不是单张 baseline JPEG");
        }
        byte[] primary = spliceJpeg(image, front.jpeg, encodedPrimary, fresh);
        byte[] gainSource = java.util.Arrays.copyOfRange(image, front.primaryEnd, front.gainEnd);
        byte[] gain = spliceJpeg(gainSource, parse(gainSource, 0), encodedGain, gainFresh);
        // 先修改等长的 EXIF，然后扩展 XMP；MPF TIFF 的最终位置必须在扩展后重新定位。
        Jpeg head = parse(primary, 0);
        for (Segment segment : head.segments) {
            if (segment.marker == 0xE1 && matches(primary, segment.start + 4, "Exif\0\0")) {
                patchFrontExif(primary, segment, head);
            }
        }
        // XMP 不在这里写：合成流程（{@link MotionPhoto#make(byte[], byte[], int)}）
        // 会按最终视频长度重建一份**带 GainMap 项**的 XMP。
        //
        // 原来这里往原 XMP 里插 GainMap 项，两个前提都不成立：原始 iPhone 静图
        // 通常**根本没有 XMP 段**（2026-12-01 的 IMG_8750 就是），而即便有，合成时
        // 也会整段换掉——插进去的长度声明活不到最终文件里。
        head = parse(primary, 0);
        int mpfCount = 0;
        for (Segment segment : head.segments) {
            if (segment.marker == 0xE2 && matches(primary, segment.start + 4, "MPF\0")) {
                patchFrontMpf(primary, segment, gain.length);
                mpfCount++;
            }
        }
        if (mpfCount != 1) throw new IOException("MPF 段缺失或重复");
        byte[] result = new byte[primary.length + gain.length];
        System.arraycopy(primary, 0, result, 0, primary.length);
        System.arraycopy(gain, 0, result, primary.length, gain.length);
        // 不能用 parsePair 自校验：那条路径要求 XMP 里已有 GainMap 项，而这里的
        // 输出**故意不带 XMP**——XMP 由合成流程按最终视频长度统一生成。
        checkTwoPictureStructure(result);
        return result;
    }

    private static byte[] spliceJpeg(byte[] original, Jpeg old, byte[] encoded, Jpeg fresh)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(encoded.length + 32768);
        out.write(0xFF);
        out.write(0xD8);
        for (Segment segment : old.segments) {
            if (segment.marker >= 0xE0 && segment.marker <= 0xEF || segment.marker == 0xFE)
                out.write(original, segment.start, segment.end - segment.start);
        }
        for (Segment segment : fresh.segments) {
            if (!(segment.marker >= 0xE0 && segment.marker <= 0xEF) && segment.marker != 0xFE)
                out.write(encoded, segment.start, segment.end - segment.start);
        }
        out.write(encoded, fresh.sos, fresh.primaryEnd - fresh.sos);
        return out.toByteArray();
    }

    private static Front parseFront(byte[] image) throws IOException {
        Jpeg primary = parse(image, 0);
        if (!primary.baseline || orientationOf(image) != 5) {
            throw new IOException("前置主图必须是 EXIF=5 的 baseline JPEG");
        }
        int tiff = -1, end = -1;
        for (Segment segment : primary.segments) {
            if (segment.marker == 0xE2 && matches(image, segment.start + 4, "MPF\0")) {
                if (tiff >= 0) throw new IOException("MPF 重复");
                tiff = segment.start + 8;
                end = segment.end;
            }
        }
        if (tiff < 0) throw new IOException("MPF 缺失");
        int ifd = tiff + (int) read32(image, tiff + 4, tiff, end);
        if (ifd < tiff || ifd > end - 2) throw new IOException("MPF IFD 越界");
        int count = read16(image, ifd, tiff);
        if (count > (end - ifd - 2) / 12) throw new IOException("MPF IFD 截断");
        int entries = -1;
        int pictures = 0;
        int records = 0;
        for (int i = 0; i < count; i++) {
            int cell = ifd + 2 + 12 * i;
            int tag = read16(image, cell, tiff);
            if (tag == 0xB001) {
                long n = read32(image, cell + 8, tiff, end);
                if (n > Integer.MAX_VALUE) throw new IOException("MPF 图片数越界");
                pictures = (int) n;
            }
            if (tag == 0xB002) {
                // iPhone 实况的附图数量随拍摄模式变化：2 图（主图 + 增益图）与 8 图
                // （再加深度图与人像蒙版）都实测出现过。这里只要求「至少两条整记录」，
                // 不能把图数写死——写死 8 图会让 2 图样本整条路径直接失败。
                long bytes = read32(image, cell + 4, tiff, end);
                if (bytes < 32 || bytes % 16 != 0)
                    throw new IOException("MPF entry 表不是整条记录（" + bytes + " 字节）");
                entries = tiff + (int) read32(image, cell + 8, tiff, end);
                records = (int) (bytes / 16);
            }
        }
        if (pictures < 2 || records < 2)
            throw new IOException("MPF 图片数不足（" + pictures + "）");
        if (entries < tiff || entries > end - 32)
            throw new IOException("MPF 图片记录无效");
        int gainAt = tiff + (int) read32(image, entries + 24, tiff, end);
        int gainSize = (int) read32(image, entries + 20, tiff, end);
        if (gainAt != primary.primaryEnd || gainSize <= 0 || gainSize > image.length - gainAt)
            throw new IOException("Apple GainMap 的 MPF 位置错误");
        Jpeg gain = parse(image, gainAt);
        if (!gain.baseline || gain.primaryEnd != gainAt + gainSize)
            throw new IOException("Apple GainMap 不是完整 JPEG");
        if (records > 2) {
            // 第 3 条起是深度图/人像蒙版等辅助图，必须紧接在增益图之后。
            int third = tiff + (int) read32(image, entries + 40, tiff, end);
            if (third != gain.primaryEnd || third < 0 || third + 1 >= image.length
                    || u8(image, third) != 0xFF || u8(image, third + 1) != 0xD8)
                throw new IOException("MPF 辅助图位置错误");
        } else if (gain.primaryEnd != image.length) {
            // 两图结构后面不该再有东西：尾随视频归合成流程管，不归封面拍平。
            throw new IOException("两图结构之后还有 "
                    + (image.length - gain.primaryEnd) + " 字节");
        }
        return new Front(primary, primary.primaryEnd, gain.primaryEnd);
    }

    private static void patchFrontExif(byte[] data, Segment segment, Jpeg primary)
            throws IOException {
        int tiff = segment.start + 10;
        int ifd = tiff + (int) read32(data, tiff + 4, tiff, segment.end);
        if (ifd < tiff || ifd > segment.end - 2) throw new IOException("EXIF IFD 越界");
        int count = read16(data, ifd, tiff);
        if (count > (segment.end - ifd - 6) / 12) throw new IOException("EXIF IFD 截断");
        boolean orientation = false;
        int width = be16FromSof(data, primary, 3);
        int height = be16FromSof(data, primary, 1);
        for (int i = 0; i < count; i++) {
            int cell = ifd + 2 + 12 * i;
            int tag = read16(data, cell, tiff);
            if (tag == 0x0112) {
                if (read16(data, cell + 2, tiff) != 3
                        || read32(data, cell + 4, tiff, segment.end) != 1)
                    throw new IOException("EXIF Orientation 类型不是单个 SHORT");
                write16(data, cell + 8, 1, tiff);
                orientation = true;
            } else if (tag == 0x0100 || tag == 0x0101) {
                // 这两条 EXIF 允许 SHORT 也允许 LONG。原来只认 LONG，遇到 SHORT 就把整次
                // 拍平判失败——而尺寸的真值是 SOF，这里只是给查看器看的，不值得为它的
                // 类型把一对配好的实况拆掉。
                if (read32(data, cell + 4, tiff, segment.end) != 1) continue;
                int type = read16(data, cell + 2, tiff);
                int value = tag == 0x0100 ? width : height;
                if (type == 4) {
                    write32(data, cell + 8, value, tiff);
                } else if (type == 3) {
                    write16(data, cell + 8, value & 0xFFFF, tiff);
                }
            } else if (tag == 0x8769) {
                int sub = tiff + (int) read32(data, cell + 8, tiff, segment.end);
                if (sub < tiff || sub > segment.end - 2) throw new IOException("EXIF 子 IFD 越界");
                int n = read16(data, sub, tiff);
                if (n > (segment.end - sub - 2) / 12) throw new IOException("EXIF 子 IFD 截断");
                for (int j = 0; j < n; j++) {
                    int tagAt = sub + 2 + 12 * j;
                    int subTag = read16(data, tagAt, tiff);
                    if (subTag != 0xA002 && subTag != 0xA003) continue;
                    if (read32(data, tagAt + 4, tiff, segment.end) != 1) continue;
                    int type = read16(data, tagAt + 2, tiff);
                    int value = subTag == 0xA002 ? width : height;
                    if (type == 4) {
                        write32(data, tagAt + 8, value, tiff);
                    } else if (type == 3) {
                        write16(data, tagAt + 8, value & 0xFFFF, tiff);
                    }
                }
            }
        }
        if (!orientation) throw new IOException("EXIF 缺少 Orientation");
        write32(data, ifd + 2 + 12 * count, 0, tiff);
    }

    private static int be16FromSof(byte[] data, Jpeg jpeg, int offset) throws IOException {
        for (Segment segment : jpeg.segments) {
            if (segment.marker == 0xC0 && segment.start + 9 <= segment.end)
                return be16(data, segment.start + 4 + offset);
        }
        throw new IOException("SOF 尺寸缺失");
    }

    private static void write16(byte[] data, int at, int value, int tiff) {
        if (big(data, tiff)) { data[at] = (byte) (value >>> 8); data[at + 1] = (byte) value; }
        else { data[at] = (byte) value; data[at + 1] = (byte) (value >>> 8); }
    }

    private static void patchFrontMpf(byte[] primary, Segment segment, int gainLength)
            throws IOException {
        int tiff = segment.start + 8;
        int ifd = tiff + (int) read32(primary, tiff + 4, tiff, segment.end);
        if (ifd < tiff || ifd > segment.end - 2) throw new IOException("MPF IFD 越界");
        int n = read16(primary, ifd, tiff);
        if (n > (segment.end - ifd - 2) / 12) throw new IOException("MPF IFD 截断");
        int entries = -1;
        for (int i = 0; i < n; i++) {
            int cell = ifd + 2 + 12 * i;
            int tag = read16(primary, cell, tiff);
            if (tag == 0xB001) write32(primary, cell + 8, 2, tiff);
            if (tag == 0xB002) {
                entries = tiff + (int) read32(primary, cell + 8, tiff, segment.end);
                write32(primary, cell + 4, 32, tiff);
            }
        }
        if (entries < tiff || entries > segment.end - 32) throw new IOException("MPF entry 越界");
        write32(primary, entries, 0x00030000, tiff);
        write32(primary, entries + 4, primary.length - (long) tiff, tiff);
        write32(primary, entries + 8, 0, tiff);
        write32(primary, entries + 16, 0, tiff);
        write32(primary, entries + 20, gainLength, tiff);
        write32(primary, entries + 24, primary.length - (long) tiff, tiff);
    }

    private static final class Front {
        public final Jpeg jpeg;
        public final int primaryEnd;
        public final int gainEnd;
        public Front(Jpeg jpeg, int primaryEnd, int gainEnd) {
            this.jpeg = jpeg;
            this.primaryEnd = primaryEnd;
            this.gainEnd = gainEnd;
        }
    }

    /** 输入（或输出）的成对结构：主图 + 紧跟的 GainMap。 */
    private static Pair parsePair(byte[] data) throws IOException {
        Jpeg primary = parse(data, 0);
        if (!primary.baseline) {
            throw new IOException("主图不是单扫描 baseline JPEG");
        }
        if (primary.primaryEnd >= data.length) {
            throw new IOException("主图之后没有 GainMap");
        }
        Jpeg gain = parse(data, primary.primaryEnd);
        if (gain.primaryEnd != data.length) {
            throw new IOException("GainMap 之后还有 " + (data.length - gain.primaryEnd)
                    + " 字节（尾随视频不归封面镜像处理）");
        }
        if (!gain.baseline) {
            throw new IOException("GainMap 不是单扫描 baseline JPEG");
        }
        int gainLength = data.length - primary.primaryEnd;

        int mpf = 0;
        int xmp = 0;
        for (Segment segment : primary.segments) {
            if (segment.marker == 0xE2 && matches(data, segment.start + 4, "MPF\0")) {
                mpf++;
                checkMpf(data, segment.start + 8, segment.end, primary.primaryEnd, gainLength);
            } else if (segment.marker == 0xE1 && matches(data, segment.start + 4, XAP)) {
                xmp++;
                checkXmp(data, segment.start + 4 + 29, segment.end, gainLength);
            }
        }
        if (mpf != 1) {
            throw new IOException("MPF 段缺失或重复：" + mpf);
        }
        if (xmp != 1) {
            throw new IOException("XMP 段缺失或重复：" + xmp);
        }
        checkOrientation(data, primary.segments);
        return new Pair(primary, primary.primaryEnd, data.length);
    }

    /**
     * XMP 里 GainMap 项的 {@code Item:Length} 必须等于那段 JPEG 的实际长度。
     *
     * <p>像素镜像不改增益图，所以这里**只校验不重写**：长度正确就说明 XMP 整段可以
     * 原样搬；任何不一致都说明输入本来就不是我们理解的这份结构，宁可失败。
     */
    private static void checkXmp(byte[] data, int start, int end, int gainLength)
            throws IOException {
        if (start < 0 || start > end) {
            throw new IOException("XMP 段越界");
        }
        String xmp = new String(data, start, end - start, StandardCharsets.UTF_8);
        Matcher item = Pattern.compile("<Container:Item\\b[^>]*/>", Pattern.DOTALL).matcher(xmp);
        int gain = 0;
        long declared = -1;
        while (item.find()) {
            String block = item.group();
            if (!block.contains("Item:Semantic=\"GainMap\"")) {
                continue;
            }
            gain++;
            Matcher length = Pattern.compile("Item:Length=\"([0-9]+)\"").matcher(block);
            if (!length.find()) {
                throw new IOException("GainMap 项的 Item:Length 缺失");
            }
            String digits = length.group(1);
            if (length.find()) {
                throw new IOException("GainMap 项的 Item:Length 重复");
            }
            try {
                declared = Long.parseLong(digits);
            } catch (NumberFormatException invalid) {
                throw new IOException("GainMap 项的 Item:Length 不是数字", invalid);
            }
        }
        if (gain != 1) {
            throw new IOException("XMP 里 GainMap 项有 " + gain + " 个");
        }
        if (declared != gainLength) {
            throw new IOException("XMP 声明 GainMap " + declared + " 字节，实际 "
                    + gainLength + " 字节");
        }
    }

    /**
     * MPF 必须是「一个 TIFF 头 + 三个条目 + 两条 image entry」，且 entry1 指向整张增益图。
     *
     * <p>offset 的参照点是 MPF TIFF 头（{@code MPF\0} 之后那一字节），不是段头、不是
     * 文件头——这是 MIAF/MPF 的定义，也是两份实测样本（相机原件与 mirror-fixed8）里
     * 都对得上的那个数：{@code tiffAt + offset == 主图 EOI 之后的第一字节}。
     */
    private static void checkMpf(byte[] data, int tiff, int end, int primaryEnd, int gainLength)
            throws IOException {
        int entry = mpEntry(data, tiff, end);
        long size = read32(data, entry + 16 + 4, tiff, end);
        long offset = read32(data, entry + 16 + 8, tiff, end);
        if (size != gainLength) {
            throw new IOException("MPF entry1 长度 " + size + "，实际增益图 " + gainLength);
        }
        long expected = primaryEnd - (long) tiff;
        if (offset != expected) {
            throw new IOException("MPF entry1 偏移 " + offset + "，应为 " + expected);
        }
    }

    /** 把 entry1 的 offset 改成「增益图 SOI 相对 TIFF 头」，按 TIFF 自己的字节序写。 */
    private static void patchMpf(byte[] data, int tiff, int end, int newPrimaryEnd)
            throws IOException {
        int entry = mpEntry(data, tiff, end);
        long offset = newPrimaryEnd - (long) tiff;
        if (offset <= 0 || offset > 0xFFFFFFFFL) {
            throw new IOException("MPF 偏移超出 32 位：" + offset);
        }
        write32(data, entry + 16 + 8, offset, tiff);
    }

    /** 找到 MPF entry 表（tag 0xB002 指向的位置），并确认它是「两张图」的描述。 */
    private static int mpEntry(byte[] data, int tiff, int end) throws IOException {
        if (tiff < 0 || end - tiff < 8) {
            throw new IOException("MPF TIFF 头截断");
        }
        boolean big = u8(data, tiff) == 'M' && u8(data, tiff + 1) == 'M';
        boolean little = u8(data, tiff) == 'I' && u8(data, tiff + 1) == 'I';
        if (!big && !little) {
            throw new IOException("MPF TIFF 字节序无效");
        }
        if (read16(data, tiff + 2, tiff) != 42) {
            throw new IOException("MPF TIFF 魔数不是 42");
        }
        long ifdOffset = read32(data, tiff + 4, tiff, end);
        if (ifdOffset > end - tiff - 2) {
            throw new IOException("MPF IFD 偏移越界");
        }
        int ifd = tiff + (int) ifdOffset;
        int count = read16(data, ifd, tiff);
        if (count > (end - ifd - 2) / 12) {
            throw new IOException("MPF IFD 条目数越界");
        }
        int found = -1;
        boolean two = false;
        for (int i = 0; i < count; i++) {
            int cell = ifd + 2 + i * 12;
            int tag = read16(data, cell, tiff);
            int type = read16(data, cell + 2, tiff);
            long n = read32(data, cell + 4, tiff, end);
            if (tag == 0xB001) {
                two = type == 4 && n == 1 && read32(data, cell + 8, tiff, end) == 2;
            } else if (tag == 0xB002) {
                if (found >= 0) {
                    throw new IOException("MPF 有两个 entry 表");
                }
                if (type != 7 || n != 32) {
                    throw new IOException("MPF entry 表不是两条 entry（"
                            + n + " 字节）");
                }
                long rel = read32(data, cell + 8, tiff, end);
                if (rel > end - tiff - 32) {
                    throw new IOException("MPF entry 表越界");
                }
                found = tiff + (int) rel;
            }
        }
        if (found < 0) {
            throw new IOException("MPF 缺 entry 表（tag 0xB002）");
        }
        if (!two) {
            throw new IOException("MPF NumberOfImages 不是 2");
        }
        // entry0 是主图自身，它相对 TIFF 头的偏移必须是 0；不是 0 就说明这张图的
        // MPF 不是我们理解的布局，改 entry1 只会让它更坏。
        if (read32(data, found + 8, tiff, end) != 0) {
            throw new IOException("MPF entry0 偏移不为 0");
        }
        return found;
    }

    /**
     * EXIF 方向必须是 1（或缺 EXIF）。
     *
     * <p>像素镜像在 EXIF 里没有对应标签；方向是 5（transpose）或 6 时，「镜像像素 + 原
     * 方向」显示出来既不是原图也不是镜像。要修就得改 EXIF，而这份实现承诺 APP 段逐字节
     * 照抄，所以这里直接拒绝，把「前置封面要先拍平」留给调用方决定。
     */
    private static void checkOrientation(byte[] data, List<Segment> segments) throws IOException {
        for (Segment segment : segments) {
            if (segment.marker != 0xE1 || !matches(data, segment.start + 4, "Exif\0\0")) {
                continue;
            }
            int tiff = segment.start + 10;
            if (tiff + 8 > segment.end) {
                throw new IOException("EXIF 截断");
            }
            boolean big = u8(data, tiff) == 'M' && u8(data, tiff + 1) == 'M';
            boolean little = u8(data, tiff) == 'I' && u8(data, tiff + 1) == 'I';
            if (!big && !little) {
                throw new IOException("EXIF TIFF 字节序无效");
            }
            long ifdOffset = read32(data, tiff + 4, tiff, segment.end);
            if (ifdOffset > segment.end - tiff - 2) {
                throw new IOException("EXIF IFD 越界");
            }
            int ifd = tiff + (int) ifdOffset;
            int count = read16(data, ifd, tiff);
            if (count > (segment.end - ifd - 2) / 12) {
                throw new IOException("EXIF IFD 条目数越界");
            }
            for (int i = 0; i < count; i++) {
                int cell = ifd + 2 + i * 12;
                if (read16(data, cell, tiff) == 0x0112) {
                    int value = read16(data, cell + 8, tiff);
                    if (value != 1) {
                        throw new IOException("EXIF 方向是 " + value
                                + "，镜像像素无法用方向标签表达");
                    }
                    return;
                }
            }
            return;
        }
    }

    /** 段链走到 SOS 为止；SOS 之后是扫描数据，只交给调用方整段搬。 */
    private static Jpeg parse(byte[] data, int start) throws IOException {
        if (data == null || start < 0 || data.length - start < 4
                || u8(data, start) != 0xFF || u8(data, start + 1) != 0xD8) {
            throw new IOException("JPEG 缺少 SOI");
        }
        Jpeg out = new Jpeg();
        int at = start + 2;
        int sof = 0;
        int dqt = 0;
        int dht = 0;
        while (at + 4 <= data.length) {
            if (u8(data, at) != 0xFF) {
                throw new IOException("段边界不是 0xFF（偏移 " + at + "）");
            }
            int marker = u8(data, at + 1);
            if (marker == 0xD8 || marker == 0xD9) {
                throw new IOException("段链里出现孤立的 SOI/EOI");
            }
            int length = be16(data, at + 2);
            if (length < 2 || length > data.length - at - 2) {
                throw new IOException("段长度越界（偏移 " + at + "）");
            }
            if (marker == 0xDA) {
                out.sos = at;
                int scan = at + 2 + length;
                while (scan + 1 < data.length) {
                    if (u8(data, scan) != 0xFF) {
                        scan++;
                        continue;
                    }
                    int next = u8(data, scan + 1);
                    if (next == 0x00 || next >= 0xD0 && next <= 0xD7) {
                        scan += 2; // 字节填充与重启标记，都在扫描数据里面。
                        continue;
                    }
                    if (next != 0xD9) {
                        throw new IOException("不支持多扫描 JPEG（扫描内出现 FF"
                                + Integer.toHexString(next).toUpperCase() + "）");
                    }
                    out.primaryEnd = scan + 2;
                    out.baseline = sof == 1 && dqt > 0 && dht > 0;
                    return out;
                }
                throw new IOException("JPEG 缺少 EOI");
            }
            if (marker == 0xC0) {
                sof++;
            } else if (marker == 0xDB) {
                dqt++;
            } else if (marker == 0xC4) {
                dht++;
            } else if (!(marker >= 0xE0 && marker <= 0xEF) && marker != 0xFE
                    && marker != 0xDD) {
                // 渐进式、算术编码、分层、无损……都不是这里能整段搬的结构。
                throw new IOException("不支持的 JPEG marker 0xFF"
                        + Integer.toHexString(marker).toUpperCase());
            }
            out.segments.add(new Segment(at, at + 2 + length, marker));
            at += 2 + length;
        }
        throw new IOException("JPEG 缺少 SOS");
    }

    private static boolean matches(byte[] bytes, int at, String text) {
        byte[] key = text.getBytes(StandardCharsets.US_ASCII);
        if (at < 0 || at > bytes.length - key.length) {
            return false;
        }
        for (int i = 0; i < key.length; i++) {
            if (bytes[at + i] != key[i]) {
                return false;
            }
        }
        return true;
    }

    private static int u8(byte[] data, int at) {
        return data[at] & 0xFF;
    }

    private static int be16(byte[] data, int at) {
        return u8(data, at) << 8 | u8(data, at + 1);
    }

    /** TIFF 是 MM 还是 II，决定 16/32 位的字节序；这是唯一需要区分的地方。 */
    private static boolean big(byte[] data, int tiff) {
        return u8(data, tiff) == 'M';
    }

    private static int read16(byte[] data, int at, int tiff) {
        return big(data, tiff) ? be16(data, at) : u8(data, at + 1) << 8 | u8(data, at);
    }

    private static long read32(byte[] data, int at, int tiff, int end) throws IOException {
        if (at < tiff || at > end - 4) {
            throw new IOException("TIFF 读取越界（偏移 " + at + "）");
        }
        if (big(data, tiff)) {
            return ((long) be16(data, at) << 16) | be16(data, at + 2);
        }
        // 小端必须逐字节拼：`be16(at) << 16 | be16(at + 2)` 那种写法只在 MM 下成立，
        // 在 II 上会把 `08 00 00 00`（8）读成 2048。
        return (long) u8(data, at) | (long) u8(data, at + 1) << 8
                | (long) u8(data, at + 2) << 16 | (long) u8(data, at + 3) << 24;
    }

    private static void write32(byte[] data, int at, long value, int tiff) {
        if (big(data, tiff)) {
            data[at] = (byte) (value >>> 24);
            data[at + 1] = (byte) (value >>> 16);
            data[at + 2] = (byte) (value >>> 8);
            data[at + 3] = (byte) value;
        } else {
            data[at] = (byte) value;
            data[at + 1] = (byte) (value >>> 8);
            data[at + 2] = (byte) (value >>> 16);
            data[at + 3] = (byte) (value >>> 24);
        }
    }

    /** 一个段在源字节里的位置（含 marker 与长度字段）。 */
    private static final class Segment {
        public final int start;
        public final int end;
        public final int marker;

        public Segment(int start, int end, int marker) {
            this.start = start;
            this.end = end;
            this.marker = marker;
        }
    }

    /** 一张 JPEG 的段链与扫描边界。 */
    private static final class Jpeg {
        public final List<Segment> segments = new ArrayList<>();
        public int sos;
        public int primaryEnd;
        public boolean baseline;
    }

    /** 主图 + 增益图（图像部分）。 */
    private static final class Pair {
        public final Jpeg jpeg;
        public final int primaryEnd;
        public final int gainEnd;

        public Pair(Jpeg jpeg, int primaryEnd, int gainEnd) {
            this.jpeg = jpeg;
            this.primaryEnd = primaryEnd;
            this.gainEnd = gainEnd;
        }
    }
}
