package com.oshare.airdrop.net;

import com.oshare.airdrop.StackState;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.App;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.send.SendSession;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.display.DisplayManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * AWDL 链路按需休眠 / 秒级唤醒状态机（方案 A + B 省电核心）。
 *
 * <p># 为什么必须管这两把内核唤醒锁
 *
 * <p>只要 {@code wonder0} 与 {@code opairsharerx0} 存在，高通驱动会持续持有
 * {@code wlan_passthrough}（含 PCIe runtime PM 锁）与 {@code monitor_mode_wakelock}
 * 两把内核永久唤醒锁，导致息屏后手机无法进入深度休眠（实测离开 34 分钟持锁 33.7 分钟）。
 *
 * <p># 激活谓词（与 iOS 原生 AirDrop 一致）
 *
 * <pre>
 *   needAwake = (screenOn && ReceiveService.listening(app))
 *            || SendSession.active()
 *            || Listener.busy()
 * </pre>
 *
 * <ul>
 *   <li>任一条件为真（亮屏且 AirDrop 接收开 / 发送面板打开 / 有活跃收发传输）：立即取消休眠并
 *       调用 {@code awdl-stack.sh wake} 秒级恢复链路（不卸载内核模块、不断 Wi-Fi，约 0.5–1.2 s）。</li>
 *   <li>全部条件为假（例如息屏无活跃传输，或 10 分钟接收到期且未开发送页）：经 {@link #SLEEP_DELAY_MS}
 *       防抖后调用 {@code awdl-stack.sh sleep}，仅停 {@code awdld} 并拆 {@code wonder0}/{@code opairsharerx0}，
 *       立刻释放两把内核锁，恢复正常深度休眠。</li>
 * </ul>
 */
public final class AwdlPower {

    private static final String TAG = "OPAirDrop";

    /**
     * 关闭接收 / 关发送面板后延迟多久挂起 AWDL：
     * {@code Responder.stop()} 跨 0 / 120 / 240 ms 连发 3 份 {@code TTL=0} 撤回包，
     * 500 ms 足以让撤回包与 TCP RST 送达，无需再叠加二次等待。
     */
    private static final long SLEEP_DELAY_MS = 500L;
    /** 接收开启期间息屏的防抖延迟：doSleep 内还会等 350 ms 送出 TTL=0 撤回包，合计 ~650 ms。 */
    private static final long SCREEN_OFF_SLEEP_DELAY_MS = 300L;
    /** BLE 待机窗口到期后快速挂起 AWDL。 */
    private static final long BLE_IDLE_SLEEP_DELAY_MS = 300L;
    /** doSleep 主动停播 mDNS 后给 TTL=0 撤回包穿过对端 ch149 时隙的缓冲（ms）。 */
    private static final long GOODBYE_FLUSH_MS = 350L;
    /** 两阶段活性租约（阶段 A）：收到附近 Apple AirDrop BLE 0x0512 敲门后先给 12 秒探针确认窗。 */
    static final long BLE_PROBE_WINDOW_MS = 12_000L;
    /** 连续 BLE 敲门但无任何 mDNS / TCP 真实对端活性时的单次上限（18 秒），防止公共场所路人持续误唤醒。 */
    static final long MAX_UNVERIFIED_BLE_WINDOW_MS = 18_000L;
    /** 未核实 BLE 探针空跑超时后，对弱信号（< -62 dBm）敲门静默 30 秒（近距强信号/亮屏/手动开关即刻解除）。 */
    static final long UNVERIFIED_BLE_BACKOFF_MS = 30_000L;
    /** 贴身强信号门限（dBm）：>= -62 dBm 时穿透未核实退避，确保本机旁真机立即唤醒。 */
    static final int STRONG_KNOCK_RSSI = -62;
    /** 两阶段活性租约（阶段 B）：收到真实对端 mDNS `_airdrop._tcp` 查询或 TCP 探活后滚动续期 20 秒。 */
    static final long PEER_ACTIVITY_LEASE_MS = 20_000L;
    /** 已核实对端会话租约到期前，检查 awdld 最近 6 秒是否仍在收活跃同步对端存在帧，避免长选图时断连。 */
    private static final long DAEMON_PEER_FRESH_MS = 6_000L;
    /** 纯空口存在帧（无新 mDNS/TCP 活动时）最多续期 1 次（+20s），防止周边其他 Apple 设备后台帧导致永不休眠。 */
    private static final int MAX_DAEMON_AIR_EXTENDS = 1;
    /** 传输结束后的短冷却窗口（15 秒）：允许对方连续发第二波文件，之后快速休眠省电。 */
    private static final long POST_TRANSFER_COOLDOWN_MS = 15_000L;
    /** 手动刚打开接收开关时给 12 秒热身窗口，随后若周围无人发文件则进入 BLE 硬件监听待机。 */
    private static final long MANUAL_WARM_WINDOW_MS = 12_000L;
    /** 关闭发送面板时给 BLE 硬件扫描 3 秒交接窗口，无缝承接附近仍在发送的 iPhone。 */
    private static final long POST_SEND_HANDOFF_MS = 3_000L;
    /** 休眠态亮屏/解锁且未连 5G 时，最多每 10 分钟做一次保守的 5G 失明检查（已连 5G 或关 Wi-Fi 零开销）。 */
    private static final long HEAL_5G_CHECK_INTERVAL_MS = 10 * 60_000L;
    private static volatile long lastHeal5gCheckMs;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "opairdrop-power");
        thread.setDaemon(true);
        return thread;
    });

    /** 电源状态机：用单一受锁枚举替代多布尔标志，消除主线程与 worker 线程之间的状态竞争。 */
    enum State {
        AWAKE,
        SLEEPING_OUT,
        SLEEPING,
        WAKING
    }

    private static final Object STATE_LOCK = new Object();
    private static volatile Context appContext;
    private static volatile boolean installed;
    private static volatile boolean screenOn = true;
    private static volatile State state = State.AWAKE;
    private static volatile long lastRepairAt;
    private static volatile long bleWakeUntil;
    private static volatile long bleBurstStartAt;
    private static volatile boolean peerVerifiedThisWake;
    private static volatile int daemonAirExtends;
    private static volatile long unverifiedBackoffUntil;
    private static volatile long lastPeerLogAt;
    private static volatile Runnable pendingSleep;
    private static PowerLease lease;
    private static final Runnable CHECK_LEASE = AwdlPower::evaluate;
    private static boolean leasing;
    private static final Runnable RENEW_LEASE = () -> {
        synchronized (STATE_LOCK) {
            if (leasing) {
                renewLease();
            }
        }
    };
    private static volatile Runnable pendingBleExpire;
    /** 连续唤醒失败次数与下一次允许自动重试的时刻（elapsedRealtime），都在 {@link #STATE_LOCK} 下改。 */
    private static volatile int wakeFailures;
    private static volatile long wakeRetryAt;
    private static volatile Runnable pendingWakeRetry;

    private AwdlPower() {}

    private static void renewLease() {
        MAIN.removeCallbacks(RENEW_LEASE);
        try {
            lease.renew();
        } catch (java.io.IOException e) {
            Log.w(TAG, "power| lease update failed: " + e);
        }
        MAIN.postDelayed(RENEW_LEASE, PowerLease.TTL_MS / 2);
    }

    private static void setLease(Context app, boolean needed) {
        synchronized (STATE_LOCK) {
            if (lease == null) {
                lease = new PowerLease(app.getFilesDir(), android.os.Process.myPid());
            }
            if (leasing == needed) {
                return;
            }
            leasing = needed;
            if (needed) {
                renewLease();
            } else {
                MAIN.removeCallbacks(RENEW_LEASE);
                lease.release();
            }
        }
    }

    static boolean otherProcessActive(Context app) {
        return new PowerLease(app.getFilesDir(), android.os.Process.myPid()).otherActive();
    }

    private static void retryAfterLease() {
        MAIN.removeCallbacks(CHECK_LEASE);
        MAIN.postDelayed(CHECK_LEASE, PowerLease.TTL_MS);
    }

    /** 在 {@link App#onCreate} 注册一次屏幕亮灭广播，并初始化当前亮屏状态。 */
    public static void install(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (installed) {
            return;
        }
        synchronized (AwdlPower.class) {
            if (installed) {
                return;
            }
            PowerManager pm = app.getSystemService(PowerManager.class);
            screenOn = pm == null || pm.isInteractive();
            // ColorOS 17 的 Oplus 广播策略会以 `reason: oplus skip sp` 丢弃后台应用的
            // ACTION_SCREEN_OFF / ACTION_SCREEN_ON 广播；DisplayListener 走 DisplayManagerService
            // Binder 直连，不受 BroadcastQueue 过滤影响，作为主信号源。
            DisplayManager dm = app.getSystemService(DisplayManager.class);
            if (dm != null) {
                Display initial = dm.getDisplay(Display.DEFAULT_DISPLAY);
                if (initial != null) {
                    screenOn = initial.getState() == Display.STATE_ON;
                }
                dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                    @Override
                    public void onDisplayAdded(int displayId) {}

                    @Override
                    public void onDisplayRemoved(int displayId) {}

                    @Override
                    public void onDisplayChanged(int displayId) {
                        if (displayId != Display.DEFAULT_DISPLAY) {
                            return;
                        }
                        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
                        int state = d == null ? Display.STATE_UNKNOWN : d.getState();
                        onScreenChange(app, state == Display.STATE_ON, "display state=" + state);
                    }
                }, MAIN);
            }
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        onScreenChange(app, false, action);
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                        onScreenChange(app, true, action);
                    } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                        onUserUnlocked(app);
                    } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                        int btState = intent.getIntExtra(
                                BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                        BleWakeScanner.onBluetoothStateChanged(app, btState);
                        if (btState == BluetoothAdapter.STATE_ON && ReceiveService.running()) {
                            Listener.of(app).retryAnnouncing();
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
            boolean radioLive = isRadioLive(app);
            boolean driverReady = driverReadyThisBoot(app);
            State initial = Policy.initialState(radioLive, driverReady);
            synchronized (STATE_LOCK) {
                state = initial;
            }
            Log.i(TAG, "power| installed screenOn=" + screenOn
                    + " radioLive=" + radioLive + " tun=" + StackKeeper.link()
                    + " driverReady=" + driverReady + " state=" + initial);
            if (initial == State.AWAKE && driverReady) {
                // 进程冷启（例如被划卡重建）时若底层射频仍在线且亮屏开着接收，先给短交接窗口。
                if (screenOn && ReceiveService.listening(app)) {
                    BleWakeScanner.boost(app);
                    extendBleWindow(app, POST_SEND_HANDOFF_MS);
                }
                MAIN.post(() -> evaluate(app));
            } else if (screenOn && ReceiveService.listening(app)) {
                // 进程冷启时驱动已处于休眠态：直接拉起 BLE 硬件监听待机（不唤醒 5G AWDL）。
                MAIN.post(() -> evaluate(app));
            }
        }
    }

    /** 底层 AWDL 射频是否真正清醒：热挂起保活 awdltun0 时虽有隧道，但 daemon 已发布 sleeping。 */
    private static boolean isRadioLive(Context app) {
        return StackKeeper.link() && !DriverSetup.isDaemonSleeping(app);
    }

    private static void onScreenChange(Context app, boolean on, String source) {
        if (screenOn == on) {
            return;
        }
        screenOn = on;
        Log.i(TAG, "power| screen " + (on ? "ON" : "OFF") + " (" + source + ")");
        if (on) {
            synchronized (STATE_LOCK) {
                unverifiedBackoffUntil = 0L;
            }
            if (ReceiveService.listening(app)) {
                // 对齐 Apple 策略：亮屏仅把蓝牙硬件滤波提到 LOW_LATENCY（15s 后自动降回 BALANCED），
                // 不再每次亮屏无条件拆建 wonder0 或主动狂发 BLE 0x05 广播。
                BleWakeScanner.boost(app);
            }
        }
        evaluate(app, on);
        if (on) {
            maybeCheck5gHealth(app);
        }
    }

    private static void onUserUnlocked(Context app) {
        synchronized (STATE_LOCK) {
            unverifiedBackoffUntil = 0L;
        }
        if (!screenOn) {
            onScreenChange(app, true, Intent.ACTION_USER_PRESENT);
            return;
        }
        if (ReceiveService.listening(app)) {
            Log.i(TAG, "power| user unlocked — boosting BLE hardware scan (zero Wi-Fi wake)");
            BleWakeScanner.boost(app);
            evaluate(app, true);
        }
        maybeCheck5gHealth(app);
    }

    /**
     * 仅在 AWDL 休眠中、Wi-Fi 已开启且当前未连接 5G/6G（断连或卡在 2.4G）时触发保守的 5G 扫描自检。
     * 正常连着 5G Wi-Fi 或关闭 Wi-Fi 时直接在 Java 层返回，零 su 进程、零耗电。
     */
    private static void maybeCheck5gHealth(Context app) {
        if (state != State.SLEEPING || DriverSetup.busy() || !driverReadyThisBoot(app)) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long prev = lastHeal5gCheckMs;
        if (prev != 0 && now - prev < HEAL_5G_CHECK_INTERVAL_MS) {
            return;
        }
        try {
            WifiManager wm = app.getSystemService(WifiManager.class);
            if (wm == null || !wm.isWifiEnabled()) {
                return;
            }
            @SuppressWarnings("deprecation")
            WifiInfo info = wm.getConnectionInfo();
            if (info != null && info.getFrequency() >= 5000) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }
        lastHeal5gCheckMs = now;
        WORKER.execute(() -> {
            if (state != State.SLEEPING || DriverSetup.busy() || needAwake(app)) {
                return;
            }
            DriverSetup.Result result = DriverSetup.heal5g(app);
            if (result != null) {
                String tail = tailOutput(result);
                if (tail.contains("HEAL_5G_")) {
                    Log.i(TAG, "power| 5g-heal:" + tail);
                }
            }
        });
    }

    public static boolean sleeping() {
        return state == State.SLEEPING;
    }

    public static boolean waking() {
        return state == State.WAKING;
    }

    public static boolean screenOn() {
        return screenOn;
    }

    /** 功能页完成驱动安装/建链后同步状态：此时链路刚起，处于清醒态。 */
    public static void onBooted() {
        cancelSleep();
        synchronized (STATE_LOCK) {
            state = State.AWAKE;
        }
        clearWakeBackoff("driver booted");
    }

    /** 无参重载：给不持 Context 的静态状态位（{@link SendSession}）调用。 */
    public static void evaluate() {
        Context app = appContext;
        if (app != null) {
            evaluate(app);
        }
    }

    /** 发送页到了人眼前：这是人明确要用隔空投送，因连续唤醒失败而暂停的自动唤醒就此恢复。 */
    public static void onSendOpened() {
        clearWakeBackoff("send page opened");
        evaluate();
    }

    /**
     * 当发送页在 {@code awdltun0} 上遇到 {@code ENETUNREACH}（典型原因：Android {@code netd}
     * 刷新策略路由把 {@code pref 100 -> table 1087} 冲掉）时触发一次幂等修复。10 秒防抖。
     */
    public static void repairLink(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        State cur = state;
        if (cur == State.WAKING || cur == State.SLEEPING_OUT
                || DriverSetup.busy() || !driverReadyThisBoot(app)) {
            return;
        }
        if (cur == State.SLEEPING || !isRadioLive(app)) {
            // 隧道本身不在，不是路由被冲掉：交给 evaluate 走正常唤醒（带失败退避），
            // 不在这里另起一路 wake——那一路可能转进整套换驱动，而且不受退避约束。
            MAIN.post(() -> evaluate(app));
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRepairAt < 10_000L) {
            return;
        }
        lastRepairAt = now;
        WORKER.execute(() -> {
            if (DriverSetup.busy() || !needAwake(app)) {
                return;
            }
            Log.i(TAG, "power| repairing AWDL IPv6 policy route via wake...");
            DriverSetup.Result result = DriverSetup.wake(app);
            if (result.code() == 0) {
                Log.i(TAG, "power| AWDL route repair completed");
                Peers.nudgeAwake();
            } else {
                Log.w(TAG, "power| route repair failed rc=" + result.code() + " "
                        + result.problem() + tailOutput(result));
            }
        });
    }

    /** 按最新状态重新裁决 AWDL 链路应醒还是应睡。幂等、线程安全。 */
    public static void evaluate(Context context) {
        evaluate(context, null);
    }

    static void onHotspotCleared(Context app) {
        cancelSleep();
        evaluate(app);
    }

    private static void evaluate(Context context, Boolean explicitScreenOn) {
        Context app = context.getApplicationContext();
        appContext = app;
        if (explicitScreenOn != null) {
            screenOn = explicitScreenOn;
        } else {
            PowerManager pm = app.getSystemService(PowerManager.class);
            if (pm != null) {
                screenOn = pm.isInteractive();
            }
        }
        boolean bleScanActive = syncBleScanner(app);
        boolean need = needAwake(app, bleScanActive);
        setLease(app, need);
        if (need) {
            cancelSleep();
            boolean shouldWake = false;
            synchronized (STATE_LOCK) {
                if (state != State.WAKING && wantsWake(app)) {
                    state = State.WAKING;
                    shouldWake = true;
                }
            }
            if (shouldWake) {
                StackKeeper.nudge();
                AirdropTile.refresh(app);
                WORKER.execute(() -> doWake(app));
            }
            return;
        }
        State cur = state;
        if (cur == State.SLEEPING_OUT || !driverReadyThisBoot(app)) {
            return;
        }
        if (otherProcessActive(app)) {
            cancelSleep();
            retryAfterLease();
            return;
        }
        if (cur == State.SLEEPING) {
            if (!isRadioLive(app)) {
                return;
            }
            // 底层射频实际在线（非热挂起且 awdltun0 在），与内存态 SLEEPING 失步：
            // 对齐回 AWAKE 后走正常休眠调度，避免 awdld 空转数小时持续触发 mgmt_txrx 内核唤醒。
            synchronized (STATE_LOCK) {
                if (state != State.SLEEPING) {
                    return;
                }
                state = State.AWAKE;
            }
            Log.i(TAG, "power| reconciled stale SLEEPING state with live AWDL radio -> scheduling sleep");
        }
        scheduleSleep(app);
    }

    /** 发送传输结束时调用：保留 15 秒热身窗，避免刚发完 0.3s 就休眠导致连续发送被迫冷唤醒。 */
    public static void onSendTransferEnded() {
        Context app = appContext;
        if (app == null) {
            return;
        }
        onTransferEnded(app);
    }

    /** 发送面板关闭时：若亮屏且接收开着，给 BLE 扫描 5 秒交接窗口，无缝承接附近仍在发送的 iPhone，避免先睡再醒导致对端闪掉。 */
    public static void onSendClosed() {
        Context app = appContext;
        if (app == null) {
            return;
        }
        if (screenOn && ReceiveService.listening(app)) {
            BleWakeScanner.boost(app);
            extendBleWindow(app, POST_SEND_HANDOFF_MS);
        }
        evaluate(app);
    }

    /**
     * 该不该发起一次唤醒（调用方持 {@link #STATE_LOCK}）。
     *
     * <p>休眠途中（SLEEPING_OUT）总要接着醒回来。其余情况都要求本次开机装过驱动：卸载后、或驱动
     * 起不来时状态可能停在 SLEEPING，那时每次敲门都去 wake 只会反复跑 su，甚至转进整套换驱动。
     * 链路已经在（例如 guard 刚重建好）时，wake 只是对一下账，不受失败退避限制。
     */
    private static boolean wantsWake(Context app) {
        if (state == State.SLEEPING_OUT) {
            return true;
        }
        boolean radioLive = isRadioLive(app);
        if (state != State.SLEEPING && radioLive) {
            return false;
        }
        if (!driverReadyThisBoot(app)) {
            return false;
        }
        return radioLive || Policy.wakeAllowed(
                wakeFailures, android.os.SystemClock.elapsedRealtime(), wakeRetryAt);
    }

    /** 记一次链路没起来的唤醒失败，按 {@link Policy#wakeBackoffMs} 定下一次自动重试。 */
    private static void noteWakeFailure(Context app) {
        int failures;
        long backoff;
        synchronized (STATE_LOCK) {
            failures = ++wakeFailures;
            backoff = Policy.wakeBackoffMs(failures);
            wakeRetryAt = backoff < 0L ? Long.MAX_VALUE
                    : android.os.SystemClock.elapsedRealtime() + backoff;
        }
        if (backoff < 0L) {
            Log.w(TAG, "power| wake failed " + failures + " times in a row; automatic wake paused"
                    + " until receive is switched on, the send page opens or the driver is reinstalled");
            return;
        }
        Log.i(TAG, "power| wake failure #" + failures + "; next automatic try in "
                + (backoff / 1000L) + "s");
        synchronized (STATE_LOCK) {
            if (wakeFailures == 0) {
                return;
            }
            Runnable old = pendingWakeRetry;
            if (old != null) {
                MAIN.removeCallbacks(old);
            }
            Runnable[] holder = new Runnable[1];
            Runnable retry = () -> {
                synchronized (STATE_LOCK) {
                    if (pendingWakeRetry == holder[0]) {
                        pendingWakeRetry = null;
                    }
                }
                evaluate(app);
            };
            holder[0] = retry;
            pendingWakeRetry = retry;
            MAIN.postDelayed(retry, backoff + 100L);
        }
    }

    private static void clearWakeBackoff(String why) {
        synchronized (STATE_LOCK) {
            Runnable old = pendingWakeRetry;
            if (old != null) {
                MAIN.removeCallbacks(old);
                pendingWakeRetry = null;
            }
            if (wakeFailures == 0) {
                return;
            }
            wakeFailures = 0;
            wakeRetryAt = 0L;
        }
        Log.i(TAG, "power| wake backoff cleared (" + why + ")");
    }

    /** 刚手动打开接收时给一小段热身窗口，避免刚点磁贴对方立即发送时多等一次 BLE 扫描。 */
    public static void onReceiveEnabled(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        clearWakeBackoff("receive switched on");
        synchronized (STATE_LOCK) {
            unverifiedBackoffUntil = 0L;
            bleBurstStartAt = 0L;
            peerVerifiedThisWake = true;
            daemonAirExtends = 0;
        }
        BleWakeScanner.boost(app);
        extendBleWindow(app, MANUAL_WARM_WINDOW_MS);
        evaluate(app);
    }

    /** 活跃传输结束时将唤醒窗口刷新为完整冷却期（15 秒），避免租约恰好剩余 1-2 秒导致传完立刻休眠、对端面板短暂消失。 */
    public static void onTransferEnded(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        long now = android.os.SystemClock.elapsedRealtime();
        long cap = now + POST_TRANSFER_COOLDOWN_MS;
        synchronized (STATE_LOCK) {
            peerVerifiedThisWake = true;
            daemonAirExtends = MAX_DAEMON_AIR_EXTENDS;
            bleBurstStartAt = 0L;
            unverifiedBackoffUntil = 0L;
            bleWakeUntil = cap;
            scheduleBleExpireLocked(app, POST_TRANSFER_COOLDOWN_MS + 250L);
        }
        evaluate(app);
    }

    /**
     * 两阶段活性租约（阶段 B）：收到真实对端 mDNS {@code _airdrop._tcp} 查询或入站 TCP 探活，
     * 解除未核实上限并滚动续期 20 秒，确保对端长选图不中途断连。
     */
    public static void onPeerActivity(Context context, String source) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        long now = android.os.SystemClock.elapsedRealtime();
        boolean logNow;
        synchronized (STATE_LOCK) {
            peerVerifiedThisWake = true;
            daemonAirExtends = 0;
            bleBurstStartAt = 0L;
            unverifiedBackoffUntil = 0L;
            logNow = now - lastPeerLogAt >= 5_000L;
            if (logNow) {
                lastPeerLogAt = now;
            }
        }
        if (logNow) {
            Log.i(TAG, "power| peer activity (" + source + "), rolling lease +"
                    + (PEER_ACTIVITY_LEASE_MS / 1000L) + "s");
        }
        extendBleWindow(app, PEER_ACTIVITY_LEASE_MS);
    }

    /**
     * 两阶段活性租约（阶段 A）：{@link BleWakeScanner} 硬件过滤命中 Apple {@code 0x004c/0x0512} 敲门广播。
     * 先给 12 秒探针窗（无真实对端活性上限 18 秒），避免路人误敲门白醒 45 秒。
     */
    public static void onBleKnock(Context context, int rssi) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        long now = android.os.SystemClock.elapsedRealtime();
        synchronized (STATE_LOCK) {
            if (!Policy.allowBleKnock(rssi, now, unverifiedBackoffUntil)) {
                return;
            }
            if (!peerVerifiedThisWake && bleBurstStartAt == 0L) {
                bleBurstStartAt = now;
            }
            long target = Policy.computeBleKnockDeadline(
                    now, bleWakeUntil, bleBurstStartAt, peerVerifiedThisWake);
            if (target <= now) {
                // 未核实敲门已触及 18 秒上限，静待本次窗口自然休眠，不再无限续期。
                return;
            }
            if (target > bleWakeUntil) {
                bleWakeUntil = target;
                scheduleBleExpireLocked(app, Math.max(500L, bleWakeUntil - now + 250L));
            }
        }
        State current = state;
        // 已清醒且射频在线，或正在唤醒中：纯续期窗口，避免每条敲门广播重复触发 evaluate/syncBleScanner。
        if ((current == State.AWAKE && isRadioLive(app)) || current == State.WAKING) {
            return;
        }
        if (!isRadioLive(app) && !Policy.wakeAllowed(
                wakeFailures, now, wakeRetryAt)) {
            // 失败退避中：窗口照样续，到点的那次重试会读到它；这里不再每 3 秒刷一行日志。
            return;
        }
        Log.i(TAG, "power| BLE knock detected (rssi=" + rssi + "), waking AWDL for "
                + (BLE_PROBE_WINDOW_MS / 1000L) + "s probe");
        evaluate(app);
    }

    private static void extendBleWindow(Context app, long durationMs) {
        synchronized (STATE_LOCK) {
            long now = android.os.SystemClock.elapsedRealtime();
            long target = now + durationMs;
            if (target > bleWakeUntil) {
                bleWakeUntil = target;
            }
            scheduleBleExpireLocked(app, Math.max(500L, bleWakeUntil - now + 250L));
        }
    }

    private static void scheduleBleExpireLocked(Context app, long delayMs) {
        Runnable old = pendingBleExpire;
        if (old != null) {
            MAIN.removeCallbacks(old);
        }
        Runnable[] holder = new Runnable[1];
        Runnable expire = () -> onBleLeaseExpired(app, holder[0]);
        holder[0] = expire;
        pendingBleExpire = expire;
        MAIN.postDelayed(expire, delayMs);
    }

    private static void onBleLeaseExpired(Context app, Runnable self) {
        long now = android.os.SystemClock.elapsedRealtime();
        boolean verified;
        synchronized (STATE_LOCK) {
            if (pendingBleExpire == self) {
                pendingBleExpire = null;
            }
            if (now < bleWakeUntil) {
                scheduleBleExpireLocked(app, Math.max(500L, bleWakeUntil - now + 250L));
                return;
            }
            verified = peerVerifiedThisWake;
        }
        // 已核实过 AirDrop 对端的会话，到期前复核一次 awdld 最近 6 秒是否仍在收活跃同步对端存在帧，
        // 防止对端开着分享面板长选图（已暂停 BLE 与 mDNS 查询）时中途闪退；
        // 但纯空口存在帧最多续期 MAX_DAEMON_AIR_EXTENDS 次，避免周边其他 Apple 设备导致永不休眠。
        boolean allowAirExtend;
        synchronized (STATE_LOCK) {
            allowAirExtend = verified && daemonAirExtends < MAX_DAEMON_AIR_EXTENDS;
        }
        if (allowAirExtend && screenOn && ReceiveService.listening(app)
                && !HotspotState.active(app)
                && DriverSetup.lastDaemonPeerActivityAgeMs(app) <= DAEMON_PEER_FRESH_MS) {
            int used;
            synchronized (STATE_LOCK) {
                used = ++daemonAirExtends;
            }
            Log.i(TAG, "power| live AWDL peer still present on air, extending lease +"
                    + (PEER_ACTIVITY_LEASE_MS / 1000L) + "s (" + used + "/" + MAX_DAEMON_AIR_EXTENDS + ")");
            extendBleWindow(app, PEER_ACTIVITY_LEASE_MS);
            return;
        }
        synchronized (STATE_LOCK) {
            if (!verified && bleBurstStartAt > 0L) {
                unverifiedBackoffUntil = now + UNVERIFIED_BLE_BACKOFF_MS;
                Log.i(TAG, "power| unverified BLE probe expired with no peer activity; sleeping (weak-knock backoff "
                        + (UNVERIFIED_BLE_BACKOFF_MS / 1000L) + "s)");
            }
            bleBurstStartAt = 0L;
            peerVerifiedThisWake = false;
            daemonAirExtends = 0;
        }
        evaluate(app);
    }

    /** 显式同步 BLE 硬件扫描开关（有副作用，仅由 {@link #evaluate} 统一调用）。 */
    private static boolean syncBleScanner(Context app) {
        boolean busy = SendSession.busy() || Listener.busy();
        boolean receiveOn = ReceiveService.listening(app);
        boolean hotspotOn = HotspotState.active(app);
        boolean sendOpen = SendSession.active();
        boolean wantBleScan = screenOn && receiveOn && !hotspotOn && !busy && !sendOpen
                && BleWakeScanner.enabled(app);
        return BleWakeScanner.sync(app, wantBleScan);
    }

    /** 纯判断：当前是否需要 AWDL 保持清醒，无任何副作用。 */
    private static boolean needAwake(Context app) {
        return needAwake(app, BleWakeScanner.active());
    }

    private static boolean needAwake(Context app, boolean bleScanActive) {
        return Policy.shouldKeepAwake(
                SendSession.busy() || Listener.busy(),
                HotspotState.active(app),
                SendSession.active(),
                screenOn,
                ReceiveService.listening(app),
                bleScanActive,
                android.os.SystemClock.elapsedRealtime(),
                bleWakeUntil);
    }

    /** Pure policy logic for AWDL wake/sleep arbitration (unit-testable without Android Looper). */
    static final class Policy {
        private Policy() {}

        static boolean canYieldToHotspot(boolean warnedBusy, boolean busy, boolean otherLease,
                boolean driverBusy) {
            return !driverBusy && !otherLease && (!busy || warnedBusy);
        }

        /**
         * 唤醒连续失败后的自动重试间隔：第 1 次失败后等 30 秒，第 2 次后等 2 分钟，
         * 第 {@link #WAKE_PAUSE_AFTER} 次后暂停自动唤醒，等人手动开接收、打开发送页或重装驱动。
         *
         * <p>没有这一层时，失败后状态回到 SLEEPING，附近 iPhone 的 BLE 敲门（节流 3 秒）每次都会
         * 再试一遍；而 su 回退的 wake 遇到「驱动在、wonder phy 不在」会转进整套 cmd_boot，
         * 结果就是反复换驱动、反复断用户的 Wi-Fi。
         *
         * <p>放在 Policy 里而不是外层：外层类一初始化就要建主线程 Handler，JVM 单测里会直接失败。
         */
        private static final long[] WAKE_BACKOFF_MS = {30_000L, 120_000L};
        private static final int WAKE_PAUSE_AFTER = 3;

        /**
         * 连续失败 {@code failures} 次之后要等多久才自动重试：0 表示不用等，
         * -1 表示暂停自动唤醒（等人手动开接收、打开发送页或重装驱动）。
         */
        static long wakeBackoffMs(int failures) {
            if (failures <= 0) {
                return 0L;
            }
            if (failures >= WAKE_PAUSE_AFTER) {
                return -1L;
            }
            return WAKE_BACKOFF_MS[Math.min(failures, WAKE_BACKOFF_MS.length) - 1];
        }

        /** 链路没起来时，按失败退避判断此刻能不能再自动试一次唤醒。 */
        static boolean wakeAllowed(int failures, long nowElapsedMs, long retryAtMs) {
            long backoff = wakeBackoffMs(failures);
            if (backoff == 0L) {
                return true;
            }
            return backoff > 0L && nowElapsedMs >= retryAtMs;
        }

        /**
         * 进程冷启时根据真实隧道与驱动状态确定电源初始态：
         * 驱动已装但 {@code awdltun0} 不在，说明上一进程已将 AWDL 置入休眠态，初始化为 {@link State#SLEEPING}
         * 以避免内存态卡在 {@link State#AWAKE} 导致磁贴状态失真或热点误判；驱动未装时保持 {@link State#AWAKE}
         * 使磁贴按「链路缺失」提示前往功能页建链。
         */
        static State initialState(boolean radioLive, boolean driverReadyThisBoot) {
            return (!radioLive && driverReadyThisBoot) ? State.SLEEPING : State.AWAKE;
        }

        /** 未核实退避期间是否放行当前 BLE 敲门（贴身强信号 >= -62 dBm 始终穿透）。 */
        static boolean allowBleKnock(int rssi, long nowElapsedMs, long backoffUntilMs) {
            if (backoffUntilMs <= nowElapsedMs) {
                return true;
            }
            return rssi != 0 && rssi >= STRONG_KNOCK_RSSI;
        }

        /** 计算两阶段 BLE 敲门截止时刻：未核实前封顶 burstStart + 18s，核实后正常滚动。 */
        static long computeBleKnockDeadline(long nowElapsedMs, long currentUntilMs,
                long burstStartMs, boolean peerVerified) {
            if (peerVerified) {
                return Math.max(currentUntilMs, nowElapsedMs + BLE_PROBE_WINDOW_MS);
            }
            long start = burstStartMs > 0L ? burstStartMs : nowElapsedMs;
            long cap = start + MAX_UNVERIFIED_BLE_WINDOW_MS;
            if (nowElapsedMs >= cap) {
                return currentUntilMs;
            }
            return Math.min(cap, Math.max(currentUntilMs, nowElapsedMs + BLE_PROBE_WINDOW_MS));
        }

        static boolean shouldKeepAwake(boolean busy, boolean hotspotActive, boolean sendActive,
                boolean screenOn, boolean receiveListening, boolean bleScanActive,
                long nowElapsedMs, long bleWakeUntilMs) {
            if (busy) {
                return true;
            }
            if (hotspotActive) {
                return false;
            }
            if (sendActive && screenOn) {
                return true;
            }
            if (screenOn && receiveListening) {
                if (bleScanActive) {
                    return nowElapsedMs < bleWakeUntilMs;
                }
                return true;
            }
            return false;
        }
    }

    /** 本次开机已装过自建驱动才值得 sleep/wake；未装驱动时绝不无端跑 su。 */
    private static boolean driverReadyThisBoot(Context app) {
        StackState.State state = StackState.read(app.getFilesDir());
        return state.present() && !state.stale() && !state.failed();
    }

    private static void cancelSleep() {
        synchronized (STATE_LOCK) {
            MAIN.removeCallbacks(CHECK_LEASE);
            Runnable old = pendingSleep;
            if (old != null) {
                MAIN.removeCallbacks(old);
                pendingSleep = null;
            }
        }
    }

    private static void scheduleSleep(Context app) {
        long delayMs;
        if (screenOn && ReceiveService.listening(app) && BleWakeScanner.active()) {
            delayMs = BLE_IDLE_SLEEP_DELAY_MS;
        } else if (!screenOn && ReceiveService.listening(app)) {
            delayMs = SCREEN_OFF_SLEEP_DELAY_MS;
        } else {
            delayMs = SLEEP_DELAY_MS;
        }
        synchronized (STATE_LOCK) {
            if (pendingSleep != null) {
                return;
            }
            Runnable task = new Runnable() {
                @Override public void run() {
                    WORKER.execute(() -> doSleep(app, this));
                }
            };
            pendingSleep = task;
            MAIN.postDelayed(task, delayMs);
        }
    }

    private static void doSleep(Context app, Runnable task) {
        if (pendingSleep != task) {
            return;
        }
        boolean idle = !needAwake(app) && driverReadyThisBoot(app);
        boolean leased = otherProcessActive(app);
        synchronized (STATE_LOCK) {
            if (pendingSleep != task) {
                return;
            }
            if (leased || !idle || state != State.AWAKE || DriverSetup.busy()) {
                pendingSleep = null;
                if (leased) {
                    retryAfterLease();
                }
                return;
            }
            state = State.SLEEPING_OUT;
        }
        DriverSetup.Result result = null;
        boolean rebind = false;
        try {
            Log.i(TAG, "power| suspending AWDL link (screenOn=" + screenOn
                    + " receive=" + ReceiveService.listening(app)
                    + " send=" + SendSession.active() + ")");
            rebind = ReceiveService.running();
            if (rebind && Listener.of(app).pauseAnnouncing()) {
                // 仅在确实刚停掉活跃 Responder 并发出 TTL=0 撤回包时，留出 ~350 ms 穿过对端 ch149 时隙。
                try {
                    Thread.sleep(GOODBYE_FLUSH_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            // A wake or a cancelled conflict can arrive during the goodbye flush.
            boolean abort = needAwake(app) || otherProcessActive(app) || DriverSetup.busy();
            synchronized (STATE_LOCK) {
                abort |= pendingSleep != task || state != State.SLEEPING_OUT;
                if (pendingSleep == task) {
                    pendingSleep = null;
                }
                if (abort && state == State.SLEEPING_OUT) {
                    state = State.AWAKE;
                }
            }
            if (abort) {
                MAIN.post(() -> evaluate(app));
                return;
            }
            result = DriverSetup.sleep(app);
        } finally {
            if (result == null || result.code() != 0) {
                synchronized (STATE_LOCK) {
                    if (pendingSleep == task) {
                        pendingSleep = null;
                    }
                    if (state == State.SLEEPING_OUT) {
                        state = State.AWAKE;
                    }
                }
                if (rebind && ReceiveService.running()) {
                    Listener.of(app).rebindAnnouncing();
                }
            }
        }
        if (result.code() == 0) {
            boolean alreadyWaking = false;
            synchronized (STATE_LOCK) {
                bleBurstStartAt = 0L;
                peerVerifiedThisWake = false;
                if (state == State.WAKING) {
                    alreadyWaking = true;
                } else {
                    state = State.SLEEPING;
                }
            }
            Log.i(TAG, "power| AWDL link sleeping (wakelocks released)");
            if (alreadyWaking) {
                Log.i(TAG, "power| wake already queued during sleep, deferring to queued doWake");
                return;
            }
            // 休眠耗时约 0.5 s；若期间用户重新开了接收/亮屏/打开发送页，立即反手唤醒，绝不卡死在 sleeping。
            if (needAwake(app)) {
                boolean wakeInline = false;
                synchronized (STATE_LOCK) {
                    if (state == State.SLEEPING) {
                        state = State.WAKING;
                        wakeInline = true;
                    }
                }
                if (wakeInline) {
                    Log.i(TAG, "power| needAwake flipped true during sleep, waking immediately");
                    doWake(app);
                    return;
                }
            }
            AirdropTile.refresh(app);
        } else {
            if (result.code() == DriverSetup.SLEEP_DEFERRED_RC) {
                MAIN.postDelayed(() -> evaluate(app), 2_000L);
                return;
            }
            Log.w(TAG, "power| sleep failed rc=" + result.code() + " " + result.problem()
                    + tailOutput(result));
        }
    }

    private static void doWake(Context app) {
        if (!needAwake(app) || DriverSetup.busy()) {
            synchronized (STATE_LOCK) {
                if (state == State.WAKING) {
                    state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                }
            }
            return;
        }
        synchronized (STATE_LOCK) {
            if (state == State.AWAKE && isRadioLive(app)) {
                return;
            }
            state = State.WAKING;
        }
        DriverSetup.Result result = null;
        boolean completed = false;
        try {
            Log.i(TAG, "power| waking AWDL link...");
            // 与 DriverSetup.wake 并行预热 4 秒短脉冲 BLE（仅在本次唤醒确实有接收需求时发出）。
            if (ReceiveService.running()) {
                Listener.of(app).prewarmBle();
            }
            result = DriverSetup.wake(app);
            completed = true;
        } finally {
            if (!completed) {
                synchronized (STATE_LOCK) {
                    if (state == State.WAKING) {
                        state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                    }
                }
            }
        }
        boolean liveAfter = isRadioLive(app);
        if (result.code() == 0 && liveAfter) {
            synchronized (STATE_LOCK) {
                state = State.AWAKE;
            }
            clearWakeBackoff("wake ok");
            Log.i(TAG, "power| AWDL link awake");
            if (ReceiveService.running()) {
                Listener.of(app).rebindAnnouncing();
            }
            Peers.nudgeAwake();
            StackKeeper.nudge();
            AirdropTile.refresh(app);
            // 唤醒期间若已息屏或关开关，补挂一次休眠裁决。
            if (!needAwake(app)) {
                scheduleSleep(app);
            }
        } else {
            synchronized (STATE_LOCK) {
                if (state == State.WAKING) {
                    state = liveAfter ? State.AWAKE : State.SLEEPING;
                }
            }
            Log.w(TAG, "power| wake failed rc=" + result.code()
                    + " radioLive=" + liveAfter + " tun=" + StackKeeper.link() + " " + result.problem()
                    + tailOutput(result));
            if (!liveAfter) {
                noteWakeFailure(app);
            }
            AirdropTile.refresh(app);
        }
    }

    /** 默认 AWDL 5 GHz 社交信道（ch 149 / 5745 MHz，中国大陆与北美）。 */
    public static final int SOCIAL_FREQ_CH149 = 5745;
    /** 备选 AWDL 5 GHz 社交信道（ch 44 / 5220 MHz，日欧港等海外苹果设备）。 */
    public static final int SOCIAL_FREQ_CH44 = 5220;

    /**
     * 读取当前生效的 AWDL 社交信道频率（MHz）：读取应用私有目录下的 {@code files/social-freq}，
     * 值为 {@code 5220} 时返回 {@link #SOCIAL_FREQ_CH44}，否则默认返回 {@link #SOCIAL_FREQ_CH149}。
     */
    public static int activeSocialFreq(Context context) {
        if (context == null) {
            return SOCIAL_FREQ_CH149;
        }
        try {
            java.io.File f = new java.io.File(context.getApplicationContext().getFilesDir(), "social-freq");
            if (!f.isFile()) {
                return SOCIAL_FREQ_CH149;
            }
            String v = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return "5220".equals(v) ? SOCIAL_FREQ_CH44 : SOCIAL_FREQ_CH149;
        } catch (Throwable ignored) {
            return SOCIAL_FREQ_CH149;
        }
    }

    /** 信道热切换完成回调（总在主线程触发）。 */
    public interface SwitchCallback {
        void onComplete(boolean ok, boolean hotSwitched);
    }

    /**
     * 新版驱动已加载时的快速热切社交信道（149 ↔ 44）：
     * <ul>
     *   <li>若 AWDL 当前处于休眠态（{@code wonder0} 已释放），直接成功返回，下次唤醒自动按新
     *       {@code social-freq} 建链；</li>
     *   <li>若 AWDL 当前清醒，在 {@link #WORKER} 串行队列里执行一次轻量 {@code sleep + wake}
     *       （优先走 {@code awdld} 的零 {@code su} 控制通道，仅重建 {@code wonder0} 与
     *       {@code awdltun0}，不卸载内核模块、不断开 Wi-Fi），并立即重绑 mDNS 与对端浏览。</li>
     * </ul>
     */
    public static void switchSocialChannel(Context context, SwitchCallback callback) {
        if (context == null) {
            if (callback != null) {
                MAIN.post(() -> callback.onComplete(false, false));
            }
            return;
        }
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            if (DriverSetup.busy()) {
                Log.w(TAG, "power| channel switch skipped: driver setup busy");
                if (callback != null) {
                    MAIN.post(() -> callback.onComplete(false, false));
                }
                return;
            }
            DriverSetup.syncRuntimeScripts(app);
            boolean wasRadioLive = isRadioLive(app);
            if (!StackKeeper.link() && !wasRadioLive) {
                Log.i(TAG, "power| social channel updated while fully asleep; takes effect on next wake");
                if (callback != null) {
                    MAIN.post(() -> callback.onComplete(true, false));
                }
                return;
            }
            if (!wasRadioLive) {
                // 热挂起中（wonder0 仍保活旧信道）：做一次 sleep-full 拆掉旧 wonder0，让下次唤醒直接建新信道。
                Log.i(TAG, "power| tearing down hot-suspended wonder0 for new social channel...");
                DriverSetup.Result fullSleep = DriverSetup.sleepFull(app);
                boolean okSleep = fullSleep.code() == 0;
                if (callback != null) {
                    MAIN.post(() -> callback.onComplete(okSleep, false));
                }
                return;
            }
            cancelSleep();
            synchronized (STATE_LOCK) {
                state = State.SLEEPING_OUT;
            }
            boolean ok = false;
            try {
                Log.i(TAG, "power| hot-switching AWDL social channel (sleep-full + wake)...");
                if (ReceiveService.running()) {
                    Listener.of(app).pauseAnnouncing();
                }
                DriverSetup.Result sleepRes = DriverSetup.sleepFull(app);
                if (sleepRes.code() != 0) {
                    Log.w(TAG, "power| channel switch sleep failed rc=" + sleepRes.code()
                            + " " + sleepRes.problem() + tailOutput(sleepRes));
                    synchronized (STATE_LOCK) {
                        state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                    }
                } else {
                    synchronized (STATE_LOCK) {
                        state = State.WAKING;
                    }
                    if (ReceiveService.running()) {
                        Listener.of(app).prewarmBle();
                    }
                    DriverSetup.Result wakeRes = DriverSetup.wake(app);
                    if (wakeRes.code() == 0 && isRadioLive(app)) {
                        synchronized (STATE_LOCK) {
                            state = State.AWAKE;
                        }
                        clearWakeBackoff("channel switch ok");
                        Log.i(TAG, "power| AWDL social channel hot-switched ok");
                        if (ReceiveService.running()) {
                            Listener.of(app).rebindAnnouncing();
                        }
                        Peers.nudgeAwake();
                        StackKeeper.nudge();
                        AirdropTile.refresh(app);
                        if (!needAwake(app)) {
                            scheduleSleep(app);
                        }
                        ok = true;
                    } else {
                        synchronized (STATE_LOCK) {
                            state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                        }
                        Log.w(TAG, "power| channel switch wake failed rc=" + wakeRes.code()
                                + " radioLive=" + isRadioLive(app) + " " + wakeRes.problem()
                                + tailOutput(wakeRes));
                        AirdropTile.refresh(app);
                    }
                }
            } catch (Throwable failed) {
                synchronized (STATE_LOCK) {
                    state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                }
                Log.w(TAG, "power| channel switch exception: " + failed);
            }
            final boolean success = ok;
            if (callback != null) {
                MAIN.post(() -> callback.onComplete(success, success));
            }
        });
    }

    private static final long ROTATE_AFTER_ABORT_DELAY_MS = 1600L;
    private static Runnable pendingIdentityRotate;

    /**
     * 传输被用户取消或异常中断后，后台轮换本机 AWDL MAC 与 EUI-64 link-local IPv6。
     *
     * <p>原因：iPhone XNU 内核按目的 IPv6 地址缓存 TCP {@code rmx_ssthresh}（约 10 分钟）。
     * 一旦某次大文件传输在低速/掉速瞬间被取消或 Broken pipe，iPhone 会把极低的 {@code ssthresh}
     * （实测 12 MSS）记在固定 {@code fe80::} 路由里，导致后续多次接收全部被迫在 12 MSS 退出慢启动、
     * 线性爬坡 16 秒。仅在异常中止后轮换 MAC（正常完成仍复用热缓存），既保住正常连传的 2 秒起飞，
     * 又彻底避免取消后的脏缓存污染。
     */
    public static void rotateIdentityAfterAbort(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        MAIN.post(() -> {
            if (pendingIdentityRotate != null) {
                MAIN.removeCallbacks(pendingIdentityRotate);
            }
            pendingIdentityRotate = () -> {
                pendingIdentityRotate = null;
                WORKER.execute(() -> performIdentityRotate(app));
            };
            MAIN.postDelayed(pendingIdentityRotate, ROTATE_AFTER_ABORT_DELAY_MS);
        });
    }

    private static void performIdentityRotate(Context app) {
        if (Listener.busy() || SendSession.active()) {
            Log.i(TAG, "power| skip MAC rotate after abort: another transfer is active");
            return;
        }
        if (DriverSetup.busy()) {
            Log.i(TAG, "power| skip MAC rotate after abort: driver setup busy");
            return;
        }
        java.io.File macFile = new java.io.File(app.getFilesDir(), "awdl-mac");
        boolean deleted = !macFile.exists() || macFile.delete();
        if (!deleted) {
            Log.w(TAG, "power| failed to remove awdl-mac before rotate");
            return;
        }
        boolean wasRadioLive = isRadioLive(app);
        if (!StackKeeper.link() && !wasRadioLive) {
            Log.i(TAG, "power| cleared awdl-mac while fully asleep; new MAC applies on next wake");
            return;
        }
        if (!wasRadioLive) {
            Log.i(TAG, "power| tearing down hot-suspended wonder0 to rotate AWDL MAC after abort...");
            DriverSetup.sleepFull(app);
            return;
        }
        cancelSleep();
        synchronized (STATE_LOCK) {
            state = State.SLEEPING_OUT;
        }
        try {
            Log.i(TAG, "power| rotating AWDL MAC/IPv6 after aborted transfer (sleep-full + wake)...");
            if (ReceiveService.running()) {
                Listener.of(app).pauseAnnouncing();
            }
            DriverSetup.Result sleepRes = DriverSetup.sleepFull(app);
            if (sleepRes.code() != 0) {
                Log.w(TAG, "power| MAC rotate sleep-full failed rc=" + sleepRes.code()
                        + " " + sleepRes.problem() + tailOutput(sleepRes));
                synchronized (STATE_LOCK) {
                    state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                }
                return;
            }
            synchronized (STATE_LOCK) {
                state = State.WAKING;
            }
            if (ReceiveService.running()) {
                Listener.of(app).prewarmBle();
            }
            DriverSetup.Result wakeRes = DriverSetup.wake(app);
            if (wakeRes.code() == 0 && isRadioLive(app)) {
                synchronized (STATE_LOCK) {
                    state = State.AWAKE;
                }
                clearWakeBackoff("mac rotate ok");
                Log.i(TAG, "power| rotated AWDL MAC/IPv6 after abort ok");
                if (ReceiveService.running()) {
                    Listener.of(app).rebindAnnouncing();
                }
                Peers.nudgeAwake();
                StackKeeper.nudge();
                AirdropTile.refresh(app);
                if (!needAwake(app)) {
                    scheduleSleep(app);
                }
            } else {
                synchronized (STATE_LOCK) {
                    state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
                }
                Log.w(TAG, "power| MAC rotate wake failed rc=" + wakeRes.code()
                        + " radioLive=" + isRadioLive(app) + " " + wakeRes.problem()
                        + tailOutput(wakeRes));
                AirdropTile.refresh(app);
            }
        } catch (Throwable failed) {
            synchronized (STATE_LOCK) {
                state = isRadioLive(app) ? State.AWAKE : State.SLEEPING;
            }
            Log.w(TAG, "power| MAC rotate exception: " + failed);
        }
    }

    private static String tailOutput(DriverSetup.Result result) {
        java.util.List<String> lines = result.lines();
        if (lines == null || lines.isEmpty()) {
            return "";
        }
        int start = Math.max(0, lines.size() - 6);
        StringBuilder sb = new StringBuilder(" [");
        for (int i = start; i < lines.size(); i++) {
            if (i > start) {
                sb.append(" | ");
            }
            sb.append(lines.get(i));
        }
        sb.append(']');
        return sb.toString();
    }
}
