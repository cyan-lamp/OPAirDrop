package com.oshare.airdrop.receive;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.ui.Explains;
import com.oshare.airdrop.FluidModule;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.R;
import com.oshare.airdrop.send.SendHost;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.VibrationAttributes;
import android.os.Vibrator;
import android.os.VibratorManager;

/**
 * 我们自己的那张云：一条系统绘制的实时通知（Android 16 起的 Live Updates）。
 *
 * <p># 为什么不抄互传的卡片
 *
 * <p>互传那张卡是它自己的窗口，画在它的进程里。要用它，就得先让互传活着、把它叫醒、再钩住
 * 它画卡的那一层——这条链上有三处会坏（进程在不在、binder 通不通、钩子对不对得上这一版
 * ROM），而且**没有一处会告诉我们它到底画出来了没有**。2026-11-16 13:14 就是这样：`attached`
 * 为真、事件也送到了互传进程，屏幕上什么都没有，超时后按时过期。
 *
 * <p>Android 16 把这件事收进了系统：一条「进度型」的常驻通知 + {@code setRequestPromotedOngoing}，
 * 系统就把它提升为实时通知，ColorOS 把它画在流体云那个位置。画的人是系统，所以我们不需要知道
 * 它是怎么画的，也不需要它在不在——通知发出去就是发出去了。
 *
 * <p># 它和普通通知的关系
 *
 * <p>同一个通知 id、同一个渠道。系统愿意提升，它出现在状态栏那颗胶囊里；不愿意（用户关了、
 * 这台机器不支持），它仍然是一条带着进度的常驻通知，人照样点得到。**所以这条路没有失败态**：
 * 最差也等于今天兜底的那条通知。
 *
 * <p># 什么时候会拿不到
 *
 * <p>{@link NotificationManager#canPostPromotedNotifications()} 为假。那是系统层面的开关
 * （用户可以在设置里关掉某个应用的实时通知），调用方据此决定要不要换一套观感，而不是猜。
 *
 * <p># 展开是怎么发生的
 *
 * <p>两件事在这里被分开，过去它们被当成了一件：
 *
 * <p><b>抬头</b>（状态栏上那一下 banner）由渠道重要性和 {@code setOnlyAlertOnce} 决定，
 * {@link #announce} 用 {@code setOnlyAlertOnce(false)} 投一次，系统就抬。这部分在应用侧就能做。
 *
 * <p><b>摊开</b>（胶囊长成那张带进度条和按钮的大卡）是系统的事，应用侧没有这个开关。
 * 2026-11-18 之后这里不再试图去按它：原先那条路是发广播让 Xposed 模块进 SystemUI 调
 * 插件 ViewModel 的 onExpand，看着能让卡片摊开，代价是**通知中心里那张卡不见了、点空白
 * 区域收不回去**——因为它只在「展开」这一帧被摆好了姿态，系统其余的状态迁移没有跟着走。
 * 一个能摊开但收不回去、还在通知中心缺席的卡，比一颗需要人点一下的胶囊更糟。
 *
 * <p>现在唯一会影响摊开的，是包内那个**可选的** LSPosed 模块（{@code FluidModule}）。它
 * 不调 onExpand，只把系统算出来的 {@code remindType} 从 0 抬到 11，剩下交给系统自己的状态
 * 机去摆——所以通知中心里那张卡还在、点空白也收得回去。启用它，卡片在桌面态就展开、本应用
 * 在前台也照弹；不启用，这一页的代码一个字都不用变，只是停在胶囊上，而且本应用在前台时
 * 系统会把那张卡整张丢掉。
 *
 * <p>所以这里只投一张**规矩的**实时通知：{@code ProgressStyle} +
 * {@code setRequestPromotedOngoing} + {@code setShortCriticalText}，全部是
 * {@code android.jar} 里的公开 API。系统愿意提升就在状态栏那颗胶囊里，愿意展开它自己会展开；
 * 用户点一下也能展开。**不再往 extras 里塞任何 OPPO 私有键**（见下面 markFluid 的历史）：
 * 那些键不仅会被 SystemUI 重新计算后覆盖，其中 {@code remindType=13}（强提醒·始终）和
 * 非空的 {@code fullScreenIntent} 还会把它钉在「始终提醒」的姿态上——这正是「点空白
 * 区域不收缩」的直接原因。
 */
public final class LiveCard {

    private static final String TAG = "OPAirDrop";

    /**
     * 一张卡一条渠道，重要性高。
     *
     * <p>名字带版本号（{@code _2}）不是洁癖：渠道一旦被建出来，重要性就**改不动**了——同一个
     * id 再调一次 {@code createNotificationChannel} 只会更新名字和描述，重要性取原来那个。
     * 这台机器上 {@code live} 那条是低重要性建出来的（用来验证「胶囊不展开是不是因为重要性
     * 太低」那一轮），沿用下去就永远抬不起头，所以换一条新的，并把旧的删掉。
     */
    public static final String CHANNEL = "live_card_2";

    /**
     * 邀请卡专用的一条渠道：**这条会响、会震**。
     *
     * <p>为什么不能把 {@link #CHANNEL} 改响：那张卡每秒要刷五次进度，同一条渠道要是会响，
     * 就成了一只每秒叫一声的门铃。而「有人要发东西给你」这个时刻恰好相反——它只发生一次，
     * 且值得把人从别处叫回来。两件事对声音的需求是相反的，所以分成两条渠道，而不是加开关。
     *
     * <p>渠道的声音和振动一旦建出来就改不动（和重要性一样），所以这条也带版本位；将来要换
     * 提示音就再加一条，别原地改。
     */
    public static final String ALERT_CHANNEL = "live_card_alert_1";

    /** 历史渠道：留着只会在应用的通知设置里堆一排不再有人发的东西。 */
    private static final String[] LEGACY_CHANNELS = {
            "live", "live_loud", "live_banner", "opairdrop_send"};

    /** 上面那几条只扫一次。这个类每秒要投五次通知，不该每次附送四次 binder 往返。 */
    private static boolean swept;
    /**
     * 上一次投出去那张卡的「按钮行长什么样」，见 {@link #post} 里那一段。
     *
     * <p>{@code null} 是「还没投过」——第一张卡无论如何都要撤一次（那时本来也没东西可撤，
     * 代价是一次空 binder）。
     */
    private static String lastShape;

    /** 两次响铃之间至少隔这么久，免得同一件事被重投时连叫两声。 */
    private static final long CHIME_GAP = 1500L;

    /**
     * 振动节奏，按 {@code R.raw.chime_airdrop} 那四下敲击的时刻排的。
     *
     * <p>实测音效起振在 12 / 130 / 245 / 369ms（间隔 118/115/124）。所以这里用前导 12ms
     * 空档对上第一下，之后每下震 45ms、按「下一个起振点 − 上一段结束」精确补空档，
     * 四个起点一毫秒不差地压在四次敲击上。
     *
     * <p>为什么每下只写 45ms 而不是音效那样的 ~100ms：ColorOS 收到**带振幅**的 waveform
     * 会把它拆成它自己的预烘焙脉冲（dumpsys 里是 {@code OplusPrebakedSegment}，
     * {@code mDuration=45}），无论你请求多长都只给 45ms，但「停」的段原样保留。第一版写的
     * 62ms 就吃了这个亏：四段各被砍 17ms，到第四下已经提前 51ms，听起来跟音效脱拍。
     * 按 45ms 写，两种设备都对——ColorOS 上原样执行，原生 Android 上（不压缩）节奏点也一致，
     * 只是震感短一点。
     *
     * <p>振幅递减跟着音效的 -4.2 / -4.8 / -6.4 / -11.8dB 走，最后一下压到 120：
     * 那一下本来就是个余响，震太实反而像四下等重的机械提示音。
     */
    private static final long[] CHIME_VIBRATE_TIMINGS = {12, 45, 73, 45, 70, 45, 79, 45};
    private static final int[] CHIME_VIBRATE_AMPLITUDES = {0, 255, 0, 235, 0, 200, 0, 120};

    /** 上一次响铃的时刻（{@code uptimeMillis}）。0 表示还没响过。 */
    private static long sLastChime;

    /** 正在播的那个播放器。留着它是为了下一条来时能把上一声掐掉，别两路声音叠着响。 */
    private static MediaPlayer sChimePlayer;

