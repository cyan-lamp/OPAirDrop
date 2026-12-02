package com.oshare.airdrop.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * 视频轨 tkhd 的解析：旋转角与宽高（2026-12-02）。
 *
 * <p>这两样以前都是错的：{@code walkMoov} 只递归 {@code moov}，而 {@code tkhd} 在
 * {@code moov/trak/tkhd}，隔着两层，所以宽高一直落 0；旋转从来没被读过，重封装时被
 * MediaMuxer 抹成恒等，iPhone 后置实况落地后视频就是横的。
 *
 * <p>用例用合成字节，不依赖真机样本——这两件事都是纯结构问题。
 */
public class MotionPhotoTkhdTest {

    private static final int FIXED = 65536;

    /** 按 box 结构拼一个只有视频轨的最小 moov。 */
    private static byte[] video(int a, int b, int c, int d, int width, int height, String handler) {
        byte[] tkhd = new byte[84];
        tkhd[0] = 0;                                        // version 0
        putInt(tkhd, 40, a);
        putInt(tkhd, 44, b);
        putInt(tkhd, 48, 0);
        putInt(tkhd, 52, c);
        putInt(tkhd, 56, d);
        putInt(tkhd, 76, width * FIXED);
        putInt(tkhd, 80, height * FIXED);

        byte[] hdlr = new byte[24];
        byte[] type = handler.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(type, 0, hdlr, 8, 4);              // handler_type 在 box 起点 +16

        byte[] mdia = box("mdia", box("hdlr", hdlr));
        byte[] trak = box("trak", concat(mdia, box("tkhd", tkhd)));
        return box("moov", trak);
    }

    private static byte[] box(String type, byte[] payload) {
        byte[] out = new byte[payload.length + 8];
        putInt(out, 0, payload.length + 8);
        System.arraycopy(type.getBytes(StandardCharsets.US_ASCII), 0, out, 4, 4);
        System.arraycopy(payload, 0, out, 8, payload.length);
        return out;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    private static void putInt(byte[] into, int at, int value) {
        into[at] = (byte) (value >>> 24);
        into[at + 1] = (byte) (value >>> 16);
        into[at + 2] = (byte) (value >>> 8);
        into[at + 3] = (byte) value;
    }

    @Test
    public void identityMatrixIsZeroDegrees() {
        assertEquals(0, MotionPhoto.rotationOfMatrix(FIXED, 0, 0, FIXED));
    }

    /** iPhone 后置实况：视频是横着录的，靠这个矩阵站直。 */
    @Test
    public void clockwiseQuarterTurnIsNinety() {
        assertEquals(90, MotionPhoto.rotationOfMatrix(0, FIXED, -FIXED, 0));
    }

    @Test
    public void counterClockwiseQuarterTurnIsTwoSeventy() {
        assertEquals(270, MotionPhoto.rotationOfMatrix(0, -FIXED, FIXED, 0));
    }

    @Test
    public void upsideDownIsOneEighty() {
        assertEquals(180, MotionPhoto.rotationOfMatrix(-FIXED, 0, 0, -FIXED));
    }

    /** 整条链路：从字节里同时读出角度与宽高——这正是落库那两个数的来源。 */
    @Test
    public void readsRotationAndSizeFromARealTrackLayout() {
        byte[] mp4 = video(0, FIXED, -FIXED, 0, 1920, 1440, "vide");
        int[] tkhd = MotionPhoto.videoTkhd(mp4);
        assertEquals(90, tkhd[0]);
        assertEquals(1920, tkhd[1]);
        assertEquals(1440, tkhd[2]);
        assertEquals(90, MotionPhoto.rotationOf(mp4));
    }

    /** 只有音频轨时不该把音频的 tkhd 当成视频（否则 o_video_* 是音轨的数字）。 */
    @Test
    public void audioOnlyTrackYieldsNothing() {
        byte[] mp4 = video(FIXED, 0, 0, FIXED, 0, 0, "soun");
        assertNull(MotionPhoto.videoTkhd(mp4));
        assertEquals(0, MotionPhoto.rotationOf(mp4));
    }

    /** 字节不完整（被截断）时返回 null，不抛——调用方要能照常合成。 */
    @Test
    public void truncatedBytesAreTolerated() {
        byte[] mp4 = video(FIXED, 0, 0, FIXED, 1920, 1440, "vide");
        byte[] cut = new byte[mp4.length / 2];
        System.arraycopy(mp4, 0, cut, 0, cut.length);
        assertNull(MotionPhoto.videoTkhd(cut));
    }

    /** 旋转角要能被 MediaMuxer 接受：只可能是 90 的整数倍。 */
    @Test
    public void everyAngleIsAMultipleOfNinety() {
        int[][] matrices = {
            {FIXED, 0, 0, FIXED}, {0, FIXED, -FIXED, 0},
            {-FIXED, 0, 0, -FIXED}, {0, -FIXED, FIXED, 0},
        };
        int[] expect = {0, 90, 180, 270};
        int[] got = new int[matrices.length];
        for (int i = 0; i < matrices.length; i++) {
            got[i] = MotionPhoto.rotationOfMatrix(
                    matrices[i][0], matrices[i][1], matrices[i][2], matrices[i][3]);
            assertEquals(0, got[i] % 90);
        }
        assertArrayEquals(expect, got);
    }
}
