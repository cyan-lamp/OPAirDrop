package com.oshare.airdrop.net;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.send.SendSession;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 个人热点（Wi-Fi SoftAP）状态监测器。
 *
 * <p># 为什么只认 {@link #WIFI_AP_STATE_ENABLED}（13）
 *
 * <p>高通 WCN7861 驱动只允许 2 路并发（无双 5 GHz SBS），且 {@code wonder0}（PASSTHRU）与
 * 个人热点（SAP）互斥：
 * <ul>
 *   <li><b>情况 1（热点已开启）</b>：系统个人热点处于已启用态（{@code WIFI_AP_STATE_ENABLED == 13}），
 *       此时隔空投送侧静默让位——发送面板隐藏雷达并居中提示、首页与磁贴保持接收关闭、不弹出接收常驻通知、
 *       {@link AwdlPower} 不尝试唤醒 {@code wonder0}。</li>
 *   <li><b>情况 2（隔空投送正在接收或传输，用户点击系统热点）</b>：内核会直接拒绝建 SAP（{@code -EPERM}），
 *       热点状态只走到 {@code ENABLING (12) → FAILED (14) / DISABLED (11)}，绝不会到达 {@code ENABLED (13)}。
 *       因此严格只认 {@code 13}，对正在进行的隔空投送接收与传输零打扰。</li>
 * </ul>
 */
public final class HotspotState {

    private static final String TAG = "OPAirDrop";

    public static final String ACTION_WIFI_AP_STATE_CHANGED =
            "android.net.wifi.WIFI_AP_STATE_CHANGED";
    public static final String EXTRA_WIFI_AP_STATE = "wifi_state";
    public static final String ACTION_TETHER_STATE_CHANGED =
            "android.net.conn.TETHER_STATE_CHANGED";
    public static final String EXTRA_ACTIVE_TETHER = "tetherArray";
    public static final String EXTRA_ACTIVE_TETHER_ALT = "activeArray";

    public static final int WIFI_AP_STATE_DISABLING = 10;
    public static final int WIFI_AP_STATE_DISABLED = 11;
    public static final int WIFI_AP_STATE_ENABLING = 12;
    public static final int WIFI_AP_STATE_ENABLED = 13;
    public static final int WIFI_AP_STATE_FAILED = 14;

    public interface Watcher {
        void onHotspotChanged(boolean active);
    }

    private static volatile Handler mainHandler;
    private static final CopyOnWriteArrayList<Watcher> WATCHERS = new CopyOnWriteArrayList<>();

    private static volatile Context appContext;
    private static volatile boolean installed;
    private static volatile boolean active;
    private static volatile Boolean broadcastActive;
    private static volatile boolean loggedProbeMethod;
    private static volatile long lastEnablingAt;
    private static volatile boolean reachedEnabledSinceEnabling;

    /** 缓存反射结果：-1 未探测，0 不可用，1 getWifiApState，2 isWifiApEnabled。 */
    private static volatile int reflectMode = -1;
    private static volatile Method reflectMethod;

    private HotspotState() {}

    /** 严格判定：只有 SoftAP 真正处于已启用态（13）才算热点冲突生效。 */
    public static boolean isEnabledApState(int wifiApState) {
        return wifiApState == WIFI_AP_STATE_ENABLED;
    }

    /** 探测到真实活跃 AP 信道时补记已进入启用态，避免关闭 2.4 GHz 热点时被误判为启动失败。 */
    static void markReachedEnabled() {
        reachedEnabledSinceEnabling = true;
        lastEnablingAt = 0L;
    }