    /** 响铃线程：单线程、守护，见 {@link #chime}。 */
    private static final java.util.concurrent.ExecutorService CHIME =
            java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "opairdrop-chime");
                thread.setDaemon(true);
                return thread;
            });

    /*
     * 曾经在这里的三个探针开关已经删掉了：priorityProbe（PRIORITY_HIGH）、
     * categoryProbe（CATEGORY_CALL）、loudChannelProbe（换一条会响的渠道）。
     *
     * 它们试的是同一件事的三个变量：能不能让系统自己把这张卡当成「值得打断人」的提醒
     * ——OplusLiveAlertNotificationsRepository.addLiveAlert 的 remindType 一直是 0，而 0 的
     * 唯一入口是 makeUnLoggableAndUnFluidConditionDecision 判了「别打断」。前两个对应 AOSP
     * isImportanceHighEnough 的第二条分支；第三个是赌 ranking importance 本身——渠道声明的是
     * IMPORTANCE_HIGH，但 setSound(null) + enableVibration(false) 让系统把它压到 3。
     *
     * **三个都没能让 remindType 从 0 动起来。** 结论留在这里是为了别再试第四遍：这条路上没有
     * 应用侧能扳的开关，声音只能自己发（见 chime）。
     */

    /** 一张卡一个 id：同时只有一个传输在走，第二个会覆盖第一个，这正是我们要的。 */
    private static final int ID = 0x0B00;

    /** 取消提示卡也占一个独立 id，见 {@link #announceCancelled}。 */
    private static final int CANCEL_ID = 0x0B20;

    /**
     * 「已取消」与「失败」两张墓碑卡也按会话分 id（2026-11-30 用户要求）。
     *
     * <p>原来它们各自只有一个固定 id，于是「先取消一次、再取消一次」只会留下一张，失败卡
     * 同理。用户的原话：「接空投送失败卡、已取消卡，都要分开的」。三段互不重叠：
     *
     * <pre>
     *   0x0C00..0x0C3F  完成卡    key = 发送 session / 接收 invite-N
     *   0x0D00..0x0D3F  失败卡    同上
     *   0x0E00..0x0E3F  取消卡    同上
     * </pre>
     *
     * <p>撞桶的后果只是「又变回覆盖」，不会撤错别人的卡——撤卡用的都是同一个 key 算出的 id。
     */
    private static final int FAIL_BASE = 0x0D00;
    private static final int CANCEL_BASE = 0x0E00;

    /** 一个 base 段里按 key 落桶。{@code key} 为空时退回该段的第一个 id。 */
    private static int slotId(int base, String key) {
        if (key == null || key.isEmpty()) {
            return base;
        }
        return base + (Math.abs(key.hashCode()) % 0x40);
    }

    /**
     * 完成卡单独占一个 id，**不与进度卡共用**。
     *
     * <p>2026-11-29 用户的要求：「发送进度卡和发送完成卡请不要使用同一张卡，发送进度卡结束后
     * 自动销卡紧接着弹出发送完成卡。」收、发两侧都一样。
     *
     * <p># 为什么这件事值得一个独立 id
     *
     * <p>同一个 id 上改内容，系统会认为「这条通知更新了」——它按更新处理，于是**胶囊位置的
     * 轨道从当前值补间到新值**，而不是重新入场。之前为了让 100% 那一帧好看，反倒要靠这个
     * 特性（见 {@link ReceiveHost} 里那段「仍然挂着同一颗按钮」的注释）。
     *
     * <p>但进度卡与完成卡不是「同一件事的两个状态」，是**两件事**：前者说「正在走」，
     * 后者说「走完了，去打开」。混在一个 id 上，完成卡只能靠改文字来实现，于是系统会把它
     * 当成进度卡的最后一次更新——轨道还在、进度样式的形状还在，而结论是新的。
     *
     * <p>分开之后两件事各归各位：进度卡按 {@link #ID} 撤掉，完成卡以这个 id 全新登场。
     */
    private static final int DONE_ID = 0x0B10;

    /**
     * 完成卡的 id 从这里起，按会话散列到 {@code 0x0C00..0x0C3F}。
     *
     * <p>2026-11-30 用户问：「先后发送完两个文件，完成卡只能显示最新的那个，能不能分别显示
     * 两张？」原来的答案是「不能」：{@link #finishWithActions} 把 {@code sCardId} 写死成
     * {@link #DONE_ID}，第二张完成卡投在同一个 id 上，系统按「更新」处理，第一张就没了。
     * 收、发两侧是同一个毛病。
     *
     * <p>0x0Cxx 与邀请卡（{@code 0x0B01..0x0B60}）、取消卡（0x0B20）、失败卡（0x0B70）都不
     * 重叠。散列到 64 个桶，同屏两张撞桶的概率可以忽略；真撞了也只是「又变回覆盖」，不会
     * 撤错卡。
     */
    private static final int DONE_BASE = 0x0C00;

    private static final String PREFS = "live_card";
    private static final String KEY_AUTO_CLOSE = "auto_close_done";
    private static final long AUTO_CLOSE_MS = 5_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.Map<Integer, Runnable> PENDING_AUTO_CLOSE =
            new java.util.HashMap<>();

    /** 是否开启「流体云自动关闭」：开启后发送/接收完成卡 5 秒自动销卡（默认关闭）。 */
    public static boolean autoCloseEnabled(Context context) {
        if (context == null) {
            return false;
        }
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_CLOSE, false);
    }

    public static void setAutoCloseEnabled(Context context, boolean on) {
        if (context == null) {
            return;
        }
        context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_CLOSE, on)
                .apply();
    }

    private static void cancelAutoClose(int id) {
        synchronized (PENDING_AUTO_CLOSE) {
            Runnable existing = PENDING_AUTO_CLOSE.remove(id);
            if (existing != null) {
                MAIN.removeCallbacks(existing);
            }
        }
    }

    private static void scheduleAutoClose(Context context, int id) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return;
        }
        final Context app = context.getApplicationContext();
        final Runnable[] holder = new Runnable[1];
        holder[0] = () -> {
            synchronized (PENDING_AUTO_CLOSE) {
                if (PENDING_AUTO_CLOSE.get(id) != holder[0]) {
                    return;
                }
                PENDING_AUTO_CLOSE.remove(id);
            }
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.cancel(id);
            }
        };
        synchronized (PENDING_AUTO_CLOSE) {
            Runnable existing = PENDING_AUTO_CLOSE.put(id, holder[0]);
            if (existing != null) {
                MAIN.removeCallbacks(existing);
            }
        }
        MAIN.postDelayed(holder[0], AUTO_CLOSE_MS);
        Log.i(TAG, "live card: 完成卡 5 秒后自动销卡 (id=" + id + ")");
    }

    /** 一趟传输一张完成卡：同一次会话反复投都落在同一张上（收尾会重复调）。 */
    private static int doneId(String key) {
        if (key == null || key.isEmpty()) {
            return DONE_ID;
        }
        return DONE_BASE + (Math.abs(key.hashCode()) % 0x40);
    }

    /** 接下来投的卡落在哪个 id（由 ReceiveHost 按自己那条邀请设置）。 */
    private static volatile int sCardId = ID;

    /**
     * 把「下一张卡投到进度卡上」这件事重新声明一遍。
     *
     * <p>必须有这一句，而且必须由发送侧在每一帧进度前调用。原因：{@code sCardId} 是「下一
     * 张卡用哪个 id」的全局游标，完成卡投出去时它被改成 {@code doneId(key)} 并**留在那里**。
     * 下一趟发送如果不把它改回来，进度帧就会画到上一趟的完成卡上——先把那张卡换成「正在
     * 发送 0%」，收尾再按同一个 id 撤掉。真机表现正是「发送完成卡只留最新那个」（2026-11-30；
     * 接收侧因为每帧都调 {@code useCard(inviteId())} 才没这个毛病）。
     */
    public static void useProgressCard() {
        sCardId = ID;
    }

    /** 当前这张进度卡的 id。排程收尾时要捕获它，别等回调里再读全局变量。 */
    public static int cardId() {
        return sCardId;
    }

    public static void useCard(int id) {
        sCardId = id;
    }

    /**
     * 当前有一条邀请正占着流体云那张卡（0 = 没有）。
     *
     * <p>系统只有一张流体云，两条邀请同时上卡会互相盖掉按钮。但**不能让第二条排队等**
     * （第一张可能挂很久等人回答，24 秒到 24 小时都可能）——所以第二条直接退到普通通知问人，
     * 由 {@code ReceiveHost} 读 {@link #freeForInvite()} 决定。这就是「第二次发送也要弹窗」。
     */
    private static volatile int sInviteId;

    /** 流体云那张卡此刻空着吗。 */
    public static boolean freeForInvite() {
        return sInviteId == 0;
    }

    /** 卡上【完成】按下去的那条广播；一个 id 一处，免得两次传输抢同一个 PendingIntent。 */
    private static final int DONE_REQUEST = 0x0B04;

    /** 【打开文件】广播里带的那颗原始动作（见 wrapOpen）。 */
    public static final String OPEN_PI = "open_pi";

    /**
     * 曾经在这里的那四个常量已经删掉了：{@code ACTION_EXPAND}（请模块摊开卡片）、
     * {@code KEY_OPTIONS}（{@code oplusLiveAlertOptions}）、{@code REMIND_STRONG_ALWAYS}（13）、
     * {@code HOST_STATUS_BAR}（8）。
     *
     * <p>它们合起来做的事是「让这张通知看起来像系统自己的强提醒卡」。代价在 2026-11-18 显形：
     * 通知中心里找不到这张卡、点空白区域收不回去。这两个症状不是三个独立的 bug，是同一次
     * 越权的三个面——通知被摆成了系统卡的姿态，却没有系统卡的完整状态机。
     *
     * <p>只留公开 API：{@code ProgressStyle}、{@code setRequestPromotedOngoing}、
     * {@code setShortCriticalText}。系统要提升就提升，不提升它至少是一条正常的进度通知。
     */
    private LiveCard() {}

    /** 这张机器此刻允许我们发实时通知没有。 */
    public static boolean allowed(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return false;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return false;
        }
        return manager.canPostPromotedNotifications();
    }

    /**
     * 提前建好两条高重要性通知渠道（传输进度 / 收到文件）。
     *
     * <p>平时两条渠道是第一次发卡时懒建的；但首次启动检查「横幅通知」状态或引导用户去系统通知页时，
     * 渠道必须已经存在，否则系统设置页里看不到渠道项，我们也读不到渠道上的 {@code mShowBanner} 状态。
     */
    public static void prepareChannels(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        channel(manager);
        alertChannel(manager);
    }

    /**
     * 画一张在走的卡，**不打扰人**。
     *
     * @param percent 0–100；负数表示「不知道进度」，这时卡片画成不确定态而不是停在 0%
     */
    public static void update(Context context, String title, String shortText, int percent) {
        post(context, title, shortText, percent, false, false, null, null, null);
    }

    /**
     * 收发进度卡：三行，可以挂一颗「停」。
     *
     * <p># 三行怎么摆
     *
     * <p>{@code headline} 进 {@code setContentText}，{@code detail} 用换行接在它后面。
     * 不能改用 {@code BigTextStyle}：进度卡必须 {@code setStyle(ProgressStyle)}，
     * 而一张通知只有一个 style。
     *
     * <p># 【取消接收】/【取消发送】的两次反复（2026-11-29）
     *
     * <p>上午按用户要求移除过，理由是「发送面板的头像格子已经能取消」。下午用户在 iPhone 上
     * 看到对面的进度卡**确实挂着取消**，要求加回来。加回来是对的，理由不是「iPhone 有」，
     * 而是**面板和卡片不在同一块屏幕上**：人可能已经把面板收起来、正在别的应用里，那时卡片
     * 是唯一能按到的地方。两个入口并存不是冗余，是一个在手里、一个在通知栏。
     *
     * <p>面板上那个入口（点同一台设备第二次）继续保留：它承担的是「发错了，立刻停」，
     * 而卡片这颗承担的是「不打开应用也能停」。
     *
     * @param stopLabel 「取消接收」或「取消发送」——两个方向说的不是一件事，见
     *                  {@link SendHost#label} 与 {@link ReceiveHost} 各自的调用点
     * @param stop      {@code null} 时不挂这颗按钮
     */
    /** 进度轨道千分比满值（0–1000，0.1% 精度，大文件下进度条逐像素实时推进）。 */
    public static final int PROGRESS_MAX = 1000;

    public static void progress(Context context, String title, String headline, String detail,
                         int percent, String stopLabel, PendingIntent stop) {
        progress(context, title, headline, detail, percent,
                percent < 0 ? -1 : Math.min(PROGRESS_MAX, percent * 10), stopLabel, stop);
    }

    public static void progress(Context context, String title, String headline, String detail,
                         int percent, int permille, String stopLabel, PendingIntent stop) {
        postInner(context, title, headline, detail, percent, permille, false, false, null, null, null,
                stopLabel, stop);
    }

    /** 不带「停」的那一版：收尾那一帧用，那时已经没有可停的东西了。 */
    public static void progress(Context context, String title, String headline, String detail,
                         int percent) {
        progress(context, title, headline, detail, percent, null, null);
    }

    /**
     * 接收侧的进度卡：自动带上「取消接收」。
     *
     * <p>两个方向的按钮名字不同，所以不共用一个方法——在中间看这张卡的人靠这一个词判断
     * 「我现在停的是收还是发」，收发同时进行时这是唯一能分辨的地方。
     */
    public static void progressReceiving(Context context, String title, String headline, String detail,
                                  int percent, PendingIntent cancel) {
        progress(context, title, headline, detail, percent,
                L10n.tr("取消接收", "取消接收", "Cancel receiving", "受信をキャンセル", "수신 취소"), cancel);
    }

    public static void progressReceiving(Context context, String title, String headline, String detail,
                                  int percent, int permille, PendingIntent cancel) {
        progress(context, title, headline, detail, percent, permille,
                L10n.tr("取消接收", "取消接收", "Cancel receiving", "受信をキャンセル", "수신 취소"), cancel);
    }

    /** 发送侧的进度卡：自动带上「取消发送」。 */
    public static void progressSending(Context context, String title, String headline, String detail,
                                int percent, PendingIntent cancel) {
        progress(context, title, headline, detail, percent,
                L10n.tr("取消发送", "取消傳送", "Cancel sending", "送信をキャンセル", "전송 취소"), cancel);
    }

    public static void progressSending(Context context, String title, String headline, String detail,
                                int percent, int permille, PendingIntent cancel) {
        progress(context, title, headline, detail, percent, permille,
                L10n.tr("取消发送", "取消傳送", "Cancel sending", "送信をキャンセル", "전송 취소"), cancel);
    }



    /**
     * 同一张卡，但**把它抬起来一次**（系统的抬头，也就是展开后那张大卡）。
     *
     * <p>用在四个时机上：接到邀请、开始发送、发送结束、接收完成。这四处都是「此刻有事发生，
     * 看一眼」，中间的进度不该跟着一起响——所以它是独立的一个入口，而不是 {@link #update}
     * 的一个布尔参数：调用点写的是意图，不是标志位。
     */
    public static void announce(Context context, String title, String shortText, int percent) {
        post(context, title, shortText, percent, true, false, null, null, null);
    }

    /** 收尾：进度拉满，短句换成结果。 */
    public static void finish(Context context, String title, String shortText) {
        post(context, title, shortText, 100, true, true, null, null, null);
        if (autoCloseEnabled(context)) {
            scheduleAutoClose(context, sCardId);
        }
    }

    /**
     * 收完的那张卡：进度拉满，挂【打开文件】【完成】，**不自己消失**。
     *
     * <p>为什么不让它自动关：传输结束不是这件事的结束，人还要去打开那份文件。一张自己消失的
     * 完成提示，等于把「东西在哪」这个问题留给了人去翻相册。留到他按「完成」为止，才是把最后
     * 一步交还在他手上。
     *
     * @param open 打开那份文件的 intent；没有可打开的时传 {@code null}，那就只挂「完成」
     */
    /**
     * 把【打开文件】按钮包一层广播：**先撤这张卡，再触发原来的动作**（2026-11-27 用户要求）。
     * 原来那颗是 Activity PendingIntent，只能做一件事；包成广播后 CardDismiss 先撤卡
     * 再 pi.send()，点「打开文件」就会顺手把卡片关掉。
     */
    private static PendingIntent wrapOpen(Context context, PendingIntent open) {
        Intent intent = new Intent(context, CardDismiss.class)
                .putExtra("card_id", sCardId)
                .putExtra(OPEN_PI, open);
        return PendingIntent.getBroadcast(context, 0x0B30 + (sCardId & 0x3F), intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public static void finishWithActions(Context context, String title, String shortText,
                                  PendingIntent open) {
        finishWithActions(context, sCardId, null, title, shortText, null, open,
                L10n.tr("打开文件", "開啟檔案", "Open file", "ファイルを開く", "파일 열기"));
    }

    /**
     * 三行版完成卡：标题 / 一句话 / 细节，外加一颗【打开…】。
     *
     * <p>2026-11-29：完成卡也改成三行，与邀请卡、进度卡同一个结构——第一行说这是什么，
     * 第二行说和谁，第三行说几件多大。原来它只有「发送完成」+ 一句汇总，读到第一行才知道
     * 是同谁的那一趟。
     *
     * <p>终态卡**不画轨道**（`terminal`），所以 `detail` 可以走 `BigTextStyle`——这条路上
     * 没有 `ProgressStyle` 与它争那唯一的位置。
     *
     * @param openLabel 【打开相册】还是【打开文件】，由接收到的内容决定；发送侧传 {@code null}
     */
    public static void finishWithActions(Context context, int cancelId, String key, String title,
                                  String headline,
                                  String detail,
                                  PendingIntent open, String openLabel) {
        // 2026-11-29：**先撤进度卡，再以新的 id 投完成卡。**
        //
        // 用户的要求是「进度卡结束后自动销卡，紧接着弹出完成卡」——两张不同的卡，而不是
        // 一张卡换两行字。同一个 id 上改内容，系统按「更新」处理，轨道、进度样式的形状都会
        // 留下来；换 id 才是真的换了一张卡。
        //
        // 顺序不能反：先撤后投，屏上始终有一张；反过来会有一瞬两张并排，而流体云只有一张
        // 位置，那一瞬的表现是系统自己挑一张显示，挑哪个不确定。
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(cancelId, true);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            // 撤的是**这一趟**的进度卡（调用方排程时捕获的 id），不是此刻的全局 sCardId：
            // 收尾有 1.5~3 秒停顿，这期间人完全可能已经开始下一趟，那时 sCardId 指向新的
            // 进度卡，按它撤等于把新一轮的进度抹掉。
            manager.cancel(cancelId);
        }
        // 每趟传输一张完成卡：key 是这一次的会话标识（发送侧用 session，接收侧用邀请 id）。
        sCardId = doneId(key);
        // 2026-11-28：不再用 `wrapOpen` 套一层 CardDismiss 广播。【打开文件】那颗必须直接落到
        // 界面（`OpenDownload` 本身就会撤卡），否则就是「广播再去 startActivity」——
        // 平台按 BAL_BLOCK 拦掉，一点提示都没有：真机上点【打开文件】等于点了【完成】。
        // 这条在 `OpenLink` 的类注释里早就写明白了，只是这里没跟上。
        postInner(context, title, headline, detail, 100, true, true, open,
                openLabel == null ? L10n.tr("打开文件", "開啟檔案", "Open file", "ファイルを開く", "파일 열기") : openLabel,
                null, null, null);
        if (autoCloseEnabled(context)) {
            scheduleAutoClose(context, sCardId);
        }
    }

    /**
     * 收到的是链接时的那张卡：和 {@link #finishWithActions} 只差一个词。
     *
     * <p>为什么值得为这一个词多一个入口：【打开文件】按在那个位置上，人期待的是相册或文件
     * 管理起来。一次纯链接分享没有文件，那串地址就是收到的全部东西——按钮写错一个词，
     * 人按下去之前会以为点开的是自己刚收下的那份文件。
     *
     * @param open 打开那条链接的 intent
     */
    public static void finishWithLink(Context context, String title, String shortText, PendingIntent open) {
        // 同上：直接落界面（`OpenLink` 自己撤卡），不套广播。
        post(context, title, shortText, 100, true, true, open,
                L10n.tr("打开链接", "開啟連結", "Open link", "リンクを開く", "링크 열기"), null);
        if (autoCloseEnabled(context)) {
            scheduleAutoClose(context, sCardId);
        }
    }

    /**
     * 把一张**已经投过的**终态卡按原样再摆一遍，不抬头。
     *
     * <p>只有一个调用者：{@link SendHost} 发现那颗【取消发送】按在了一趟已经结束的发送上。
     * 那时屏上那张卡是旧的（按钮还是进行中那一行），重投一次才能把它换成终态的样子。
     *
     * <p>为什么不是再走一遍 {@link #finishWithActions}：那个入口会抬头。人为了一件早就结束的
     * 事点了一下，得到的回应不该是通知栏里又弹一次「发送完成」——那会读成「刚才那次又成功了
     * 一遍」。
     *
     * @param retry 失败卡上那颗【重试】；成功卡传 {@code null}
     */
    public static void restate(Context context, String title, String shortText, int percent,
                        PendingIntent retry) {
        post(context, title, shortText, percent, false, true, null, null, retry);
    }

    /**
     * 「隔空投送失败」——一句原因，没有按钮，5 秒后自己走（2026-11-29 用户要求）。
     *
     * <p># 它替换掉了原来那张带【完成】的失败卡
     *
     * <p>用户的原话是：非「对方断开传输层」的中断，第一行「隔空投送失败」，第二行把原因说得
     * 言简意赅，去掉完成按钮，5 秒自动销卡。三条要求对应三个决定：
     *
     * <ul>
     *   <li><b>标题固定</b>——失败这件事本身不需要每次换一个说法，人扫一眼就知道结论；变化的
     *       只有原因那一句。</li>
     *   <li><b>没有按钮</b>——重来的入口在发送面板上（文件还选着、设备还在列表里），卡片上那
     *       一颗【完成】只是替人做一次「我知道了」，而这件事没有下一步可做。</li>
     *   <li><b>5 秒自己走</b>——与取消卡同一个节奏。一张自己不会走的失败卡会一直占着胶囊，
     *       而它已经说完了要说的话。</li>
     * </ul>
     *
     * <p># 它和取消卡的区别只在文字
     *
     * <p>两张卡的机制完全一样（同一个 {@code channel}、同样的提升三件套、同样的 5 秒
     * {@code postDelayed} 撤卡、同样先撤掉那条还带着轨道的进度卡），差别只有标题那一行：
     * 一个是「已取消」（对面停了），一个是「失败」（别的什么地方错了）。这也正是人需要区分的
     * 两件事——前者不用管，后者可能还要再试一次。
     *
     * @param reason 第二行。调用方给一句能读的短句（{@link Explains#because} 或面板上那句
     *               结论），不要给异常类名或英文原文
     */
    public static void failedBrief(Context context, String key, String reason) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        channel(manager);
        // 与取消卡同一条理由：进度卡带着轨道，同 id 改内容会把那条 60% 的轨道留在屏上，
        // 而「失败」这两个字和一条走了大半的轨道摆在一起，读起来像「还在传」。
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(sCardId, true);
        manager.cancel(sCardId);
        String failedTitle = L10n.tr("隔空投送失败", "AirDrop 失敗", "AirDrop failed", "AirDrop 失敗", "AirDrop 실패");
        Notification card = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(failedTitle)
                .setContentText(reason == null || reason.isEmpty()
                        ? L10n.tr("传输未能完成", "傳輸未能完成", "Transfer could not be completed", "転送を完了できませんでした", "전송을 완료하지 못했습니다")
                        : reason)
                // 提升成流体云的三件套，与取消卡/进度卡一致。少了
                // `setShortCriticalText` 与 `setRequestPromotedOngoing(true)`，它会落成
                // 一条普通通知——那正是用户三次强调不要出现的东西。
                .setShortCriticalText(failedTitle)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setRequestPromotedOngoing(true)
                .build();
        immersive(card);
        // 每趟传输一张失败卡：key 是这一次的会话（发送 session / 接收 invite-N）。
        final int id = slotId(FAIL_BASE, key);
        manager.notify(id, card);
        Log.i(TAG, "live card: 隔空投送失败 · " + reason + "（5 秒后撤, id=" + id + "）");
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            NotificationManager now = context.getSystemService(NotificationManager.class);
            if (now != null) {
                now.cancel(id);
            }
        }, 5_000);
    }

    /**
     * 一张「要不要收」的卡：同一个胶囊位置，展开后带两个按钮。
     *
     * @param accept 按「接受」时发的广播；调用方负责把它接到自己的决定上
     * @param refuse 同上，按「拒绝」
     */
    public static void invite(Context context, String title, String headline, String detail,
                       PendingIntent accept, PendingIntent refuse) {
        sInviteId = ID;
        invite(context, ID, title, headline, detail, accept, refuse);
    }

    /**
     * 同一张邀请卡的静默更新帧：倒计时每秒喊一次，只换第二行。
     *
     * <p>文案由调用方给全（「58 秒后无人应答将自动拒绝。」），这里不拼字——数字长在句子里
     * 才读得出这是规则，挂在句尾只是旁注。
     *
     * <p>{@code setOnlyAlertOnce(true)} 是这个方法存在的理由：邀请卡走的是会响的那条渠道，
     * 更新帧要是也响，就成了每秒一声的门铃；它同时压掉抬头，卡已经在那儿了。
     */
    /**
     * 每条邀请一个通知 id，两条都走流体云渠道（同一 live_card + promoted）：系统自己会把
     * 最新那条画在胶囊/展开位，旧的留在通知中心、仍是流体云样式——用户 2026-11-27 要的就是这个。
     */
    public static void invite(Context context, int id, String title, String headline, String detail,
                       PendingIntent accept, PendingIntent refuse) {
        sInviteId = id;
        postInvite(context, id, title, headline, detail, accept, refuse, false);
    }

    /** 按 id 撤一条邀请（接受/拒绝/超时都撤）。 */
    /** 按指定 id 撤卡（【完成】广播用）。 */
    public static void dropById(Context context, int id) {
        cancelAutoClose(id);
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(id, true);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(id);
        }
    }

    public static void dropInvite(Context context, int id) {
        cancelAutoClose(id);
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(id, true);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(id);
        }
    }

    public static void inviteQuiet(Context context, String title, String text,
                            PendingIntent accept, PendingIntent refuse) {
        // 倒计时已彻底移除（2026-11-27 用户要求）：邀请卡投出后不再有任何更新帧。
        // 每次 notify 都会让系统按「一张新卡片」重走入场/收起流程——那正是「弹出约 3 秒后
        // 又缩回去」的来源。方法留着兼容旧调用点，实际不做事。
    }

    /**
     * 邀请卡唯一的构建点。{@code tick} 为假是第一次投递（要响、要抬头），
     * 为真就是倒计时的更新帧（不响、不抬头）。
     */
    private static void postInvite(Context context, int id, String title, String headline,
                                   String detail, PendingIntent accept, PendingIntent refuse,
                                   boolean tick) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        channel(manager);
        alertChannel(manager);
        // 2026-11-29 三行结构：标题 / 「谁 → 什么」 / 「几件多大」。
        //
        // `shortCriticalText` 只有一个位置，所以给它 headline（第二行）——那是最需要一眼看见
        // 的一句「谁要共享什么」。`BigTextStyle` 则在展开时把两行都给出来；折叠态由系统从
        // bigText 里截第一行，与 shortCriticalText 一致，不会出现两个说法。
        //
        // 长文本不换行、让它自己滚动，是用户 2026-11-29 明确要求的：文件全名可以很长，
        // 折成两行会把三行结构挤乱。`setCustomBigContentView` 做不到滚动（流体云不接受自定义
        // 布局），所以这里只能给全文本、由系统决定怎么处理——这也是为什么第三行把名字放在
        // 最后：被截断时丢的是名字的尾巴，而不是「1 个文件 · 2.1 MiB」这个结论。
        String text = headline;
        Notification.Builder builder = new Notification.Builder(context, ALERT_CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setShortCriticalText(text)
                .setStyle(new Notification.BigTextStyle().bigText(headline + "\n" + detail))
                // 邀请阶段**不画进度条**：这时没有任何字节在走，一条轨道只会让人以为传输已经开始。
                // 轨道从「点了接收」那一刻起才该出现（{@link #update} 会给这张卡换上 ProgressStyle）。
                .setOngoing(true)
                // 邀请必须抬头：它问的是一个需要人在几秒内回答的问题。倒计时的更新帧反过来，
                // 一秒抬一次头等于把这张卡变成干扰。
                .setOnlyAlertOnce(tick)
                .setShowWhen(false)
                .setRequestPromotedOngoing(true)
                // 先「拒绝」后「接收」：加进来的顺序就是左右顺序，而主导动作该在右边——
                // 这是拿手机的那只手够得最舒服的一侧，也是「接受」与「取消」惯常的排布。
                .addAction(new Notification.Action.Builder(null, L10n.tr("拒绝", "拒絕", "Decline", "辞退", "거절"), refuse).build())
                .addAction(new Notification.Action.Builder(null, L10n.tr("接受", "接受", "Accept", "受け入れる", "수락"), accept).build());
        Notification card = builder.build();
        immersive(card);
        manager.notify(id, card);
        // 邀请卡不走 {@link #post}（它不发进度条、走的是另一条会响的渠道），所以形状得在这里
        // 自己记一笔：否则下一张进度卡的形状与上一次传输留下的那个恰好相同时，系统会把
        // 「拒绝/接收」这两个答案留在屏上。
        lastShape = "invite";
        if (tick) {
            return;
        }
        // 响了才算「通知到了」。系统那条路对提升过的通知不出声（见 alertChannel 的注释），
        // 所以这一声得我们自己发。放在 notify 之后：卡先在原位站好，声音再跟上，
        // 人抬头时看到的就是「已经在那儿的那张卡」，而不是「先响一声、卡再慢慢浮出来」。
        chime(context);
        Log.i(TAG, "live invite: " + title + " · " + headline + " · " + detail);
    }

    /**
     * 请流体云把这张卡摊开成沉浸态——「展开」，不用钩子、不用私有 JSON。
     *
     * <p># 键从哪来的
     *
     * <p>SystemUI 的 {@code OplusLiveAlertNotificationsRepository#entryToLiveAlert} 在把一条通知
     * 转成流体云卡时，会自己拼一份 {@code OplusLiveAlertNotificationOptions}，其中四个键
     * <b>直接读通知 extras 的顶层</b>，不是读我们塞的那串私有 JSON：
     *
     * <pre>
     * linkedHashMap.put("liveAlertService", bundle.getString("liveAlertService", ""));
     * linkedHashMap.put("immersiveCardType", Integer.valueOf(bundle.getInt("immersiveCardType", -1)));
     * linkedHashMap.put("requestLockScreenImmersive", Integer.valueOf(bundle.getInt("requestLockScreenImmersive", -1)));
     * linkedHashMap.put("ignoreEntry", Integer.valueOf(bundle.getInt("ignoreEntry", 0)));
     * </pre>
     *
     * <p>所以这是一个**应用侧可写的入口**：写普通 extra 就行，系统自己会把它搬进插件。
     *
     * <p># 为什么是 2
     *
     * <p>插件里两处都在读同一个键，两处都认 2：
     *
     * <ul>
     *   <li>{@code livealert/notification/origin/b#b()} 拼「这张卡支持哪些尺寸」：
     *       来源是通知（{@code ENTRY_NOTIFICATION}）时给 {@code VIEW_SIZE_SM} + {@code VIEW_SIZE_LG}，
     *       再判 {@code immersiveCardType == 2} 就追加 {@code VIEW_SIZE_IMMERSIVE}。
     *       不支持这个尺寸的卡，想展开也没有那一面可画。</li>
     *   <li>{@code seedling/notification/j} 选「这一屏画哪个尺寸」：
     *       {@code if (n.y() == 2) { format = n.E(VIEW_SIZE_IMMERSIVE); ... }}，
     *       而 {@code n.y()} 就是取 map 里的 {@code immersiveCardType}，取不到给 0。</li>
     * </ul>
     *
     * <p>两个条件合起来才是「摊开」。只写第二处会拿到一个不存在的面，只写第一处则永远不选它。
     *
     * <p># 为什么不是 {@code open.oppomobile.com} 上的公开文档
     *
     * <p>公开 API（{@code android.jar} API 37）里没有展开——{@code ProgressStyle}、
     * {@code setRequestPromotedOngoing}、{@code setShortCriticalText} 之外一个都没有。
     * 这个键也没写进文档，但它是**系统自己读的契约**，不是我们要去改的别人的状态：
     * 传进去的是一个值，怎么画由系统决定，画不画得出来也不影响通知本身的合法性。
     * 这和之前那套「改 SystemUI 里插件的 ViewModel」是两件事。
     */
    private static void immersive(Notification card) {
        if (card.extras == null) {
            card.extras = new Bundle();
        }
        card.extras.putInt("immersiveCardType", 2);
        // 2026-11-28：抄时钟 APP 的做法。它的倒计时卡片用 OPPO 的 SeedlingCardOptions 的
        // `requestShowPanel=true` 让面板保持显示（反编译 JsonToSeedlingCardOptionsConvertor
        // 得到属性名：requestShowPanel / remind_type / importance / showHostMap / …）。
        // 这些属性最终写进通知 extras 的 `oplusLiveAlertOptions`（JSON），所以不集成 OPPO SDK
        // 也能直接写一份——若系统读它，卡片就不缩回；不读也只是多一个无害的 extras。
        try {
            org.json.JSONObject options = new org.json.JSONObject();
            options.put("requestShowPanel", true);
            options.put("remind_type", 13);
            options.put("importance", 4);
            card.extras.putString("oplusLiveAlertOptions", options.toString());
        } catch (Throwable ignored) {
            // 只是尽力而为：写不进去不影响卡片本身。
        }
    }

    /** 撤掉。传 {@code null} 之外什么都不需要。 */
    /** 邀请有了结论（接受/拒绝/超时）或卡被撤：把「占着」这件事放开。 */
    public static void releaseInvite() {
        sInviteId = 0;
    }

    public static void drop(Context context) {
        sInviteId = 0;
        int id = sCardId;
        cancelAutoClose(id);
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(id, true);
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(id);
        }
    }

    /**
     * 「隔空投送已取消」——一张只活 5 秒的墓碑卡。
     *
     * <p># 它和「什么都不留」的分工
     *
     * <p>2026-11-19 那个版本对「人自己按了取消」什么都不留，理由写在 {@link SendHost#finished}
     * 里：那件事实现在就在他手底下发生完了，再留一张要人按一次才收得掉的卡是多此一举。
     *
     * <p>但 2026-11-29 用户要的这一张说的是**另一件事**：不是「我按了取消」，而是
     * 「**对面**取消了」。那时人什么也没做，屏幕上那张进度卡突然没了——如果什么都不留，
     * 他无法区分「对方取消了」「网络断了」「我按错了」。一句话加上 5 秒自动消失，正好。
     *
     * <p># 为什么是自动消失而不是留一颗【完成】
     *
     * <p>这件事里没有下一步动作：东西没到，也不需要他确认什么。留一颗按钮，只是把「让屏幕
     * 干净下来」这件事交给用户重复劳动一次。5 秒够读完那七个字，然后它自己走。
     *
     * <p># 为什么用 {@code postDelayed} 而不是给通知设 timeout
     *
     * <p>{@code Notification.Builder#setTimeoutAfter} 在流体云这套提升过的通知上没有生效
     * 保证（本机实测过 {@code setShortCriticalText} 那一路的怪癖）。{@code postDelayed} 撤卡
     * 是我们自己的 {@code cancel()}，走的是和其他撤卡完全一样的路。
     *
     * @param keep 5 秒；调用方不必传，这个数是这张卡的定义而不是参数
     */
    public static void announceCancelled(Context context, String key) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        channel(manager);
        // 2026-11-29：**先撤进度卡，再用独立 id 投这张。**
        //
        // 用户的要求是「把进度卡改成取消提示卡」，而这里做成「撤掉旧的、投一张新形状的」：
        // 进度卡带着 `ProgressStyle` 和轨道，同 id 改内容的话那条轨道会留在屏上——一张写着
        // 「已取消」却还画着 60% 轨道的卡，是两句话互相打脸。
        //
        // **不把 `sCardId` 改成 CANCEL_ID**：那个变量是「接下来投的卡用哪个 id」，
        // 它指向进度卡。改成 CANCEL_ID 之后，下一次传输的第一帧会落在这个 id 上，
        // 与还没撤掉的这张取消卡互相覆盖。撤卡要撤的是**当前的那张**，用局部变量存住即可。
        int current = sCardId;
        sCardId = current;
        com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(current, true);
        NotificationManager manager0 = context.getSystemService(NotificationManager.class);
        if (manager0 != null) {
            manager0.cancel(current);
        }
        String cancelledTitle = L10n.tr("隔空投送已取消", "AirDrop 已取消", "AirDrop cancelled", "AirDrop キャンセル", "AirDrop 취소됨");
        Notification card = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(cancelledTitle)
                // 第二、三行与两颗按钮**都不挂**：这张卡只报一件事，多一个字都在抢那七个字
                // 的位置。用户 2026-11-29 的三条要求（删除第二三行、去掉按钮）正是这个意思。
                //
                // 2026-11-29 修：**这张卡必须是流体云卡，不是普通通知。**
                //
                // 用户三次强调「取消提示以流体云卡片弹出，普通通知只作兜底」。原来这里写的是
                // `setRequestPromotedOngoing(false)`、且没有 `setShortCriticalText`——那正好是
                // 系统判定「这不是实时通知」的两个条件，于是它落进通知栏成了一条普通通知。
                // 提升成流体云要的三件东西与其它卡完全一样：
                //
                //   · `setShortCriticalText(...)`——胶囊那一行字，系统靠它把卡提到状态栏；
                //   · `setRequestPromotedOngoing(true)`——声明「这是一条实时通知」；
                //   · `immersive(card)`——告诉流体云把它摊开（与邀请卡/进度卡同一份 extras）。
                //
                // 只有在本机压根不允许提升时（{@link #allowed} 为假，例如没拿到
                // `canPostPromotedNotifications` 的机器）才退回普通通知——那时它至少还在
                // 通知栏里，比什么都不留强。
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setRequestPromotedOngoing(true)
                .setShortCriticalText(cancelledTitle)
                .build();
        // 不允许提升的机器上，`setRequestPromotedOngoing(true)` 什么都不做、`shortCriticalText`
        // 也不会被读——那条路自然退化成一条普通通知，不需要另写一份 builder。
        immersive(card);
        // 每趟传输一张取消卡：key 是这次的会话（发送 session / 接收 invite-N）。
        final int id = slotId(CANCEL_BASE, key);
        manager.notify(id, card);
        Log.i(TAG, "live card: 已取消（5 秒后撤, id=" + id + "）");
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            // 只撤**这一张**（CANCEL_ID），不读成员变量 sCardId。
            //
            // 5 秒里人可能已经开始了新的一次发送，那时 sCardId 指向的是新那张有用的卡。
            // 按固定 id 撤，撤掉的必然是这张墓碑卡；按 sCardId 撤，撤掉的可能是别人。
            NotificationManager now = context.getSystemService(NotificationManager.class);
            if (now != null) {
                now.cancel(id);
            }
        }, 5_000);
    }

    /**
     * 这里原来有一个 {@code expand(Context)}，往 {@code com.android.systemui} 发一条广播，
     * 让 Xposed 模块进 SystemUI 调流体云插件的 onExpand。
     *
     * <p>**这条广播已经撤了**：卡片确实会摊开一下，但**通知中心里那张卡同时消失了，点空白
     * 区域也收不回去**，每次都需要用户去通知中心手动划掉。一个摊开了却收不回去的卡，不如
     * 一颗点一下就开的胶囊。绕开系统自己的状态机是它的全部病根。
     *
     * <p>但 {@code FluidModule} 与 LSPosed 声明**没有**跟着走：2026-11-19 换了一套实现又装
     * 回来，不再调 {@code onExpand}，只把系统算出来的 {@code remindType} 从 0 抬到 11
     * （{@code REMIND_TYPE_FORCED}），剩下的 {@code CAPSULE → CARD} 迁移交给系统自己走完——
     * 所以通知中心里那张卡还在、点空白也收得回去。详见 {@link FluidModule}。模块是可选的：
     * 不启用就停在胶囊上，这一页的代码一个字都不用变。
     *
     * <p>这一侧仍然只有公开 API：{@code ProgressStyle} + {@code setRequestPromotedOngoing}
     * 决定它是不是实时通知，展开与收起由用户点击和系统策略决定。应用侧没有、也不该有
     * 这个开关——{@code android.jar} 里根本没有类似方法（{@code Notification.Builder} 上只有
     * {@code setRequestPromotedOngoing} 和 {@code setShortCriticalText}）。
     */

    /** 卡上【完成】按下去的那条广播。两处（发送完成、接收完成）指向同一个动作。 */
    private static PendingIntent done(Context context) {
        // 把「这张卡在哪个 id」带进广播：卡可能落在 per-invite id 上（多邀请），
        // 只撤全局 sCardId 会让「点完成没反应」或撤错另一张（2026-11-27 真机）。
        // requestCode 必须按卡 id 唯一：两张完成卡的【完成】若共用 DONE_REQUEST，
        // FLAG_UPDATE_CURRENT 会让它们共用一个 PendingIntent，后建的覆盖先建的 card_id，
        // 于是「点旧卡完成没反应、只关掉新卡」（2026-11-27 真机，和邀请按钮同一类 bug）。
        return PendingIntent.getBroadcast(context, DONE_REQUEST * 131 + (sCardId & 0x7F),
                new Intent(context, CardDismiss.class).putExtra("card_id", sCardId),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * 这里原来有一个 {@code markFluid(Context, Notification)}，往通知 extras 里塞
     * {@code oplusLiveAlertOptions}（{@code remindType=13}、{@code showHostMap=[8]}），
     * 并把 {@code fullScreenIntent} 指向【完成】那条广播。
     *
     * <p># 它为什么被删
     *
     * <p>那套写法的目标是把通知摆成「系统自己的强提醒卡」的姿态，好让它在桌面态就摊开。
     * {@code dumpsys} 证明 JSON 确实进了 extras，可卡片的行为从此不再由系统统一管理：
     *
     * <ul>
     *   <li>{@code remindType=13} 就是「强提醒 · 始终」——一个「始终提醒」的姿态，自然
     *       不会因为用户点了空白区域而收敛。这是「点空白不收缩」的直接原因。</li>
     *   <li>非空 {@code fullScreenIntent} 会让这条通知在系统眼里带「全屏意图」的语义
     *       （{@code entryToReminderType} 只看它是否非空就返回 13），通知中心对它的归类
     *       也随之改变——这是「通知中心里不显示流体云」的原因。</li>
     *   <li>更要紧的是：{@code entryToLiveAlert} 最后会用 {@code entryToReminderType}
     *       算出来的值**整个重写**这个 key，所以我们写进去的数在系统眼里本来就不是权威值。
     *       一个既不被采纳、又会误导系统状态机的字段，留着只有坏处。</li>
     * </ul>
     *
     * <p>现在这条路完全交给公开 API。如果系统不提升它，它就是一条带进度的常驻通知——
     * 这是可以接受的降级，而不是需要靠私有键去撬的失败态。
     */

    /**
     * 卡片本身的唯一出口。
     *
     * @param alert     这一次要不要抬头。抬头由渠道重要性 + {@code setOnlyAlertOnce} 共同决定，
     *                  两者缺一不可：低重要性渠道上把 onlyAlertOnce 设成 false 也不抬。
     * @param terminal  这张卡是不是「这件事已经结束」。终态必须挂一颗收尾按钮——传输结束不是这件事的
     *                  结束，人还要按一下才算收尾；而进度中的卡一颗按钮都不该有。
     * @param open      【打开文件】/【打开链接】的 intent，没有就不挂这颗按钮
     * @param openLabel {@code open} 那颗按钮写什么。收的是文件就是「打开文件」，收的是一条链接
     *                  就是「打开链接」——同一个位置，两种东西，说错一个词人就会按错期待
     * @param retry     【重试】的 intent，没有就不挂这颗按钮
     */
    private static void post(Context context, String title, String shortText, int percent,
                             boolean alert, boolean terminal, PendingIntent open, String openLabel,
                             PendingIntent retry) {
        postInner(context, title, shortText, null, percent, alert, terminal, open, openLabel,
                retry, null, null);
    }

    /**
     * 同上，多一颗「进行中才能按」的按钮。
     *
     * <p>它是重载而不是把 {@code stop} 加进上面那个签名：上面那六处调用点里没有一处需要这颗
     * 按钮，为了它让它们各写一遍 {@code null}，读代码的人会以为那六个 {@code null} 各自有
     * 含义。
     *
     * @param stopLabel 那颗按钮写什么；{@code stop} 为 {@code null} 时不看
     * @param stop      进行中的那颗按钮，没有就不挂
     */
    private static void post(Context context, String title, String shortText, int percent,
                             boolean alert, boolean terminal, PendingIntent open, String openLabel,
                             PendingIntent retry, String stopLabel, PendingIntent stop) {
        postInner(context, title, shortText, null, percent, alert, terminal, open, openLabel,
                retry, stopLabel, stop);
    }

    /**
     * 2026-11-29 三行版：标题 / 一句话 / 细节。
     *
     * <p>第二行 {@code headline} 进 {@code setContentText} 与 {@code setShortCriticalText}
     * ——那是最需要一眼看见的一句（「正在发送到「某人」」）。第三行 {@code detail} 只进
     * {@code BigTextStyle}，展开时才看得到；折叠态由系统从 bigText 截第一行，与
     * headline 一致，不会出现两个说法。
     *
     * <p>{@code detail} 为 {@code null} 时退化成单行，与改造前的行为完全相同——终态卡
     * （完成/失败）都走这条路，它们本来就只有一句话。
     */
    private static void postThree(Context context, String title, String headline, String detail,
                                  int percent) {
        postInner(context, title, headline, detail, percent, false, false, null, null, null,
                null, null);
    }

    private static void postInner(Context context, String title, String shortText, String detail,
                                  int percent, boolean alert, boolean terminal, PendingIntent open,
                                  String openLabel, PendingIntent retry, String stopLabel,
                                  PendingIntent stop) {
        postInner(context, title, shortText, detail, percent,
                percent < 0 ? -1 : Math.min(PROGRESS_MAX, percent * 10),
                alert, terminal, open, openLabel, retry, stopLabel, stop);
    }

    private static void postInner(Context context, String title, String shortText, String detail,
                                  int percent, int permille, boolean alert, boolean terminal,
                                  PendingIntent open, String openLabel, PendingIntent retry,
                                  String stopLabel, PendingIntent stop) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return;
        }
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            return;
        }
        channel(manager);

        // 完成卡（终态且 100%）**不撤卡**，就地改成终态——见下面 notify 前那段。
        boolean complete = terminal && percent >= 100;
        // 进度轨道采用千分比（0–1000），配合 FluidModule 0 ms 实时绘制与 KeepAlive 入队限频豁免，
        // 大文件下也能随字节实时逐像素推进；styledByProgress + 白色 Segment(1000) 保留已走/未走对比。
        Notification.ProgressStyle style = new Notification.ProgressStyle()
                .setStyledByProgress(true)
                .setProgressIndeterminate(permille < 0);
        if (permille >= 0) {
            style.setProgress(Math.min(PROGRESS_MAX, permille));
            style.addProgressSegment(new Notification.ProgressStyle.Segment(PROGRESS_MAX)
                    .setColor(0xFFFFFFFF));
        }
        // 2026-11-28：卡片不缩回的最终解法——给通知挂一个非空 fullScreenIntent。
        // 系统的 entryToReminderType 只看它是否非空就返回 13（强提醒·始终），
        // 而 13 不会在 3 秒后收成胶囊。这是纯 Java 层，不经过任何 hook。
        // 2026-11-28：终态卡（已完成/已失败）**不画进度条**。之前传 100 让系统画一条轨道，
        // 而 ProgressStyle 的进度是**动画**的：从传输最后一帧（比如 60%）爬到 100% 要两秒，
        // 完成那一瞬间看起来就是「进度条滞后」（真机录屏 11:16:05 → 11:16:07 才爬满）。
        // 完成这件事由标题说，不需要再画一条在爬的轨道。
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                // 2026-11-29 三行：标题 / 这句话 / detail。detail 有值时用换行拼在
                // shortText 后面——**不能改用 BigTextStyle**：进度卡必须
                // `setStyle(ProgressStyle)`，而一张通知只有一个 style，两者互斥。
                // `setContentText` 接受文本里的 `\n`，展开态会把它显示成第二行。
                .setContentText(detail == null ? shortText : shortText + "\n" + detail)
                // 胶囊里那一行字。系统只在有它的时候才把这张卡提升到状态栏那个位置。
                // 这里只给 shortText：胶囊空间只有一行，塞进 detail 会被截成半句话。
                .setShortCriticalText(shortText)
                .setOngoing(true)
                // 这里就是「抬头」的开关：true 是安静地换一行字，false 是把卡抬起来。
                .setOnlyAlertOnce(!alert)
                .setShowWhen(false)
                .setRequestPromotedOngoing(true);
        if (!terminal && percent >= 0) {
            builder.setStyle(style);
        }
        // 左边；【完成】是「这件事到此为止」，永远在最右。前两颗不会同时出现，所以最多两颗。
        if (open != null) {
            builder.addAction(new Notification.Action.Builder(null,
                    openLabel == null ? L10n.tr("打开文件", "開啟檔案", "Open file", "ファイルを開く", "파일 열기") : openLabel, open).build());
        }
        if (retry != null) {
            builder.addAction(new Notification.Action.Builder(null, L10n.tr("重试", "重試", "Retry", "再試行", "재시도"), retry).build());
        }
        // 进行中那颗（【取消接收】/【取消发送】，名字由调用方给）。它和上面两颗不会同时出现：
        // 一颗说的是「这件事还没结束，要不要停」，上面两颗说的是「这件事已经结束了，接下来做
        // 什么」。同一张卡上同时问这两个问题，读的人只会以为这是一次已经失败的传输。
        if (stop != null) {
            builder.addAction(new Notification.Action.Builder(null,
                    stopLabel == null ? L10n.tr("取消接收", "取消接收", "Cancel receiving", "受信をキャンセル", "수신 취소") : stopLabel, stop).build());
        }
        // 终态必须有这颗收尾按钮——哪怕没有别的按钮。没有它，一张停在 3% 的失败卡就只能等系统
        // 回收，而人拿不到「我已经知道了」这个动作。
        //
        // 它叫什么取决于旁边站着谁，而不是取决于这里只有一处调用点：
        // · 旁边是【重试】时叫【取消】。「要不要再来一次」是一对答案，是 / 否；写成【完成】
        //   等于替人把这件事盖了章，可人当下只是不想重试，并没有承认什么已经完成。
        // · 旁边是【打开文件】/【打开链接】、或者旁边空着时叫【完成】。那两处问的是
        //   「现在打开吗」，答一句「完了」才顺；而【取消】在那儿会让人以为要把收到的文件退回去。
        if (terminal) {
            String label = retry != null
                    ? L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소")
                    : L10n.tr("完成", "完成", "Done", "完了", "완료");
            builder.addAction(new Notification.Action.Builder(null, label, done(context)).build());
        }
        Notification card = builder.build();
        // 按钮行和上一张不一样时，**先撤再投**，而不是把内容改掉。
        //
        // 2026-11-19 23:22:32.943 已经投出「发送完成」，65 秒后仍有人在按那颗【取消发送】：
        // 5 秒内 6 次广播全部落在已经结束的那一趟上（`no send is listening for 2f391a32…`），
        // 而应用侧那一分钟一条卡片日志都没有——屏上那张是系统留着的前一帧，按钮还是旧的。
        // 只改内容做不到这件事：进度卡挂【取消发送】、终态卡挂【完成】/【重试】，同一条通知
        // 记录上换按钮行，系统有可能只换了字、没换那一行按得到的东西。
        //
        // 判据是「形状」而不是「是不是终态」：邀请卡（拒绝/接收）→ 进度卡（取消接收）也是
        // 同一种变化——那是人在对面手机上点了「接收」的那一刻，两个答案换成一个出口。
        String shape = (open != null ? "open" : "")
                + (retry != null ? "retry" : "")
                + (stop != null ? "stop" : "")
                + (terminal ? "|end" : "|live");
        // 完成卡（终态且 100%）**不撤卡**，就地改成终态。
        //
        // 撤卡重投等于换一条通知，系统会把它当成新通知给进度轨道重播一次入场动画：
        // 「明明写着发送完成，条还停在半路」，而且每次停的位置都不一样（2026-11-26
        // 22:16 用户实测，任何文件都这样）。就地更新则保留那条通知的进度状态。
        //
        // 代价是按钮行可能不跟着换（2026-11-19 见过）。那张旧按钮按下去不会有坏结果：
        // SendHost.settleCard 认得「已经结束的那一趟」，会把终态卡按原样再摆一遍。
        boolean rebuilt = !shape.equals(lastShape) && !complete;
        if (rebuilt) {
            com.oshare.airdrop.ReceiveService.demoteForegroundIfMatching(sCardId, true);
            manager.cancel(sCardId);
        }
        lastShape = shape;
        cancelAutoClose(sCardId);
        manager.notify(sCardId, card);
        if (terminal) {
            com.oshare.airdrop.ReceiveService.demoteForeground();
        } else {
            com.oshare.airdrop.ReceiveService.promoteForeground(sCardId, card);
        }
        Log.i(TAG, "live card: " + title + " · " + shortText + " · " + percent + "%"
                + (rebuilt ? " (rebuilt " + shape + ")" : "")
                + (alert ? " (heads-up)" : "")
                + " id=" + sCardId);
    }

    /** 这条渠道，第一次用到时建；顺手把历史上那几条删掉。 */
    private static void channel(NotificationManager manager) {
        if (!swept) {
            swept = true;
            for (String legacy : LEGACY_CHANNELS) {
                if (manager.getNotificationChannel(legacy) != null) {
                    manager.deleteNotificationChannel(legacy);
                }
            }
        }
        if (manager.getNotificationChannel(CHANNEL) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL,
                L10n.tr("传输进度", "傳輸進度", "Transfer Progress", "転送の進行状況", "전송 진행 상태"),
                NotificationManager.IMPORTANCE_HIGH);
        // 高重要性是为了抬头，不是为了让手机响：这四件事要人看见，不该吓人一跳。
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    /**
     * 邀请那条渠道：高重要性只是为了抬头，声音和振动**故意声明为空**——提醒由我们自己在
     * {@link #chime} 里播。
     *
     * <p># 为什么不是让它自己响
     *
     * <p>2026-11-19 01:46 和 01:47 各试了一次，渠道配得完全正确
     * （{@code mImportance=4}、{@code mSound=content://settings/system/notification_sound}、
     * {@code mVibrationPattern=[0,220,180,220]}），可 {@code dumpsys audio} 的播放器事件流里
     * 一个 {@code USAGE_NOTIFICATION} 的新播放器都没有出现——**一声没响**。
     *
     * <p>原因在提升那一步：{@code NotificationLARuleManager#onLiveNotificationPost} 对我们这条
     * 带 {@code PROMOTED_ONGOING} 的通知返回 {@code result=7}，把它交给了流体云。流体云卡片
     * 本身就是那个「提醒」，所以系统那一路的 alerting 被吞掉了。这不是渠道没声明对，是
     * 「被提升过的通知不再走普通提醒」。
     *
     * <p>所以这里把声音交回给我们自己：{@code manager.notify} 之后紧接着播一次。好处是
     * **不依赖那张卡有没有展开成功**——通知发出去，声音就一定会响，而不是「卡摊开了才有声」。
     *
     * <p># 为什么要留一条（静音的）渠道
     *
     * <p>不留的话通知会被丢进系统默认渠道，那条的形状不受我们控制，而且以后想调重要性就晚了
     * （渠道建出来之后重要性改不动）。留着它，等于留了一个以后能改的把手。
     */
    private static void alertChannel(NotificationManager manager) {
        NotificationChannel existing = manager.getNotificationChannel(ALERT_CHANNEL);
        if (existing != null) {
            // 老版本把声音和振动声明在渠道上（01:46 之前装的那一版）。渠道建出来之后重要性改不动，
            // 但声音和振动是能改的，所以这里只把这两项收回自己手里，不重建渠道——
            // 重建会把用户对这条渠道做过的手动设置一起抹掉。
            if (existing.getSound() != null || existing.shouldVibrate()) {
                existing.setSound(null, null);
                existing.enableVibration(false);
                manager.createNotificationChannel(existing);
                Log.i(TAG, "旧的响铃渠道已改成静音，提醒交回本地播放");
            }
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                ALERT_CHANNEL,
                L10n.tr("收到文件", "收到檔案", "Incoming Files", "ファイル受信", "파일 수신"),
                NotificationManager.IMPORTANCE_HIGH);
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    /**
     * 响一声 + 震四下。这是「有人要发东西给你」这件事**唯一**的提醒来源。
     *
     * <p>振动节奏不是随手定的，是照着音效排的：{@link #CHIME_VIBRATE_TIMINGS} 里每个「震」
     * 的起点正好压在音效的每次敲击上，连力度递减都跟着走。所以听到的和摸到的是同一件事，
     * 而不是「有声音、另外还有一组无关的嗡嗡」。
     *
     * <p>声音用自带的 {@code R.raw.chime_airdrop}（由一段「隔空投送铃声」转成 PCM，
     * 见 {@code make_chime.py}），不是系统默认通知音。换来的是：节奏固定、能和振动对点。
     * 代价是不跟着用户的铃声走——所以音量仍然走通知音量，静音模式、振动模式、勿扰的语义
     * 一个都不少，只换音色，不换礼仪。
     *
     * <p>为什么不用渠道挂一个自定义铃声：{@code NotificationChannel#setSound} 只认
     * {@code content://} / {@code file://}，{@code android.resource://} 交给系统会静默失效，
     * 得先把 raw 里的音频导出成文件再喂 URI，绕这一圈没有收益。
     *
     * <p>三道闸，任何一道关着就安静——因为「我不想被打扰」这个意愿比「我要提醒你」优先：
     *
     * <ul>
     *   <li>应用的通知被关了（{@code areNotificationsEnabled()} 为假）；</li>
     *   <li>这条渠道被单独关掉（{@code IMPORTANCE_NONE}）；</li>
     *   <li>勿扰开着（中断过滤器不是 {@code ALL}）——此时只留振动，不出声。</li>
     * </ul>
     *
     * <p>另外静音模式（{@code RINGER_MODE_SILENT}）连振动也不给：那是用户把手按住不放的表达。
     * 振动模式（{@code RINGER_MODE_VIBRATE}）则只振不响，正是它字面的意思。
     */
    /**
     * 响一声（拿应用上下文排到响铃线程上）。
     *
     * <p>调用它的地方是接/发线程：{@link #postInvite} 在 serving 线程上投邀请卡，紧接着就叫
     * 这里。而这一声要过 4 次 binder（通知开关、渠道、勿扰、音频模式）再同步 {@code prepare()}
     * 一次音频解码器——这些都不该压在正在读字节的线程上，一条通知/音频慢 100ms，接收线程就
     * 少读 100ms（2026-11-27 那条断流的形状，见 Plan.md §6.9）。所以只把活排上去，立刻返回。
     */
    private static void chime(Context context) {
        Context app = context.getApplicationContext();
        CHIME.execute(() -> chimeNow(app));
    }

    /** 响铃只在 {@link #CHIME} 这一条线程上做：{@code sLastChime} 与播放器的读写因此不需要锁。 */
    private static void chimeNow(Context context) {
        try {
            // 同一件事可能会被投两次（比如探针先 cancel 再延迟 700ms 重发、或者上层重试）。
            // 一秒半之内只认第一次：这段时间里的第二次投递说的还是同一句话。
            long now = SystemClock.uptimeMillis();
            if (now - sLastChime < CHIME_GAP) {
                Log.i(TAG, "chime 跳过：距上次响铃只有 " + (now - sLastChime) + "ms");
                return;
            }
            sLastChime = now;
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) {
                if (!manager.areNotificationsEnabled()) {
                    Log.i(TAG, "chime 跳过：应用通知被关了");
                    return;
                }
                NotificationChannel channel = manager.getNotificationChannel(ALERT_CHANNEL);
                if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    Log.i(TAG, "chime 跳过：这条渠道被关了");
                    return;
                }
            }
            AudioManager audio = context.getSystemService(AudioManager.class);
            int ringer = audio == null ? AudioManager.RINGER_MODE_NORMAL : audio.getRingerMode();
            boolean quiet = manager != null
                    && manager.getCurrentInterruptionFilter()
                    != NotificationManager.INTERRUPTION_FILTER_ALL;
            if (ringer == AudioManager.RINGER_MODE_NORMAL && !quiet) {
                playChimeSound(context);
            }
            if (ringer != AudioManager.RINGER_MODE_SILENT) {
                vibrate(context, CHIME_VIBRATE_TIMINGS, CHIME_VIBRATE_AMPLITUDES);
            }
            Log.i(TAG, "chime: ringer=" + ringer + (quiet ? " (勿扰，只振动)" : ""));
        } catch (Throwable t) {
            // 提醒失败不该连累通知本身：卡已经发出去了，人还是能在胶囊上看到它。
            Log.w(TAG, "chime 没响成：" + t);
        }
    }

    /**
     * 播一遍那段四下敲击。
     *
     * <p>用 {@link MediaPlayer} 而不是 {@code Ringtone}：raw 资源没有 URI，{@code Ringtone}
     * 拿不到它。{@code MediaPlayer.create} 会同步准备好，直接 {@code start} 就行。
     *
     * <p>静态留着上一次的实例是必须的：上一条还没播完又来一条时，{@code release()} 掉旧的
     * 再建新的，否则会有两路音频叠着响，听起来像回声。而 {@code create} 的实例不会自己回收，
     * 不主动放就会一直占着一个解码器。
     *
     * <p>{@code USAGE_NOTIFICATION} + {@code CONTENT_TYPE_SONIFICATION}：这两个决定了它走
     * 通知音量、被静音模式掐掉、在勿扰里走「允许通知」这条规则——和系统通知音同等待遇。
     * 换音色不该顺手换掉这些。
     *
     * <p>音源是 44.1kHz 单声道 PCM。之所以先转成 wav 再进 raw，是因为原文件 151KB 里
     * 有 141KB 是 ID3（含一张 36KB 封面），真正的音频只占 10KB；而且原音峰值只有 -16dBFS，
     * 太轻，{@code setVolume} 又只能往下调，所以放大在转码时一次性做掉（+14.8dB，峰值 0.85）。
     */
    private static final Object CHIME_LOCK = new Object();

    private static void playChimeSound(Context context) {
        MediaPlayer player = null;
        try {
            stopChimeSound();
            // 不能图省事用 MediaPlayer.create()：它在返回之前就已经 prepare 了，
            // 之后调 setAudioAttributes 会被底层忽略，实测 attributes 落成 USAGE_UNKNOWN，
            // 声音于是走 STREAM_MUSIC——媒体音量、静音模式管不着它，等于把上面那三道闸全废了。
            // 所以老老实实「先设属性、再给数据源、最后 prepare」。
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
            player.setDataSource(context,
                    Uri.parse("android.resource://" + context.getPackageName()
                            + "/" + R.raw.chime_airdrop));
            player.setOnCompletionListener(LiveCard::releaseChimeIfCurrent);
            player.setOnErrorListener((mp, what, extra) -> {
                releaseChimeIfCurrent(mp);
                return true;
            });
            player.prepare();
            synchronized (CHIME_LOCK) {
                sChimePlayer = player;
            }
            player.start();
        } catch (Throwable t) {
            if (player != null) {
                try {
                    player.release();
                } catch (Throwable ignored) {
                    // Already released.
                }
            }
            Log.w(TAG, "chime 播放失败：" + t);
        }
    }

    private static void releaseChimeIfCurrent(MediaPlayer mp) {
        synchronized (CHIME_LOCK) {
            if (sChimePlayer == mp) {
                sChimePlayer = null;
            }
        }
        try {
            mp.release();
        } catch (Throwable ignored) {
            // Already released.
        }
    }

    /** 掐掉上一次还没播完的那一声，没有就什么都不做。 */
    private static void stopChimeSound() {
        MediaPlayer old;
        synchronized (CHIME_LOCK) {
            old = sChimePlayer;
            sChimePlayer = null;
        }
        if (old == null) {
            return;
        }
        try {
            if (old.isPlaying()) {
                old.stop();
            }
        } catch (Throwable ignored) {
            // 已经 release 过或者状态不对，都无所谓——反正下一个还要重建。
        }
        try {
            old.release();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    /** 按给定的波形振一次，{@code -1} 表示不重复，每段都用满振幅。 */
    private static void vibrate(Context context, long[] pattern) {
        int[] amplitudes = new int[pattern.length];
        for (int i = 0; i < pattern.length; i++) {
            amplitudes[i] = (i % 2 == 1) ? 255 : 0;
        }
        vibrate(context, pattern, amplitudes);
    }

    /**
     * 按给定的波形 + 每段振幅振一次。
     *
     * <p>{@code amplitudes} 与 {@code timings} 一一对应，0 表示「这段停」。
     * 有了它，重音才能跟着音效走：只是「四下一样重」的话，听起来仍像机械提示音。
     */
    private static void vibrate(Context context, long[] pattern, int[] amplitudes) {
        Vibrator vibrator = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            VibratorManager manager = context.getSystemService(VibratorManager.class);
            if (manager != null) {
                vibrator = manager.getDefaultVibrator();
            }
        }
        if (vibrator == null) {
            vibrator = context.getSystemService(Vibrator.class);
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            return;
        }
        VibrationEffect effect;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            effect = VibrationEffect.createWaveform(pattern, amplitudes, -1);
        } else {
            effect = VibrationEffect.createWaveform(pattern, -1);
        }
        // 必须写明是「通知」类振动。不写的话系统按 USAGE_TOUCH 记（实测 dumpsys 里就是 TOUCH），
        // 而触摸反馈走的是另一套开关：勿扰不管它、系统设置里的「通知振动」也不管它。
        // 我们这是在替一条通知发声，就该让这条通知的振动设置说了算。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect,
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION));
        } else {
            vibrator.vibrate(effect);
        }
    }
}
