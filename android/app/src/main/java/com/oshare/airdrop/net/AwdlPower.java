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
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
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
     * 息屏/空闲后延迟多久挂起 AWDL。
     *
     * <p>2026-12-06：从 500 ms 调整为 1500 ms。用户关闭 AirDrop 接收时，{@code Responder.stop()}
     * 会跨 0 / 120 / 240 ms 连发 3 份 {@code TTL=0} 撤回包，而 {@code awdld} 在 Wi-Fi 共存下
     * 等待对齐对端 ch149 时隙可能耗掉 300–460 ms。原先 500 ms 就把 {@code awdld} 挂起拆掉，
     * 撤回包还没发完链路就没了，且对端随后探测 8770 端口只能等到黑洞超时而拿不到立刻的 TCP RST，
     * 导致 iPhone 分享面板要等好几秒才把我们删掉。1.5 秒既能确保撤回包与 RST 完整送达，又对息屏
     * 省电几乎无感。
     */
    private static final long SLEEP_DELAY_MS = 1200L;
    /** BLE 待机窗口到期后快速挂起 AWDL（无需等待手动关接收的 1.2s 撤回窗口）。 */
    private static final long BLE_IDLE_SLEEP_DELAY_MS = 300L;
    /** 方案 C：收到附近 Apple AirDrop BLE 敲门广播后保持 AWDL 清醒的窗口（45 秒，新敲门/传输自动续期）。 */
    private static final long BLE_WAKE_WINDOW_MS = 45_000L;
    /** 传输结束后的短冷却窗口（15 秒）：允许对方连续发第二波文件，之后快速休眠省电。 */
    private static final long POST_TRANSFER_COOLDOWN_MS = 15_000L;
    /** 手动刚打开接收开关时给 20 秒热身窗口，随后若周围无人发文件则进入 BLE 硬件监听待机。 */
    private static final long MANUAL_WARM_WINDOW_MS = 20_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "opairdrop-power");
        thread.setDaemon(true);
        return thread;
    });

    /** 电源状态机：用单一受锁枚举替代多布尔标志，消除主线程与 worker 线程之间的状态竞争。 */
    private enum State {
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
    private static volatile Runnable pendingSleep;
    private static volatile Runnable pendingBleExpire;

    private AwdlPower() {}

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
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)
                            || Intent.ACTION_USER_PRESENT.equals(action)) {
                        onScreenChange(app, true, action);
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
            Log.i(TAG, "power| installed screenOn=" + screenOn);
        }
    }

    private static void onScreenChange(Context app, boolean on, String source) {
        if (screenOn == on) {
            return;
        }
        screenOn = on;
        Log.i(TAG, "power| screen " + (on ? "ON" : "OFF") + " (" + source + ")");
        if (on && ReceiveService.listening(app)) {
            BleWakeScanner.boost(app);
        }
        ReceiveService.onScreenStateChanged(app, on);
        evaluate(app, on);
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
    }

    /** 无参重载：给不持 Context 的静态状态位（{@link SendSession}）调用。 */
    public static void evaluate() {
        Context app = appContext;
        if (app != null) {
            evaluate(app);
        }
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
        if (need) {
            cancelSleep();
            boolean shouldWake = false;
            synchronized (STATE_LOCK) {
                if (state != State.WAKING
                        && (state == State.SLEEPING || state == State.SLEEPING_OUT
                                || (!StackKeeper.link() && driverReadyThisBoot(app)))) {
                    state = State.WAKING;
                    shouldWake = true;
                }
            }
            if (shouldWake) {
                StackKeeper.nudge();
                ReceiveService.refresh(app);
                AirdropTile.refresh(app);
                WORKER.execute(() -> doWake(app));
            }
            return;
        }
        State cur = state;
        if (cur == State.SLEEPING || cur == State.SLEEPING_OUT || !driverReadyThisBoot(app)) {
            return;
        }
        scheduleSleep(app);
    }

    /** 刚手动打开接收时给一小段热身窗口，避免刚点磁贴对方立即发送时多等一次 BLE 扫描。 */
    public static void onReceiveEnabled(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        BleWakeScanner.boost(app);
        extendBleWindow(app, MANUAL_WARM_WINDOW_MS);
        evaluate(app);
    }

    /** 活跃传输结束时收敛剩余 BLE 唤醒窗口至 15 秒，允许连续传输同时避免传完后白醒 45 秒。 */
    public static void onTransferEnded(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        long cap = android.os.SystemClock.elapsedRealtime() + POST_TRANSFER_COOLDOWN_MS;
        if (bleWakeUntil > cap || bleWakeUntil < android.os.SystemClock.elapsedRealtime()) {
            bleWakeUntil = cap;
            Runnable old = pendingBleExpire;
            if (old != null) {
                MAIN.removeCallbacks(old);
            }
            Runnable expire = () -> {
                pendingBleExpire = null;
                evaluate(app);
            };
            pendingBleExpire = expire;
            MAIN.postDelayed(expire, POST_TRANSFER_COOLDOWN_MS + 250L);
        }
        evaluate(app);
    }

    /** 方案 C：{@link BleWakeScanner} 硬件过滤命中附近 Apple AirDrop 敲门广播。 */
    public static void onBleKnock(Context context, int rssi) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        boolean wasSleeping = (state == State.SLEEPING);
        extendBleWindow(app, BLE_WAKE_WINDOW_MS);
        if (wasSleeping || !StackKeeper.link()) {
            Log.i(TAG, "power| BLE knock detected (rssi=" + rssi + "), waking AWDL for "
                    + (BLE_WAKE_WINDOW_MS / 1000L) + "s");
        }
        evaluate(app);
    }

    private static void extendBleWindow(Context app, long durationMs) {
        long target = android.os.SystemClock.elapsedRealtime() + durationMs;
        if (target > bleWakeUntil) {
            bleWakeUntil = target;
        }
        Runnable old = pendingBleExpire;
        if (old != null) {
            MAIN.removeCallbacks(old);
        }
        long delay = Math.max(500L, bleWakeUntil - android.os.SystemClock.elapsedRealtime() + 250L);
        Runnable expire = () -> {
            pendingBleExpire = null;
            evaluate(app);
        };
        pendingBleExpire = expire;
        MAIN.postDelayed(expire, delay);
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

        static boolean shouldKeepAwake(boolean busy, boolean hotspotActive, boolean sendActive,
                boolean screenOn, boolean receiveListening, boolean bleScanActive,
                long nowElapsedMs, long bleWakeUntilMs) {
            if (busy) {
                return true;
            }
            if (hotspotActive) {
                return false;
            }
            if (sendActive) {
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
        Runnable old = pendingSleep;
        if (old != null) {
            MAIN.removeCallbacks(old);
            pendingSleep = null;
        }
    }

    private static void scheduleSleep(Context app) {
        if (pendingSleep != null) {
            return;
        }
        long delayMs = (screenOn && ReceiveService.listening(app) && BleWakeScanner.active())
                ? BLE_IDLE_SLEEP_DELAY_MS
                : SLEEP_DELAY_MS;
        Runnable task = () -> {
            pendingSleep = null;
            if (needAwake(app) || state == State.SLEEPING || state == State.SLEEPING_OUT
                    || !driverReadyThisBoot(app)) {
                return;
            }
            WORKER.execute(() -> doSleep(app));
        };
        pendingSleep = task;
        MAIN.postDelayed(task, delayMs);
    }

    private static void doSleep(Context app) {
        synchronized (STATE_LOCK) {
            if (needAwake(app) || state == State.SLEEPING || state == State.SLEEPING_OUT
                    || DriverSetup.busy()) {
                return;
            }
            state = State.SLEEPING_OUT;
        }
        DriverSetup.Result result;
        try {
            Log.i(TAG, "power| suspending AWDL link (screenOn=" + screenOn
                    + " receive=" + ReceiveService.listening(app)
                    + " send=" + SendSession.active() + ")");
            if (ReceiveService.running()) {
                Listener.of(app).pauseAnnouncing();
                // 留出 ~450 ms 让 Responder.stop() 刚写入 awdltun0 的首轮 TTL=0 撤回包穿过对端时隙，
                // 避免锁屏瞬间直接杀掉 awdld 导致对端仍需等 8 秒 AWDL 超时才消隐。
                try {
                    Thread.sleep(450L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            result = DriverSetup.sleep(app);
        } catch (Throwable failed) {
            synchronized (STATE_LOCK) {
                if (state == State.SLEEPING_OUT) {
                    state = State.AWAKE;
                }
            }
            throw failed;
        }
        if (result.code() == 0) {
            synchronized (STATE_LOCK) {
                state = State.SLEEPING;
            }
            Log.i(TAG, "power| AWDL link sleeping (wakelocks released)");
            // 休眠耗时约 0.5 s；若期间用户重新开了接收/亮屏/打开发送页，立即反手唤醒，绝不卡死在 sleeping。
            if (needAwake(app)) {
                Log.i(TAG, "power| needAwake flipped true during sleep, waking immediately");
                synchronized (STATE_LOCK) {
                    state = State.WAKING;
                }
                doWake(app);
                return;
            }
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
        } else {
            synchronized (STATE_LOCK) {
                if (state == State.SLEEPING_OUT) {
                    state = State.AWAKE;
                }
            }
            Log.w(TAG, "power| sleep failed rc=" + result.code() + " " + result.problem()
                    + tailOutput(result));
        }
    }

    private static void doWake(Context app) {
        if (!needAwake(app) || DriverSetup.busy()) {
            synchronized (STATE_LOCK) {
                if (state == State.WAKING) {
                    state = StackKeeper.link() ? State.AWAKE : State.SLEEPING;
                }
            }
            return;
        }
        synchronized (STATE_LOCK) {
            if (state == State.AWAKE && StackKeeper.link()) {
                return;
            }
            state = State.WAKING;
        }
        Log.i(TAG, "power| waking AWDL link...");
        // 与 awdl-stack.sh wake 并行提前拉起 BLE 广播，让附近 Apple 设备的分享面板更早锁定本机。
        if (ReceiveService.running()) {
            Listener.of(app).retryAnnouncing();
        }
        DriverSetup.Result result = DriverSetup.wake(app);
        if (result.code() == 0) {
            synchronized (STATE_LOCK) {
                state = State.AWAKE;
            }
            Log.i(TAG, "power| AWDL link awake");
            if (ReceiveService.running()) {
                Listener.of(app).rebindAnnouncing();
            }
            Peers.nudgeAwake();
            StackKeeper.nudge();
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
            // 唤醒耗时 1-2 s；若期间已息屏或关开关，补挂一次休眠裁决。
            if (!needAwake(app)) {
                scheduleSleep(app);
            }
        } else {
            synchronized (STATE_LOCK) {
                if (state == State.WAKING) {
                    state = StackKeeper.link() ? State.AWAKE : State.SLEEPING;
                }
            }
            Log.w(TAG, "power| wake failed rc=" + result.code() + " " + result.problem()
                    + tailOutput(result));
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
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
