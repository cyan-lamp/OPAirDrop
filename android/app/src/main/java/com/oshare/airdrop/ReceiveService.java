package com.oshare.airdrop;

import com.oshare.airdrop.net.AwdlPower;
import com.oshare.airdrop.net.CoexArbiter;
import com.oshare.airdrop.net.DriverSetup;
import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.hook.HansGuard;
import com.oshare.airdrop.hook.KeepAlive;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.receive.LiveCard;
import com.oshare.airdrop.net.RadioSession;
import com.oshare.airdrop.net.StackKeeper;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.IBinder;

/**
 * 接收端的前台身份：让「这十分钟里可以被找到」是一句能兑现的话。
 *
 * <p># 为什么非要有它
 *
 * <p>接收端是一个守护线程，线程活在进程里。应用没有页面、也没有前台服务时，这个进程就是系统
 * 随时可以回收的缓存进程——屏幕一黑、内存一紧，端口就没了，而对面的手机上看到的是「这个设备
 * 不可用」。旧版踩过同一条线：关掉 Activity 大约九十秒后，ColorOS 用
 * {@code Stopping service due to app idle} 收走了它。
 *
 * <p># 为什么类型是 connectedDevice
 *
 * <p>前台服务必须申报类型。这里做的是与外部设备直接通信，{@code connectedDevice} 就是这一类；
 * {@code dataSync} 也说得通，但它自带时限，而「十分钟窗口」正好会撞上那个时限——用一个有期限的
 * 类型去实现一个有期限的功能，到期时说不清是谁先放弃的。
 *
 * <p># 它不决定开不开
 *
 * <p>该不该收由 {@link #listening} 判断（跟互传，或人手动开的）。这个服务只负责在「该收」
 * 的时候把进程钉住，在「不该收」的时候退出。两份判断就是两个真相，所以这里一句 if 都没有，
 * 只有 {@link #listening} 这一个谓词。
 */
public final class ReceiveService extends Service {

    private static final String TAG = "OPAirDrop";

    /** 旧版常驻通知 ID 与渠道名，仅用于升级后清理残留。 */
    private static final int LEGACY_NOTIFICATION = 0x0A1D;
    private static final String LEGACY_CHANNEL = "receive";

    private static final String PREFERENCES = "opairdrop";

    private static final String MANUAL = "receive.manual";

    /** 这次「开」到什么时刻为止（毫秒时间戳）。0 表示一直开。 */
    private static final String UNTIL = "receive.until";

    /** 控制中心与首页「接收文件」默认开启时长（10 分钟，仿 iOS 隔空投送；到期时若有传输则顺延至结束）。 */
    public static final long DEFAULT_WINDOW_MINUTES = 10L;

    /** 限时接收的收摊计时器。 */
    private static final android.os.Handler CLOSER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** 这个进程里真的有接收端在跑。 */
    private static volatile boolean running;

    /** 当前存活的 ReceiveService 实例，仅在活跃传输期间借用传输卡片临时升级为前台服务。 */
    private static volatile ReceiveService instance;

    /** 是否已通过活跃传输卡片挂载为前台服务（空闲时始终为 false，不产生常驻通知）。 */
    private static volatile boolean foregroundAttached;

    /** 当前挂载在前台服务上的通知 ID（仅在 {@link #FG_LOCK} 下读写）。 */
    private static int foregroundId;

    private static final Object FG_LOCK = new Object();

    /** 服务此刻在不在跑。给磁贴与看护共用的活判据。 */
    public static boolean running() {
        return running;
    }

