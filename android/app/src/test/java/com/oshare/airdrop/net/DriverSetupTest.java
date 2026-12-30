package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.oshare.airdrop.L10n;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

public class DriverSetupTest {

    private static final class LateProcess extends Process {
        final CountDownLatch exited = new CountDownLatch(1);
        boolean killed;
        boolean waited;
        boolean stdinClosed;
        boolean stdoutClosed;
        boolean stderrClosed;
        final ByteArrayOutputStream stdin = new ByteArrayOutputStream() {
            @Override public void close() { stdinClosed = true; }
        };
        final ByteArrayInputStream stdout = new ByteArrayInputStream(new byte[0]) {
            @Override public void close() { stdoutClosed = true; }
        };
        final ByteArrayInputStream stderr = new ByteArrayInputStream(new byte[0]) {
            @Override public void close() { stderrClosed = true; }
        };

        @Override public ByteArrayOutputStream getOutputStream() { return stdin; }
        @Override public ByteArrayInputStream getInputStream() { return stdout; }
        @Override public ByteArrayInputStream getErrorStream() { return stderr; }
        @Override public int waitFor() throws InterruptedException {
            exited.await();
            waited = true;
            return 0;
        }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { throw new AssertionError(); }
        @Override public Process destroyForcibly() {
            killed = true;
            exited.countDown();
            return this;
        }
    }

    @Test
    public void runtimeTimeoutReapsAndClosesPipesWithoutKillingDriverSwaps() throws Exception {
        for (boolean canKill : new boolean[]{true, false}) {
            LateProcess child = new LateProcess();
            Thread waiter = DriverSetup.reap(child, false, canKill);
            if (!canKill) {
                child.exited.countDown();
            }
            waiter.join(2000);
            assertFalse(waiter.isAlive());
            assertEquals(canKill, child.killed);
            assertTrue(child.waited);
            assertTrue(child.stdinClosed && child.stdoutClosed && child.stderrClosed);
        }
    }

    @Before
    public void pinLocale() {
        L10n.setOverride(L10n.Lang.ZH_CN);
    }

    @After
    public void clearLocale() {
        L10n.clearOverride();
    }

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
    public void detectStackBusyOnlyForLockRefusal() {
        assertEquals("", DriverSetup.detectStackBusy(0, Collections.emptyList()));
        // 23 但没有 STACK_BUSY 行：不是锁拒绝，不冒充。
        assertEquals("", DriverSetup.detectStackBusy(
                DriverSetup.STACK_BUSY_RC, Collections.singletonList("STACK_SCRIPT_BEGIN")));
        String busy = DriverSetup.detectStackBusy(DriverSetup.STACK_BUSY_RC, Arrays.asList(
                "STACK_SCRIPT_BEGIN",
                "STACK_BUSY boot refused after 30s: another stack operation is running (holder=4242 wake)"));
        assertTrue(busy.contains("正在进行"));
    }

    @Test
    public void workingStateNeedsWakeOnlyForMatchingSleep() throws Exception {
        java.nio.file.Path request = java.nio.file.Files.createTempFile("power-req", ".txt");
        try {
            java.nio.file.Files.writeString(request, "sleep 12\n");
            assertTrue(DriverSetup.daemonSleeping("working 12", request.toFile()));
            assertFalse(DriverSetup.daemonSleeping("working 11", request.toFile()));
            java.nio.file.Files.writeString(request, "wake 13\n");
            assertFalse(DriverSetup.daemonSleeping("working 13", request.toFile()));
            assertTrue(DriverSetup.daemonSleeping("sleeping 12", request.toFile()));
        } finally {
            java.nio.file.Files.deleteIfExists(request);
        }
    }

    @Test
    public void parsePowerSeqReadsSecondFieldOfEveryPowerLine() {
        assertEquals(12L, DriverSetup.parsePowerSeq("wake 12"));
        assertEquals(12L, DriverSetup.parsePowerSeq("awake 12\n"));
        assertEquals(1765500000123L,
                DriverSetup.parsePowerSeq("failed 1765500000123 wake-iface rc=23"));
        assertEquals(0L, DriverSetup.parsePowerSeq("awake 0"));
        assertEquals(0L, DriverSetup.parsePowerSeq(""));
        assertEquals(0L, DriverSetup.parsePowerSeq(null));
        assertEquals(0L, DriverSetup.parsePowerSeq("working"));
        assertEquals(0L, DriverSetup.parsePowerSeq("wake soon"));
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
