package com.oshare.airdrop.live;

import java.nio.charset.StandardCharsets;

/**
 * 往 EXIF 里写 `UserComment`，**只改 EXIF 段本身，其余字节一个不动**。
 *
 * <p># 为什么不能用 `ExifInterface.saveAttributes()`
 *
 * <p>2026-12-02 17:10 的故障：一张 iPhone 15 Pro 前置实况收下来，相册/微信都正常，但
 * **镜头信息没了**。查文件，`ExifIFD` 里 34 个标签都在，唯独缺 `0xA434`（LensModel）——
 * 而上一张同型号的照片里它是有的。
 *
 * <p>差别在「`oplus_` 重写有没有成功」：上一张重写抛了异常，原 EXIF 被原样留下，镜头保住了；
 * 这一张重写成功，而 `android.media.ExifInterface.saveAttributes()` 只往回写它自己那张
 * 标签清单，`LensModel`（还有 `LensMake`/`LensSerialNumber` 这一类）不在里面，就被丢掉了。
 * 它也不会告诉你丢了什么——照片照样能打开，只是拍摄信息少几行。
 *
 * <p># 现在的做法
 *
 * <p>不重写整张图。把事情降到「往 `ExifIFD` 里加/换一条 `0x9286`」：
 *
 * <ol>
 *   <li>`ExifIFD` 里已有 `UserComment`：整条搬进一个**追加在 TIFF 末尾的新 IFD**，
 *       只把这一条换成新的值；</li>
 *   <li>没有：同样搬一份到末尾，末尾多补一条。</li>
 * </ol>
 *
 * <p>两种都只改「IFD0 里那个指向 ExifIFD 的 4 字节指针」。其余标签（机型、镜头、GPS、
 * 时间、Apple 的 MakerNote）逐字节不动——它们还在原来的位置上。
 */
public final class ExifTag {

    private ExifTag() {
    }

    /** `UserComment` 的标签号。 */
    private static final int TAG_USER_COMMENT = 0x9286;
    /** `ExifIFD` 指针的标签号。 */
    private static final int TAG_EXIF_IFD = 0x8769;
    /** UNDEFINED 类型。 */
    private static final int TYPE_UNDEFINED = 7;

    /**
     * 返回写入了 `UserComment` 的新 JPEG；结构不认识时返回 {@code null}，调用方原样发送。
     *
     * <p>**不做任何猜测**：找不到 EXIF、找不到 `ExifIFD`、或者加完之后超过单个 APP1 段的
     * 上限（65535），一律返回 `null`。少一个标记只是微信不显示实况，改坏 EXIF 是照片打不开。
     */
    public static byte[] withUserComment(byte[] jpeg, String text) {
        if (jpeg == null || text == null || jpeg.length < 4) {
            return null;
        }
        byte[] value = text.getBytes(StandardCharsets.US_ASCII);
        int at = 2;
        while (at + 4 <= jpeg.length) {
            if ((jpeg[at] & 0xFF) != 0xFF) {
                return null;
            }
            int marker = jpeg[at + 1] & 0xFF;
            if (marker == 0xD9 || marker == 0xDA) {
                return null;
            }
            int length = u16be(jpeg, at + 2);
            if (length < 2 || at + 2 + length > jpeg.length) {
                return null;
            }
            if (marker == 0xE1 && length > 8
                    && jpeg[at + 4] == 'E' && jpeg[at + 5] == 'x' && jpeg[at + 6] == 'i'
                    && jpeg[at + 7] == 'f' && jpeg[at + 8] == 0 && jpeg[at + 9] == 0) {
                byte[] rebuilt = rewrite(jpeg, at + 10, at + 2 + length, value);
                if (rebuilt == null) {
                    return null;
                }
                byte[] out = new byte[jpeg.length - (2 + length) + rebuilt.length];
                System.arraycopy(jpeg, 0, out, 0, at);
                System.arraycopy(rebuilt, 0, out, at, rebuilt.length);
                System.arraycopy(jpeg, at + 2 + length, out, at + rebuilt.length,
                        jpeg.length - (at + 2 + length));
                return out;
            }
            at += 2 + length;
        }
        return null;
    }

