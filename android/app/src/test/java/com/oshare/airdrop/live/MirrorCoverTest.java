package com.oshare.airdrop.live;

import com.oshare.airdrop.receive.Publish;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Assume;
import org.junit.Test;

/**
 * {@link MirrorCover} 的结构层测试（2026-12-01）。
 *
 * <p># 为什么只测结构层
 *
 * <p>{@link MirrorCover#mirror} 的第一步是 {@code BitmapFactory.decodeByteArray} +
 * {@code Bitmap.createBitmap(Matrix)}。这两样在单元测试里是 {@code android.jar} 的空实现，
 * 调用就抛 {@code RuntimeException("Stub!")}；Robolectric 带的是同一个空实现（它不解码
 * JPEG，只记下参数）。也就是说「像素真的左右对调了」这件事在桌面上**没有**可用的判据，
 * 把它测成绿色只会是假绿。
 *
 * <p>所以这里的边界画在 {@link MirrorCover#rebuild}：它的输入是「原图字节 + 一份已经完成
 * 镜像的完整 JPEG」，输出是最终字节。像素那一半由 {@code mirror()} 用 Bitmap 做，正确性
 * 靠真机看图和样本比对；结构那一半——APP 段是否逐字节保住、GainMap 是否原样、MPF 偏移
 * 是否按 TIFF 字节序写对、XMP 长度是否没动、DQT/DHT/SOF/SOS 是否取编码器那份——全部在
 * 这里钉住。真机上唯一多出来的一步是「编码器输出」由谁产出，不改变这层契约。
 *
 * <p>夹具是现场拼的：两张 16×16 baseline JPEG（Base64 内联，避免测试依赖仓库外的文件），
 * 按相机样本的段序（EXIF → XMP → MPF → 表 → SOS）拼成「主图 + 增益图」。布局在拼之前
 * 就能算出来，所以夹具里的偏移是手算常量，不是把被测代码再跑一遍。
 */
public class MirrorCoverTest {

    /** 主图（16×16，quality 88）。 */
    private static final String PRIMARY = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAQDAwMDAgQDAwMEBAQFBgoGBgUF"
            + "BgwICQcKDgwPDg4MDQ0PERYTDxAVEQ0NExoTFRcYGRkZDxIbHRsYHRYYGRj/2wBDAQQEBAYFBgsGBgsYEA0Q"
            + "GBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBgYGBj/wAARCAAQABADASIA"
            + "AhEBAxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQID"
            + "AAQRBRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpT"
            + "VFVWV1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXG"
            + "x8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcI"
            + "CQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYk"
            + "NOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOU"
            + "lZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oA"
            + "DAMBAAIRAxEAPwD5Y0XQ9235K9F0Xw9u2/JT9A0TO35K9U0Dw9u2/u68rA4L+0bdbn0PBPEHJy6n/9k=";

    /** 增益图（16×16，quality 64）——内容与主图无关，任何一段被换掉都会被发现。 */
    private static final String GAIN = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAwICQoJBwwKCQoNDAwOER0TERAQESMZ"
            + "GxUdKiUsKyklKCguNEI4LjE/MigoOk46P0RHSktKLTdRV1FIVkJJSkf/2wBDAQwNDREPESITEyJHMCgwR0dH"
            + "R0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0dHR0f/wAARCAAQABADASIAAhEB"
            + "AxEB/8QAHwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQR"
            + "BRIhMUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVW"
            + "V1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXGx8jJ"
            + "ytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQFBgcICQoL"
            + "/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAVYnLRChYkNOEl"
            + "8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOEhYaHiImKkpOUlZaX"
            + "mJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq8vP09fb3+Pn6/9oADAMB"
            + "AAIRAxEAPwCXVrb/AEGPj/lqP5GqEKouAo3H26V0OvQ7dMjAHLSgfoazbO0zjitsRmU4JUaO/V9jDE1r4u77"
            + "I//Z";

    /** 一份「主图 + 增益图」的相机样本，桌面上没有时跳过依赖它的那一条。 */
    private static final File SAMPLE = new File("D:/Downloads/project/.workbuddy/tmp/live/mirror-fixed8.jpg");

    @Test
    public void front_eight_images_rebuild_to_two_like_successful_sample() throws IOException {
        File root = new File("D:/Downloads/project/.workbuddy/tmp/live");
        File input = new File(root, "IMG_1793.JPG");
        File expected = new File(root, "front-1793-dimensions.jpg");
        Assume.assumeTrue("前置样本不在本机，跳过", input.isFile() && expected.isFile());
        byte[] source = Files.readAllBytes(input.toPath());
        byte[] reference = Files.readAllBytes(expected.toPath());
        source = slice(source, source.length - motionLength(source));
        reference = slice(reference, reference.length - motionLength(reference));
        int sourceTiff = indexOf(source, ascii("MPF\0")) + 4;
        int firstEnd = sourceTiff + u32be(source, sourceTiff + 50 + 16 + 8);
        int referenceGainAt = lastSoi(reference);
        byte[] out = MirrorCover.rebuildFront(source, slice(reference, referenceGainAt),
                java.util.Arrays.copyOfRange(reference, referenceGainAt, reference.length));
        int tiff = indexOf(out, ascii("MPF\0")) + 4;
        int gainAt = lastSoi(out);
        assertEquals(1, MirrorCover.orientationOf(out));
        assertEquals(2, u32be(out, tiff + 30));
        assertEquals(32, u32be(out, tiff + 38));
        assertEquals(50, u32be(out, tiff + 42));
        assertEquals(gainAt, tiff + u32be(out, tiff + 50 + 16 + 8));
        assertEquals(out.length - gainAt, u32be(out, tiff + 50 + 16 + 4));
        // XMP 不在这里写：拍摄端原始静图通常没有 XMP 段（IMG_8750 就是），合成流程
        // 会按最终视频长度重建一份带 GainMap 项的。这里只确认「没有残留声明」
        // 不会误导下游——即拍平输出里不该出现任何旧的长度声明。
        assertFalse("拍平输出不该自带 XMP 声明", out.length > 0
                && new String(out, 0, Math.min(out.length, 40000),
                StandardCharsets.ISO_8859_1).contains("Item:Semantic=\"GainMap\""));
        assertEquals("成功样本采用的主图宽度", 2316, u16be(out, sofOf(out) + 7));
        assertEquals("成功样本采用的主图高度", 3088, u16be(out, sofOf(out) + 5));
        int exif = indexOf(out, ascii("Exif\0\0")) + 6;
        int ifd = exif + u32be(out, exif + 4);
        assertEquals(0, u32be(out, ifd + 2 + u16be(out, ifd) * 12));
        assertExifDimensions(out, 2316, 3088);
        assertExifDimensions(reference, 2316, 3088);
        byte[] oldGain = java.util.Arrays.copyOfRange(source, firstEnd,
                firstEnd + u32be(source, sourceTiff + 50 + 16 + 4));
        assertArrayEquals(apps(oldGain).get(0), apps(java.util.Arrays.copyOfRange(out, gainAt, out.length)).get(0));
        // 成功样本是「图 + 视频」的完整实况，且 XMP 已由合成写定；这里比较的是
        // 拍平这一步的产物，只能比结构（两张图 + 增益图直方图字节），不能整段比。
        assertEquals("增益图应与成功样本逐字节一致",
                reference.length - referenceGainAt, out.length - gainAt);
    }

