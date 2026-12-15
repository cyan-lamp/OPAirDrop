package com.oshare.airdrop.net;

import com.oshare.airdrop.Log;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

/**
 * 「开机自动加载驱动」开关持久化与任务调度，以及驱动卸载标记的单一数据源。
 *
 * <p>不依赖 Magisk / KernelSU / APatch 的开机脚本：由系统在首次解锁后投递
 * {@code ACTION_BOOT_COMPLETED}，经 {@link BootReceiver} 调度短时 {@link BootDriverJob}
 * 延迟等待 {@code wlan0} 就绪后静默执行 {@link DriverSetup#boot}，加载完毕再交由
 * {@link AwdlPower#evaluate} 按需休眠释放唤醒锁。
 */
public final class BootDriver {
    private static final String TAG = "OPAirDrop";
    private static final String PREFS = "driver_state";
    private static final String KEY_AUTO_BOOT = "auto_boot_driver";
    private static final String KEY_BOOT_MODE = "auto_boot_mode";
    private static final String KEY_UNINSTALLED = "uninstalled";
    private static final String KEY_MODULE_MIGRATE_VER = "boot_module_migrate_ver";
    private static final int JOB_ID = 0x4F504254;
    public static final String MODE_MODULE = "module";
    public static final String MODE_JOB = "job";

    private BootDriver() {}

    public static boolean enabled(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BOOT, false);
    }

    public static void setEnabled(Context context, boolean on) {
        Context app = context.getApplicationContext();
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_BOOT, on).apply();
        if (!on) {
            cancel(app);
        }
    }

    public static String mode(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_BOOT_MODE, MODE_JOB);
    }

    public static boolean isModuleMode(Context context) {
        return MODE_MODULE.equals(mode(context));
    }

    public static void setMode(Context context, String mode) {
        context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_BOOT_MODE, mode == null ? MODE_JOB : mode).apply();
    }

    /** 标记「用户手动卸载过驱动且成功」，在下次安装成功前避免旧回执误显示「已就绪」。 */
    public static boolean uninstalled(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_UNINSTALLED, false);
    }

    public static void setUninstalled(Context context, boolean value) {
        context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_UNINSTALLED, value).apply();
    }

    public static int moduleMigrateCheckedVersion(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_MODULE_MIGRATE_VER, 0);
    }

    public static void markModuleMigrateChecked(Context context, int versionCode) {
        context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_MODULE_MIGRATE_VER, versionCode).apply();
    }

    /** 收到开机广播后调度一次高优加急任务，避免 ColorOS / Android 16 后台配额将其推迟 1–2 分钟。 */
    public static void schedule(Context context) {
        Context app = context.getApplicationContext();
        JobScheduler scheduler = app.getSystemService(JobScheduler.class);
        if (scheduler == null) {
            Log.w(TAG, "boot-driver| JobScheduler unavailable");
            return;
        }
        ComponentName component = new ComponentName(app, BootDriverJob.class);
        int rc = JobScheduler.RESULT_FAILURE;
        boolean expedited = false;
        try {
            JobInfo expeditedJob = new JobInfo.Builder(JOB_ID, component)
                    .setExpedited(true)
                    .setPersisted(false)
                    .build();
            rc = scheduler.schedule(expeditedJob);
            expedited = (rc == JobScheduler.RESULT_SUCCESS);
        } catch (Throwable failed) {
            Log.w(TAG, "boot-driver| expedited schedule failed, falling back to high-priority job", failed);
        }
        if (!expedited) {
            JobInfo fallbackJob = new JobInfo.Builder(JOB_ID, component)
                    .setPriority(JobInfo.PRIORITY_HIGH)
                    .setMinimumLatency(3_000L)
                    .setOverrideDeadline(12_000L)
                    .setPersisted(false)
                    .build();
            rc = scheduler.schedule(fallbackJob);
        }
        Log.i(TAG, "boot-driver| scheduled job rc=" + rc + " expedited=" + expedited);
    }

    public static void cancel(Context context) {
        JobScheduler scheduler = context.getApplicationContext()
                .getSystemService(JobScheduler.class);
        if (scheduler != null) {
            scheduler.cancel(JOB_ID);
        }
    }
}
