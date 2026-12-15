package com.oshare.airdrop.receive;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.Decision;
import com.oshare.airdrop.DecisionReceiver;
import com.oshare.airdrop.ui.Explains;
import com.oshare.airdrop.FluidModule;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.Meter;
import com.oshare.airdrop.Native;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.SendActivity;
import com.oshare.airdrop.send.SendHost;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.net.Socket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 还没结束的每一次接收的登记簿，以及那颗等答案的闩。
 *
 * <p># 它为什么存在
 *
 * <p>接收这件事本身完全在协议层里：{@link Listener} 收字节，库决定答什么，文件落在磁盘
 * 上。需要人过目的只有一刻——有人要发东西——那一刻由流体云胶囊（{@link LiveCard}）或本应用
 * 自己的通知（{@link Confirmation} 与 {@link ReceiveService}）送到眼前，两条路最后都把答案
 * 落回同一个闩上。这个类就是那份登记加那颗闩：按 {@code session} 记住没结束的接收，好让
 * 卡片、通知、广播里的按钮找得到它。
 *
 * <p># 它不画，也不再说事件
 *
 * <p>2026-11-16 之前这里往互传进程推 {@code incoming_transfer}，由它照着画卡。那条路撤掉时
 * 只掐了出口（{@code emit} 变成空方法），拼事件的那几段、binder 桥那个回信地址、以及界面晚
 * 到时用来重放的 {@code snapshot} 全都留在原地——五处调用每收一次仍在拼一个 {@code JSONObject}
 * 然后扔掉，而 {@code snapshot} 一个调用者也没有。2026-11-19 把这些一并清了。
 *
 * <p>现在对外可见的状态只有两个出口，都不经过这里：卡片由 {@link LiveCard} 直接推，进度由
 * {@code Listener.Meter} 投到那张卡上。这个类只管登记与回答。
 *
 * <p># 为什么状态按 session 存在这里
 *
 * <p>「接受」最后必须落回停在 {@link Confirmation} 里等答案的那条线程，而按下去的地方在
 * 系统流体云里。中间隔着一条只能传字符串的路，两头得用同一个名字指同一件事——那就是
 * {@code session}。这个名字由这里产生，同时交给 {@link Confirmation#ask}，于是流体云上的
 * 按钮和通知上的按钮回答的是同一个闩。
 *
 * <p># 它不做什么
 *
 * <p>它不判断该不该收。该不该收是人的事，它只负责把问题送到人眼前、把答案带回来。它也不
 * 管文件落在哪儿——落点由 {@link Listener} 算出来，说给人听的是 {@code Listener.last()}。
 */
public final class ReceiveHost {

    private static final String TAG = "OPAirDrop";

    /** 有没有一条传输正在跑：iPhone 一次只推一个流，第二条要如实拒绝（见 decide）。 */
    private static final java.util.concurrent.atomic.AtomicBoolean BUSY =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 卡片上【取消接收】那颗按钮的广播。带 {@link Confirmation#EXTRA_ID}，值是 session。
     *
     * <p>它和 {@link Confirmation#ACCEPT}／{@link Confirmation#DECLINE} 走同一个接收器
     * （{@link DecisionReceiver}）：那两颗回答的是「收不收」，这一颗回答的是「收到一半还要不要
     * 继续」，但三颗按钮落在同一件事上——同一个 session 命名的同一次接收。分成两个接收器，
     * 就要在两处各写一遍「先去表里找这一条」，而找错一次就是取消掉别人的传输。
     */
    public static final String CANCEL = "com.oshare.airdrop.RECEIVE_CANCEL";

    /** 取消广播附带的通知卡片 ID，用于会话已结束时的兜底销卡。 */
    public static final String EXTRA_CARD_ID = "card_id";

    /** 保护下面这份表。{@link Attempt} 自己的字段不归它管。 */
    private static final Object LOCK = new Object();

    /**
     * 还没结束的接收，键是 session。
     *
     * <p>只用来回答指令：卡片、通知、广播里的按钮都拿着 session 来这里找那次接收。它不再
     * 「重放快照」——界面晚到时该看的是 {@link LiveCard} 自己手上那张卡，不是这里补画一遍。
     */
    private static final LinkedHashMap<String, Attempt> LIVE = new LinkedHashMap<>();

    /** session 与 id 的同一个来源：一次接收一个号，只增不减。 */
    private static final AtomicLong IDS = new AtomicLong();

    private ReceiveHost() {}

    /** 开一次接收。每个连接一个，不管这个连接最后会不会真的传东西。 */
    public static Attempt open(Context context, Socket peer) {
        long id = IDS.incrementAndGet();
        Attempt attempt = new Attempt(context, id, "airdrop-" + id, peer);
        synchronized (LOCK) {
            LIVE.put(attempt.session, attempt);
        }
        return attempt;
    }

    /**
     * 人按了接受或拒绝。送进等答案的那个闩里。
     *
     * <p>{@code from} 是「人在哪个表面上按的」：{@code "card"}（系统流体云胶囊）或
     * {@code "notification"}（本应用通知，经 {@link DecisionReceiver}）。以前这里只记
     * {@code attached}，于是无论人从哪里按，日志都写 {@code via card}——排查「卡片没
     * 画出来、人是靠兜底通知进来的」那次，这条日志正好把唯一的线索写反了。
     */
    public static boolean answer(String session, boolean accepted, String from) {
        Attempt attempt = find(session);
        if (attempt == null) {
            // 表里没有这一次接收，但通知可能还挂着：这张表在收尾时就退了，而通知要等
            // {@link Confirmation} 那边超时或回答才撤。人在这段缝里按下去，仍然该被听见——
            // 所以退到那个闩上再试一次，而不是当作「问题不存在」。
            Confirmation.answer(session, accepted);
            return false;
        }
        attempt.answer(accepted, from);
        return true;
    }

    /** 人按了取消。传到正在读字节的那条线程上，是关掉连接。 */
    public static boolean cancel(String session) {
        return cancel(null, session, 0);
    }

    /** 带上下文与卡 ID 的取消入口：即使会话已退表，也兜底撤掉对应进度卡，避免死卡残留。 */
    public static boolean cancel(Context context, String session, int cardId) {
        Attempt attempt = find(session);
        // 这一行是为了分开两种「按了取消没反应」：广播没到这里（卡片那颗按钮带的是旧
        // session），还是到了但表里已经没有这条连接。两者修法完全不同。
        Log.i(TAG, "cancel(" + session + ") -> " + (attempt != null ? "found" : "no such session"));
        if (attempt == null) {
            if (context != null) {
                if (cardId > 0) {
                    LiveCard.dropById(context, cardId);
                } else {
                    LiveCard.drop(context);
                }
            }
            return false;
        }
        attempt.cancel();
        return true;
    }

    /**
     * 「打开文件」按下去去哪儿：那一份文件的 {@code content://media/…}。
     *
     * <p>收完之后字节已经交给媒体库，本应用手上没有可共享的路径（{@code file://} 从 Android 7
     * 起不能穿过进程边界），所以能指向这份文件、又能被别的应用读到的只有这一串。多份时打开第一
     * 份——通知上的一个按钮没有"选哪一份"这一说，而人要的通常是刚发过来的那张。
     *
     * <p>这里用 {@code getActivity} 而不是 {@code getBroadcast}：通知点下去的 PendingIntent 必须
     * 落在界面上。落在广播、再由广播去起相册，平台会按「通知蹦床」拦掉这次启动——相册不打开，
     * 也不会有任何提示。落点那一层做什么，见 {@link OpenDownload}。
     */
    /**
     * 【打开相册】还是【打开文件】——由**收到的那些落在哪个目录**决定。
     *
     * <p>2026-11-29 用户的要求：
     *
     * <ul>
     *   <li>都在 {@code DCIM}（照片/视频）→【打开相册】</li>
     *   <li>都在 {@code Download}（其它格式）→【打开文件】</li>
     *   <li>两边都有（混合）→【打开相册】</li>
     * </ul>
     *
     * <p>混合时选相册，是因为**相册能把两样都列出来**（媒体库按 MIME 索引，不按目录），而
     * 「文件」应用打开一张照片只会显示成缩略图。一句话：两个入口都能到达，但相册那个更全。
     *
     * <p>判据用 {@code entry.directory} 而不是文件后缀：目录是 {@link Publish} 自己按类型
     * 决定的落点（见那里的类注释），用后缀再判一遍等于把同一条规则写两处。
     */
    /**
     * 收到的那些文件叫什么。{@link Confirmation#tallyNames} 只看后缀判类型，不需要真路径。
     */
    private static java.util.List<String> names(Publish.Result published) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (Publish.Entry entry : published.entries()) {
            out.add(entry.name == null ? "" : entry.name);
        }
        return out;
    }

    private static String openLabel(Publish.Result published) {
        boolean anyDcim = false;
        boolean anyDownload = false;
        for (Publish.Entry entry : published.entries()) {
            String dir = entry.directory == null ? "" : entry.directory;
            if (dir.contains("DCIM")) {
                anyDcim = true;
            } else if (dir.contains("Download")) {
                anyDownload = true;
            }
        }
        // 混合（anyDcim 为真时不管 anyDownload）或者纯 DCIM 都算相册；
        // 只有「一份 DCIM 都没有」才是纯文件。
        return anyDcim
                ? L10n.tr("打开相册", "開啟相簿", "Open Photos", "写真を開く", "사진 열기")
                : L10n.tr("打开文件", "開啟檔案", "Open file", "ファイルを開く", "파일 열기");
    }

    private static android.app.PendingIntent openAction(Context context, Publish.Result published) {
        for (Publish.Entry entry : published.entries()) {
            if (entry.uri == null) {
                continue;
            }
            android.content.Intent open = new android.content.Intent(context, OpenDownload.class)
                    .putExtra(OpenDownload.EXTRA_URI, entry.uri.toString())
                    .putExtra(OpenDownload.EXTRA_MIME, context.getContentResolver().getType(entry.uri))
                    .putExtra(OpenDownload.EXTRA_DIR, entry.directory);
            return android.app.PendingIntent.getActivity(context, 0x0B03, open,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                            | android.app.PendingIntent.FLAG_IMMUTABLE);
        }
        return null;
    }

    /**
     * 【打开链接】按下去要去哪儿。
     *
     * <p>{@code OpenLink} 那一层是必需的，不是顺手抽出来的。两条理由，缺一条这条路都不成立：
     *
     * <ul>
     *   <li>通知上的 PendingIntent 只允许直接落到**界面**上。落到广播或服务、再由它去起浏览器，
     *       会被平台按 {@code BAL_BLOCK} 拦掉，一点提示都没有——这就是 {@link OpenDownload}
     *       当初那一课（见它的类注释里的 {@code isPendingIntent: false}）。</li>
     *   <li>按下去还得先把这张卡收掉。撤卡只能在我们自己的代码里做，而那一刻我们要么在一个
     *       界面上，要么什么也做不了。</li>
     * </ul>
     *
     * <p>request code 与【打开文件】的 0x0B03 不同：同一个 request code 的两个 PendingIntent
     * 会互相覆盖 extras，而这两颗按钮会先后出现在同一台机器上（先收文件，再收链接）。
     *
     * <p>三条链接也只有一颗按钮：这里只交第一条。一次点击开出三个标签页不是"都打开"，是把人
     * 丢进三个他自己没选过的页面。
     */
    public static android.app.PendingIntent openLink(Context context, List<String> urls) {
        android.content.Intent open = new android.content.Intent(context, OpenLink.class)
                .putExtra(OpenLink.EXTRA_URL, urls.get(0))
                // 还有几条没开。只进日志，不进界面：卡上那句话说的是「几个链接」，而这里是
                // 「这一下开了几个」。两件事，不混。
                .putExtra(OpenLink.EXTRA_MORE, urls.size() - 1);
        return android.app.PendingIntent.getActivity(context, 0x0B05, open,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT
                        | android.app.PendingIntent.FLAG_IMMUTABLE);
    }

    private static Attempt find(String session) {
        if (session == null || session.isEmpty()) {
            return null;
        }
        synchronized (LOCK) {
            return LIVE.get(session);
        }
    }

    /**
     * 这次邀请还在等人回答没有。
     *
     * <p>兜底通知用它决定还要不要挂：有人按了、或者这次已经过期，那次邀请就从表里退掉了，
     * 而定时器可能还排着队。没有这个判据，一条已经作废的邀请会在几秒后冒出一条点不动的通知。
     */
    public static boolean pending(String session) {
        return find(session) != null;
    }

    /*
     * 这里原来有一个 {@code private static void emit(JSONObject)}，往互传进程推一条
     * {@code incoming_transfer}，由它照着画卡。
     *
     * <p>2026-11-16 15:45 起它就是个空方法体了。当时真机上出现了一件怪事：传输过程中通知栏
     * 和流体云里**同时**有一加互传自己的一条普通通知，它不属于我们，也点不动——原因是每收一次
     * 我们还在给互传发事件，它就照着画一张。出口当天下班前就掐了，拼事件的那五处却留到
     * 2026-11-19 才清掉，中间每收一次都白拼一个 {@code JSONObject} 扔进垃圾桶。
     *
     * <p>顺带说明一件容易读反的事：LSPosed 作用域**没有**跟着删。2026-11-19 换了一套实现又装
     * 回来的 {@link FluidModule} 管的是另一件事——把流体云的 {@code remindType} 从 0 抬到 11，
     * 让卡片自己摊开。它跟互传进程无关，作用域是 {@code com.android.systemui}。
     */

    private static void forget(String session) {
        synchronized (LOCK) {
            LIVE.remove(session);
        }
    }

    /**
     * 一次接收。
     *
     * <p>生命周期只有一条线：{@link #decide} 问一次，{@link #progress} 报进度，
     * {@link #delivered} 或 {@link #end} 收尾。{@code decide} 可能根本没被调用——一次探测、
     * 一次握手失败、一次读完就走的连接都不到这一步——所以 {@code announced} 之前什么都不
     * 用收尾，也不该收尾：把上一条传输的结果抹掉，比什么都不显示更糟。
     */
    public static final class Attempt {

        private final Context context;
        private final long id;
        private final String session;

        /** 这次邀请的答案，以及它是怎么来的。五个状态的关系只写在那里。 */
        private final Decision decision = new Decision();

        /**
         * 这次邀请是在云端卡上问的（{@link LiveCard}），不是本应用的通知。
         *
         * <p>一条连接一个值，在决定那一刻定下来：系统不肯提升我们时它就是假的，之后的进度与
         * 结果都走原来那条通知，不该去碰一张不存在的卡。
         */
        private volatile boolean cloud;

        /** 这条连接。人说取消时关掉它，读字节的那条线程会从这里出来。 */
        private final Socket peer;

        /** 与 Listener 共享的 1 字节回推流，防止邀请看门狗探测时吞掉对端提前发来的首字节。 */
        private volatile java.io.PushbackInputStream peerIn;
        private volatile boolean watchdogStop;

        /**
         * 进度卡上【取消接收】那颗按钮，第一次画进度时造一次。
         *
         * <p>造一次而不是每帧都造：进度卡每两百毫秒重画一次（见 {@link Listener.Meter}），
         * 而 {@code PendingIntent.getBroadcast} 是一次会走到系统进程的调用，稳定在这个对象上
         * 之后，重画就只剩一次 {@code notify}。
         */
        private PendingIntent cancelling;

        /** 对面叫什么。摘要解析出来之后才可能知道，后面几条要说的话都接着用它。 */
        private String sender = L10n.tr("Apple 设备", "Apple 裝置", "Apple device", "Apple デバイス", "Apple 기기");

        /**
         * 对面报了几份。
         *
         * <p>只要一个数：进度卡第二行那句「3 个文件」用它，而卡片此后每一帧都要说这句话，
         * 所以它得留在字段上，不能只活过一次邀请。还不知道是 0，对面没报也是 0——两种情形
         * 说的话一样，没有必要分开记。
         */
        private int offeredCount;

        /**
         * 这次邀请解析出来之后的那一份，留着给收尾用。
         *
         * <p>链接分享的收尾拿不到任何字节作凭据：那些地址只在邀请那一帧的摘要里出现过一次。
         * 不在这里留住，等 {@code serve} 返回时就已经没有地方还记得对面到底发了哪几条——
         * 而「哪一条」正是链接的全部内容。
         */
        private Confirmation.Offer offer;

        /**
         * 有没有对外说过话。没说过就不用收尾。
         *
         * <p>{@code volatile} 是给 {@link #progress} 看的：进度从 2026-11-19 起由另一条线程
         * 投递（见 {@code Listener.Meter}），那条线程要读这个标志才敢画卡。没有它，一个
         * 早先在读线程上写下的 {@code true} 可以永远不被看到，进度就永远画不出来。
         */
        private volatile boolean announced;

        /**
         * 结果已经说过了。收尾不再覆盖它。
         *
         * <p>同样是因为投递换了线程：这一位由读线程在收尾时置上，由投递线程在每一次进度
         * 之前检查。不加 {@code volatile}，一条**迟到的**进度就可能盖掉「接收完成」——
         * 屏幕上于是出现一张停在 97%、写着正在接收、再也不会动的卡。
         */
        private volatile boolean settled;

        /**
         * 最后一次说出去的进度；负数表示对端什么都没声明。
         *
         * <p>留着它是为了失败卡：一条断在中途的连接，轨道该停在她真正走到的那个数上，而不是
         * 拉满（失败画成功）也不该转圈（那是「还在动」）。见 {@link LiveCard#failed}。
         */
        private int percent = -1;

        /**
         * 邀请等待期间的看门狗线程（2026-11-30 重加，带互斥保证）。
         *
         * <p># 它解决什么
         *
         * <p>邀请卡投出后，{@link #decide} 阻塞在 {@code decision.await(24h)} 上等人按按钮
         * （用户要求卡片不自动消失），而这条线程同时就是 {@code Native.serveWatched} 的回调
         * 线程——阻塞期间没人在读这条 socket。对端在邀请阶段点取消会直接关连接，本侧要等到
         * 24 小时之后才会从 {@code await} 醒来，卡片就一直挂着。
         *
         * <p># 它为什么危险，以及这里怎么排除
         *
         * <p>2026-11-29 的第一版是裸的 {@code read()}：它和 native 的读线程**共用同一个
         * InputStream**，两个线程同时读一条流会偷字节、把流读错位。那一版上线后每次传输都在
         * 十几秒后断（`SocketException`, `last byte x ms before the break`）。
         *
         * <p>现在三条约束把它关在笼子里：
         *
         * <ol>
         *   <li>{@link #stopWatchdog} **会 join**，所以 {@code decide} 返回之前这一个线程一定
         *       已经退出——native 读 body 的时候不会再有第二个人在读；</li>
         *   <li>探针只做一次 300 ms 超时的 `read()`，而且只把三种结局当成「对端走了」：
         *       {@code read() < 0}（EOF）、reset、socket closed。**超时算活着**——邀请阶段
         *       对端本来就不发数据，静默才是正常；第一版把超时当成断开，卡片 3 秒就自己没了；</li>
         *   <li>返回前恢复原来的 {@code soTimeout}，不把 300 ms 留给后面读 body 的那条线程。</li>
         * </ol>
         *
         * <p>邀请阶段对端在等我们的回答，一个字节都不会发，所以这次探针不会吃掉任何有意义的
         * 数据。真要吃到，也只可能吃到对端在邀请阶段违规发来的字节——那本来就该被丢弃。
         */
        private Thread watchdog;

        private Attempt(Context context, long id, String session, Socket peer) {
            this.context = context;
            this.id = id;
            this.session = session;
            this.peer = peer;
        }

        public void attachInput(java.io.PushbackInputStream in) {
            this.peerIn = in;
        }

        public String session() {
            return session;
        }

        /**
         * 有没有人回答过这次邀请。见 {@link #answered}。
         *
         * <p>{@link Listener} 用它分辨「这条连接怎么断的」值不值得说：没人回答过的连接断了，
         * 是这次邀请自己过期（或者人根本没被告知），不是一次失败——尤其不能把邀请超时自己
         * 收掉连接时的 {@code ECONNABORTED} 说成「连接被系统切断，检查后台限网」。
         */
        public boolean answered() {
            return decision.answered();
        }

        /**
         * 人自己按过【取消接收】没有。
         *
         * <p>问这一句的地方只有两处，而且问的都是同一件事：**这次收尾该不该说成失败**。
         * 人按了取消之后，{@link HangUp#now} 会发 RST，读字节的那条线程从 {@code read} 里
         * 冒出来的异常与「对面走了」完全同形（{@code Socket closed} / {@code Connection
         * reset}），下游那两处失败分支分不出来——但这里分得出来，因为只有人会调
         * {@link #cancel}。所以判据不是异常长什么样，是人做过什么，与 {@link #answered}
         * 那条判据同源。
         */
        public boolean cancelled() {
            return decision.cancelled();
        }

        /**
         * 人明确说了「不」（不是超时、也不是取消传送）。
         *
         * <p>这一位要单独问，是因为它和 {@link #accepted} 不一样：{@code accepted=false} 也
         * 包含「一直没人回答」。而这两种收尾在 {@link Listener} 那里的下场相反——没人回答是
         * 安静的，人拒绝了则会被后面那句 {@code because(...)} 说成「连接被系统切断，检查后台
         * 限网」。人明明点了拒绝，屏幕上却劝他查路由器。
         */
        public boolean declined() {
            return decision.declined();
        }

        /**
         * 有人要发东西过来：说出去，然后等人回答。
         *
         * <p>会阻塞调用线程，和 {@link Confirmation#ask} 一样，因为调用它的那条线程本来就
         * 只为这一条连接服务，等的时候没有别的事该做。
         *
         * <p>问的是谁，取决于这一刻有没有人画。互传进程在的时候，问题是那张卡片；不在的
         * 时候，问题是本应用自己的通知。两条路都回到同一个闩上，所以「同时出现两个框」这个
         * 情形在这里不可能发生——不是靠判断，是靠只有一条路被走到。
         */
        /** 这条邀请的通知 id：每条一个，互不覆盖（2026-11-27）。 */
        private int inviteId() {
            return 0x0B00 + 1 + (Math.abs(session.hashCode()) % 0x60);
        }

        public boolean decide(String summary) {
            // 2026-11-27：前一条传输还在跑时**根本不弹卡**。iPhone 一次只推一个流，第二条
            // 并行连接会空等 20 秒再把正在传的那条一起掐断；而先弹卡再拒绝，用户会看到一张
            // 按钮全失效、也撤不掉的死卡（用户指出的问题）。所以在这里就如实拒绝，卡不出现。
            if (BUSY.get()) {
                Log.w(TAG, "invitation " + session
                        + " refused before the card: another transfer is still running");
                return false;
            }
            // 一次邀请一个数，卡片和通知都从这里拿：让两条路共用一个常量是上一版的做法，
            // 那是「同一个数」靠人记得；现在它们读同一行设置，是结构上的同一个数。
            long decisionMs = Confirmation.decisionTimeout(context);
            Confirmation.Offer offer = Confirmation.parse(summary, decisionMs);
            // 同一份解析结果留一份在字段上：链接收尾要用它（见 {@link #deliveredLinks}），
            // 而摘要是这条连接里唯一一次出现过那些地址的地方。
            this.offer = offer;
            sender = offer.sender;
            announced = true;
            // 先把「哪几份」记下来再画卡：卡片第一帧就该看得到件数，而不是先写一句
            // 「准备中」、等下一次刷新才对。
            offeredCount = offer.files.size();
            // 只有一条表面：流体云。互传那张卡与它的叫醒逻辑已经撤掉（2026-11-16 16:40），
            // 于是这里不再有「卡片在不在」这个中间状态——发出去就是发出去了。
            Log.i(TAG, "invitation " + session + " from " + sender
                    + " files=" + (offer.files.isEmpty() ? "none" : offer.files.size())
                    // 链接分享没有文件，但它不是「什么都没报」。过去这一行在这种情况下写
                    // `files=unreported`，读日志的人会去找一个不存在的解析失败。
                    + " links=" + offer.links);
            long askedAt = System.currentTimeMillis();
            // 问在哪：只有流体云这一条。应用级的浮窗已经撤掉（2026-11-16 15:10）——它要么
            // 抢走前台、要么把胶囊挡住，为了「更醒目」付出的代价比收益大；底部那块面板也跟着
            // 互传的卡一起撤了（2026-11-16 16:40）。系统不肯提升我们时退到本应用的抬头通知：
            // 它比互传那张卡可靠一个量级，发出去就是发出去了，没有「binder 活着但没画」这种
            // 状态（2026-11-16 13:14 撞过一次，屏幕上什么都没有，超时后按时过期）。
            // 流体云只有一张：上一张邀请还没结论时，这条用普通通知问人，不排队、不阻塞。
            cloud = LiveCard.allowed(context);
            if (cloud) {
                // 接到东西了，这张卡本该自己摊开：消息藏在胶囊里等于没送到。摊开这件事应用侧
                // 没有开关——早先那条路是靠 Xposed 模块进 SystemUI 调插件的 onExpand，代价是
                // 通知中心里看不见这张卡、点空白区域收不回去，那条广播已经撤了。现在分两种
                // 情形：启用可选的模块（FluidModule 把 remindType 抬到 11），卡片由系统自己
                // 摆开；不启用，就靠高重要性渠道 + setOnlyAlertOnce(false) 先抬头一次把人叫到，
                // 看不看得清那两个按钮交给用户点一下胶囊。
                PendingIntent yes = Confirmation.decision(context, session, true);
                PendingIntent no = Confirmation.decision(context, session, false);
                LiveCard.invite(context, inviteId(),
                        offer.title(), offer.headline(), offer.detail(), yes, no);
            }
            // 三条出口都不通的时候，别让对面等满六十秒。
            //
            // 出口只有三条：胶囊（cloud）、普通通知（Confirmation.ask）、以及正开着的界面。
            // 前两条都要 POST_NOTIFICATIONS 这条运行时权限，而新装的应用默认是关的——
            // 1.0.0 就是这么装上去的：授权为 false，系统把每一条通知静默丢弃，于是每次邀请
            // 都走满六十秒再判拒绝。人看到的是「iPhone 发了，这边没反应」，日志里写的是
            // `unanswered`；那句话在这里是假的，真相是"没有人被告知"。
            //
            // 所以这一条不是优化，是把假话改成真话：没有出口就当场说不，让对面几百毫秒内
            // 拿到 401，而不是等它自己超时。
            if (!cloud && !Notices.allowed(context) && !Listener.of(context).watched()) {
                Log.w(TAG, "invitation " + session
                        + " dropped: no surface at all (notifications off, nothing on screen)");
                end();
                return false;
            }
            boolean panel = false;
            // 「问在哪」与「卡还在不在」原来是同一个变量，而下面的 finally 会在被拒时把 cloud
            // 置回 false（那时卡片确实该撤），日志却在更后面才写——于是每一行 refused 都落成
            // `asked=nobody`。读起来像「根本没有卡片、没人被告知」，真相却是「卡片在过，人拒了」。
            // 2026-11-19 19:52:23 那一行就是这么被读错的：它被当成「流体云那一路没被选中」的
            // 证据，而那时唯一的异常只是拒绝之后卡片被撤掉了。
            //
            // 三档而不是两档：上一条 return 保证到这里至少有一条出口在，所以「没有云卡」不一定
            // 是「通知」，也可能只是界面正开着（通知权限关着的时候问的就是屏幕）。
            final String asked = cloud ? "cloud"
                    : Notices.allowed(context) ? "notice" : "screen";
            boolean wanted = false;
            startWatchdog();
            try {
                wanted = (panel || cloud) ? await(decisionMs) : Confirmation.ask(context, session, summary);
            } finally {
                // 先停看门狗再往下走：它会 join，保证 native 开始读 body 时没有第二个读者。
                stopWatchdog();
                // 云卡只在没接受时撤。接受的那条路马上会被 {@link #progress} 改写成进度，
                // 收完再由 {@link #delivered} 收尾。
                LiveCard.dropInvite(context, inviteId());
                LiveCard.releaseInvite();
                if (cloud && !wanted) {
                    LiveCard.drop(context);
                    cloud = false;
                }
            }
            // 「人说了不行」和「一直没人理」对发送端是同一个 401，对人却是两句不同的话。
            // 这一行把两者分开，也把耗时写下来——超时这个数只有在拒绝之后才看得见，
            // 而人看到的是一张很久之前就弹出来的卡片。
            Log.i(TAG, "invitation " + session
                    + " " + decision.verdict()
                    + " after " + (System.currentTimeMillis() - askedAt) + " ms"
                    // 前半句是「问在哪」，后半句是「答在哪」。它们可以不同：卡片先问、三秒后
                    // 兜底通知接手，人是从通知进来的——这正是那段兜底存在的理由，日志必须能
                    // 把它和「卡片画出来了」区分开。
                    + " asked=" + asked
                    + " answered=" + (decision.answered() && decision.from() != null
                            ? decision.from() : "nobody"));
            if (!wanted) {
                // 「人说了不行」和「一直没人理」的分别只在上一条日志里：对发送端是同一个 401，
                // 对人也一样——这张卡撤掉，不留话。要分得清就得去看那一行。
                end();
            } else {
                // 答过之后，邀请那张卡不能再挂着两个按钮：人已经按了，按钮还亮着就会有人再按
                // 一次。这一帧把它改写成「正在接收」。说的是实话——人说了收，接下来就是收；
                // 字节还没到，所以没有百分比。
                progress(0, 0);
            }
            return wanted;
        }

        /** 走到哪儿了。{@code total} 为 0 是「对端什么都没声明」，不是「零字节」。 */
        /** 已落盘的成员数 / 发送端报的成员总数（0 = 没报，见 {@link #line}）。 */
        private int membersDone;
        private int membersTotal;

        /** 卡片进度实时刷新最小节拍（50 ms ≈ 20 Hz），配合系统层限频豁免与 0 ms 渲染。 */
        private static final long CARD_EVERY_MS = 50;

        /** 中间帧触发刷新的最小千分比增量（0.1%）；慢速传输超过 {@link #STALE_REFRESH_MS} 保底刷新文字。 */
        private static final int MIN_PERMILLE_DELTA = 1;
        private static final long STALE_REFRESH_MS = 300;

        /**
         * 收完后切到终态完成卡前的短收尾窗口（保留进度卡与完成卡分离，避免不同高度卡片重叠）。
         *
         * <p>配合 FluidModule 0 ms 实时渲染，轨道在 100% 帧即刻拉满，收尾仅保留极短视觉停留。
         * 与 {@code SendHost} 保持同源同值。
         */
        private static final long FAST_TRANSFER_MS = 450;
        private static final long FAST_SETTLE_MS = 120;
        private static final long SETTLE_FLOOR_MS = 100;
        private static final long SETTLE_CEILING_MS = 220;

        /**
         * 最后一帧投出去之后等多久再换成独立的终态完成卡。
         *
         * @param shown     最后一次真正投到卡上的百分比；{@code -1} 表示尚无确定态进度帧
         * @param elapsedMs 本次传输已耗时（毫秒）
         */
        private static long settleHoldMs(int shown, long elapsedMs) {
            if (shown <= 0 || elapsedMs < FAST_TRANSFER_MS) {
                return FAST_SETTLE_MS;
            }
            int missing = Math.max(0, 100 - shown);
            long needed = SETTLE_FLOOR_MS + missing * 5L;
            return Math.min(needed, SETTLE_CEILING_MS);
        }

        private final Handler main = new Handler(Looper.getMainLooper());
        private long lastCardAt;
        private long transferStartedAt;
        private int shownPercent = -1;
        private int shownPermille = -1;

        public void progress(long done, long total) {
            progress(done, total, membersDone, membersTotal);
        }

        public void progress(long done, long total, int doneMembers, int totalMembers) {
            if (!announced || settled) {
                return;
            }
            // native 侧的约定是「成员数为 0 表示自上次报告以来没有成员完成」，不是「已收
            // 0 份」（见 `crates/airdrop/src/inbox.rs` 的 `Progress`）。每写一块都会来一次
            // 带 0 的调用，照抄就会让「已收 N/M 份」那半句在传输过程中反复消失又出现，
            // 看上去像进度在倒退。
            if (doneMembers > 0) {
                membersDone = doneMembers;
            }
            if (totalMembers > 0) {
                membersTotal = totalMembers;
            }
            // 只有「每一份都声明了大小」时 total 才是可信的分母；实况/混合场景下它只是
            // 部分值，用它算百分比会画出「100% 还在传」的假进度。不可信时 percent 留 -1，
            // 卡片只报「已收 X」。
            // total 现在由 native 侧算好：/Ask 每份都报了 size 时是那些之和，否则是
            // /Upload 的 Content-Length（线上字节总数）。两种都比「部分之和」可信，
            // 所以只要它大于 0 就能当分母（2026-11-26 修：之前按 offer.fullySized 把
            // Content-Length 也一起否了，实况于是彻底没有进度）。
            // 2026-11-29：分母不知道时的取值。**这里改了三回才改对。**
            //
            // 用户要求「接收卡一出来就显示进度条区域，而不是等卡片扩高后再显示」。
            // -1 让系统画**不确定态流动光带**，0 让系统画一条停在最左端的轨道——后者符合
            // 要求，于是第一次改成 `answered ? 0 : -1`。
            //
            // 但真机立刻暴露问题：大视频（44.8 MiB）下，iPhone 不声明总大小 → total=0，
            // 于是**无论收到多少字节，percent 永远是 0**。进度卡一直写 0%，iPhone 收不到
            // 任何有效进度反馈，判断接收端卡住，RST 掉连接。日志里的表现是「收 512 KiB
            // 就断，closed=false，Software caused connection abort」——那正是**发送方
            // 主动放弃**，不是网络问题，也不是 hans。
            //
            // 所以三个状态必须分开：
            //
            //  · total > 0 → 正常算百分比，轨道跟着走。
            //  · total == 0 且 **已经收到字节**（done > 0）→ **-1（不确定态光带）**。
            //    它告诉对面「我们在收，只是不知道总量」，iPhone 因此继续发。
            //  · total == 0 且 **一个字节都还没到** → **0**。这时轨道就该在那儿等着，
            //    满足「一出来就看见轨道」的要求。0 只适用于「还没开始」这一瞬间。
            //
            //  · 还没回答的那一帧 → 仍为 -1：那时确实不准备收任何字节。
            // 2026-11-29：**整除取整是断流的元凶。**
            //
            // 真机取证（`progress:` 日志）：
            //
            //   13:48:56.730  done=65536   total=46953324  -> 0%
            //   13:48:57.630  done=262144  total=46953324  -> 0%
            //   13:48:58.209  断，收到 256 KiB，Software caused connection abort
            //
            // 262144 / 46953324 = 0.55%，`done * 100 / total` 的长整型除法把它截成 0。
            // **整个传输过程中百分比永远停在 0**，iPhone 收不到任何前进信号，判定接收端失联，
            // 主动 RST 掉连接——日志里 `last byte 778 ms before the break` 就是它放弃的过程。
            //
            // 修复：用浮点数算，`done > 0` 时至少给 1%。这样哪怕只收到一个块，卡片也在前进。
            percent = total > 0
                    ? (done > 0
                            ? (int) Math.min(100, Math.max(1, Math.round(done * 100.0 / total)))
                            : (decision.answered() ? 0 : -1))
                    : (done > 0 ? -1 : (decision.answered() ? 0 : -1));
            int permille = total > 0
                    ? (done > 0
                            ? (int) Math.min(LiveCard.PROGRESS_MAX, Math.max(1, Math.round(done * 1000.0 / total)))
                            : (decision.answered() ? 0 : -1))
                    : (done > 0 ? -1 : (decision.answered() ? 0 : -1));
            BUSY.set(true);
            if (cloud) {
                LiveCard.useCard(inviteId());
                long now = SystemClock.uptimeMillis();
                if (transferStartedAt == 0 && percent >= 0) {
                    transferStartedAt = now;
                }
                if (permille >= 0 && permille < LiveCard.PROGRESS_MAX && shownPermille >= 0) {
                    long since = now - lastCardAt;
                    if (since < CARD_EVERY_MS) {
                        return;
                    }
                    if (permille - shownPermille < MIN_PERMILLE_DELTA && since < STALE_REFRESH_MS) {
                        return;
                    }
                }
                lastCardAt = now;
                shownPercent = percent;
                shownPermille = permille;
                String detail = line(done, total);
                int shown = percent;
                int shownPm = permille;
                int card = inviteId();
                final PendingIntent cancel = cancelAction();
                main.post(() -> {
                    if (settled || !cloud) {
                        return;
                    }
                    LiveCard.useCard(card);
                    LiveCard.progressReceiving(context,
                            L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"),
                            L10n.fmt("正在接收「%s」共享的", "正在接收「%s」分享的", "Receiving from %s", "「%s」から受信中", "'%s'(으)로부터 수신 중", sender),
                            detail, shown, shownPm, cancel);
                });
            }
        }

        /**
         * 【取消接收】那颗按钮。
         *
         * <p>request code 按 id 分：同一台机器上可能同时有两条接收在进行（两台 iPhone 一起
         * 发是真实的场景），而 {@code PendingIntent} 的 extras 只按 request code 区分——共用一个
         * 编号，第二张卡会把第一张的 session 覆盖掉，于是人按「取消」取消掉的是另一次传输。
         * 落在一个别的按钮都不用的段里（0x0C00 起），也是为了不和【接收】【拒绝】【打开文件】
         * 撞上。
         */
        private PendingIntent cancelAction() {
            if (cancelling == null) {
                Intent intent = new Intent(context, DecisionReceiver.class)
                        .setAction(CANCEL)
                        .putExtra(Confirmation.EXTRA_ID, session)
                        .putExtra(EXTRA_CARD_ID, inviteId());
                cancelling = PendingIntent.getBroadcast(context,
                        0x0C00 + (int) (id & 0x3FF), intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            }
            return cancelling;
        }

        /**
         * 卡片第二行：{@code 1 个视频 · 3 MiB / 5 MiB · 60%}。
         *
         * <p>和发送卡那句是同一个形状，因为人在这两件事上问的是同一个问题。三段各管一件事：
         * 件数说这一次是几份东西，字节数是「还剩多久」唯一能算的凭据——2.6 MB 里的百分比
         * 看不出还剩多久，而百分比放在**最后**（2026-11-29 用户要求）：系统的进度卡已经把
         * 百分比画在轨道右侧，文字里它只是收尾的那一个数，顺着「几件、多大、走到哪」读下来，
         * 最后一个才是进度。与 {@code SendHost.meta()} 的拼装顺序保持一致。
         *
         * <p>缺哪一段就不写那一段，而不是写个占位：对端没声明总数时没有分母，与其编一个
         * 「共 0 B」，不如只说「3 个文件」。三段都缺（刚接受，字节还没到）时说的是「准备中」。
         */
        private String line(long done, long total) {
            List<String> parts = new ArrayList<>(3);
            if (offeredCount > 0) {
                // 类型化件数（2026-11-26 用户规格，见 Confirmation.tally）：照片说「张」、
                // 视频说「个」、其余与混合说「份」。
                parts.add(Confirmation.tally(offer == null
                        ? java.util.Collections.emptyList() : offer.files, offeredCount));
            }
            // 连 Content-Length 都没有（chunked 分帧）时的最后一把刻度：已落盘成员数 /
            // 发送端报的件数。只在**没有字节分母**时才用——两边的计数单位并不相同
            // （分子是归档成员，分母是 /Ask 的件数，实况一个 .pvt 解出好几个成员），
            // 一起显示就会出现「已收 20/5 个」。
            if (total <= 0 && membersDone > 0 && membersTotal > 0) {
                parts.add(L10n.fmt("已收 %d/%d 份", "已收 %d/%d 個", "Received %d/%d", "%d/%d 件受信済み", "%d/%d개 수신됨", membersDone, membersTotal));
            }
            if (total > 0) {
                // 封顶到 total：对端可以多发，而一条写着「112%」的卡只会让人以为哪里坏了。
                parts.add(Explains.bytes(Math.min(done, total)) + " / " + Explains.bytes(total));
            } else if (done > 0) {
                // 总数未知（iPhone 发实况照片时 offer 不带 size、上传还走 chunked 分帧，
                // 连 /Upload 的 Content-Length 都没有——2026-11-24 实测）：没有分母就没有
                // 百分比，但「已经到了多少」是事实，写上去比一行光秃秃的「1 个文件」有用。
                parts.add(L10n.fmt("已收 %s", "已收 %s", "Received %s", "%s 受信済み", "%s 수신됨", Explains.bytes(done)));
            }
            // 百分比放最后（2026-11-29 用户要求）：与 SendHost.meta() 同序，
            // 读起来是「几件 · 多大 · 走到哪」。percent < 0（不确定态，还没字节）时不写，
            // 避免文字与轨道上的流动光带互相矛盾。
            if (percent >= 0) {
                parts.add(percent + "%");
            }
            return parts.isEmpty()
                    ? L10n.tr("准备中", "準備中", "Preparing", "準備中", "준비 중")
                    : String.join(" · ", parts);
        }

        /**
         * 网络字节已全部收完，正在把暂存文件落盘发布到公共目录。
         *
         * <p>仍挂同一颗【取消接收】按钮以保持按钮行形状不变，避免流体云撤卡重投导致轨道从 0 重播。
         */
        public void saving() {
            if (!announced || settled || !cloud) {
                return;
            }
            int card = inviteId();
            String detail = L10n.tr("正在保存…", "正在儲存…", "Saving…", "保存中…", "저장 중…");
            final PendingIntent cancel = cancelAction();
            main.post(() -> {
                if (settled || !cloud) {
                    return;
                }
                LiveCard.useCard(card);
                LiveCard.progressReceiving(context,
                        L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"),
                        L10n.fmt("正在接收「%s」共享的", "正在接收「%s」分享的", "Receiving from %s", "「%s」から受信中", "'%s'(으)로부터 수신 중", sender),
                        detail, 100, LiveCard.PROGRESS_MAX, cancel);
            });
        }

        /**
         * 收完了，文件已经在公共目录里。
         *
         * <p>卡片上只说两个数：几份、多少字节。落点不在这张卡上——它写的是「3 个文件 ·
         * 4.2 MiB」，而「存到哪儿」由 {@code Listener.summarize} 那一句给，落在首页那一行。
         * 一张卡塞不下第三个数，何况人下一步要的多半是点【打开文件】，不是读路径。
         *
         * <p>没存下的那几份不计进这里的件数：这个数指的是真的躺在磁盘上的东西，少了几份
         * 要单独说出来（同一句里的「另有 N 个没存下」）。
         */
        public void delivered(Publish.Result published) {
            // 成功的收尾走这里、不走 end()：不清这一位的话，「前一条传输中」会永远为真，
            // 之后每一张邀请都被拒绝（2026-11-27 真机：第一条成功后，第二条点了没反应）。
            BUSY.set(false);
            if (!announced || settled) {
                return;
            }
            settled = true;
            if (cloud) {
                // 收完不是结束：人还要去打开那份东西。所以这张卡不自己消失，留到人按「完成」。
                LiveCard.useCard(inviteId());
                // 2026-11-28：**先把 100% 那一帧画出来，再换终态卡**。
                //
                // 之前这里直接换，于是接收侧永远看不见满格：`progress()` 按 1 秒节流，
                // 最后一帧多半停在 96%，而终态卡不画轨道（`LiveCard.post` 里 `terminal`
                // 那一支）——人看到的是「条停在 96%，标题写着接收完成」。发送侧
                // `SendHost.finished` 早就在等一个动画时长，接收侧没有，这是收发两边
                // 对不上的那一处。
                //
                // 两步都要，缺一不可：
                // ① 先投一帧 100% 的进度卡（绕过节流），否则等多久都没有东西可等；
                // ② 等轨道从那一帧爬到 100%，再换成终态。等多久按缺口算，不写死——见
                //    `settleHoldMs`。收 5.9 MiB 的实测是最后一帧 93%，等约 630 ms 就够；
                //    而收得很快、最后一帧只到 50% 时，要等约 2 秒。
                long elapsed = transferStartedAt > 0
                        ? Math.max(0, SystemClock.uptimeMillis() - transferStartedAt) : 0;
                long hold = settleHoldMs(shownPercent, elapsed);
                percent = 100;
                shownPercent = 100;
                // 2026-11-29 三行结构：标题 / 「已接收「X」共享的」 / 「3 张照片 · 5 MiB」。
                // 件数按类型说（复用 Confirmation 的判据），不再一律「N 个文件」。
                String summary = Confirmation.tallyNames(
                        names(published), published.entries().size())
                        + " · " + Explains.bytes(published.bytes());
                // 卡 id 必须在这里捕获。`LiveCard.sCardId` 是**全局静态**的，而下面那次
                // `postDelayed` 要等 1.5 秒——这段时间里另一台 iPhone 完全可能开一次接收，
                // 把 sCardId 改掉。晚到的那次 `finishWithActions` 于是会把「接收完成」画到
                // 别人那张卡上（或者按那颗卡的 id 去撤）。捕获成 final 局部变量，它认的就是
                // 自己这一张。
                int card = inviteId();
                Runnable finish = () -> {
                    LiveCard.useCard(card);
                    LiveCard.finishWithActions(context, card, "invite-" + card,
                            L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"),
                            offer == null
                                    ? L10n.tr("已接收共享的", "已接收分享的", "Received", "受信しました", "수신됨")
                                    : offer.doneHeadline(true),
                            summary, openAction(context, published), openLabel(published));
                };
                main.post(() -> {
                    LiveCard.useCard(card);
                    // 这一帧**仍然挂那颗【取消接收】**，不是偷懒也不是忘了。
                    //
                    // `LiveCard.post` 按「按钮行」的形状决定要不要撤卡重投（`rebuilt`）。
                    // 传 null 会让形状从 stop 变成 live——那张卡就会被撤掉重投，而新通知
                    // 会把轨道**从 0 重播一遍**入场动画（2026-11-26 22:16 用户实测）。于是
                    // 这一帧 100% 不但看不到，还会变成「条突然从头开始走」。传同一颗按钮，
                    // 形状不变，就地更新，轨道从当前画到的位置补间到 100%——这正是要的。
                    // 这一帧**仍然挂着同一颗【取消接收】**：`post` 按按钮行的形状决定要不
                    // 要撤卡重投，形状一变那张卡就会被撤掉重建，轨道**从 0 重播一遍**入场
                    // 动画（2026-11-26 22:16 用户实测）。传同一颗按钮，形状不变，就地更新，
                    // 轨道从当前画到的位置补间到 100%——这正是要的。
                    LiveCard.progressReceiving(context,
                            L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"),
                            L10n.fmt("正在接收「%s」共享的", "正在接收「%s」分享的", "Receiving from %s", "「%s」から受信中", "'%s'(으)로부터 수신 중", sender),
                            summary, 100, cancelAction());
                });
                main.postDelayed(finish, hold);
                // 收完也想摊开：这张卡上【打开文件】是收尾那一步真正的按钮，而它在摊开的那一面
                // 才看得见。但摊不摊开不归应用管——应用侧没有这个开关，早先硬撬（Xposed 进
                // SystemUI 叫插件的 onExpand）会让这张卡在通知中心缺席、并且点空白区域收不
                // 回去。所以这里不补救，宁可让人点一下胶囊；要它自己开，去启用那个可选的模块。
                cloud = false;
            }
            ReceiveHost.forget(session);
        }

        /**
         * 收到的是链接，不是文件。
         *
         * <p># 为什么它得是单独一个出口
         *
         * <p>一次纯链接分享一个字节都不会 {@code /Upload}：对面只是把 {@code Items} 里那串
         * 地址报过来，问一声要不要，这边说收，事情就结束了。所以 {@link Listener#serve} 里
         * 那条「有东西落地」的收尾分支（{@code report} 非空）永远走不到它——牌面上「什么都
         * 没收到」，而实际收到的是这次分享的全部内容。
         *
         * <p>不走这里的代价是明确可见的：{@link #abandon} 看见 {@code accepted} 为真、
         * {@code settled} 为假，会把一次**成功**画成「接收失败：连接意外断开」。线是通的、
         * 邀请是收了的、对面也拿到了 200，只有这张卡在说假话。
         *
         * @return 这次是不是按链接收下并结账了。{@code false} 表示「这不是一条能结账的链接
         *         offer」（没接受、没有地址、或者早就结过账），调用方该继续走原来的收尾路径
         */
        public boolean deliveredLinks() {
            if (!announced || settled || offer == null || offer.urls.isEmpty()) {
                return false;
            }
            settled = true;
            BUSY.set(false);
            if (cloud) {
                // 和文件那一份同样的形状、同样的理由：收完不自己消失，留到人按【完成】——
                // 人拿到链接之后的下一步是打开它，而这张卡是唯一告诉他「东西在哪」的东西。
                LiveCard.useCard(inviteId());
                LiveCard.finishWithLink(context,
                        L10n.tr("接收完成", "接收完成", "Received", "受信完了", "수신 완료"),
                        linkLine(offer),
                        openLink(context, offer.urls));
                cloud = false;
            }
            ReceiveHost.forget(session);
            return true;
        }

        /**
         * 链接那张卡的第二行：{@code 1 个链接 · apps.apple.com}。
         *
         * <p>和文件那张「N 个文件 · 4.2 MiB」是同一个形状：先说几个，再说是什么。文件用
         * 字节数说「多大」，链接没有重量，能说的只有它落在哪台主机上——而这一句正好回答
         * 人能问的唯一问题：「这是不是我认识的那个站」。
         *
         * <p>主机读不出来时（自定义 scheme、对面塞了个不成形的地址）退回整条地址。少写这
         * 一段，这张卡就等于什么也没说。
         */
        private static String linkLine(Confirmation.Offer offer) {
            String first = offer.urls.get(0);
            String host = android.net.Uri.parse(first).getHost();
            return L10n.fmt("%d 个链接 · %s", "%d 個連結 · %s", "%d link(s) · %s", "%d 件のリンク · %s", "링크 %d개 · %s",
                    offer.links, host == null || host.isEmpty() ? first : host);
        }

        /**
         * 没收到，或者收到了没存下来。{@code message} 是给人看的那句话。
         *
         * <p>和其余出口唯一的区别是**不撤卡**。卡片是这次接收唯一一个一直跟在人眼前的东西
         * （页面可能根本没开着，普通通知可能因为没授通知权限而从来没出现），而撤掉它等于把
         * 「刚才那一下为什么没成」一起撤掉。
         *
         * <p>2026-11-17 那次「点发送、点接收，流体云通知自己关了」正是这么来的：连接在回话
         * 之前就被 ColorOS 的后台限网掐断，失败一路被当成「对端走掉」，卡片按常规收尾撤掉，
         * 人看到的是通知无故消失——一次**失败**被画成了一次**没有发生**。
         */
        public void failed(String message) {
            // 失败的收尾也不走 end()：不清这一位，之后每张邀请都会被当成「前一条还在跑」
            // 而拒绝——真机现象是「传输已经结束了，再来一张还是被拒」（2026-11-27）。
            BUSY.set(false);
            if (cloud) {
                // 2026-11-29 用户规格：非「对方断开传输层」的中断，卡片是
                // 「隔空投送失败」+ 一句原因，没有按钮，5 秒后自己销卡。
                //
                // 它替掉了原来那张带【完成】、停在半路百分比上的卡。两条理由：
                // · 重来的入口在对面那台手机上，这张卡上没有任何他能做的动作；
                // · 一张不会自己走的失败卡会一直占着胶囊，而它已经说完了要说的话。
                LiveCard.failedBrief(context, session, message);
                cloud = false;
            }
            settle();
        }

        /**
         * 这条连接结束了，但它没有结果可报。
         *
         * <p>只收自己说过话的那一次。一次都没说过话的连接——握手的、探测的、设置读不出来
         * 的——不该在卡片上留下任何痕迹。
         *
         * <p>「没有结果」分三种，第三种不能漏：
         *
         * <ul>
         *   <li>人自己按了取消 —— 那张卡该干脆利落地消失。
         *   <li>人还没回答，连接就没了（分享面板关了、文件发给了别的设备、这分钟里第四次
         *       重连）—— 撤卡，不留话。这是 {@code Listener.routine} 想保住的那份安静。
         *   <li>**人说了「收」，东西却没到手** —— 这是失败，而且原来走的也是撤卡那条路。
         *       走那条路的结果是：native 侧把错误吞掉、返回一个空 frame 的那些情形，Java
         *       这边一行异常都看不到，卡片照样被撤掉，人看到的还是「通知自己关了」。
         * </ul>
         *
         * <p>判据用 {@code accepted} 而不是异常类型，是因为「值不值得说」这件事跟异常长什么
         * 样无关，跟人做过什么有关：人点了接收之后，任何一个断法都是「这次没收到」。
         */
        /**
         * 起一个看门狗，每 2 秒探一次连接（见字段注释里的三条约束）。
         *
         * <p>只在「确实在等卡片回答」的那条路上启动。走 {@code Confirmation.ask} 的那条路
         * 由它自己的等待负责，不在这里挂探针。
         */
        private void startWatchdog() {
            if (watchdog != null) {
                return;
            }
            watchdogStop = false;
            Thread t = new Thread(() -> {
                while (!watchdogStop && !Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(2_000);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (watchdogStop || Thread.currentThread().isInterrupted()) {
                        return;
                    }
                    boolean dead = false;
                    boolean earlyByte = false;
                    int before = -1;
                    try {
                        before = peer.getSoTimeout();
                        peer.setSoTimeout(300);
                        java.io.PushbackInputStream in = peerIn;
                        if (in != null) {
                            int b = in.read();
                            if (b < 0) {
                                dead = true;
                            } else {
                                // 对端提前发来字节：回推给共享 PushbackInputStream，交由后续
                                // BufferedInputStream 完整读取，并退出看门狗避免重复抢读。
                                in.unread(b);
                                earlyByte = true;
                            }
                        } else {
                            dead = peer.getInputStream().read() < 0;
                        }
                    } catch (java.net.SocketTimeoutException quiet) {
                        // 邀请阶段对端不发数据：静默就是「还活着」。
                        dead = false;
                    } catch (Exception gone) {
                        // reset / broken pipe / socket closed：对端真的走了。
                        dead = true;
                    } finally {
                        if (before >= 0) {
                            try {
                                peer.setSoTimeout(before);
                            } catch (Exception ignored) {
                                // 连接已经没了，超时值也就没有意义了。
                            }
                        }
                    }
                    if (earlyByte || watchdogStop) {
                        return;
                    }
                    if (dead) {
                        Log.i(TAG, "invitation " + session
                                + " watchdog: peer closed while waiting, abandoning");
                        decision.abandon();
                        // Fallback notification path (!cloud) blocks in Confirmation.ask(), not
                        // Decision.await(), so release it too or the peer thread hangs 24 hours.
                        Confirmation.answer(session, false);
                        return;
                    }
                }
            }, "opairdrop-invite-watch");
            watchdog = t;
            t.start();
        }

        /**
         * 停掉看门狗，并**等它真的退出**。
         *
         * <p>{@code join} 是这里唯一不能省的一步：{@code interrupt()} 不能打断阻塞中的
         * socket read，只有 300 ms 的 soTimeout 能。循环等待 {@code isAlive()} 彻底结束，
         * 确保 {@code decide} 返回、native 开始读 body 之前不会再有第二个读者。
         */
        private void stopWatchdog() {
            Thread t = watchdog;
            if (t == null) {
                return;
            }
            watchdogStop = true;
            watchdog = null;
            t.interrupt();
            boolean interrupted = false;
            while (t.isAlive()) {
                try {
                    t.join(500);
                } catch (InterruptedException stopped) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        public void abandon() {
            // 2026-11-29：**已经报过结果的，不再报第二次。**
            //
            // 这条路在两条出口上都会走到：`Listener` 的 catch 先调 {@link #failed}（非 routine
            // 的异常），随后 finally 里再调这里。而下面「accepted」那一支现在会弹取消卡——
            // 于是一次真正的失败会先投「隔空投送失败」、紧接着被「隔空投送已取消」盖掉，
            // 人看到的结论正好是错的那一个（对面没有取消，是我们这边出错了）。
            //
            // `settled` 就是「结果已经说出口了」这一位，由 {@link #failed} 经 {@link #settle}
            // 置上。对面自己断开时不走 {@code failed}（那是 routine，Listener 直接 return），
            // 这一位仍然是假，取消卡照常弹——两条路各归各位。
            if (settled) {
                return;
            }
            // 三种收尾里有两种是**完全安静**的：人按取消走撤卡（{@link #end}），没人应答也
            // 走撤卡，两条都不写日志；第三种失败也只由 {@code Listener} 那边先喊一句「连接
            // 断了」。所以「这次到底是谁断的」在没有这一行的时候是查不出来的：2026-11-19
            // 21:01–21:03 连收七次，六次停在 64 / 192 / 576 KiB，卡片上什么都不留、日志里也
            // 分不出「人按了取消」和「对面走了」——而这两件事在下一步该改哪儿上，答案相反。
            Log.i(TAG, "receive " + session + " ended "
                    + decision.ending()
                    + " at " + percent + "%");
            if (decision.cancelled()) {
                // 人自己按的【取消接收】：这不是失败，是**他要的**结果。
                //
                // 过去这里先看 accepted，于是「人点了接收、传到一半按了取消」照样走
                // {@code failed("连接意外断开")}，胶囊上弹一条说对面断了的红字——因果整个
                // 说反了：对面没有断，是我们把它掐了。取消只有一个下场：撤卡，不留话。
                end();
            } else if (decision.accepted()) {
                // 人说了「收」，东西却没到手。
                //
                // 2026-11-29：**只要点了接受就显示取消提示卡**（5 秒后撤）。
                //
                // 原来这里有个「是不是在传」的判据（{@code membersDone > 0 || percent > 0}），
                // 一字节都没传就断时直接撤卡、不弹提示。但对面「点了接受又立刻取消」时，
                // 字节数可能就是 0，而人需要知道是**对面**取消了——一张凭空消失的卡
                // 和一张写着「已取消」的卡，人对这两件事的反应完全不同。与发送侧
                // {@code SendActivity} 的 {@code peerCancelledMidway} 判据保持一致：
                // 去掉「已发字节大于 0」这一条。
                Log.i(TAG, "receive cancelled by the peer after " + percent
                        + "% — 取消提示卡");
                BUSY.set(false);
                LiveCard.useCard(inviteId());
                LiveCard.announceCancelled(context, session);
                settle();
            } else {
                // 人按了取消、或者一直没人应答——在这边是同一个收尾：撤卡，不留话。过去这两者
                // 靠事件里那个 phase 分（{@code "cancelled"} / {@code "failed"}），而那条路
                // 2026-11-19 已经清了，现在能分开它们的只有上面那一行日志。
                //
                // 2026-11-29 补充：邀请阶段没操作就取消，卡片直接撤掉，不留提示。
                // 用户 2026-11-29 明确要求「邀请卡销卡处理，不弹任何提示卡」。
                end();
            }
        }

        /** 人说收，或者说不收。两个表面最后都落到这里。 */
        public void answer(boolean yes, String from) {
            decision.answer(yes, from);
            // 通知那条路可能正在等：通知按钮和卡片按钮回答的是同一件事，所以两边都叫醒。
            // 没有人在等的时候它什么也不做。
            Confirmation.answer(session, yes);
        }

        /**
         * 人说取消。
         *
         * <p>还在等人回答的时候，取消就是拒绝；已经在收的时候，取消是把连接掐掉——那条
         * 读字节的线程会从 read 里出来，走的是和对端走掉完全一样的一条路。
         *
         * <p>真正关连接那一步不在这里做，见 {@link #abort}。
         */
        public void cancel() {
            decision.cancel();
            // 先把屏幕上这张卡收掉，再去动连接。
            //
            // 昨晚那次顺序反了：写 400 之后要停一会儿（不停就是 RST，400 会跟着丢），而
            // 卡片要等读循环断开、走到 {@link #abandon} 才撤——于是「按了取消没反应，连点
            // 几次才消失」。撤卡是本地的事，与连接怎么收尾无关，先做掉。
            end();
            // 与 HangUp 里那一行配对：这一行是「广播到了、决定取消」，那一行是「RST 交给内核」。
            // 两行相减就是我们的反应时间；再和对面说失败的时刻比，才知道延迟在谁那儿。
            Log.i(TAG, "cancel requested at " + percent + "%");
            if (!decision.answered()) {
                // 人是从卡片上的取消进来的，所以来源记 card；日志里那一句要知道是谁按的。
                answer(false, "card");
                return;
            }
            abort();
        }

        /**
         * 把这条连接掐掉。**必须不在调用者线程上做**——{@link HangUp#now} 和
         * {@link HangUp#refuse} 都自己开线程，连同「那条读字节的线程怎么办」都在它们那里。
         *
         * <p>这里只留一件本地的事：{@code peer} 此刻可能还是握手前的裸 socket，也可能是
         * TLS 那一层。两种都行——两组断法在两边都成立，而取消只有一条路可走：把这条连接
         * 弄没，且用对面认得的语言。
         */
        private void abort() {
            // 已经在收（人点过接收）时走「半关+排空+干净关」：对面是苹果的**发送**实现，
            // 2026-11-24 四模式 A/B 实测它只认 FIN——任何响应字节（400/500）都会让它停在
            // 「正在发送」，RST 更是只换来静默重试。见 HangUp.refuse 的实测表。
            // 还在等人应答时走 RST —— 那一步 Rust 自己会回 401，这半条连接上没有别的语言。
            if (decision.accepted()) {
                HangUp.refuse(peer);
            } else {
                HangUp.now(peer);
            }
        }

        private void end() {
            BUSY.set(false);
            if (cloud) {
                // 没有收成就没有可留的东西：一张停在中间态、也没人能再点的常驻卡，比没有更糟。
                // 失败是唯一的例外，它走 {@link #failed}——那一句解释值得留在屏幕上几秒。
                LiveCard.releaseInvite();
                LiveCard.dropById(context, inviteId());
                cloud = false;
            }
            settle();
        }

        private void settle() {
            // 只在说过话的那一次置位：一次都没报到人眼前的连接（握手、探测、设置读不出来）
            // 没有结果可覆盖，这一位对它没有意义。
            if (announced) {
                settled = true;
            }
            // 退表是无条件的，包括一次话都没说过的连接。握手、探测、设置读不出来的那些连接
            // 在界面上不该留下任何痕迹，但它们在这张表里各占一个位置——漏收的结果是这张表
            // 只增不减，而且每一条都指向一个早就关掉的 socket。
            ReceiveHost.forget(session);
        }

        /**
         * 邀请卡上的倒计时。每秒改写一次，直到有人回答、超时、或者这次接待收尾。
         *
         * <p>用的是 {@link #decided} 当节拍器，不是另建一个"停"标志：{@code await(1s)} 返回真
         * 就说明有人答了（接受或拒绝），直接退出；返回假就是又过了一秒，接着画。超时那一下
         * 也由它自然退出——最后一帧画到 1 秒就不会再画，不会出现「还有 0 秒」挂在屏幕上。
         *
         * <p>60 秒这条上限由 {@link Confirmation#decisionTimeout} 决定，这里只负责显示它，
         * 不自己算一遍：两处各写一个数，改了一处另一处就会说谎。
         */
        private boolean await(long timeoutMs) {
            return decision.await(timeoutMs);
        }

    }
}
