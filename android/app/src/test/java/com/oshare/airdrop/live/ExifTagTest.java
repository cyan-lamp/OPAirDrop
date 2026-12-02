package com.oshare.airdrop.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.Test;

/**
 * 写 `UserComment` 时**不能碰别的标签**。
 *
 * <p>2026-12-02 17:10 的真机故障：一张 iPhone 15 Pro 前置实况收下来，相册、微信都正常，
 * 但**镜头信息没了**。原因是那时候用 `ExifInterface.saveAttributes()` 重写整张图，而它只写回
 * 自己那张标签清单——`LensModel`(0xA434) 不在里面，就被静默丢掉。上一张同样处理却保住了，
 * 是因为那次重写抛异常、原字节被留了下来。
 *
 * <p>所以这里守两条：镜头标签必须逐字节还在；`UserComment` 必须能加上。
 */
public class ExifTagTest {

    private static final String LENS = "iPhone 15 Pro front TrueDepth camera 2.69mm f/1.9";

    /** 造一段最小 EXIF：IFD0 只有一个指向 ExifIFD 的指针，ExifIFD 里有一条 LensModel。 */
    private static byte[] exif() {
        byte[] lens = (LENS + "\0").getBytes(StandardCharsets.US_ASCII);
        int ifd0 = 8;
        int sub = ifd0 + 2 + 12 + 4;                 // IFD0 之后
        int valueAt = sub + 2 + 12 + 4;              // ExifIFD 只有一条，值区紧随其后
        byte[] tiff = new byte[valueAt + lens.length];
        tiff[0] = 'M';
        tiff[1] = 'M';
        put16(tiff, 2, 42);
        put32(tiff, 4, ifd0);
        // IFD0：0x8769 → ExifIFD
        put16(tiff, ifd0, 1);
        put16(tiff, ifd0 + 2, 0x8769);
        put16(tiff, ifd0 + 4, 4);
        put32(tiff, ifd0 + 6, 1);
        put32(tiff, ifd0 + 10, sub);
        put32(tiff, ifd0 + 14, 0);
        // ExifIFD：0xA434 LensModel
        put16(tiff, sub, 1);
        put16(tiff, sub + 2, 0xA434);
        put16(tiff, sub + 4, 2);
        put32(tiff, sub + 6, lens.length);
        put32(tiff, sub + 10, valueAt);
        put32(tiff, sub + 14, 0);
        System.arraycopy(lens, 0, tiff, valueAt, lens.length);
        return tiff;
    }

    private static byte[] jpeg() {
        byte[] tiff = exif();
        int segLength = 2 + 6 + tiff.length;
        byte[] out = new byte[2 + 2 + segLength + 6];  // SOI + 标记 + 段 + SOS(4) + EOI(2)
        out[0] = (byte) 0xFF;
        out[1] = (byte) 0xD8;
        out[2] = (byte) 0xFF;
        out[3] = (byte) 0xE1;
        out[4] = (byte) ((segLength >> 8) & 0xFF);
        out[5] = (byte) (segLength & 0xFF);
        out[6] = 'E';
        out[7] = 'x';
        out[8] = 'i';
        out[9] = 'f';
        out[10] = 0;
        out[11] = 0;
        System.arraycopy(tiff, 0, out, 12, tiff.length);
        int at = 12 + tiff.length;
        out[at] = (byte) 0xFF;
        out[at + 1] = (byte) 0xDA;
        out[at + 2] = 0;
        out[at + 3] = 2;
        out[at + 4] = (byte) 0xFF;
        out[at + 5] = (byte) 0xD9;
        return out;
    }

    @Test
    public void addsTheTagAndKeepsLensModel() {
        byte[] tagged = ExifTag.withUserComment(jpeg(), "oplus_IMG_0540.JPG");
        assertNotNull("应该能加上标记", tagged);
        assertTrue("镜头信息必须原样保留",
                indexOf(tagged, LENS.getBytes(StandardCharsets.US_ASCII)) >= 0);
        assertTrue("标记必须写进去",
                indexOf(tagged, "oplus_IMG_0540.JPG".getBytes(StandardCharsets.US_ASCII)) >= 0);
        assertEquals(0xFF, tagged[0] & 255);
        assertEquals(0xD8, tagged[1] & 255);
        assertEquals(0xFF, tagged[tagged.length - 2] & 255);
        assertEquals(0xD9, tagged[tagged.length - 1] & 255);
    }

    /**
     * 已有 `UserComment` 时要替换，且**只能有一条**。
     *
     * <p>注意不能拿「旧值字符串还在不在」当判据：旧值那段字节留在 TIFF 里没人引用，
     * 只是死数据（读取方按 IFD 走，看不到它）。要守的是「IFD 里只有一条 0x9286，且值是新写的」。
     */
    @Test
    public void replacesAnExistingComment() {
        byte[] once = ExifTag.withUserComment(jpeg(), "oplus_OLD.JPG");
        assertNotNull(once);
        byte[] twice = ExifTag.withUserComment(once, "oplus_NEW.JPG");
        assertNotNull(twice);
        assertEquals("只该有一条 UserComment", 1, countUserComment(twice));
        assertEquals("写进去的是新值", "oplus_NEW.JPG", readUserComment(twice));
        assertTrue("镜头信息仍要在",
                indexOf(twice, LENS.getBytes(StandardCharsets.US_ASCII)) >= 0);
    }

