package com.oshare.airdrop.net;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 纯 JVM：STA 频率解析，含 Wi-Fi 7 MLO（`iw dev wlan0 info` 无 channel 行）的情况。 */
public class RadioSessionIwTest {

    private static final String MLO_INFO = "Interface wlan0\n\tifindex 148\n\twdev 0x2300000001\n"
            + "\taddr 02:00:00:00:00:01\n\tssid ExampleAP\n\ttype managed\n\twiphy 35\n"
            + "\ttxpower 23.00 dBm\n";

    @Test
    public void mloInfoWithoutChannelIsAssociated() {
        assertTrue(IwOutput.associatedWithoutChannel(MLO_INFO));
    }

    @Test
    public void legacyOrUnassociatedInfoIsNotFlagged() {
        assertFalse(IwOutput.associatedWithoutChannel(
                "Interface wlan0\n\tssid Home\n\tchannel 36 (5180 MHz), width: 160 MHz\n"));
        assertFalse(IwOutput.associatedWithoutChannel(
                "Interface wlan0\n\tifindex 28\n\ttype managed\n"));
        assertFalse(IwOutput.associatedWithoutChannel(null));
    }

    @Test
    public void linkFreqParsesConnectedOutput() {
        assertEquals(5180, IwOutput.linkFreq(
                "Connected to 02:00:00:00:00:02 (on wlan0)\n\tSSID: ExampleAP\n\tfreq: 5180\n"));
        assertEquals(5745, IwOutput.linkFreq("Connected to aa:bb:cc:dd:ee:ff (on wlan0)\n\tfreq: 5745.0\n"));
    }

    @Test
    public void linkFreqZeroWhenNotConnected() {
        assertEquals(0, IwOutput.linkFreq("Not connected.\n"));
        assertEquals(0, IwOutput.linkFreq(null));
    }
}
