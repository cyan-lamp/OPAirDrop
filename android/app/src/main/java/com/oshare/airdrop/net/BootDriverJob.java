package com.oshare.airdrop.net;

import com.oshare.airdrop.AirdropTile;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.SettingsScreen;
import com.oshare.airdrop.StackState;
import com.oshare.airdrop.ui.SettingsFile;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;

import java.io.File;
import java.net.NetworkInterface;

/**
 * 开机自动加载驱动的短时后台任务。
 *
 * <p>使用 {@link JobService} 既避免 BroadcastReceiver 10 秒超时，又不受 Android 15+
 * 开机广播限制直接拉起前台服务的影响；加载完成后立即交由 {@link AwdlPower#evaluate}
 * 按需休眠释放内核唤醒锁。
 */
public final class BootDriverJob extends JobService {
    private static final String TAG = "OPAirDrop";
    private static final int WLAN_WAIT_ATTEMPTS = 14;
    private static final long WLAN_POLL_MS = 1_500L;

    private volatile boolean cancelled;

    @Override
    public boolean onStartJob(JobParameters params) {
        cancelled = false;
        Context app = getApplicationContext();
        Log.i(TAG, "boot-driver| job started mode=" + BootDriver.mode(app));
        com.oshare.airdrop.AppExecutors.io().execute(() -> runBringUp(app, params));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        cancelled = true;
        return false;
    }

    private void runBringUp(Context app, JobParameters params) {
        boolean adoptedLock = false;
        try {
            if (!BootDriver.enabled(app)) {
                Log.i(TAG, "boot-driver| skipped: toggle disabled");
                return;
            }
            if (DriverSetup.running()) {
                Log.i(TAG, "boot-driver| skipped: bring-up already running");
                return;
            }
            if (!BootModuleManager.tryBeginAdopt()) {
                Log.i(TAG, "boot-driver| skipped: start-adopt already running");
                return;
            }
            adoptedLock = true;
            if (BootDriver.isModuleMode(app)) {
                boolean synced = BootModuleManager.syncReceiptFromModule(app);
                Log.i(TAG, "boot-driver| module receipt sync=" + synced);
                if (!synced && !StackState.read(app.getFilesDir()).up()) {
                    if (BootModuleManager.waitForBootModuleIfRunning(app)) {
                        synced = BootModuleManager.syncReceiptFromModule(app);
                        Log.i(TAG, "boot-driver| post-wait module receipt sync=" + synced);
                    }
                }
            }
            StackState.State current = StackState.read(app.getFilesDir());
            if (current.up() && !BootDriver.uninstalled(app)) {
                if (isInterfacePresent("awdltun0")) {
                    Log.i(TAG, "boot-driver| skipped: stack already up and awdltun0 live this boot");
                    AwdlPower.evaluate(app);
                    AirdropTile.refresh(app);
                    BootModuleManager.notifyReceiptListeners();
                    return;
                }
                if (AwdlPower.sleeping()) {
                    Log.i(TAG, "boot-driver| skipped: stack already up and sleeping this boot");
                    AirdropTile.refresh(app);
                    BootModuleManager.notifyReceiptListeners();
                    return;
                }
                if (BootDriver.isModuleMode(app)) {
                    // 模块 service.sh 已经在解锁前拉起并休眠了驱动，直接对齐按需休眠状态即可。
                    Log.i(TAG, "boot-driver| module already brought up driver this boot");
                    BootDriver.setUninstalled(app, false);
                    AwdlPower.evaluate(app);
                    AirdropTile.refresh(app);
                    BootModuleManager.notifyReceiptListeners();
                    return;
                }
                Log.i(TAG, "boot-driver| boot_id unchanged but awdltun0 absent (soft reboot or dead daemon); running fast recovery");
            }

            // 加急任务会立即拉起；若开机尚不足 60 秒，先短暂让出 3 秒避开解锁初期原厂 Wi-Fi 初始化竞态。
            if (android.os.SystemClock.elapsedRealtime() < 60_000L) {
                try {
                    Thread.sleep(3_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            waitForWlan0();
            if (cancelled || !BootDriver.enabled(app)) {
                return;
            }

            String name = readPeerName(app);
            Log.i(TAG, "boot-driver| starting DriverSetup.boot name="
                    + (name.isEmpty() ? "<system>" : name));
            DriverSetup.Result result = DriverSetup.boot(app, name);
            Log.i(TAG, "boot-driver| finished code=" + result.code()
                    + " subtitle=" + result.subtitle());
            if (result.code() == 0 && result.state().up()) {
                BootDriver.setUninstalled(app, false);
                // 驱动已驻留内核；若此时未开启接收且未打开发送页，立即按需休眠释放唤醒锁。
                AwdlPower.evaluate(app);
            }
        } catch (Throwable failed) {
            Log.w(TAG, "boot-driver| unexpected error", failed);
        } finally {
            if (adoptedLock) {
                BootModuleManager.endAdopt();
                AirdropTile.refresh(app);
                BootModuleManager.notifyReceiptListeners();
            }
            jobFinished(params, false);
        }
    }

    private void waitForWlan0() {
        for (int i = 0; i < WLAN_WAIT_ATTEMPTS && !cancelled; i++) {
            if (isInterfacePresent("wlan0")) {
                return;
            }
            try {
                Thread.sleep(WLAN_POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 兼容收紧 /sys/class/net SELinux 权限的 ROM：同时检查 sysfs 与 NetworkInterface。 */
    private static boolean isInterfacePresent(String name) {
        if (new File("/sys/class/net/" + name).exists()) {
            return true;
        }
        try {
            return NetworkInterface.getByName(name) != null;
        } catch (Throwable ignored) {
            return false;
        }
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
}
