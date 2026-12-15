package com.oshare.airdrop.net;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure parsers for `iw` output, kept free of Android classes so they run in JVM tests.
 *
 * <p>Wi-Fi 7 MLO: on the OnePlus 15T, `iw dev wlan0 info` prints `ssid` but no `channel` line
 * while associated (measured 2026-12-14). `iw dev wlan0 link` still prints `freq:`.
 */
final class IwOutput {
    private static final Pattern LINK_FREQ = Pattern.compile("freq:\\s*(\\d{4})");

    private IwOutput() {}

    /** `iw dev <if> info` says associated (ssid present) but carries no channel line. */
    static boolean associatedWithoutChannel(String infoOutput) {
        return infoOutput != null && infoOutput.contains("\tssid ")
                && !infoOutput.contains("channel");
    }

    /** Frequency from `iw dev <if> link`; 0 when not connected or unparsable. */
    static int linkFreq(String linkOutput) {
        if (linkOutput == null || !linkOutput.contains("Connected to")) {
            return 0;
        }
        Matcher m = LINK_FREQ.matcher(linkOutput);
        if (!m.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
