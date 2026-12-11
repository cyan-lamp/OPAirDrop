package com.oshare.airdrop.net;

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
}
