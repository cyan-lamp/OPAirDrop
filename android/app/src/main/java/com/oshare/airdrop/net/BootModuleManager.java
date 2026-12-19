package com.oshare.airdrop.net;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.BuildConfig;
import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.SettingsScreen;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.ui.SettingsFile;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 「开机自动加载驱动」严格硬件/内核校验与零挂载点 Root 模块管理器。
 *
 * <p># 为什么采用零挂载点标准模块（{@code service.sh}）而非覆盖 {@code /vendor_dlkm}
 *
 * <p>实测 SM8750 设备上 {@code vendor.modprobe} 在 {@code on early-init} 阶段即加载原厂
 * {@code mac80211.ko} 与 {@code qca_cld3_peach_v2.ko}，远早于 {@code /data} 解密及
 * {@code post-fs-data}（Magisk / KernelSU / APatch 及 Meta 模块挂载阶段）。因此覆盖
 * {@code /vendor_dlkm} 既无法抢在首次加载前生效，还会引入额外挂载点并干扰手动「卸载」恢复原厂驱动。
 *
 * <p>改为在 {@code /data/adb/modules/opairdrop_boot/} 下部署仅含 {@code module.prop}、
 * {@code service.sh} 与 {@code payload/} 的无分区标准模块：
 * <ul>
 *   <li>零系统分区修改、零 OverlayFS / Magic Mount 挂载痕迹，对隐藏检测完全透明；</li>
 *   <li>原生通吃 Magisk / KernelSU / KernelSU Next / SukiSU Ultra / APatch，不依赖特定 Meta 模块；</li>
 *   <li>{@code payload/} 位于未加密的 {@code /data/adb}，开机 {@code late_start} 阶段（解锁前）即可完成加载；</li>
 *   <li>开启前与每次开机前均做三重严格校验（处理器 + 内核版本 + Wi-Fi 芯片），OTA 换内核自动禁用防断网；</li>
 *   <li>无持久化 Root 管理器时自动降级为 {@link BootDriverJob} 解锁后静默加载。</li>
 * </ul>
 */
public final class BootModuleManager {
    private static final String TAG = "OPAirDrop";
    public static final String MODULE_ID = "opairdrop_boot";
    public static final String MODULE_DIR = "/data/adb/modules/" + MODULE_ID;
    private static final String PAYLOAD_DIR = MODULE_DIR + "/payload";
    private static final Pattern KERNEL_PATTERN = Pattern.compile("^6\\.12\\.\\d+-android16(?:[-.].*)?$");
    private static final AtomicBoolean ADOPT_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean SYNC_IN_FLIGHT = new AtomicBoolean(false);
    private static final CopyOnWriteArrayList<Runnable> RECEIPT_LISTENERS = new CopyOnWriteArrayList<>();

    private BootModuleManager() {}

