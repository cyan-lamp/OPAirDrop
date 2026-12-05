package com.oshare.airdrop.live;

import com.oshare.airdrop.R;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 纹理坐标表是否真的让**用户看到**左右对调（2026-12-01）。
 *
 * <p>判据不是「数组等于某个常量」——那种断言只是把实现抄一遍，改错了也会绿。这里按
 * 顶点位置反推采样点，并且区分「编码空间」与「显示空间」：
 *
 * <p>播放器会在我们输出之后再按 `tkhd` 的旋转摆一次，所以要让用户看到水平镜像，
 * 我们在编码空间里该做的不是恒定的水平翻转。设显示旋转为 R、用户要的显示侧翻转为 H，
 * 则编码空间要施加的是
 *
 * <pre>
 *   T = R⁻¹ · H · R
 * </pre>
 *
 * <p>也就是：R = 0° / 180° 时 T 是水平翻转，R = 90° / 270° 时 T 是**垂直**翻转。
 * 两条都覆盖，才说明这段坐标表对所有方向都成立。
 *
 * <p>顶点顺序与 `VideoMirror` 里的 `GL_TRIANGLE_STRIP` 一致：
 * 0=(左,上) 1=(右,上) 2=(左,下) 3=(右,下)。
 */
public class VideoMirrorTest {

    private static final int LEFT_TOP = 0;
    private static final int RIGHT_TOP = 1;
    private static final int LEFT_BOTTOM = 2;
    private static final int RIGHT_BOTTOM = 3;

    /** u 是纹理横向，v 是纹理纵向。 */
    private static float u(float[] uv, int vertex) {
        return uv[vertex * 2];
    }

    private static float v(float[] uv, int vertex) {
        return uv[vertex * 2 + 1];
    }

    @Test
    public void with_no_rotation_the_encoded_frame_is_flipped_left_to_right() {
        float[] uv = VideoMirror.textureCoordinates(0);

        assertEquals("屏幕左侧应采纹理右侧（u=1）", 1.0f, u(uv, LEFT_TOP), 0.0001f);
        assertEquals("屏幕右侧应采纹理左侧（u=0）", 0.0f, u(uv, RIGHT_TOP), 0.0001f);
        assertEquals("横向翻转不能连带纵向", v(uv, LEFT_TOP), v(uv, RIGHT_TOP), 0.0001f);
    }

    @Test
    public void half_a_turn_still_flips_left_to_right() {
        float[] uv = VideoMirror.textureCoordinates(180);
        assertEquals(1.0f, u(uv, LEFT_TOP), 0.0001f);
        assertEquals(0.0f, u(uv, RIGHT_TOP), 0.0001f);
    }

    /**
     * 转过直角后，显示侧的左右对应编码侧的纵向，所以编码空间要翻的是 v。
     * 这条是 2026-12-01 实测补上的：只按「翻 u」写，90°/270° 的画面会变成上下颠倒。
     */
    @Test
    public void quarter_turns_flip_vertically_in_encoded_space() {
        for (int rotation : new int[] {90, 270}) {
            float[] uv = VideoMirror.textureCoordinates(rotation);

            assertEquals("rot=" + rotation + " 屏幕上方应采纹理下边（v=1）",
                    1.0f, v(uv, LEFT_TOP), 0.0001f);
            assertEquals("rot=" + rotation + " 屏幕下方应采纹理上边（v=0）",
                    0.0f, v(uv, LEFT_BOTTOM), 0.0001f);
            // 纵向翻转时，同一**列**的两个顶点 u 相同（图形没有被斜着拉伸）。
            assertEquals("rot=" + rotation + " 纵向翻转不能连带横向",
                    u(uv, LEFT_TOP), u(uv, LEFT_BOTTOM), 0.0001f);
        }
    }

