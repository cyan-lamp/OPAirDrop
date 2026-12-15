package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM 单元测试：验证开机自动加载按驱动包（平台 + 内核）与 WCN7851 的严格校验规则。 */
public class BootModuleManagerTest {

    @Test
    public void bootGuardAcceptsExactlyThePackedPlatforms() throws Exception {
        String guard = BootModuleManager.packGuard(KernelPayloadTest.packs());
        assertTrue(guard.contains("PACK_OK=0"));
        assertTrue(guard.contains("[ \"$PLAT\" = canoe ]"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.12.*-android16*) PACK_OK=1; PACK_HIT=canoe ;; esac"));
        assertTrue(guard.contains("case \"$UNAME\" in 6.6.*-android15*) PACK_OK=1; PACK_HIT=sun ;; esac"));
        assertEquals("canoe", runGuard(guard, "canoe", "SM8850", "6.12.38-android16-5-g844001fb8721-ab14552068-4k"));
        assertEquals("sun", runGuard(guard, "sun", "SM8750", "6.6.118-android15-8-gb1422e39c313-abogki552867473-4k"));
        assertEquals("sun", runGuard(guard, "qcom", "SM8750", "6.6.30-android15-8"));
        assertEquals("", runGuard(guard, "sun", "SM8750", "6.12.1-android16-0"));
        assertEquals("", runGuard(guard, "pineapple", "SM8650", "6.1.75-android14-11"));
    }

    /** Runs the generated guard in a POSIX shell, the way service.sh does, and returns PACK_HIT. */
    private static String runGuard(String guard, String plat, String soc, String uname) throws Exception {
        String script = "PLAT='" + plat + "'\nSOC='" + soc + "'\nUNAME='" + uname + "'\n" + guard
                + "[ \"$PACK_OK\" = 1 ] && printf %s \"$PACK_HIT\"\n";
        Process p = new ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        p.waitFor();
        return out.trim();
    }

    @Test
    public void wifiChipCheckAcceptsPciOrPeachNodeWithStockKo() {
        assertTrue(BootModuleManager.isSupportedWifiChip(true, false, false));
        assertTrue(BootModuleManager.isSupportedWifiChip(false, true, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, true, false));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, false));
    }
}