    /** 注册开机模块接管完成后的状态监听（例如 MainActivity 刷新「内核驱动」状态）。 */
    public static void addReceiptListener(Runnable listener) {
        if (listener != null) {
            RECEIPT_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeReceiptListener(Runnable listener) {
        if (listener != null) {
            RECEIPT_LISTENERS.remove(listener);
        }
    }

    static void notifyReceiptListeners() {
        for (Runnable r : RECEIPT_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    static boolean tryBeginAdopt() {
        if (ADOPT_IN_FLIGHT.compareAndSet(false, true)) {
            notifyReceiptListeners();
            return true;
        }
        return false;
    }

    static void endAdopt() {
        ADOPT_IN_FLIGHT.set(false);
    }

    /** 开机模块快速接管（补拉 awdld 与同步回执）是否正在进行中。 */
    public static boolean isAdopting() {
        return ADOPT_IN_FLIGHT.get();
    }

    /** 开机自动加载的执行通道。 */
    public enum Mode {
        /** 持久化 Root 管理器模块（/data/adb/modules/opairdrop_boot/service.sh）。 */
        MODULE,
        /** 无标准模块管理器时的应用广播兜底（BootReceiver + BootDriverJob）。 */
        JOB_FALLBACK,
        /** 无有效 Root 权限，无法启用。 */
        NO_ROOT
    }

    /** 环境与硬件三重校验快照。 */
    public static final class CheckResult {
        public final boolean rootGranted;
        public final Mode mode;
        public final String rootManagerHint;
        public final String platform;
        public final String socModel;
        public final String kernelRelease;
        public final String wifiChipDetail;
        public final boolean platformOk;
        public final boolean kernelOk;
        public final boolean wifiChipOk;

        public CheckResult(boolean rootGranted, Mode mode, String rootManagerHint,
                           String platform, String socModel, String kernelRelease,
                           String wifiChipDetail, boolean platformOk, boolean kernelOk,
                           boolean wifiChipOk) {
            this.rootGranted = rootGranted;
            this.mode = mode;
            this.rootManagerHint = rootManagerHint;
            this.platform = platform;
            this.socModel = socModel;
            this.kernelRelease = kernelRelease;
            this.wifiChipDetail = wifiChipDetail;
            this.platformOk = platformOk;
            this.kernelOk = kernelOk;
            this.wifiChipOk = wifiChipOk;
        }

        public boolean eligible() {
            return rootGranted && platformOk && kernelOk && wifiChipOk;
        }

        /** 面向用户的多行校验失败说明。 */
        public String failureMessage() {
            if (!rootGranted) {
                return L10n.tr(
                        "未检测到有效的 Root 授权，请先在 Root 管理器中授予本应用权限。",
                        "未偵測到有效的 Root 授權，請先在 Root 管理器中授予本應用權限。",
                        "No valid Root permission detected. Grant Root access in your manager first.",
                        "有効な Root 権限が検出されません。先に Root マネージャで権限を付与してください。",
                        "유효한 Root 권한이 감지되지 않았습니다. 먼저 Root 관리자에서 권한을 허용해 주세요.");
            }
            List<String> reasons = new ArrayList<>();
            if (!platformOk) {
                String actual = !socModel.isEmpty() ? socModel : (platform.isEmpty() ? "unknown" : platform);
                reasons.add(L10n.fmt(
                        "• 处理器平台不匹配：需要 SM8850 / canoe，当前为 %s",
                        "• 處理器平台不符：需要 SM8850 / canoe，目前為 %s",
                        "• Unsupported SoC: requires SM8850 / canoe, got %s",
                        "• 非対応 SoC：SM8850 / canoe が必要です（現在：%s）",
                        "• 지원되지 않는 SoC: SM8850 / canoe 필요(현재: %s)",
                        actual));
            }
            if (!kernelOk) {
                String actual = kernelRelease.isEmpty() ? "unknown" : kernelRelease;
                reasons.add(L10n.fmt(
                        "• 内核版本不匹配：需要 6.12.x-android16，当前为 %s",
                        "• 核心版本不符：需要 6.12.x-android16，目前為 %s",
                        "• Unsupported kernel: requires 6.12.x-android16, got %s",
                        "• 非対応カーネル：6.12.x-android16 が必要です（現在：%s）",
                        "• 지원되지 않는 커널: 6.12.x-android16 필요(현재: %s)",
                        actual));
            }
            if (!wifiChipOk) {
                String actual = wifiChipDetail.isEmpty() ? "unknown" : wifiChipDetail;
                reasons.add(L10n.fmt(
                        "• Wi-Fi 芯片不匹配：需要 WCN7851 (peach_v2)，当前为 %s",
                        "• Wi-Fi 晶片不符：需要 WCN7851 (peach_v2)，目前為 %s",
                        "• Unsupported Wi-Fi chip: requires WCN7851 (peach_v2), got %s",
                        "• 非対応 Wi-Fi チップ：WCN7851 (peach_v2) が必要です（現在：%s）",
                        "• 지원되지 않는 Wi-Fi 칩: WCN7851 (peach_v2) 필요(현재: %s)",
                        actual));
            }
            StringBuilder sb = new StringBuilder();
            sb.append(L10n.tr(
                    "当前设备未通过开机自动加载安全校验，已阻止开启：\n\n",
                    "目前裝置未通過開機自動載入安全校驗，已阻止開啟：\n\n",
                    "This device did not pass the boot auto-load safety check:\n\n",
                    "このデバイスは起動時自動読込の安全チェックを通過できませんでした：\n\n",
                    "현재 기기가 부팅 자동 로드 안전 검사를 통과하지 못했습니다:\n\n"));
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(reasons.get(i));
            }
            return sb.toString();
        }
    }

    /** 开启/同步操作结果。 */
    public static final class ActionResult {
        public final boolean ok;
        public final Mode mode;
        public final String message;

        public ActionResult(boolean ok, Mode mode, String message) {
            this.ok = ok;
            this.mode = mode;
            this.message = message;
        }
    }

    /** 校验处理器是否为 SM8850 / canoe。 */
    static boolean isSupportedPlatform(String platform, String socName, String socModel) {
        String p = norm(platform);
        String sn = norm(socName);
        String sm = norm(socModel);
        return "canoe".equals(p) || "canoe".equals(sn) || "sm8850".equals(sm) || sm.startsWith("sm8850");
    }

    /** 校验内核版本是否满足 6.12.x-android16。 */
    static boolean isSupportedKernel(String unameRelease) {
        if (unameRelease == null) {
            return false;
        }
        return KERNEL_PATTERN.matcher(unameRelease.trim()).matches();
    }

    /**
     * 校验 Wi-Fi 芯片是否为 WCN7851（Qualcomm PCI 0x17cb:0x110e，或 cnss-peach 平台设备 +
     * 原厂 qca_cld3_peach_v2.ko 存在）。
     */
    static boolean isSupportedWifiChip(boolean pciWcn7851, boolean cnssPeachNode, boolean stockPeachV2Ko) {
        if (pciWcn7851) {
            return true;
        }
        return cnssPeachNode && stockPeachV2Ko;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    /** 执行一次完整的硬件、内核与 Root 管理器探测。必须在后台线程调用。 */
    public static CheckResult checkEligibility() {
        Su.resetSuCache();
        String probeCmd =
                "if [ \"$(id -u)\" != \"0\" ]; then echo ROOT=0; exit 0; fi\n"
                + "echo ROOT=1\n"
                + "echo PLATFORM=$(getprop ro.board.platform)\n"
                + "echo SOC_NAME=$(getprop ro.vendor.qti.soc_name)\n"
                + "echo SOC_MODEL=$(getprop ro.soc.model)\n"
                + "echo UNAME=$(uname -r)\n"
                + "PCI_HIT=0\n"
                + "PCI_DESC=\n"
                + "for p in /sys/bus/pci/devices/*; do\n"
                + "  [ -f \"$p/vendor\" ] && [ -f \"$p/device\" ] || continue\n"
                + "  v=$(cat \"$p/vendor\" 2>/dev/null)\n"
                + "  d=$(cat \"$p/device\" 2>/dev/null)\n"
                + "  if [ \"$v\" = \"0x17cb\" ] && [ \"$d\" = \"0x110e\" ]; then\n"
                + "    PCI_HIT=1; PCI_DESC=\"WCN7851 ($v:$d)\"; break\n"
                + "  fi\n"
                + "done\n"
                + "echo PCI_WCN7851=$PCI_HIT\n"
                + "PEACH_NODE=0\n"
                + "ls -d /sys/bus/platform/devices/*cnss-peach* >/dev/null 2>&1 && PEACH_NODE=1\n"
                + "echo CNSS_PEACH=$PEACH_NODE\n"
                + "STOCK_KO=0\n"
                + "if [ -f /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko ] || [ -f /vendor/lib/modules/qca_cld3_peach_v2.ko ]; then STOCK_KO=1; fi\n"
                + "echo STOCK_PEACH_V2=$STOCK_KO\n"
                + "echo WIFI_DESC=${PCI_DESC:-cnss_peach=$PEACH_NODE,stock_ko=$STOCK_KO}\n"
                + "MGR=\n"
                + "if [ -d /data/adb/modules ]; then\n"
                + "  if [ -x /data/adb/apd ] || [ -d /data/adb/ap ]; then MGR=APatch\n"
                + "  elif [ -x /data/adb/ksud ] || [ -d /data/adb/ksu ]; then MGR=KernelSU\n"
                + "  elif command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then MGR=Magisk\n"
                + "  else MGR=ModuleMgr\n"
                + "  fi\n"
                + "fi\n"
                + "echo ROOT_MGR=$MGR\n";

        Su.Result res = Su.sh(probeCmd, 8_000L);
        if (!res.ok()) {
            return new CheckResult(false, Mode.NO_ROOT, "", "", "", "", "", false, false, false);
        }
        boolean root = false;
        String platform = "";
        String socName = "";
        String socModel = "";
        String uname = "";
        boolean pciWcn7851 = false;
        boolean cnssPeach = false;
        boolean stockPeachV2 = false;
        String wifiDesc = "";
        String rootMgr = "";
        for (String raw : res.output.split("\n")) {
            String line = raw.trim();
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String k = line.substring(0, eq);
            String v = line.substring(eq + 1).trim();
            switch (k) {
                case "ROOT":
                    root = "1".equals(v);
                    break;
                case "PLATFORM":
                    platform = v;
                    break;
                case "SOC_NAME":
                    socName = v;
                    break;
                case "SOC_MODEL":
                    socModel = v;
                    break;
                case "UNAME":
                    uname = v;
                    break;
                case "PCI_WCN7851":
                    pciWcn7851 = "1".equals(v);
                    break;
                case "CNSS_PEACH":
                    cnssPeach = "1".equals(v);
                    break;
                case "STOCK_PEACH_V2":
                    stockPeachV2 = "1".equals(v);
                    break;
                case "WIFI_DESC":
                    wifiDesc = v;
                    break;
                case "ROOT_MGR":
                    rootMgr = v;
                    break;
                default:
                    break;
            }
        }
        if (!root) {
            return new CheckResult(false, Mode.NO_ROOT, "", platform, socModel, uname, wifiDesc, false, false, false);
        }
        boolean platformOk = isSupportedPlatform(platform, socName, socModel);
        boolean kernelOk = isSupportedKernel(uname);
        boolean wifiOk = isSupportedWifiChip(pciWcn7851, cnssPeach, stockPeachV2);
        Mode mode = rootMgr.isEmpty() ? Mode.JOB_FALLBACK : Mode.MODULE;
        return new CheckResult(true, mode, rootMgr, platform, socModel, uname, wifiDesc, platformOk, kernelOk, wifiOk);
    }

    /**
     * 开启「开机自动加载驱动」：先做硬件/内核校验，通过后根据是否具备持久化 Root 管理器部署模块或启用广播兜底。
     * 必须在后台线程调用。
     */
    public static ActionResult enableWithCheck(Context context) {
        Context app = context.getApplicationContext();
        CheckResult check = checkEligibility();
        Log.i(TAG, "boot-module| check root=" + check.rootGranted + " mode=" + check.mode
                + " mgr=" + check.rootManagerHint + " platform=" + check.platform
                + "/" + check.socModel + " uname=" + check.kernelRelease
                + " wifi=" + check.wifiChipDetail + " ok=" + check.eligible());
        if (!check.eligible()) {
            return new ActionResult(false, check.mode, check.failureMessage());
        }
        if (check.mode == Mode.MODULE) {
            String err = installOrSyncModule(app);
            if (err != null) {
                Log.w(TAG, "boot-module| install failed, falling back to job mode: " + err);
                BootDriver.setMode(app, BootDriver.MODE_JOB);
                BootDriver.setEnabled(app, true);
                return new ActionResult(true, Mode.JOB_FALLBACK, L10n.fmt(
                        "模块写入失败（%s），已自动切换为解锁后后台静默加载模式",
                        "模組寫入失敗（%s），已自動切換為解鎖後背景靜默載入模式",
                        "Module deploy failed (%s); fell back to post-unlock background boot",
                        "モジュール配置に失敗したため（%s）、ロック解除後の自動読込にフォールバックしました",
                        "모듈 배포 실패(%s)로 잠금 해제 후 자동 로드 모드로 전환되었습니다",
                        err));
            }
            BootDriver.setMode(app, BootDriver.MODE_MODULE);
            BootDriver.setEnabled(app, true);
            return new ActionResult(true, Mode.MODULE, L10n.tr(
                    "已部署零挂载开机模块，下次重启将自动校验并静默加载驱动",
                    "已部署零掛載開機模組，下次重啟將自動校驗並靜默載入驅動",
                    "Zero-mount boot module installed; driver will auto-verify and load on reboot",
                    "ゼロマウント起動モジュールを配置しました。次回再起動時に自動検証・読込されます",
                    "제로 마운트 부팅 모듈이 배포되었습니다. 다음 재부팅 시 자동 검증 및 로드됩니다"));
        }
        // 无标准 /data/adb/modules 管理器（如临时 Root 或非标准 Root）：启用应用广播兜底并清理可能残留的旧模块。
        removeModule();
        BootDriver.setMode(app, BootDriver.MODE_JOB);
        BootDriver.setEnabled(app, true);
        return new ActionResult(true, Mode.JOB_FALLBACK, L10n.tr(
                "未检测到持久化 Root 模块管理器，已启用解锁后后台静默加载模式",
                "未偵測到持久化 Root 模組管理器，已啟用解鎖後背景靜默載入模式",
                "No persistent Root module manager found; enabled post-unlock background boot mode",
                "永続 Root モジュールマネージャが見つからないため、ロック解除後のバックグラウンド読込を有効にしました",
                "영구 Root 모듈 관리자가 없어 잠금 해제 후 백그라운드 로드 모드를 활성화했습니다"));
    }

    /** 关闭「开机自动加载驱动」并清理模块目录。必须在后台线程调用。 */
    public static void disable(Context context) {
        Context app = context.getApplicationContext();
        BootDriver.setEnabled(app, false);
        BootDriver.setMode(app, BootDriver.MODE_JOB);
        removeModule();
    }

    /** 应用启动或覆盖升级（MY_PACKAGE_REPLACED）时，若开启了开机自启则同步模块载荷；老版本残留的 job 模式自动尝试升级为零挂载模块。 */
    public static void syncIfNeededAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!BootDriver.enabled(app)) {
            return;
        }
        if (!BootDriver.isModuleMode(app)) {
            if (BootDriver.moduleMigrateCheckedVersion(app) == BuildConfig.VERSION_CODE) {
                return;
            }
            com.oshare.airdrop.AppExecutors.io().execute(() -> {
                try {
                    CheckResult check = checkEligibility();
                    if (!check.rootGranted) {
                        return;
                    }
                    BootDriver.markModuleMigrateChecked(app, BuildConfig.VERSION_CODE);
                    if (!check.eligible() || check.mode != Mode.MODULE) {
                        Log.i(TAG, "boot-module| keep job mode after check (mode=" + check.mode
                                + ", ok=" + check.eligible() + ")");
                        return;
                    }
                    String err = installOrSyncModule(app);
                    if (err != null) {
                        Log.w(TAG, "boot-module| auto-migrate from job mode failed: " + err);
                        return;
                    }
                    BootDriver.setMode(app, BootDriver.MODE_MODULE);
                    Log.i(TAG, "boot-module| migrated legacy job mode to zero-mount module (v"
                            + BuildConfig.VERSION_NAME + ")");
                } catch (Throwable t) {
                    Log.w(TAG, "boot-module| auto-migrate error", t);
                }
            });
            return;
        }
        if (!SYNC_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            try {
                if (!needsModuleSync(app)) {
                    return;
                }
                Log.i(TAG, "boot-module| APK updated or payload changed, syncing boot module payload");
                String err = installOrSyncModule(app);
                if (err != null) {
                    Log.w(TAG, "boot-module| sync failed: " + err);
                } else {
                    Log.i(TAG, "boot-module| sync completed (v" + BuildConfig.VERSION_NAME + ")");
                }
            } catch (Throwable t) {
                Log.w(TAG, "boot-module| sync error", t);
            } finally {
                SYNC_IN_FLIGHT.set(false);
            }
        });
    }

    /**
     * 进程冷启（打开 App、下拉磁贴或分享呼起）时，兜底接管开机模块已装载的驱动，避免 ColorOS 拦截
     * {@code ACTION_BOOT_COMPLETED} 导致首页停留在「本次未装」或遗留未休眠接口。
     *
     * <p>模块 {@code service.sh} 在解锁前（FBE 加密期）已完成 4 颗驱动换装并休眠，此时回执为
     * {@code stack partial ... daemon=none}；本方法先同步模块回执与状态标记，再走
     * {@code awdl-stack.sh boot} 的 {@code ADOPTED_BOOT_MODULE_STATE} 快路径（不关 Wi-Fi、
     * 不卸装驱动，约 1.5s 补拉 {@code awdld} 并写 {@code stack up}），随即交由
     * {@link AwdlPower#evaluate} 立即按需休眠释放锁，并刷新首页与磁贴。
     */
    public static void adoptOrBringUpOnStartAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!BootDriver.enabled(app) || BootDriver.uninstalled(app)) {
            return;
        }
        StackState.State cur = StackState.read(app.getFilesDir());
        if (cur.up()) {
            return;
        }
        if (!tryBeginAdopt()) {
            return;
        }
        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            boolean shouldNotify = true;
            try {
                if (!BootDriver.enabled(app) || BootDriver.uninstalled(app) || DriverSetup.running()) {
                    return;
                }
                if (!BootDriver.isModuleMode(app)) {
                    // job 模式下若系统吞掉了开机广播，首次打开应用时补调度一次兜底加载。
                    if (StackState.read(app.getFilesDir()).stale()) {
                        Log.i(TAG, "boot-module| job mode stale receipt on cold start; scheduling BootDriverJob");
                        BootDriver.schedule(app);
                    }
                    return;
                }
                boolean synced = syncReceiptFromModule(app);
                Log.i(TAG, "boot-module| start-adopt receipt sync=" + synced);
                StackState.State afterSync = StackState.read(app.getFilesDir());
                if (!synced && !afterSync.up()) {
                    // 用户刚开机就提前解锁打开 App 时，service.sh 可能仍在后台执行换驱动（约 15–25s）。
                    // 保持 ADOPT_IN_FLIGHT=true（界面稳住「启动中」不闪「本次未装」），等它写完回执再接管。
                    boolean waited = waitForBootModuleIfRunning(app);
                    if (waited) {
                        synced = syncReceiptFromModule(app);
                        afterSync = StackState.read(app.getFilesDir());
                        Log.i(TAG, "boot-module| post-wait receipt sync=" + synced
                                + " standing=" + afterSync.standing());
                    }
                }
                if (afterSync.up()) {
                    BootDriver.setUninstalled(app, false);
                    AwdlPower.evaluate(app);
                    return;
                }
                if (!synced) {
                    return;
                }
                // 本次开机模块已换好 4 颗内核驱动（FBE 解锁前写的是 stack partial / daemon=none），
                // 走快速接管补拉 awdld 与 awdltun0（不触碰 Wi-Fi 与内核模块），完成后按需休眠。
                String name = readPeerName(app);
                Log.i(TAG, "boot-module| adopting pre-loaded boot drivers via fast boot");
                DriverSetup.Result result = DriverSetup.boot(app, name);
                Log.i(TAG, "boot-module| fast adopt finished code=" + result.code()
                        + " standing=" + result.state().standing());
                if (result.code() == 0 && result.state().up()) {
                    BootDriver.setUninstalled(app, false);
                    AwdlPower.evaluate(app);
                }
            } catch (Throwable t) {
                Log.w(TAG, "boot-module| start-adopt error", t);
            } finally {
                // 必须先清掉 ADOPT_IN_FLIGHT 再通知 UI 重画，确保 FeaturePage 读到 isAdopting()==false。
                endAdopt();
                if (shouldNotify) {
                    AirdropTile.refresh(app);
                    notifyReceiptListeners();
                }
            }
        });
    }

    /**
     * 若开机模块的 {@code service.sh} 当前仍在执行（尚未在 {@code boot.log} 写出结束行，
     * 或持有 {@code boot-running} 锁），轮询等待其完成（最多 30 秒），避免提前解锁进 App
     * 时误判为「本次未装」或与 {@code service.sh} 撞车重复装驱动。
     */
    static boolean waitForBootModuleIfRunning(Context app) {
        if (android.os.SystemClock.elapsedRealtime() > 90_000L) {
            return false;
        }
        String checkCmd =
                "MOD=" + quote(MODULE_DIR) + "\n"
                + "[ -f \"$MOD/service.sh\" ] && [ ! -e \"$MOD/disable\" ] || { echo BUSY=0; exit 0; }\n"
                + "if [ -f \"$MOD/payload/state/boot-running\" ]; then echo BUSY=1; exit 0; fi\n"
                + "if [ -f \"$MOD/boot.log\" ]; then\n"
                + "  if grep -qE ' (done|already up|guard mismatch|cmd wifi unavailable|payload missing)$' \"$MOD/boot.log\" 2>/dev/null; then\n"
                + "    echo BUSY=0; exit 0\n"
                + "  fi\n"
                + "  echo BUSY=1; exit 0\n"
                + "fi\n"
                + "echo BUSY=1\n";
        boolean waited = false;
        for (int i = 0; i < 30; i++) {
            if (StackState.read(app.getFilesDir()).up()) {
                return true;
            }
            Su.Result r = Su.sh(checkCmd, 3_000L);
            if (!r.ok() || !r.output.contains("BUSY=1")) {
                return waited;
            }
            if (!waited) {
                Log.i(TAG, "boot-module| service.sh still running; waiting for boot completion");
                waited = true;
            }
            try {
                Thread.sleep(1_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return waited;
            }
        }
        return waited;
    }

    private static String readPeerName(Context app) {
        try {
            SettingsScreen screen = SettingsScreen.open(SettingsFile.of(app).toPath());
            SettingsScreen.Setting setting = screen.setting("device.name");
            return setting == null ? "" : setting.value().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 检查开机模块是否已由 service.sh 成功拉起并同步回执与驱动状态标记到应用目录，避免解锁后重复拆装驱动。 */
    public static boolean syncReceiptFromModule(Context context) {
        Context app = context.getApplicationContext();
        String filesDir = app.getFilesDir().getAbsolutePath();
        String appStateDir = new File(DriverSetup.dir(app), "state").getAbsolutePath();
        String pkg = app.getPackageName();
        String cmd =
                "MOD=" + quote(MODULE_DIR) + "\n"
                + "MOD_STATE=\"$MOD/payload/state\"\n"
                + "APP_STATE=" + quote(appStateDir) + "\n"
                + "ST=\"$MOD_STATE/stack-state\"\n"
                + "FP=\"$MOD_STATE/stack-ko-sha\"\n"
                + "CUR_BOOT_FULL=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)\n"
                + "CUR_BOOT=$(printf '%s' \"$CUR_BOOT_FULL\" | cut -d- -f1)\n"
                + "if [ -n \"$CUR_BOOT_FULL\" ] && [ -f \"$MOD_STATE/stack-boot\" ] && [ \"$(cat \"$MOD_STATE/stack-boot\" 2>/dev/null)\" = \"$CUR_BOOT_FULL\" ]; then\n"
                + "  mkdir -p \"$APP_STATE\" && chmod 700 \"$APP_STATE\" 2>/dev/null || true\n"
                + "  for m in stack-boot mac-swapped qca-swapped provider-added stock-mac-path stock-qca-path stack-ko-sha stack-sleeping wifi-before; do\n"
                + "    [ -f \"$MOD_STATE/$m\" ] && cp -f \"$MOD_STATE/$m\" \"$APP_STATE/$m\" 2>/dev/null || true\n"
                + "  done\n"
                + "fi\n"
                + "[ -f \"$ST\" ] || exit 1\n"
                + "LINE=$(cat \"$ST\" 2>/dev/null)\n"
                + "case \"$LINE\" in\n"
                + "  *\"boot=$CUR_BOOT\"*) ;;\n"
                + "  *) exit 2 ;;\n"
                + "esac\n"
                + "UID_APP=$(stat -c '%u:%g' " + quote(filesDir) + " 2>/dev/null)\n"
                + "cp -f \"$ST\" " + quote(filesDir + "/stack-state") + "\n"
                + "[ -f \"$FP\" ] && cp -f \"$FP\" " + quote(filesDir + "/stack-ko-sha") + " || true\n"
                + "if [ -n \"$UID_APP\" ]; then\n"
                + "  chown \"$UID_APP\" " + quote(filesDir + "/stack-state") + " " + quote(filesDir + "/stack-ko-sha") + " 2>/dev/null || true\n"
                + "fi\n"
                + "chmod 0644 " + quote(filesDir + "/stack-state") + " " + quote(filesDir + "/stack-ko-sha") + " 2>/dev/null || true\n"
                + "echo SYNCED=$pkg\n".replace("$pkg", pkg);
        Su.Result r = Su.sh(cmd, 5_000L);
        return r.ok() && r.output.contains("SYNCED=");
    }

    static String buildNeedsSyncCommand(int versionCode, String bundledManifestSha256) {
        StringBuilder sb = new StringBuilder();
        sb.append("MOD=").append(quote(MODULE_DIR)).append("\n");
        sb.append("[ -d \"$MOD\" ] && [ -f \"$MOD/service.sh\" ] && [ -f \"$MOD/payload/SHA256SUMS\" ] || { echo NEED=1; exit 0; }\n");
        sb.append("for f in awdl-stack.sh awdld wonder-ven qca_cld3_peach_v2.ko mac80211.ko opairshare_wonder_provider.ko wonder.ko; do\n");
        sb.append("  [ -f \"$MOD/payload/$f\" ] || { echo NEED=1; exit 0; }\n");
        sb.append("done\n");
        sb.append("VC=$(sed -n 's/^versionCode=//p' \"$MOD/module.prop\" 2>/dev/null | head -n 1)\n");
        sb.append("if [ \"$VC\" != \"").append(versionCode).append("\" ]; then echo NEED=1; exit 0; fi\n");
        sb.append("if ! grep -q 'sleep rc=' \"$MOD/service.sh\" 2>/dev/null; then echo NEED=1; exit 0; fi\n");
        if (bundledManifestSha256 != null && !bundledManifestSha256.isEmpty()) {
            sb.append("MOD_SUM=$(sha256sum \"$MOD/payload/SHA256SUMS\" 2>/dev/null | cut -d' ' -f1)\n");
            sb.append("if [ \"$MOD_SUM\" != ").append(quote(bundledManifestSha256)).append(" ]; then echo NEED=1; exit 0; fi\n");
        }
        sb.append("echo NEED=0\n");
        return sb.toString();
    }

    private static boolean needsModuleSync(Context app) {
        String bundledSum = DriverSetup.bundledManifestSha256(app);
        String checkCmd = buildNeedsSyncCommand(BuildConfig.VERSION_CODE, bundledSum);
        Su.Result r = Su.sh(checkCmd, 5_000L);
        return !r.ok() || r.output.contains("NEED=1");
    }

    private static String installOrSyncModule(Context app) {
        File local = DriverSetup.dir(app);
        try {
            DriverSetup.unpack(app, local);
            KoCrcSync.syncIfNeeded(app, local, DriverSetup.bundledQcaSha(app));
            // DriverSetup.unpack 已同步落盘 SHA256SUMS，这里兜底确保清单文件存在。
            File manifestFile = new File(local, "SHA256SUMS");
            if (!manifestFile.isFile()) {
                try (InputStream in = app.getAssets().open("kernel/SHA256SUMS");
                     FileOutputStream out = new FileOutputStream(manifestFile)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                }
            }
        } catch (IOException e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
        String moduleProp = buildModuleProp();
        String serviceSh = buildServiceScript(app.getPackageName());
        String srcDir = local.getAbsolutePath();
        String cmd =
                "set -e\n"
                + "MOD=" + quote(MODULE_DIR) + "\n"
                + "PAY=" + quote(PAYLOAD_DIR) + "\n"
                + "SRC=" + quote(srcDir) + "\n"
                + "mkdir -p \"$PAY\"\n"
                + "rm -f \"$MOD/disable\" \"$MOD/remove\"\n"
                + "cat <<'OP_MODPROP_EOF' > \"$MOD/module.prop\"\n"
                + moduleProp + "\n"
                + "OP_MODPROP_EOF\n"
                + "cat <<'OP_SERVICESH_EOF' > \"$MOD/service.sh\"\n"
                + serviceSh + "\n"
                + "OP_SERVICESH_EOF\n"
                + "chmod 0644 \"$MOD/module.prop\"\n"
                + "chmod 0755 \"$MOD/service.sh\"\n"
                + "NEED_COPY=1\n"
                + "if [ -f \"$SRC/SHA256SUMS\" ] && [ -f \"$PAY/SHA256SUMS\" ] && cmp -s \"$SRC/SHA256SUMS\" \"$PAY/SHA256SUMS\" && cmp -s \"$SRC/qca_cld3_peach_v2.ko\" \"$PAY/qca_cld3_peach_v2.ko\"; then\n"
                + "  ALL_PRESENT=1\n"
                + "  for f in awdl-stack.sh awdld wonder-ven qca_cld3_peach_v2.ko mac80211.ko opairshare_wonder_provider.ko wonder.ko; do\n"
                + "    [ -f \"$PAY/$f\" ] || { ALL_PRESENT=0; break; }\n"
                + "  done\n"
                + "  [ \"$ALL_PRESENT\" = 1 ] && NEED_COPY=0\n"
                + "fi\n"
                + "if [ \"$NEED_COPY\" = 1 ]; then\n"
                + "  for f in awdl-stack.sh awdld wonder-ven qca_cld3_peach_v2.ko mac80211.ko opairshare_wonder_provider.ko wonder.ko SHA256SUMS; do\n"
                + "    [ -f \"$SRC/$f\" ] && cp -f \"$SRC/$f\" \"$PAY/$f\"\n"
                + "  done\n"
                + "  chmod 0755 \"$PAY/awdl-stack.sh\" \"$PAY/awdld\" \"$PAY/wonder-ven\" 2>/dev/null || true\n"
                + "  chmod 0644 \"$PAY\"/*.ko \"$PAY/SHA256SUMS\" 2>/dev/null || true\n"
                + "fi\n"
                + "echo MODULE_OK\n";
        Su.Result r = Su.sh(cmd, 25_000L);
        if (!r.ok() || !r.output.contains("MODULE_OK")) {
            return r.output.isEmpty() ? ("exit=" + r.exit) : r.firstLine();
        }
        return null;
    }

    public static void removeModule() {
        Su.sh("rm -rf " + quote(MODULE_DIR), 5_000L);
    }

    private static String buildModuleProp() {
        return "id=" + MODULE_ID + "\n"
                + "name=OPAirDrop Boot Driver\n"
                + "version=v" + BuildConfig.VERSION_NAME + "\n"
                + "versionCode=" + BuildConfig.VERSION_CODE + "\n"
                + "author=いいの\n"
                + "description=Zero-mount early boot driver loader for OPAirDrop (strict SM8850 + 6.12-android16 + WCN7851 guard; auto-disables on mismatch or app uninstall).";
    }

    static String buildServiceScript(String packageName) {
        return "#!/system/bin/sh\n"
                + "# APatch / KSU / Magisk 默认把 BusyBox 目录放在 PATH 最前面，其中的 runit `svc` 会遮蔽\n"
                + "# Android 系统 `/system/bin/svc`（导致 `svc wifi disable` 失败）。这里必须将系统目录置顶。\n"
                + "export PATH=\"/system/bin:/system/xbin:/vendor/bin:$PATH\"\n"
                + "MODDIR=${0%/*}\n"
                + "PAY=\"$MODDIR/payload\"\n"
                + "LOG=\"$MODDIR/boot.log\"\n"
                + "PKG=" + quote(packageName) + "\n"
                + "log() { printf '%s %s\\n' \"$(date '+%m-%d %H:%M:%S' 2>/dev/null || echo boot)\" \"$*\" >> \"$LOG\"; }\n"
                + "rm -f \"$LOG\"\n"
                + "log \"start path=$PATH\"\n"
                + "\n"
                + "# 1. 若宿主 App 已被卸载，自禁并清理，避免驱动模块残留。\n"
                + "if [ ! -d \"/data/user_de/0/$PKG\" ] && [ ! -d \"/data/data/$PKG\" ]; then\n"
                + "  FOUND_APP=0\n"
                + "  for d in /data/app/*/*\"$PKG\"* /data/app/*\"$PKG\"*; do\n"
                + "    [ -d \"$d\" ] && FOUND_APP=1 && break\n"
                + "  done\n"
                + "  if [ \"$FOUND_APP\" = 0 ]; then\n"
                + "    log \"app uninstalled; self-removing module\"\n"
                + "    touch \"$MODDIR/disable\"\n"
                + "    rm -rf \"$MODDIR\"\n"
                + "    exit 0\n"
                + "  fi\n"
                + "fi\n"
                + "\n"
                + "# 2. 严格三重硬件/内核校验（防止系统 OTA 换内核后破坏原厂 Wi-Fi）。\n"
                + "PLAT=$(getprop ro.board.platform)\n"
                + "SOC=$(getprop ro.soc.model)\n"
                + "UNAME=$(uname -r)\n"
                + "PLAT_OK=0\n"
                + "KERN_OK=0\n"
                + "case \"$PLAT:$SOC\" in\n"
                + "  canoe:*|*:SM8850*|*:sm8850*)\n"
                + "    PLAT_OK=1\n"
                + "    case \"$UNAME\" in 6.12.*-android16*) KERN_OK=1 ;; esac\n"
                + "    ;;\n"
                + "esac\n"
                + "WIFI_OK=0\n"
                + "for p in /sys/bus/pci/devices/*; do\n"
                + "  [ -f \"$p/vendor\" ] && [ -f \"$p/device\" ] || continue\n"
                + "  if [ \"$(cat \"$p/vendor\" 2>/dev/null)\" = \"0x17cb\" ] && [ \"$(cat \"$p/device\" 2>/dev/null)\" = \"0x110e\" ]; then\n"
                + "    WIFI_OK=1; break\n"
                + "  fi\n"
                + "done\n"
                + "if [ \"$WIFI_OK\" = 0 ] && ls -d /sys/bus/platform/devices/*cnss-peach* >/dev/null 2>&1; then\n"
                + "  if [ -f /vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko ] || [ -f /vendor/lib/modules/qca_cld3_peach_v2.ko ]; then\n"
                + "    WIFI_OK=1\n"
                + "  fi\n"
                + "fi\n"
                + "if [ \"$PLAT_OK\" != 1 ] || [ \"$KERN_OK\" != 1 ] || [ \"$WIFI_OK\" != 1 ]; then\n"
                + "  log \"guard mismatch plat=$PLAT/$SOC($PLAT_OK) uname=$UNAME($KERN_OK) wifi=$WIFI_OK; disabling module\"\n"
                + "  touch \"$MODDIR/disable\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "\n"
                + "# 3. 等待系统 Wi-Fi Binder 服务（cmd wifi）与 wlan0 均真正就绪（最多 60 秒），避免 early boot 竞态。\n"
                + "log \"secontext=$(id -Z 2>/dev/null)\"\n"
                + "i=0\n"
                + "while [ $i -lt 60 ]; do\n"
                + "  if [ \"$(getprop sys.boot_completed)\" = \"1\" ] && [ -d /sys/class/net/wlan0 ] && /system/bin/cmd wifi status >/dev/null 2>&1; then\n"
                + "    break\n"
                + "  fi\n"
                + "  sleep 1\n"
                + "  i=$((i + 1))\n"
                + "done\n"
                + "if ! /system/bin/cmd wifi status >/dev/null 2>&1; then\n"
                + "  log \"cmd wifi unavailable in service.sh context; deferring to app fallback\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "sleep 1\n"
                + "\n"
                + "# 4. 若本轮已加载且 awdltun0 在位则直接退出。\n"
                + "if [ -d /sys/class/net/awdltun0 ] && grep -q '^wonder ' /proc/modules 2>/dev/null; then\n"
                + "  log \"already up\"\n"
                + "  exit 0\n"
                + "fi\n"
                + "\n"
                + "# 5. 执行驱动加载并立即休眠省电（不占用内核唤醒锁）。\n"
                + "if [ ! -f \"$PAY/awdl-stack.sh\" ]; then\n"
                + "  log \"payload missing\"\n"
                + "  exit 1\n"
                + "fi\n"
                + "chmod 0755 \"$PAY/awdl-stack.sh\" \"$PAY/awdld\" \"$PAY/wonder-ven\" 2>/dev/null || true\n"
                + "# 1) 必须显式用 /system/bin/sh（Android mksh）脱离 APatch/KSU BusyBox ASH_STANDALONE，避免 BusyBox `svc` 遮蔽 `/system/bin/svc`。\n"
                + "# 2) 必须通过匿名管道捕获输出再写 $LOG：若直接 `>> $LOG`，Binder 会把 `adb_data_file` FD 传给 system_server，被 SELinux 拒绝导致 `cmd wifi` 报 Failed transaction (2147483646)。\n"
                + "BOOT_OUT=$(BASE=\"$PAY\" /system/bin/sh \"$PAY/awdl-stack.sh\" boot \"\" </dev/null 2>&1)\n"
                + "RC=$?\n"
                + "printf '%s\\n' \"$BOOT_OUT\" >> \"$LOG\"\n"
                + "log \"boot rc=$RC\"\n"
                + "if [ \"$RC\" = 0 ]; then\n"
                + "  mkdir -p \"$PAY/state\"\n"
                + "  [ -f \"/data/data/$PKG/files/stack-state\" ] && cp -f \"/data/data/$PKG/files/stack-state\" \"$PAY/state/stack-state\" 2>/dev/null || true\n"
                + "  [ -f \"/data/data/$PKG/files/stack-ko-sha\" ] && cp -f \"/data/data/$PKG/files/stack-ko-sha\" \"$PAY/state/stack-ko-sha\" 2>/dev/null || true\n"
                + "  # 驱动已驻留内核；立即休眠拆除 wonder0/opairsharerx0 释放 wlan_passthrough 内核唤醒锁，\n"
                + "  # 防止重启后长时间锁屏未解锁期间持续持锁耗电。解锁后 App/Job 会走快路径秒级接管。\n"
                + "  SLEEP_OUT=$(BASE=\"$PAY\" /system/bin/sh \"$PAY/awdl-stack.sh\" sleep </dev/null 2>&1)\n"
                + "  SLEEP_RC=$?\n"
                + "  printf '%s\\n' \"$SLEEP_OUT\" >> \"$LOG\"\n"
                + "  log \"sleep rc=$SLEEP_RC\"\n"
                + "  log \"done\"\n"
                + "fi\n"
                + "exit 0";
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }
}
