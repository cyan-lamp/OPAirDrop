package com.oshare.airdrop.receive;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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

    @Test
    public void batchFastMoveScriptBatchesChownChmodChconOncePerGroup() {
        String script = Publish.buildBatchFastMoveScript(
                Arrays.asList("/data/media/0/src/a.mp4", "/data/media/0/src/b.mp4", "/data/media/0/src/c.mp4"),
                Arrays.asList("/data/media/0/DCIM/AirDrop/.pending-1-a.mp4",
                        "/data/media/0/DCIM/AirDrop/.pending-2-b.mp4",
                        "/data/media/0/DCIM/AirDrop/.pending-3-c.mp4"),
                Arrays.asList(0, 1, 2));
        assertTrue(script.contains("stat -c '%u:%g %a %C'"));
        assertEquals(1, countOccurrences(script, "chown \"$ug\" \"$@\""));
        assertEquals(1, countOccurrences(script, "chmod \"$mode\" \"$@\""));
        assertEquals(1, countOccurrences(script, "chcon \"$ctx\" \"$@\""));
        assertEquals(3, countOccurrences(script, "mv -f "));
        assertFalse(script.contains("stat -c %s"));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }
}