    /**
     * 传输进行中时，复用正在展示的流体云/进度通知将 ReceiveService 临时提升为前台服务，
     * 防止划掉任务卡片时 ColorOS Athena 以 o-kill(40) 杀进程；空闲态不调用，保持零常驻通知。
     */
    public static void promoteForeground(int notificationId, Notification notification) {
        if (notification == null) {
            return;
        }
        synchronized (FG_LOCK) {
            if (foregroundAttached && foregroundId == notificationId) {
                return;
            }
            ReceiveService svc = instance;
            if (svc == null) {
                return;
            }
            try {
                svc.startForeground(notificationId, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                boolean first = !foregroundAttached || foregroundId != notificationId;
                foregroundAttached = true;
                foregroundId = notificationId;
                if (first) {
                    Log.i(TAG, "ReceiveService 已借用传输卡片临时升级前台服务 id=" + notificationId);
                }
            } catch (Throwable t) {
                Log.w(TAG, "ReceiveService 临时升级前台服务失败（继续后台传输）：" + t);
            }
        }
    }

    /**
     * 传输结束或卡片重建前解除临时前台服务，保留通知本身（STOP_FOREGROUND_DETACH）。
     */
    public static void demoteForeground() {
        demoteForeground(false);
    }

    /**
     * 解除临时前台服务。{@code remove=true} 时同时移除前台绑定通知（STOP_FOREGROUND_REMOVE），
     * 避免 Android NMS 因 FLAG_FOREGROUND_SERVICE 静默忽略随后的 manager.cancel(id)。
     */
    public static void demoteForeground(boolean remove) {
        synchronized (FG_LOCK) {
            if (!foregroundAttached) {
                return;
            }
            ReceiveService svc = instance;
            foregroundAttached = false;
            foregroundId = 0;
            if (svc == null) {
                return;
            }
            try {
                svc.stopForeground(remove ? Service.STOP_FOREGROUND_REMOVE : Service.STOP_FOREGROUND_DETACH);
                Log.i(TAG, "ReceiveService 已解除传输期前台服务"
                        + (remove ? "并移除绑定通知" : "，回到零常驻通知"));
            } catch (Throwable t) {
                Log.w(TAG, "ReceiveService 解除前台服务失败：" + t);
            }
        }
    }

    /**
     * 若当前前台服务正绑定在指定通知 ID 上，则先解除前台绑定（按需移除通知），
     * 确保随后的 {@code NotificationManager.cancel(id)} 不会被系统忽略。
     */
    public static void demoteForegroundIfMatching(int notificationId, boolean remove) {
        synchronized (FG_LOCK) {
            if (!foregroundAttached || foregroundId != notificationId) {
                return;
            }
        }
        demoteForeground(remove);
    }

    /** {@link #onBind} 交出去的那张空位。没有方法，也没有状态：它只证明「实例建出来了」。 */
    private static final IBinder SEAT = new Binder();

    /** 人手动开了接收端没有。 */
    public static boolean manual(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getBoolean(MANUAL, false);
    }

    /** 记下（或撤掉）手动开的凭据。磁贴与功能页那个开关是写者。 */
    public static void setManual(Context context, boolean on) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(MANUAL, on).putLong(UNTIL, 0).apply();
        CoexArbiter.syncAirdropStateToSystemUi(context, false);
    }

    /**
     * 开接收。{@code minutes <= 0} 表示一直开（磁贴走这条）；正数留给需要限时的调用方。
     *
     * <p>期限那段原来服务于磁贴面板里的「iPhone（10 分钟）」。面板已经撤掉，磁贴现在是一个纯粹
     * 的开关——给 {@code 0}，开了就一直收、关了就停，不再有会自己到期的中间态。
     */
    public static void enable(Context context, long minutes) {
        if (HotspotState.active(context)) {
            Log.i(TAG, "个人热点已开启，保持关闭隔空投送接收");
            setManual(context, false);
            stop(context);
            AirdropTile.refresh(context);
            return;
        }
        long until = minutes <= 0 ? 0 : System.currentTimeMillis() + minutes * 60_000L;
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .edit().putBoolean(MANUAL, true).putLong(UNTIL, until).apply();
        // 先叫看护者，再起服务：这一段之后本进程就要开始收包了，而 HANS 什么时候来冻它不由
        // 我们决定。见 armGuard。
        armGuard(context);
        apply(context);
        AwdlPower.onReceiveEnabled(context);
        CoexArbiter.syncAirdropStateToSystemUi(context, false);
    }

    /**
     * 入站连接全部结束时回调：若 10 分钟窗口已到期，立即干净关停接收并更新磁贴；
     * 无论是否到期都重新裁决一次 AWDL 链路是否需要休眠（例如传输期间已经息屏）。
     */
    public static void onTransferEnded(Context context) {
        Context app = context.getApplicationContext();
        if (!Listener.busy()) {
            demoteForeground();
        }
        if (manual(app)) {
            long until = app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .getLong(UNTIL, 0);
            if (until > 0 && System.currentTimeMillis() >= until && !Listener.busy()) {
                Log.i(TAG, "10 分钟接收到期且传输已结束，自动关闭接收");
                setManual(app, false);
                stop(app);
                AirdropTile.refresh(app);
            }
        }
        AwdlPower.onTransferEnded(app);
    }

