package com.oshare.airdrop.send;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.hook.HansGuard;
import com.oshare.airdrop.receive.LiveCard;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.receive.ReceiveHost;
import com.oshare.airdrop.SendActivity;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 发送侧的那张卡：现在由我们自己发，交给系统的实时通知。
 *
 * <p># 它以前是什么
 *
 * <p>这个类原先是一条桥：把「准备中／等待接受／正在发送」这些阶段写成 JSON，经回环套接字交给
 * 一加互传的进程，由互传的发送卡片画出来。那条链上有三处会坏（进程在不在、binder 通不通、钩子
 * 对不对得上这一版 ROM），而且每一处坏了都没有说法——卡片不出现，人就以为发送没开始。
 *
 * <p># 现在
 *
 * <p>同样几个阶段，直接落到 {@link LiveCard} 上：一条进度型的实时通知，ColorOS 把它画在流体云
 * 那个位置。**发出去就是发出去了**，没有"另一端在不在"这个问题。调用方一行没改：仍然是
 * {@code begin / waiting / progress / finished}，因为这张卡的语义本来就是那四个阶段。
 *
 * <p># 状态码照互传的词表
 *
 * <p>{@link #SUCCESS} 等几个码是互传自己的编号（{@code SendUiState} 那一套）。留着它们不是
 * 恋旧：{@link SendSession} 与 {@link SendActivity} 一直在用这些数说话，换一套编号只会让两边的
 * 对照表多一张，而话还是那几句。
 */
public final class SendHost {

    private static final String TAG = "OPAirDropSend";

    /**
     * 卡片第一行，固定「隔空投送」。
     *
     * <p>2026-11-29 由「发送到 XXX」改成固定标题：第一行说的是**这是哪条通道**，第二行才说
     * 「发给谁」。原来第一行混着两件事，于是在两台设备中间看这张卡的人，要先分辨这是
     * 「隔空投送」还是别的通知，再去找名字。
     */
    private static String title() {
        return L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop");
    }

    public static final int SUCCESS = 1006;

    /**
     * 那条轨道每秒能画过多少个百分点。
     *
     * <p># 这是量出来的，不是估的
     *
     * <p>2026-11-28 16:33 那趟发送（5.1 MiB 照片），用 `screenrecord` 录屏再逐帧切图量：
     *
     * ```text
     * 13.6s  文字 88%   条 ~2%
     * 13.7s  文字 100%  条 ~8%
     * 14.2s  文字 100%  条 ~30%
     * 14.9s  文字 100%  条 ~50%
     * ```
     *
     * 0.7 秒从 8% 爬到 30%（31%/s），再 0.7 秒到 50%（29%/s）——**匀速，约 30%/s**。
     *
     * <p>这条数据推翻了此前两个说法，两个都记在这里免得再犯：
     *
     * <p>① **不存在「1.5 秒的补间动画」**。若是固定时长补间，8%→100% 该在 1.5 秒内走完；
     * 实测 1.2 秒才走到 50%，全走完要约 **3 秒**。所以「节拍必须大于动画时长」这个前提本来
     * 就是错的，`CARD_EVERY_MS` 调到 1600 并没有对症。
     *
     * <p>② **节拍不是瓶颈**。这一趟我们只投了 0%、88%、100% 三帧，投得再密也改变不了
     * 「系统用 3 秒画完、传输只用 0.4 秒」这个比例。把节拍改到 100 ms 只会更糟：每一帧都
     * 让轨道从当前位置重新起跑，欠的更多。
     *
     * <p>真正错配的是两个数量级：**传输 0.4 秒，画条 3 秒**。所以能做的只有一件事——收尾时
     * 按「还差多少点」等够它爬完，见 {@link #settleHoldMs}。
     */
    /**
     * 发送完后切到独立终态完成卡前的短收尾窗口（保留进度卡与完成卡分离，避免不同高度卡片重叠）。
     *
     * <p>小文件（总耗时低于 {@link #FAST_TRANSFER_MS} 或尚未绘制中间帧）直接走短窗口
     * {@link #FAST_SETTLE_MS}，避免传输早已完成却长时间卡在进度条上；中大文件按剩余缺口
     * 线性缩放，封顶 {@link #SETTLE_CEILING_MS}。与 {@code ReceiveHost} 保持同源同值。
     */
    private static final long FAST_TRANSFER_MS = 450;
    private static final long FAST_SETTLE_MS = 120;
    private static final long SETTLE_FLOOR_MS = 100;
    private static final long SETTLE_CEILING_MS = 220;

    /**
     * 最后一帧投出去之后，等多久再换成独立的终态完成卡。
     *
     * @param shown     最后一次真正投到卡上的百分比（{@code -1} 表示还没有过进度帧）
     * @param elapsedMs 本次传输已耗时（毫秒）
     */
    private static long settleHoldMs(int shown, long elapsedMs) {
        if (shown < 0) {
            return 0;
        }
        if (shown == 0 || elapsedMs < FAST_TRANSFER_MS) {
            return FAST_SETTLE_MS;
        }
        int missing = Math.max(0, 100 - shown);
        long needed = SETTLE_FLOOR_MS + missing * 5L;
        return Math.min(needed, SETTLE_CEILING_MS);
    }
    public static final int REFUSED = 1008;
    public static final int CANCELLED = 1009;
    public static final int TIMEOUT = 1010;
    public static final int TRANSFERRING = 1005;
    public static final int WAITING = 1001;
    public static final int FAILED = 1000;

    private static final Object LOCK = new Object();

    /** 卡片上【取消发送】按下去要打开的那个动作。由 {@link SendCancel} 接住。 */
    public static final String CANCEL = "com.oshare.airdrop.SEND_CANCEL";

    /** 那条广播里带的「停哪一次」。字符串而不只是布尔：发送页拿它比对当前这一趟。 */
    public static final String EXTRA_SESSION = "session";

    /** 卡片上【重试】按下去要打开的那个请求码。重试永远指回发送页，所以只有一个码。 */
    private static final int RETRY_REQUEST = 0x0B05;

    /**
     * 【取消发送】的请求码。
     *
     * <p>只有一个码而不是 {@code 0x0D00 + 编号} 那样的分段：同一时刻只跑得了一次发送
     * （{@code SendActivity.sending} 是全局唯一的那一趟），所以不存在两张卡抢同一个码。
     * 接收侧要分段是因为可以有两台 iPhone 同时发过来。
     */
    private static final int STOP_REQUEST = 0x0D00;


    /** 谁来画那张卡。发送页进来时给一次，之后所有阶段都用它。 */
    private static Context app;
    private static Canceller canceller;

    /**
     * 最后一次**真正投到卡上**的百分比。
     *
     * <p>与 {@link #lastPercent} 不是一回事，这个区别是真机日志抓出来的：
     *
     * <pre>
     * 19:21:00.190  live card: 发送到 … 76%    ← 真正投出去的那一帧
     * 19:21:00.682  live card: 发送到 … 100%   ← 也是真正投出去的
     * 19:21:01.235  settling for 400 ms (last frame 100%)
     * </pre>
     *
     * <p>`lastPercent` 是「最后一次**听说**的百分比」，哪怕那一帧因为节流没投出去它也会更新。
     * 拿它算缺口，只要文字先到 100%，缺口永远是 0，收尾就只等一个地板值（400 ms）——条还停在
     * 半路就被终态卡抹掉了。要等的是「屏上那条画到哪了」，所以只能记真正投出去的那一帧。
     */
    private static int shownPercent = -1;
    private static int shownPermille = -1;

    /**
     * 最后一次说出去的百分比。{@link #restate} 用它把一张已经结束的卡按原样再摆一遍。
     *
     * <p>写在这里而不是让调用方算：{@link #finished} 拿到的只有状态码，那个百分比是进度回调
     * 记下的。
     */
    private static int lastPercent = -1;

    /** 进度卡实时刷新节拍（50 ms ≈ 20 Hz）与千分比增量（0.1% 即刷），配合 0 ms 渲染实现实时进度条。 */
    private static final long CARD_EVERY_MS = 50;
    private static final int MIN_PERMILLE_DELTA = 1;
    private static final long STALE_REFRESH_MS = 300;

    /** 上一次把进度投到卡上的时刻（{@link SystemClock#uptimeMillis}）。 */
    private static long lastCardAt;

    /** 本趟发送首个确定态进度帧的时刻（{@link SystemClock#uptimeMillis}）。 */
    private static long transferStartedAt;

    /**
     * 最近造出来的那颗【取消发送】，连同它属于哪一趟。
     *
     * <p>造一次而不是每帧都造：进度每两百毫秒重画一次，而 {@code PendingIntent.getBroadcast}
     * 会走到系统进程；一趟发送按一百次算，就是白跑一百次 binder。带着 {@code session} 一起
     * 存，是为了换了一趟就重造——只认控件不认趟次，会让第二趟的取消去停第一趟（那时早就没
     * 人在跑了），人按下去就是一颗不响的按钮。
     */
    private static PendingIntent stopping;
    private static String stoppingSession;

    /**
     * 最近一次的终态：谁、说的哪句、什么码。
     *
     * <p>它不是缓存，是**唯一能让卡片自己摆正的依据**。理由见 {@link #settleCard}：那颗
     * 【取消发送】会一直留在屏上（系统留着前一帧），而人按下去时这一趟早就结束了——那时
     * 应用侧唯一知道「这张卡该长什么样」的地方，就是这里。
     *
     * <p>只记一趟，不记一串：同一个通知 id 全机只有一张卡（{@link LiveCard#ID}），记多了
     * 也没地方摆，而陌生的 session 本来就不该由这里去猜。
     */
    private static String settledSession;
    private static String settledTitle;
    private static String settledLine;
    private static int settledStatus = -1;

    private SendHost() {}

    /** 卡片上的「取消」要落回正在跑的那一次发送，那是唯一知道怎么停下它的人。 */
    public interface Canceller {
        /** @return 真的停下了才算真；{@code false} 会让卡片把按钮的状态收回去 */
        public boolean cancel(String session);
    }

    public static void attach(Context context) {
        synchronized (LOCK) {
            app = context.getApplicationContext();
        }
    }

    /** 通道断开的旧签名，仍然被调用方用着：这里没有通道，只有一张卡。 */
    public static void detach(Object ignored) {
        // canceller 的摘除由 SendActivity.onDestroy()（空闲态）与 settle()（传输态收尾）
        // 各自负责；这里不再无条件清空，避免面板滑走时把进行中传输的【取消发送】弄失效。
    }

    public static boolean linked() {
        synchronized (LOCK) {
            return app != null;
        }
    }

    public static void register(Canceller listener) {
        synchronized (LOCK) {
            canceller = listener;
        }
    }

    public static void unregister(Canceller listener) {
        synchronized (LOCK) {
            if (canceller == listener) {
                canceller = null;
            }
        }
    }

    /** 卡片上按了取消：交回给正在跑的那一次发送，让它自己停。 */
    public static boolean cancel(String session) {
        Canceller listener;
        synchronized (LOCK) {
            listener = canceller;
        }
        boolean stopped = false;
        if (listener != null) {
            try {
                stopped = listener.cancel(session);
            } catch (Throwable failure) {
                Log.w(TAG, "cancel from the card failed", failure);
            }
        }
        if (!stopped) {
            // 按在一趟已经结束（或者页面已经不在）的发送上。按钮那边没戏了，但卡还在屏上
            // 站着——那正是 2026-11-19 那 6 次连按的成因。
            settleCard(session);
        }
        return stopped;
    }

    /**
     * 那一趟已经结束了：把卡摆回终态，让那颗【取消发送】跟着一起消失。
     *
     * <p># 它修的是什么
     *
     * <p>2026-11-19 23:22:32.943 就投出了「发送完成」，65 秒后还有 6 次取消广播打在同一次
     * 发送上（`no send is listening for 2f391a32…`，5 秒内 6 连按），而应用侧那一分钟
     * 一条卡片日志都没有——屏上那张是系统留着的前一帧，按钮仍是【取消发送】。人按了没反应，
     * 只能再按，于是又一个「点了没用」的按钮。
     *
     * <p>两道闸：{@link LiveCard} 现在在按钮行变化时**先撤再投**（治成因），这里治症状——
     * 万一还是被按到，就撤掉重投一次，卡当场回到正确模样，日志里留下 `card re-flushed`。
     *
     * <p># 为什么只认「最近那一趟」
     *
     * <p>同一个通知 id 也归接收侧（{@link LiveCard#ID} 全机一张），所以不能见到陌生 session
     * 就 {@code drop}——那会把一次正在进行的接收连卡一起撤掉。只有这个 session 正好是刚才
     * 那一趟，才知道该显示什么，也才敢动手。返回 {@code false} 时什么都不做，交回给调用方。
     */
    private static void settleCard(String session) {
        Context context = context();
        String title;
        String line;
        int status;
        synchronized (LOCK) {
            if (context == null || session == null || !session.equals(settledSession)) {
                return;
            }
            title = settledTitle;
            line = settledLine;
            status = settledStatus;
        }
        Log.i(TAG, "cancel from the card after the send finished: re-flushing the card");
        // 先撤：{@link LiveCard#restate} 走的是同一种形状，不撤的话系统没有理由重建那一行。
        LiveCard.drop(context);
        // 2026-11-29：两条路都不再挂【重试】，与 finished() 同一个理由。
        LiveCard.restate(context, title, line, status == SUCCESS ? 100 : Math.max(0, lastPercent),
                null);
    }



    /**
     * 起一次发送：只记账，**不投卡**。
     *
     * <p>2026-11-29：原来这里投一张「准备中 · N 个文件」的卡，用户反馈不需要——
     * 这张卡和后面的进度卡是**同一个位置**，而它只说明「点击生效了」，里面没有任何人
     * 此刻能操作的信息。它的真实作用只是占住通知位，等着对面答应之后换成进度卡。
     *
     * <p>省掉它之后，卡片**只在一个有信息量的时机出现**：对端答应、字节开始走的那一刻
     * （{@link #progress} 的第一次有效帧）。在此之前的等待，全部由发送面板上那一行
     * 「等待中...」承担——面板在人手里，卡片在通知栏，人需要操作时看的是面板。
     *
     * <p>这一帧仍要把三个百分比相关的账清零：下一次进度回调会把它们推到一个确定的值，
     * 留着上一趟的数值会把上一趟的百分比带进这一趟的卡上。
     */
    public static void begin(String session, String peer, String contents) {
        lastPercent = -1;
        shownPercent = -1;
        shownPermille = -1;
        lastCardAt = 0;
        transferStartedAt = 0;
        Log.i(TAG, "begin: " + peer + " · " + contents);
        // 发送前把 hans 放行规则写一次（2026-12-02 用户定：不轮询，只在用的时刻写）。
        // 放后台线程：这一步要起 su，几十毫秒，不能挡在发送路径上；跑在传输前面就够了。
        com.oshare.airdrop.AppExecutors.io().execute(() -> HansGuard.ensure("发送前"));
    }


    /**
     * 正在走字节。
     *
     * @param percent 0–100；负数表示对端没声明总数——按不确定态画，而不是停在 0%
     * @param line    第二行，例如 {@code 3 个文件 · 2.6 MB}。百分比不写在这句里：胶囊上已经有了，
     *                同一句话在两处出现就是早晚对不上的那种重复
     */
    /**
     * 返回「这一帧到底有没有投出去」。调用方要用它决定列表文字要不要跟着更新——
     * 卡片是节流的、列表原来不节流，同一时刻于是显示两个数（39% vs 59%，2026-11-27 真机）。
     */
    public static boolean progress(String session, String peer, int percent, String line) {
        int permille = percent < 0 ? -1 : Math.min(LiveCard.PROGRESS_MAX, percent * 10);
        return progress(session, peer, percent, permille, line);
    }

    public static boolean progress(String session, String peer, int percent, int permille, String line) {
        // 真话先记下来：失败卡要停在断开那一刻，与卡片投了几帧无关。
        lastPercent = percent;
        long now = SystemClock.uptimeMillis();
        if (transferStartedAt == 0 && percent >= 0) {
            transferStartedAt = now;
        }
        // 不确定态、首帧以及 100% 那一帧立刻投；中间帧按 50 ms 节拍 + 0.1% 千分比增量实时刷新。
        if (permille >= 0 && permille < LiveCard.PROGRESS_MAX && shownPermille >= 0) {
            long since = now - lastCardAt;
            if (since < CARD_EVERY_MS) {
                return false;
            }
            if (permille - shownPermille < MIN_PERMILLE_DELTA && since < STALE_REFRESH_MS) {
                return false;
            }
        }
        lastCardAt = now;
        // 三行：身份 / 发给谁 / 几件多大多少百分比。第三行由调用方拼好（它才知道
        // 「3 张照片」还是「1 个文件」），这里只负责把它与百分比摆到该在的位置。
        show(session, title(),
                L10n.fmt("正在发送到「%s」", "正在傳送至「%s」", "Sending to %s", "「%s」に送信中", "'%s'(으)로 전송 중", peer),
                percent, permille, line);
        return true;
    }

    /**
     * 结束了：成功留一张「发送完成」，失败留一张说法，**两张都不自己消失，人自己收**。
     *
     * <p># 成功为什么只剩一颗按钮
     *
     * <p>文件去了对面，本机没有可打开的落点，所以没有【打开文件】。留下的那颗【完成】是这张卡
     * 唯一的出口——它按下去才撤，不按就一直挂着。一张自己消失的完成提示，等于把「发没发出去」
     * 这个问题又还给了人。
     *
     * <p># 失败为什么有两颗
     *
     * <p>失败是唯一一种「人不做点什么，这件事就永远没完成」的状态，所以除了收尾，还要给一条
     * 重新来过的路：左【重试】右【完成】。
     *
     * <p># 取消为什么不在这张卡上，直接撤
     *
     * <p>2026-11-19 15:07 那一版给取消留了一张「已取消 · 保持两台设备都亮屏、隔空投送不切走，
     * 再点一次设备重试」的终态卡，实测一句话里两处错：标题和副行都在说「已取消」（副行是按下
     * 面那个兜底 {@code else} 拼出来的，兜底没给这一支留分支），而那句「再点一次设备重试」是
     * 给**故障**写的建议——人刚刚明确说了不要，叫他重试等于问他第二次。更糟的是它按失败卡的
     * 规格弹了一次 heads-up，在人刚按完的那一秒把面板顶到他脸上。
     *
     * <p>取消不需要一张要人再按一次才收得掉的墓碑卡：那件事实现在就在他手底下发生完了。撤离
     * 与接收侧同一个口径——{@link ReceiveHost.Attempt} 收一半被停下时也是 {@code drop}，
     * 理由写在那里：「一张停在中间态、也没人能再点的常驻卡，比没有更糟」。同一件事在收和发两个
     * 方向不该长得不一样。
     *
     * <p>2026-11-29：失败那一支不再画轨道，也不再留在屏上——它换成「隔空投送失败」
     * + 一句原因、5 秒自销（{@link LiveCard#failedBrief}）。「停在断开那一刻」那套规则随那张
     * 卡一起退休了：卡片不再有轨道，就没有把失败画成成功的风险。
     */
    /**
     * @param byPerson 这一趟是**人自己按取消**结束的（{@code true}），还是对面对面取消/
     *                 网络中断（{@code false}）。只有前者不该留提示卡。
     */
    public static void finished(String session, String peer, int status, String line, boolean byPerson) {
        Context context = context();
        if (context == null) {
            return;
        }
        // 这趟已经结过账了：`session` 为空说明前面某条车道已经写下了终态（拒绝、完成或取消）。
        // 后来者只是同一次发送里别的车道在关闭连接时抛出的第二个异常——它不该把一张
        // 「发送失败」盖在正确结论上。2026-11-27 真机现场：正确显示「对方拒绝」之后，
        // 紧接着又被「发送失败」覆盖。取消那一支例外：它本来就是撤卡，不需要 session。
        if (session == null && status != CANCELLED) {
            Log.i(TAG, "ignoring a late finish (status " + status + "): this send already ended");
            return;
        }
        if (status == SUCCESS) {
            settle(session, status, title(), line);
            int priorShown = shownPercent;
            long elapsed = transferStartedAt > 0
                    ? Math.max(0, SystemClock.uptimeMillis() - transferStartedAt) : 0;
            // 若此前已展示进度卡但尚未投出 100% 帧，先补一帧 100% 让轨道收满，再切到独立完成卡。
            if (priorShown >= 0 && priorShown < 100) {
                show(session, title(),
                        L10n.fmt("正在发送到「%s」", "正在傳送至「%s」", "Sending to %s", "「%s」に送信中", "'%s'(으)로 전송 중", peer),
                        100, line);
            }
            long hold = settleHoldMs(priorShown, elapsed);
            Log.i(TAG, "settling for " + hold + " ms (elapsed " + elapsed
                    + " ms, last painted frame " + priorShown
                    + "%, last heard " + lastPercent + "%)");
            // 这一趟的进度卡 id，在排程时捕获，避免下一趟开始后撤错卡。
            int progress = LiveCard.cardId();
            Runnable complete = () -> LiveCard.finishWithActions(context, progress, session, title(),
                    L10n.fmt("已发送到「%s」", "已傳送至「%s」", "Sent to %s", "「%s」に送信しました", "'%s'(으)로 전송됨", peer),
                    line, null, null);
            if (hold <= 0) {
                complete.run();
            } else {
                new Handler(Looper.getMainLooper()).postDelayed(complete, hold);
            }
            return;
        }
        if (status == CANCELLED) {
            // 2026-11-29：取消分两种，屏幕上该说的话不同。
            //
            // · **人自己按的取消**（面板格子点第二次、或卡片上那颗）—— 屏上什么都不留。
            //   那件事实现在就在他手底下发生完了，再留一张要人按一次才收得掉的卡是多此一举。
            //
            // · **对面取消**（传到一半对面按了取消，我们这边看到连接被断）—— 留一张
            //   「隔空投送已取消」，5 秒后自动消失。人什么都没做，卡片突然没了，他无法区分
            //   「对方取消了」「网络断了」「我按错了」。
            //
            // 判据是调用方传来的 {@code byPerson}：只有人自己按下去的那条路径会传 true。
            settle(null, status, null, null);
            if (byPerson) {
                LiveCard.drop(context);
            } else {
                LiveCard.announceCancelled(context, session);
            }
            return;
        }
        // 2026-11-29：**被拒绝、等不到回答都不再投卡。**
        //
        // 用户的要求是「去掉超时卡、被拒绝卡，因为发送面板会显示，可以在面板上操作」。
        // 这一条比「删掉一张卡」更本质：这两件事**都不是传输失败**，而是「对面没答应」——
        // 屏幕上的结论只有一句「没发出去」，而那台手机就在人手里，他抬头看一眼就比卡片
        // 说得准。为它弹一张占着胶囊位的卡，等于把「你去那边看看」这个动作换成「看这里」，
        // 可这里没有任何他能做的事。
        //
        // 真正的失败（连接中断、身份不符）仍然留卡：那是需要人知道「东西没到，得再来一次」
        // 的情况，而它对面可能已经进了飞行模式，抬头看也没用。
        if (status == REFUSED || status == TIMEOUT) {
            // 与取消同一口径：屏上什么都不留，面板那一行说过就够了。
            settle(null, status, null, null);
            LiveCard.drop(context);
            return;
        }
        settle(session, status, label(status), line);
        // 2026-11-29 用户规格：失败卡改成「隔空投送失败」+ 一句原因，**没有按钮，5 秒自销**。
        //
        // 原来那张卡停在断开那一刻的百分比上、挂一颗【完成】、不自己消失。三条都被否掉了：
        // ① 标题按状态码变（「对方身份不符」之类）不如一句固定的结论好扫；
        // ② 【完成】只是替人点一次「我知道了」，而重来的入口在面板上；
        // ③ 一张不会自己走的失败卡会一直占着胶囊。
        //
        // `line` 由调用方给成一句短原因（见 {@code SendActivity} 里传的 {@code message}），
        // 不是过去那一整段「该去哪改设置」的指导——那段话仍留在面板那一行。
        LiveCard.failedBrief(context, session, line);
    }

    /**
     * 记下这一次的终态。写在这里而不是让 {@link #settleCard} 自己推：那句话是
     * {@link #label} 给的、那个百分比是 {@link #lastPercent} 记的，撇开这一处再算一遍就是
     * 第二个会走样的副本。
     */
    private static void settle(String session, int status, String title, String line) {
        synchronized (LOCK) {
            settledSession = session;
            settledStatus = status;
            settledTitle = title;
            settledLine = line;
        }
    }

    /**
     * 三个进行中的相位都从这里落到卡上，**都带【取消发送】**。
     *
     * <p># 为什么连「准备中」「等待对方接受」也要给这颗按钮
     *
     * <p>人在这一档最需要的恰恰是它：发错了设备、发错了那一份文件、突然想起该先问一句——
     * 这些都是「还没开始就已经后悔」，而那时对面手机上甚至已经弹出了那张邀请卡。等到字节
     * 开始走才允许取消，等于逼人先让错误的东西真的发出去。
     *
     * <p># 它和接收侧那颗分工不同
     *
     * <p>接收侧的【取消接收】只在进度中出现，因为邀请阶段已经有【拒绝】——同一件事摆两颗
     * 按钮，人会以为它们不一样。发送侧没有那个前提：邀请在**对面**的手机上，我们这张卡上
     * 从头到尾只有这一颗。
     *
     * <p>{@code session} 为空时不挂按钮。那意味着调用方自己都不认为这是一趟可以停的发送。
     */
    private static void show(String session, String title, String headline, int percent,
                             String detail) {
        show(session, title, headline, percent,
                percent < 0 ? -1 : Math.min(LiveCard.PROGRESS_MAX, percent * 10), detail);
    }

    private static void show(String session, String title, String headline, int percent,
                             int permille, String detail) {
        Context context = context();
        if (context == null || !LiveCard.allowed(context)) {
            return;
        }
        lastPercent = percent;
        // 这一帧真的投出去了（能走到这里说明没有被节流挡掉）：记下来，收尾的等待按它算缺口。
        shownPercent = percent;
        shownPermille = permille;
        // 进度卡一律投到进度卡自己的 id 上。少了这一句，游标还停在上一趟完成卡的 id 上，
        // 这一帧进度就把那张卡覆盖成「正在发送 0%」，收尾再按同一个 id 撤一次——真机表现
        // 正是「发送完成卡只留最新那个」（2026-11-30）。
        LiveCard.useProgressCard();
        // 2026-11-29 恢复【取消发送】：面板收起之后卡片是唯一能按到的地方。
        // 面板上那个入口（点同一台设备第二次）继续保留，两者并存。
        LiveCard.progressSending(context, title, headline, meta(percent, detail), percent, permille,
                stop(context, session));
    }

    /**
     * 第三行的完整拼装：{@code 3 张照片 · 3.0 MiB / 5.0 MiB · 60%}。
     *
     * <p>分开来做是因为三个片段来源不同：件数类型来自调用方的 {@code line}，百分比来自
     * {@code percent}。拼在一处才不会再出现「文字 60%、卡上 55%」那种两处各算一遍的分歧。
     */
    private static String meta(int percent, String detail) {
        if (percent < 0) {
            return detail;
        }
        return detail + " · " + percent + "%";
    }

    /**
     * 【取消发送】那颗按钮，按下去是一条广播。
     *
     * <p># 为什么是广播而不是像【重试】那样 {@code getActivity}
     *
     * <p>【重试】必须起界面——它要做的事就是「人又点了一次那台设备」。取消正相反：人的意思
     * 是「这件事我不要了」，这时把面板推到他脸上是最不该做的反应。走广播，什么也不弹，卡片
     * 自己换一行「已取消」。
     *
     * <p># 为什么不用 {@code exported=false} 之外的任何保护
     *
     * <p>{@link SendCancel} 是 {@code exported=false} 的，能给它发广播的只有本应用自己的
     * {@code PendingIntent}。再加一层签名校验只会多一份要维护的凭据，挡不住任何真实的攻击者
     * ——能往这里发广播的人，本来就已经能在进程里干活了。
     */
    private static PendingIntent stop(Context context, String session) {
        if (session == null) {
            return null;
        }
        synchronized (LOCK) {
            if (stopping != null && session.equals(stoppingSession)) {
                return stopping;
            }
            Intent intent = new Intent(context, SendCancel.class)
                    .setAction(CANCEL)
                    .putExtra(EXTRA_SESSION, session);
            stopping = PendingIntent.getBroadcast(context, STOP_REQUEST, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            stoppingSession = session;
            return stopping;
        }
    }

    private static Context context() {
        synchronized (LOCK) {
            return app;
        }
    }



    /**
     * 通知标题上的那句话。
     *
     * <p>和 {@link #label(int)} 分开：进行中的三个相位没有状态码（它们是 1005 这一档里的
     * 三段），同一个码要说的却是三句不同的话。
     */
    public static String headline(String phase, int status) {
        switch (phase) {
            case "preparing": return L10n.tr("正在准备发送", "正在準備傳送", "Preparing to send", "送信を準備中", "전송 준비 중");
            case "waiting": return L10n.tr("等待对方接受", "等待對方接受", "Waiting for peer to accept", "相手の承認待ち", "상대방 수락 대기 중");
            case "transfer": return L10n.tr("正在发送", "正在傳送", "Sending", "送信中", "전송 중");
            default: return label(status);
        }
    }

    /** 状态码到一句话。 */
    public static String label(int status) {
        switch (status) {
            case SUCCESS: return L10n.tr("发送完成", "傳送完成", "Sent", "送信完了", "전송 완료");
            // 与 {@link SendActivity} 那行同词：1008 是 `/Ask` 被拒，人在对面手机上点了拒绝，
            // 「没有接收」读起来像「还没收到」，把已经发生的事说成了还没发生。
            case REFUSED: return L10n.tr("对方拒绝", "對方拒絕", "Declined", "相手が辞退しました", "상대방이 거절함");
            case CANCELLED: return L10n.tr("已取消", "已取消", "Cancelled", "キャンセルされました", "취소됨");
            case TIMEOUT: return L10n.tr("发送超时", "傳送逾時", "Send timed out", "送信タイムアウト", "전송 시간 초과");
            case 1013: return L10n.tr("对方空间不足", "對方空間不足", "Peer out of storage", "相手の空き容量不足", "상대방 저장 공간 부족");
            default: return L10n.tr("发送失败", "傳送失敗", "Send failed", "送信失敗", "전송 실패");
        }
    }
}