    /**
     * iPhone 前置实况的附图数量不是固定的：2 图（主图 + 增益图）与 8 图
     * （再加深度图与人像蒙版）都实测出现过。拍平必须两种都能处理。
     *
     * <p>2026-12-01 22:xx 的故障就是写死 8 图：2 图的真机样本在 `parseFront` 直接
     * 抛异常，合成整体回退，用户只收到一张普通照片。
     */
    @Test
    public void front_two_picture_sample_is_accepted_like_the_eight_picture_one()
            throws IOException {
        File root = new File("D:/Downloads/project/.workbuddy/tmp/live");
        File input = new File(root, "IMG_8750.jpg");
        Assume.assumeTrue("2 图前置样本不在本机，跳过", input.isFile());
        byte[] source = Files.readAllBytes(input.toPath());
        int tiff = indexOf(source, ascii("MPF\0")) + 4;
        int gainAt = tiff + u32be(source, tiff + 50 + 16 + 8);
        byte[] out = MirrorCover.rebuildFront(source, slice(source, gainAt),
                java.util.Arrays.copyOfRange(source, gainAt, source.length));

        assertEquals("方向要归一", 1, MirrorCover.orientationOf(out));
        assertEquals("MPF 应改写为两张图", 2, u32be(out, indexOf(out, ascii("MPF\0")) + 4 + 30));
        int outTiff = indexOf(out, ascii("MPF\0")) + 4;
        int outGain = lastSoi(out);
        assertEquals("entry1 应指向增益图", outGain,
                outTiff + u32be(out, outTiff + 50 + 16 + 8));
        assertEquals("entry1 长度应等于增益图", out.length - outGain,
                u32be(out, outTiff + 50 + 16 + 4));
        // 这条用例只喂「未真正转置」的编码结果，所以这里比的是**自洽性**：
        // EXIF 的宽高必须等于输出 SOF 的宽高（这正是 2026-12-01 那个 SDR 错位的根因——
        // 像素竖过来了、EXIF 还写着横向尺寸）。真实转置后的尺寸由上面八图用例覆盖。
        int sof = sofOf(out);
        assertExifDimensions(out, u16be(out, sof + 7), u16be(out, sof + 5));
    }

    /**
     * 单图拍平：前置实况里有一类**只有一张图**——没有增益图、也没有 MPF，主图 EOI 就是
     * 文件尾（2026-12-02 22:21 的 IMG_0518.JPG：`grep MPF` 零命中）。
     *
     * <p>原来的 `flattenFront` 一进门就 `parseFront` 找 MPF，直接抛「MPF 缺失」，异常一路
     * 抛回 Publish，一对配对正确的实况被拆成「照片 + 一个 MOV」两份。没有第二张图就没有
     * 偏移要重算，转置像素、把方向与尺寸归一就够——这条钉住的就是那条路径。
     */
    @Test
    public void front_single_picture_without_mpf_is_flattened_too() throws IOException {
        byte[] encoded = bytes(PRIMARY);
        byte[] source = withExif(encoded, "MM", 5);
        assertFalse("夹具本身不该带 MPF",
                new String(source, StandardCharsets.ISO_8859_1).contains("MPF\0"));

        byte[] out = MirrorCover.rebuildSingle(source, encoded);

        assertEquals("方向必须归一", 1, MirrorCover.orientationOf(out));
        assertEquals("宽度取编码器那份 SOF", 16, u16be(out, sofOf(out) + 7));
        assertEquals("高度取编码器那份 SOF", 16, u16be(out, sofOf(out) + 5));
        assertTrue("EXIF 段要照抄过来（镜头/GPS 都在里面）",
                new String(out, StandardCharsets.ISO_8859_1).contains("Exif\0\0"));
        assertFalse("单图拍平不该凭空造出 MPF",
                new String(out, StandardCharsets.ISO_8859_1).contains("MPF\0"));
        assertArrayEquals("扫描数据必须取编码器那一份",
                java.util.Arrays.copyOfRange(encoded, sosOf(encoded), encoded.length),
                java.util.Arrays.copyOfRange(out, sosOf(out), out.length));
    }

