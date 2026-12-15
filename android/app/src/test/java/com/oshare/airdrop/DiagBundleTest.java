package com.oshare.airdrop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 验证诊断脱敏器（MAC/IP/SSID/邮箱/配置）与诊断 ZIP 包结构（含杜绝 .log.txt 双重后缀）。
 */
public class DiagBundleTest {

    @Test
    public void sanitizeText_masksPersonalIdsButPreservesProtocolConstantsAndTimestamps() {
        String raw = "17:24:36.123 I/OPAirDrop: peer=a4:83:e7:11:22:33 bssid=00:25:00:ff:94:73 "
                + "awdl=00:25:00:ff:94:73 zero=00:00:00:00:00:00 bcast=ff:ff:ff:ff:ff:ff\n"
                + "addr=fe80::1a2b:3c4d:5e6f:7080%awdltun0 mdns=ff02::fb lo=::1\n"
                + "lan=192.168.50.88 corp=10.12.34.56 pub=8.8.8.8 local=127.0.0.1\n"
                + "rom=PJZ110_16.0.0.500 ssid=\"MyHomeWiFi\" serialno=ABC123456 email=user@example.com";

        String out = DiagSanitizer.sanitizeText(raw);

        // 时间戳与协议常量完整保留
        assertTrue(out.contains("17:24:36.123 I/OPAirDrop:"));
        assertTrue(out.contains("awdl=00:25:00:ff:94:73"));
        assertTrue(out.contains("zero=00:00:00:00:00:00"));
        assertTrue(out.contains("bcast=ff:ff:ff:ff:ff:ff"));
        assertTrue(out.contains("mdns=ff02::fb"));
        assertTrue(out.contains("lo=::1"));
        assertTrue(out.contains("local=127.0.0.1"));
        assertTrue(out.contains("rom=PJZ110_16.0.0.500"));

        // 个人 MAC / IPv6 / IPv4 / SSID / serialno / email 均已脱敏
        assertTrue(out.contains("peer=a4:83:e7:**:**:**"));
        assertFalse(out.contains("11:22:33"));
        assertTrue(out.contains("addr=fe80::****%awdltun0"));
        assertFalse(out.contains("1a2b:3c4d:5e6f:7080"));
        assertTrue(out.contains("lan=192.168.*.*"));
        assertTrue(out.contains("corp=10.*.*.*"));
        assertTrue(out.contains("pub=<IPv4>"));
        assertFalse(out.contains("192.168.50.88"));
        assertTrue(out.contains("ssid=<REDACTED>"));
        assertFalse(out.contains("MyHomeWiFi"));
        assertTrue(out.contains("serialno=<REDACTED>"));
        assertFalse(out.contains("ABC123456"));
        assertTrue(out.contains("email=<EMAIL>"));
        assertFalse(out.contains("user@example.com"));
    }

    @Test
    public void sanitizeText_masksOldDiagStaLineFromCmdWifiStatus() {
        // 旧版脚本 DIAG_STA 写进日志的那种整行（字段顺序同 WifiInfo.toString）。
        String raw = "driver| DIAG_STA Wifi is enabled Wifi is connected to \"My Home 5G\" "
                + "WifiInfo: SSID: \"My Home 5G\", BSSID: 9c:a6:15:aa:bb:cc, "
                + "MAC: 3a:1f:5e:dd:ee:ff, IP: /192.168.31.20, Wi-Fi standard: 11ax, "
                + "RSSI: -52, Link speed: 1201Mbps, Frequency: 5200MHz, "
                + "Requesting package name: <none>\"My Home 5G\"wpa2-pskMLO Information: , "
                + "AP MLD Address: <none>\n"
                + "power| connected to awdltun0";

        String out = DiagSanitizer.sanitizeText(raw);

        assertFalse(out.contains("My Home 5G"));
        assertTrue(out.contains("connected to \"<REDACTED>\""));
        assertTrue(out.contains("SSID: <REDACTED>"));
        assertFalse(out.contains("aa:bb:cc"));
        assertFalse(out.contains("dd:ee:ff"));
        assertFalse(out.contains("192.168.31.20"));
        // 排查要用的值和没带引号的普通日志都留着
        assertTrue(out.contains("Frequency: 5200MHz"));
        assertTrue(out.contains("Wi-Fi standard: 11ax"));
        assertTrue(out.contains("power| connected to awdltun0"));
        // config key：引号里的 SSID 打码，后面的安全类型留着。
        assertTrue(out.contains("<none>\"<REDACTED>\"wpa2-psk"));
    }

    @Test
    public void sanitizeText_configKeyMaskingPairsQuotesAndLeavesOrdinaryQuotesAlone() {
        String raw = "a {\"k\":\"v\"} say \"hi\" there\n"
                + "connected to \"Cafe\" x <none>\"Cafe\"WPA_PSK end";

        String out = DiagSanitizer.sanitizeText(raw);

        assertTrue(out.contains("{\"k\":\"v\"}"));
        assertTrue(out.contains("say \"hi\" there"));
        assertFalse(out.contains("Cafe"));
        assertTrue(out.contains("x <none>\"<REDACTED>\"WPA_PSK end"));
    }

