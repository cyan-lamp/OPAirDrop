package com.oshare.airdrop.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;

import org.junit.Assume;
import org.junit.Test;

/**
 * 发出前的编码判据：`avc1` 之外一律转成 H.264。
 *
 * <p>2026-12-02 的真机故障：相机拍的实况（HEVC `hvc1`）发到 iPhone，播放时**白屏**。
 * 把发出去的那段拿回来验，ffmpeg 完整解码无错、首帧平均 RGB 131/140/135（不是白帧），
 * 说明样本数据没问题，是 iOS 不认这段 HEVC 补片——苹果自己的实况视频一律是 `avc1`。
 *
 * <p>判据读错一个字节的后果是「该转的没转」（继续白屏）或「不该转的白转一次」，
 * 两种都值得用真实字节守住，所以这里直接读真机样本，不造桩。
 */
public class MotionPhotoCodecTest {

    private static final File ROOT =
            new File("D:/Downloads/project/.workbuddy/tmp/live");

    private static byte[] sample(String name) throws Exception {
        File file = new File(ROOT, name);
        Assume.assumeTrue("真机样本不在本机，跳过：" + name, file.isFile());
        return Files.readAllBytes(file.toPath());
    }

    /** 相机拍的（HEVC）：必须认出 `hvc1`，并判定为「要转码」。 */
    @Test
    public void recognisesTheCameraVideoThatBlanksOnIos() throws Exception {
        byte[] video = sample("sent-video.mov");
        String codec = MotionPhoto.videoCodec(video);
        assertEquals("hvc1", codec);
        assertFalse("HEVC 必须转码，否则 iPhone 白屏", MotionPhoto.isAvc(video));
    }

    /** iPhone 自己发的（H.264）：一个字节都不该动。 */
    @Test
    public void leavesApplesOwnVideoAlone() throws Exception {
        byte[] video = sample("apple-IMG_9682.MOV");
        assertEquals("avc1", MotionPhoto.videoCodec(video));
        assertTrue("苹果的实况视频是 H.264，不该再转一次", MotionPhoto.isAvc(video));
    }

    @Test
    public void refusesToGuessOnJunk() {
        assertEquals("", MotionPhoto.videoCodec(new byte[] {1, 2, 3}));
        assertFalse(MotionPhoto.isAvc(new byte[] {1, 2, 3}));
    }
}