    /**
     * 判断接口名是否属于 Wi-Fi 个人热点（SoftAP）专用接口。
     *
     * <p>排除 {@code wlan0}（常规 STA Wi-Fi）、USB/蓝牙共享（{@code rndis0}/{@code usb0}/{@code bt-pan}）
     * 以及本项目的 {@code wonder0}/{@code awdltun0}/{@code opairsharerx0}。
     */
    public static boolean isDedicatedSoftApInterface(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String lower = name.toLowerCase(Locale.US);
        if (lower.startsWith("softap") || lower.startsWith("swlan") || lower.startsWith("ap_br_")) {
            return true;
        }
        if (lower.startsWith("wlan") && lower.length() > 4 && allDigits(lower, 4)) {
            return !"wlan0".equals(lower);
        }
        if (lower.startsWith("ap") && lower.length() > 2 && allDigits(lower, 2)) {
            return true;
        }
        return false;
    }

    /** 判断 Tethering 活跃列表里是否包含 Wi-Fi 个人热点接口（包括 STA 关闭时复用 wlan0 的场景）。 */
    public static boolean hasActiveWifiTether(List<String> activeInterfaces) {
        if (activeInterfaces == null || activeInterfaces.isEmpty()) {
            return false;
        }
        for (String iface : activeInterfaces) {
            if (iface == null || iface.isEmpty()) {
                continue;
            }
            String lower = iface.toLowerCase(Locale.US);
            if (isDedicatedSoftApInterface(lower)
                    || (lower.startsWith("wlan") && lower.length() > 4 && allDigits(lower, 4))) {
                return true;
            }
        }
        return false;
    }

