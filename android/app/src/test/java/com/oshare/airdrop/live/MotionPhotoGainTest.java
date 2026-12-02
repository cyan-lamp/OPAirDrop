package com.oshare.airdrop.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * 「主图在哪里结束」只有一条判据：EOI。
 *
 * <p>2026-12-02 的真机故障：一张 iPhone 前置实况的 MPF 里声明第二张图（增益图）为
 * 206,062 字节，而文件里 EOI 之后**一个字节都没有**——Apple 打包时把增益图丢了、声明留着。
 * 按声明去切，切点落进主图内部，`ExifInterface` 报「JPEG 缺少 EOI」，`oplus_` 标记没写上，
 * 微信就不把这张当实况（后置那张没有增益图，同一天是正常的）。
 *
 * <p>所以这里守的是「按真实字节，不按声明」：EOI 在哪，主图就在哪结束。
 */
public class MotionPhotoGainTest {

    /** 最小可解析的 JPEG：SOI + SOS(段长 2) + EOI。 */
    private static byte[] bare() {
        return new byte[] {
                (byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xDA, 0x00, 0x02,
                (byte) 0xFF, (byte) 0xD9,
        };
    }

    @Test
    public void countsNothingAfterEoi() {
        byte[] jpeg = bare();
        assertEquals("EOI 就是末尾", jpeg.length, MotionPhoto.primaryEnd(jpeg));
        assertEquals("没有附图", 0, MotionPhoto.gainMapLength(jpeg));
    }

    @Test
    public void countsTheBytesThatAreActuallyThere() {
        byte[] jpeg = bare();
        byte[] joined = new byte[jpeg.length + 120];
        System.arraycopy(jpeg, 0, joined, 0, jpeg.length);
        // 附图像一张 JPEG 那样以 SOI 开头。
        joined[jpeg.length] = (byte) 0xFF;
        joined[jpeg.length + 1] = (byte) 0xD8;

        assertEquals("主图仍结束在原 EOI", jpeg.length, MotionPhoto.primaryEnd(joined));
        assertEquals("附图长度按真实字节算", 120, MotionPhoto.gainMapLength(joined));
    }

    /**
     * 扫描数据里的 `FF D0`（重启标记）和 `FF 00`（字节填充）不能当成结束。
     *
     * <p>这两处误判会让 `primaryEnd` 提前，切出来的「主图」是半张图——比不处理更糟。
     */
    @Test
    public void restartMarkersInsideTheScanAreNotTheEnd() {
        byte[] jpeg = new byte[] {
                (byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xDA, 0x00, 0x02,
                0x11, 0x22, (byte) 0xFF, 0x00, 0x33, (byte) 0xFF, (byte) 0xD0, 0x44,
                (byte) 0xFF, (byte) 0xD9,
        };
        assertEquals(jpeg.length, MotionPhoto.primaryEnd(jpeg));
        assertEquals(0, MotionPhoto.gainMapLength(jpeg));
    }

    /** 不是 JPEG、或者截断得读不下去：返回 -1 / 0，绝不猜。 */
    @Test
    public void refusesToGuessOnBrokenInput() {
        assertEquals(-1, MotionPhoto.primaryEnd(new byte[] {1, 2, 3}));
        assertEquals(0, MotionPhoto.gainMapLength(new byte[] {1, 2, 3}));
        // 有 SOS 但永远没有 EOI
        byte[] truncated = new byte[] {
                (byte) 0xFF, (byte) 0xD8,
                (byte) 0xFF, (byte) 0xDA, 0x00, 0x02,
                0x11, 0x22, 0x33,
        };
        assertEquals(-1, MotionPhoto.primaryEnd(truncated));
        assertEquals(0, MotionPhoto.gainMapLength(truncated));
    }

    /** 切出来的主图必须还是「以 EOI 结尾的完整 JPEG」，否则重写 EXIF 一定失败。 */
    @Test
    public void theCutIsAWholeJpeg() {
        byte[] jpeg = bare();
        byte[] joined = new byte[jpeg.length + 64];
        System.arraycopy(jpeg, 0, joined, 0, jpeg.length);

        int end = MotionPhoto.primaryEnd(joined);
        byte[] primary = java.util.Arrays.copyOf(joined, end);
        assertArrayEquals("切出来的就是原主图", jpeg, primary);
        assertEquals(0xFF, primary[primary.length - 2] & 255);
        assertEquals(0xD9, primary[primary.length - 1] & 255);
    }

    /** 最小 MP4：一个 16 字节的 ftyp 就够了（`make` 只改品牌、读 tkhd）。 */
    private static byte[] mpeg() {
        return new byte[] {
                0x00, 0x00, 0x00, 0x10, 'f', 't', 'y', 'p',
                'm', 'p', '4', '2', 0x00, 0x00, 0x00, 0x00,
        };
    }

    /** SOI + MPF(APP2) + SOS + EOI。 */
    private static byte[] withMpf() {
        byte[] mpf = {
                (byte) 0xFF, (byte) 0xE2, 0x00, 0x14,
                'M', 'P', 'F', 0x00, 'M', 'M', 0x00, 0x2A,
                0x00, 0x00, 0x00, 0x08, 0x00, 0x00, 0x00, 0x00,
        };
        byte[] head = {(byte) 0xFF, (byte) 0xD8};
        byte[] tail = {(byte) 0xFF, (byte) 0xDA, 0x00, 0x02, (byte) 0xFF, (byte) 0xD9};
        byte[] out = new byte[head.length + mpf.length + tail.length];
        System.arraycopy(head, 0, out, 0, head.length);
        System.arraycopy(mpf, 0, out, head.length, mpf.length);
        System.arraycopy(tail, 0, out, head.length + mpf.length, tail.length);
        return out;
    }

    /**
     * 没有增益图时，MPF 必须丢掉。
     *
     * <p>那张前置实况的 MPF 声明「第二张图 206,062 字节」，落点正好是视频开头；留着它，
     * 播放器会把视频的前 206 KB 当 JPEG 解，于是「显示实况但播不动」。
     */
    @Test
    public void dropsTheMpfWhenThereIsNoGainMap() throws Exception {
        byte[] live = MotionPhoto.make(withMpf(), mpeg(), 0).data;
        for (int at = 0; at + 4 <= live.length; at++) {
            if (live[at] == 'M' && live[at + 1] == 'P' && live[at + 2] == 'F'
                    && live[at + 3] == 0) {
                throw new AssertionError("没有增益图却留了 MPF，位置 " + at);
            }
        }
    }

    /** 真有增益图时，MPF 要留着——它是「第二张图在哪里」的唯一说明。 */
    @Test
    public void keepsTheMpfWhenThereIsAGainMap() throws Exception {
        byte[] live = MotionPhoto.make(withMpf(), mpeg(), 4096).data;
        boolean found = false;
        for (int at = 0; at + 4 <= live.length; at++) {
            if (live[at] == 'M' && live[at + 1] == 'P' && live[at + 2] == 'F'
                    && live[at + 3] == 0) {
                found = true;
                break;
            }
        }
        org.junit.Assert.assertTrue("有增益图就必须保留 MPF", found);
    }
}
