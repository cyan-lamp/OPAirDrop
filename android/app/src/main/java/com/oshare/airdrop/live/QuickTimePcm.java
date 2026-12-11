package com.oshare.airdrop.live;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import com.oshare.airdrop.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * 提取 QuickTime MOV 中的未压缩线性 PCM 音轨（{@code lpcm}/{@code sowt}/{@code twos}/
 * {@code in24}/{@code in32}/{@code fl32}/{@code raw }），并编码为 MP4 兼容的 AAC-LC。
 *
 * <p>iPhone 实况照片的伴随 MOV 常使用 QuickTime v2 {@code lpcm} 音轨。Android
 * {@code MediaExtractor} 不识别该 sample description，会将其报成
 * {@code application/octet-stream}；即便识别为 {@code audio/raw}，{@code MediaMuxer}
 * 的 MP4 输出也只接受 AAC。本类补齐这条链路，确保重封装或前置翻转后的实况保留原声。
 */
public final class QuickTimePcm {
    private static final String TAG = "QuickTimePcm";
    private static final long TIMEOUT_US = 10_000L;
    private static final int AAC_BIT_RATE = 128_000;
    private static final int FLAG_FLOAT = 0x01;
    private static final int FLAG_BIG_ENDIAN = 0x02;
    private static final int FLAG_SIGNED = 0x04;

    private QuickTimePcm() {}

    /** 已归一化的 16-bit signed little-endian PCM 音轨。 */
    public static final class PcmTrack {
        public final int sampleRate;
        public final int channels;
        public final byte[] pcm16Le;
        public final long startOffsetUs;
        public final String fourcc;

        PcmTrack(int sampleRate, int channels, byte[] pcm16Le, long startOffsetUs, String fourcc) {
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.pcm16Le = pcm16Le;
            this.startOffsetUs = startOffsetUs;
            this.fourcc = fourcc;
        }
    }

    /** 一帧编码后的 AAC 数据。 */
    public static final class AacSample {
        public final byte[] data;
        public final long ptsUs;
        public final int flags;

