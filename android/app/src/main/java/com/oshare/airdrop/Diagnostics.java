package com.oshare.airdrop;

import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.net.AwdlPower;
import com.oshare.airdrop.net.HotspotState;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 诊断日志落盘、自动清理（保留最近 7 天）、查看与导出。
 *
 * <p>默认存放在应用私有目录 {@code /data/user/0/<pkg>/files/logs/airdrop-YYYY-MM-DD.log}，
 * 避免常驻写入公共存储产生冗余文件与 MediaStore 开销；用户需要排查或分享日志时，在设置页点
 * 「导出日志」即可复制一份到 {@code /sdcard/Documents/AirDrop}。
 */
public final class Diagnostics {

    /** 导出到公共存储的相对路径。 */
    public static final String FOLDER = Environment.DIRECTORY_DOCUMENTS + "/AirDrop";

    /** 导出目录的直观路径显示。 */
    public static final String PATH = "/sdcard/" + FOLDER;

    /** 导出单份 .log 日志时使用 octet-stream，避免 MediaStore 把 text/plain 自动改写成 .log.txt 双重后缀。 */
    private static final String MIME_LOG = "application/octet-stream";

    /** 私有日志子目录名。 */
    private static final String LOG_DIR = "logs";

    /** 日志保留天数（超出自动清理）。 */
    private static final int RETENTION_DAYS = 7;

    /** 查看日志时的最大读取字节数（保留最新 256 KiB，防止超大文件撑爆界面）。 */
    private static final int VIEW_MAX_BYTES = 256 * 1024;
    /** 单个日志文件体积上限（2 MiB）：超出时保留最新 1 MiB，避免单日日志无限膨胀。 */
    private static final long MAX_LOG_FILE_BYTES = 2L * 1024 * 1024;
    private static final int TRIM_KEEP_BYTES = 1024 * 1024;

    private static final int FLUSH_LINES = 48;
    private static final long FLUSH_DELAY_MS = 1000;
    private static final Object LOCK = new Object();
    private static final Runnable FLUSH = Diagnostics::flush;

    private static final List<String> pending = new ArrayList<>();

    private static Context context;
    private static Handler worker;
    private static String lastCleanupDay;

    private Diagnostics() {}

    /** 接上进程并在后台清理超过 7 天的旧日志。 */
    public static void install(Context app) {
        if (app == null) {
            return;
        }
        context = app.getApplicationContext();
        HandlerThread thread = new HandlerThread("opairdrop-log");
        thread.setDaemon(true);
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(Diagnostics::pruneOldLogs);
        // 延迟 1.5s 待 LSPosed 异步服务绑定完成后再落盘环境基线，避免误记 lsp=inactive。
        worker.postDelayed(Diagnostics::logStartupEnv, 1500L);
    }

    /** 进程启动后记录一次脱敏环境基线（机型/ROM/内核/页大小/应用版本/框架），便于排查驱动拒载与适配差异。 */
    private static void logStartupEnv() {
        Context app = context;
        if (app == null) {
            return;
        }
        try {
            String appVer = appVersion(app);
            String krel = safeUname();
            long pageSz = safePageSize();
            String rom = readProp("ro.build.display.id");
            String lsp = Lsp.framework()
                    ? ("active(scoped=" + Lsp.scoped() + ")")
                    : "inactive";
            write("info", "OPAirDrop", "env| app=" + appVer
                    + " device=" + Build.MANUFACTURER + "/" + Build.MODEL + "(" + Build.DEVICE + ")"
                    + " android=" + Build.VERSION.RELEASE + "(API" + Build.VERSION.SDK_INT + ")"
                    + " rom=" + rom
                    + " kernel=" + krel
                    + " pagesize=" + pageSz
                    + " lsp=" + lsp);
        } catch (Throwable ignored) {
        }
    }

