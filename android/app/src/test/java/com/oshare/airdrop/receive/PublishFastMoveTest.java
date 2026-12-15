package com.oshare.airdrop.receive;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class PublishFastMoveTest {

    @Test
    public void mapsPrimaryEmulatedPathToLowerMediaPath() {
        assertEquals(
                "/data/media/0/Download/AirDrop/一加_13_17.0.1.202_全量包 (4).zip",
                Publish.toLowerMediaPath("/storage/emulated/0/Download/AirDrop/一加_13_17.0.1.202_全量包 (4).zip"));
        assertEquals(
                "/data/media/0/Android/data/com.oshare.airdrop/files/Download/_staging/abc-1/test.zip",
                Publish.toLowerMediaPath("/storage/emulated/0/Android/data/com.oshare.airdrop/files/Download/_staging/abc-1/test.zip"));
    }

    @Test
    public void rejectsNonPrimaryOrUnsafePaths() {
        assertNull(Publish.toLowerMediaPath(null));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/10/Download/a.zip"));
        assertNull(Publish.toLowerMediaPath("/data/user/0/com.oshare.airdrop/files/a.zip"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/Download/../secret"));
        assertNull(Publish.toLowerMediaPath("/storage/emulated/0/Download/a\nb.zip"));
    }

    @Test
    public void shellQuoteEscapesSingleQuotesSafely() {
        assertEquals("'/data/media/0/Download/a b (1).zip'",
                Publish.shellQuote("/data/media/0/Download/a b (1).zip"));
        assertEquals("'/data/media/0/Download/it'\\''s $HOME.zip'",
                Publish.shellQuote("/data/media/0/Download/it's $HOME.zip"));
    }
}
