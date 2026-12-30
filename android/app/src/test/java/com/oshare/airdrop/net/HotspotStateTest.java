package com.oshare.airdrop.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * 个人热点状态纯逻辑单元测试。
 *
 * <p>核心不变量：
 * <ul>
 *   <li>情况 1：仅 {@code WIFI_AP_STATE_ENABLED (13)} 视为热点已开启。</li>
 *   <li>情况 2：AirDrop 运行中点击热点被内核拒绝时，状态只经过 {@code 12 (ENABLING) → 14 (FAILED) / 11 (DISABLED)}，
 *       绝不触发冲突让位。</li>
 * </ul>
 */
public class HotspotStateTest {

    @Test
    public void confirmedConflictOnlyWaitsForActualArbitration() {
        assertFalse(HotspotState.deferConflict(false, true, () -> false));
        assertTrue(HotspotState.deferConflict(false, true, () -> true));
        java.util.function.BooleanSupplier unexpected = () -> { throw new AssertionError(); };
        assertTrue(HotspotState.deferConflict(true, true, unexpected));
        assertFalse(HotspotState.deferConflict(false, false, unexpected));
    }

    @Test
    public void only_enabled_state_13_is_active() {
        assertFalse(HotspotState.isEnabledApState(HotspotState.WIFI_AP_STATE_DISABLING));
        assertFalse(HotspotState.isEnabledApState(HotspotState.WIFI_AP_STATE_DISABLED));
        assertFalse(HotspotState.isEnabledApState(HotspotState.WIFI_AP_STATE_ENABLING));
        assertTrue(HotspotState.isEnabledApState(HotspotState.WIFI_AP_STATE_ENABLED));
        assertFalse(HotspotState.isEnabledApState(HotspotState.WIFI_AP_STATE_FAILED));
        assertFalse(HotspotState.isEnabledApState(-1));
    }

    @Test
    public void dedicated_softap_interfaces_exclude_sta_and_awdl() {
        assertTrue(HotspotState.isDedicatedSoftApInterface("wlan2"));
        assertTrue(HotspotState.isDedicatedSoftApInterface("wlan1"));
        assertTrue(HotspotState.isDedicatedSoftApInterface("softap0"));
        assertTrue(HotspotState.isDedicatedSoftApInterface("swlan0"));
        assertTrue(HotspotState.isDedicatedSoftApInterface("ap_br_wlan2"));
        assertTrue(HotspotState.isDedicatedSoftApInterface("ap0"));

        assertFalse(HotspotState.isDedicatedSoftApInterface("wlan0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("wonder0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("awdltun0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("opairsharerx0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("p2p0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("rndis0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("usb0"));
        assertFalse(HotspotState.isDedicatedSoftApInterface("bt-pan"));
        assertFalse(HotspotState.isDedicatedSoftApInterface(""));
        assertFalse(HotspotState.isDedicatedSoftApInterface(null));
    }

    @Test
    public void active_wifi_tether_ignores_usb_and_bluetooth_tethering() {
        assertFalse(HotspotState.hasActiveWifiTether(null));
        assertFalse(HotspotState.hasActiveWifiTether(Collections.emptyList()));
        assertFalse(HotspotState.hasActiveWifiTether(Arrays.asList("rndis0", "bt-pan", "usb0")));
        assertTrue(HotspotState.hasActiveWifiTether(Collections.singletonList("wlan2")));
        assertTrue(HotspotState.hasActiveWifiTether(Collections.singletonList("ap_br_wlan2")));
        assertTrue(HotspotState.hasActiveWifiTether(Arrays.asList("rndis0", "wlan0")));
    }

    @Test
    public void airdrop_active_only_reflects_real_business_activity() {
        assertFalse(HotspotState.isAirdropActive(false, false, false, false, false));
        assertTrue(HotspotState.isAirdropActive(true, false, false, false, false));
        assertTrue(HotspotState.isAirdropActive(false, true, false, false, false));
        assertTrue(HotspotState.isAirdropActive(false, false, true, false, false));
        assertTrue(HotspotState.isAirdropActive(false, false, false, true, false));
        assertTrue(HotspotState.isAirdropActive(false, false, false, false, true));
    }
}
