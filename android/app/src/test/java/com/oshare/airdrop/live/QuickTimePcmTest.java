package com.oshare.airdrop.live;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import org.junit.Test;

public class QuickTimePcmTest {

    @Test
    public void extractsQuickTimeV2LpcmFromMultiChunkMov() throws Exception {
        byte[] chunk1 = new byte[] {0x01, 0x00, 0x02, 0x00, (byte) 0xFF, 0x7F};
        byte[] chunk2 = new byte[] {0x00, (byte) 0x80, 0x34, 0x12};
        byte[] mov = buildSyntheticLpcmMov(48_000, 1, 16, 0x0C, chunk1, chunk2);

        QuickTimePcm.PcmTrack pcm = QuickTimePcm.extractPcm(mov);
        assertNotNull(pcm);
        assertEquals("lpcm", pcm.fourcc);
        assertEquals(48_000, pcm.sampleRate);
        assertEquals(1, pcm.channels);
        assertEquals(0L, pcm.startOffsetUs);
        byte[] expected = new byte[chunk1.length + chunk2.length];
        System.arraycopy(chunk1, 0, expected, 0, chunk1.length);
        System.arraycopy(chunk2, 0, expected, chunk1.length, chunk2.length);
        assertArrayEquals(expected, pcm.pcm16Le);
    }

    @Test
    public void convertsBigEndianAndFloatPcmToSigned16Le() {
        // 16-bit big-endian (twos): 0x1234, 0xFFFE (-2)
        byte[] be = new byte[] {0x12, 0x34, (byte) 0xFF, (byte) 0xFE};
        byte[] le = QuickTimePcm.toPcm16Le(be, 16, false, true, true);
        assertArrayEquals(new byte[] {0x34, 0x12, (byte) 0xFE, (byte) 0xFF}, le);

        // 32-bit float little-endian: +1.0f, -1.0f
        ByteBuffer fl = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        fl.putFloat(1.0f).putFloat(-1.0f);
        byte[] fromFloat = QuickTimePcm.toPcm16Le(fl.array(), 32, true, false, false);
        assertArrayEquals(new byte[] {(byte) 0xFF, 0x7F, 0x01, (byte) 0x80}, fromFloat);
    }

    @Test
    public void returnsNullWhenNoPcmTrackPresent() {
        assertNull(QuickTimePcm.extractPcm(null));
        assertNull(QuickTimePcm.extractPcm(new byte[32]));
    }

    @Test
    public void parsesRealAppleLivePhotoSampleIfAvailable() throws Exception {
        File sample = new File("D:\\Downloads\\project\\.work\\tmp\\live\\apple.mov");
        if (!sample.isFile()) {
            return;
        }
        byte[] mov = Files.readAllBytes(sample.toPath());
        QuickTimePcm.PcmTrack pcm = QuickTimePcm.extractPcm(mov);
        assertNotNull(pcm);
        assertEquals("lpcm", pcm.fourcc);
        assertEquals(48_000, pcm.sampleRate);
        assertEquals(1, pcm.channels);
        assertEquals(106_306 * 2, pcm.pcm16Le.length);
    }

    private static byte[] buildSyntheticLpcmMov(
            int sampleRate, int channels, int bitsPerChannel, int flags,
            byte[] chunk1, byte[] chunk2) throws Exception {
        // Layout: [ftyp 20B][mdat hdr 8B + chunk1 + 16B pad + chunk2][moov]
        byte[] ftyp = box("ftyp", new byte[] {'q', 't', ' ', ' ', 0, 0, 0, 0, 'q', 't', ' ', ' '});
        int chunk1Off = ftyp.length + 8;
        int chunk2Off = chunk1Off + chunk1.length + 16;
        ByteArrayOutputStream mdatBody = new ByteArrayOutputStream();
        mdatBody.write(chunk1);
        mdatBody.write(new byte[16]);
        mdatBody.write(chunk2);
        byte[] mdat = box("mdat", mdatBody.toByteArray());

        // stsd v2 lpcm entry (72 bytes)
        ByteBuffer entry = ByteBuffer.allocate(72).order(ByteOrder.BIG_ENDIAN);
        entry.putInt(72);
        entry.put(new byte[] {'l', 'p', 'c', 'm'});
        entry.put(new byte[6]);
        entry.putShort((short) 1); // dataRefIdx
        entry.putShort((short) 2); // version 2
        entry.putShort((short) 0); // rev
        entry.putInt(0);           // vendor
        entry.putShort((short) 3);
        entry.putShort((short) 16);
        entry.putShort((short) -2);
        entry.putShort((short) 0);
        entry.putInt(0x00010000);
        entry.putInt(72);
        entry.putDouble(sampleRate);
        entry.putInt(channels);
        entry.putInt(0x7F000000);
        entry.putInt(bitsPerChannel);
        entry.putInt(flags);
        int frameBytes = (bitsPerChannel / 8) * channels;
        entry.putInt(frameBytes);
        entry.putInt(1);

        ByteBuffer stsdBody = ByteBuffer.allocate(8 + 72).order(ByteOrder.BIG_ENDIAN);
        stsdBody.putInt(0).putInt(1).put(entry.array());
        byte[] stsd = box("stsd", stsdBody.array());

        int n1 = chunk1.length / frameBytes;
        int n2 = chunk2.length / frameBytes;
        ByteBuffer stszBody = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
        stszBody.putInt(0).putInt(frameBytes).putInt(n1 + n2);
        byte[] stsz = box("stsz", stszBody.array());

        ByteBuffer stscBody = ByteBuffer.allocate(8 + 24).order(ByteOrder.BIG_ENDIAN);
        stscBody.putInt(0).putInt(2)
                .putInt(1).putInt(n1).putInt(1)
                .putInt(2).putInt(n2).putInt(1);
        byte[] stsc = box("stsc", stscBody.array());

        ByteBuffer stcoBody = ByteBuffer.allocate(8 + 8).order(ByteOrder.BIG_ENDIAN);
        stcoBody.putInt(0).putInt(2).putInt(chunk1Off).putInt(chunk2Off);
        byte[] stco = box("stco", stcoBody.array());

        byte[] stbl = box("stbl", concat(stsd, stsz, stsc, stco));
        byte[] minf = box("minf", stbl);
        byte[] hdlr = box("hdlr", new byte[] {
                0, 0, 0, 0, 0, 0, 0, 0, 's', 'o', 'u', 'n', 0, 0, 0, 0
        });
        byte[] mdia = box("mdia", concat(hdlr, minf));
        byte[] trak = box("trak", mdia);
        byte[] moov = box("moov", trak);
        return concat(ftyp, mdat, moov);
    }

    private static byte[] box(String type, byte[] payload) {
        ByteBuffer bb = ByteBuffer.allocate(8 + payload.length).order(ByteOrder.BIG_ENDIAN);
        bb.putInt(8 + payload.length);
        for (int i = 0; i < 4; i++) bb.put((byte) type.charAt(i));
        bb.put(payload);
        return bb.array();
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len];
        int pos = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, pos, p.length);
            pos += p.length;
        }
        return out;
    }
}
