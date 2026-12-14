package com.oshare.airdrop.hook;

import com.oshare.airdrop.R;
import com.oshare.airdrop.ReceiveService;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 「从最近任务划掉」不再等于强停进程。
 *
 * <p>ColorOS 的划掉不是 AOSP 的行为。AOSP 划掉只是把任务从最近列表里去掉，服务是
 * {@code stopWithTask="false"} 就继续跑；这台机器上它会接着补一刀
 * {@code ActivityManagerService.forceStopPackageLocked}，把包整个置成 stopped 状态：
 *
 * <pre>
 * 19:21:56.345  RecentTasks.remove → ActivityTaskSupervisor.cleanUpRemovedTask
 * 19:21:56.347  ActivityManager: Force stopping com.oshare.airdrop appid=10409 user=0: o-stop(40)
 * 19:21:56.348  ActivityManager: Killing 32026:com.oshare.airdrop/u0a409 (adj 430):
 *                                        stop com.oshare.airdrop due to o-stop(40)
 * </pre>
 *
 * <p>代价是「收文件」这件事整个停摆：进程没了，广播没了，iPhone 那边点发送当然什么都不弹。
 * 之前是靠守卫进程每 3 秒把它拉回来，但那是补丁——拉起来还要重新 announce、重新等隧道，
 * 慢的那几十秒才是人真正感觉到的东西。
 *
 * <p><b>所以只拦这一刀。判据是「谁发起的」</b>，不是包名，也不是日志里那串 {@code o-stop(40)}：
 * 那串字是 Athena 清理框架自己打印的标记，根本没进 AMS 的参数表。真实的调用链是
 *
 * <pre>
 * OplusAthenaAmManager.forceStopPackage                 ← 划掉的真正发起者，在 system_server 内
 *   → AMS.forceStopPackage(String,int)                  reason 这个重载没有
 *   → AMS.forceStopPackageLocked(...,"from pid 4535 (system)",10)   ← 4535 就是 system_server
 * </pre>
 *
 * <p>AMS 那层的 reason 是它用 {@code Binder.getCallingPid()} 现拼的，于是 pid 本身就是答案：
 *
 * <ul>
 *   <li>reason 里的 pid == 自己 —— 划掉、后台清理。放行：任务照常从最近列表消失，进程和
 *       前台服务留着，卡片立刻能弹。</li>
 *   <li>reason 里的 pid == 别人 —— 设置里的「强制停止」、adb（实测是 {@code from pid 2887}）。
 *       原样执行。</li>
 * </ul>
 *
 * <p>后者是这套东西的应急出口，所以它必须一直在：钩子出任何问题，设置里点一下「强制停止」
 * 仍然能真的停掉。另外 {@code persist.opairdrop.keepalive=0} 可以让整个钩子让路（见
 * {@link #enabled()}）。
 *
 * <p><b>还有第二手要挡：{@code FLAG_STOPPED}。</b>光不杀进程不够，2026-11-23 21:29 实测：
 * 划掉之后 {@code pid} 一个数都没变，但 {@code dumpsys package} 里 {@code stopped=true}。
 * 这个标记一立，包就「从没启动过」——隐式广播收不到、JobScheduler 不跑、被系统当成空闲态
 * 下次一起收走。所以跳过后还要把它抹回来，见 {@link #scheduleStoppedReset()}。
 *
 * <p><b>这个类跑在 system_server 里。</b>钩子抛异常会把系统框架带下去，所以每一处都
 * 自己兜住，兜不住就 {@code chain.proceed()} —— 退回原行为只是少了这个便利，而
 * 少一个 {@code try} 是一次开机循环。
 */
public final class KeepAlive {

    private static final String TAG = "OPAirDrop";

    /** 只认这一个包。别家的 force-stop 一个字节都不动。 */
    private static final String PKG = "com.oshare.airdrop";

    /** 系统框架里的那个类。它在 {@code services.jar}，由 system_server 自己的 loader 加载。 */
    private static final String AMS = "com.android.server.am.ActivityManagerService";

    /**
     * 划掉那一刀留下的指纹：reason 里的 pid <b>就是 system_server 自己</b>。
     *
     * <p>原以为能直接拿到 {@code o-stop(40)}，2026-11-23 21:05 的调用栈证明拿不到 ——
     * 那串字是 Athena 清理框架自己打印的标记，根本没进 AMS 的参数表：
     *
     * <pre>
     * OplusAthenaAmManager.forceStopPackage          ← prockill.clear 模块，划掉的真正发起者
     *   → AMS.forceStopPackage(String,int)                     reason 没有这个参数
     *   → AMS.forceStopPackage(String,int,int,String)          reason = null
     *   → AMS.forceStopPackageLocked(...,"from pid 4535 (system)",10)   ← 4535 = system_server
     *   → AMS.forceStopPackageInternalLocked(...,"from pid 4535 (system)",10,-10000)
     * </pre>
     *
     * <p>所以判据换成「发起者是不是系统自己」：{@code forceStopPackageLocked} 那一层的 reason
     * 是 AMS 用 {@code Binder.getCallingPid()} 现拼的，系统内部直接调用的场合拼出来就是自己的
     * pid。设置里的「强制停止」和 adb 是跨进程调进来的，pid 是别人的。
     */
    private static final java.util.regex.Pattern REASON_PID =
            java.util.regex.Pattern.compile("from pid (\\d+)");

    /** 关掉整个钩子的开关，默认开。{@code setprop persist.opairdrop.keepalive 0} 即可让路。 */
    private static final String SWITCH = "persist.opairdrop.keepalive";

    /** 已经放过多少次。只用来打日志，看它是不是真的在生效。 */
    private static volatile int skipped;

    /** 见过的外部发起打够几条就停，避免每次划掉都刷一行。 */
    private static volatile int noted;

    /** {@code stopped} 抹回来成功多少次。只用来打日志。 */
    private static volatile int restored;

    /** 抹失败了几次。前三次要留下堆栈，之后静默 —— 这不该成为刷屏源。 */
    private static volatile int restoreFails;

    /** 本应用当前 uid（由 HANS/ProcessRecord 动态记录，供按 uid 拆 socket 的入口比对）。 */
    private static volatile int ownUid = -1;

    /** 本应用当前主进程 pid（由 OomAdjuster 动态记录，供 Athena 直接调 Process.killProcess 时比对）。 */
    private static volatile int ownPid = -1;

    /** Athena notifyAppKillReason 刚标记要软杀的本应用 pid 与拦截窗口截止时间（elapsedRealtime）。 */
    private static volatile int athenaBlockedPid = -1;
    private static volatile long athenaBlockedUntilMs;

    /** Athena o-kill(40) 拦截窗口：覆盖紧随其后的 Process.killProcess 与异步 Handler 的 killProcessGroup。 */
    private static final long ATHENA_KILL_WINDOW_MS = 5_000L;

    /** HANS 拦截计数（限频日志，避免刷屏）。 */
    private static volatile int hansBlocked;

    /** ActiveServices 空闲停服务拦截计数。 */
    private static volatile int idleServiceBlocked;

    /** OomAdjuster 抬升 OOM adj 计数。 */
    private static volatile int adjClamped;

    /** Athena o-kill(40) 杀进程拦截计数。 */
    private static volatile int killBlocked;

    /** ReceiveService 运行期间的 OOM adj 上限（与前台感知服务同级，防 LMKD 回收）。 */
    private static final int PERCEPTIBLE_APP_ADJ = 200;

    private static volatile java.lang.reflect.Field priProcessNameField;
    private static volatile java.lang.reflect.Field priUidField;
    private static volatile Method priGetPidMethod;
    private static volatile java.lang.reflect.Field priPidField;
    private static volatile Method priHasStartedServicesMethod;
    private static volatile Method priGetCurAdjMethod;
    private static volatile Method priSetCurAdjMethod;
    private static volatile Method priGetCurRawAdjMethod;
    private static volatile Method priSetCurRawAdjMethod;
    private static volatile java.lang.reflect.Field activeServicesAmField;

    private static volatile Method hansPkgNameGetter;
    private static volatile java.lang.reflect.Field hansPkgNameField;
    private static volatile java.lang.reflect.Field hansPkgUidField;
    private static volatile java.lang.reflect.Field procInfoField;
    private static volatile java.lang.reflect.Field procUidField;
    private static volatile java.lang.reflect.Field appInfoPkgField;

    /**
     * 调用链深度 + 这条链上跳过几刀。{@code [0]} 深度，{@code [1]} 跳过数。
     *
     * <p>ThreadLocal 而不是普通字段：不同包（或同一时刻不同用户）的 force-stop 可能同时在
     * 不同 binder 线程上跑，共享一个计数器会互相把深度减到负、或者替别人收尾。
     */
    private static final ThreadLocal<int[]> NEST = new ThreadLocal<int[]>() {
        @Override
        protected int[] initialValue() {
            return new int[2];
        }
    };

    private static final long ENABLED_CACHE_MS = 5_000L;
    private static volatile boolean cachedEnabled = true;
    private static volatile long cachedEnabledAt;

    private static volatile Method propGet;

    private static volatile Method setStopped;

    /** 延迟补刀用的 handler，懒建。 */
    private static volatile android.os.Handler retry;

    /**
     * 日志出口。{@code android.util.Log} 只写 logcat，而 system_server 开机那两分钟里主缓冲
     * 会被刷满 —— 2026-11-23 20:52 那轮就是靠这个把「钩子到底装上没」整个丢掉，只能靠
     * 「pid 变了」反推它没装。{@link XposedModule#log} 走 lspd 的 verbose 文件，不受缓冲影响。
     */
    private static volatile XposedModule host;

    /**
     * 装过没有。{@code onSystemServerStarting} 与 {@code onPackageReady} 是两个入口，
     * 只要两个都在 system_server 侧触发，就会对同一批 {@code Method} 再叠一层 hook ——
     * 那意味着一次划掉打两行日志、{@link #skipped} 翻倍，排查时全是噪音。
     *
     * <p>只在拿到 AMS 之后才置位，不放在方法开头：万一这个入口给的 loader 解析不了
     * {@code services.jar}（比如退化成了某个子 loader），另一个入口应该还有机会重试；
     * 反过来「先占位」会把唯一成功的那次也堵死。
     */
    private static boolean installed;

    private KeepAlive() {
    }

    /** 两路都写：文件日志留档（开机不错过），logcat 方便实时看。 */
    private static void info(String message) {
        Log.i(TAG, message);
        XposedModule module = host;
        if (module != null) {
            try {
                module.log(Log.INFO, TAG, message);
            } catch (Throwable ignored) {
                // 框架日志都写不进去就算了，logcat 那条还在。
            }
        }
    }

    private static void warn(String message, Throwable t) {
        Log.e(TAG, message, t);
        XposedModule module = host;
        if (module != null) {
            try {
                module.log(Log.ERROR, TAG, message, t);
            } catch (Throwable ignored) {
                // 同上。
            }
        }
    }

    public static synchronized void install(XposedModule module, ClassLoader loader) {
        host = module;
        if (installed) {
            info("system_server 这一侧已经装过，跳过这个重复入口，loader=" + loader);
            return;
        }

        // 先打这一行。没有它就无法区分「模块根本没进 system_server」和「进了但类没找到」——
        // 2026-11-23 19:55 那次就是靠「这里一行都没有」才判断出问题在注入这一层。
        info("system_server 这一侧进来了，loader=" + loader);

        Class<?> ams;
        try {
            // initialize=false：这个类在 system_server 启动早期就被用到了，这里只是要它的
            // Method 表，不该因为装钩子而触发一次静态初始化。
            ams = Class.forName(AMS, false, loader);
        } catch (Throwable t) {
            warn("找不到 " + AMS + "，划掉仍然会强停", t);
            return;
        }
        installed = true;

        int hooked = 0;
        int index = 0;
        for (Method method : ams.getDeclaredMethods()) {
            // 名字全收，不按签名筛。
            //
            // 原来只认「params[0] == String」，2026-11-23 20:46 实测证明那是个错误的前提：
            // 划掉那次进去的调用，两个 String 参数只有 [com.oshare.airdrop, from pid 4504 (system)]，
            // 真正的原因码 o-stop(40) 在 ActivityManager 下一行才打印出来 —— 也就是说带原因码的
            // 是另一个重载，而它被上面那个条件挡在门外了。包名到底在第几个参数、是 String 还是
            // String[]，交给运行时的 {@link #indexOfPkg} 去认。
            if (!method.getName().startsWith("forceStop")) {
                continue;
            }
            try {
                module.hook(method)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        // 钩子里出任何事都当没钩过：放行原方法最多是「照旧被杀」。
                        .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                        .setId("opairdrop-keepalive-" + (index++))
                        .intercept(chain -> onForceStop(chain, method));
                hooked++;
                info("已钩住 " + method.toGenericString());
            } catch (Throwable t) {
                warn("钩不上 " + method + "，这一支继续原样强停", t);
            }
        }
        info("划掉不再强停：钩住 " + hooked + " 个 forceStop*");

        // 第三刀：拦通知清理（2026-11-25）。第一刀拦住杀进程之后，划卡的发起者
        // （OplusAthenaAmManager）自己还会发一轮 forceStop 通知清理广播，NMS 照单全收——
        // 实测划卡后 pid 不变、ReceiveService 前台记录还在，常驻通知却没了。钩 NMS 里
        // 名字以 cancelAll 开头的方法：参数里认出我们的包就跳过这次清理。应用自己很少
        // cancelAll（单条用 notify/cancel），跳过的代价只是「通知没清掉」，方向安全。
        hookNotificationSweeper(module, loader);
        hookNotificationRateLimit(module, loader);

        // 第四刀：拦 ColorOS HANS 严格冻结与强拆 socket（2026-12-04）。
        // 真机实测后台接收慢机视频 20 秒（R stay=17 + M stay=3）时，OplusHansManager 仍会
        // 进入 F 态（StrictMode-1|LcdOn）并触发 OplusNetd::DestroyAllSocket(uid) 直接用内核
        // SOCK_DESTROY 切断 TCP（报错 Software caused connection abort），同时写 BPF 限网黑名单
        // 与代理 BLE/广播/闹钟。cgroup 挪 /system 与 ip6tables 放行都拦不住 SOCK_DESTROY，
        // 必须在 system_server 内直接对本包豁免 OplusHansManager 与 OAppNetControlService 拆链。
        hookHansFreezer(module, loader);
        hookNetControlDestroy(module, loader);

        // 第五刀：单独为 SendActivity 禁用 ColorOS 自由浮窗 / 浮窗分享。
        // ColorOS 系统内置 /system_ext/oplus/sys_zoom_window_config.xml 把一加互传 ShareActivity
        // 写进了 unsupport_flexible_window_cpn_list，第三方应用清单里的 resizeableActivity=false
        // 会被浮窗分享忽略。这里在 system_server 的 FlexibleWindowUtils / OplusZoomWindowConfig
        // 入口对 com.oshare.airdrop/.SendActivity 返回 false，其它界面（含 MainActivity）不受影响。
        hookSendNoZoom(module, loader);

        // 第六刀：ReceiveService 去掉常驻通知改走普通 startService/bindService 后，补齐非前台保活：
        // 1) 拦截 ActiveServices.stopInBackgroundLocked(uid)，防止 AMS 以 "Stopping service due to app idle" 停掉 ReceiveService；
        // 2) 拦截 OomAdjuster.applyOomAdjLSP，在 ReceiveService 运行期间将本进程 OOM adj 钳制在 PERCEPTIBLE_APP_ADJ (200)，防止后台内存紧张时被 LMKD 回收；
        // 3) 拦截 ProcessRecord.killLocked / ProcessList.killPackageProcessesLSP，防止 ColorOS Athena 划掉任务卡片时以 o-kill(40) (subreason=2040) 绕过 forceStop 直接杀进程。
        hookActiveServicesIdle(module, loader);
        hookOomAdjuster(module, loader);
        hookProcessKill(module, loader);
    }

    /**
     * 钩 NMS 的 cancelAll*。找不到类/方法只记账——ColorOS 改了包结构的话这一刀就空过，
     * 兜底还有 ReceiveService.onTaskRemoved 的延迟重挂。
     */
    private static void hookNotificationSweeper(XposedModule module, ClassLoader loader) {
        final String NMS = "com.android.server.notification.NotificationManagerService";
        Class<?> nms;
        try {
            nms = Class.forName(NMS, false, loader);
        } catch (Throwable t) {
            info("找不到 " + NMS + "，通知清理这一刀不装（兜底靠 onTaskRemoved 重挂）");
            return;
        }
        int hooked = 0;
        int index = 0;
        for (Method method : nms.getDeclaredMethods()) {
            if (!method.getName().startsWith("cancelAll")) {
                continue;
            }
            try {
                module.hook(method)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                        .setId("opairdrop-keepalive-noti-" + (index++))
                        .intercept(chain -> onNotificationSweep(chain, method));
                hooked++;
            } catch (Throwable t) {
                warn("钩不上 NMS." + method.getName() + "，这一支照常清理", t);
            }
        }
        info("划掉不清通知：钩住 " + hooked + " 个 cancelAll*");
    }

    /**
     * 豁免本应用的系统通知入队限频（Android 默认 {@code mMaxPackageEnqueueRate = 5.0/s}）。
     *
     * <p>不豁免时，流体云进度条超过 5 Hz 就会被 {@code NotificationManagerService} 静默丢帧，
     * 导致进度条卡顿在 200 ms 步进。这里仅对 {@value #PKG} 在
     * {@code NotificationUsageStats#getAppEnqueueRate(String)} 返回 {@code 0f}，
     * 其它所有应用保持原有限频不受任何影响。
     */
    private static void hookNotificationRateLimit(XposedModule module, ClassLoader loader) {
        final String STATS = "com.android.server.notification.NotificationUsageStats";
        Class<?> stats;
        try {
            stats = Class.forName(STATS, false, loader);
        } catch (Throwable t) {
            info("找不到 " + STATS + "，跳过通知入队限频豁免");
            return;
        }
        try {
            Method target = stats.getDeclaredMethod("getAppEnqueueRate", String.class);
            module.hook(target)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-noti-rate-exempt")
                    .intercept(chain -> {
                        if (PKG.equals(chain.getArg(0)) && enabled()) {
                            return 0.0f;
                        }
                        return chain.proceed();
                    });
            info("通知实时入队豁免：已钩住 NotificationUsageStats.getAppEnqueueRate → 仅本应用返 0f");
        } catch (Throwable t) {
            warn("钩不上 NotificationUsageStats.getAppEnqueueRate，本应用继续受 5/s 限频", t);
        }
    }

    /**
     * 钩 ColorOS {@code OplusHansManager}：只对本应用（{@value #PKG}）跳过冻结登记、冻结执行、
     * 严格防火墙限网与强拆 socket，并声明为受保护/重要应用。别的应用一个字节都不动。
     */
    private static void hookHansFreezer(XposedModule module, ClassLoader loader) {
        final String HANS = "com.android.server.am.OplusHansManager";
        Class<?> hans;
        try {
            hans = Class.forName(HANS, false, loader);
        } catch (Throwable t) {
            info("找不到 " + HANS + "（非 ColorOS 或已改名），跳过 HANS 豁免钩子");
            return;
        }
        int hooked = 0;
        int index = 0;
        for (Method method : hans.getDeclaredMethods()) {
            String name = method.getName();
            final int mode;
            if ("addHansProcessRecord".equals(name)) {
                mode = 1; // 跳过登记本应用进程（并顺手记下 ownUid）
            } else if ("hansFreeze".equals(name)
                    || "hansFreezeByViaSm".equals(name)
                    || "destroySocketForProc".equals(name)
                    || "handleStrictNetDenyForFirewallRule".equals(name)) {
                mode = 2; // 跳过冻结 / 拆 socket / 严控防火墙（boolean 返 false，void 返 null）
            } else if ("isProtectApp".equals(name)
                    || "isLcdOnNonRestrictPkg".equals(name)
                    || "isImportant".equals(name)) {
                mode = 3; // 对本应用返 true
            } else {
                continue;
            }
            try {
                module.hook(method)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                        .setId("opairdrop-keepalive-hans-" + (index++))
                        .intercept(chain -> onHansCall(chain, method, mode));
                hooked++;
            } catch (Throwable t) {
                warn("钩不上 OplusHansManager." + name + "，该支照常执行", t);
            }
        }
        info("HANS 严格冻结豁免：钩住 " + hooked + " 个 OplusHansManager 方法");
    }

    /**
     * 兜底钩 {@code OAppNetControlService} 的按 uid 强拆 socket 入口，防止非 HANS 路径
     * （例如后台限网策略）在传输中途调 {@code destroyAllSocketForUid}。
     */
    private static void hookNetControlDestroy(XposedModule module, ClassLoader loader) {
        final String NET = "com.android.server.nwpower.OAppNetControlService";
        Class<?> net;
        try {
            net = Class.forName(NET, false, loader);
        } catch (Throwable t) {
            info("找不到 " + NET + "，跳过 OAppNetControlService 拆链兜底");
            return;
        }
        int hooked = 0;
        int index = 0;
        for (Method method : net.getDeclaredMethods()) {
            String name = method.getName();
            if (!"destroySocket".equals(name)
                    && !"destroySocketForProc".equals(name)
                    && !"hansDestroySocketForProc".equals(name)
                    && !"destroySocketForUidCallByBgAppNetControl".equals(name)
                    && !"destroySocketForUidPidByBgProcNetControl".equals(name)) {
                continue;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 0 || params[0] != int.class) {
                continue;
            }
            try {
                module.hook(method)
                        .setPriority(XposedInterface.PRIORITY_DEFAULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                        .setId("opairdrop-keepalive-net-" + (index++))
                        .intercept(chain -> onNetDestroySocket(chain, method));
                hooked++;
            } catch (Throwable t) {
                warn("钩不上 OAppNetControlService." + name, t);
            }
        }
        info("后台拆链兜底：钩住 " + hooked + " 个 OAppNetControlService 方法");
    }

    private static Object onHansCall(XposedInterface.Chain chain, Method method, int mode)
            throws Throwable {
        if (!matchesSelfInHansArgs(chain, method) || !enabled()) {
            return chain.proceed();
        }
        int n = ++hansBlocked;
        if (n <= 8 || n % 50 == 0) {
            info("HANS 豁免本应用（第 " + n + " 次）：" + method.getName() + " uid=" + ownUid);
        }
        if (mode == 3 && method.getReturnType() == boolean.class) {
            return Boolean.TRUE;
        }
        return defaultValue(method.getReturnType());
    }

    private static Object onNetDestroySocket(XposedInterface.Chain chain, Method method)
            throws Throwable {
        Object arg0 = chain.getArg(0);
        if (arg0 instanceof Integer uidObj) {
            int uid = uidObj;
            int self = resolveOwnUid(chain.getThisObject());
            if (self > 0 && uid == self && enabled()) {
                int n = ++hansBlocked;
                if (n <= 8 || n % 50 == 0) {
                    info("后台拆链豁免本应用（第 " + n + " 次）：" + method.getName() + " uid=" + uid);
                }
                return defaultValue(method.getReturnType());
            }
        }
        return chain.proceed();
    }

    /** 检查 HANS 方法参数里是否指向 {@value #PKG}（支持 String / ProcessRecord / OplusHansPackage）。 */
    private static boolean matchesSelfInHansArgs(XposedInterface.Chain chain, Method method) {
        Class<?>[] params = method.getParameterTypes();
        int intUid = -1;
        boolean matched = false;
        boolean uidUpdated = false;
        for (int i = 0; i < params.length; i++) {
            Object v = chain.getArg(i);
            if (v == null) {
                continue;
            }
            if (v instanceof Integer iv && intUid < 0
                    && iv >= android.os.Process.FIRST_APPLICATION_UID) {
                intUid = iv;
            } else if (v instanceof String s) {
                if (PKG.equals(s)) {
                    matched = true;
                }
            } else {
                String cn = v.getClass().getName();
                if (cn.endsWith("OplusHansPackage")) {
                    String pkg = readHansPackageName(v);
                    if (PKG.equals(pkg)) {
                        int u = readHansPackageUid(v);
                        if (u > 0) {
                            ownUid = u;
                            uidUpdated = true;
                        }
                        matched = true;
                    }
                } else if (cn.endsWith("ProcessRecord")) {
                    String pkg = readProcessRecordPkg(v);
                    if (PKG.equals(pkg)) {
                        int u = readProcessRecordUid(v);
                        if (u > 0) {
                            ownUid = u;
                            uidUpdated = true;
                        }
                        matched = true;
                    }
                }
            }
        }
        if (matched) {
            if (intUid > 0) {
                ownUid = intUid;
            } else if (!uidUpdated) {
                refreshOwnUid(chain.getThisObject());
            }
        }
        return matched;
    }

    private static String readHansPackageName(Object hp) {
        try {
            if (hansPkgNameGetter == null) {
                Method m = hp.getClass().getMethod("getPkgName");
                m.setAccessible(true);
                hansPkgNameGetter = m;
            }
            Object r = hansPkgNameGetter.invoke(hp);
            if (r instanceof String s) {
                return s;
            }
        } catch (Throwable ignored) {
            // 回退到直接读字段
        }
        try {
            if (hansPkgNameField == null) {
                java.lang.reflect.Field f = hp.getClass().getDeclaredField("pkgName");
                f.setAccessible(true);
                hansPkgNameField = f;
            }
            Object r = hansPkgNameField.get(hp);
            return r instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readHansPackageUid(Object hp) {
        try {
            if (hansPkgUidField == null) {
                java.lang.reflect.Field f = hp.getClass().getDeclaredField("uid");
                f.setAccessible(true);
                hansPkgUidField = f;
            }
            return hansPkgUidField.getInt(hp);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String readProcessRecordPkg(Object pr) {
        try {
            if (procInfoField == null) {
                java.lang.reflect.Field f = pr.getClass().getDeclaredField("info");
                f.setAccessible(true);
                procInfoField = f;
            }
            Object info = procInfoField.get(pr);
            if (info == null) {
                return null;
            }
            if (appInfoPkgField == null) {
                java.lang.reflect.Field f = info.getClass().getField("packageName");
                f.setAccessible(true);
                appInfoPkgField = f;
            }
            Object r = appInfoPkgField.get(info);
            return r instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readProcessRecordUid(Object pr) {
        try {
            if (procUidField == null) {
                java.lang.reflect.Field f = pr.getClass().getDeclaredField("uid");
                f.setAccessible(true);
                procUidField = f;
            }
            return procUidField.getInt(pr);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static int resolveOwnUid(Object target) {
        int cached = ownUid;
        if (cached > 0) {
            return cached;
        }
        return refreshOwnUid(target);
    }

    private static int refreshOwnUid(Object target) {
        if (target == null) {
            return ownUid;
        }
        try {
            ClassLoader loader = target.getClass().getClassLoader();
            Class<?> pmiClass = Class.forName(
                    "android.content.pm.PackageManagerInternal", false, loader);
            Class<?> localServices = Class.forName(
                    "com.android.server.LocalServices", false, loader);
            Object pmi = localServices.getMethod("getService", Class.class).invoke(null, pmiClass);
            if (pmi == null) {
                return ownUid;
            }
            Method m = pmiClass.getMethod("getPackageUid", String.class, long.class, int.class);
            Object r = m.invoke(pmi, PKG, 0L, 0);
            if (r instanceof Integer u && u > 0) {
                ownUid = u;
                return u;
            }
        } catch (Throwable ignored) {
            // 拿不到就不拦，方向安全。
        }
        return ownUid;
    }

    /** 参数里认出我们的包名（String 或 String[]）就跳过这次全量清理；无关的照旧放行。 */
    private static Object onNotificationSweep(XposedInterface.Chain chain, Method method)
            throws Throwable {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            Object value = chain.getArg(i);
            if (value instanceof String && PKG.equals(value)) {
                refreshOwnUid(chain.getThisObject());
                if (!enabled()) {
                    return chain.proceed();
                }
                info("划掉不清通知：跳过 " + method.getName() + " 的本轮清理");
                return defaultValue(method.getReturnType());
            }
            if (value instanceof String[] packages) {
                int keep = 0;
                for (String pkg : packages) {
                    if (!PKG.equals(pkg)) {
                        keep++;
                    }
                }
                if (keep < packages.length) {
                    refreshOwnUid(chain.getThisObject());
                    if (!enabled()) {
                        return chain.proceed();
                    }
                    info("划掉不清通知：从 " + method.getName() + " 批量清理中剔除本应用");
                    if (keep == 0) {
                        return defaultValue(method.getReturnType());
                    }
                    String[] filtered = new String[keep];
                    int out = 0;
                    for (String pkg : packages) {
                        if (!PKG.equals(pkg)) {
                            filtered[out++] = pkg;
                        }
                    }
                    Object[] args = chain.getArgs().toArray();
                    args[i] = filtered;
                    return chain.proceed(args);
                }
            }
        }
        return chain.proceed();
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }

    /**
     * 包名在第几个参数。认 String 与 String[] 两种；{@code null} 表示这次调用跟我们无关。
     */
    private static int indexOfPkg(XposedInterface.Chain chain, Method method) {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (params[i] == String.class) {
                Object value = chain.getArg(i);
                if (PKG.equals(value)) {
                    return i;
                }
            } else if (params[i] == String[].class) {
                Object value = chain.getArg(i);
                if (value instanceof String[]) {
                    for (String s : (String[]) value) {
                        if (PKG.equals(s)) {
                            return i;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static Object onForceStop(XposedInterface.Chain chain, Method target) throws Throwable {
        // 一次划掉会依次进 4 个重载，它们是一条嵌套调用链。只有最外层那次返回之后，
        // 整条链才算走完 —— 标记 stopped 的那一行可能在外层、在里层跳过之后才执行，
        // 所以抹标记不能放在跳过的那一层，必须放到最外层收尾。
        int[] nest = NEST.get();
        nest[0]++;
        try {
            if (indexOfPkg(chain, target) >= 0) {
                refreshOwnUid(chain.getThisObject());
                int caller = callerPid(chain, target);
                if (caller == android.os.Process.myPid()) {
                    if (!enabled()) {
                        info("keepalive 关着，放过这一刀：from pid " + caller);
                        return chain.proceed();
                    }
                    int n = ++skipped;
                    info("划掉只收任务，不强停进程（第 " + n + " 次）：" + target.getName()
                            + "  from pid " + caller);
                    nest[1]++;
                    // forceStopPackageLocked 返回「有没有真的停掉什么」。跳过就等于没停。
                    return target.getReturnType() == boolean.class ? Boolean.FALSE : null;
                }
                if (caller > 0 && noted < 8) {
                    // 外部发起：原样执行，只留档。这些行是「设置里点强制停止还能不能停」的
                    // 唯一证据，将来判据万一出错也全靠它们反推错在哪一层，所以前两条带调用栈。
                    noted++;
                    info("外部发起，照原样执行 from pid " + caller + "\n  方法="
                            + target.toGenericString() + "\n  参数=" + argsOf(chain, target)
                            + (noted <= 2 ? "\n  调用栈=" + stack() : ""));
                }
                // caller == -1：这个重载根本不带 reason（划掉那条链上中间两跳就是这样），
                // 静默放行，让更里面那一跳去判。
            }
            return chain.proceed();
        } finally {
            // 最外层收尾：这一整条链里确实跳过某一刀，才去抹标记。
            if (--nest[0] == 0 && nest[1] > 0) {
                nest[1] = 0;
                clearStoppedFlag(chain.getThisObject());
            }
        }
    }

    /**
     * 把 {@code FLAG_STOPPED} 抹回去，让包看起来「正常启动过」。
     *
     * <p>为什么需要单独一手：跳过 {@code forceStopPackageLocked} 只是让它别杀进程，
     * 包被标成「已停止」是另一处写的。2026-11-23 21:29 的实测很清楚 —— {@code pid} 前后
     * 都是 25985，{@code stopped} 从 {@code false} 变成了 {@code true}。带这个标记的包
     * 收不到隐式广播、JobScheduler 不跑、被系统当成「从没启动过」，下一次后台清理就名正言顺。
     *
     * <p>走的是 {@code PackageManagerInternal.setPackageStoppedState}，也就是 AMS 自己
     * 立/拔这个标记用的那个口子，不是旁门左道。两处都要留一手：
     *
     * <ul>
     *   <li>立刻抹一次 —— 覆盖「标记在我们跳过之前就写好了」的情况。</li>
     *   <li>一秒后再抹一次 —— 覆盖「外层返回之后 Athena 才补写」的情况，那种场合第一次
     *       抹得太早，等于没抹。</li>
     * </ul>
     */
    private static void clearStoppedFlag(final Object ams) {
        if (ams == null) {
            return;
        }
        applyUnstopped(ams);
        try {
            // 延迟补刀。system_server 的主线程 Looper 一直活着，post 一个 Runnable 很便宜。
            if (retry == null) {
                retry = new android.os.Handler(android.os.Looper.getMainLooper());
            }
            retry.postDelayed(() -> applyUnstopped(ams), 1000);
        } catch (Throwable t) {
            if (restoreFails++ < 3) {
                warn("排不上延迟抹标记，只做了立刻那一次", t);
            }
        }
    }

    /** 真正调 {@code setPackageStoppedState(pkg, false, 0)}。失败只记账，不外抛。 */
    private static void applyUnstopped(Object ams) {
        try {
            Object pmi = packageManagerInternal(ams);
            if (pmi == null) {
                if (restoreFails++ < 3) {
                    warn("拿不到 PackageManagerInternal，stopped 标记抹不掉", null);
                }
                return;
            }
            if (setStopped == null) {
                // 从接口上取方法，不从实现类取：实现类是包内可见的，invoke 会被访问检查挡下来。
                Class<?> pmiClass = Class.forName(
                        "android.content.pm.PackageManagerInternal", false, ams.getClass().getClassLoader());
                Method m = pmiClass.getMethod(
                        "setPackageStoppedState", String.class, boolean.class, int.class);
                m.setAccessible(true);
                setStopped = m;
            }
            setStopped.invoke(pmi, PKG, Boolean.FALSE, 0);
            int n = ++restored;
            if (n <= 3 || n % 20 == 0) {
                info("已抹掉 stopped 标记（第 " + n + " 次）");
            }
        } catch (Throwable t) {
            // 抹不掉不算致命：进程还活着，只是缺少「像是正常启动过」这一层身份。
            if (restoreFails++ < 3) {
                warn("抹 stopped 标记失败，包仍会被当成没启动过", t);
            }
        }
    }

    /** 拿 {@code PackageManagerInternal}：先问 AMS 要，不行就走 {@code LocalServices}。 */
    private static Object packageManagerInternal(Object ams) throws Throwable {
        try {
            Method getter = ams.getClass().getMethod("getPackageManagerInternal");
            Object pmi = getter.invoke(ams);
            if (pmi != null) {
                return pmi;
            }
        } catch (NoSuchMethodException ignored) {
            // 这个版本没这个 getter，往下走。
        }
        ClassLoader loader = ams.getClass().getClassLoader();
        Class<?> pmiClass = Class.forName("android.content.pm.PackageManagerInternal", false, loader);
        Class<?> localServices = Class.forName("com.android.server.LocalServices", false, loader);
        Method getService = localServices.getMethod("getService", Class.class);
        return getService.invoke(null, pmiClass);
    }

    /** 这次调用长什么样。只给日志用。 */
    private static String argsOf(XposedInterface.Chain chain, Method method) {
        Class<?>[] params = method.getParameterTypes();
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            try {
                Object value = chain.getArg(i);
                sb.append(value instanceof String ? "\"" + value + "\"" : String.valueOf(value));
            } catch (Throwable t) {
                sb.append('?');
            }
        }
        return sb.append(')').toString();
    }

    /** 谁调的这一刀。只给日志用。 */
    private static String stack() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement frame : frames) {
            String cls = frame.getClassName();
            if (cls.equals(Thread.class.getName()) || cls.equals(KeepAlive.class.getName())) {
                continue;
            }
            sb.append("\n    at ").append(frame);
            if (sb.length() > 1600) {
                break;
            }
        }
        return sb.toString();
    }

    /**
     * 这一刀是谁发起的：返回 reason 里那个 pid，没有 reason 参数（或拼不出数字）时返回 -1。
     *
     * <p>不按下标取。<b>2026-11-23 20:41 的代价：</b>从后往前找第一个 String，取到的是
     * {@code from pid 4527 (system)}，当时以为是「调用方描述」就丢掉了 —— 其实它正是判据本身。
     * 那一轮还顺带证明了另一件事：{@code o-stop(40)} 不在任何参数里，所以按原因码前缀找必然落空。
     *
     * <p>判据为什么成立：{@code forceStopPackageLocked} 收到的 reason 是 AMS 用
     * {@code Binder.getCallingPid()} 现场拼的。
     *
     * <ul>
     *   <li>{@code == Process.myPid()} —— Athena 在 system_server 进程内直接调进来，一句 Java
     *       调用、没有跨进程，所以 pid 就是自己。</li>
     *   <li>{@code != Process.myPid()} —— 设置里的「强制停止」与 {@code am force-stop} 都得
     *       跨 Binder 进来，pid 是别人。</li>
     *   <li>{@code -1} —— 这个重载压根不带 reason（划掉那条链上中间两跳就是这样），静默放行。</li>
     * </ul>
     */
    private static int callerPid(XposedInterface.Chain chain, Method method) {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (params[i] != String.class) {
                continue;
            }
            Object value = chain.getArg(i);
            if (!(value instanceof String)) {
                continue;
            }
            java.util.regex.Matcher m = REASON_PID.matcher((String) value);
            if (!m.find()) {
                continue;
            }
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                // reason 是外部拼的串，理论上进不来非数字，兜一下别让钩子抛。
                return -1;
            }
        }
        return -1;
    }

    private static boolean enabled() {
        long now = android.os.SystemClock.uptimeMillis();
        long ts = cachedEnabledAt;
        if (ts != 0L && (now - ts) < ENABLED_CACHE_MS) {
            return cachedEnabled;
        }
        boolean val;
        try {
            Method getter = propGet;
            if (getter == null) {
                getter = Class.forName("android.os.SystemProperties")
                        .getMethod("get", String.class, String.class);
                propGet = getter;
            }
            Object value = getter.invoke(null, SWITCH, "1");
            val = !"0".equals(value);
        } catch (Throwable t) {
            // 读不到开关就当它开着：这个钩子的失效方向是「照旧被杀」，不是「停不掉」。
            val = true;
        }
        cachedEnabled = val;
        cachedEnabledAt = now;
        return val;
    }

    /**
     * 单独为 {@code com.oshare.airdrop/.SendActivity} 禁用 ColorOS 自由浮窗 / 浮窗分享。
     *
     * <p>ColorOS 17 的浮窗分享与自由浮窗判断经由两条统一入口：
     * <ol>
     *   <li>{@code FlexibleWindowUtils.isSupportFlexibleWindow(String pkg, String cpn, int userId)}
     *       —— {@code OplusZoomStarter.adjustOptionsForZoom}、{@code OplusZoomWindowUtil.isSupportZoomMode(ComponentName)}
     *       及 {@code FlexibleTaskController} 全部汇流于此；返回 {@code false} 时系统自动把启动模式改回全屏。</li>
     *   <li>{@code OplusZoomWindowConfig.isSupportZoomMode(String target, int userId, String callPkg, Bundle ext)}
     *       —— 供系统分享面板等跨进程查询目标组件是否支持小窗。</li>
     * </ol>
     * 两条均只拦截 {@code SendActivity}，{@code MainActivity} 及其他应用原样放行。
     */
    private static void hookSendNoZoom(XposedModule module, ClassLoader loader) {
        int hooked = 0;
        try {
            Class<?> flexUtils = Class.forName(
                    "com.android.server.wm.FlexibleWindowUtils", false, loader);
            Method m = flexUtils.getDeclaredMethod(
                    "isSupportFlexibleWindow", String.class, String.class, int.class);
            module.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-send-no-zoom-flex")
                    .intercept(chain -> {
                        Object pkg = chain.getArg(0);
                        Object cpn = chain.getArg(1);
                        if (isSendActivity(pkg instanceof String ? (String) pkg : null,
                                cpn instanceof String ? (String) cpn : null) && enabled()) {
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
            hooked++;
        } catch (Throwable t) {
            info("发送页禁小窗（FlexibleWindowUtils）未挂上：" + t.getClass().getSimpleName());
        }

        try {
            Class<?> zoomCfg = Class.forName(
                    "com.android.server.wm.OplusZoomWindowConfig", false, loader);
            Method m = zoomCfg.getDeclaredMethod(
                    "isSupportZoomMode", String.class, int.class, String.class,
                    android.os.Bundle.class);
            module.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-send-no-zoom-cfg")
                    .intercept(chain -> {
                        Object target = chain.getArg(0);
                        if (target instanceof String && isSendActivity(null, (String) target)
                                && enabled()) {
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    });
            hooked++;
        } catch (Throwable t) {
            info("发送页禁小窗（OplusZoomWindowConfig）未挂上：" + t.getClass().getSimpleName());
        }

        info("发送页禁小窗：钩住 " + hooked + " 个入口");
    }

    /** 仅匹配 {@code com.oshare.airdrop/.SendActivity}，不误伤 MainActivity 或其他界面。 */
    private static boolean isSendActivity(String pkg, String cpn) {
        if (cpn == null || cpn.isEmpty()) {
            return false;
        }
        if ("com.oshare.airdrop/.SendActivity".equals(cpn)
                || "com.oshare.airdrop/com.oshare.airdrop.SendActivity".equals(cpn)
                || "com.oshare.airdrop.SendActivity".equals(cpn)) {
            return true;
        }
        return PKG.equals(pkg)
                && (cpn.endsWith("/.SendActivity") || cpn.endsWith(".SendActivity"));
    }

    /**
     * 拦截 {@code ActiveServices.stopInBackgroundLocked(int uid)}，防止 ColorOS / AMS
     * 在后台空闲时以 {@code Stopping service due to app idle} 停掉非前台运行的 {@code ReceiveService}。
     */
    private static void hookActiveServicesIdle(XposedModule module, ClassLoader loader) {
        final String ACTIVE_SERVICES = "com.android.server.am.ActiveServices";
        try {
            Class<?> cls = Class.forName(ACTIVE_SERVICES, false, loader);
            try {
                java.lang.reflect.Field amField = cls.getDeclaredField("mAm");
                amField.setAccessible(true);
                activeServicesAmField = amField;
            } catch (Throwable ignored) {
                // 回退到 ownUid 缓存
            }
            Method m = cls.getDeclaredMethod("stopInBackgroundLocked", int.class);
            module.hook(m)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-keepalive-idle-service")
                    .intercept(chain -> {
                        try {
                            Object arg0 = chain.getArg(0);
                            if (arg0 instanceof Integer) {
                                int uid = (Integer) arg0;
                                int targetUid = resolveOwnUidFromActiveServices(chain.getThisObject());
                                if (targetUid > 0 && uid == targetUid && enabled()) {
                                    int n = ++idleServiceBlocked;
                                    if (n <= 5 || n % 50 == 0) {
                                        info("已拦 ActiveServices.stopInBackgroundLocked(uid="
                                                + uid + ")，避免 ReceiveService 空闲被停，第 " + n + " 次");
                                    }
                                    return null;
                                }
                            }
                        } catch (Throwable ignored) {
                            // 兜底放行原方法，绝不拖垮 system_server
                        }
                        return chain.proceed();
                    });
            info("非前台空闲停服务保护：已钩住 ActiveServices.stopInBackgroundLocked(int)");
        } catch (Throwable t) {
            info("非前台空闲停服务保护未挂上：" + t.getClass().getSimpleName());
        }
    }

    /** 懒解析 {@value #PKG} 的 uid，优先复用 {@link #ownUid}，未命中时从 ActiveServices.mAm.mContext 查一次。 */
    private static int resolveOwnUidFromActiveServices(Object activeServices) {
        int cached = ownUid;
        if (cached > 0) {
            return cached;
        }
        if (activeServices == null || activeServicesAmField == null) {
            return -1;
        }
        try {
            Object am = activeServicesAmField.get(activeServices);
            if (am == null) {
                return -1;
            }
            java.lang.reflect.Field ctxField = am.getClass().getDeclaredField("mContext");
            ctxField.setAccessible(true);
            Object ctxObj = ctxField.get(am);
            if (ctxObj instanceof android.content.Context) {
                int uid = ((android.content.Context) ctxObj).getPackageManager()
                        .getPackageUid(PKG, 0);
                if (uid > 0) {
                    ownUid = uid;
                    return uid;
                }
            }
        } catch (Throwable ignored) {
            // 查不到就等 OomAdjuster / HANS 首次经过时自动填充
        }
        return -1;
    }

    /**
     * 拦截 {@code com.android.server.am.psc.OomAdjuster.applyOomAdjLSP}（Android 17 / ColorOS 17），
     * 在 {@code com.oshare.airdrop} 有已启动服务（{@code ReceiveService}）运行期间将 {@code curAdj}
     * 钳制在不高于 {@link #PERCEPTIBLE_APP_ADJ}（200），与前台感知服务同级，防止后台内存紧张时被 LMKD 回收。
     * 前台/可见态（adj &lt;= 200）及服务停止后均不做干预。
     */
    private static void hookOomAdjuster(XposedModule module, ClassLoader loader) {
        final String OOM_ADJ = "com.android.server.am.psc.OomAdjuster";
        final String PROC_REC = "com.android.server.am.psc.ProcessRecordInternal";
        try {
            Class<?> oomCls = Class.forName(OOM_ADJ, false, loader);
            Class<?> procCls = Class.forName(PROC_REC, false, loader);

            java.lang.reflect.Field procNameField = procCls.getDeclaredField("processName");
            procNameField.setAccessible(true);
            java.lang.reflect.Field uidField = procCls.getDeclaredField("uid");
            uidField.setAccessible(true);
            Method hasStarted = procCls.getDeclaredMethod("getHasStartedServices");
            hasStarted.setAccessible(true);
            Method getCurAdj = procCls.getDeclaredMethod("getCurAdj");
            getCurAdj.setAccessible(true);
            Method setCurAdj = procCls.getDeclaredMethod("setCurAdj", int.class);
            setCurAdj.setAccessible(true);
            Method getCurRawAdj = procCls.getDeclaredMethod("getCurRawAdj");
            getCurRawAdj.setAccessible(true);
            Method setCurRawAdj = procCls.getDeclaredMethod("setCurRawAdj", int.class);
            setCurRawAdj.setAccessible(true);

            priProcessNameField = procNameField;
            priUidField = uidField;
            priGetPidMethod = findNoArgMethod(procCls, "getPid");
            priPidField = findField(procCls, "mPid");
            if (priPidField == null) {
                priPidField = findField(procCls, "pid");
            }
            priHasStartedServicesMethod = hasStarted;
            priGetCurAdjMethod = getCurAdj;
            priSetCurAdjMethod = setCurAdj;
            priGetCurRawAdjMethod = getCurRawAdj;
            priSetCurRawAdjMethod = setCurRawAdj;

            Method applyMethod = oomCls.getDeclaredMethod("applyOomAdjLSP", procCls, boolean.class);
            module.hook(applyMethod)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-keepalive-oom-adj")
                    .intercept(chain -> {
                        try {
                            Object state = chain.getArg(0);
                            if (state != null) {
                                Object procName = priProcessNameField.get(state);
                                if (PKG.equals(procName)) {
                                    int uid = priUidField.getInt(state);
                                    if (uid > 0 && ownUid != uid) {
                                        ownUid = uid;
                                    }
                                    int pid = extractPid(state);
                                    if (pid > 0 && ownPid != pid) {
                                        ownPid = pid;
                                    }
                                    if (enabled()
                                            && Boolean.TRUE.equals(priHasStartedServicesMethod.invoke(state))) {
                                        int curAdj = (Integer) priGetCurAdjMethod.invoke(state);
                                        if (curAdj > PERCEPTIBLE_APP_ADJ) {
                                            priSetCurAdjMethod.invoke(state, PERCEPTIBLE_APP_ADJ);
                                            int curRawAdj = (Integer) priGetCurRawAdjMethod.invoke(state);
                                            if (curRawAdj > PERCEPTIBLE_APP_ADJ) {
                                                priSetCurRawAdjMethod.invoke(state, PERCEPTIBLE_APP_ADJ);
                                            }
                                            int n = ++adjClamped;
                                            if (n <= 5 || n % 100 == 0) {
                                                info("已抬升 " + PKG + " OOM adj: " + curAdj
                                                        + " -> " + PERCEPTIBLE_APP_ADJ + "，第 " + n + " 次");
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {
                            // 兜底放行原方法，绝不拖垮 system_server
                        }
                        return chain.proceed();
                    });
            info("OOM adj 保护：已钩住 OomAdjuster.applyOomAdjLSP（上限 " + PERCEPTIBLE_APP_ADJ + "）");
        } catch (Throwable t) {
            info("OOM adj 保护未挂上：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 拦截 ColorOS Athena 划掉后台卡片时绕过 {@code forceStopPackage} 的直接杀进程路径：
     * {@code ProcessRecord.killLocked(..., reason="o-kill(40)", reasonCode=13, subReason=2040, ...)}
     * 以及 {@code ProcessList.killPackageProcessesLSP}。
     *
     * <p>只拦 Athena 后台清理（reason 含 {@code o-kill} 或 {@code subReason == 2040}），
     * 绝不拦崩溃、ANR、应用更新或用户在设置里手动点的「强制停止」。
     */
    private static void hookProcessKill(XposedModule module, ClassLoader loader) {
        int hooked = 0;
        int index = 0;
        try {
            Class<?> prCls = Class.forName("com.android.server.am.ProcessRecord", false, loader);
            java.lang.reflect.Field procNameField = findField(prCls, "processName");
            java.lang.reflect.Field infoField = findField(prCls, "info");
            for (Method method : prCls.getDeclaredMethods()) {
                if (!"killLocked".equals(method.getName())) {
                    continue;
                }
                final Method target = method;
                try {
                    module.hook(target)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                            .setId("opairdrop-keepalive-kill-" + (index++))
                            .intercept(chain -> {
                                try {
                                    if (enabled() && isOwnProcessRecord(chain.getThisObject(), procNameField, infoField)) {
                                        String reason = matchAthenaSoftKill(chain, target);
                                        if (reason != null) {
                                            int n = ++killBlocked;
                                            info("拦截 Athena 杀进程 " + PKG + "（" + reason + "），第 " + n + " 次");
                                            return null;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                    // 兜底放行原方法，绝不拖垮 system_server
                                }
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    warn("钩不上 ProcessRecord." + target.getName(), t);
                }
            }
        } catch (Throwable t) {
            info("ProcessRecord.killLocked 未挂上：" + t.getClass().getSimpleName());
        }

        try {
            Class<?> plCls = Class.forName("com.android.server.am.ProcessList", false, loader);
            for (Method method : plCls.getDeclaredMethods()) {
                if (!"killPackageProcessesLSP".equals(method.getName())) {
                    continue;
                }
                final Method target = method;
                final boolean returnsBoolean = target.getReturnType() == boolean.class
                        || target.getReturnType() == Boolean.class;
                try {
                    module.hook(target)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                            .setId("opairdrop-keepalive-plkill-" + (index++))
                            .intercept(chain -> {
                                try {
                                    if (enabled() && indexOfPkg(chain, target) >= 0) {
                                        String reason = matchAthenaSoftKill(chain, target);
                                        if (reason != null) {
                                            int n = ++killBlocked;
                                            info("拦截 ProcessList 杀包 " + PKG + "（" + reason + "），第 " + n + " 次");
                                            return returnsBoolean ? Boolean.FALSE : null;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    warn("钩不上 ProcessList." + target.getName(), t);
                }
            }
        } catch (Throwable t) {
            info("ProcessList.killPackageProcessesLSP 未挂上：" + t.getClass().getSimpleName());
        }
        try {
            Class<?> athenaCls = Class.forName(
                    "com.android.server.am.OplusAthenaAmManager", false, loader);
            for (Method method : athenaCls.getDeclaredMethods()) {
                if (!"notifyAppKillReason".equals(method.getName())) {
                    continue;
                }
                final Method target = method;
                try {
                    module.hook(target)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                            .setId("opairdrop-keepalive-athena-notify-" + (index++))
                            .intercept(chain -> {
                                try {
                                    if (enabled() && ownUid > 0) {
                                        String reason = matchAthenaSoftKill(chain, target);
                                        if (reason != null && target.getParameterCount() >= 2) {
                                            Object a0 = chain.getArg(0);
                                            Object a1 = chain.getArg(1);
                                            if (a0 instanceof Integer i0 && a1 instanceof Integer i1) {
                                                int matchedPid = -1;
                                                if (i1 == ownUid && i0 > 0) {
                                                    matchedPid = i0;
                                                } else if (i0 == ownUid && i1 > 0) {
                                                    matchedPid = i1;
                                                }
                                                if (matchedPid > 0) {
                                                    athenaBlockedPid = matchedPid;
                                                    athenaBlockedUntilMs = android.os.SystemClock
                                                            .elapsedRealtime() + ATHENA_KILL_WINDOW_MS;
                                                    int n = ++killBlocked;
                                                    info("拦截 Athena notifyAppKillReason " + PKG
                                                            + " pid=" + matchedPid + "（" + reason
                                                            + "），第 " + n + " 次");
                                                    return null;
                                                }
                                            }
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    warn("钩不上 OplusAthenaAmManager." + target.getName(), t);
                }
            }
        } catch (Throwable t) {
            info("OplusAthenaAmManager.notifyAppKillReason 未挂上：" + t.getClass().getSimpleName());
        }

        // ColorOS 17 Athena 的 OplusClearSystemService 在 system_server 进程内直接调
        // android.os.Process.killProcess(pid) 与异步 Handler 的 Process.killProcessGroup(uid, pid)
        // 完成 o-kill(40) 划卡杀进程，完全绕过 AMS.forceStopPackage 和 ProcessRecord.killLocked。
        // 热路径仅做 2 次 volatile int 比较（零分配）；只对本应用且命中 notifyAppKillReason 窗口
        // 或调用栈来自 com.oplus.athena.* 的软杀拦截，绝不影响崩溃、ANR、更新或设置页手动强停。
        try {
            Method killProc = android.os.Process.class.getDeclaredMethod("killProcess", int.class);
            module.hook(killProc)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                    .setId("opairdrop-keepalive-prockill-" + (index++))
                    .intercept(chain -> {
                        try {
                            Object arg0 = chain.getArg(0);
                            if (arg0 instanceof Integer pid && pid > 0
                                    && shouldBlockDirectKill(pid, -1)) {
                                int n = ++killBlocked;
                                info("拦截 Athena Process.killProcess(" + pid + ") " + PKG
                                        + "，第 " + n + " 次");
                                return null;
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
            hooked++;
        } catch (Throwable t) {
            warn("钩不上 Process.killProcess", t);
        }

        try {
            for (Method method : android.os.Process.class.getDeclaredMethods()) {
                if (!"killProcessGroup".equals(method.getName())
                        || method.getParameterCount() != 2) {
                    continue;
                }
                final Method target = method;
                final Class<?> retType = target.getReturnType();
                try {
                    module.hook(target)
                            .setPriority(XposedInterface.PRIORITY_DEFAULT)
                            .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH)
                            .setId("opairdrop-keepalive-procgrp-" + (index++))
                            .intercept(chain -> {
                                try {
                                    Object a0 = chain.getArg(0);
                                    Object a1 = chain.getArg(1);
                                    if (a0 instanceof Integer uid && a1 instanceof Integer pid
                                            && shouldBlockDirectKill(pid, uid)) {
                                        int n = ++killBlocked;
                                        info("拦截 Athena Process.killProcessGroup(" + uid
                                                + "," + pid + ") " + PKG + "，第 " + n + " 次");
                                        if (retType == boolean.class || retType == Boolean.class) {
                                            return Boolean.FALSE;
                                        }
                                        if (retType == int.class || retType == Integer.class) {
                                            return 0;
                                        }
                                        return null;
                                    }
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    warn("钩不上 Process.killProcessGroup", t);
                }
            }
        } catch (Throwable t) {
            warn("枚举 Process.killProcessGroup 失败", t);
        }

        info("Athena o-kill 保护：已钩住 " + hooked + " 个杀进程入口");
    }

    private static boolean shouldBlockDirectKill(int pid, int uid) {
        int blockedPid = athenaBlockedPid;
        if (blockedPid > 0 && pid == blockedPid
                && android.os.SystemClock.elapsedRealtime() <= athenaBlockedUntilMs) {
            return enabled();
        }
        boolean isOwn = (pid > 0 && pid == ownPid) || (uid > 0 && uid == ownUid);
        if (!isOwn) {
            return false;
        }
        return enabled() && isAthenaCaller();
    }

    private static boolean isAthenaCaller() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        for (StackTraceElement frame : frames) {
            String cls = frame.getClassName();
            if (cls != null && cls.startsWith("com.oplus.athena.")) {
                return true;
            }
        }
        return false;
    }

    private static Method findNoArgMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static int extractPid(Object state) {
        try {
            Method m = priGetPidMethod;
            if (m != null) {
                Object v = m.invoke(state);
                if (v instanceof Integer p && p > 0) {
                    return p;
                }
            }
            java.lang.reflect.Field f = priPidField;
            if (f != null) {
                int p = f.getInt(state);
                if (p > 0) {
                    return p;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static java.lang.reflect.Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static boolean isOwnProcessRecord(
            Object pr,
            java.lang.reflect.Field procNameField,
            java.lang.reflect.Field infoField) {
        if (pr == null) {
            return false;
        }
        try {
            if (procNameField != null) {
                Object name = procNameField.get(pr);
                if (PKG.equals(name)) {
                    return true;
                }
            }
            if (infoField != null) {
                Object ai = infoField.get(pr);
                if (ai instanceof android.content.pm.ApplicationInfo
                        && PKG.equals(((android.content.pm.ApplicationInfo) ai).packageName)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 识别 ColorOS Athena 后台清理触发的软杀（如 {@code o-kill(40)} / {@code subReason=2040}）。
     * 返回命中原因文本，否则返回 {@code null}（放行原方法）。
     */
    private static String matchAthenaSoftKill(XposedInterface.Chain chain, Method target) {
        int count = target.getParameterCount();
        String matched = null;
        boolean hasSubreason2040 = false;
        for (int i = 0; i < count; i++) {
            Object arg = chain.getArg(i);
            if (arg instanceof String s) {
                String lower = s.toLowerCase(java.util.Locale.ROOT);
                // 绝不拦截崩溃、ANR、安装更新或设置页手动强停
                if (lower.contains("crash") || lower.contains("anr")
                        || lower.contains("install") || lower.contains("uninstall")
                        || lower.contains("user request") || lower.startsWith("stop ")) {
                    return null;
                }
                if (lower.contains("o-kill") || lower.contains("remove task")) {
                    matched = s;
                }
            } else if (arg instanceof Integer n && n == 2040) {
                hasSubreason2040 = true;
            }
        }
        if (matched != null) {
            return matched;
        }
        if (hasSubreason2040) {
            return "subReason=2040";
        }
        return null;
    }
}
