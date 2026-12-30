package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.hook.CoexDialogHook;
import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.send.SendSession;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseIntArray;
import android.view.Gravity;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 射频共存拓扑判定与系统级居中毛玻璃冲突仲裁协调器。
 *
 * <p>配合 Phase 3 内核驱动 {@code passthru_sta_coexist=5}：
 * <ul>
 *   <li>直接通过 {@code iw dev} 探测实时 SoftAP 信道频率（规避普通应用调用
 *       {@code WifiManager.getSoftApConfiguration()} 的特权权限异常）。</li>
 *   <li>2.4 GHz 热点（2412–2484 MHz）或 5 GHz ch149（5745 MHz）热点，在 STA 不占用 5G 非 149 / 6G 时，
 *       与隔空投送直接 DBS/SCC 共存，不弹窗、不拦截。</li>
 *   <li>构成硬冲突时，通过 LSPosed（{@link CoexDialogHook}）在控制中心/通知中心之上正中弹出毛玻璃弹窗，
 *       用户点「开启」后自动关闭个人热点并执行原始操作。</li>
 * </ul>
 */
public final class CoexArbiter {

    private static final String TAG = "OPAirDrop";
    private static final int SOFTAP_BAND_2GHZ = 1;
    private static final int SOFTAP_BAND_5GHZ = 2;
    private static final int SOFTAP_BAND_6GHZ = 4;