    /** 私有日志目录：/data/user/0/<pkg>/files/logs。 */
    public static File logDir(Context ctx) {
        Context base = ctx != null ? ctx.getApplicationContext() : context;
        File dir = new File(base.getFilesDir(), LOG_DIR);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** 记一行诊断日志。 */
    public static void write(String level, String tag, String message) {
        if (context == null || worker == null) {
            return;
        }
        String line = stamp() + " " + letter(level) + "/" + tag + ": " + message + "\n";
        boolean flushNow;
        synchronized (LOCK) {
            pending.add(line);
            flushNow = pending.size() >= FLUSH_LINES;
        }
        if (flushNow) {
            worker.post(FLUSH);
        } else {
            worker.removeCallbacks(FLUSH);
            worker.postDelayed(FLUSH, FLUSH_DELAY_MS);
        }
    }

    /** 把缓冲行写入当天私有日志文件。 */
    public static void flush() {
        List<String> batch;
        synchronized (LOCK) {
            if (pending.isEmpty()) {
                return;
            }
            batch = new ArrayList<>(pending);
            pending.clear();
        }
        if (context == null) {
            return;
        }
        String day = today();
        if (!day.equals(lastCleanupDay)) {
            lastCleanupDay = day;
            pruneOldLogs();
        }
        File target = new File(logDir(context), "airdrop-" + day + ".log");
        trimIfOversized(target);
        StringBuilder text = new StringBuilder();
        for (String line : batch) {
            text.append(line);
        }
        try (FileOutputStream out = new FileOutputStream(target, true)) {
            out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException failed) {
            android.util.Log.w("OPAirDrop", "diagnostics not written: " + failed);
        }
    }

    private static void trimIfOversized(File target) {
        if (!target.exists() || target.length() <= MAX_LOG_FILE_BYTES) {
            return;
        }
        byte[] tail = readTail(target, TRIM_KEEP_BYTES);
        int start = 0;
        for (int i = 0; i < tail.length; i++) {
            if (tail[i] == '\n') {
                start = i + 1;
                break;
            }
        }
        try (FileOutputStream out = new FileOutputStream(target, false)) {
            out.write(tail, start, tail.length - start);
        } catch (IOException | RuntimeException ignored) {
            // 截断失败不影响后续正常追加。
        }
    }

    /** 自动清理 7 天前的旧日志文件。 */
    public static void pruneOldLogs() {
        if (context == null) {
            return;
        }
        File dir = logDir(context);
        File[] files = dir.listFiles((d, name) -> name.startsWith("airdrop-") && name.endsWith(".log"));
        if (files == null || files.length == 0) {
            return;
        }
        long cutoff = System.currentTimeMillis() - RETENTION_DAYS * 86_400_000L;
        for (File f : files) {
            long ts = parseLogDateMs(f.getName(), f.lastModified());
            if (ts < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /**
     * 读取当前私有目录中最新的日志内容（先 flush，再按时间顺序拼接最新至多 256 KiB）。
     * 建议在后台线程调用。
     */
    public static String readRecentLogs(Context ctx) {
        flush();
        File[] files = listLogFiles(ctx);
        if (files.length == 0) {
            return "";
        }
        // 从最新文件往回读，确保始终看到最近日志。
        List<File> chosen = new ArrayList<>();
        long total = 0;
        for (int i = files.length - 1; i >= 0; i--) {
            chosen.add(0, files[i]);
            total += files[i].length();
            if (total >= VIEW_MAX_BYTES) {
                break;
            }
        }
        StringBuilder sb = new StringBuilder();
        boolean truncated = false;
        for (int i = 0; i < chosen.size(); i++) {
            File f = chosen.get(i);
            if (chosen.size() > 1) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                sb.append("===== ").append(f.getName()).append(" =====\n");
            }
            byte[] data = readTail(f, VIEW_MAX_BYTES);
            if (f.length() > VIEW_MAX_BYTES) {
                truncated = true;
            }
            sb.append(new String(data, StandardCharsets.UTF_8));
        }
        if (truncated) {
            sb.insert(0, "（日志较长，仅展示最新 256 KB；完整内容请点击「导出日志」）\n\n");
        }
        return sb.toString();
    }

    /**
     * 将私有目录中的所有留存日志复制到 {@code /sdcard/Documents/AirDrop}。
     * 最新一份日志文件头部自动附带脱敏的设备/内核/无线规格诊断快照。
     *
     * @return 成功导出的文件数量
     */
    public static int exportToDocuments(Context ctx) throws IOException {
        flush();
        File[] files = listLogFiles(ctx);
        if (files.length == 0) {
            return 0;
        }
        ContentResolver resolver = ctx.getApplicationContext().getContentResolver();
        String snapshotHeader = buildDiagnosticSnapshot(ctx) + "\n";
        int exported = 0;
        for (int i = 0; i < files.length; i++) {
            File file = files[i];
            byte[] bytes = readAll(file);
            if (bytes.length == 0) {
                continue;
            }
            if (i == files.length - 1) {
                byte[] head = snapshotHeader.getBytes(StandardCharsets.UTF_8);
                byte[] merged = new byte[head.length + bytes.length];
                System.arraycopy(head, 0, merged, 0, head.length);
                System.arraycopy(bytes, 0, merged, head.length, bytes.length);
                bytes = merged;
            }
            String outName = DiagSanitizer.normalizeLogFileName(file.getName());
            writeToMediaStore(resolver, outName, MIME_LOG, bytes);
            exported++;
        }
        return exported;
    }

    /** 一键将全部留存 .log 运行日志压缩为单个 ZIP 导出到 Documents/AirDrop。 */
    public static DiagBundle.BundleResult exportLogsZip(Context ctx) throws IOException {
        return DiagBundle.exportLogsZip(ctx);
    }

    /** 一键采集并导出脱敏诊断包（{@code opairdrop-diag-YYYYMMDD-HHmmss.zip}）到 Documents/AirDrop。 */
    public static DiagBundle.BundleResult exportDiagnosticBundle(Context ctx) throws IOException {
        return DiagBundle.export(ctx);
    }

    /**
     * 生成「环境与无线规格诊断快照 + 最近日志」文本，供设置页「复制诊断」一键复制反馈。
     * 严格脱敏：不包含 SSID、BSSID、MAC、IP、手机号或用户文件名。
     */
    public static String buildClipboardReport(Context ctx) {
        String snap = buildDiagnosticSnapshot(ctx);
        String recent = readRecentLogs(ctx);
        int maxTail = 48 * 1024;
        if (recent.length() > maxTail) {
            int cut = recent.indexOf('\n', recent.length() - maxTail);
            recent = "…（已截取最新 48 KB 日志）\n"
                    + (cut > 0 ? recent.substring(cut + 1) : recent.substring(recent.length() - maxTail));
        }
        return snap + "\n===== 最近运行日志 =====\n" + (recent.isEmpty() ? "（暂无日志）\n" : recent);
    }

    /**
     * 采集当前脱敏环境与无线规格快照（建议在后台线程调用）。
     */
    public static String buildDiagnosticSnapshot(Context ctx) {
        StringBuilder sb = new StringBuilder(buildBaseSnapshot(ctx));
        // Root 侧实时无线接口、带宽、模块与驱动参数（严格过滤 SSID/MAC）
        String rootSnap = probeRootRadioAndDriver();
        if (!rootSnap.isEmpty()) {
            sb.append(rootSnap);
        }
        return sb.toString();
    }

    /** 采集不依赖 Root 的基础脱敏环境快照（供快照展示与诊断包复用）。 */
    static String buildBaseSnapshot(Context ctx) {
        Context app = ctx.getApplicationContext();
        StringBuilder sb = new StringBuilder(512);
        sb.append("===== OPAirDrop 诊断快照 (").append(today()).append(' ').append(stamp()).append(") =====\n");
        sb.append("应用版本: ").append(appVersion(app)).append('\n');
        sb.append("机型/系统: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" (").append(Build.DEVICE)
                .append(") | Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        String rom = readProp("ro.build.display.id");
        String oplus = readProp("ro.oplus.version.my_product");
        sb.append("ROM 版本: ").append(rom);
        if (!oplus.isEmpty() && !"-".equals(oplus)) {
            sb.append(" | ").append(oplus);
        }
        sb.append('\n');
        sb.append("内核/架构: ").append(safeUname())
                .append(" | pagesize=").append(safePageSize())
                .append(" | abi=").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?")
                .append('\n');
        sb.append("LSPosed: ").append(Lsp.framework()
                ? ("已激活 (scoped=" + Lsp.scoped() + ")")
                : "未激活")
                .append(" | AWDL=").append(AwdlPower.sleeping() ? "sleeping" : "awake")
                .append(" | HotspotConflict=").append(HotspotState.active(app))
                .append('\n');

        // Wi-Fi 规格（不输出 SSID / BSSID / MAC / IP）
        sb.append("Wi-Fi 规格: ").append(describeWifi(app)).append('\n');
        sb.append("蜂窝/网络: ").append(describeNetwork(app)).append('\n');
        return sb.toString();
    }

    private static String describeWifi(Context app) {
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null) {
                return "unavailable";
            }
            if (!wm.isWifiEnabled()) {
                return "OFF";
            }
            WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getFrequency() <= 0) {
                return "ON (未连接)";
            }
            int freq = info.getFrequency();
            String band = freq >= 5955 ? "6GHz" : (freq >= 5000 ? "5GHz" : "2.4GHz");
            String std = wifiStandardName(info.getWifiStandard());
            int linkMbps = info.getLinkSpeed();
            String mlo = "";
            try {
                Method m = WifiInfo.class.getMethod("getAffiliatedMloLinks");
                Object links = m.invoke(info);
                if (links instanceof List<?> && !((List<?>) links).isEmpty()) {
                    mlo = " MLO=" + ((List<?>) links).size() + "links";
                }
            } catch (Throwable ignored) {
            }
            return "ON | " + std + " | " + band + " " + freq + "MHz | " + linkMbps + "Mbps" + mlo;
        } catch (Throwable t) {
            return "err(" + t.getClass().getSimpleName() + ")";
        }
    }

    private static String wifiStandardName(int std) {
        switch (std) {
            case 4: return "Wi-Fi 4(11n)";
            case 5: return "Wi-Fi 5(11ac)";
            case 6: return "Wi-Fi 6(11ax)";
            case 8: return "Wi-Fi 7(11be)";
            default: return "std=" + std;
        }
    }

    private static String describeNetwork(Context app) {
        StringBuilder sb = new StringBuilder();
        try {
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            if (cm != null) {
                boolean hasWifi = false;
                boolean hasCell = false;
                boolean hasVpn = false;
                Network[] nets = cm.getAllNetworks();
                for (Network n : nets) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                    if (caps == null) {
                        continue;
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) hasWifi = true;
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) hasCell = true;
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) hasVpn = true;
                }
                sb.append("transports=[");
                if (hasWifi) sb.append("WIFI ");
                if (hasCell) sb.append("CELLULAR ");
                if (hasVpn) sb.append("VPN ");
                if (sb.charAt(sb.length() - 1) == ' ') sb.setLength(sb.length() - 1);
                sb.append(']');
                if (hasWifi && hasCell) {
                    sb.append(" (双通道/WLAN+蜂窝活跃)");
                }
            }
        } catch (Throwable ignored) {
        }
        String cellType = readProp("gsm.network.type");
        if (!cellType.isEmpty() && !"-".equals(cellType)) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append("cell=").append(cellType);
        }
        return sb.length() > 0 ? sb.toString() : "unknown";
    }

    private static String probeRootRadioAndDriver() {
        String cmd = "echo -n '射频拓扑: '; "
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
                + "}' ; echo ''; "
                + "echo -n '驱动参数: '; "
                + "for p in passthru_sta_coexist passthru_coex_modem_mode passthru_fwtype passthru_awdl_dp_tx; do "
                + "  v=$(cat /sys/module/qca_cld3_peach_v2/parameters/$p 2>/dev/null || echo -); "
                + "  echo -n \"$p=$v \"; "
                + "done; echo ''; "
                + "echo -n '原厂模块: '; "
                + "ls /vendor/lib/modules/qca_cld3*.ko /vendor_dlkm/lib/modules/qca_cld3*.ko 2>/dev/null | tr '\\n' ' '; echo ''; "
                + "DM=$(dmesg 2>/dev/null | grep -E 'OPAIRSHARE|wonder_probe|wonder:|qca_cld3_peach' | grep -vE 'OPAIRSHAREBRIDGE(SEND|COMP)' | tail -n 20); "
                + "if [ -n \"$DM\" ]; then echo '驱动内核日志(dmesg):'; echo \"$DM\"; fi";
        com.oshare.airdrop.net.Su.Result r = com.oshare.airdrop.net.Su.sh(cmd, 2_500);
        if (!r.ok()) {
            return "Root 探测: 失败 (su=" + com.oshare.airdrop.net.Su.suBinary()
                    + ", started=" + r.started + ", timedOut=" + r.timedOut
                    + ", exit=" + r.exit
                    + (r.error.isEmpty() ? "" : ", err=" + r.error) + ")\n";
        }
        return r.output.trim() + "\n";
    }

    private static String appVersion(Context app) {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            return pi.versionName + " (" + pi.getLongVersionCode() + ")";
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String safeUname() {
        try {
            return Os.uname().release;
        } catch (Throwable ignored) {
            return System.getProperty("os.version", "unknown");
        }
    }

    private static long safePageSize() {
        try {
            return Os.sysconf(OsConstants._SC_PAGESIZE);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String readProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            String s = val instanceof String ? ((String) val).trim() : "";
            return s.isEmpty() ? "-" : s;
        } catch (Throwable ignored) {
            return "-";
        }
    }

    static File[] listLogFiles(Context ctx) {
        File dir = logDir(ctx);
        File[] files = dir.listFiles((d, name) -> name.startsWith("airdrop-") && name.endsWith(".log"));
        if (files == null || files.length == 0) {
            return new File[0];
        }
        Arrays.sort(files, Comparator.comparing(File::getName));
        return files;
    }

    static Uri writeToMediaStore(ContentResolver resolver, String name, String mimeType, byte[] bytes)
            throws IOException {
        Uri existing = findExistingExport(resolver, name);
        if (existing != null) {
            try (OutputStream out = resolver.openOutputStream(existing, "wt")) {
                if (out != null) {
                    out.write(bytes);
                    return existing;
                }
            } catch (IOException | RuntimeException ignored) {
                // 旧记录失效则重建。
            }
        }
        ContentValues row = new ContentValues();
        row.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        if (mimeType != null && !mimeType.isEmpty()) {
            row.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
        }
        row.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER + "/");
        row.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri uri = resolver.insert(collection, row);
        if (uri == null) {
            throw new IOException("MediaStore.insert returned null for " + name);
        }
        try (OutputStream out = resolver.openOutputStream(uri, "w")) {
            if (out == null) {
                throw new IOException("no stream for " + uri);
            }
            out.write(bytes);
        } catch (IOException | RuntimeException failed) {
            try {
                resolver.delete(uri, null, null);
            } catch (RuntimeException ignored) {
                // ignore
            }
            throw failed;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, done, null, null);
        return uri;
    }

    private static Uri findExistingExport(ContentResolver resolver, String name) {
        Uri collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] columns = {MediaStore.MediaColumns._ID};
        String where = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        String[] args = {FOLDER + "/", name};
        try (Cursor cursor = resolver.query(collection, columns, where, args, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                return ContentUris.withAppendedId(collection, cursor.getLong(0));
            }
        } catch (RuntimeException ignored) {
            // ignore
        }
        return null;
    }

    static byte[] readAll(File file) throws IOException {
        long len = file.length();
        if (len <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[(int) Math.min(len, 16L * 1024 * 1024)];
        try (FileInputStream in = new FileInputStream(file)) {
            int offset = 0;
            while (offset < out.length) {
                int n = in.read(out, offset, out.length - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            return offset == out.length ? out : Arrays.copyOf(out, offset);
        }
    }

    private static byte[] readTail(File file, int maxBytes) {
        try (FileInputStream in = new FileInputStream(file)) {
            long len = file.length();
            if (len <= 0) {
                return new byte[0];
            }
            long skip = Math.max(0, len - maxBytes);
            if (skip > 0) {
                long skipped = in.skip(skip);
                while (skipped < skip) {
                    long step = in.skip(skip - skipped);
                    if (step <= 0) {
                        break;
                    }
                    skipped += step;
                }
            }
            int toRead = (int) Math.min(len, maxBytes);
            byte[] buf = new byte[toRead];
            int offset = 0;
            while (offset < toRead) {
                int n = in.read(buf, offset, toRead - offset);
                if (n < 0) {
                    break;
                }
                offset += n;
            }
            // 若从中间截断，对齐到下一行开头避免半个 UTF-8 字符。
            int start = 0;
            if (skip > 0) {
                while (start < offset && buf[start] != '\n') {
                    start++;
                }
                if (start < offset) {
                    start++;
                }
            }
            return Arrays.copyOfRange(buf, start, offset);
        } catch (IOException ignored) {
            return new byte[0];
        }
    }

    private static long parseLogDateMs(String fileName, long fallback) {
        try {
            // airdrop-yyyy-MM-dd.log
            String datePart = fileName.substring("airdrop-".length(), fileName.length() - ".log".length());
            Date parsed = new SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(datePart);
            return parsed != null ? parsed.getTime() : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String stamp() {
        return new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    private static char letter(String level) {
        if (level == null || level.isEmpty()) {
            return 'I';
        }
        return Character.toUpperCase(level.charAt(0));
    }
}
