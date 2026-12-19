package com.oshare.airdrop;

import com.oshare.airdrop.net.RootInfo;
import com.oshare.airdrop.net.Su;
import com.oshare.airdrop.ui.SettingsFile;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 日志压缩导出与一键导出脱敏诊断包。
 *
 * <p>脱敏诊断包（{@code opairdrop-diag-YYYYMMDD-HHmmss.zip}）包含：
 * <ul>
 *   <li>{@code snapshot.txt}：脱敏设备/ROM/内核/Root/LSPosed/射频拓扑/驱动参数与模块状态</li>
 *   <li>{@code dmesg.log}：过滤并脱敏后的无线/驱动内核日志（无 Root 时记录明确提示，不阻断导出）</li>
 *   <li>{@code pstore.log}：上次异常重启的 {@code /sys/fs/pstore/} 内核崩溃日志（存在时自动附带，已脱敏）</li>
 *   <li>{@code daemon/awdld.log}、{@code daemon/guard.log}（及可选 {@code boot-module.log}/{@code hans.log}/{@code netfix.log}/{@code 5g-blind.log}）：脱敏后的守护、开机模块与保活日志</li>
 *   <li>{@code settings.conf}：脱敏后的应用配置文件</li>
 *   <li>{@code logs/airdrop-YYYY-MM-DD.log}：全部留存运行日志（纯 {@code .log} 后缀，已脱敏）</li>
 * </ul>
 */
public final class DiagBundle {

    public static final String MIME_ZIP = "application/zip";
    private static final String MARKER_DMESG = "===OPAIRDROP_DMESG_BEGIN===";
    private static final String MARKER_AWDLD = "===OPAIRDROP_AWDLD_LOG_BEGIN===";
    private static final String MARKER_GUARD = "===OPAIRDROP_GUARD_LOG_BEGIN===";
    private static final String MARKER_HANS = "===OPAIRDROP_HANS_LOG_BEGIN===";
    private static final String MARKER_NETFIX = "===OPAIRDROP_NETFIX_LOG_BEGIN===";
    private static final String MARKER_BLIND5G = "===OPAIRDROP_BLIND5G_LOG_BEGIN===";
    private static final String MARKER_BOOTMOD = "===OPAIRDROP_BOOT_MODULE_LOG_BEGIN===";
    private static final String MARKER_PSTORE = "===OPAIRDROP_PSTORE_BEGIN===";

    /** 单份待打包日志。 */
    public static final class LogEntry {
        public final String name;
        public final byte[] content;

        public LogEntry(String name, byte[] content) {
            this.name = name;
            this.content = content != null ? content : new byte[0];
        }
    }

    /** 诊断包 / 日志压缩包导出结果。 */
    public static final class BundleResult {
        public final String fileName;
        public final String displayPath;
        public final Uri contentUri;
        public final int logCount;
        public final int daemonLogCount;
        public final long totalBytes;
        public final boolean rootOk;
        public final boolean hasDmesg;

        public BundleResult(String fileName, String displayPath, Uri contentUri,
                            int logCount, int daemonLogCount, long totalBytes,
                            boolean rootOk, boolean hasDmesg) {
            this.fileName = fileName;
            this.displayPath = displayPath;
            this.contentUri = contentUri;
            this.logCount = logCount;
            this.daemonLogCount = daemonLogCount;
            this.totalBytes = totalBytes;
            this.rootOk = rootOk;
            this.hasDmesg = hasDmesg;
        }
    }

    private DiagBundle() {}