    /**
     * 把内核层那个看护者叫起来。只在「人决定要收」这一刻叫一次。
     *
     * <p>看护者是 {@code awdl-stack.sh} 里那段循环，把本进程从冻结的 cgroup 子树挪到
     * {@code /sys/fs/cgroup/system}，见那个文件 GUARD 那一段。这里只负责让它的寿命等于
     * {@link #MANUAL} 的寿命：开监听时它在，关掉三分钟后它自己走。
     *
     * <p>为什么不在 {@code boot} 那里了事：建链和想收是两次按键，最常见的顺序是先建链、
     * 后开磁贴。由 {@code boot} 顺手拉起的看护者在那时读到的是 `receive.manual=false`，
     * 人还没走到磁贴它就已经走了——那正是它需要防的那件事。
     *
     * <p>另一条线程：{@code su} 这一跳是几十到几百毫秒，而磁贴那一下是按秒算的。失败不断言
     * 任何事——没有 root 的机器上收包本来就只是应用层的事，链路有没有建由 {@link StackKeeper}
     * 在通知栏上如实说。
     */
    private static void armGuard(Context context) {
        Context app = context.getApplicationContext();
        AppExecutors.io().execute(() -> {
            DriverSetup.Result result = DriverSetup.watch(app);
            int code = result.code();
            if (code != 0) {
                // 不是 subtitle()：那一句在没有 problem 的时候会退回读 stack-state 的回执，
                // 于是「脚本里没有 watch 这个子命令」会被写成「已就绪：AWDL 在 wonder0 上…」，
                // 一句真话回答了一个没人问的问题。这里要的是脚本自己最后说的那一行。
                String why = result.problem();
                if (why.isEmpty() && !result.lines().isEmpty()) {
                    why = result.lines().get(result.lines().size() - 1);
                }
                Log.w(TAG, "看护者没能起来：code=" + code + (why.isEmpty() ? "" : " " + why));
            }
        });
    }

    /** 这次开启的到期时间戳（毫秒）；0 表示一直开或未开启。 */
    public static long until(Context context) {
        if (!manual(context)) {
            return 0L;
        }
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getLong(UNTIL, 0L);
    }

    /** 剩下的毫秒数；0 表示一直开；负数表示已经过期。 */
    public static long remaining(Context context) {
        long until = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getLong(UNTIL, 0);
        return until == 0 ? 0 : until - System.currentTimeMillis();
    }

    /**
     * 该不该收：只看那一个开关。
     *
     * <p>2026-11-16 起这条判据不再读互传的「所有人（10 分钟）」：那个窗口是别人的计时器，十分钟
     * 一到就自己关掉，而我们的接收端会跟着安静地停——屏幕上没有任何说法，人只会觉得"又不好使
     * 了"。现在只有一个凭据：{@link #manual}，由控制中心那块【AirDrop】磁贴（和功能页那个开关）
     * 写。开关开着就收，关掉就停，没有第三种状态。
     */
    public static boolean listening(Context context) {
        if (HotspotState.active(context)) {
            return false;
        }
        if (!manual(context)) {
            return false;
        }
        long until = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                .getLong(UNTIL, 0);
        if (until == 0 || System.currentTimeMillis() < until) {
            return true;
        }
        // 时间到期时若有活跃入站传输，绝不强行打断；等传输结束后由 onTransferEnded() 关闭。
        return Listener.busy();
    }

    /** 把进程状态对齐到 {@link #listening}。幂等，可以在任何线程调用。 */
    public static void apply(Context context) {
        if (listening(context)) {
            start(context);
        } else {
            stop(context);
        }
    }

    /** 把进程状态对齐到那块磁贴的开关。幂等，可以在任何线程调用。 */
    public static void follow(Context context) {
        apply(context.getApplicationContext());
    }

    private static void start(Context context) {
        poke(context);
        Intent intent = new Intent(context, ReceiveService.class);
        try {
            context.startService(intent);
        } catch (RuntimeException refused) {
            Log.i(TAG, "后台 startService 受限，已由绑定维持接收服务：" + refused.getMessage());
        }
    }

    private static void stop(Context context) {
        // 先松手再停。反过来的话，stopService 拆掉了实例，可那条绑定线还拉着
        // 「还有人在要它」，系统会把它重新建起来——磁贴关了、8770 又亮着，
        // 而人以为它关了。见 release()。
        release(context);
        try {
            context.stopService(new Intent(context, ReceiveService.class));
        } catch (RuntimeException ignored) {
            // 已经不在跑了。
        }
    }