    private static boolean allDigits(String s, int from) {
        if (from >= s.length()) {
            return false;
        }
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** 在 {@link com.oshare.airdrop.App#onCreate} 安装一次广播监听并同步探测当前热点状态。 */
    public static void install(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (installed) {
            return;
        }
        synchronized (HotspotState.class) {
            if (installed) {
                return;
            }
            active = probeNow(app);
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_WIFI_AP_STATE_CHANGED);
            filter.addAction(ACTION_TETHER_STATE_CHANGED);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (ACTION_WIFI_AP_STATE_CHANGED.equals(action)) {
                        int state = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1);
                        CoexArbiter.invalidateCache();
                        if (state == WIFI_AP_STATE_ENABLING) {
                            lastEnablingAt = SystemClock.uptimeMillis();
                            reachedEnabledSinceEnabling = false;
                        } else if (state == WIFI_AP_STATE_ENABLED) {
                            CoexArbiter.runAsync(() -> {
                                boolean conflict = CoexArbiter.isHotspotHardConflict(app);
                                if (CoexArbiter.lastProbedApFreq() > 0) {
                                    reachedEnabledSinceEnabling = true;
                                    lastEnablingAt = 0L;
                                    broadcastActive = Boolean.TRUE;
                                    update(app, conflict, "broadcast state=13");
                                } else {
                                    Log.i(TAG, "hotspot| 忽略瞬态 state=13（iw dev 无活跃 AP 信道，等待结果）");
                                }
                            });
                        } else if (state == WIFI_AP_STATE_DISABLING) {
                            // 热点进入 DISABLING (10) 表示正在正常关闭已开启的热点，绝非启动失败，立即清除启动计时。
                            reachedEnabledSinceEnabling = true;
                            lastEnablingAt = 0L;
                            broadcastActive = Boolean.FALSE;
                            update(app, false, "broadcast state=" + state);
                        } else if (state == WIFI_AP_STATE_DISABLED
                                || state == WIFI_AP_STATE_FAILED) {
                            long enablingAt = lastEnablingAt;
                            boolean failedStart = (state == WIFI_AP_STATE_FAILED)
                                    || (state == WIFI_AP_STATE_DISABLED
                                    && !reachedEnabledSinceEnabling
                                    && enablingAt != 0L
                                    && (SystemClock.uptimeMillis() - enablingAt) <= 6000L);
                            lastEnablingAt = 0L;
                            broadcastActive = Boolean.FALSE;
                            update(app, false, "broadcast state=" + state);
                            if (failedStart && !CoexArbiter.isSuppressingYieldDialog()) {
                                if (isAirdropActive(app) && CoexArbiter.isConfiguredHotspotConflict(app)) {
                                    Log.i(TAG, "hotspot| 检测到热点开启失败(state=" + state
                                            + ")且隔空投送活跃 -> 触发反向系统弹窗");
                                    CoexArbiter.requestYieldForHotspot(app);
                                }
                            }
                        }
                    } else if (ACTION_TETHER_STATE_CHANGED.equals(action)) {
                        ArrayList<String> list = intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER);
                        if (list == null) {
                            list = intent.getStringArrayListExtra(EXTRA_ACTIVE_TETHER_ALT);
                        }
                        if (list != null) {
                            final ArrayList<String> snapshot = new ArrayList<>(list);
                            boolean wifiTether = hasActiveWifiTether(snapshot);
                            CoexArbiter.invalidateCache();
                            // 仅在状态真正成立或撤销时对齐；避免 ENABLING 阶段误判，且过滤 2.4G 可共存热点。
                            CoexArbiter.runAsync(() -> {
                                Boolean probed = probeWifiManager(app);
                                if (probed != null) {
                                    boolean conflict = probed && CoexArbiter.isHotspotHardConflict(app);
                                    update(app, conflict, "tether+wifiManager=" + probed + "/conflict=" + conflict);
                                } else {
                                    broadcastActive = wifiTether;
                                    boolean conflict = wifiTether && CoexArbiter.isHotspotHardConflict(app);
                                    update(app, conflict, "tether=" + snapshot + "/conflict=" + conflict);
                                }
                            });
                        }
                    }
                }
            };
            try {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } catch (RuntimeException fallback) {
                app.registerReceiver(receiver, filter);
            }
            installed = true;
            CoexArbiter.ensureInstalled(app);
            Log.i(TAG, "hotspot| installed active=" + active);
        }
    }

    /**
     * 隔空投送是否处于真实业务活跃态（决定热点开启冲突时是否弹出反向系统仲裁窗）。
     *
     * <p>故意不把 {@code !AwdlPower.sleeping()} 纳入判据：当接收已关、发送面板已关且无活跃传输时，
     * 即便底层仍处在 500 ms 休眠防抖/收尾途中，也不应弹仲裁窗打扰用户，直接走 {@link #update}
     * 静默触发 {@link AwdlPower#evaluate} 即可。
     */
    static boolean isAirdropActive(Context app) {
        return isAirdropActive(
                ReceiveService.running(),
                ReceiveService.manual(app),
                Listener.busy(),
                SendSession.busy(),
                SendSession.active());
    }

    static boolean isAirdropActive(boolean receiveRunning, boolean receiveManual,
            boolean listenerBusy, boolean sendBusy, boolean sendActive) {
        return receiveRunning || receiveManual || listenerBusy || sendBusy || sendActive;
    }

    /** 读取最近一次状态（无 Context 场景用）。 */
    public static boolean active() {
        Context app = appContext;
        return app != null ? active(app) : active;
    }

    /**
     * 同步读取当前个人热点是否处于已开启态。
     *
     * <p>每次通过无 root 的同步探测（优先 {@link WifiManager} 反射，受限时退回网卡枚举）复核一次，
     * 防止 ColorOS 后台广播限流导致页面/磁贴看到过期状态。
     */
    public static boolean active(Context context) {
        if (context == null) {
            return active;
        }
        Context app = context.getApplicationContext();
        appContext = app;
        boolean now = probeNow(app);
        if (now != active) {
            update(app, now, "probe");
        }
        return active;
    }

    public static void addWatcher(Watcher watcher) {
        if (watcher != null && !WATCHERS.contains(watcher)) {
            WATCHERS.add(watcher);
        }
    }

    public static void removeWatcher(Watcher watcher) {
        if (watcher != null) {
            WATCHERS.remove(watcher);
        }
    }

    /**
     * 实时判定个人热点是否处于「已开启（13）或正在启动中（12）」且构成射频硬冲突。
     * 供控制中心隔空投送磁贴点击入口调用，防止热点刚点开（ENABLING）时快点隔空投送绕过仲裁窗。
     */
    public static boolean activeOrEnabling(Context context) {
        if (context == null) {
            return active;
        }
        Context app = context.getApplicationContext();
        appContext = app;
        if (active(app)) {
            return true;
        }
        if (probeRawHotspotOrEnabling(app)) {
            return CoexArbiter.isHotspotHardConflictCached(app, () -> onRadioFreqsRefreshed(app));
        }
        return false;
    }

    private static boolean probeRawHotspotOrEnabling(Context app) {
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm != null) {
            try {
                Method m = WifiManager.class.getMethod("getWifiApState");
                Object val = m.invoke(wm);
                if (val instanceof Integer) {
                    int st = (Integer) val;
                    return st == WIFI_AP_STATE_ENABLED || st == WIFI_AP_STATE_ENABLING;
                }
            } catch (Throwable ignored) {
            }
        }
        long enablingAt = lastEnablingAt;
        if (enablingAt != 0L && (SystemClock.uptimeMillis() - enablingAt) <= 4000L) {
            return true;
        }
        return probeRawHotspot(app);
    }

    static boolean deferConflict(boolean deciding, boolean airdropActive,
            java.util.function.BooleanSupplier requestDialog) {
        return deciding || (airdropActive && requestDialog.getAsBoolean());
    }

    private static void update(Context app, boolean now, String source) {
        if (now && !active && deferConflict(CoexArbiter.isDialogOrTransitionActive(),
                isAirdropActive(app), () -> CoexArbiter.requestYieldForActiveHotspot(app))) {
            return;
        }
        applyConflict(app, now, source);
    }

    static void onYieldUnavailable(Context app) {
        // sendBroadcast can succeed with no receiver. Recheck the AP after the pending timeout.
        if (probeRawHotspot(app) && CoexArbiter.isHotspotHardConflict(app)
                && !CoexArbiter.isDialogOrTransitionActive()) {
            applyConflict(app, true, "no SystemUI acknowledgement");
        }
    }

    private static void applyConflict(Context app, boolean now, String source) {
        boolean changed;
        synchronized (HotspotState.class) {
            changed = active != now;
            active = now;
        }
        if (!changed) {
            return;
        }
        Log.i(TAG, "hotspot| active=" + now + " (" + source + ")");
        if (now) {
            // 热点真正进入 ENABLED (13)：绝不打断已在进行中的活跃收发，仅静默强制关闭空闲接收。
            if (!Listener.busy() && !SendSession.busy()) {
                if (ReceiveService.manual(app) || ReceiveService.running()) {
                    ReceiveService.setManual(app, false);
                    ReceiveService.apply(app);
                }
                AwdlPower.evaluate(app);
            }
        } else {
            AwdlPower.onHotspotCleared(app);
        }
        AirdropTile.refresh(app);
        Handler handler = mainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            mainHandler = handler;
        }
        handler.post(() -> {
            for (Watcher watcher : WATCHERS) {
                try {
                    watcher.onHotspotChanged(now);
                } catch (RuntimeException ignored) {
                    // 单个页面监听异常不应影响其余页面更新。
                }
            }
        });
    }

    /** 读取底层个人热点原始开关态（不区分频段），供仲裁器等待热点完全关闭使用。 */
    public static boolean rawActive(Context context) {
        if (context == null) {
            return active;
        }
        Context app = context.getApplicationContext();
        return probeRawHotspot(app);
    }

    static void onRadioFreqsRefreshed(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        boolean now = probeRawHotspot(app) && CoexArbiter.isHotspotHardConflict(app);
        if (now != active) {
            update(app, now, "async-probe");
        }
    }

    private static boolean probeNow(Context app) {
        if (!probeRawHotspot(app)) {
            return false;
        }
        // Unknown band is a reason to recheck, not evidence for tearing down a live link.
        // activeOrEnabling still uses the conservative preflight for explicit user actions.
        return CoexArbiter.isHotspotHardConflictCached(app, () -> onRadioFreqsRefreshed(app), active);
    }

    private static boolean probeRawHotspot(Context app) {
        Boolean fromWifi = probeWifiManager(app);
        if (fromWifi != null) {
            return fromWifi;
        }
        if (probeNetworkInterfaces(app)) {
            return true;
        }
        Boolean fromBroadcast = broadcastActive;
        return fromBroadcast != null && fromBroadcast;
    }

    /**
     * 通过 {@link WifiManager} 反射读取系统 SoftAP 状态。
     *
     * @return {@code Boolean.TRUE/FALSE} 表示权威读数；{@code null} 表示受隐藏 API 或权限限制不可用。
     */
    private static Boolean probeWifiManager(Context app) {
        WifiManager wm = app.getSystemService(WifiManager.class);
        if (wm == null) {
            return null;
        }
        int mode = reflectMode;
        if (mode == 0) {
            return null;
        }
        try {
            if (mode == -1) {
                try {
                    Method m = WifiManager.class.getMethod("getWifiApState");
                    Object val = m.invoke(wm);
                    if (val instanceof Integer) {
                        reflectMethod = m;
                        reflectMode = 1;
                        logProbeOnce("WifiManager.getWifiApState");
                        return isEnabledApState((Integer) val);
                    }
                } catch (Throwable ignored) {
                    // 尝试 isWifiApEnabled
                }
                try {
                    Method m = WifiManager.class.getMethod("isWifiApEnabled");
                    Object val = m.invoke(wm);
                    if (val instanceof Boolean) {
                        reflectMethod = m;
                        reflectMode = 2;
                        logProbeOnce("WifiManager.isWifiApEnabled");
                        return (Boolean) val;
                    }
                } catch (Throwable ignored) {
                    reflectMode = 0;
                    logProbeOnce("NetworkInterface fallback");
                    return null;
                }
                reflectMode = 0;
                logProbeOnce("NetworkInterface fallback");
                return null;
            }
            Method m = reflectMethod;
            if (m == null) {
                reflectMode = 0;
                return null;
            }
            Object val = m.invoke(wm);
            if (mode == 1 && val instanceof Integer) {
                return isEnabledApState((Integer) val);
            }
            if (mode == 2 && val instanceof Boolean) {
                return (Boolean) val;
            }
        } catch (Throwable ignored) {
            reflectMode = 0;
            logProbeOnce("NetworkInterface fallback");
        }
        return null;
    }

    /**
     * 兜底探测：通过 {@link NetworkInterface} 枚举当前 UP 且带非回环 IPv4 地址的 SoftAP 接口。
     *
     * <p>当 Wi-Fi STA 关闭时，部分机型会直接复用 {@code wlan0} 作为个人热点接口；此时
     * {@code !wm.isWifiEnabled()} 且 {@code wlan0} 带 IPv4 地址同样判为热点已开。
     */
    private static boolean probeNetworkInterfaces(Context app) {
        WifiManager wm = app.getSystemService(WifiManager.class);
        boolean staDisabled = wm != null && !wm.isWifiEnabled();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return false;
            }
            while (ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                String name = nif.getName();
                boolean candidate = isDedicatedSoftApInterface(name)
                        || (staDisabled && "wlan0".equalsIgnoreCase(name));
                if (!candidate || !nif.isUp()) {
                    continue;
                }
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 枚举失败按保守值 false（不误伤正常使用）。
        }
        return false;
    }

    private static void logProbeOnce(String method) {
        if (!loggedProbeMethod) {
            loggedProbeMethod = true;
            Log.i(TAG, "hotspot| probe source=" + method);
        }
    }
}