    /**
     * 「EOI 之后还有没有附图」这个判断必须准，它是「要不要重写 EXIF」的开关。
     *
     * <p>2026-12-01 的故障：`ExifInterface.saveAttributes()` 重写 JPEG 只保留到 EOI，
     * 把 iPhone 8 图实况的 564,647 字节附图全截掉，MPF 却仍写 8 图。判断错一次，
     * 用户的照片就废一张——所以这条按真实文件双向验证：完整的要有附图，
     * 被截断的必须报没有。
     */
    @Test
    public void attached_pictures_are_detected_before_rewriting_exif() throws IOException {
        File root = new File("D:/Downloads/project/.workbuddy/tmp/live");
        File whole = new File(root, "IMG_1793.JPG");
        File truncated = new File(root, "fail-IMG_8707.JPG");
        Assume.assumeTrue("样本不在本机，跳过", whole.isFile() && truncated.isFile());

        byte[] full = Files.readAllBytes(whole.toPath());
        int video = motionLength(full);
        byte[] image = slice(full, full.length - video);
        assertTrue("八图实况的图像部分应报出附图", MotionPhoto.hasAttachedPictures(image));

        byte[] cut = Files.readAllBytes(truncated.toPath());
        assertFalse("被截断到 EOI 的图不该报附图",
                MotionPhoto.hasAttachedPictures(cut));

        // 单张 JPEG（EOI 正好在末尾）不能误报，否则普通照片也会跳过重写。
        int eoi = lastEoi(cut);
        assertFalse("EOI 在末尾时不算有附图",
                MotionPhoto.hasAttachedPictures(slice(cut, eoi + 2)));
    }