        AacSample(byte[] data, long ptsUs, int flags) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.flags = flags;
        }
    }

    /** 完整编码后的 AAC 音轨，可直接交给 {@link MediaMuxer}。 */
    public static final class EncodedAudio {
        public final MediaFormat format;
        public final List<AacSample> samples;
        public final String sourceFourcc;
        public final int sampleRate;
        public final int channels;

        EncodedAudio(MediaFormat format, List<AacSample> samples,
                String sourceFourcc, int sampleRate, int channels) {
            this.format = format;
            this.samples = samples;
            this.sourceFourcc = sourceFourcc;
            this.sampleRate = sampleRate;
            this.channels = channels;
        }

        public void writeTo(MediaMuxer muxer, int trackIndex) {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (AacSample s : samples) {
                info.set(0, s.data.length, s.ptsUs, s.flags);
                muxer.writeSampleData(trackIndex, ByteBuffer.wrap(s.data), info);
            }
        }
    }

    /**
     * 尝试从 MOV 字节中提取 QuickTime PCM 并编码为 AAC；若无 PCM 音轨或编码失败则返回 null
     * （不阻断视频主链路）。
     */
    public static EncodedAudio tryEncode(byte[] mov) {
        PcmTrack pcm = extractPcm(mov);
        if (pcm == null || pcm.pcm16Le.length == 0) {
            return null;
        }
        try {
            EncodedAudio encoded = encodeToAac(pcm);
            Log.i(TAG, "transcoded QuickTime " + pcm.fourcc + " (" + pcm.sampleRate
                    + "Hz/" + pcm.channels + "ch, " + pcm.pcm16Le.length + "B PCM) -> "
                    + encoded.samples.size() + " AAC frames");
            return encoded;
        } catch (Throwable failure) {
            Log.w(TAG, "QuickTime " + pcm.fourcc + " -> AAC 编码失败，降级为静音：" + failure);
            return null;
        }
    }

    /**
     * 纯字节解析：从 MOV/MP4 中提取第一条未压缩 PCM {@code soun} 音轨并归一化为 16-bit LE。
     * 无 Android 依赖，可在 JVM 单元测试中直接调用。
     */
    public static PcmTrack extractPcm(byte[] mov) {
        if (mov == null || mov.length < 16) return null;
        int[] moov = findBox(mov, 0, mov.length, "moov");
        if (moov == null) return null;
        long movieTimescale = readMvhdTimescale(mov, moov[0], moov[1]);

        int pos = moov[0];
        while (pos + 8 <= moov[1]) {
            long[] hdr = readBoxHeader(mov, pos, moov[1]);
            if (hdr == null) break;
            int pStart = (int) hdr[0];
            int bEnd = (int) hdr[1];
            if (isType(mov, pos + 4, "trak")) {
                PcmTrack found = parseTrak(mov, pStart, bEnd, movieTimescale);
                if (found != null) {
                    return found;
                }
            }
            pos = bEnd;
        }
        return null;
    }

    private static PcmTrack parseTrak(byte[] buf, int start, int end, long movieTimescale) {
        int[] mdia = findBox(buf, start, end, "mdia");
        if (mdia == null) return null;
        int[] hdlr = findBox(buf, mdia[0], mdia[1], "hdlr");
        if (hdlr == null || hdlr[0] + 12 > hdlr[1] || !isType(buf, hdlr[0] + 8, "soun")) {
            return null;
        }
        int[] minf = findBox(buf, mdia[0], mdia[1], "minf");
        if (minf == null) return null;
        int[] stbl = findBox(buf, minf[0], minf[1], "stbl");
        if (stbl == null) return null;

        int[] stsd = findBox(buf, stbl[0], stbl[1], "stsd");
        if (stsd == null || stsd[0] + 16 > stsd[1]) return null;
        int eStart = stsd[0] + 8;
        long eSize = u32(buf, eStart);
        int eEnd = (int) Math.min(stsd[1], eStart + eSize);
        if (eSize < 36 || eEnd > stsd[1]) return null;

        String fourcc = fourcc(buf, eStart + 4);
        if (!isSupportedPcm(fourcc)) return null;

        int version = u16(buf, eStart + 16);
        int sampleRate;
        int channels;
        int bitsPerChannel;
        boolean isFloat;
        boolean isBigEndian;
        boolean isSigned;
        int bytesPerPacket;

        if (version == 2 && eEnd - eStart >= 72) {
            double sr = Double.longBitsToDouble(u64(buf, eStart + 40));
            sampleRate = (int) Math.round(sr);
            channels = (int) u32(buf, eStart + 48);
            bitsPerChannel = (int) u32(buf, eStart + 56);
            int flags = (int) u32(buf, eStart + 60);
            bytesPerPacket = (int) u32(buf, eStart + 64);
            isFloat = (flags & FLAG_FLOAT) != 0;
            isBigEndian = (flags & FLAG_BIG_ENDIAN) != 0;
            isSigned = (flags & FLAG_SIGNED) != 0;
        } else if (version == 0 || version == 1) {
            channels = u16(buf, eStart + 24);
            bitsPerChannel = u16(buf, eStart + 26);
            sampleRate = (int) (u32(buf, eStart + 32) >>> 16);
            if ("in24".equals(fourcc)) bitsPerChannel = 24;
            else if ("in32".equals(fourcc) || "fl32".equals(fourcc)) bitsPerChannel = 32;
            else if ("raw ".equals(fourcc)) bitsPerChannel = 8;
            isFloat = "fl32".equals(fourcc);
            isBigEndian = "twos".equals(fourcc);
            isSigned = !"raw ".equals(fourcc);
            bytesPerPacket = (bitsPerChannel / 8) * channels;
        } else {
            return null;
        }

        if (sampleRate < 8_000 || sampleRate > 192_000 || channels < 1 || channels > 8) {
            return null;
        }
        if (bitsPerChannel != 8 && bitsPerChannel != 16 && bitsPerChannel != 24 && bitsPerChannel != 32) {
            return null;
        }
        int frameBytes = (bitsPerChannel / 8) * channels;
        if (bytesPerPacket <= 0) {
            bytesPerPacket = frameBytes;
        }

        byte[] raw = readSampleData(buf, stbl[0], stbl[1], bytesPerPacket);
        if (raw == null || raw.length < frameBytes) {
            return null;
        }
        // 对齐到完整帧
        int alignedLen = (raw.length / frameBytes) * frameBytes;
        if (alignedLen != raw.length) {
            byte[] trimmed = new byte[alignedLen];
            System.arraycopy(raw, 0, trimmed, 0, alignedLen);
            raw = trimmed;
        }

        byte[] pcm16Le = toPcm16Le(raw, bitsPerChannel, isFloat, isBigEndian, isSigned);
        long startOffsetUs = readStartOffsetUs(buf, start, end, movieTimescale);
        return new PcmTrack(sampleRate, channels, pcm16Le, startOffsetUs, fourcc);
    }

    private static boolean isSupportedPcm(String fourcc) {
        return "lpcm".equals(fourcc)
                || "sowt".equals(fourcc)
                || "twos".equals(fourcc)
                || "in24".equals(fourcc)
                || "in32".equals(fourcc)
                || "fl32".equals(fourcc)
                || "raw ".equals(fourcc);
    }

    private static byte[] readSampleData(byte[] buf, int stblStart, int stblEnd, int fallbackSampleSize) {
        int[] stsz = findBox(buf, stblStart, stblEnd, "stsz");
        int[] stsc = findBox(buf, stblStart, stblEnd, "stsc");
        int[] stco = findBox(buf, stblStart, stblEnd, "stco");
        int[] co64 = stco == null ? findBox(buf, stblStart, stblEnd, "co64") : null;
        if (stsz == null || stsc == null || (stco == null && co64 == null)) return null;
        if (stsz[0] + 12 > stsz[1] || stsc[0] + 8 > stsc[1]) return null;

        int defaultSampleSize = (int) u32(buf, stsz[0] + 4);
        int sampleCount = (int) u32(buf, stsz[0] + 8);
        if (sampleCount <= 0) return null;

        int[] perSampleSizes = null;
        if (defaultSampleSize == 0) {
            if (stsz[0] + 12 + (long) sampleCount * 4 <= stsz[1]) {
                perSampleSizes = new int[sampleCount];
                for (int i = 0; i < sampleCount; i++) {
                    perSampleSizes[i] = (int) u32(buf, stsz[0] + 12 + i * 4);
                }
            } else {
                defaultSampleSize = fallbackSampleSize;
            }
        }

        long[] chunkOffsets;
        if (stco != null) {
            if (stco[0] + 8 > stco[1]) return null;
            int n = (int) u32(buf, stco[0] + 4);
            if (n <= 0 || stco[0] + 8 + (long) n * 4 > stco[1]) return null;
            chunkOffsets = new long[n];
            for (int i = 0; i < n; i++) {
                chunkOffsets[i] = u32(buf, stco[0] + 8 + i * 4);
            }
        } else {
            if (co64[0] + 8 > co64[1]) return null;
            int n = (int) u32(buf, co64[0] + 4);
            if (n <= 0 || co64[0] + 8 + (long) n * 8 > co64[1]) return null;
            chunkOffsets = new long[n];
            for (int i = 0; i < n; i++) {
                chunkOffsets[i] = u64(buf, co64[0] + 8 + i * 8);
            }
        }

        int stscCount = (int) u32(buf, stsc[0] + 4);
        if (stscCount <= 0 || stsc[0] + 8 + (long) stscCount * 12 > stsc[1]) return null;
        int[] firstChunk = new int[stscCount];
        int[] samplesPerChunk = new int[stscCount];
        for (int i = 0; i < stscCount; i++) {
            int off = stsc[0] + 8 + i * 12;
            firstChunk[i] = (int) u32(buf, off);
            samplesPerChunk[i] = (int) u32(buf, off + 4);
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(
                Math.min(buf.length, Math.max(1024, sampleCount * Math.max(1, defaultSampleSize))));
        int sampleIdx = 0;
        int stscIdx = 0;
        for (int chunkIdx = 0; chunkIdx < chunkOffsets.length && sampleIdx < sampleCount; chunkIdx++) {
            int chunkNum = chunkIdx + 1; // 1-based
            while (stscIdx + 1 < stscCount && firstChunk[stscIdx + 1] <= chunkNum) {
                stscIdx++;
            }
            int countInChunk = Math.min(samplesPerChunk[stscIdx], sampleCount - sampleIdx);
            if (countInChunk <= 0) continue;

            long chunkBytes = 0;
            if (perSampleSizes == null) {
                chunkBytes = (long) countInChunk * defaultSampleSize;
            } else {
                for (int j = 0; j < countInChunk; j++) {
                    chunkBytes += perSampleSizes[sampleIdx + j];
                }
            }
            long off = chunkOffsets[chunkIdx];
            if (off < 0 || off + chunkBytes > buf.length || chunkBytes > Integer.MAX_VALUE) {
                return null;
            }
            out.write(buf, (int) off, (int) chunkBytes);
            sampleIdx += countInChunk;
        }
        return out.toByteArray();
    }

    /** 将任意位深/字节序/浮点的 PCM 转换为 signed 16-bit little-endian。 */
    static byte[] toPcm16Le(byte[] raw, int bitsPerChannel,
            boolean isFloat, boolean isBigEndian, boolean isSigned) {
        if (bitsPerChannel == 16 && !isFloat && !isBigEndian && isSigned) {
            return raw;
        }
        int bytesPerSample = bitsPerChannel / 8;
        int count = raw.length / bytesPerSample;
        byte[] out = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            int in = i * bytesPerSample;
            int s16;
            if (bitsPerChannel == 8) {
                int v = raw[in] & 0xFF;
                s16 = isSigned ? ((byte) v) << 8 : (v - 128) << 8;
            } else if (bitsPerChannel == 16) {
                int v = isBigEndian
                        ? ((raw[in] & 0xFF) << 8) | (raw[in + 1] & 0xFF)
                        : (raw[in] & 0xFF) | ((raw[in + 1] & 0xFF) << 8);
                s16 = isSigned ? (short) v : (v - 32768);
            } else if (bitsPerChannel == 24) {
                int v = isBigEndian
                        ? ((raw[in] << 16) | ((raw[in + 1] & 0xFF) << 8) | (raw[in + 2] & 0xFF))
                        : ((raw[in + 2] << 16) | ((raw[in + 1] & 0xFF) << 8) | (raw[in] & 0xFF));
                s16 = v >> 8;
            } else { // 32-bit int or float
                int bits = isBigEndian
                        ? ((raw[in] & 0xFF) << 24) | ((raw[in + 1] & 0xFF) << 16)
                                | ((raw[in + 2] & 0xFF) << 8) | (raw[in + 3] & 0xFF)
                        : (raw[in] & 0xFF) | ((raw[in + 1] & 0xFF) << 8)
                                | ((raw[in + 2] & 0xFF) << 16) | ((raw[in + 3] & 0xFF) << 24);
                if (isFloat) {
                    float f = Float.intBitsToFloat(bits);
                    if (f > 1.0f) f = 1.0f;
                    else if (f < -1.0f) f = -1.0f;
                    s16 = Math.round(f * 32767.0f);
                } else {
                    s16 = bits >> 16;
                }
            }
            if (s16 > 32767) s16 = 32767;
            else if (s16 < -32768) s16 = -32768;
            out[i * 2] = (byte) (s16 & 0xFF);
            out[i * 2 + 1] = (byte) ((s16 >> 8) & 0xFF);
        }
        return out;
    }

    private static EncodedAudio encodeToAac(PcmTrack pcm) throws IOException {
        MediaFormat inFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, pcm.sampleRate, pcm.channels);
        inFormat.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        inFormat.setInteger(MediaFormat.KEY_BIT_RATE, AAC_BIT_RATE);
        inFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384);

        MediaCodec encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            encoder.configure(inFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            int frameBytes = pcm.channels * 2;
            int offset = 0;
            long framesFed = 0;
            boolean inputDone = false;
            boolean outputDone = false;
            MediaFormat outFormat = null;
            List<AacSample> samples = new ArrayList<>();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = System.nanoTime() + 15_000_000_000L;

            while (!outputDone) {
                if (System.nanoTime() > deadline) {
                    throw new IOException("AAC 编码超时");
                }
                if (!inputDone) {
                    int inIdx = encoder.dequeueInputBuffer(TIMEOUT_US);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                        if (inBuf == null) throw new IOException("AAC 输入缓冲为空");
                        inBuf.clear();
                        int remaining = pcm.pcm16Le.length - offset;
                        if (remaining <= 0) {
                            long ptsUs = pcm.startOffsetUs + (framesFed * 1_000_000L) / pcm.sampleRate;
                            encoder.queueInputBuffer(inIdx, 0, 0, ptsUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            int cap = (inBuf.capacity() / frameBytes) * frameBytes;
                            int chunk = Math.min(remaining, Math.max(frameBytes, cap));
                            chunk = (chunk / frameBytes) * frameBytes;
                            inBuf.put(pcm.pcm16Le, offset, chunk);
                            long ptsUs = pcm.startOffsetUs + (framesFed * 1_000_000L) / pcm.sampleRate;
                            encoder.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0);
                            offset += chunk;
                            framesFed += chunk / frameBytes;
                        }
                    }
                }

                for (;;) {
                    int outIdx = encoder.dequeueOutputBuffer(info, inputDone ? TIMEOUT_US : 0);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        outFormat = encoder.getOutputFormat();
                    } else if (outIdx >= 0) {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                            if (outBuf != null) {
                                byte[] frame = new byte[info.size];
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                outBuf.get(frame);
                                int flags = info.flags & ~MediaCodec.BUFFER_FLAG_END_OF_STREAM;
                                samples.add(new AacSample(frame, info.presentationTimeUs, flags));
                            }
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                        encoder.releaseOutputBuffer(outIdx, false);
                    }
                }
            }
            if (outFormat == null || samples.isEmpty()) {
                throw new IOException("AAC 编码器未产出有效帧");
            }
            return new EncodedAudio(outFormat, samples, pcm.fourcc, pcm.sampleRate, pcm.channels);
        } finally {
            try {
                encoder.stop();
            } catch (RuntimeException ignored) {
            }
            encoder.release();
        }
    }

    private static long readMvhdTimescale(byte[] buf, int moovStart, int moovEnd) {
        int[] mvhd = findBox(buf, moovStart, moovEnd, "mvhd");
        if (mvhd == null || mvhd[0] + 16 > mvhd[1]) return 0;
        int ver = buf[mvhd[0]] & 0xFF;
        if (ver == 0 && mvhd[0] + 16 <= mvhd[1]) return u32(buf, mvhd[0] + 12);
        if (ver == 1 && mvhd[0] + 24 <= mvhd[1]) return u32(buf, mvhd[0] + 20);
        return 0;
    }

    private static long readStartOffsetUs(byte[] buf, int trakStart, int trakEnd, long movieTimescale) {
        if (movieTimescale <= 0) return 0;
        int[] edts = findBox(buf, trakStart, trakEnd, "edts");
        if (edts == null) return 0;
        int[] elst = findBox(buf, edts[0], edts[1], "elst");
        if (elst == null || elst[0] + 8 > elst[1]) return 0;
        int ver = buf[elst[0]] & 0xFF;
        int count = (int) u32(buf, elst[0] + 4);
        if (count <= 0) return 0;
        if (ver == 0 && elst[0] + 20 <= elst[1]) {
            long segDur = u32(buf, elst[0] + 8);
            int mediaTime = (int) u32(buf, elst[0] + 12);
            if (mediaTime == -1 && segDur > 0) {
                return (segDur * 1_000_000L) / movieTimescale;
            }
        } else if (ver == 1 && elst[0] + 28 <= elst[1]) {
            long segDur = u64(buf, elst[0] + 8);
            long mediaTime = u64(buf, elst[0] + 16);
            if (mediaTime == -1L && segDur > 0) {
                return (segDur * 1_000_000L) / movieTimescale;
            }
        }
        return 0;
    }

    private static int[] findBox(byte[] buf, int start, int end, String type) {
        int pos = start;
        while (pos + 8 <= end) {
            long[] hdr = readBoxHeader(buf, pos, end);
            if (hdr == null) break;
            if (isType(buf, pos + 4, type)) {
                return new int[] {(int) hdr[0], (int) hdr[1]};
            }
            pos = (int) hdr[1];
        }
        return null;
    }

    private static long[] readBoxHeader(byte[] buf, int pos, int end) {
        if (pos + 8 > end) return null;
        long size = u32(buf, pos);
        int hdr = 8;
        if (size == 1 && pos + 16 <= end) {
            size = u64(buf, pos + 8);
            hdr = 16;
        } else if (size == 0) {
            size = end - pos;
        }
        if (size < hdr || pos + size > end) return null;
        return new long[] {pos + hdr, pos + size};
    }

    private static boolean isType(byte[] buf, int at, String type) {
        return at + 4 <= buf.length
                && buf[at] == (byte) type.charAt(0)
                && buf[at + 1] == (byte) type.charAt(1)
                && buf[at + 2] == (byte) type.charAt(2)
                && buf[at + 3] == (byte) type.charAt(3);
    }

    private static String fourcc(byte[] buf, int at) {
        return "" + (char) (buf[at] & 0xFF)
                + (char) (buf[at + 1] & 0xFF)
                + (char) (buf[at + 2] & 0xFF)
                + (char) (buf[at + 3] & 0xFF);
    }

    private static int u16(byte[] buf, int at) {
        return ((buf[at] & 0xFF) << 8) | (buf[at + 1] & 0xFF);
    }

    private static long u32(byte[] buf, int at) {
        return (((long) (buf[at] & 0xFF)) << 24)
                | (((long) (buf[at + 1] & 0xFF)) << 16)
                | (((long) (buf[at + 2] & 0xFF)) << 8)
                | ((long) (buf[at + 3] & 0xFF));
    }

    private static long u64(byte[] buf, int at) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (buf[at + i] & 0xFFL);
        }
        return v;
    }
}
