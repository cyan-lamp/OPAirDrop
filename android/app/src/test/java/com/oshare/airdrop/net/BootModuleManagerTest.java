package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM 单元测试：验证开机自动加载的 SM8750/sun + 6.6.x-android15 + WCN7851 严格校验规则。 */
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
}