    /** 重建整段 APP1（含 `FFE1` 与长度），TIFF 从 {@code tiffAt} 到 {@code tiffEnd}。 */
    private static byte[] rewrite(byte[] jpeg, int tiffAt, int tiffEnd, byte[] value) {
        int size = tiffEnd - tiffAt;
        if (size < 8) {
            return null;
        }
        byte[] tiff = new byte[size];
        System.arraycopy(jpeg, tiffAt, tiff, 0, size);
        boolean big = tiff[0] == 'M';
        long ifd0Long = u32(tiff, 4, big);
        if (ifd0Long < 8 || ifd0Long > size - 2) {
            return null;
        }
        int ifd0 = (int) ifd0Long;
        int count0 = u16(tiff, ifd0, big);
        if (size - ifd0 < 6 || count0 > (size - ifd0 - 6) / 12) {
            return null;
        }

        int pointerCell = -1;
        for (int i = 0; i < count0; i++) {
            int cell = ifd0 + 2 + i * 12;
            if (u16(tiff, cell, big) == TAG_EXIF_IFD) {
                pointerCell = cell;
                break;
            }
        }
        if (pointerCell < 0) {
            return null;
        }
        long subLong = u32(tiff, pointerCell + 8, big);
        if (subLong < 8 || subLong > size - 2) {
            return null;
        }
        int sub = (int) subLong;
        int count = u16(tiff, sub, big);
        if (size - sub < 6 || count > (size - sub - 6) / 12) {
            return null;
        }

        // 新 IFD 追加在 TIFF 末尾（对齐到偶数，EXIF 里偏移习惯上都是偶数）。
        int newSub = size + (size & 1);
        int kept = 0;
        for (int i = 0; i < count; i++) {
            if (u16(tiff, sub + 2 + i * 12, big) != TAG_USER_COMMENT) {
                kept++;
            }
        }
        int total = kept + 1;
        int valueAt = newSub + 2 + total * 12 + 4;
        int grown = newSub + (valueAt - newSub) + value.length + 1;
        // 单个 APP1 段的长度字段是 u16，装不下就放弃。
        if (grown + 6 + 2 > 0xFFFF) {
            return null;
        }

        byte[] next = new byte[grown];
        System.arraycopy(tiff, 0, next, 0, size);
        put16(next, newSub, total, big);
        int out = newSub + 2;
        for (int i = 0; i < count; i++) {
            int cell = sub + 2 + i * 12;
            if (u16(tiff, cell, big) == TAG_USER_COMMENT) {
                continue;
            }
            System.arraycopy(tiff, cell, next, out, 12);
            out += 12;
        }
        put16(next, out, TAG_USER_COMMENT, big);
        put16(next, out + 2, TYPE_UNDEFINED, big);
        put32(next, out + 4, value.length + 1, big);
        put32(next, out + 8, valueAt, big);
        out += 12;
        // 原 IFD 的「下一棵 IFD」指针照抄，别把 IFD1 之类弄丢。
        System.arraycopy(tiff, sub + 2 + count * 12, next, out, 4);
        System.arraycopy(value, 0, next, valueAt, value.length);
        next[valueAt + value.length] = 0;
        // 只改这一个指针：IFD0 里的 0x8769 指向新的 ExifIFD。
        put32(next, pointerCell + 8, newSub, big);

        int segLength = 2 + 6 + next.length;
        byte[] seg = new byte[2 + segLength];
        seg[0] = (byte) 0xFF;
        seg[1] = (byte) 0xE1;
        seg[2] = (byte) ((segLength >> 8) & 0xFF);
        seg[3] = (byte) (segLength & 0xFF);
        seg[4] = 'E';
        seg[5] = 'x';
        seg[6] = 'i';
        seg[7] = 'f';
        seg[8] = 0;
        seg[9] = 0;
        System.arraycopy(next, 0, seg, 10, next.length);
        return seg;
    }

    private static int u16be(byte[] d, int at) {
        return ((d[at] & 0xFF) << 8) | (d[at + 1] & 0xFF);
    }

    private static int u16(byte[] d, int at, boolean big) {
        return big ? ((d[at] & 0xFF) << 8) | (d[at + 1] & 0xFF)
                : ((d[at + 1] & 0xFF) << 8) | (d[at] & 0xFF);
    }

    private static long u32(byte[] d, int at, boolean big) {
        long a = d[at] & 0xFFL;
        long b = d[at + 1] & 0xFFL;
        long c = d[at + 2] & 0xFFL;
        long e = d[at + 3] & 0xFFL;
        return big ? (a << 24) | (b << 16) | (c << 8) | e
                : (e << 24) | (c << 16) | (b << 8) | a;
    }

    private static void put16(byte[] d, int at, int value, boolean big) {
        if (big) {
            d[at] = (byte) ((value >> 8) & 0xFF);
            d[at + 1] = (byte) (value & 0xFF);
        } else {
            d[at] = (byte) (value & 0xFF);
            d[at + 1] = (byte) ((value >> 8) & 0xFF);
        }
    }

    private static void put32(byte[] d, int at, long value, boolean big) {
        for (int i = 0; i < 4; i++) {
            int shift = big ? (3 - i) * 8 : i * 8;
            d[at + i] = (byte) ((value >> shift) & 0xFF);
        }
    }
}
