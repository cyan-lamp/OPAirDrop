package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AwdlPowerTest {

    @Test
    public void hotspotConsentCoversOnlyWarnedLocalTransfers() {
        assertTrue(AwdlPower.Policy.canYieldToHotspot(false, false, false, false));
        assertFalse(AwdlPower.Policy.canYieldToHotspot(false, true, false, false));
        assertTrue(AwdlPower.Policy.canYieldToHotspot(true, true, false, false));
        assertFalse(AwdlPower.Policy.canYieldToHotspot(true, true, true, false));
        assertFalse(AwdlPower.Policy.canYieldToHotspot(true, false, false, true));
    }

    @Test
    public void anotherProcessProtectsTheLinkUntilReleaseOrExpiry() throws Exception {
        java.io.File dir = java.nio.file.Files.createTempDirectory("radio").toFile();
        PowerLease sender = new PowerLease(dir, 101);
        PowerLease receiver = new PowerLease(dir, 102);
        try {
            sender.renew();
            assertFalse(sender.otherActive());
            assertTrue(receiver.otherActive());
            receiver.renew();
            sender.release();
            assertTrue(sender.otherActive());
            java.io.File file = new java.io.File(dir, "power-leases/102");
            assertTrue(file.setLastModified(System.currentTimeMillis() - PowerLease.TTL_MS));
            assertFalse(sender.otherActive());
            receiver.renew();
            assertTrue(sender.otherActive());
            receiver.release();
            assertFalse(sender.otherActive());
        } finally {
            sender.release();
            receiver.release();
            new java.io.File(dir, "power-leases").delete();
            dir.delete();
        }
    }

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

    @Test
    public void unverifiedBleKnocksCapAtMaxWindowWhileVerifiedRollsForward() {
        long t0 = 10_000L;
        long d1 = AwdlPower.Policy.computeBleKnockDeadline(t0, 0L, t0, false);
        assertEquals(t0 + AwdlPower.BLE_PROBE_WINDOW_MS, d1);
        // 10 秒后未核实对端再次敲门，只能封顶在 t0 + 18s，不再无限延长。
        long d2 = AwdlPower.Policy.computeBleKnockDeadline(t0 + 10_000L, d1, t0, false);
        assertEquals(t0 + AwdlPower.MAX_UNVERIFIED_BLE_WINDOW_MS, d2);
        // 超过 18s 上限后不再续期。
        long d3 = AwdlPower.Policy.computeBleKnockDeadline(t0 + 18_500L, d2, t0, false);
        assertEquals(d2, d3);
        // 核实真实对端后解除上限正常滚动。
        long d4 = AwdlPower.Policy.computeBleKnockDeadline(t0 + 18_500L, d2, t0, true);
        assertEquals(t0 + 18_500L + AwdlPower.BLE_PROBE_WINDOW_MS, d4);
    }

    @Test
    public void unverifiedBackoffBlocksWeakKnocksButAllowsCloseRange() {
        assertTrue(AwdlPower.Policy.allowBleKnock(-75, 50_000L, 40_000L));
        assertFalse(AwdlPower.Policy.allowBleKnock(-75, 50_000L, 80_000L));
        assertTrue(AwdlPower.Policy.allowBleKnock(-58, 50_000L, 80_000L));
    }
}