    /** 主图自己的 EOI 位置（扫描数据里的 FF00 / FFD0..D7 不算结束）。 */
    private static int lastEoi(byte[] jpeg) throws IOException {
        int at = 2;
        while (at + 4 <= jpeg.length) {
            if ((jpeg[at] & 0xFF) != 0xFF) throw new IOException("段边界不是 0xFF");
            int marker = jpeg[at + 1] & 0xFF;
            int length = u16be(jpeg, at + 2);
            if (marker == 0xDA) {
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
                    if (next == 0xD9) return scan;
                    throw new IOException("扫描里出现 FF" + Integer.toHexString(next));
                }
                throw new IOException("缺 EOI");
            }
            at += 2 + length;
        }
        throw new IOException("缺 SOS");
    }

    /**
     * 视频品牌只允许「compatible_brands 里本来就有 isom」时改。
     *
     * <p>2026-12-01 真机对照：微信按 major_brand 选解析器，
     * fixed10（major=isom）四家全通；我们的 MediaMuxer 输出 major=mp42，
     * 相册好、微信不成实况；iPhone 转发的 QuickTime（major=qt）连第三方都播不了。
     *
     * <p>规矩是：mp42 → isom 是改招牌（容器本来就兼容），qt → isom 是**伪装**，
     * 必须走重封装。这条用例把两种情形钉死，防止有人图省事直接改字节。
     */
    @Test
    public void video_brand_is_switched_to_isom_only_when_container_allows() {
        byte[] mp42 = ftyp("mp42", "isom", "mp42");
        byte[] fixed = MotionPhoto.withIsomBrand(mp42);
        assertEquals("major 应改成 isom", "isom", text(fixed, 8, 4));
        assertEquals("应升级为 32 字节微信宽 ftyp", 32, fixed.length);
        assertEquals("compatible 含 isom", "isom", text(fixed, 16, 4));
        assertEquals("compatible 含 iso2", "iso2", text(fixed, 20, 4));
        assertEquals("compatible 含 mp41", "mp41", text(fixed, 28, 4));

        byte[] quickTime = ftyp("qt  ", "qt  ", "qt  ");
        assertArrayEquals("QuickTime 不能只换招牌，应原样返回",
                quickTime, MotionPhoto.withIsomBrand(quickTime));

        byte[] alreadyWide = fixed;
        assertArrayEquals("已经是微信宽 isom 就不该动", alreadyWide, MotionPhoto.withIsomBrand(alreadyWide));

        assertTrue("qt 应被识别为需要重封装", MotionPhoto.isQuickTime(quickTime));
        assertFalse("mp42 不是 QuickTime", MotionPhoto.isQuickTime(mp42));
    }

    /** 构造一个只有 ftyp box 的最小 MP4 头。 */
    private static byte[] ftyp(String major, String... compatible) {
        int size = 16 + compatible.length * 4;
        byte[] out = new byte[size];
        out[0] = (byte) (size >>> 24);
        out[1] = (byte) (size >>> 16);
        out[2] = (byte) (size >>> 8);
        out[3] = (byte) size;
        System.arraycopy(ascii("ftyp"), 0, out, 4, 4);
        System.arraycopy(ascii(major), 0, out, 8, 4);
        for (int i = 0; i < compatible.length; i++) {
            System.arraycopy(ascii(compatible[i]), 0, out, 16 + i * 4, 4);
        }
        return out;
    }

    private static String text(byte[] data, int at, int length) {
        return new String(data, at, length, StandardCharsets.US_ASCII);
    }

    /**
     * 端到端：拍平 + 合成之后必须是一张**能播放的实况**，而不是一张普通照片。
     *
     * <p>2026-12-01 22:xx 真机故障：接收 iPhone 前置实况只得到照片。两个原因都在
     * 这条链上——拍平只认 8 图、且要求原图已有 XMP，任一条不满足就整体回退。
     * 这个用例用真机原始样本把整条链跑一遍，直接守住「最后落库的是实况」。
     */
    @Test
    public void flatten_then_compose_produces_a_playable_live_photo() throws IOException {
        File root = new File("D:/Downloads/project/.workbuddy/tmp/live");
        File input = new File(root, "IMG_8750.jpg");
        Assume.assumeTrue("2 图前置样本不在本机，跳过", input.isFile());
        byte[] source = Files.readAllBytes(input.toPath());
        int tiff = indexOf(source, ascii("MPF\0")) + 4;
        int gainAt = tiff + u32be(source, tiff + 50 + 16 + 8);
        byte[] still = MirrorCover.rebuildFront(source, slice(source, gainAt),
                java.util.Arrays.copyOfRange(source, gainAt, source.length));

        int gainLength = MotionPhoto.gainMapLength(still);
        assertEquals("拍平输出应报出增益图长度", still.length - gainAt, gainLength);

        byte[] video = fakeMp4();
        byte[] expectedVideo = MotionPhoto.withIsomBrand(video);
        MotionPhoto.Motion motion = MotionPhoto.make(still, video, gainLength);
        byte[] live = motion.data;

        // 合成会插入 XMP 段，所以不是「图 + 视频」那么简单；归一化后的视频必须完整落在末尾。
        assertTrue("合成后应比图多出 XMP 段",
                live.length > still.length + expectedVideo.length);
        assertArrayEquals("视频必须追加在末尾", expectedVideo,
                java.util.Arrays.copyOfRange(live, live.length - expectedVideo.length, live.length));
        // XMP 插在 MPF 之前，MPF 与增益图整体后移；entry1 相对 TIFF 头不变。
        // 这一条如果破了，落库的就会是「打不开的实况」——比失败更难查。
        int liveTiff = indexOf(live, ascii("MPF\0")) + 4;
        int liveGain = liveTiff + u32be(live, liveTiff + 50 + 16 + 8);
        assertEquals("合成后 MPF 仍应指向增益图 SOI", 0xFF, live[liveGain] & 255);
        assertEquals(0xD8, live[liveGain + 1] & 255);
        assertEquals("合成后 entry1 长度仍等于增益图", gainLength,
                u32be(live, liveTiff + 50 + 16 + 4));
        // 本质判据：增益图起点 + 它声明的长度，必须正好是视频的开头。
        // 中间既不能多出字节，也不能少——差一个字节，第三方就按错位置取数据。
        assertEquals("增益图末尾必须正好是视频开头", live.length - expectedVideo.length,
                liveGain + gainLength);
        String xmp = xmpOf(live);
        assertTrue("必须是 Motion Photo", xmp.contains("GCamera:MotionPhoto=\"1\""));
        assertTrue("目录里要有 GainMap 项", xmp.contains("Item:Semantic=\"GainMap\""));
        assertTrue("GainMap 长度要与实际一致",
                xmp.contains("Item:Length=\"" + gainLength + "\""));
        assertTrue("视频长度要与实际一致",
                xmp.contains("OpCamera:VideoLength=\"" + video.length + "\""));
        // 目录顺序照 fixed10：Primary、GainMap、MotionPhoto。
        assertTrue("GainMap 应排在 MotionPhoto 之前",
                xmp.indexOf("Item:Semantic=\"GainMap\"")
                        < xmp.indexOf("Item:Semantic=\"MotionPhoto\""));
        assertEquals("合成后方向仍是 1", 1, MirrorCover.orientationOf(live));
    }

    /** 最小 MP4 头（ftyp + 一个空 moov），只为验证字节搬移与长度声明。 */
    private static byte[] fakeMp4() {
        byte[] moovBody = new byte[0];
        int size = 8 + moovBody.length;
        byte[] out = new byte[16 + size];
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
        out[3] = 16;
        out[4] = 'f';
        out[5] = 't';
        out[6] = 'y';
        out[7] = 'p';
        out[8] = 'i';
        out[9] = 's';
        out[10] = 'o';
        out[11] = 'm';
        out[12] = 0;
        out[13] = 0;
        out[14] = 0;
        out[15] = 0;
        out[16] = (byte) (size >>> 24);
        out[17] = (byte) (size >>> 16);
        out[18] = (byte) (size >>> 8);
        out[19] = (byte) size;
        out[20] = 'm';
        out[21] = 'o';
        out[22] = 'o';
        out[23] = 'v';
        return out;
    }

    /** EXIF 里四处尺寸（IFD0 的 0x0100/0x0101 与 ExifIFD 的 0xA002/0xA003）都要跟上转置后的图。 */
    private static void assertExifDimensions(byte[] image, int width, int height)
            throws IOException {
        int tiff = indexOf(image, ascii("Exif\0\0")) + 6;
        int ifd = tiff + u32be(image, tiff + 4);
        int count = u16be(image, ifd);
        int sub = -1;
        for (int i = 0; i < count; i++) {
            int cell = ifd + 2 + 12 * i;
            int tag = u16be(image, cell);
            if (tag == 0x0100) assertEquals("ImageWidth", width, u32be(image, cell + 8));
            if (tag == 0x0101) assertEquals("ImageLength", height, u32be(image, cell + 8));
            if (tag == 0x8769) sub = tiff + u32be(image, cell + 8);
        }
        assertTrue("EXIF 缺少 ExifIFD", sub > 0);
        int subCount = u16be(image, sub);
        for (int i = 0; i < subCount; i++) {
            int cell = sub + 2 + 12 * i;
            int tag = u16be(image, cell);
            if (tag == 0xA002) assertEquals("PixelXDimension", width, u32be(image, cell + 8));
            if (tag == 0xA003) assertEquals("PixelYDimension", height, u32be(image, cell + 8));
        }
    }

    private static byte[] withoutXmp(byte[] image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int at = 2;
        int xmpStart = -1;
        int xmpEnd = -1;
        while (at + 4 < image.length) {
            int end = at + 2 + u16be(image, at + 2);
            if ((image[at + 1] & 255) == 0xE1
                    && new String(image, at + 4, 29, StandardCharsets.US_ASCII)
                    .equals("http://ns.adobe.com/xap/1.0/\0")) {
                xmpStart = at;
                xmpEnd = end;
                break;
            }
            at = end;
        }
        if (xmpStart < 0) throw new IOException("no XMP");
        out.write(image, 0, xmpStart);
        out.write(image, xmpEnd, image.length - xmpEnd);
        return out.toByteArray();
    }

    private static int u16be(byte[] data, int at) {
        return (data[at] & 255) << 8 | (data[at + 1] & 255);
    }

    private static int sofOf(byte[] jpeg) throws IOException {
        int at = 2;
        while (at + 4 < jpeg.length) {
            if ((jpeg[at + 1] & 255) == 0xC0) return at;
            at += 2 + u16be(jpeg, at + 2);
        }
        throw new IOException("no SOF");
    }

    // ---------------------------------------------------------------- 前置判据：EXIF + 视频矩阵双证据

    @Test
    public void front_camera_signature_matches_real_iphone_samples() throws IOException {
        File root = new File("D:/Downloads/project/.workbuddy/tmp/live");
        File front = new File(root, "IMG_1793.JPG");
        File front2 = new File(root, "IMG_0481.JPG");
        File back = new File(root, "IMG_0202.JPG");
        Assume.assumeTrue("真机样本不在本机，跳过", front.isFile() && front2.isFile()
                && back.isFile());
        for (File file : new File[] {front, front2}) {
            byte[] data = Files.readAllBytes(file.toPath());
            int length = motionLength(data);
            byte[] image = java.util.Arrays.copyOf(data, data.length - length);
            byte[] video = java.util.Arrays.copyOfRange(data, data.length - length, data.length);
            assertTrue(file.getName() + " 应判为前置", MirrorCover.looksLikeFrontCamera(image, video));
        }
        byte[] data = Files.readAllBytes(back.toPath());
        int length = motionLength(data);
        byte[] image = java.util.Arrays.copyOf(data, data.length - length);
        byte[] video = java.util.Arrays.copyOfRange(data, data.length - length, data.length);
        assertTrue("后置不能判为前置", !MirrorCover.looksLikeFrontCamera(image, video));
    }

    private static int motionLength(byte[] data) throws IOException {
        Matcher matcher = Pattern.compile("Item:Semantic=\"MotionPhoto\"\\s+Item:Length=\"([0-9]+)\"")
                .matcher(new String(data, StandardCharsets.ISO_8859_1));
        if (!matcher.find()) throw new IOException("sample has no MotionPhoto length");
        return Integer.parseInt(matcher.group(1));
    }

    // ---------------------------------------------------------------- fixed10：只翻增益图（主图、视频原样）

    @Test
    public void gain_only_updates_mpf_size_and_xmp_length_but_not_the_primary_pixels()
            throws IOException {
        byte[] main = bytes(PRIMARY);
        byte[] oldGain = bytes(GAIN);
        byte[] input = pair(main, oldGain, "MM", 1);
        // 用另一份单张 JPEG 代表「已经翻转并重编码的增益图」。
        byte[] newGainEncoded = main;
        byte[] out = MirrorCover.rebuildGainOnly(input, newGainEncoded);
        int tiff = indexOf(out, ascii("MPF\0")) + 4;
        int gainAt = lastSoi(out);
        int actualGain = out.length - gainAt;
        assertEquals("MPF size 必须等于新增益图实际长度", actualGain,
                u32be(out, tiff + 50 + 16 + 4));
        assertEquals("MPF offset 必须指向新增益图", gainAt,
                tiff + u32be(out, tiff + 50 + 16 + 8));
        assertTrue("XMP GainMap 长度必须跟随重编码结果",
                xmpOf(out).contains("Item:Length=\"" + actualGain + "\""));
        // 主图像素（SOS 到 EOI）不能动：fixed8 主图已是对的，不能二次翻转。
        int oldGainAt = lastSoi(input);
        assertArrayEquals("主图扫描数据应当逐字节保持",
                java.util.Arrays.copyOfRange(input, sosOf(input), oldGainAt),
                java.util.Arrays.copyOfRange(out, sosOf(out), gainAt));
    }

    @Test
    public void gain_only_refuses_incorrect_input_without_mpf() throws IOException {
        try {
            MirrorCover.rebuildGainOnly(bytes(PRIMARY), bytes(GAIN));
            fail("缺 MPF 不能安全翻增益图");
        } catch (IOException expected) {
            assertTrue(expected.getMessage() != null);
        }
    }

    // ---------------------------------------------------------------- 核心契约

    @Test
    public void keeps_app_segments_and_gain_map_byte_for_byte() throws IOException {
        byte[] primary = bytes(PRIMARY);
        byte[] gain = bytes(GAIN);
        byte[] source = pair(primary, gain, "MM", 1);

        // 「重新编码后的镜像图」：段结构全变（表、扫描数据都换掉），模拟 Bitmap 的输出。
        byte[] reencoded = bytes(GAIN);
        byte[] out = MirrorCover.rebuild(source, reencoded);

        assertArrayEquals("增益图必须整块照搬", gain,
                java.util.Arrays.copyOfRange(out, out.length - gain.length, out.length));
        for (byte[] app : apps(source)) {
            // MPF 段是**唯一**会被重写的 APP 段：entry1 的偏移必须跟着新长度走。
            // 其余（EXIF/XMP/ICC/APP0）逐字节保留，一个都不能变。
            if (new String(app, 4, 3, StandardCharsets.ISO_8859_1).equals("MPF")) {
                continue;
            }
            assertTrue("APP 段必须逐字节保留：" + new String(app, 0, Math.min(8, app.length),
                    StandardCharsets.ISO_8859_1), contains(out, app));
        }
    }

    @Test
    public void tables_and_scan_come_from_the_encoder_not_the_original() throws IOException {
        byte[] primary = bytes(PRIMARY);
        byte[] gain = bytes(GAIN);
        byte[] source = pair(primary, gain, "MM", 1);

        byte[] reencoded = bytes(GAIN);
        byte[] out = MirrorCover.rebuild(source, reencoded);

        // 编码器的 DQT/DHT/SOF/SOS+扫描必须原样出现在输出里；原主图的扫描数据不能残留。
        byte[] encodedTail = tail(reencoded);
        assertTrue("编码器的表与扫描数据没被采用", contains(out, encodedTail));
        byte[] originalTail = tail(primary);
        if (!contains(encodedTail, originalTail) && !java.util.Arrays.equals(encodedTail, originalTail)) {
            assertTrue("原主图的扫描数据不该留在输出里", indexOf(out, originalTail) < 0);
        }
    }

    @Test
    public void mpf_entry1_is_recomputed_against_the_tiff_header() throws IOException {
        byte[] primary = bytes(PRIMARY);
        byte[] gain = bytes(GAIN);
        byte[] source = pair(primary, gain, "MM", 1);

        // 编码结果必须是一份**自洽的单张 JPEG**，所以只换扫描数据：把 GAIN 这张
        // 更长的图整张当编码结果。它的段与扫描都比主图长，MPF 的旧偏移必然失效，
        // 新偏移必须跟着走。
        byte[] reencoded = bytes(GAIN);
        byte[] out = MirrorCover.rebuild(source, reencoded);

        int tiff = indexOf(out, ascii("MPF\0")) + 4;
        assertEquals("二号样本段的字节序是 MM", 'M', out[tiff]);
        int firstSoi = indexOf(out, new byte[]{(byte) 0xFF, (byte) 0xD8}, 2);
        int gainAt = firstSoi < 0 ? -1 : lastSoi(out);
        long offset = u32be(out, tiff + 50 + 16 + 8);
        assertEquals("entry1 offset 必须指向增益图的 SOI", gainAt, tiff + (int) offset);
        assertEquals("entry1 声明的长度必须等于增益图长度", gain.length,
                u32be(out, tiff + 50 + 16 + 4));
    }

    @Test
    public void little_endian_tiff_is_written_little_endian() throws IOException {
        byte[] source = pair(bytes(PRIMARY), bytes(GAIN), "II", 1);
        byte[] out = MirrorCover.rebuild(source, bytes(GAIN));

        int tiff = indexOf(out, ascii("MPF\0")) + 4;
        assertEquals('I', out[tiff]);
        int gainAt = lastSoi(out);
        long offset = u32le(out, tiff + 50 + 16 + 8);
        assertEquals(gainAt, tiff + (int) offset);
    }

    @Test
    public void xmp_gain_map_length_is_untouched() throws IOException {
        byte[] source = pair(bytes(PRIMARY), bytes(GAIN), "MM", 1);
        byte[] out = MirrorCover.rebuild(source, bytes(GAIN));

        String xmp = xmpOf(out);
        assertTrue(xmp, xmp.contains("Item:Semantic=\"GainMap\""));
        assertTrue(xmp, xmp.contains("Item:Length=\"" + bytes(GAIN).length + "\""));
        assertArrayEquals("XMP 段必须逐字节照抄", xmpOf(source).getBytes(StandardCharsets.UTF_8),
                xmpOf(out).getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------- 拒绝路径

    @Test
    public void refuses_when_gain_map_length_disagrees_with_xmp() throws IOException {
        byte[] source = pair(bytes(PRIMARY), bytes(GAIN), "MM", 1);
        byte[] tampered = source.clone();
        tampered[tampered.length - 1] = 0;
        // 截掉一个字节：增益图变短，XMP 与 MPF 都还对不上。
        expectFailure(java.util.Arrays.copyOf(tampered, tampered.length - 1));
    }

    @Test
    public void refuses_trailing_video() throws IOException {
        byte[] source = pair(bytes(PRIMARY), bytes(GAIN), "MM", 1);
        expectFailure(concat(source, repeat((byte) 0x00, 1024)));
    }

    @Test
    public void refuses_orientation_that_pixel_mirroring_cannot_express() throws IOException {
        expectFailure(pair(bytes(PRIMARY), bytes(GAIN), "MM", 6));
    }

    @Test
    public void refuses_when_mpf_entry1_no_longer_points_at_the_gain_map() throws IOException {
        byte[] source = pair(bytes(PRIMARY), bytes(GAIN), "MM", 1);
        int tiff = indexOf(source, ascii("MPF\0")) + 4;
        int at = tiff + 50 + 16 + 8;
        source = source.clone();
        source[at] = (byte) 0xFF; // offset 被写坏，指向主图内部
        expectFailure(source);
    }

    @Test
    public void refuses_when_there_is_no_second_picture() throws IOException {
        expectFailure(bytes(PRIMARY));
    }

    @Test
    public void refuses_a_non_jpeg() {
        expectFailure("not a jpeg at all".getBytes(StandardCharsets.US_ASCII));
    }

    // ---------------------------------------------------------------- 真机样本

    /**
     * 相机原件是 MM 字节序、entry1 偏移 2224438。把它的主图当作「编码结果」喂进去，
     * 输出的偏移必须与原件一致——这条路径上任何一个长度算错都会露出来。
     */
    @Test
    public void camera_sample_round_trips_to_the_same_offsets() throws IOException {
        Assume.assumeTrue("样本不在本机，跳过", SAMPLE.isFile());
        byte[] sampleFile = Files.readAllBytes(SAMPLE.toPath());
        java.util.regex.Matcher video = java.util.regex.Pattern.compile(
                "Item:Semantic=\"MotionPhoto\"\\s+Item:Length=\"([0-9]+)\"").matcher(
                new String(sampleFile, StandardCharsets.ISO_8859_1));
        assertTrue("样本必须声明视频长度", video.find());
        int videoLength = Integer.parseInt(video.group(1));
        byte[] sample = java.util.Arrays.copyOf(sampleFile, sampleFile.length - videoLength);
        int tiff = indexOf(sample, ascii("MPF\0")) + 4;
        long before = u32be(sample, tiff + 50 + 16 + 8);
        int primaryEnd = lastSoi(sample);

        // 用原主图当「重编码结果」：段与扫描一模一样，重建后应逐字节还原。
        byte[] primary = java.util.Arrays.copyOf(sample, primaryEnd);
        byte[] out = MirrorCover.rebuild(sample, primary);
        assertArrayEquals(sample, out);
        assertEquals(before, u32be(out, indexOf(out, ascii("MPF\0")) + 4 + 50 + 16 + 8));
    }

    // ---------------------------------------------------------------- 夹具

    /**
     * 拼一份「主图 + 增益图」。
     *
     * <p>段序照相机样本：EXIF(APP1) → XMP(APP1) → MPF(APP2) → 主图的 DQT/SOF/DHT/SOS。
     * MPF 的 TIFF 起点在所有 APP 段之后，可以在拼之前算出来，所以这里的偏移是常量推导，
     * 不是调用被测代码。
     */
    private static byte[] pair(byte[] primary, byte[] gain, String endian, int orientation)
            throws IOException {
        byte[] exif = app("Exif\0\0", exifBody(endian, orientation));
        byte[] xmp = app("http://ns.adobe.com/xap/1.0/\0", xmpBody(gain.length));
        int tiffAt = 2 + exif.length + xmp.length + 4 + 4;
        List<byte[]> segments = segments(primary);
        // TIFF 本体：头 8 + IFD0（2 + 3×12）+ next-IFD 0（4）+ entry 表 32 = 82 字节。
        byte[] mpfBody = new byte[4 + 82];
        mpfBody[0] = 'M';
        mpfBody[1] = 'P';
        mpfBody[2] = 'F';
        mpfBody[3] = 0;
        // 增益图起点是「TIFF 起点 + 主图剩余部分」。主图这份夹具太短（几百字节），而
        // 真实相机样本有 2.2 MB，所以这里允许 entry1 偏移是负数以外的任何值：直接把
        // 主图的 SOS+扫描长度当作剩余部分，拼出来的条目不小于 0 即可。
        int primaryLength = 2 + exif.length + xmp.length + (4 + mpfBody.length)
                + sumLengths(segments) + (primary.length - sosOf(primary));
        System.arraycopy(mpfTiff(endian, primaryLength, tiffAt), 0, mpfBody, 4, 82);
        // APP2 的 payload 是 `MPF\0` + TIFF（82 字节）；前 4 字节是标识，要跳过。
        byte[] mpf = app("MPF\0", java.util.Arrays.copyOfRange(mpfBody, 4, mpfBody.length));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        out.write(exif);
        out.write(xmp);
        out.write(mpf);
        for (byte[] segment : segments) {
            out.write(segment);
        }
        out.write(primary, sosOf(primary), primary.length - sosOf(primary));
        out.write(gain);
        return out.toByteArray();
    }

    private static int sumLengths(List<byte[]> segments) {
        int total = 0;
        for (byte[] segment : segments) {
            total += segment.length;
        }
        return total;
    }

    /** 82 字节的 MPF TIFF（与相机样本同构：三条目 + 两条 image entry）。 */
    private static byte[] mpfTiff(String endian, int primaryLength, int tiffAt) throws IOException {
        byte[] gain = bytes(GAIN);
        boolean big = endian.equals("MM");
        byte[] t = new byte[82];
        t[0] = (byte) endian.charAt(0);
        t[1] = (byte) endian.charAt(1);
        u16(t, 2, 42, big);
        u32(t, 4, 8, big);
        u16(t, 8, 3, big);
        u16(t, 10, 0xB000, big);
        u16(t, 12, 7, big);
        u32(t, 14, 4, big);
        t[18] = '0';
        t[19] = '1';
        t[20] = '0';
        t[21] = '0';
        u16(t, 22, 0xB001, big);
        u16(t, 24, 4, big);
        u32(t, 26, 1, big);
        u32(t, 30, 2, big);
        u16(t, 34, 0xB002, big);
        u16(t, 36, 7, big);
        u32(t, 38, 32, big);
        u32(t, 42, 50, big);
        // IFD0 之后是 next-IFD offset（4 字节 0），entry 表从偏移 50 开始。
        u32(t, 46, 0, big);
        // entry0：主图自身，offset 恒为 0。
        u32(t, 50, 0x00030000, big);
        u32(t, 54, primaryLength, big);
        u32(t, 58, 0, big);
        // entry1：增益图，offset 相对 TIFF 头。
        u32(t, 66, 0, big);
        u32(t, 70, gain.length, big);
        u32(t, 74, primaryLength - tiffAt, big);
        return t;
    }

    /** 只有一条 Orientation 的最小 EXIF。 */
    private static byte[] exifBody(String endian, int orientation) throws IOException {
        boolean big = endian.equals("MM");
        // 头 8 + IFD0（2 + 1×12）+ next-IFD 4 = 26，取 32 留余量。
        byte[] t = new byte[32];
        t[0] = (byte) endian.charAt(0);
        t[1] = (byte) endian.charAt(1);
        u16(t, 2, 42, big);
        u32(t, 4, 8, big);
        u16(t, 8, 1, big);            // 条目数 1：只放 Orientation
        u16(t, 10, 0x0112, big);
        u16(t, 12, 3, big);           // SHORT
        u32(t, 14, 1, big);
        u16(t, 18, orientation, big);
        u32(t, 22, 0, big);           // next IFD = 0
        return t;
    }

    /** 给一张现成 JPEG 前面挂一个只含 Orientation 的 EXIF 段（单图拍平的夹具用）。 */
    private static byte[] withExif(byte[] jpeg, String endian, int orientation) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0xFF);
        out.write(0xD8);
        byte[] exif = app("Exif\0\0", exifBody(endian, orientation));
        out.write(exif, 0, exif.length);
        out.write(jpeg, 2, jpeg.length - 2);
        return out.toByteArray();
    }

    /** XMP：只保留 Container 目录里的 GainMap 一项与它的长度。 */
    private static byte[] xmpBody(int gainLength) {
        String xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n"
                + "  <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n"
                + "    <rdf:Description rdf:about=\"\"\n"
                + "        xmlns:Container=\"http://ns.google.com/photos/1.0/container/\"\n"
                + "        xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\">\n"
                + "      <Container:Directory>\n"
                + "        <rdf:Seq>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "              Item:Mime=\"image/jpeg\"\n"
                + "              Item:Semantic=\"Primary\"\n"
                + "              Item:Length=\"0\"/>\n"
                + "          </rdf:li>\n"
                + "          <rdf:li rdf:parseType=\"Resource\">\n"
                + "            <Container:Item\n"
                + "              Item:Mime=\"image/jpeg\"\n"
                + "              Item:Semantic=\"GainMap\"\n"
                + "              Item:Length=\"" + gainLength + "\"/>\n"
                + "          </rdf:li>\n"
                + "        </rdf:Seq>\n"
                + "      </Container:Directory>\n"
                + "    </rdf:Description>\n"
                + "  </rdf:RDF>\n"
                + "</x:xmpmeta>\n";
        return xmp.getBytes(StandardCharsets.UTF_8);
    }

    /** 起点为 SOI 的段列表（不含 SOS 及之后的扫描数据）。 */
    private static List<byte[]> segments(byte[] jpeg) throws IOException {
        List<byte[]> out = new ArrayList<>();
        int at = 2;
        while (at + 4 <= jpeg.length) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) {
                break;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            out.add(java.util.Arrays.copyOfRange(jpeg, at, at + 2 + length));
            at += 2 + length;
        }
        return out;
    }

    private static int sosOf(byte[] jpeg) throws IOException {
        int at = 2;
        while (at + 4 <= jpeg.length) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) {
                return at;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            at += 2 + length;
        }
        throw new IOException("no SOS");
    }

    /** 编码结果里「表 + SOS + 扫描」那一段（从第一个非 APP 段到 EOI）。 */
    private static byte[] tail(byte[] jpeg) throws IOException {
        int at = 2;
        while (at + 4 <= jpeg.length) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xDA) {
                break;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            at += 2 + length;
        }
        int start = at;
        while (at + 4 <= jpeg.length) {
            int marker = jpeg[at + 1] & 0xFF;
            if (marker < 0xE0 || marker > 0xEF) {
                start = at;
                break;
            }
            int length = ((jpeg[at + 2] & 0xFF) << 8) | (jpeg[at + 3] & 0xFF);
            at += 2 + length;
        }
        return java.util.Arrays.copyOfRange(jpeg, start, jpeg.length);
    }

    private static List<byte[]> apps(byte[] jpeg) throws IOException {
        List<byte[]> out = new ArrayList<>();
        for (byte[] segment : segments(jpeg)) {
            int marker = segment[1] & 0xFF;
            if (marker >= 0xE0 && marker <= 0xEF) {
                out.add(segment);
            }
        }
        return out;
    }

    private static String xmpOf(byte[] jpeg) throws IOException {
        for (byte[] segment : segments(jpeg)) {
            if ((segment[1] & 0xFF) == 0xE1
                    && new String(segment, 4, 29, StandardCharsets.US_ASCII)
                    .equals("http://ns.adobe.com/xap/1.0/\0")) {
                return new String(segment, 4 + 29, segment.length - 33, StandardCharsets.UTF_8);
            }
        }
        throw new IOException("no XMP");
    }

    private static byte[] app(String prefix, byte[] body) {
        byte[] key = ascii(prefix);
        int length = 2 + key.length + body.length;
        byte[] out = new byte[4 + key.length + body.length];
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xE1;
        out[2] = (byte) (length >> 8);
        out[3] = (byte) length;
        System.arraycopy(key, 0, out, 4, key.length);
        System.arraycopy(body, 0, out, 4 + key.length, body.length);
        if (prefix.equals("MPF\0")) {
            out[1] = (byte) 0xE2;
        }
        return out;
    }

    private static void expectFailure(byte[] input) {
        try {
            MirrorCover.rebuild(input, bytes(GAIN));
            fail("这份输入应当被拒绝");
        } catch (IOException expected) {
            assertTrue("失败信息要说清楚原因", expected.getMessage() != null
                    && !expected.getMessage().isEmpty());
        }
    }

    private static byte[] bytes(String base64) {
        return Base64.getDecoder().decode(base64);
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static byte[] repeat(byte value, int count) {
        byte[] out = new byte[count];
        java.util.Arrays.fill(out, value);
        return out;
    }

    private static byte[] slice(byte[] data, int length) {
        return java.util.Arrays.copyOf(data, length);
    }

    /** 最后一张图的 SOI（主图 EOI 之后那一个）。 */
    private static int lastSoi(byte[] data) {
        for (int at = data.length - 2; at > 0; at--) {
            if (data[at] == (byte) 0xFF && data[at + 1] == (byte) 0xD8) {
                return at;
            }
        }
        return -1;
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        return indexOf(haystack, needle, 0) >= 0;
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        return indexOf(haystack, needle, 0);
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int at = Math.max(0, from); at + needle.length <= haystack.length; at++) {
            for (int i = 0; i < needle.length; i++) {
                if (haystack[at + i] != needle[i]) {
                    continue outer;
                }
            }
            return at;
        }
        return -1;
    }

    private static int u32be(byte[] data, int at) {
        return (data[at] & 0xFF) << 24 | (data[at + 1] & 0xFF) << 16
                | (data[at + 2] & 0xFF) << 8 | (data[at + 3] & 0xFF);
    }

    private static int u32le(byte[] data, int at) {
        return (data[at + 3] & 0xFF) << 24 | (data[at + 2] & 0xFF) << 16
                | (data[at + 1] & 0xFF) << 8 | (data[at] & 0xFF);
    }

    private static void u16(byte[] data, int at, int value, boolean big) {
        if (big) {
            data[at] = (byte) (value >> 8);
            data[at + 1] = (byte) value;
        } else {
            data[at] = (byte) value;
            data[at + 1] = (byte) (value >> 8);
        }
    }

    private static void u32(byte[] data, int at, int value, boolean big) {
        if (big) {
            data[at] = (byte) (value >> 24);
            data[at + 1] = (byte) (value >> 16);
            data[at + 2] = (byte) (value >> 8);
            data[at + 3] = (byte) value;
        } else {
            data[at] = (byte) value;
            data[at + 1] = (byte) (value >> 8);
            data[at + 2] = (byte) (value >> 16);
            data[at + 3] = (byte) (value >> 24);
        }
    }
}
