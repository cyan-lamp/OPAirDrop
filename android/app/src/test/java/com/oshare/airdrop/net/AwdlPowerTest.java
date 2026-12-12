package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AwdlPowerTest {

    @Test
    public void activeTransferAlwaysStaysAwakeEvenWithHotspotOrScreenOff() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(true, true, false, false, false, true, 1000, 0));
    }

    @Test
    public void hotspotForcesSleepWhenIdle() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, true, true, true, true, false, 1000, 5000));
    }

    @Test
    public void sendSheetKeepsAwakeWhenNoHotspot() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, true, true, false, true, 1000, 0));
    }

    @Test
    public void sendSheetSleepsWhenScreenOff() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, true, false, false, false, 1000, 0));
    }

    @Test
    public void screenOnReceiveWithoutBleScanStaysAwake() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, false, 1000, 0));
    }

    @Test
    public void screenOnReceiveWithBleScanRespectsWakeWindow() {
        assertTrue(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, true, 1000, 2000));
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, true, 2000, 2000));
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, true, true, true, 3000, 2000));
    }

    @Test
    public void screenOffIdleSleeps() {
        assertFalse(AwdlPower.Policy.shouldKeepAwake(false, false, false, false, true, false, 1000, 5000));
    }

    @Test
    public void wakeBackoffGrowsThenPauses() {
        assertEquals(0L, AwdlPower.Policy.wakeBackoffMs(0));
        assertEquals(30_000L, AwdlPower.Policy.wakeBackoffMs(1));
        assertEquals(120_000L, AwdlPower.Policy.wakeBackoffMs(2));
        assertEquals(-1L, AwdlPower.Policy.wakeBackoffMs(3));
        assertEquals(-1L, AwdlPower.Policy.wakeBackoffMs(7));
    }

    @Test
    public void initialStateSyncsWithLinkAndDriverReadiness() {
        // 驱动已装且隧道不在（进程冷启前已休眠）→ 直接对齐 SLEEPING，避免卡在 AWAKE。
        assertEquals(AwdlPower.State.SLEEPING, AwdlPower.Policy.initialState(false, true));
        // 隧道在线 → AWAKE（后续由 evaluate 决定是否休眠）。
        assertEquals(AwdlPower.State.AWAKE, AwdlPower.Policy.initialState(true, true));
        // 本次开机尚未装驱动 → 保持 AWAKE，使磁贴按链路缺失引导去功能页建链而非误显绿灯。
        assertEquals(AwdlPower.State.AWAKE, AwdlPower.Policy.initialState(false, false));
    }

    @Test
    public void wakeAllowedRespectsRetryTimeAndPause() {
        assertTrue(AwdlPower.Policy.wakeAllowed(0, 1_000L, 0L));
        assertFalse(AwdlPower.Policy.wakeAllowed(1, 10_000L, 31_000L));
        assertTrue(AwdlPower.Policy.wakeAllowed(1, 31_000L, 31_000L));
        assertFalse(AwdlPower.Policy.wakeAllowed(2, 100_000L, 121_000L));
        // 暂停后不看时间，只等人手动操作清零。
        assertFalse(AwdlPower.Policy.wakeAllowed(3, Long.MAX_VALUE, 0L));
    }
}
