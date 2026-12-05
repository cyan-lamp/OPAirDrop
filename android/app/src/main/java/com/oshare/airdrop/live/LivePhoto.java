package com.oshare.airdrop.live;

import com.oshare.airdrop.App;
import com.oshare.airdrop.receive.Publish;

import com.oshare.airdrop.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * 接收侧：把一对「图 + 配对视频」合成一张实况，并写回暂存文件。
 *
 * <p>这个包（{@code com.oshare.airdrop.live}）只管实况一件事，收发两侧都在这里：
 *
 * <pre>
 *   MotionPhoto   格式层：配对判据、合成、重封装、增益图长度、plist/AppleDouble 识别
 *   MirrorCover   静图拍平：前置判据、转置、EXIF 尺寸与 MPF 偏重算
 *   VideoMirror   视频拍平：按逆矩阵重编码
 *   LivePhoto     编排：接收时决定「拍平 / 只换容器 / 原样」，然后合成
 * </pre>
 *
 * <p>2026-12-02 从 {@code Publish} 里抽出来。Publish 只负责「搬进公共目录 + 插媒体库」，
 * 实况怎么处理不该混在里面。
 */
public final class LivePhoto {

    private static final String TAG = "LivePhoto";

    private LivePhoto() {
    }

    /**
     * 合成一张实况，并把结果写回 {@code image}。
     *
     * <p>三条路径，按证据走，不猜：
     *
     * <table>
     *   <tr><th>判据</th><th>处理</th><th>为什么</th></tr>
     *   <tr><td>Orientation ∈ {5,7} 且视频矩阵 det&lt;0</td><td>静图与增益图转置 + 视频按逆矩阵重编码</td>
     *       <td>iPhone 前置的镜像只写在元数据里，微信不认 Orientation=5</td></tr>
     *   <tr><td>否则，视频是 QuickTime</td><td>只重封装成 MP4，不重编码</td>
     *       <td>MOV 相册能播、微信不能播</td></tr>
     *   <tr><td>其余</td><td>原样</td><td>后置实况没什么要改的</td></tr>
     * </table>
     *
     * <p>前置判定必须在**图和视频都还是独立文件**时做：这时视频字节可读、tkhd 矩阵还在。
     * 合成之后视频已嵌进 JPEG 尾部，判据读不到。
     *
     * @param image 静图（暂存），成功时被合成结果覆盖
     * @param video 配对的视频（暂存）。**不改它**——
     *              拍平与重封装的产物都写到同目录的派生文件，原文件留给失败路径照常落库
     * @return 合成结果，供调用方填 {@code o_is_live_photo} 等列
     * @throws IOException 合成失败；调用方应保留原图与视频各自落库
     */
    private static final long MAX_LIVE_COMPONENT_BYTES = 64L << 20;

    public static MotionPhoto.Motion fuse(File image, File video) throws IOException {
        if (image.length() > MAX_LIVE_COMPONENT_BYTES || video.length() > MAX_LIVE_COMPONENT_BYTES) {
            throw new IOException("实况成员过大，跳过合成以免内存溢出");
        }
        byte[] original = Files.readAllBytes(image.toPath());
        byte[] videoBytes = Files.readAllBytes(video.toPath());
        byte[] imageBytes = original;
        if (MirrorCover.looksLikeFrontCamera(original, videoBytes)) {
            // 2026-12-01 真机验收：iPhone 前置（EXIF=5 + 视频反射矩阵）的镜像只写在元数据里。
            // 要让它在本机四个 App 里都正常，必须把方向压进像素，并同步 EXIF 尺寸与 MPF。
            imageBytes = MirrorCover.flattenFront(original);
            videoBytes = VideoMirror.flattenTransposeBytes(videoBytes, beside(video, ".flat.mp4"));
            Log.i(TAG, "前置实况已拍平：" + image.getName() + "（图 " + imageBytes.length + " B）");
        } else if (MotionPhoto.isQuickTime(videoBytes)) {
            // iPhone 转发别人的实况时给的是 QuickTime 容器（ftyp=qt），微信/抖音/小红书都不认，
            // 只有相册能播。passthrough 换容器、不重编码；失败就保留原视频，
            // 不能因此把实况拆散。
            try {
                videoBytes = MotionPhoto.remuxBytes(videoBytes, beside(video, ".mp4"));
                Log.i(TAG, "视频是 QuickTime，已重封装为 MP4：" + video.getName());
            } catch (IOException | RuntimeException failed) {
                Log.w(TAG, "QuickTime 重封装失败，保留原视频：" + failed);
            }
        }
        imageBytes = tagOplus(image, imageBytes);
        videoBytes = MotionPhoto.withIsomBrand(videoBytes);
        MotionPhoto.Motion motion = MotionPhoto.make(imageBytes, videoBytes,
                MotionPhoto.gainMapLength(imageBytes));
        Files.write(image.toPath(), motion.data);
        Log.i(TAG, "实况照片已合成：" + image.getName() + "（含 "
                + motion.data.length / 1024 + " KiB，视频 "
                + motion.durationMs + "ms " + motion.width + "x" + motion.height + "）");
        return motion;
    }

    /**
     * 往 EXIF 里写一个 {@code oplus_} 前缀的 UserComment——ColorOS 相册与微信都认这个标记。
     *
     * <p># 为什么不用 `ExifInterface`（2026-12-02 17:10）
     *
     * <p>以前这里用 `ExifInterface.setAttribute` + `saveAttributes()` 重写整张图。两个代价：
     *
     * <ol>
     *   <li>它重写 JPEG 时**只保留自己那张标签清单**，`LensModel`(0xA434)、`LensMake`、
     *       `LensSerialNumber` 这些不在清单里，会被静默丢掉——用户看到的就是「发回来
     *       镜头信息没了」，而照片本身还能正常打开，没有任何报错；</li>
     *   <li>它只保留到 EOI，主图之后的附图（增益图）会被整段截掉，所以之前还要先切开、
     *       再 `reanchorMpf` 拼回去——一条本来就不该存在的复杂度。</li>
     * </ol>
     *
     * <p>现在改成字节级写：只重建 EXIF 那一段，且只加/换一条 `0x9286`。其余标签还在原来的
     * 位置上，附图也不在 EXIF 段里，两边都不受影响。
     *
     * <p>失败（结构不认识 / 加完超过 APP1 上限）就原样返回：少一个标记只是微信不显示实况，
     * 改坏 EXIF 是照片打不开。
     */
    private static byte[] tagOplus(File image, byte[] imageBytes) {
        byte[] tagged = ExifTag.withUserComment(imageBytes, "oplus_" + image.getName());
        if (tagged == null) {
            Log.w(TAG, "写 oplus_ 标记失败，原样保留：" + image.getName());
            return imageBytes;
        }
        if (MirrorCover.orientationOf(tagged) != MirrorCover.orientationOf(imageBytes)) {
            Log.w(TAG, "写 oplus_ 标记后方向变了，退回原字节");
            return imageBytes;
        }
        return tagged;
    }


    /** 派生文件与源文件同目录：暂存目录发布完就删，多出来的临时文件不会残留。 */
    private static String beside(File source, String suffix) {
        return new File(source.getParentFile(), source.getName() + suffix).getPath();
    }
}
