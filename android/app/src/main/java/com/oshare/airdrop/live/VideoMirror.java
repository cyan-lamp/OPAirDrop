package com.oshare.airdrop.live;

import com.oshare.airdrop.Log;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Surface 解码、GL 像素翻转、Surface H.264 编码及 MP4 封装。 */
public final class VideoMirror {
    private static final int EXTERNAL_TEXTURE = 0x8D65;
    private static final int EGL_RECORDABLE = 0x3142;
    private static final long WAIT_US = 10_000;
    private static final String VERTEX = "attribute vec2 position; attribute vec2 texCoord; uniform mat4 transform;"
            + "varying vec2 uv; void main(){gl_Position=vec4(position,0.,1.);"
            + "uv=(transform*vec4(texCoord,0.,1.)).xy;}";
    private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying vec2 uv; uniform samplerExternalOES image;"
            + "void main(){gl_FragColor=texture2D(image,uv);}";

    private VideoMirror() {}

    /**
     * 字节进、字节出：把 `input` 写到临时文件，翻好再读回。
     *
     * <p>为什么要走文件：MediaExtractor 只认路径或 fd，没有内存入口。调用方给的是
     * 接收暂存目录里的视频字节，写一份临时文件没有副作用（该目录发布完就删）。
     */
    public static byte[] mirrorVideoBytes(byte[] input, String tempPath) throws IOException {
        return transcodeBytes(input, tempPath, false);
    }

    /** EXIF=5 前置：字节输入，转置像素并输出无旋转矩阵的 MP4。 */
    public static byte[] flattenTransposeBytes(byte[] input, String tempPath) throws IOException {
        return transcodeBytes(input, tempPath, true);
    }

    private static byte[] transcodeBytes(byte[] input, String tempPath, boolean transpose)
            throws IOException {
        File source = new File(tempPath + ".in");
        File target = new File(tempPath);
        try {
            java.nio.file.Files.write(source.toPath(), input);
            transcode(source, target, transpose);
            return java.nio.file.Files.readAllBytes(target.toPath());
        } finally {
            // 暂存目录发布完会删；失败时先清理本次新建的临时文件。
            source.delete();
            target.delete();
        }
    }

    public static File mirrorVideo(File input, File output) throws IOException {
        return transcode(input, output, false);
    }

    /** EXIF 5 的转置拍平：交换输出宽高，像素转置，MP4 不继承旧 tkhd 旋转。 */
    public static File flattenTranspose(File input, File output) throws IOException {
        return transcode(input, output, true);
    }

