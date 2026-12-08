package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;

import org.junit.Test;

/**
 * {@link Su} 的执行语义：超时必须真生效、stderr 合流开关、起不来的命令。
 *
 * <p>不依赖 {@code su}：用当前 JVM 的 {@code java} 可执行文件当被测进程，Windows / Linux 通用。
 */
public class SuTest {

    private static String java() {
        String exe = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return System.getProperty("java.home") + File.separator + "bin" + File.separator + exe;
    }

    /** 被测子进程的入口：睡到被杀。 */
    public static final class Sleeper {
        public static void main(String[] args) throws InterruptedException {
            System.out.println("sleeping");
            System.out.flush();
            Thread.sleep(60_000);
        }
    }

    @Test
    public void timeoutKillsAHungProcessInsteadOfBlockingOnItsOutput() {
        long start = System.nanoTime();
        Su.Result r = Su.exec(1_500, true, java(), "-cp", System.getProperty("java.class.path"),
                Sleeper.class.getName());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(r.started);
        assertTrue(r.timedOut);
        assertFalse(r.ok());
        assertEquals(-1, r.exit);
        assertTrue("took " + ms + " ms", ms < 15_000);
    }

    @Test
    public void stderrIsMergedOnlyWhenAsked() {
        // `java -version` 写 stderr、退出 0。
        Su.Result merged = Su.exec(30_000, true, java(), "-version");
        assertTrue(merged.ok());
        assertTrue(merged.output, merged.output.toLowerCase().contains("version"));

        Su.Result stdoutOnly = Su.exec(30_000, false, java(), "-version");
        assertTrue(stdoutOnly.ok());
        assertEquals("", stdoutOnly.output.trim());
        assertEquals("", stdoutOnly.firstLine());
    }

    @Test
    public void missingBinaryIsReportedNotThrown() {
        Su.Result r = Su.exec(1_000, true, "opairdrop-no-such-binary-" + System.nanoTime());
        assertFalse(r.started);
        assertFalse(r.ok());
        assertEquals(-1, r.exit);
    }
}
