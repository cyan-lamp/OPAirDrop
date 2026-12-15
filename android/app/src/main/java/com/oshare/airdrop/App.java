package com.oshare.airdrop;

import com.oshare.airdrop.net.AwdlPower;
import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.receive.Notices;
import com.oshare.airdrop.ui.UiPrefs;

import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;
import java.util.Locale;

/**
 * 进程启动时把接收端对齐到那块磁贴的开关。
 *
 * <p>接在这里而不是某个页面里，是为了让「开关开着就该在收」这件事在没人看屏幕时也成立：
 * 进程被磁贴、被通知、被系统拉起，都该立刻对齐一次。放在 {@code MainActivity} 里会让它变成
 * 「打开过一次应用之后才对齐」，那是一个只在重启后才暴露的差别。
 *
 * <p>只做一件事，跟着进程走：对齐一次接收端的开停（判据与语义见 {@link ReceiveService}）。
 *
 * <p># 顺带把日志接上
 *
 * <p>{@link Log#install} 也在这里。诊断日志要落盘，落盘要知道两件事：往哪写（一个 Context），
 * 写多细（{@code log.level}）。这两件事都只在进程启动时确定一次就够——把 {@code install}
 * 放在 Activity 里会让「被磁贴拉起的进程」没有日志，而那恰好是最需要日志的一种启动方式。
 */
public final class App extends Application {

    private static final String TAG = "OPAirDrop";

    @Override
    public void onCreate() {
        super.onCreate();
        syncLocale(this);
        // 先接日志，再干别的：后面每一步失败都该留下痕迹。
        Log.install(this);
        // 每个进程的第一行写清楚「这是哪一版、在哪台机器上」。日志是按天切的一个文件，一天里
        // 进程会被拉起很多次（磁贴、通知、分享、开机），不写这一行的话，读文件的人分不清哪几行
        // 属于同一次启动，也分不清这份日志是不是上一版留下的。这三样正好是排问题时要先确定的。
        Log.i(TAG, "process started: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE
                + ") on " + Build.MANUFACTURER + " " + Build.MODEL
                + ", Android " + Build.VERSION.RELEASE + " / SDK " + Build.VERSION.SDK_INT);
        // 再写一条只有这里说得清的状态：系统让不让这个进程在后台活着。它不是运行时权限，不在
        // dumpsys package 的权限表里，于是成了排问题时最容易被漏掉的一条——2026-11-17 那次
        // 「iPhone 一点接收，流体云通知自己就关了」查到最后就是它：ColorOS 在应用离开前台的
        // 同一毫秒关掉了 8770 上那条 socket。有这一行，下次不必再靠抓包才能看见。
        Log.i(TAG, "background running: " + (Notices.awake(this) ? "allowed" : "restricted"));
        // 先装热点状态监测：若个人热点已开，后续 ReceiveService.follow / AwdlPower 立即静默让位。
        HotspotState.install(this);
        // 安装屏幕亮灭与按需休眠状态机，保证息屏无传输时释放内核唤醒锁。
        AwdlPower.install(this);
        // 不传页面：这里没有页面，也不该碰任何一个页面正在用的观察者。
        ReceiveService.follow(this);
        // 连 LSPosed 框架的服务（异步绑定）：首页环境板块的「LSPosed 框架」行读它的
        // 版本与作用域。状态缓存在 Lsp 的静态字段里，绑定/掉线时各页自己决定重画。
        Lsp.connect(this);
        // 若开启了开机自动加载模块模式，应用升级或冷启时后台比对载荷指纹并增量同步；
        // 同时兜底接管开机模块已装载的驱动（防止 ColorOS 拦截 BOOT_COMPLETED 导致首页显示「本次未装」）。
        com.oshare.airdrop.net.BootModuleManager.syncIfNeededAsync(this);
        com.oshare.airdrop.net.BootModuleManager.adoptOrBringUpOnStartAsync(this);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        syncLocale(newConfig);
    }

    /** 将 Android 当前语言（含 Android 13+ 单应用语言）同步给纯 Java 的 {@link L10n}。 */
    public static void syncLocale(Context context) {
        if (context == null) {
            return;
        }
        UiPrefs.syncSystemLocale(context);
    }

    public static void syncLocale(Configuration config) {
        if (config == null) {
            return;
        }
        LocaleList locales = config.getLocales();
        if (locales != null && !locales.isEmpty()) {
            L10n.syncLocale(locales.get(0));
        } else {
            L10n.syncLocale(Locale.getDefault());
        }
    }
}