    private static File transcode(File input, File output, boolean transpose) throws IOException {
        if (input.getCanonicalFile().equals(output.getCanonicalFile())) {
            throw new IOException("输入与输出不能为同一个文件");
        }
        if (output.exists() && !output.delete()) throw new IOException("无法覆盖已有文件：" + output);
        MediaExtractor video = new MediaExtractor();
        MediaExtractor audio = new MediaExtractor();
        MediaCodec decoder = null, encoder = null;
        MediaMuxer muxer = null;
        Surface inputSurface = null, outputSurface = null;
        SurfaceTexture texture = null;
        HandlerThread callbacks = null;
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface window = EGL14.EGL_NO_SURFACE;
        boolean muxing = false;
        boolean success = false;
        File preparedInput = input;
        File tempFtyp = null;
        try {
            byte[] raw = java.nio.file.Files.readAllBytes(input.toPath());
            byte[] normalized = MotionPhoto.ensureFtyp(raw);
            if (normalized != raw) {
                tempFtyp = new File(output.getParentFile(), output.getName() + ".ftyp.mov");
                java.nio.file.Files.write(tempFtyp.toPath(), normalized);
                preparedInput = tempFtyp;
            }
            video.setDataSource(preparedInput.getAbsolutePath());
            audio.setDataSource(preparedInput.getAbsolutePath());
            int videoIndex = track(video, "video/");
            if (videoIndex < 0) throw new IOException("缺少视频轨");
            int audioIndex = track(audio, "audio/");
            MediaFormat source = video.getTrackFormat(videoIndex);
            int width = source.getInteger(MediaFormat.KEY_WIDTH);
            int height = source.getInteger(MediaFormat.KEY_HEIGHT);
            int fps = source.containsKey(MediaFormat.KEY_FRAME_RATE)
                    ? Math.max(1, source.getInteger(MediaFormat.KEY_FRAME_RATE)) : 30;
            MediaFormat target = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                    transpose ? height : width, transpose ? width : height);
            target.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            target.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1_000_000, width * height * fps / 8));            target.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            target.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = encoder.createInputSurface();
            encoder.start();

            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new IOException("EGL 初始化失败");
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE, 1, EGL14.EGL_NONE};
            if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0)
                throw new IOException("没有可录制的 EGL 配置");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            window = EGL14.eglCreateWindowSurface(display, configs[0], inputSurface,
                    new int[] {EGL14.EGL_NONE}, 0);
            if (!EGL14.eglMakeCurrent(display, window, window, context)) throw new IOException("EGL 绑定失败");

            int program = link();
            int[] name = new int[1];
            GLES20.glGenTextures(1, name, 0);
            GLES20.glBindTexture(EXTERNAL_TEXTURE, name[0]);
            GLES20.glTexParameteri(EXTERNAL_TEXTURE, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(EXTERNAL_TEXTURE, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(EXTERNAL_TEXTURE, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(EXTERNAL_TEXTURE, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            texture = new SurfaceTexture(name[0]);
            callbacks = new HandlerThread("video-mirror-frame");
            callbacks.start();
            final Object lock = new Object();
            final boolean[] ready = {false};
            texture.setOnFrameAvailableListener(frame -> {
                synchronized (lock) { ready[0] = true; lock.notifyAll(); }
            }, new Handler(callbacks.getLooper()));
            outputSurface = new Surface(texture);
            // 解码端按存储像素输出，不要让 tkhd 的旋转先落到解码图上。
            // 旧镜像模式沿用原旋转提示；前置 transpose 模式已把方向压进像素，
            // 既不能交给 muxer.setOrientationHint，也不能保留旧 tkhd 矩阵。
            int rotation = source.containsKey(MediaFormat.KEY_ROTATION)
                    ? source.getInteger(MediaFormat.KEY_ROTATION) : 0;
            source.setInteger(MediaFormat.KEY_ROTATION, 0);
            decoder = MediaCodec.createDecoderByType(source.getString(MediaFormat.KEY_MIME));
            decoder.configure(source, outputSurface, null, 0);
            decoder.start();
            video.selectTrack(videoIndex);

            FloatBuffer vertices = floats(-1, -1, 1, -1, -1, 1, 1, 1);
            // SurfaceTexture 负责解码器纹理的竖向变换；前置 EXIF=5 的原始像素
            // 需沿主对角线转置。输出宽高互换且 MP4 不再携带旧旋转矩阵。
            FloatBuffer coordinates = floats(transpose
                    ? transposeCoordinates() : textureCoordinates(rotation));
            int position = GLES20.glGetAttribLocation(program, "position");
            int texCoord = GLES20.glGetAttribLocation(program, "texCoord");
            int transform = GLES20.glGetUniformLocation(program, "transform");
            float[] matrix = new float[16];
            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            // 转置模式输出已是「用户看到的方向」，再写旋转提示就会二次旋转。
            if (!transpose && rotation != 0) muxer.setOrientationHint(rotation);
            int outVideo = -1, outAudio = -1;
            QuickTimePcm.EncodedAudio fallbackAudio = null;
            MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
            boolean fed = false, decodedEnd = false, encodedEnd = false;
            int frames = 0;
            long lastProgress = System.nanoTime();
            while (!encodedEnd) {
                if (System.nanoTime() - lastProgress > 30_000_000_000L)
                    throw new IOException("视频转码等待超时");
                if (!fed) {
                    int index = decoder.dequeueInputBuffer(WAIT_US);
                    if (index >= 0) {
                        ByteBuffer buffer = decoder.getInputBuffer(index);
                        buffer.clear();
                        int size = video.readSampleData(buffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            fed = true;
                        } else {
                            decoder.queueInputBuffer(index, 0, size, video.getSampleTime(), 0);
                            video.advance();
                        }
                        lastProgress = System.nanoTime();
                    }
                }
                if (!decodedEnd) {
                    int index = decoder.dequeueOutputBuffer(decoded, WAIT_US);
                    if (index >= 0) {
                        boolean draw = decoded.size > 0;
                        decoder.releaseOutputBuffer(index, draw);
                        if (draw) {
                            synchronized (lock) {
                                long deadline = System.nanoTime() + 3_000_000_000L;
                                while (!ready[0]) {
                                    long remaining = deadline - System.nanoTime();
                                    if (remaining <= 0) throw new IOException("等待解码画面超时");
                                    lock.wait(Math.max(1, remaining / 1_000_000));
                                }
                                ready[0] = false;
                            }
                            texture.updateTexImage();
                            texture.getTransformMatrix(matrix);
                            GLES20.glViewport(0, 0,
                                    transpose ? height : width, transpose ? width : height);
                            GLES20.glUseProgram(program);
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                            GLES20.glBindTexture(EXTERNAL_TEXTURE, name[0]);
                            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0);
                            GLES20.glEnableVertexAttribArray(position);
                            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices);
                            GLES20.glEnableVertexAttribArray(texCoord);
                            GLES20.glVertexAttribPointer(texCoord, 2, GLES20.GL_FLOAT, false, 0, coordinates);
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                            EGLExt.eglPresentationTimeANDROID(display, window, decoded.presentationTimeUs * 1000);
                            if (!EGL14.eglSwapBuffers(display, window)) throw new IOException("提交编码画面失败");
                            frames++;
                        }
                        if ((decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoder.signalEndOfInputStream();
                            decodedEnd = true;
                        }
                        lastProgress = System.nanoTime();
                    }
                }
                for (;;) {
                    int index = encoder.dequeueOutputBuffer(encoded, decodedEnd ? WAIT_US : 0);
                    if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (muxing) throw new IOException("编码格式重复变更");
                        outVideo = muxer.addTrack(encoder.getOutputFormat());
                        if (audioIndex >= 0) {
                            MediaFormat audioFormat = audio.getTrackFormat(audioIndex);
                            String audioMime = audioFormat.getString(MediaFormat.KEY_MIME);
                            if (MediaFormat.MIMETYPE_AUDIO_AAC.equals(audioMime)) {
                                outAudio = muxer.addTrack(audioFormat);
                            } else {
                                fallbackAudio = QuickTimePcm.tryEncode(normalized);
                                if (fallbackAudio != null) {
                                    outAudio = muxer.addTrack(fallbackAudio.format);
                                    Log.i("VideoMirror", "实况音频 " + audioMime + " ("
                                            + fallbackAudio.sourceFourcc + ") -> AAC 保留");
                                } else {
                                    Log.w("VideoMirror",
                                            "实况音频是 " + audioMime + "，无法封装进 MP4，丢弃音频轨");
                                }
                            }
                        } else {
                            fallbackAudio = QuickTimePcm.tryEncode(normalized);
                            if (fallbackAudio != null) {
                                outAudio = muxer.addTrack(fallbackAudio.format);
                                Log.i("VideoMirror", "实况 QuickTime " + fallbackAudio.sourceFourcc
                                        + " -> AAC 保留 (" + fallbackAudio.samples.size() + " frames)");
                            }
                        }
                        muxer.start();
                        muxing = true;
                    } else if (index >= 0) {
                        if (encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            if (!muxing) throw new IOException("编码输出早于格式通知");
                            ByteBuffer buffer = encoder.getOutputBuffer(index);
                            buffer.position(encoded.offset);
                            buffer.limit(encoded.offset + encoded.size);
                            muxer.writeSampleData(outVideo, buffer, encoded);
                        }
                        encodedEnd = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        encoder.releaseOutputBuffer(index, false);
                        lastProgress = System.nanoTime();
                    }
                }
            }
            if (frames == 0) throw new IOException("没有可用的视频帧");
            if (outAudio >= 0) {
                if (fallbackAudio != null) {
                    fallbackAudio.writeTo(muxer, outAudio);
                } else {
                    audio.selectTrack(audioIndex);
                    MediaFormat format = audio.getTrackFormat(audioIndex);
                    int capacity = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                            ? Math.max(1 << 20, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)) : 1 << 20;
                    ByteBuffer buffer = ByteBuffer.allocateDirect(capacity);
                    MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
                    for (;;) {
                        buffer.clear();
                        int size = audio.readSampleData(buffer, 0);
                        if (size < 0) break;
                        sample.set(0, size, audio.getSampleTime(), audio.getSampleFlags());
                        muxer.writeSampleData(outAudio, buffer, sample);
                        audio.advance();
                    }
                }
            }
            muxer.stop();
            muxing = false;
            success = true;
            return output;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("等待视频帧被中断", ex);
        } catch (RuntimeException ex) {
            throw new IOException("视频翻转失败", ex);
        } finally {
            if (decoder != null) { try { decoder.stop(); } catch (RuntimeException ignored) {} decoder.release(); }
            if (encoder != null) { try { encoder.stop(); } catch (RuntimeException ignored) {} encoder.release(); }
            if (muxer != null) {
                if (muxing) try { muxer.stop(); } catch (RuntimeException ignored) {}
                muxer.release();
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglTerminate(display);
                EGL14.eglReleaseThread();
            }
            if (outputSurface != null) outputSurface.release();
            if (inputSurface != null) inputSurface.release();
            if (texture != null) texture.release();
            if (callbacks != null) callbacks.quitSafely();
            video.release();
            audio.release();
            if (tempFtyp != null) tempFtyp.delete();
            if (!success) output.delete();
        }
    }

    public static float[] textureCoordinates(int rotation) {
        if (rotation == 90 || rotation == 270) {
            // 显示方向转过直角时，编码画面的竖直翻转才是显示画面的水平翻转。
            return new float[] {0, 1, 1, 1, 0, 0, 1, 0};
        }
        return new float[] {1, 0, 0, 0, 1, 1, 0, 1};
    }

    /**
     * 前置 EXIF=5（transpose）的采样坐标，与封面的转置同构。
     *
     * <p>顶点顺序与 {@link #textureCoordinates(int)} 一致：0=左上 1=右上 2=左下 3=右下。
     *
     * <p># 为什么不是「显示点 (x,y) 采纹理 (y,x)」
     *
     * <p>2026-12-01 22:3x 真机实测：按那个直觉写出来的表 {@code {0,0, 0,1, 1,0, 1,1}}
     * 编码出来是**上下颠倒**的（天花板在下、地面在上），而封面是对的——也就是视频比
     * 封面多转了 180°。原因是这条管线上 `uv` 还要过 SurfaceTexture 的变换矩阵，
     * 纹理坐标的原点与屏幕并不重合，纯几何推导会整体差一个对称。
     *
     * <p>所以这张表是在实测结果上取的**中心对称**（{@code (u,v) → 1-u, 1-v}）：它等价于
     * 在已观测到的输出上再转 180°，把多出来的那半圈抵消掉。中心对称不改变左右关系，
     * 所以「镜像是对的」这一条仍然成立。
     *
     * <p>配套条件（缺一不可）：输出宽高互换、`tkhd` 不写旋转提示。两者任意一个漏掉，
     * 播放器会再转一次。
     */
    public static float[] transposeCoordinates() {
        return new float[] {1, 1, 1, 0, 0, 1, 0, 0};
    }

    private static int track(MediaExtractor extractor, String prefix) {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith(prefix)) return i;
        }
        return -1;
    }

    private static FloatBuffer floats(float... values) {
        FloatBuffer result = ByteBuffer.allocateDirect(values.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        result.put(values);
        result.position(0);
        return result;
    }

    private static int shader(int type, String source) throws IOException {
        int handle = GLES20.glCreateShader(type);
        GLES20.glShaderSource(handle, source);
        GLES20.glCompileShader(handle);
        int[] status = new int[1];
        GLES20.glGetShaderiv(handle, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) throw new IOException("GL shader 编译失败: " + GLES20.glGetShaderInfoLog(handle));
        return handle;
    }

    private static int link() throws IOException {
        int vertex = shader(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fragment = shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vertex);
        GLES20.glAttachShader(program, fragment);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vertex);
        GLES20.glDeleteShader(fragment);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if (status[0] == 0) throw new IOException("GL shader 链接失败: " + GLES20.glGetProgramInfoLog(program));
        return program;
    }
}
