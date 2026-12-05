package com.oshare.airdrop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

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
final class AwdlPower {

    private static final String TAG = "OPAirDrop";

    /** 息屏/空闲后延迟多久挂起 AWDL：1.5 秒既贴近 iPhone，又避免误触锁屏立刻点亮造成反复拆建。 */
    private static final long SLEEP_DELAY_MS = 1_500L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "opairdrop-power");
        thread.setDaemon(true);
        return thread;
    });

    private static volatile Context appContext;
    private static volatile boolean installed;
    private static volatile boolean screenOn = true;
    private static volatile boolean sleeping;
    private static volatile boolean waking;
    private static volatile Runnable pendingSleep;

    private AwdlPower() {}

    /** 在 {@link App#onCreate} 注册一次屏幕亮灭广播，并初始化当前亮屏状态。 */
    static void install(Context context) {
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
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context ctx, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String action = intent.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                        screenOn = false;
                        Log.i(TAG, "power| screen OFF");
                        ReceiveService.onScreenStateChanged(app, false);
                    } else if (Intent.ACTION_SCREEN_ON.equals(action)
                            || Intent.ACTION_USER_PRESENT.equals(action)) {
                        screenOn = true;
                        Log.i(TAG, "power| screen ON (" + action + ")");
                        ReceiveService.onScreenStateChanged(app, true);
                    }
                    evaluate(app);
                }
            };
            try {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } catch (RuntimeException fallback) {
                app.registerReceiver(receiver, filter);
            }
            installed = true;
            Log.i(TAG, "power| installed screenOn=" + screenOn);
        }
    }

    static boolean sleeping() {
        return sleeping;
    }

    static boolean waking() {
        return waking;
    }

    static boolean screenOn() {
        return screenOn;
    }

    /** 功能页完成驱动安装/建链后同步状态：此时链路刚起，处于清醒态。 */
    static void onBooted() {
        cancelSleep();
        sleeping = false;
        waking = false;
    }

    /** 无参重载：给不持 Context 的静态状态位（{@link SendSession}）调用。 */
    static void evaluate() {
        Context app = appContext;
        if (app != null) {
            evaluate(app);
        }
    }

    /** 按最新状态重新裁决 AWDL 链路应醒还是应睡。幂等、线程安全。 */
    static void evaluate(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        boolean need = needAwake(app);
        if (need) {
            cancelSleep();
            if (sleeping || (!StackKeeper.link() && driverReadyThisBoot(app))) {
                waking = true;
                StackKeeper.nudge();
                ReceiveService.refresh(app);
                AirdropTile.refresh(app);
                WORKER.execute(() -> doWake(app));
            }
            return;
        }
        if (sleeping || !driverReadyThisBoot(app)) {
            return;
        }
        scheduleSleep(app);
    }

    private static boolean needAwake(Context app) {
        boolean receiveOn = ReceiveService.listening(app);
        boolean sendOpen = SendSession.active();
        boolean busy = SendSession.busy() || Listener.busy();
        return (screenOn && receiveOn) || sendOpen || busy;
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
        Runnable task = () -> {
            pendingSleep = null;
            if (needAwake(app) || sleeping || !driverReadyThisBoot(app)) {
                return;
            }
            WORKER.execute(() -> doSleep(app));
        };
        pendingSleep = task;
        MAIN.postDelayed(task, SLEEP_DELAY_MS);
    }

    private static void doSleep(Context app) {
        if (needAwake(app) || sleeping || DriverSetup.busy()) {
            return;
        }
        Log.i(TAG, "power| suspending AWDL link (screenOn=" + screenOn
                + " receive=" + ReceiveService.listening(app)
                + " send=" + SendSession.active() + ")");
        if (ReceiveService.running()) {
            Listener.of(app).pauseAnnouncing();
        }
        DriverSetup.Result result = DriverSetup.sleep(app);
        if (result.code() == 0) {
            sleeping = true;
            waking = false;
            Log.i(TAG, "power| AWDL link sleeping (wakelocks released)");
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
        } else {
            Log.w(TAG, "power| sleep failed rc=" + result.code() + " " + result.problem());
        }
    }

    private static void doWake(Context app) {
        if (!needAwake(app) || DriverSetup.busy()) {
            waking = false;
            return;
        }
        if (!sleeping && StackKeeper.link()) {
            waking = false;
            return;
        }
        waking = true;
        Log.i(TAG, "power| waking AWDL link...");
        DriverSetup.Result result = DriverSetup.wake(app);
        waking = false;
        if (result.code() == 0) {
            sleeping = false;
            Log.i(TAG, "power| AWDL link awake");
            if (ReceiveService.running()) {
                Listener.of(app).rebindAnnouncing();
            }
            StackKeeper.nudge();
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
        } else {
            Log.w(TAG, "power| wake failed rc=" + result.code() + " " + result.problem());
            ReceiveService.refresh(app);
            AirdropTile.refresh(app);
        }
    }
}
