package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM 单元测试：验证开机自动加载的 SM8750/sun + 6.6.x-android15 + WCN7850/7851 严格校验规则。 */
public class BootModuleManagerTest {

    @Test
    public void platformCheckAcceptsSunAndSm8750Only() {
        assertTrue(BootModuleManager.isSupportedPlatform("sun", "", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("", "sun", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("qcom", "", "SM8750"));
        assertTrue(BootModuleManager.isSupportedPlatform("", "", "sm8750-ab"));
        assertFalse(BootModuleManager.isSupportedPlatform("pineapple", "pineapple", "SM8650"));
        assertFalse(BootModuleManager.isSupportedPlatform("", "", ""));
    }

    @Test
    public void kernelCheckRequires66Android15() {
        assertTrue(BootModuleManager.isSupportedKernel("6.6.118-android15-8-gb1422e39c313-abogki552867473-4k"));
        assertTrue(BootModuleManager.isSupportedKernel("6.6.30-android15-8"));
        assertFalse(BootModuleManager.isSupportedKernel("6.1.75-android14-11"));
        assertFalse(BootModuleManager.isSupportedKernel("6.12.1-android16-0"));
        assertFalse(BootModuleManager.isSupportedKernel("6.6.118-android16-1"));
        assertFalse(BootModuleManager.isSupportedKernel(""));
    }

    @Test
    public void wifiChipCheckAcceptsPciOrPeachNodeWithStockKo() {
        assertTrue(BootModuleManager.isSupportedWifiChip(true, false, false));
        assertTrue(BootModuleManager.isSupportedWifiChip(false, true, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, true, false));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, true));
        assertFalse(BootModuleManager.isSupportedWifiChip(false, false, false));
    }

    @Test
    public void serviceScriptSleepsAfterBootToReleaseWakelocks() {
        String script = BootModuleManager.buildServiceScript("com.oshare.airdrop");
        int bootIdx = script.indexOf("awdl-stack.sh\" boot");
        int sleepIdx = script.indexOf("awdl-stack.sh\" sleep");
        assertTrue("service.sh must invoke awdl-stack.sh boot", bootIdx > 0);
        assertTrue("service.sh must invoke awdl-stack.sh sleep after boot", sleepIdx > bootIdx);
        assertTrue("service.sh must log sleep rc marker for sync detection", script.contains("sleep rc="));
    }

    @Test
    public void needsSyncCommandComparesBundledManifestSha256() {
        String sha = "deadbeef0123456789abcdef";
        String cmd = BootModuleManager.buildNeedsSyncCommand(10022, sha);
        assertTrue(cmd.contains("sha256sum \"$MOD/payload/SHA256SUMS\""));
        assertTrue(cmd.contains("'" + sha + "'"));
        assertTrue(cmd.contains("wonder.ko"));
        assertTrue(cmd.contains("qca_cld3_kiwi_v2.ko"));
    }
}
