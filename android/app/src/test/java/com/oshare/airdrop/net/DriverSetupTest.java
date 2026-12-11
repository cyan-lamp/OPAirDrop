package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;

public class DriverSetupTest {

    @Test
    public void parseManifestHandlesValidCommentsAndRejectsTraversal() {
        String raw = "# generated manifest\n"
                + "\n"
                + "aaaa1111  wonder.ko\n"
                + "bbbb2222 qca_cld3_peach_v2.ko\n"
                + "cccc3333 ../evil.sh\n"
                + "dddd4444 sub/dir.ko\n"
                + "malformed_line_without_space\n"
                + "eeee5555  awdld\n";
        Map<String, String> parsed = DriverSetup.parseManifest(raw);
        assertEquals(3, parsed.size());
        assertEquals("aaaa1111", parsed.get("wonder.ko"));
        assertEquals("bbbb2222", parsed.get("qca_cld3_peach_v2.ko"));
        assertEquals("eeee5555", parsed.get("awdld"));
    }

    @Test
    public void detectRootFailureDistinguishesMarkerFromDenied() {
        assertEquals("", DriverSetup.detectRootFailure(0, Collections.emptyList()));
        assertEquals("", DriverSetup.detectRootFailure(
                21, Arrays.asList("STACK_SCRIPT_BEGIN", "PREFLIGHT_FAIL vermagic")));
        assertTrue(DriverSetup.detectRootFailure(1, Collections.emptyList())
                .contains("Root 授权未通过或已失效"));
        String denied = DriverSetup.detectRootFailure(
                13, Collections.singletonList("Permission denied"));
        assertTrue(denied.contains("Permission denied"));
    }

    @Test
    public void commandBuildsPrivateDirExecutionWithLegacyMigration() {
        String cmd = DriverSetup.command("/data/user/0/com.oshare.airdrop/files/kernel", "boot 'Air'");
        assertTrue(cmd.contains("D='/data/user/0/com.oshare.airdrop/files/kernel'"));
        assertTrue(cmd.contains("L='/data/local/tmp/opairdrop'"));
        assertTrue(cmd.contains("BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" boot 'Air'"));
        assertFalse(cmd.contains("sha256sum -c"));
    }

    @Test
    public void quoteStripsControlCharsAndEscapesSingleQuotes() {
        assertEquals("''", DriverSetup.quote(null));
        assertEquals("'OnePlus'\\''s 13'", DriverSetup.quote("OnePlus's\n 13\r"));
    }
}