    @Test
    public void sanitizeSettingsConf_redactsPersonalKeysOnly() {
        String raw = "# OPAirDrop settings\n"
                + "log.level=info\n"
                + "device.name=MySecretPhone\n"
                + "save.dir=/sdcard/MyPrivateFolder\n"
                + "receive.decision_timeout_ms=60000\n";

        String out = DiagSanitizer.sanitizeSettingsConf(raw);

        assertTrue(out.contains("log.level=info"));
        assertTrue(out.contains("receive.decision_timeout_ms=60000"));
        assertTrue(out.contains("device.name=<REDACTED>"));
        assertTrue(out.contains("save.dir=<REDACTED>"));
        assertFalse(out.contains("MySecretPhone"));
        assertFalse(out.contains("MyPrivateFolder"));
    }

    @Test
    public void normalizeLogFileName_stripsDoubleTxtSuffix() {
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("airdrop-2026-12-11.log"));
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("airdrop-2026-12-11.log.txt"));
        assertEquals("airdrop-2026-12-11.log",
                DiagSanitizer.normalizeLogFileName("/data/files/logs/airdrop-2026-12-11.log.txt"));
        assertEquals("custom.log",
                DiagSanitizer.normalizeLogFileName("custom"));
    }

    @Test
    public void buildZipBytes_packagesSanitizedEntriesAndDaemonLogsWithoutDoubleExtension() throws Exception {
        Map<String, String> daemonLogs = new LinkedHashMap<>();
        daemonLogs.put("awdld.log", "peer=aa:bb:cc:11:22:33 fe80::1234:5678%awdltun0\n");
        daemonLogs.put("guard.log", "revive ok 192.168.0.12\n");
        daemonLogs.put("boot-module.log", "boot ok peer=aa:bb:cc:44:55:66\n");

        byte[] zip = DiagBundle.buildZipBytes(
                "应用版本: 1.0.3\npeer=aa:bb:cc:dd:ee:ff\n",
                "[12.34] OPAIRSHARE peer fe80::abcd:1234%awdltun0\n",
                "log.level=debug\ndevice.name=AlicePhone\n",
                Arrays.asList(
                        new DiagBundle.LogEntry(
                                "airdrop-2026-12-11.log.txt",
                                "17:24:36.000 I/OPAirDrop: ip=192.168.1.99\n"
                                        .getBytes(StandardCharsets.UTF_8))),
                daemonLogs);

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                assertFalse("never emit .log.txt", e.getName().endsWith(".log.txt"));
                byte[] buf = zis.readAllBytes();
                entries.put(e.getName(), new String(buf, StandardCharsets.UTF_8));
            }
        }

        assertTrue(entries.containsKey("snapshot.txt"));
        assertTrue(entries.containsKey("dmesg.log"));
        assertTrue(entries.containsKey("settings.conf"));
        assertTrue(entries.containsKey("daemon/awdld.log"));
        assertTrue(entries.containsKey("daemon/guard.log"));
        assertTrue(entries.containsKey("daemon/boot-module.log"));
        assertTrue(entries.containsKey("logs/airdrop-2026-12-11.log"));

        assertTrue(entries.get("snapshot.txt").contains("aa:bb:cc:**:**:**"));
        assertTrue(entries.get("dmesg.log").contains("fe80::****%awdltun0"));
        assertTrue(entries.get("daemon/awdld.log").contains("aa:bb:cc:**:**:**"));
        assertTrue(entries.get("daemon/awdld.log").contains("fe80::****%awdltun0"));
        assertTrue(entries.get("daemon/guard.log").contains("192.168.*.*"));
        assertTrue(entries.get("daemon/boot-module.log").contains("aa:bb:cc:**:**:**"));
        assertTrue(entries.get("settings.conf").contains("device.name=<REDACTED>"));
        assertFalse(entries.get("settings.conf").contains("AlicePhone"));
        assertTrue(entries.get("logs/airdrop-2026-12-11.log").contains("192.168.*.*"));
        assertTrue(entries.get("logs/airdrop-2026-12-11.log").contains("17:24:36.000"));
    }

    @Test
    public void buildRawLogsZipBytes_compressesMultipleDaysWithPureLogSuffix() throws Exception {
        byte[] zip = DiagBundle.buildRawLogsZipBytes(Arrays.asList(
                new DiagBundle.LogEntry("airdrop-2026-12-10.log", "day1\n".getBytes(StandardCharsets.UTF_8)),
                new DiagBundle.LogEntry("airdrop-2026-12-11.log.txt", "day2\n".getBytes(StandardCharsets.UTF_8))));

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                assertTrue(e.getName().endsWith(".log"));
                assertFalse(e.getName().endsWith(".log.txt"));
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        assertEquals(2, entries.size());
        assertEquals("day1\n", entries.get("airdrop-2026-12-10.log"));
        assertEquals("day2\n", entries.get("airdrop-2026-12-11.log"));
    }

    @Test
    public void buildZipBytes_includesSanitizedPstoreLogWhenPresent() throws Exception {
        byte[] zip = DiagBundle.buildZipBytes(
                "应用版本: 1.0.4\n",
                "# dmesg\n",
                "",
                Arrays.asList(),
                new LinkedHashMap<>(),
                "===== console-ramoops-0 =====\nKernel panic peer=aa:bb:cc:dd:ee:ff\n");

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        assertTrue(entries.containsKey("pstore.log"));
        assertTrue(entries.get("pstore.log").contains("Kernel panic peer=aa:bb:cc:**:**:**"));
    }
}