    /**
     * 将私有目录中全部留存运行日志（最多 7 天）压缩为单个 {@code opairdrop-logs-YYYYMMDD-HHmmss.zip}
     * 导出到 {@code /sdcard/Documents/AirDrop/}；包内每个日志文件均保持纯 {@code .log} 后缀。
     */
    public static BundleResult exportLogsZip(Context ctx) throws IOException {
        Context app = ctx.getApplicationContext();
        Diagnostics.flush();

        File[] logFiles = Diagnostics.listLogFiles(app);
        List<LogEntry> logs = new ArrayList<>(logFiles.length);
        for (File file : logFiles) {
            byte[] data = Diagnostics.readAll(file);
            if (data.length > 0) {
                logs.add(new LogEntry(file.getName(), data));
            }
        }
        if (logs.isEmpty()) {
            return new BundleResult("", "", null, 0, 0, 0L, false, false);
        }

        byte[] zipBytes = buildRawLogsZipBytes(logs);
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String fileName = "opairdrop-logs-" + stamp + ".zip";
        Uri uri = Diagnostics.writeToMediaStore(app.getContentResolver(), fileName, MIME_ZIP, zipBytes);
        return new BundleResult(
                fileName,
                Diagnostics.PATH + "/" + fileName,
                uri,
                logs.size(),
                0,
                zipBytes.length,
                false,
                false);
    }

    /**
     * 采集并导出完整脱敏诊断包到 {@code /sdcard/Documents/AirDrop/}（后台线程调用）。
     */
    public static BundleResult export(Context ctx) throws IOException {
        Context app = ctx.getApplicationContext();
        Diagnostics.flush();

        StringBuilder snapshot = new StringBuilder(Diagnostics.buildBaseSnapshot(app));
        RootInfo.Snapshot rootInfo = RootInfo.get();
        snapshot.append("Root 管理器: ");
        if (!rootInfo.checked) {
            snapshot.append("尚未探测");
        } else if (rootInfo.granted) {
            snapshot.append("已授权");
            if (!rootInfo.manager.isEmpty()) {
                snapshot.append(" (").append(rootInfo.manager);
                if (!rootInfo.version.isEmpty()) {
                    snapshot.append(' ').append(rootInfo.version);
                }
                snapshot.append(')');
            }
        } else {
            snapshot.append("未授权");
            if (!rootInfo.manager.isEmpty()) {
                snapshot.append(" (").append(rootInfo.manager).append(')');
            }
        }
        snapshot.append(" | su=").append(Su.suBinary()).append('\n');

        // Root 探测（Su.sh）与本地日志读取互相独立，并行执行以缩短总导出耗时。
        ExecutorService probePool = Executors.newSingleThreadExecutor();
        Future<RootProbe> probeFuture = probePool.submit(() -> probeRootDetails(app));

        String settingsText = readTextIfExists(SettingsFile.of(app));

        File[] logFiles = Diagnostics.listLogFiles(app);
        List<LogEntry> logs = new ArrayList<>(logFiles.length);
        for (File file : logFiles) {
            byte[] data = Diagnostics.readAll(file);
            if (data.length > 0) {
                logs.add(new LogEntry(file.getName(), data));
            }
        }

        RootProbe probe;
        try {
            probe = probeFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            probe = new RootProbe(false, false, "Root 探测: 已中断\n",
                    "# Root 探测被中断\n", Collections.emptyMap(), "");
        } catch (ExecutionException e) {
            probe = new RootProbe(false, false, "Root 探测: 异常 (" + e.getCause() + ")\n",
                    "# Root 探测异常\n", Collections.emptyMap(), "");
        } finally {
            probePool.shutdown();
        }
        snapshot.append(probe.snapshotSection);

        byte[] zipBytes = buildZipBytes(
                snapshot.toString(),
                probe.dmesgSection,
                settingsText,
                logs,
                probe.daemonLogs,
                probe.pstoreSection);

        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        String fileName = "opairdrop-diag-" + stamp + ".zip";
        ContentResolver resolver = app.getContentResolver();
        Uri uri = Diagnostics.writeToMediaStore(resolver, fileName, MIME_ZIP, zipBytes);
        return new BundleResult(
                fileName,
                Diagnostics.PATH + "/" + fileName,
                uri,
                logs.size(),
                probe.daemonLogs.size(),
                zipBytes.length,
                probe.rootOk,
                probe.hasDmesg);
    }

