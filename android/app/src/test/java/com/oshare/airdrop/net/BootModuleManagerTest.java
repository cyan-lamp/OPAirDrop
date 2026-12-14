package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM 单元测试：验证开机自动加载的 SM8750/6.6-android15 与 SM8850/6.12-android16 + WCN7851 严格校验规则。 */
public class BootModuleManagerTest {

    @Test
    public void platformCheckAcceptsSm8750AndSm8850Only() {
        assertTrue(BootModuleManager.isSupportedPlatform("sun", "", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("", "sun", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("qcom", "", "SM8750"));
        assertTrue(BootModuleManager.isSupportedPlatform("", "", "sm8750-ab"));
        assertTrue(BootModuleManager.isSupportedPlatform("canoe", "", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("", "canoe", ""));
        assertTrue(BootModuleManager.isSupportedPlatform("qcom", "", "SM8850"));
        assertTrue(BootModuleManager.isSupportedPlatform("", "", "sm8850-ab"));
        assertFalse(BootModuleManager.isSupportedPlatform("pineapple", "pineapple", "SM8650"));
        assertFalse(BootModuleManager.isSupportedPlatform("", "", ""));
    }

    @Test
    public void kernelCheckRequiresSupportedGkiAndPlatformPairing() {
        assertTrue(BootModuleManager.isSupportedKernel("6.6.118-android15-8-gb1422e39c313-abogki552867473-4k"));
        assertTrue(BootModuleManager.isSupportedKernel("6.6.30-android15-8"));
        assertTrue(BootModuleManager.isSupportedKernel("6.12.69-android16-6-o-ge45e65e309c0-4k"));
        assertFalse(BootModuleManager.isSupportedKernel("6.1.75-android14-11"));
        assertFalse(BootModuleManager.isSupportedKernel("6.6.118-android16-1"));
        assertFalse(BootModuleManager.isSupportedKernel("6.12.69-android15-6"));
        assertFalse(BootModuleManager.isSupportedKernel(""));

        // Strict platform <-> kernel pairing
        assertTrue(BootModuleManager.isSupportedKernelForPlatform("sun", "", "SM8750", "6.6.118-android15-8-4k"));
        assertFalse(BootModuleManager.isSupportedKernelForPlatform("sun", "", "SM8750", "6.12.69-android16-6-4k"));
        assertTrue(BootModuleManager.isSupportedKernelForPlatform("canoe", "", "SM8850", "6.12.69-android16-6-o-ge45e65e309c0-4k"));
        assertFalse(BootModuleManager.isSupportedKernelForPlatform("canoe", "", "SM8850", "6.6.118-android15-8-4k"));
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