    private static final String PERMISSION_STATUS_BAR_SERVICE =
            "android.permission.STATUS_BAR_SERVICE";
    private static final long PROBE_CACHE_MS = 1500L;
    private static final long YIELD_COOLDOWN_MS = 600L;
    private static final long PENDING_EXPIRY_MS = 60_000L;
    private static final Pattern FREQ_PATTERN = Pattern.compile("\\((\\d{4})\\s*MHz\\)");

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "coex-arbiter");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean PROBE_IN_FLIGHT = new AtomicBoolean(false);
    private static final AtomicBoolean RESOLVE_VERIFYING = new AtomicBoolean(false);

    private static volatile long lastProbeAt;
    private static volatile boolean lastProbeOk;
    private static volatile int cachedApFreq;
    private static volatile int cachedStaFreq;
    private static volatile int cachedSoftApBand;
    private static volatile long lastYieldDialogAt;
    private static volatile long suppressYieldUntil;
    private static volatile long transitioningUntil;
    private static volatile boolean syncedOnce;
    private static volatile boolean lastSyncedActive;
    private static volatile boolean lastSyncedBusy;
    private static volatile int lastSyncedFreq;

    private static final class Pending {
        final Context appContext;
        final WeakReference<Activity> activityRef;
        final Runnable onResolved;
        final Runnable onCancelled;
        final String title;
        final String message;
        final String positive;
        final String conflictType;
        boolean warnedBusy;
        volatile boolean acked;
        volatile boolean settled;

        Pending(Context context, Runnable onResolved, Runnable onCancelled, String title,
                String message, String positive, String conflictType) {
            this.appContext = context.getApplicationContext();
            this.activityRef = (context instanceof Activity)
                    ? new WeakReference<>((Activity) context)
                    : null;
            this.onResolved = onResolved;
            this.onCancelled = onCancelled;
            this.title = title;
            this.message = message;
            this.positive = positive;
            this.conflictType = conflictType;
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static volatile boolean receiverInstalled;

    private CoexArbiter() {}

    /** 在应用启动时即注册 SystemUI 回调/频段同步接收器，确保前置拦截弹窗结果始终可达。 */
    public static void ensureInstalled(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        ensureReceiver(app);
        syncAirdropStateToSystemUi(app, true);
    }

    /** 实时将当前隔空投送活跃态同步给 SystemUI 前置拦截钩子（零延迟，变化时才发广播）。 */
    public static void syncAirdropStateToSystemUi(Context context, boolean force) {
        if (context == null || !Lsp.scoped()) {
            return;
        }
        Context app = context.getApplicationContext();
        boolean activeNow = HotspotState.isAirdropActive(app);
        boolean busyNow = Listener.busy() || SendSession.busy();
        int freqNow = AwdlPower.activeSocialFreq(app);
        if (!force && syncedOnce
                && activeNow == lastSyncedActive
                && busyNow == lastSyncedBusy
                && freqNow == lastSyncedFreq) {
            return;
        }
        syncedOnce = true;
        lastSyncedActive = activeNow;
        lastSyncedBusy = busyNow;
        lastSyncedFreq = freqNow;
        Intent sync = new Intent(CoexDialogHook.ACTION_SYNC_AIRDROP_STATE);
        sync.setPackage(Lsp.SCOPE_SYSTEMUI);
        attachCallerToken(app, sync);
        sync.putExtra(CoexDialogHook.EXTRA_AIRDROP_ACTIVE, activeNow);
        sync.putExtra(CoexDialogHook.EXTRA_AIRDROP_BUSY, busyNow);
        sync.putExtra(CoexDialogHook.EXTRA_AIRDROP_FREQ, freqNow);
        try {
            app.sendBroadcast(sync);
        } catch (Throwable ignored) {
        }
    }

    /** 热点状态变化广播到来时立即清空频率缓存，确保下一次判定不沿用旧的「无 AP」结论。 */
    public static void invalidateCache() {
        lastProbeAt = 0L;
        lastProbeOk = false;
        cachedApFreq = 0;
        cachedStaFreq = 0;
    }

    /**
     * 判断当前系统已配置的个人热点频段是否与隔空投送构成冲突（用于热点启动失败/关闭时过滤 2.4 GHz 可共存热点）。
     * 仅当明确读到纯 2.4 GHz 且 STA 未占用异频 5G/6G 时返回 {@code false}；其余保守返回 {@code true}。
     */
    public static boolean isConfiguredHotspotConflict(Context context) {
        if (context == null) {
            return true;
        }
        int band = cachedSoftApBand != 0 ? cachedSoftApBand : readSoftApBand(context);
        if (band == SOFTAP_BAND_2GHZ) {
            int staFreq = cachedStaFreq > 0 ? cachedStaFreq : readStaFrequency(context);
            int awdlFreq = AwdlPower.activeSocialFreq(context);
            boolean staConflict = staFreq >= 5180 && staFreq != awdlFreq;
            return staConflict;
        }
        return true;
    }

    /** 返回最近一次 iw dev 探测到的实时 AP 频率（0 表示当前无活跃 AP 接口）。 */
    public static int lastProbedApFreq() {
        return cachedApFreq;
    }

    /**
     * 判断当前已开启的个人热点是否与隔空投送（固定 5745 MHz / ch149）构成射频硬冲突。
     * 主线程调用时不阻塞执行 {@code iw dev}，直接返回缓存判定并异步刷新。
     */
    public static boolean isHotspotHardConflict(Context context) {
        if (context == null) {
            return true;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return isHotspotHardConflictCached(context,
                    () -> HotspotState.onRadioFreqsRefreshed(context));
        }
        refreshRadioFreqsIfStale(context);
        return evaluateHotspotHardConflict(context);
    }

    /** 非阻塞读取热点硬冲突判定（仅使用缓存频率），若缓存过期则合并调度异步刷新并回调。 */
    public static boolean isHotspotHardConflictCached(Context context, Runnable onRefreshed) {
        return isHotspotHardConflictCached(context, onRefreshed, null);
    }

    static boolean isHotspotHardConflictCached(Context context, Runnable onRefreshed,
            Boolean lastConfirmed) {
        if (context == null) {
            return true;
        }
        if (isProbeStale()) {
            refreshRadioFreqsAsync(context, onRefreshed);
            if (lastConfirmed != null) {
                return lastConfirmed;
            }
        }
        return evaluateHotspotHardConflict(context);
    }

    /** 在后台共存线程异步刷新 {@code iw dev} 射频频率，通过 {@link #PROBE_IN_FLIGHT} 合并并发请求。 */
    public static void refreshRadioFreqsAsync(Context context, Runnable onRefreshed) {
        if (context == null || !isProbeStale()) {
            return;
        }
        if (!PROBE_IN_FLIGHT.compareAndSet(false, true)) {
            return;
        }
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            try {
                refreshRadioFreqsIfStale(app);
                if (onRefreshed != null) {
                    onRefreshed.run();
                }
            } finally {
                PROBE_IN_FLIGHT.set(false);
            }
        });
    }

    private static boolean isProbeStale() {
        long ts = lastProbeAt;
        return ts == 0L || (SystemClock.uptimeMillis() - ts) >= PROBE_CACHE_MS;
    }

    private static boolean evaluateHotspotHardConflict(Context context) {
        int apFreq = cachedApFreq;
        int staFreq = cachedStaFreq > 0 ? cachedStaFreq : readStaFrequency(context);
        int awdlFreq = AwdlPower.activeSocialFreq(context);
        boolean staConflict = staFreq >= 5180 && staFreq != awdlFreq;

        // 优先依据 iw dev 读到的真实实时 AP 频率裁决（100% 权威）
        if (apFreq >= 2412 && apFreq <= 2484) {
            // 2.4 GHz SAP + 当前 5 GHz AWDL 社交信道走 DBS；仅当 STA 同时占用异频 5G / 6G（3 信道超限）才冲突。
            return staConflict;
        }
        if (apFreq > 0) {
            // 任何 5 GHz（含 ch149 / 5745 MHz）或 6 GHz SAP 均与 AWDL 互斥 -> 硬冲突。
            return true;
        }
        // 其次依据 SystemUI 实时同步的 SoftAP 配置频段（0 ms 内存读，避免刚开热点时等 iw dev 滞后）
        int syncedBand = cachedSoftApBand;
        if (syncedBand != 0) {
            if ((syncedBand & (SOFTAP_BAND_5GHZ | SOFTAP_BAND_6GHZ)) != 0) {
                return true;
            }
            if (syncedBand == SOFTAP_BAND_2GHZ) {
                return staConflict;
            }
        }
        if (lastProbeOk) {
            // iw dev 成功执行但未发现任何活跃 AP 信道（例如刚触发 5G 热点启动瞬态随后即失败），
            // 不误判为真实热点开启，避免提前关闭正在运行的隔空投送接收。
            return false;
        }

        // 兜底：仅当 root iw dev 与 SystemUI 同步都不可用时才尝试 WifiManager 反射
        int sapBand = readSoftApBand(context);
        if (sapBand == SOFTAP_BAND_2GHZ) {
            return staConflict;
        }
        return true;
    }

    /** 简短清晰的正文说明。 */
    public static String describeConflict(Context context) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refreshRadioFreqsAsync(context, () -> HotspotState.onRadioFreqsRefreshed(context));
        } else {
            refreshRadioFreqsIfStale(context);
        }
        int apFreq = cachedApFreq;
        int staFreq = cachedStaFreq > 0 ? cachedStaFreq : readStaFrequency(context);
        int awdlFreq = AwdlPower.activeSocialFreq(context);
        boolean has5gSta = staFreq >= 5180 && staFreq != awdlFreq;
        if (has5gSta) {
            return L10n.tr(
                    "当前 Wi-Fi 与个人热点已占满双通道，点击开启将关闭个人热点。",
                    "目前 Wi-Fi 與個人熱點已佔滿雙通道，點擊開啟將關閉個人熱點。",
                    "Wi-Fi and Personal Hotspot are occupying both radio channels. Turning on AirDrop will turn off Personal Hotspot.",
                    "現在の Wi-Fi とテザリングが両チャネルを占有しています。オンにするとテザリングがオフになります。",
                    "현재 Wi-Fi와 개인용 핫스팟이 듀얼 채널을 모두 사용 중입니다. 켜기를 누르면 개인용 핫스팟이 꺼집니다.");
        }
        if (apFreq >= 5955
                || ((cachedSoftApBand & SOFTAP_BAND_6GHZ) != 0
                && (cachedSoftApBand & SOFTAP_BAND_5GHZ) == 0)) {
            return L10n.tr(
                    "6 GHz 热点与隔空投送冲突，点击开启将关闭个人热点。",
                    "6 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉個人熱點。",
                    "6 GHz Personal Hotspot conflicts with AirDrop. Turning on AirDrop will turn off Personal Hotspot.",
                    "6 GHz テザリングは AirDrop と競合します。オンにするとテザリングがオフになります。",
                    "6 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 개인용 핫스팟이 꺼집니다.");
        }
        return L10n.tr(
                "5 GHz 热点与隔空投送冲突，点击开启将关闭个人热点（2.4 GHz 热点可共存）。",
                "5 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉個人熱點（2.4 GHz 熱點可共存）。",
                "5 GHz Personal Hotspot conflicts with AirDrop. Turning on AirDrop will turn off Personal Hotspot (2.4 GHz hotspot can coexist).",
                "5 GHz テザリングは AirDrop と競合します。オンにするとテザリングがオフになります（2.4 GHz は共存可能）。",
                "5 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 개인용 핫스팟이 꺼집니다(2.4 GHz 핫스팟은 공존 가능).");
    }

    public static void requestResolve(Context context, Runnable onResolved) {
        requestResolve(context, onResolved, null);
    }

    /**
     * 发起系统级居中毛玻璃冲突仲裁弹窗；用户点「开启」后自动关闭个人热点并执行 {@code onResolved}，
     * 点「取消」时执行 {@code onCancelled}。
     */
    public static void requestResolve(Context context, Runnable onResolved, Runnable onCancelled) {
        if (context == null) {
            return;
        }
        if (isDialogOrTransitionActive()) {
            Log.i(TAG, "coex-arbiter| 已有仲裁弹窗或切换执行中，忽略重复请求 (hotspot)");
            return;
        }
        Context app = context.getApplicationContext();
        if (!lastProbeOk || isProbeStale()) {
            if (!RESOLVE_VERIFYING.compareAndSet(false, true)) {
                Log.i(TAG, "coex-arbiter| 正在复核热点频段，忽略重复请求 (hotspot)");
                return;
            }
            WeakReference<Context> ctxRef = new WeakReference<>(context);
            IO.execute(() -> {
                boolean stillConflict;
                try {
                    refreshRadioFreqsIfStale(app);
                    HotspotState.onRadioFreqsRefreshed(app);
                    stillConflict = HotspotState.rawActive(app) && evaluateHotspotHardConflict(app);
                } finally {
                    RESOLVE_VERIFYING.set(false);
                }
                if (!stillConflict) {
                    Log.i(TAG, "coex-arbiter| 复核热点频段可共存(apFreq=" + cachedApFreq
                            + " staFreq=" + cachedStaFreq + ")，跳过弹窗直接放行");
                    if (onResolved != null) {
                        MAIN.post(onResolved);
                    }
                    return;
                }
                MAIN.post(() -> {
                    Context target = ctxRef.get();
                    showResolveDialogNow(target != null ? target : app, onResolved, onCancelled);
                });
            });
            return;
        }
        if (!evaluateHotspotHardConflict(app)) {
            Log.i(TAG, "coex-arbiter| 缓存热点频段可共存(apFreq=" + cachedApFreq
                    + " staFreq=" + cachedStaFreq + ")，跳过弹窗直接放行");
            HotspotState.onRadioFreqsRefreshed(app);
            if (onResolved != null) {
                MAIN.post(onResolved);
            }
            return;
        }
        showResolveDialogNow(context, onResolved, onCancelled);
    }

    private static void showResolveDialogNow(Context context, Runnable onResolved, Runnable onCancelled) {
        if (context == null) {
            return;
        }
        if (isDialogOrTransitionActive()) {
            Log.i(TAG, "coex-arbiter| 已有仲裁弹窗或切换执行中，忽略重复请求 (hotspot)");
            return;
        }
        Context app = context.getApplicationContext();
        ensureReceiver(app);

        String reqId = UUID.randomUUID().toString();
        String title = L10n.tr("关闭热点以开启隔空投送？", "關閉熱點以開啟 AirDrop？", "Turn off Hotspot to enable AirDrop?", "テザリングをオフにして AirDrop をオンにしますか？", "핫스팟을 끄고 AirDrop을 켤까요?");
        String message = describeConflict(app);
        String positive = L10n.tr("开启", "開啟", "Turn On", "オンにする", "켜기");

        Pending pending = new Pending(context, onResolved, onCancelled, title, message, positive, "hotspot");
        PENDING.put(reqId, pending);
        schedulePendingExpiry(reqId, pending);

        if (Lsp.scoped()) {
            Intent intent = new Intent(CoexDialogHook.ACTION_SHOW);
            intent.setPackage(Lsp.SCOPE_SYSTEMUI);
            attachCallerToken(app, intent);
            intent.putExtra(CoexDialogHook.EXTRA_REQ_ID, reqId);
            intent.putExtra(CoexDialogHook.EXTRA_TITLE, title);
            intent.putExtra(CoexDialogHook.EXTRA_MESSAGE, message);
            intent.putExtra(CoexDialogHook.EXTRA_POSITIVE, positive);
            intent.putExtra(CoexDialogHook.EXTRA_NEGATIVE, L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"));
            intent.putExtra(CoexDialogHook.EXTRA_CONFLICT, "hotspot");
            try {
                app.sendBroadcast(intent);
                Log.i(TAG, "coex-arbiter| 已向 SystemUI 请求弹出系统级冲突弹窗 req=" + reqId
                        + " apFreq=" + cachedApFreq + " staFreq=" + cachedStaFreq);
                MAIN.postDelayed(() -> {
                    if (!pending.acked && !pending.settled) {
                        Log.i(TAG, "coex-arbiter| SystemUI 未响应 ACK，回退应用内弹窗 req=" + reqId);
                        showFallbackDialog(reqId, pending);
                    }
                }, 650L);
                return;
            } catch (Throwable t) {
                Log.i(TAG, "coex-arbiter| SystemUI 广播发送失败，回退应用内弹窗：" + t);
            }
        }
        showFallbackDialog(reqId, pending);
    }

    /** 是否处于程序内部主动重启热点的抑制窗口内（避免重复触发反向弹窗）。 */
    public static boolean isSuppressingYieldDialog() {
        return SystemClock.uptimeMillis() < suppressYieldUntil;
    }

    /** 是否存在尚未决断的反向让位弹窗（防止 TETHER_STATE_CHANGED 提前静默关掉隔空投送）。 */
    public static boolean isYieldPending() {
        for (Pending p : PENDING.values()) {
            if (!p.settled && ("airdrop".equals(p.conflictType) || "airdrop_active_ap".equals(p.conflictType))) {
                return true;
            }
        }
        return false;
    }

    /** 是否存在任一未决断的仲裁弹窗或正在执行开关切换（防控制中心连点/快点误切状态）。 */
    public static boolean isDialogOrTransitionActive() {
        if (SystemClock.uptimeMillis() < transitioningUntil) {
            return true;
        }
        for (Pending p : PENDING.values()) {
            if (!p.settled) {
                return true;
            }
        }
        return false;
    }

    /**
     * 反向仲裁：隔空投送活跃时，用户开启 5 GHz / 6 GHz 个人热点失败（state=14），
     * 弹出系统级居中毛玻璃弹窗询问是否关闭隔空投送以开启热点。
     */
    public static void requestYieldForHotspot(Context context) {
        requestYieldInternal(context, "airdrop");
    }

    /**
     * 反向仲裁（关 Wi-Fi 等双端口场景）：隔空投送活跃时，用户切换/开启了已放行的 5 GHz / 6 GHz 热点（state=13），
     * 弹出系统级弹窗询问是否关闭隔空投送以使用热点；点「取消」则关闭刚开启的热点、保留隔空投送。
     */
    public static boolean requestYieldForActiveHotspot(Context context) {
        return requestYieldInternal(context, "airdrop_active_ap");
    }

    // A confirmed AP can defer priority only while a dialog or transition owns the decision.
    private static synchronized boolean requestYieldInternal(Context context, String conflictType) {
        if (context == null) {
            return false;
        }
        if (isDialogOrTransitionActive()) {
            return true;
        }
        long now = SystemClock.uptimeMillis();
        if (!Lsp.scoped() || now < suppressYieldUntil
                || (now - lastYieldDialogAt) < YIELD_COOLDOWN_MS) {
            return false;
        }

        Context app = context.getApplicationContext();
        ensureReceiver(app);
        if (!receiverInstalled) {
            return false;
        }

        String reqId = UUID.randomUUID().toString();
        String title = L10n.tr("关闭隔空投送以开启热点？", "關閉 AirDrop 以開啟熱點？", "Turn off AirDrop to enable Hotspot?", "AirDrop をオフにしてテザリングをオンにしますか？", "AirDrop을 끄고 핫스팟을 켤까요?");
        boolean busy = Listener.busy() || SendSession.busy();
        boolean is6Ghz = cachedApFreq >= 5955
                || ((cachedSoftApBand & SOFTAP_BAND_6GHZ) != 0
                && (cachedSoftApBand & SOFTAP_BAND_5GHZ) == 0);
        String message = busy
                ? L10n.tr(
                        "当前正在传输文件，点击开启将中断隔空投送并保留个人热点。",
                        "目前正在傳輸檔案，點擊開啟將中斷 AirDrop 並保留個人熱點。",
                        "A transfer is in progress. Turning on Hotspot will interrupt AirDrop.",
                        "現在ファイル転送中です。オンにすると AirDrop が中断されテザリングが維持されます。",
                        "현재 파일을 전송 중입니다. 켜기를 누르면 AirDrop이 중단되고 개인용 핫스팟이 유지됩니다.")
                : is6Ghz
                ? L10n.tr(
                        "6 GHz 热点与隔空投送冲突，点击开启将关闭隔空投送并保留热点。",
                        "6 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉 AirDrop 並保留熱點。",
                        "6 GHz Hotspot conflicts with AirDrop. Turning on Hotspot will turn off AirDrop.",
                        "6 GHz テザリングは AirDrop と競合します。オンにすると AirDrop がオフになりテザリングが維持されます。",
                        "6 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 AirDrop이 꺼지고 핫스팟이 유지됩니다.")
                : L10n.tr(
                        "5 GHz 热点与隔空投送冲突，点击开启将关闭隔空投送并保留热点。",
                        "5 GHz 熱點與 AirDrop 衝突，點擊開啟將關閉 AirDrop 並保留熱點。",
                        "5 GHz Hotspot conflicts with AirDrop. Turning on Hotspot will turn off AirDrop.",
                        "5 GHz テザリングは AirDrop と競合します。オンにすると AirDrop がオフになりテザリングが維持されます。",
                        "5 GHz 핫스팟이 AirDrop과 충돌합니다. 켜기를 누르면 AirDrop이 꺼지고 핫스팟이 유지됩니다.");
        String positive = L10n.tr("开启", "開啟", "Turn On", "オンにする", "켜기");

        Pending pending = new Pending(app, null, null, title, message, positive, conflictType);
        pending.warnedBusy = busy;
        PENDING.put(reqId, pending);

        try {
            Intent intent = new Intent(CoexDialogHook.ACTION_SHOW);
            intent.setPackage(Lsp.SCOPE_SYSTEMUI);
            attachCallerToken(app, intent);
            intent.putExtra(CoexDialogHook.EXTRA_REQ_ID, reqId);
            intent.putExtra(CoexDialogHook.EXTRA_TITLE, title);
            intent.putExtra(CoexDialogHook.EXTRA_MESSAGE, message);
            intent.putExtra(CoexDialogHook.EXTRA_POSITIVE, positive);
            intent.putExtra(CoexDialogHook.EXTRA_NEGATIVE, L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"));
            intent.putExtra(CoexDialogHook.EXTRA_CONFLICT, conflictType);
            app.sendBroadcast(intent);
        } catch (RuntimeException failed) {
            PENDING.remove(reqId, pending);
            Log.i(TAG, "coex-arbiter| 反向热点弹窗广播发送失败：" + failed);
            return false;
        }
        lastYieldDialogAt = now;
        schedulePendingExpiry(reqId, pending);
        Log.i(TAG, "coex-arbiter| 已向 SystemUI 请求反向热点冲突弹窗 req=" + reqId
                + " type=" + conflictType + " busy=" + busy);
        return true;
    }

    /** 在后台共存线程异步执行探测，避免主线程广播回调同步跑 su 造成卡顿。 */
    public static void runAsync(Runnable task) {
        if (task != null) {
            IO.execute(task);
        }
    }

    private static void refreshRadioFreqsIfStale(Context context) {
        long now = SystemClock.uptimeMillis();
        if (lastProbeAt != 0L && (now - lastProbeAt) < PROBE_CACHE_MS) {
            return;
        }
        int apFreq = 0;
        int staFreq = 0;
        boolean ok = false;
        Su.Result res = Su.sh("iw dev", 1_500);
        if (res.started && !res.timedOut) {
            String currentType = "";
            for (String line : res.output.split("\n")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("Interface ")) {
                    ok = true;
                    currentType = "";
                } else if (trimmed.startsWith("type ")) {
                    currentType = trimmed.substring(5).trim();
                } else if (trimmed.startsWith("channel ")) {
                    Matcher m = FREQ_PATTERN.matcher(trimmed);
                    if (m.find()) {
                        int freq = Integer.parseInt(m.group(1));
                        // A bridged hotspot can list its 2.4 GHz AP before its 5/6 GHz AP.
                        if ("AP".equals(currentType) && freq > apFreq) {
                            apFreq = freq;
                        } else if ("managed".equals(currentType) && staFreq == 0) {
                            staFreq = freq;
                        }
                    }
                }
            }
        }
        lastProbeOk = ok;
        cachedApFreq = apFreq;
        cachedStaFreq = staFreq;
        lastProbeAt = SystemClock.uptimeMillis();
        if (apFreq > 0) {
            HotspotState.markReachedEnabled();
        }
        Log.i(TAG, "coex-arbiter| iw dev probe ok=" + ok + " apFreq=" + apFreq + " staFreq=" + staFreq);
    }

    private static void ensureReceiver(Context app) {
        if (receiverInstalled) {
            return;
        }
        synchronized (CoexArbiter.class) {
            if (receiverInstalled) {
                return;
            }
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (CoexDialogHook.ACTION_HOTSPOT_BAND_SYNC.equals(action)) {
                        int band = intent.getIntExtra(CoexDialogHook.EXTRA_SOFTAP_BAND, 0);
                        if (band != 0) {
                            cachedSoftApBand = band;
                        }
                        return;
                    }
                    String reqId = intent.getStringExtra(CoexDialogHook.EXTRA_REQ_ID);
                    if (reqId == null) {
                        return;
                    }
                    if (CoexDialogHook.ACTION_RESULT.equals(action)) {
                        String conflict = intent.getStringExtra(CoexDialogHook.EXTRA_CONFLICT);
                        boolean accepted = intent.getBooleanExtra(CoexDialogHook.EXTRA_ACCEPTED, false);
                        if (CoexDialogHook.CONFLICT_AIRDROP_PRE.equals(conflict)) {
                            Log.i(TAG, "coex-arbiter| 收到 SystemUI 前置拦截弹窗结果 req=" + reqId
                                    + " accepted=" + accepted);
                            if (accepted) {
                                disableAirdropAndStartHotspot(app, true, intent.getBooleanExtra(
                                        CoexDialogHook.EXTRA_INTERRUPT_CONFIRMED, false));
                            }
                            return;
                        }
                    }
                    Pending p = PENDING.get(reqId);
                    if (p == null) {
                        return;
                    }
                    if (CoexDialogHook.ACTION_ACK.equals(action)) {
                        p.acked = true;
                    } else if (CoexDialogHook.ACTION_RESULT.equals(action)) {
                        PENDING.remove(reqId);
                        if (p.settled) {
                            return;
                        }
                        p.settled = true;
                        boolean accepted = intent.getBooleanExtra(CoexDialogHook.EXTRA_ACCEPTED, false);
                        Log.i(TAG, "coex-arbiter| 收到系统弹窗结果 req=" + reqId
                                + " conflict=" + p.conflictType + " accepted=" + accepted);
                        if (accepted) {
                            if ("airdrop".equals(p.conflictType)) {
                                disableAirdropAndStartHotspot(app, true, p.warnedBusy);
                            } else if ("airdrop_active_ap".equals(p.conflictType)) {
                                disableAirdropAndStartHotspot(app, false, p.warnedBusy);
                            } else {
                                disableHotspotAndRun(app, p.onResolved);
                            }
                        } else {
                            // 用户主动点「取消」后清零反向冷却，避免在系统设置中紧接着再次打开热点被 3.5s 冷却吞掉
                            lastYieldDialogAt = 0L;
                            if ("airdrop_active_ap".equals(p.conflictType)) {
                                // 用户取消切换到 5G 热点 -> 关掉刚才刚开启的冲突热点，保留隔空投送
                                disableHotspotAndRun(app, () -> AwdlPower.onHotspotCleared(app));
                            } else if (p.onCancelled != null) {
                                MAIN.post(p.onCancelled);
                            }
                        }
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(CoexDialogHook.ACTION_ACK);
            filter.addAction(CoexDialogHook.ACTION_RESULT);
            filter.addAction(CoexDialogHook.ACTION_HOTSPOT_BAND_SYNC);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(receiver, filter, PERMISSION_STATUS_BAR_SERVICE, null,
                            Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(receiver, filter, PERMISSION_STATUS_BAR_SERVICE, null);
                }
                receiverInstalled = true;
            } catch (Throwable t) {
                Log.i(TAG, "coex-arbiter| 注册回调接收器失败：" + t);
            }
        }
    }

    private static void attachCallerToken(Context app, Intent intent) {
        PendingIntent token = PendingIntent.getBroadcast(
                app, 0, new Intent(), PendingIntent.FLAG_IMMUTABLE);
        intent.putExtra(CoexDialogHook.EXTRA_CALLER_TOKEN, token);
    }

    private static void schedulePendingExpiry(String reqId, Pending pending) {
        MAIN.postDelayed(() -> {
            if (!pending.settled && PENDING.remove(reqId, pending)) {
                pending.settled = true;
                Log.i(TAG, "coex-arbiter| 仲裁请求超时自动清理 req=" + reqId
                        + " conflict=" + pending.conflictType);
                if (!pending.acked && "airdrop_active_ap".equals(pending.conflictType)) {
                    IO.execute(() -> HotspotState.onYieldUnavailable(pending.appContext));
                }
            }
        }, PENDING_EXPIRY_MS);
    }

    private static void showFallbackDialog(String reqId, Pending pending) {
        if (pending.settled) {
            return;
        }
        Activity activity = pending.activityRef != null ? pending.activityRef.get() : null;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            PENDING.remove(reqId);
            pending.settled = true;
            return;
        }
        MAIN.post(() -> {
            if (pending.settled || activity.isFinishing() || activity.isDestroyed()) {
                return;
            }
            AlertDialog dialog = new AlertDialog.Builder(
                    activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(pending.title)
                    .setMessage(pending.message)
                    .setPositiveButton(pending.positive, (d, which) -> {
                        PENDING.remove(reqId);
                        pending.settled = true;
                        disableHotspotAndRun(pending.appContext, pending.onResolved);
                    })
                    .setNegativeButton(L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"), (d, which) -> {
                        PENDING.remove(reqId);
                        pending.settled = true;
                        if (pending.onCancelled != null) {
                            MAIN.post(pending.onCancelled);
                        }
                    })
                    .setCancelable(false)
                    .create();
            dialog.setCanceledOnTouchOutside(false);
            Window w = dialog.getWindow();
            if (w != null) {
                w.setGravity(Gravity.CENTER);
            }
            dialog.show();
        });
    }

    private static boolean canYield(Context app, boolean warnedBusy) {
        return AwdlPower.Policy.canYieldToHotspot(warnedBusy, Listener.busy() || SendSession.busy(),
                AwdlPower.otherProcessActive(app), DriverSetup.busy());
    }

    private static void disableAirdropAndStartHotspot(Context app, boolean startHotspot,
            boolean warnedBusy) {
        long now = SystemClock.uptimeMillis();
        suppressYieldUntil = now + 8000L;
        transitioningUntil = now + 8000L;
        IO.execute(() -> {
            try {
                if (!canYield(app, warnedBusy)) {
                    Log.i(TAG, "coex-arbiter| radio busy, skipping hotspot switch");
                    return;
                }
                Log.i(TAG, "coex-arbiter| 用户确认关闭隔空投送 startHotspot=" + startHotspot);
                MAIN.post(() -> {
                    ReceiveService.setManual(app, false);
                    ReceiveService.apply(app);
                    AirdropTile.refresh(app);
                    syncAirdropStateToSystemUi(app, true);
                });
                // 等待 ReceiveService 触发 Responder.stop() 并在 wonder0 仍存活时把 3 份 TTL=0 撤回包
                // （0/120/240 ms + ch149 时隙对齐）完整发出，再拆除 AWDL，避免 iPhone 面板残留设备。
                long stopDeadline = SystemClock.uptimeMillis() + 600L;
                while (ReceiveService.running() && SystemClock.uptimeMillis() < stopDeadline) {
                    try {
                        Thread.sleep(40L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                try {
                    Thread.sleep(1000L);
                } catch (InterruptedException ignored) {
                }
                // Hotspot needs full interface removal. Hot suspend can retain wonder0.
                DriverSetup.syncRuntimeScripts(app);
                if (!canYield(app, warnedBusy)) {
                    Log.i(TAG, "coex-arbiter| radio acquired during goodbye, skipping teardown");
                    return;
                }
                String stackPath = DriverSetup.dir(app).getAbsolutePath() + "/awdl-stack.sh";
                Su.Result sleepRes = Su.sh("sh " + DriverSetup.quote(stackPath)
                        + " sleep " + android.os.Process.myPid(), 4_000);
                if (!sleepRes.ok()) {
                    Log.i(TAG, "coex-arbiter| hotspot sleep failed rc=" + sleepRes.exit
                            + " timedOut=" + sleepRes.timedOut);
                    return;
                }
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException ignored) {
                }
                if (!startHotspot || !canYield(app, warnedBusy)) {
                    return;
                }
                Intent start = new Intent(CoexDialogHook.ACTION_START_HOTSPOT);
                start.setPackage(Lsp.SCOPE_SYSTEMUI);
                attachCallerToken(app, start);
                try {
                    app.sendBroadcast(start);
                    Log.i(TAG, "coex-arbiter| 已通知 SystemUI 拉起个人热点");
                } catch (Throwable t) {
                    Log.i(TAG, "coex-arbiter| 通知 SystemUI 拉起热点失败：" + t);
                }
            } finally {
                transitioningUntil = 0L;
                invalidateCache();
                HotspotState.onRadioFreqsRefreshed(app);
                MAIN.post(() -> {
                    AwdlPower.evaluate(app);
                    syncAirdropStateToSystemUi(app, true);
                });
            }
        });
    }

    private static void disableHotspotAndRun(Context app, Runnable onResolved) {
        transitioningUntil = SystemClock.uptimeMillis() + 6000L;
        IO.execute(() -> {
            try {
                Log.i(TAG, "coex-arbiter| 用户确认关闭个人热点，开始执行关闭");
                Su.Result stopRes = Su.sh(
                        "cmd wifi stop-softap 2>/dev/null || true; "
                                + "service call tethering 4 i32 0 >/dev/null 2>&1 || true",
                        4_000);
                if (!stopRes.started || stopRes.timedOut) {
                    Log.i(TAG, "coex-arbiter| root 关闭热点异常：started=" + stopRes.started
                            + " timedOut=" + stopRes.timedOut);
                }
                long deadline = SystemClock.uptimeMillis() + 3500L;
                while (SystemClock.uptimeMillis() < deadline) {
                    if (!HotspotState.rawActive(app)) {
                        break;
                    }
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                invalidateCache();
                HotspotState.active(app);
                if (onResolved != null) {
                    MAIN.post(onResolved);
                }
            } finally {
                transitioningUntil = 0L;
            }
        });
    }

    private static int readSoftApBand(Context context) {
        try {
            WifiManager wm = context.getSystemService(WifiManager.class);
            if (wm == null) {
                return 0;
            }
            Method getCfg = WifiManager.class.getMethod("getSoftApConfiguration");
            Object cfg = getCfg.invoke(wm);
            if (cfg == null) {
                return 0;
            }
            Method getBand = cfg.getClass().getMethod("getBand");
            Object band = getBand.invoke(cfg);
            if (band instanceof Integer) {
                return (Integer) band;
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int readSoftApChannel(Context context) {
        try {
            WifiManager wm = context.getSystemService(WifiManager.class);
            if (wm == null) {
                return 0;
            }
            Method getCfg = WifiManager.class.getMethod("getSoftApConfiguration");
            Object cfg = getCfg.invoke(wm);
            if (cfg == null) {
                return 0;
            }
            Method getChannels = cfg.getClass().getMethod("getChannels");
            Object obj = getChannels.invoke(cfg);
            if (obj instanceof SparseIntArray) {
                SparseIntArray arr = (SparseIntArray) obj;
                if (arr.size() > 0) {
                    return arr.valueAt(0);
                }
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int readStaFrequency(Context context) {
        try {
            WifiManager wm = context.getSystemService(WifiManager.class);
            if (wm == null || !wm.isWifiEnabled()) {
                return 0;
            }
            WifiInfo info = wm.getConnectionInfo();
            return info != null ? info.getFrequency() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