    /** 纯内存将多日运行日志压缩为 ZIP（保留纯 {@code .log} 后缀，不做脱敏）。 */
    public static byte[] buildRawLogsZipBytes(List<LogEntry> logs) throws IOException {
        int estRaw = 0;
        if (logs != null) {
            for (LogEntry entry : logs) {
                if (entry != null) {
                    estRaw += entry.content.length;
                }
            }
        }
        int initCap = Math.min(4 * 1024 * 1024, Math.max(64 * 1024, estRaw / 4));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        Set<String> usedNames = new LinkedHashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.setLevel(Deflater.BEST_SPEED);
            if (logs != null) {
                for (LogEntry entry : logs) {
                    if (entry == null || entry.content.length == 0) {
                        continue;
                    }
                    String normalized = DiagSanitizer.normalizeLogFileName(entry.name);
                    if (!usedNames.add(normalized)) {
                        continue;
                    }
                    ZipEntry ze = new ZipEntry(normalized);
                    zos.putNextEntry(ze);
                    zos.write(entry.content);
                    zos.closeEntry();
                }
            }
        }
        return baos.toByteArray();
    }

    /** 兼容四参重载（无额外守护日志）。 */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs) throws IOException {
        return buildZipBytes(snapshotText, dmesgText, settingsText, logs, Collections.emptyMap());
    }

    /** 兼容五参重载（无 pstore 崩溃日志）。 */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs,
            Map<String, String> daemonLogs) throws IOException {
        return buildZipBytes(snapshotText, dmesgText, settingsText, logs, daemonLogs, "");
    }

    /**
     * 纯内存组装脱敏诊断 ZIP（无 Android 依赖，供单测直接验证结构与脱敏效果）。
     */
    public static byte[] buildZipBytes(
            String snapshotText,
            String dmesgText,
            String settingsText,
            List<LogEntry> logs,
            Map<String, String> daemonLogs,
            String pstoreText) throws IOException {
        // 预先过滤并去重待脱敏的运行日志，多文件时并行脱敏以充分利用多核 CPU
        List<String> logPaths = new ArrayList<>();
        List<byte[]> logRawContents = new ArrayList<>();
        Set<String> usedNames = new LinkedHashSet<>();
        int totalLogBytes = 0;
        if (logs != null) {
            for (LogEntry entry : logs) {
                if (entry == null || entry.content.length == 0) {
                    continue;
                }
                String normalized = DiagSanitizer.normalizeLogFileName(entry.name);
                String path = "logs/" + normalized;
                if (!usedNames.add(path)) {
                    continue;
                }
                logPaths.add(path);
                logRawContents.add(entry.content);
                totalLogBytes += entry.content.length;
            }
        }

        byte[][] sanitizedLogBytes = sanitizeLogsParallel(logRawContents, totalLogBytes);

        int initCap = Math.min(4 * 1024 * 1024, Math.max(64 * 1024, totalLogBytes / 4));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.setLevel(Deflater.BEST_SPEED);
            writeUtf8Entry(zos, "snapshot.txt",
                    DiagSanitizer.sanitizeText(snapshotText != null ? snapshotText : ""));
            writeUtf8Entry(zos, "dmesg.log",
                    DiagSanitizer.sanitizeText(dmesgText != null ? dmesgText : ""));
            if (pstoreText != null && !pstoreText.isEmpty()) {
                writeUtf8Entry(zos, "pstore.log", DiagSanitizer.sanitizeText(pstoreText));
            }
            if (settingsText != null && !settingsText.isEmpty()) {
                writeUtf8Entry(zos, "settings.conf",
                        DiagSanitizer.sanitizeSettingsConf(settingsText));
            }
            if (daemonLogs != null) {
                for (Map.Entry<String, String> item : daemonLogs.entrySet()) {
                    String content = item.getValue();
                    if (content == null || content.isEmpty()) {
                        continue;
                    }
                    String normalized = DiagSanitizer.normalizeLogFileName(item.getKey());
                    String path = "daemon/" + normalized;
                    if (!usedNames.add(path)) {
                        continue;
                    }
                    writeUtf8Entry(zos, path, DiagSanitizer.sanitizeText(content));
                }
            }
            for (int i = 0; i < logPaths.size(); i++) {
                ZipEntry ze = new ZipEntry(logPaths.get(i));
                zos.putNextEntry(ze);
                zos.write(sanitizedLogBytes[i]);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[][] sanitizeLogsParallel(List<byte[]> rawContents, int totalBytes) {
        int n = rawContents.size();
        byte[][] out = new byte[n][];
        if (n == 0) {
            return out;
        }
        int threads = (n >= 2 && totalBytes >= 64 * 1024)
                ? Math.min(n, Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors())))
                : 1;
        if (threads <= 1) {
            for (int i = 0; i < n; i++) {
                String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                out[i] = DiagSanitizer.sanitizeText(raw).getBytes(StandardCharsets.UTF_8);
            }
            return out;
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<byte[]>> futures = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            final byte[] rawBytes = rawContents.get(i);
            futures.add(pool.submit(() -> {
                String raw = new String(rawBytes, StandardCharsets.UTF_8);
                return DiagSanitizer.sanitizeText(raw).getBytes(StandardCharsets.UTF_8);
            }));
        }
        try {
            for (int i = 0; i < n; i++) {
                try {
                    out[i] = futures.get(i).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                    out[i] = DiagSanitizer.sanitizeText(raw).getBytes(StandardCharsets.UTF_8);
                } catch (ExecutionException e) {
                    String raw = new String(rawContents.get(i), StandardCharsets.UTF_8);
                    out[i] = DiagSanitizer.sanitizeText(raw).getBytes(StandardCharsets.UTF_8);
                }
            }
        } finally {
            pool.shutdown();
        }
        return out;
    }

    private static void writeUtf8Entry(ZipOutputStream zos, String entryName, String content)
            throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        zos.putNextEntry(entry);
        zos.write(content.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String readTextIfExists(File file) {
        if (file == null || !file.isFile()) {
            return "";
        }
        try {
            byte[] data = Diagnostics.readAll(file);
            return data.length == 0 ? "" : new String(data, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    private static final class RootProbe {
        final boolean rootOk;
        final boolean hasDmesg;
        final String snapshotSection;
        final String dmesgSection;
        final Map<String, String> daemonLogs;
        final String pstoreSection;

        RootProbe(boolean rootOk, boolean hasDmesg, String snapshotSection,
                  String dmesgSection, Map<String, String> daemonLogs, String pstoreSection) {
            this.rootOk = rootOk;
            this.hasDmesg = hasDmesg;
            this.snapshotSection = snapshotSection;
            this.dmesgSection = dmesgSection;
            this.daemonLogs = daemonLogs;
            this.pstoreSection = pstoreSection != null ? pstoreSection : "";
        }
    }

    private static RootProbe probeRootDetails(Context app) {
        String filesDir = app.getFilesDir().getAbsolutePath();
        String kState = filesDir + "/kernel/state";
        String cmd = "echo -n '平台/硬件: '; "
                + "echo -n \"platform=$(getprop ro.board.platform 2>/dev/null || echo -) \"; "
                + "PCI=$(for d in /sys/bus/pci/devices/*; do "
                + "  [ -r \"$d/vendor\" ] && [ -r \"$d/device\" ] || continue; "
                + "  v=$(cat \"$d/vendor\" 2>/dev/null); p=$(cat \"$d/device\" 2>/dev/null); "
                + "  case \"$v:$p\" in *17cb:*|*168c:*) echo -n \"${v#0x}:${p#0x} \" ;; esac; "
                + "done); echo \"wlan_pci=${PCI:-none}\"; "
                + "echo -n '已加载模块: '; "
                + "lsmod 2>/dev/null | awk 'NR>1 && $1 ~ /^(qca_cld3|mac80211|wonder|opairshare|cfg80211)/ {h=($4!=\"\"?\":\"$4:\"\"); printf \"%s(%s%s) \", $1, $3, h}'; echo ''; "
                + "echo -n '权限/内核门禁: '; "
                + "UID_INFO=$(id -u 2>/dev/null || echo -); "
                + "SE=$(getenforce 2>/dev/null || echo -); "
                + "MD=$(cat /proc/sys/kernel/modules_disabled 2>/dev/null || echo -); "
                + "CAP=$(awk '/^(CapEff|NoNewPrivs):/{printf \"%s%s \", $1, $2}' /proc/self/status 2>/dev/null); "
                + "echo \"uid=$UID_INFO selinux=$SE modules_disabled=$MD ${CAP}\"; "
                + "echo -n 'Root模块: '; "
                + "MODS=''; "
                + "if [ -d /data/adb/modules ]; then "
                + "  for d in /data/adb/modules/*; do "
                + "    [ -d \"$d\" ] || continue; "
                + "    bn=$(basename \"$d\"); "
                + "    if [ -f \"$d/remove\" ]; then st='remove'; "
                + "    elif [ -f \"$d/disable\" ]; then st='disabled'; "
                + "    else st='active'; fi; "
                + "    cf=''; "
                + "    if [ \"$st\" = 'active' ] && [ \"$bn\" != 'opairdrop_boot' ]; then "
                + "      if find \"$d\" -maxdepth 5 -type f \\( -name 'qca_cld3_peach_v2.ko*' -o -name 'wonder.ko*' \\) 2>/dev/null | grep -q .; then "
                + "        cf='[CONFLICT:ko]'; "
                + "      fi; "
                + "    fi; "
                + "    MODS=\"$MODS$bn($st)$cf \"; "
                + "  done; "
                + "fi; echo \"${MODS:-none}\"; "
                + "echo -n '射频拓扑: '; "
                + "iw dev 2>/dev/null | awk '"
                + "/^[[:space:]]*Interface / { iface=$2; type=\"\"; next } "
                + "/^[[:space:]]*type / { type=$2; next } "
                + "/^[[:space:]]*channel / { "
                + "  ch=$2; freq=\"\"; width=\"\"; "
                + "  for (i=1; i<=NF; i++) { "
                + "    if ($i ~ /^\\([0-9]+$/) { gsub(/^\\(/, \"\", $i); freq=$i } "
                + "    if ($i == \"width:\" && (i+1)<=NF) { width=$(i+1) } "
                + "  } "
                + "  if (type == \"managed\" || type == \"AP\" || type == \"IBSS\") "
                + "    printf \"%s(%s:ch%s/%sMHz/%sMHz) \", iface, type, ch, freq, width "
                + "}'; echo ''; "
                + "echo -n '驱动参数: '; "
                + "for p in passthru_sta_coexist passthru_sta_149_wide passthru_coex_modem_mode passthru_mcc_quota "
                + "  passthru_fwtype passthru_tx_encap passthru_awdl_dp_tx passthru_awdl_ackfilter passthru_awdl_auto_rate "
                + "  passthru_awdl_tx_he passthru_awdl_tx_ampdu_size passthru_awdl_tid passthru_awdl_fw_addba "
                + "  passthru_awdl_tx_sgi passthru_awdl_autorate_misc passthru_awdl_tx_ldpc passthru_awdl_txbf passthru_awdl_amsdu_opt "
                + "  passthru_awdl_ba_auto_reneg passthru_awdl_ba_amsdu; do "
                + "  v=$(cat /sys/module/qca_cld3_peach_v2/parameters/$p 2>/dev/null || echo -); "
                + "  echo -n \"$p=$v \"; "
                + "done; echo ''; "
                + "echo -n 'RX/BA统计: '; "
                + "PDIR=/sys/module/qca_cld3_peach_v2/parameters; "
                + "for p in opairshare_native_raw_seen opairshare_native_raw_admitted "
                + "  opairshare_native_raw_ampdu opairshare_native_raw_delivered "
                + "  opairshare_native_raw_to_stack opairshare_native_raw_incomplete "
                + "  opairshare_native_raw_wrong_vdev opairshare_native_raw_bad_headroom "
                + "  opairshare_pas_null_unauthorized opairshare_pas_null_raw_delivered "
                + "  opairshare_aux_seen opairshare_aux_forwarded opairshare_aux_dropped; do "
                + "  v=$(cat \"$PDIR/$p\" 2>/dev/null || echo -); "
                + "  echo -n \"${p#opairshare_}=$v \"; "
                + "done; echo ''; "
                + "echo \"BA统计: $(cat \"$PDIR/opairshare_ba_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"RX乱序统计: $(cat \"$PDIR/opairshare_rx_order_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"DP_RX统计: $(cat \"$PDIR/opairshare_dp_rx_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"DP_TX统计: $(cat \"$PDIR/opairshare_dp_tx_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo \"聚合/转发统计: agg=[$(cat \"$PDIR/opairshare_agg_stats\" 2>/dev/null | tr '\\n' ' ' || echo -)] wmi_action_fwd=$(cat \"$PDIR/opairshare_wmi_action_fwd\" 2>/dev/null || echo -)\"; "
                + "echo \"SNMP6错误: $(grep -E '^(Ip6In|Ip6Out|TcpIn|TcpOut)' /proc/net/snmp6 2>/dev/null | grep -iE 'Err|Drop|Discard|Trunc|Fail' | tr '\\n' ' ' || echo -)\"; "
                + "echo \"WCNSS_INI: $(grep -iE 'dp_rx_buffer_recycle|gEnableRxThread|gEnableNAPI|gEnableLRO|gEnableGRO' /vendor/etc/wifi/WCNSS_qcom_cfg.ini /odm/etc/wifi/WCNSS_qcom_cfg.ini 2>/dev/null | head -n 10 | tr '\\n' ' ' || echo -)\"; "
                + "echo -n '守护/路由: '; "
                + "APID=$(pidof awdld 2>/dev/null || echo -); "
                + "PSTATE=$(cat '" + filesDir + "/power-state' 2>/dev/null | tr '\\n' ' ' || echo -); "
                + "SSTATE=$(cat '" + filesDir + "/stack-state' 2>/dev/null | tr '\\n' ' ' || echo -); "
                + "T1087=$(ip -6 rule show 2>/dev/null | grep -c 'lookup 1087'); "
                + "TUN=$(ip -6 addr show dev awdltun0 2>/dev/null | grep -c 'inet6'); "
                + "KOSHA=$(head -c 12 '" + filesDir + "/stack-ko-sha' 2>/dev/null || echo -); "
                + "BMOD='none'; [ -d /data/adb/modules/opairdrop_boot ] && { [ -f /data/adb/modules/opairdrop_boot/disable ] && BMOD='disabled' || BMOD='enabled'; }; "
                + "echo \"awdld_pid=$APID power_state=[$PSTATE] stack_state=[$SSTATE] ko_sha=$KOSHA boot_mod=$BMOD rule_1087=$T1087 awdltun0_v6=$TUN\"; "
                + "echo -n '原厂模块: '; "
                + "ls /vendor/lib/modules/qca_cld3*.ko /vendor_dlkm/lib/modules/qca_cld3*.ko 2>/dev/null | tr '\\n' ' '; echo ''; "
                + "echo \"上次重启原因: $(cat /proc/last_boot_reason 2>/dev/null | tr '\\n' ' ' || echo -)\"; "
                + "echo -n '上次崩溃日志(pstore): '; "
                + "PSLIST=$(ls /sys/fs/pstore 2>/dev/null | tr '\\n' ' '); echo \"${PSLIST:-none}\"; "
                + "echo '" + MARKER_DMESG + "'; "
                + "dmesg 2>/dev/null | grep -E 'OPAIRSHARE|wonder_probe|wonder:|wondertap|opairshare_wonder_provider|qca_cld3_peach|cnss|ueventd: firmware:|wlan:.*(:E:|:F:|probe|hdd|pld)|peach_v2:.*(:E:|:F:)|WARNING:|BUG:|Oops|Kernel panic|Unable to handle kernel|KCFI|Call trace:|pc :|lr :|disagrees about version|Unknown symbol|invalid module format|vermagic|hung_task|soft lockup|mac80211:.*(fail|err|rate)' "
                + "  | grep -vE 'OPAIRSHAREBRIDGE(SEND|COMP)|Modules linked in:' | tail -n 600; "
                + "echo '" + MARKER_AWDLD + "'; "
                + "tail -c 524288 '" + kState + "/awdld.log' 2>/dev/null; "
                + "echo ''; echo '" + MARKER_GUARD + "'; "
                + "tail -c 262144 '" + kState + "/guard.log' 2>/dev/null; "
                + "echo ''; echo '" + MARKER_HANS + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-hans.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_NETFIX + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-netfix.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_BLIND5G + "'; "
                + "tail -c 131072 /data/local/tmp/opairdrop-5g-blind.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_BOOTMOD + "'; "
                + "tail -c 131072 /data/adb/modules/opairdrop_boot/boot.log 2>/dev/null; "
                + "echo ''; echo '" + MARKER_PSTORE + "'; "
                + "for f in /sys/fs/pstore/*; do "
                + "  [ -f \"$f\" ] && [ -r \"$f\" ] || continue; "
                + "  echo \"===== pstore/$(basename \"$f\") =====\"; "
                + "  tail -c 262144 \"$f\" 2>/dev/null; "
                + "  echo ''; "
                + "done; "
                + "MD_DIRS='/data/oplus/log/DCS/de/minidump /data/persist_log/DCS/de/minidump /data/persist_log/TMP/kernel /data/persist_log/kernel /data/oplus/log/minidump /data/vendor/ramdump'; "
                + "MD_LIST=$(ls -lt $MD_DIRS 2>/dev/null | head -n 40); "
                + "if [ -n \"$MD_LIST\" ]; then "
                + "  echo '===== minidump_ls ====='; echo \"$MD_LIST\"; echo ''; "
                + "fi; "
                + "DB_LIST=$(ls -lt /data/system/dropbox/SYSTEM_LAST_KMSG* /data/system/dropbox/*panic* /data/system/dropbox/*minidump* 2>/dev/null | head -n 15); "
                + "if [ -n \"$DB_LIST\" ]; then "
                + "  echo '===== dropbox_kmsg_ls ====='; echo \"$DB_LIST\"; echo ''; "
                + "fi; "
                + "dump_crash_file() { "
                + "  _cf=\"$1\"; [ -f \"$_cf\" ] && [ -r \"$_cf\" ] || return 0; "
                + "  echo \"===== $_cf =====\"; "
                + "  case \"$_cf\" in "
                + "    *.tar.gz|*.tgz|*.gz) "
                + "      _tlist=$(tar -tzf \"$_cf\" 2>/dev/null | head -n 30); "
                + "      if [ -n \"$_tlist\" ]; then "
                + "        echo \"$_tlist\"; "
                + "        for _m in $(printf '%s\\n' \"$_tlist\" | grep -iE 'kmsg|dmesg|summary|panic|boot|crash|txt$|log$' | head -n 4); do "
                + "          echo \"--- tar:$_m ---\"; "
                + "          tar -xzOf \"$_cf\" \"$_m\" 2>/dev/null | tr -cd '\\11\\12\\15\\40-\\176' | tail -c 131072; echo ''; "
                + "        done; "
                + "        for _mb in $(printf '%s\\n' \"$_tlist\" | grep -iE 'minidump|ramdump|\\.bin$' | head -n 2); do "
                + "          echo \"--- tar-bin:$_mb (panic excerpt) ---\"; "
                + "          tar -xzOf \"$_cf\" \"$_mb\" 2>/dev/null | tr -cd '\\11\\12\\15\\40-\\176' | grep -E -C 8 'Kernel panic|kernel BUG|Oops|Call trace:|Unable to handle|KCFI|netdev_run_todo|WonderTap|OPAIRSHARE' | tail -c 65536; echo ''; "
                + "        done; "
                + "      else "
                + "        gzip -dc \"$_cf\" 2>/dev/null | tr -cd '\\11\\12\\15\\40-\\176' | tail -c 262144; echo ''; "
                + "      fi ;; "
                + "    *.zip) "
                + "      if command -v unzip >/dev/null 2>&1; then "
                + "        unzip -l \"$_cf\" 2>/dev/null | head -n 30; "
                + "        for _m in $(unzip -Z1 \"$_cf\" 2>/dev/null | grep -iE 'kmsg|dmesg|summary|panic|boot|crash|txt$|log$' | head -n 4); do "
                + "          echo \"--- zip:$_m ---\"; "
                + "          unzip -p \"$_cf\" \"$_m\" 2>/dev/null | tr -cd '\11\12\15\40-\176' | tail -c 131072; echo ''; "
                + "        done; "
                + "      fi ;; "
                + "    *.bin|*.elf|*.img|*.raw|*.dmp) "
                + "      ls -lh \"$_cf\" 2>/dev/null ;; "
                + "    *) "
                + "      tr -cd '\11\12\15\40-\176' < \"$_cf\" 2>/dev/null | tail -c 262144; echo '' ;; "
                + "  esac; "
                + "}; "
                + "for _f in $(ls -t /data/system/dropbox/SYSTEM_LAST_KMSG* /data/system/dropbox/*panic* /data/system/dropbox/*minidump* 2>/dev/null | head -n 2); do "
                + "  dump_crash_file \"$_f\"; "
                + "done; "
                + "for _d in $MD_DIRS; do "
                + "  [ -d \"$_d\" ] || continue; "
                + "  for _f in $(ls -t \"$_d\" 2>/dev/null | head -n 2); do "
                + "    dump_crash_file \"$_d/$_f\"; "
                + "  done; "
                + "done; true";

        Su.Result r = Su.sh(cmd, 15_000);
        if (!r.ok()) {
            String reason = "Root 探测: 失败 (su=" + Su.suBinary()
                    + ", started=" + r.started + ", timedOut=" + r.timedOut
                    + ", exit=" + r.exit
                    + (r.error.isEmpty() ? "" : ", err=" + r.error) + ")\n";
            String noDmesg = "# Root 不可用，未能采集内核 dmesg 与守护日志（awdld.log / guard.log）\n# " + reason;
            return new RootProbe(false, false, reason, noDmesg, Collections.emptyMap(), "");
        }

        String out = r.output;
        String snapPart = sliceBefore(out, MARKER_DMESG).trim() + "\n";
        String dmesgPart = sliceBetween(out, MARKER_DMESG, MARKER_AWDLD).trim();
        String awdldPart = sliceBetween(out, MARKER_AWDLD, MARKER_GUARD).trim();
        String guardPart = sliceBetween(out, MARKER_GUARD, MARKER_HANS).trim();
        String hansPart = sliceBetween(out, MARKER_HANS, MARKER_NETFIX).trim();
        String netfixPart = sliceBetween(out, MARKER_NETFIX, MARKER_BLIND5G).trim();
        String blind5gPart = sliceBetween(out, MARKER_BLIND5G, MARKER_BOOTMOD).trim();
        String bootModPart = sliceBetween(out, MARKER_BOOTMOD, MARKER_PSTORE).trim();
        String pstorePart = sliceAfter(out, MARKER_PSTORE).trim();

        boolean hasDmesg = !dmesgPart.isEmpty();
        dmesgPart = hasDmesg ? (dmesgPart + "\n") : "# dmesg 中暂无 OPAirDrop / 驱动相关记录\n";

        Map<String, String> daemonLogs = new LinkedHashMap<>();
        if (!awdldPart.isEmpty()) daemonLogs.put("awdld.log", awdldPart + "\n");
        if (!guardPart.isEmpty()) daemonLogs.put("guard.log", guardPart + "\n");
        if (!bootModPart.isEmpty()) daemonLogs.put("boot-module.log", bootModPart + "\n");
        if (!hansPart.isEmpty()) daemonLogs.put("hans.log", hansPart + "\n");
        if (!netfixPart.isEmpty()) daemonLogs.put("netfix.log", netfixPart + "\n");
        if (!blind5gPart.isEmpty()) daemonLogs.put("5g-blind.log", blind5gPart + "\n");

        return new RootProbe(true, hasDmesg, snapPart, dmesgPart, daemonLogs,
                pstorePart.isEmpty() ? "" : (pstorePart + "\n"));
    }

    private static String sliceBefore(String text, String marker) {
        int idx = text.indexOf(marker);
        return idx >= 0 ? text.substring(0, idx) : text;
    }

    private static String sliceBetween(String text, String startMarker, String endMarker) {
        int start = text.indexOf(startMarker);
        if (start < 0) {
            return "";
        }
        int contentStart = start + startMarker.length();
        int end = text.indexOf(endMarker, contentStart);
        return end >= 0 ? text.substring(contentStart, end) : text.substring(contentStart);
    }

    private static String sliceAfter(String text, String marker) {
        int start = text.indexOf(marker);
        return start >= 0 ? text.substring(start + marker.length()) : "";
    }
}
