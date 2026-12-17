package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link RadioSession} 冲突 5 GHz 判定、连续传输延迟恢复与传输中 STA 巡检的纯逻辑单测。
 */
public class RadioSessionTest {

    @Test
    public void conflicting_5g_classification() {
        assertTrue(RadioSession.isConflicting5g(5220, 20));
        assertTrue(RadioSession.isConflicting5g(5220, 80));
        assertTrue(RadioSession.isConflicting5g(5745, 20));
        assertTrue(RadioSession.isConflicting5g(5745, 40));
        assertFalse(RadioSession.isConflicting5g(5745, 80));
        assertFalse(RadioSession.isConflicting5g(5745, 0));
        assertFalse(RadioSession.isConflicting5g(2412, 20));
        assertFalse(RadioSession.isConflicting5g(5955, 160));
        assertFalse(RadioSession.isConflicting5g(0, 0));
        // 驱动启用 passthru_sta_149_wide 时，149 窄频 20/40 MHz 直接放行不断网，异频 5G 仍按冲突处理
        assertFalse(RadioSession.isConflicting5g(5745, 20, true));
        assertFalse(RadioSession.isConflicting5g(5745, 40, true));
        assertTrue(RadioSession.isConflicting5g(5745, 20, false));
        assertTrue(RadioSession.isConflicting5g(5220, 80, true));
        // 切换至 44 信道（5220 MHz）时：44 80MHz / 2.4G / 6G 放行；149（即使 80MHz 或开了 149 超集）、
        // 其他 5G 信道与 44 20/40MHz 窄频均视为冲突
        assertFalse(RadioSession.isConflicting5g(5220, 80, false, 5220));
        assertFalse(RadioSession.isConflicting5g(5220, 0, false, 5220));
        assertTrue(RadioSession.isConflicting5g(5220, 20, true, 5220));
        assertTrue(RadioSession.isConflicting5g(5220, 40, true, 5220));
        assertTrue(RadioSession.isConflicting5g(5745, 80, false, 5220));
        assertTrue(RadioSession.isConflicting5g(5745, 80, true, 5220));
        assertTrue(RadioSession.isConflicting5g(5180, 80, false, 5220));
        assertFalse(RadioSession.isConflicting5g(2412, 20, false, 5220));
        assertFalse(RadioSession.isConflicting5g(5955, 160, false, 5220));
        assertTrue(RadioSession.parseBoolParam("Y\n"));
        assertTrue(RadioSession.parseBoolParam("1"));
        assertFalse(RadioSession.parseBoolParam("N\n"));
        assertFalse(RadioSession.parseBoolParam("0"));
        assertFalse(RadioSession.parseBoolParam(null));
    }

    @Test
    public void parse_iw_sta_radio_distinguishes_unassociated_and_associated() {
        RadioSession.StaRadio unassoc = RadioSession.parseIwStaRadio(
                "Interface wlan0\n\tifindex 31\n\ttype managed\n");
        assertNotNull(unassoc);
        assertEquals(0, unassoc.mhz);
        assertEquals(0, unassoc.widthMhz);

        RadioSession.StaRadio mcc = RadioSession.parseIwStaRadio(
                "Interface wlan0\n\tchannel 44 (5220 MHz), width: 20 MHz, center1: 5220 MHz\n");
        assertNotNull(mcc);
        assertEquals(5220, mcc.mhz);
        assertEquals(20, mcc.widthMhz);
        assertTrue(RadioSession.isConflicting5g(mcc.mhz, mcc.widthMhz));
    }

    @Test
    public void operstate_parsing_matches_sysfs_values() {
        assertTrue(RadioSession.parseOperUp("up"));
        assertTrue(RadioSession.parseOperUp("up\n"));
        assertTrue(RadioSession.parseOperUp("UP "));
        assertFalse(RadioSession.parseOperUp("down"));
        assertFalse(RadioSession.parseOperUp("dormant"));
        assertFalse(RadioSession.parseOperUp("unknown"));
        assertFalse(RadioSession.parseOperUp(""));
        assertFalse(RadioSession.parseOperUp(null));
    }

    @Test
    public void monitor_probes_immediately_on_association_and_throttles_when_steady() {
        // 未关联（扫描/重连中）：零 su 探测
        assertFalse(RadioSession.shouldProbeStaOnMonitorTick(false, false, 60_000));
        assertFalse(RadioSession.shouldProbeStaOnMonitorTick(false, true, 60_000));

        // 刚从未关联跃迁到已关联（典型：13:37:26 后台连回 5220 MHz）：立刻探测
        assertTrue(RadioSession.shouldProbeStaOnMonitorTick(true, false, 0));
        assertTrue(RadioSession.shouldProbeStaOnMonitorTick(true, false, 100));

        // 稳态已关联（如连在 2.4G 或 149 80MHz）：节流到间隔到期才探测，避免高频 su
        assertFalse(RadioSession.shouldProbeStaOnMonitorTick(
                true, true, RadioSession.STEADY_OPER_UP_PROBE_INTERVAL_MS - 1));
        assertTrue(RadioSession.shouldProbeStaOnMonitorTick(
                true, true, RadioSession.STEADY_OPER_UP_PROBE_INTERVAL_MS));
    }

    @Test
    public void delayed_restore_skips_when_next_transfer_arrives_or_epoch_changes() {
        assertTrue(RadioSession.shouldExecuteDelayedRestore(5, 5, 0, true));
        // 新传输进入递增了 epoch 或 activeTransfers > 0，必须取消恢复
        assertFalse(RadioSession.shouldExecuteDelayedRestore(5, 6, 0, true));
        assertFalse(RadioSession.shouldExecuteDelayedRestore(5, 5, 1, true));
        assertFalse(RadioSession.shouldExecuteDelayedRestore(5, 5, 0, false));
    }
}