    /** 数一下 ExifIFD 里有几条 `0x9286`。 */
    private static int countUserComment(byte[] jpeg) {
        byte[] tiff = tiffOf(jpeg);
        int ifd0 = (int) u32(tiff, 4);
        int count0 = u16(tiff, ifd0);
        for (int i = 0; i < count0; i++) {
            int cell = ifd0 + 2 + i * 12;
            if (u16(tiff, cell) == 0x8769) {
                int sub = (int) u32(tiff, cell + 8);
                int n = u16(tiff, sub);
                int found = 0;
                for (int k = 0; k < n; k++) {
                    if (u16(tiff, sub + 2 + k * 12) == 0x9286) {
                        found++;
                    }
                }
                return found;
            }
        }
        return -1;
    }

    /** 读出 `UserComment` 的当前值。 */
    private static String readUserComment(byte[] jpeg) {
        byte[] tiff = tiffOf(jpeg);
        int ifd0 = (int) u32(tiff, 4);
        int count0 = u16(tiff, ifd0);
        for (int i = 0; i < count0; i++) {
            int cell = ifd0 + 2 + i * 12;
            if (u16(tiff, cell) == 0x8769) {
                int sub = (int) u32(tiff, cell + 8);
                int n = u16(tiff, sub);
                for (int k = 0; k < n; k++) {
                    int e = sub + 2 + k * 12;
                    if (u16(tiff, e) == 0x9286) {
                        int length = (int) u32(tiff, e + 4);
                        int at = (int) u32(tiff, e + 8);
                        return new String(tiff, at, length - 1, StandardCharsets.US_ASCII);
                    }
                }
            }
        }
        return null;
    }

    private static byte[] tiffOf(byte[] jpeg) {
        int length = u16be(jpeg, 4);
        byte[] tiff = new byte[length - 8];
        System.arraycopy(jpeg, 12, tiff, 0, tiff.length);
        return tiff;
    }

    private static int u16be(byte[] d, int at) {
        return ((d[at] & 0xFF) << 8) | (d[at + 1] & 0xFF);
    }

    private static int u16(byte[] d, int at) {
        return ((d[at] & 0xFF) << 8) | (d[at + 1] & 0xFF);
    }

    private static long u32(byte[] d, int at) {
        return ((long) (d[at] & 0xFF) << 24) | ((d[at + 1] & 0xFF) << 16)
                | ((d[at + 2] & 0xFF) << 8) | (d[at + 3] & 0xFF);
    }

    /** 没有 EXIF 段、或者不是 JPEG：返回 null，绝不猜。 */
    @Test
    public void refusesWhenThereIsNothingToEdit() {
        assertNull(ExifTag.withUserComment(new byte[] {1, 2, 3}, "x"));
        assertNull(ExifTag.withUserComment(new byte[] {(byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xDA, 0, 2, (byte) 0xFF, (byte) 0xD9}, "x"));
    }

    /** 只改 EXIF 段：段前后的字节必须逐字节相同。 */
    @Test
    public void touchesNothingOutsideTheExifSegment() {
        byte[] source = jpeg();
        byte[] tagged = ExifTag.withUserComment(source, "oplus_X.JPG");
        assertNotNull(tagged);
        // SOS 之后的扫描数据与 EOI 原样。
        assertEquals(source[source.length - 2], tagged[tagged.length - 2]);
        assertEquals(source[source.length - 1], tagged[tagged.length - 1]);
        assertEquals(source[0], tagged[0]);
        assertEquals(source[1], tagged[1]);
        byte[] prefix = Arrays.copyOf(source, 2);
        assertTrue(Arrays.equals(prefix, Arrays.copyOf(tagged, 2)));
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        for (int at = 0; at + needle.length <= hay.length; at++) {
            boolean all = true;
            for (int i = 0; i < needle.length; i++) {
                if (hay[at + i] != needle[i]) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return at;
            }
        }
        return -1;
    }

    private static void put16(byte[] d, int at, int value) {
        d[at] = (byte) ((value >> 8) & 0xFF);
        d[at + 1] = (byte) (value & 0xFF);
    }

    private static void put32(byte[] d, int at, int value) {
        d[at] = (byte) ((value >> 24) & 0xFF);
        d[at + 1] = (byte) ((value >> 16) & 0xFF);
        d[at + 2] = (byte) ((value >> 8) & 0xFF);
        d[at + 3] = (byte) (value & 0xFF);
    }
}