    @Test
    public void every_orientation_covers_the_whole_texture_once() {
        for (int rotation : new int[] {0, 90, 180, 270}) {
            float[] uv = VideoMirror.textureCoordinates(rotation);
            assertEquals("坐标表应有 4 个顶点", 8, uv.length);
            for (float value : uv) {
                assertEquals("采样点必须落在 [0,1]（" + value + "）", 0.0f,
                        Math.max(0.0f, Math.max(-value, value - 1.0f)), 0.0001f);
            }
            // 四个顶点必须覆盖纹理的四个角，不能有两个顶点采到同一点（那会撕图）。
            boolean[] corner = new boolean[4];
            for (int vertex = 0; vertex < 4; vertex++) {
                int index = (u(uv, vertex) > 0.5f ? 1 : 0) + (v(uv, vertex) > 0.5f ? 2 : 0);
                corner[index] = true;
            }
            for (int index = 0; index < 4; index++) {
                assertEquals("rot=" + rotation + " 的角 " + index + " 没被采到", true, corner[index]);
            }
        }
    }

    /**
     * 前置 EXIF=5 的采样表：它必须是「几何推导版 + 中心对称」。
     *
     * <p>2026-12-01 22:3x 真机实测，几何推导版 {@code {0,0, 0,1, 1,0, 1,1}}
     * （每个点采 (v,u)）编码出来**上下颠倒**：天花板在下、地面在上，而同一份文件里的
     * 封面是对的。这条管线里 `uv` 还要过 SurfaceTexture 的变换矩阵，纯几何推导会整体
     * 差一个对称，所以修正只能落在实测上——把每个采样点取中心对称，等价于在已观测到
     * 的输出上再转 180°，正好抵掉多出来的那半圈。
     *
     * <p>断言写成「相对推导版取反」而不是「等于某个常量」，这样表的来历不会丢：
     * 后人看到这条就知道它是实测补偿，不是随便编的数。
     */
    @Test
    public void front_transpose_cancels_the_half_turn_seen_on_device() {
        float[] uv = VideoMirror.transposeCoordinates();
        float[] geometric = {0, 0, 0, 1, 1, 0, 1, 1};
        for (int i = 0; i < 8; i += 2) {
            assertEquals("顶点 " + (i / 2) + " 的 u 应取反", 1 - geometric[i], uv[i], 0.0001f);
            assertEquals("顶点 " + (i / 2) + " 的 v 应取反", 1 - geometric[i + 1],
                    uv[i + 1], 0.0001f);
        }
    }

    @Test
    public void front_transpose_still_covers_every_corner_once() {
        float[] uv = VideoMirror.transposeCoordinates();
        assertEquals("坐标表应有 4 个顶点", 8, uv.length);
        boolean[] corner = new boolean[4];
        for (int vertex = 0; vertex < 4; vertex++) {
            float planeU = u(uv, vertex);
            float planeV = v(uv, vertex);
            assertTrue("采样点必须在 [0,1]（" + planeU + "," + planeV + "）",
                    planeU >= 0f && planeU <= 1f && planeV >= 0f && planeV <= 1f);
            corner[(planeU > 0.5f ? 1 : 0) + (planeV > 0.5f ? 2 : 0)] = true;
        }
        // 少采一个角就会撕裂/拉伸；重复采同一点会丢内容。
        for (int index = 0; index < 4; index++) {
            assertTrue("角 " + index + " 没被采到", corner[index]);
        }
    }

    /**
     * 中心对称只改方向、不改左右关系：真机上「镜像是对的、只是转反了」这条观测
     * 必须与表的性质自洽。水平相邻的两个顶点仍然一左一右分开采，不能重合。
     */
    @Test
    public void front_transpose_keeps_horizontal_pairs_apart() {
        float[] uv = VideoMirror.transposeCoordinates();
        assertTrue("左右两个顶点不能采同一点",
                Math.abs(u(uv, LEFT_TOP) - u(uv, RIGHT_TOP)) > 0.5f
                        || Math.abs(v(uv, LEFT_TOP) - v(uv, RIGHT_TOP)) > 0.5f);
        assertTrue("上下两个顶点不能采同一点",
                Math.abs(u(uv, LEFT_TOP) - u(uv, LEFT_BOTTOM)) > 0.5f
                        || Math.abs(v(uv, LEFT_TOP) - v(uv, LEFT_BOTTOM)) > 0.5f);
    }
}