    /**
     * 用一次绑定把服务叫醒：不给它「后台启动」这一个理由拒绝的机会。
     *
     * <p># 它补的是哪一条
     *
     * <p>2026-11-18 真机上量到的那条：应用在后台（桌面或最近任务里，进程还在但在缓存组）
     * 时从磁贴点「开」，{@code receive.manual} 写成了 true，磁贴也亮着，而
     * {@code dumpsys activity services com.oshare.airdrop} 里是这么写的——
     *
     * <pre>
     *   ServiceRecord{… com.oshare.airdrop/.ReceiveService}
     *     app=null                       ← 没有 attach 到任何进程
     *     startRequested=true
     *     code:SYSTEM_ALLOW_LISTED       ← 系统说了「允许」
     *     startForegroundCount=0         ← 但一次 startForeground 都没发生过
     * </pre>
     *
     * <p>也就是：{@code startForegroundService} 被**接受**了，却没有被执行。onStartCommand
     * 从来没有被调用过，于是 8770 没人听、mDNS 与蓝牙都没发、iPhone 的分享面板里干干净净。
     * 人这时看到的是一格亮着的磁贴，而唯一的出路是把应用切到前台——那一刻挂起的启动才被兑现。
     * 这就是「关了再开就收不到，必须打开 App」这条报告的机制。
     *
     * <p># 为什么绑定能过去
     *
     * <p>{@code startForegroundService} 与 {@code bindService} 在 AMS 里走的是两条路：前者
     * 带着「后台启动前台服务」的全套审查（那个 ALLOW_LISTED 就是审查的结论），后者只有一个
     * 条件——调用方（此刻正被系统点着的那块磁贴）活着。绑定到自己的服务时，AMS 直接把这个
     * service 实例建出来（{@code bringUpServiceLocked}），挂起的启动也随之兑现。
     *
     * <p># 这条线要留着，不能连上就解绑
     *
     * <p>第一版是「连上就解绑」，理由是这次绑定要的只是「把实例建出来」。真机上量到的是另一种
     * 结局：解绑 30 毫秒后系统把它拆了——
     *
     * <pre>
     *   19:34:59.214  ble: starting
     *   19:34:59.215  announcing 7f5ed39dbd10 at air.local:8770 on awdltun0
     *   19:34:59.244  ble stopped: idle          ← 29 毫秒
     * </pre>
     *
     * <p>因为拆与不拆取决于「还有没有人要它」。这次 startForegroundService 正是那个被接受但
     * 没被兑现的请求（见上面的 dumpsys），它不构成一个理由；真正让实例站着的是这条绑定。
     * 解绑等于把刚敲开的门又关上，磁贴亮着、8770 又没人听了。
     *
     * <p>所以这条线一直持到「关」：{@link #release} 在 {@link #stop} 里被调用，那一刻两个理由
     * 一起拿走。这中间它不花任何东西——绑定在自己的服务上，没有可见的副作用。
     *
     * <p>失败只记一行：没有这一次，磁贴仍然是磁贴，只是又回到那条「必须打开 App」的路上。
     */
    public static void poke(Context context) {
        if (HotspotState.active(context)) {
            return;
        }
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, ReceiveService.class);
        ServiceConnection fresh = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                // 什么也不做。这一次绑定的全部用处已经在 AMS 里兑现了：实例建出来了。
                //
                // 这里**不能**解绑。真机上量到过：解绑的 30 毫秒后系统把服务拆了
                // （onDestroy → `ble stopped: idle`），因为拆与不拆取决于「还有没有人要它」，
                // 而这次 startForegroundService 正是那个没被兑现的请求（见上面的 dumpsys）。
                // 解绑等于把刚敲开的门又关上，磁贴亮着、8770 又没人听了。
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                // 服务被系统收走了（或者我们自己停的）。下一次「开」会重新 poke。
                forget(this);
            }
        };
        synchronized (ReceiveService.class) {
            if (bond != null) {
                // 已经绑着了。第二次 bind 会在 AMS 里多出一条连接记录，而它换不回任何东西。
                return;
            }
            try {
                if (app.bindService(intent, fresh, Context.BIND_AUTO_CREATE)) {
                    bond = fresh;
                }
            } catch (RuntimeException refused) {
                Log.w(TAG, "绑定接收服务没成：" + refused);
            }
        }
    }

    /**
     * 松手：把 {@link #poke} 那次绑定解掉。
     *
     * <p>必须在 {@link #stop} 之前——「关」这个动作要同时拿走两个理由，缺一个服务都还在：
     * 一个是 {@code stopService}，另一个就是这条绑定的线。只解绑不停服务，服务会因为
     * startRequested 还在而活着；只停服务不解绑，它会被这条线拉着不放。
     */
    private static void release(Context context) {
        ServiceConnection held;
        synchronized (ReceiveService.class) {
            held = bond;
            bond = null;
        }
        if (held == null) {
            return;
        }
        try {
            context.getApplicationContext().unbindService(held);
        } catch (RuntimeException ignored) {
            // 系统已经先解了（进程被杀过，或者服务被收走时自动断的）。
        }
    }

    private static void forget(ServiceConnection which) {
        synchronized (ReceiveService.class) {
            if (bond == which) {
                bond = null;
            }
        }
    }

    /**
     * {@link #poke} 那条线。非 null 就代表「我们还绑着它」。
     *
     * <p>它是这个类里唯一一处「因为有人在要它，所以服务必须活着」的状态，所以 {@link #stop}
     * 要把它清掉——否则关掉之后再点开、再关，服务永远停不下来。
     */
    private static ServiceConnection bond;

    /**
     * 服务被创建时对齐一次，不等 {@code onStartCommand}。
     *
     * <p>两条路能把它创建出来：{@code startForegroundService}（磁贴与功能页那条），以及
     * {@code bindService}（见 {@link #poke}）。后者创建的实例不带「五秒内必须 startForeground」
     * 那个期限，但这里仍然立刻把通知挂上：服务在跑的每一毫秒都该有那条「正在接收」，而
     * 「进来时就已经该收」这件事与「怎么进来的」无关。
     *
     * <p>{@link #up} 幂等，所以 {@code onStartCommand} 随后再来一次也只是重复同一组赋值。
     */
    @Override
    public void onCreate() {
        super.onCreate();
        synchronized (FG_LOCK) {
            instance = this;
            foregroundAttached = false;
        }
        App.syncLocale(this);
        clearLegacyNotification();
        // hans 豁免自检：APatch 上 /data/adb/service.d 的守护从未被执行，改成服务内每 30 秒查一次
        // BPF 表（见 HansGuard 的注释）。没有 root 时静默，不影响任何功能。
        HansGuard.start(this);
        if (listening(this)) {
            up();
        }
    }

    private void clearLegacyNotification() {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.cancel(LEGACY_NOTIFICATION);
                if (manager.getNotificationChannel(LEGACY_CHANNEL) != null) {
                    manager.deleteNotificationChannel(LEGACY_CHANNEL);
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * 进入「在收」：起接收端，开始看链路。不再挂常驻通知。
     */
    private void up() {
        running = true;
        CoexArbiter.syncAirdropStateToSystemUi(this, false);
        AirdropTile.refresh(this);
        Listener.of(this).start();
        // STA 共存的会话因子：监听开（放在 up() 里保证 poke()/bindService 拉起时也通知）。
        RadioSession.setListening(this, true);
        AwdlPower.evaluate(this);
        StackKeeper.watch(this);
        scheduleCloser(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!listening(this)) {
            running = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        up();
        return START_STICKY;
    }

    private static void scheduleCloser(Context context) {
        Context app = context.getApplicationContext();
        long left = remaining(app);
        CLOSER.removeCallbacksAndMessages(null);
        if (left == 0) {
            return;
        }
        CLOSER.postDelayed(() -> {
            if (!manual(app)) {
                return;
            }
            if (Listener.busy()) {
                Log.i(TAG, "10 分钟接收到期，当前仍有活跃传输，顺延至传输完成后关闭");
                CLOSER.postDelayed(() -> onTransferEnded(app), 3_000L);
                return;
            }
            if (!listening(app)) {
                Log.i(TAG, "10 分钟接收已到期，自动关闭接收");
                setManual(app, false);
                stop(app);
                AirdropTile.refresh(app);
                AwdlPower.evaluate(app);
            }
        }, Math.max(1000L, left));
    }

    @Override
    public void onDestroy() {
        synchronized (FG_LOCK) {
            if (instance == this) {
                instance = null;
                foregroundAttached = false;
            }
        }
        running = false;
        CoexArbiter.syncAirdropStateToSystemUi(this, false);
        RadioSession.setListening(this, false);
        AwdlPower.evaluate(this);
        CLOSER.removeCallbacksAndMessages(null);
        StackKeeper.unwatch();
        Listener.of(this).stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return SEAT;
    }
}
