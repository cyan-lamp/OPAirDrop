package com.oshare.airdrop;

import com.oshare.airdrop.net.Addresses;
import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.net.Su;
import com.oshare.airdrop.net.DeviceKind;
import com.oshare.airdrop.ui.DeviceGrid;
import com.oshare.airdrop.ui.Explains;
import com.oshare.airdrop.receive.HangUp;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.receive.LiveCard;
import com.oshare.airdrop.net.PeerNames;
import com.oshare.airdrop.net.Peers;
import com.oshare.airdrop.net.RadioSession;
import com.oshare.airdrop.ui.RealtimeBlurView;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.send.SendHost;
import com.oshare.airdrop.send.SendPanel;
import com.oshare.airdrop.send.SendPhase;
import com.oshare.airdrop.send.SendPipeline;
import com.oshare.airdrop.send.SendSession;
import com.oshare.airdrop.send.SendViews;
import com.oshare.airdrop.ui.SettingsFile;
import com.oshare.airdrop.send.ShareIntake;
import com.oshare.airdrop.net.Tuning;
import com.oshare.airdrop.ui.Ui;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocket;

/**
 * 发送面板：仿一加互传「与 iPhone 互传」那一页，形态是一块从底边上滑的玻璃。
 *
 * <p># 为什么是这一页，而不是一张列表
 *
 * <p>按下分享面板里那行「发送到 iPhone」的人，此刻已经决定要发了；他要看的是「对面在哪、
 * 我点谁」，不是一份文件清单。所以这一页照那个页面的份量分三段：**顶部**（返回 + 标题 +
 * 本设备名）、**中部**（搜索态是雷达，结果态是头像）、**底部**（说明卡）。文件信息收成标题
 * 下面一行小字。
 *
 * <p># 为什么背景要用窗口模糊，而不是自绘一块假的
 *
 * <p>主界面的导航胶囊用 {@link RealtimeBlurView} 捕获它背后的内容，因为那里两者在同一个
 * Activity 里，能拿到 {@code RenderNode}。这一页是另一个 Activity，它背后是**别人的**窗口
 * （一加互传的分享面板，或者主屏），拿不到。能拿到那个后景的只有系统：
 * {@link Window#setBackgroundBlurRadius}，Android 12 起跨窗口实时模糊。所以「同款」在这里
 * 不是同一个实现，是同一个观感——玻璃背后确实有东西在动。
 *
 * <p>代价是窗口必须透明（{@code windowIsTranslucent} + 透明窗口背景），否则系统模糊的是
 * 它自己。于是这块面板自己负责画圆角、描边与那层半透明底色：
 * {@link SendPanel.Host#sheetColor()} 保留一点透明度，让模糊透出来。
 *
 * <p># 上滑与下滑都是自己的
 *
 * <p>窗口动画在主题里换成了 0 时长（{@code @anim/none}）。上滑是第一帧之前把面板挪到屏幕
 * 下方再动画回来；下滑是 {@link SendPanel} 拦下的纵向拖动，松手按位移与速度决定回弹还是走人。
 * 平台的淡入淡出留在这里只会变成第二段动作。
 *
 * <p># 头像上那圈进度是真的
 *
 * <p>它来自 Rust 侧读文件时的计数（每 512 KiB 一次），不是定时器。四个阶段对应协议四步：
 * 连上 → 报价（对面在弹确认）→ 传字节 → 收端确认。中间那段可能停十几秒，所以说的是
 * 「等待对方接受」，而不是一个停在 0% 的进度条。
 *
 * <p># 换深浅色不重建页面
 *
 * <p>{@code configChanges} 里带 {@code uiMode}，所以系统日夜切换时这个 Activity 不会被销毁
 * 重建——那会让正在传的那一圈进度连同它的 {@link Transfer} 一起消失。改动落在
 * {@link #onConfigurationChanged}：换一张配色表，重建视图树，然后从字段里把状态重放一遍。
 * 视图只是状态的投影，状态不放在视图里。
 */
public final class SendActivity extends Activity implements Peers.Watcher, SendPanel.Host {

    /**
     * 两个超时在表里各有行：{@code client.connect_timeout_ms} 与 {@code client.read_timeout_ms}。
     *
     * <p>这里的常量是它们成为一行之前的值，也是表读不出来时的回落。读取的超时是
     * {@code SO_TIMEOUT} 的语义——「多久收不到任何字节」，不是「整次投送多久」，
     * 所以慢速大文件靠的是数据一直在流动，而不是把总数估得足够大。
     *
     * <p># 为什么是十五秒，而不是四十五秒
     *
     * <p>这里原来按 ASK-2a 那句「senders wait about 45 s」定成 45 s，理由是「接收端自己
     * 有 15 s 弹窗超时，比它短就等于没等人回答」。那个理由是错的，错在一个前提上：
     * {@code /Ask} 的 {@code 200} **不是**人点了接受之后才来的，它是「我已经问过我的主人了」
     * ——会话在那里就建好了，弹窗才开始显示。等真人在对面手机上做决定的那一段，是
     * {@code /Upload} 在等它的答复，不是 {@code /Ask}。
     *
     * <p>所以两个等待要分开给耐心：问一句 HTTP 十五秒足够（本就该是毫秒级的），
     * 人对着弹窗做决定的那段才需要长——见 {@link #UPLOAD_READ_TIMEOUT_MS}。
     * 四十多秒全压在第一个上，唯一的实际效果是把「对方不答」这件事也拖长了三倍。
     */
    private static final String TAG = "OPAirDrop";

    /** 2026-11-28：每条车道最近的 (done, whole)——实况照片拆多条车道，显示要用合计。 */
    private static final java.util.Map<Integer, long[]> sLanes =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 上一趟结束时 Rust 报的 {@code /Ask} 累计值；{@code -1} 表示本进程还没发过。
     *
     * <p>只为一个判据服务：一次点发送应当只让这个累计值加 1。加 2 就是「一次点击弹了两个窗」，
     * 而那正是不好复现的那条现象。累计值本身由 {@code crates/ffi/src/send.rs} 维护。
     */
    private static long sAskTotal = -1;

    /**
     * 上一次结算之后，有没有哪一趟是被人取消掉的。
     *
     * <p>被取消的那一趟问过人（弹过窗）、但永远不会结算，于是它那次 /Ask 会累到下一趟的
     * 差值里。这一位让结算分得清「同一趟问了两次」（bug）和「上一趟被取消」（只是按了取消）。
     */
    private static boolean sCancelledSinceReport;

    private static final int CONNECT_TIMEOUT_MS = 15_000;

    /**
     * `/Ask` 之后等对方操作：**无限**（`SO_TIMEOUT = 0`）。
     *
     * <p># 这个值是 15 秒、然后 90 秒、最后变成 0 的过程
     *
     * <p>15 秒时，屏幕上会弹一张「发送超时」的卡。那个判断错在一个前提上：`/Ask` 的 200
     * 不是人点了接受才回来的（2026-11-29 真机日志——`ready (handshake done, asking)` 之后
     * 144 ms 就是 `waiting (the person has been asked)`，而人还在看弹窗）。所以 15 秒到点
     * 死的不是「HTTP 没回应」，是「人还在考虑」。而 iPhone 那边根本不超时，它会一直等。
     *
     * <p>中间试过 90 秒，仍然是猜：凭什么人在对面犹豫一分半就该失败？
     *
     * <p># 用户 2026-11-29 给了一条更好的终止条件
     *
     * <p>「我点头像取消你就关闭这个邀请，我主动退出发送界面你也关闭这个邀请」。这句话把
     * 「什么时候放弃」从**时间**换成了**人的动作**——而人要再发一次，必然要经过这两个动作
     * 之一（面板不关、格子不点，就没有第二次发送）。所以这套等待不会无限堆积：
     * 每一个挂着的邀请，都有一个明确属于它的关闭方式。
     *
     * <p># 为什么无限等待不会把线程钉死
     *
     * <p>`SO_TIMEOUT = 0` 让 `read` 一直阻塞，而**阻塞的读在 socket 被关掉时会立刻抛异常**
     * 出来。取消走 {@link #hangUpAll()} → {@code HangUp.now(socket)}，正是关这条 socket；
     * 对方断开、进程被杀也一样。所以「无限」只对**连接仍然活着**的那些情况生效——那正是
     * 我们要等的。
     */
    private static final int ASK_READ_TIMEOUT_MS = 0;

    /**
    * 后台 {@code /Discover} 探测名字的读超时。**与发送等待无关，保持有限。**
    *
    * <p>这一处是「问对面一句话、对面立刻回答」，问一个地址不存在的设备时不该一直挂着。
    * 上面 {@link #ASK_READ_TIMEOUT_MS} 设成 0（等对方在弹窗上做决定）不能用到它这里——
    * 那两件事的本质完全不同。
    *
    * <p>它读设置表里的 `client.read_timeout_ms`，默认 15 秒，够用。
    */
    private static final int DISCOVER_READ_TIMEOUT_MS = 15_000;

    /**
     * 等「对面收完没有」的读超时。
     *
     * <p>档案已经在发了，对面手机上那个人多半正看着弹窗。这一段他犹豫多久都合法，所以
     * 放宽到九十秒——与参考实现一致。它只在这条连接上生效，从 {@link Native.Progress#SENDING}
     * 那一刻起才换上去（见 {@link #transfer}），所以不会把「对方根本不答」也一起拖成九十秒。
     */
    private static final int UPLOAD_READ_TIMEOUT_MS = 90_000;


    private Scheme S;
    private float density;
    private int lastOrientation;
    private int lastScreenWidthDp;

    /** 玻璃壳与手势。内容域留在 Activity，通过 {@link SendPanel.Host} 与它接缝。 */
    private SendPanel panel;

    /** 要发的东西。零拷贝直读（真实路径或 SAF fd）或兜底复制到独立缓存目录后进这个列表。 */
    private final List<ShareIntake.Item> files = new ArrayList<>();

    private void clearFiles() {
        for (ShareIntake.Item item : files) {
            item.closeQuietly();
        }
        files.clear();
    }
    private long totalBytes;
    private volatile boolean intakePending;
    private AtomicBoolean intakeCancel;
    private Peers.Peer queuedPeer;

    /**
     * {@link #senderId()} 算过一次之后留在这里。
     *
     * <p>整个进程一份，因为它是这台设备的身份，不是这一次投送的名字；进程重启后重新派生，
     * 但派生的输入是证书，所以下次还是这个值。
     */
    private static volatile String senderId;

    private Peers peers;

    /**
     * 蓝牙广播的开启请求码。
     *
     * <p>没有这条广播，iPhone 不会把 AirDrop 服务拉起来——我们的 mDNS 查询会一路走到
     * 无线侧、每两秒一次、帧帧合法，然后一个回包都收不到。原因和组播、和 QU 位都无关：
     * 对端的服务没开。
     */
    private static final int ASK_BLE = 0x0B1E;

    private ClipStageLayout stage;
    private TextView subtitle;

    /** 标题下一行说发了什么。重建时从它重放。 */
    private String subtitleText = L10n.tr("正在准备……", "正在準備……", "Preparing…", "準備中…", "준비 중…");

    /** 中部此刻说的话（没有设备时显示在雷达下面）。 */
    private String searching = L10n.tr("正在搜索附近设备……", "正在搜尋附近裝置……", "Searching for nearby devices…", "近くのデバイスを検索中…", "근처 기기 검색 중…");
    /** 最近一次发现到的、能连的设备。 */
    private List<Peers.Peer> found = new ArrayList<>();

    /**
     * 最近一次浏览报上来的全部对端，包含还没上屏的。
     *
     * <p>{@link #found} 是「该画的」，这一份是「见过的」。两者的差别只有一个原因：名字还没到，
     * 所以先不画（见 {@link #settle}）。真名晚到时（{@link #showRealName}）要靠这一份把那一台
     * 补上——不然它得等下一个 mDNS 报文，而那个报文可能一秒后才来。
     */
    private List<Peers.Peer> reachable = new ArrayList<>();

    /** 每台设备一句话状态，键是设备名；重扫与换主题时复用，避免文字闪一下。 */

    /**
     * 这一句要不要用告警色（红）说。
     *
     * <p>和 {@link #statuses} 分开存，而不是从文字里认出「对方拒绝」四个字：判定在这里是一次
     * 异常类型的比较（{@link RefusedException}），在渲染那边再比对文案就成了第二套判据——改一次
     * 措辞，颜色会悄悄退回蓝。换主题重建时也要能在，所以存在这张表里而不是直接写在视图上。
     */

    /** 每台设备当前的进度 [0..1]。环只认它，所以重建之后环还在原处。 */

    /** 当前这一份视图里的头像与状态字。重建时清空重填，进度更新按名字找。 */
    /**
     * 设备格的账目与绘制（评审拆分路线：DeviceGrid）。六个账本收进唯一的地方；
     * {@code realNames}/{@code probed} 不在这里——那是发现域的账，见 {@link #showRealName}。
     */
    private final DeviceGrid grid = new DeviceGrid(new DeviceGrid.Host() {
        @Override public boolean light() {
            return S.light;
        }

        @Override public int accent() {
            return S.accent;
        }

        @Override public int text() {
            return S.text;
        }

        @Override public int red() {
            return S.red;
        }

        @Override public float density() {
            return density;
        }

        @Override public String label(Peers.Peer peer) {
            return SendActivity.this.label(peer);
        }

        @Override public DeviceKind kind(Peers.Peer peer) {
            return SendActivity.this.kind(peer);
        }

        @Override public void onCellClick(Peers.Peer peer) {
            // 2026-11-29 定稿：**同一台设备点第一次开始、点第二次取消**。
            //
            // # 为什么取消回到格子上
            //
            // 2026-11-28 曾把「传输中点设备」改成只提示、不取消，理由是当时的日志显示
            // 19:40:55→19:40:59 三秒内进了两次 send()，于是判断「用户以为没反应而反复点，
            // 第二下被当成取消」。用户否认点过第二次，而且那条栈
            // （`onClick <- performClick <- performClickInternal <- run <- handleCallback`）
            // 说明点击被投递到了 Handler 而不是在触摸分发的同一栈帧里完成——**这条证据不足以
            // 断定是人手点的**。既然归因不成立，就不该保留「卡片上那颗按钮」这个替代入口：
            // 用户 2026-11-29 明确要求移除卡片上的取消，改由格子上按第二次来停。
            //
            // # 为什么要点**同一台**
            //
            // 正在给 A 发东西时点 B，人的意思更可能是「改发给它」而不是「停下这一趟」；而改目标
            // 意味着先停再发，两种解释都成立时，把它当成「停下」会让人莫名其妙地丢掉一次传输。
            // 所以只有点在正在发送的那一台上才算取消；点别的设备给一句说明。
            if (phase != SendPhase.IDLE) {
                boolean sameTarget = peer != null
                        && ((peer.name != null && peer.name.equals(liveSendPeer))
                        || (!liveSendAddress.isEmpty() && peer.address != null
                                && liveSendAddress.equals(Addresses.bare(peer.address))));
                if (sameTarget) {
                    cancelSend();
                    return;
                }
                status(peer, phase == SendPhase.CANCELLING
                        ? L10n.tr("正在停止…", "正在停止…", "Stopping…", "停止中…", "중단 중…")
                        : L10n.fmt(
                                "正在发送给「%s」，再点它一次可以取消",
                                "正在傳送給「%s」，再點它一次可以取消",
                                "Sending to %s; tap it again to cancel",
                                "「%s」に送信中。もう一度タップするとキャンセルできます",
                                "'%s'(으)로 전송 중입니다. 다시 탭하면 취소됩니다",
                                liveSendPeer));
                return;
            }
            // 点的时候回表里取一次这一台：对端可能已经被清掉又加回来了（一次广播空白就够
            // 了），而这个格子抓着的是旧对象，地址端口都可能是上一轮的。
            Peers.Peer live = current(peer.name);
            send(live != null ? live : peer);
        }
    }, NICK_DP);

    /**
     * 设备格子的名字那一行，键是 mDNS 实例名（hash）。
     *
     * <p>/Discover 回来之前只有 hash，回来之后才换成对方自己起的名字。视图重建时按 hash 找回
     * 来重填，所以这个 map 跟着视图走；真名本身另存在 {@link #realNames} 里，跨重建常在。
     */

    /** hash → 对方在 AirDrop 里设的真名。发现阶段拿不到，/Discover 应答到达后填入。 */
    private final Map<String, String> realNames = new LinkedHashMap<>();
    /**
     * 上一次替哪台设备问过名字。键是稳定地址，值是那一刻。
     *
     * <p>一次问不到不该永远不问：对面锁屏、正忙、AirDrop 刚切走时握手都会失败，而它可能十几
     * 秒后就好了。以前这里是「一个地址一次，进程内不再重试」——结果是那格子的名字要等到重新
     * 进面板（新一次会话、空表）才可能补上，中间一直写着占位。
     */
    private final Map<String, Long> probed = new LinkedHashMap<>();
    /** 已知名字的对端两次探测至少隔这么久；尚未拿到真名/证书类型的对端按 1.5 秒更快重试。 */
    private static final long NAME_RETRY_MS = 5_000;
    private static final long NAME_RETRY_UNKNOWN_MS = 1_500;

    /**
     * 一台设备凑齐地址端口之后，为了等名字最多先不上屏多久。
     *
     * <p>实机 `/Discover` 通常在 70–420 ms 返回；800 ms 覆盖绝大多数正常握手，既避免名字闪跳，
     * 又将全新/换址 iPhone 首次上屏等待从 1.5 s 压到 0.8 s。已缓存地址的熟设备仍 0 ms 秒出。
     */
    public static final long NAME_HOLD_MS = 800;

    /**
     * 「等名字的窗口到期」那一下，由 {@link #armSettle} 排出来，到点再算一次。
     *
     * <p>道理在 {@link #settle} 的注释里：这一页的重算以前完全靠报文驱动，而「放弃等名字」
     * 是一个不看报文的时刻。iPhone 锁屏、或者它只是一遍遍重复答同一个地址（那种重复只更新
     * 时刻，不算「变了」，连重画都不触发）时，没人来叫我们——那台设备就会一直停在「没上屏」。
     */
    private final Runnable settleDue = () -> {
        long now = System.currentTimeMillis();
        settle(now);
        // `/Discover` 是「服务开着吗」的唯一判据，必须周期性跑。以前它只跟着 onPeers 触发，
        // 而那一路在设备静默时会停——实测「关掉 AirDrop 要十几秒才消失」就是它停了。
        probeNames(now);
    };


    /**
     * 「先选文件」那条路的请求码。
     *
     * <p>只有从首页点进来才走它：系统分享面板那条路进来时文件已经在 intent 里，没有可选的。
     */
    private static final int PICK_FILES = 0x5E4D;

    /** 选择器已经弹出去了。它回来之前再点一次不该叠出第二个。 */
    private boolean picking;

    /**
     * 正在跑的那几条连接。
     *
     * <p>取消发送只有一条路：把这些 socket 关掉，正在读/写的线程立刻抛出来。协议里没有
     * 「收手」这种说法——对面已经在收字节，唯一的停法就是断线。所以这个字段不是为了优雅，
     * 是为了让人点了取消之后真的停。
     *
     * <p># 为什么是集合而不是一个 {@code volatile Socket}
     *
     * <p>它原来是单数，因为一次投送只有一条连接活着（{@code /Discover} 那条答完就作废，
     * {@code /Ask} 换新的那条接手）。多流并行之后同时有 N 条在跑，只关掉最后登记的那一条
     * 等于关掉其中一条、剩下 N−1 条照传——取消看着点了却没停，而这种半停最坏：屏幕说
     * 「已取消」，对面手机上还在收。
     *
     * <p>用 {@link Collections#synchronizedSet} 而不是 {@code CopyOnWriteArraySet}：写（建连、
     * 换连接）只发生在发送线程里，读（取消）只在人点那一下，两者都极少，但这个集合要在遍历
     * 时不被并发写打乱——取消是一次快照之后逐个关，不持锁关 socket。
     */
    private final Set<Socket> live = Collections.synchronizedSet(new LinkedHashSet<>());

    /** 一次发送的生命周期（评审拆分路线：取代 sending/cancelling 两个布尔）。 */
    private volatile SendPhase phase = SendPhase.IDLE;

    /**
     * 是否正卡在「已经问了对面，等它点接受」这一档。
     *
     * <p>2026-11-29：{@link #phase} 的 {@code SENDING} 同时覆盖了「等对面点接受」和
     * 「对面对面已经在传」，两段只差一个 {@link SendPipeline.Flight#moving}。但
     * {@code onDestroy} 要判断的正是「我关面板的时候，对面还没开始传——那我关掉邀请就是
     * 合理的；对面已经在传了——那我关面板不该打断它」。这个标记把那一档单列出来，
     * 不用再去翻任何一次 {@code flight}（那是每次发送的局部变量，销毁那一刻不一定还持有）。
     */
    private volatile boolean waitingForPeer;
    private volatile boolean radioTransferActive;

    /**
     * 这一趟发给谁（mDNS 实例名）。
     *
     * <p>2026-11-29：取消落回设备格子的「点第二次」之后，页面必须知道「正在发的是哪一台」——
     * 点它才算取消，点别的设备只给一句说明。空串表示当前没有传输。
     */
    private volatile String liveSendPeer = "";
    private volatile String liveSendAddress = "";
    private volatile Peers.Peer liveSendSnapshot;

    /**
     * 这一次投送的名字，卡片期间不变。
     *
     * <p>随机串而不是对端名字：同一台 iPhone 连着发两次是两件事，用名字当键会让第二次的
     * 进度接到第一次那张已经结束的卡上——那张卡的状态是终态，于是第二次看上去一直没动。
     *
     * <p>{@code volatile}：写在主线程（{@link #send}），读在卡片那条线程（取消从流体云
     * 进来），中间没有锁，靠它保证读到的是这一次的那个串。
     */
    private volatile String sendSession = "";

    /**
     * 这一页的视图已经没了，但传输可能还在跑。
     *
     * <p>它决定两件事：{@link #onDestroy} 要不要把 {@link #cardCancel} 从 {@link SendHost} 上
     * 摘下来（有传输在跑就还不能摘），以及发送线程收尾时要不要摘。写在最后一个收尾点上而不是
     * 在 {@code onDestroy} 里延时——传输可能还要跑几分钟，一个恒为真的布尔比一条定时器诚实。
     */
    private volatile boolean pageGone;
    private volatile boolean started;
    private boolean sendSessionActive;
    private boolean hotspotBlocked;
    private final HotspotState.Watcher hotspotWatcher = active -> runOnUiThread(() -> {
        if (!pageGone && !isFinishing() && !isDestroyed()) {
            syncHotspotState();
        }
    });

    /**
     * 卡片上那个「取消」落回这里。
     *
     * <p>先比 {@link #sendSession} 再比 {@link #sending}：卡片可能停在一张上一次留下的
     * 卡上（它还没走完那段收尾动画），那时点取消不该把这一次打断。两次发送对人来说听起来
     * 一样，只有那个随机串分得开。
     */
    private final SendHost.Canceller cardCancel = session -> {
        if ((phase != SendPhase.SENDING && phase != SendPhase.CANCELLING)
                || !session.equals(sendSession)) {
            return false;
        }
        cancelSend();
        return true;
    };

    /**
     * 一台设备占多宽、头像画多大。都按 dp 定，因为要拿来算「一行能放几个」。
     *
     * <p>头像比原先小了一号：这一版要的是「一眼看见身边都有谁」，而不是把某一台放大。
     */
    private static final int CELL_DP = 86;
    private static final int NICK_DP = 62;

    @Override
    protected void onCreate(Bundle state) {
        // 注意：BLE 扫描探针（BleScanProbe）已经验证完毕——它不随 AirDrop 开关变化，
        // 不能当判据，而且每秒几十行日志会把真正有用的现场冲掉（2026-11-27 下午因此
        // 丢掉了「对方拒绝却显示发送失败」的那一次全线日志）。2026-12-08 起类与
        // BLUETOOTH_SCAN 权限一并移除，需要时从 git 历史取回。
        super.onCreate(state);
        App.syncLocale(this);

        Configuration cfg = getResources().getConfiguration();
        S = schemeOf(cfg);
        density = getResources().getDisplayMetrics().density;
        lastOrientation = cfg.orientation;
        lastScreenWidthDp = cfg.screenWidthDp;
        PeerNames.load(this);

        Intent source = getIntent();
        hotspotBlocked = HotspotState.active(this);
        if (hotspotBlocked) {
            // 存在硬冲突热点（如 5G/6G 热点）：先保持透明不弹发送面板，
            // 等用户在系统级弹窗点「开启」关闭热点后再弹出发送面板；点「取消」则直接退出。
            com.oshare.airdrop.net.CoexArbiter.requestResolve(
                    this,
                    () -> {
                        if (pageGone || isFinishing() || isDestroyed()) {
                            return;
                        }
                        hotspotBlocked = false;
                        initAndShowPanel(source);
                    },
                    () -> {
                        if (!pageGone && !isFinishing()) {
                            finish();
                        }
                    });
            return;
        }
        initAndShowPanel(source);
    }

    private void initAndShowPanel(Intent source) {
        if (panel != null) {
            return;
        }
        panel = new SendPanel(this, this);
        panel.build();
        panel.show();
        panel.slideIn();

        // 这一页在人眼前的这段时间里，流体云该有（判据见 {@link SendSession}）。
        SendSession.opened();
        // STA 共存的会话因子：发送页开了。射频策略（共享/独占/恢复）由 RadioSession
        // 按开关与会话状态统一裁决，页面自己不碰射频。
        RadioSession.setSendActive(this, true);
        sendSessionActive = true;

        // 告诉卡片由谁画：不 attach 的话 SendHost 没有 Context，begin/progress/finished 全都
        // 悄悄 return——卡片一帧都不会出现，而日志里什么都没有。页面活着它就活着。
        SendHost.attach(this);
        // 卡片上那个「取消」要说回这里。装/卸在页面这一层，而不是每次发送：卡片在两次
        // 发送之间也可能是活的（终态那张还要放一段动画），那时按下去什么都不该发生。
        SendHost.register(cardCancel);
        HotspotState.addWatcher(hotspotWatcher);

        if (started && !preview()) {
            startDiscovery();
        }
        // 2026-11-29：卡片上不再有【重试】，所以这条入口连同 ACTION_RETRY 一起删掉了。
        // 重来的路在面板上：文件还选着、设备还在列表里，再点一次那一台就是新的开始。
        if (shared(source)) {
            startIntake(source);
        } else {
            // 空手来的（首页「发送文件」）：先把文件选出来，再谈发给谁。
            requestFiles();
        }
    }

    /**
     * 页面还活着的时候，又来了一条分享。
     *
     * <p>不接这一段会很难查：系统把新的 {@code SEND} 交给已经在栈顶的这一页，不会重建它，
     * 而 {@link #onCreate} 早就跑完了——于是手上还是上一次的文件，人会以为「分享没生效」。
     * 换掉文件就够了；正在跑的那次传输不动，它读的是自己那份路径列表。
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!shared(intent)) {
            return;
        }
        setIntent(intent);
        startIntake(intent);
    }

    /**
     * 这条 intent 里有没有现成的文件。
     *
     * <p>看 action 而不是看有没有 data：{@code SEND} 里附带一段文字也算有内容，而文字要在
     * {@link ShareIntake#resolve} 里才变成文件——在这里替它判空会让「只分享一句话」变成静默失败。
     */
    private static boolean shared(Intent intent) {
        return com.oshare.airdrop.send.SendIntents.isShare(intent);
    }

    private void requestFiles() {
        if (picking) {
            return;
        }
        picking = true;
        try {
            startActivityForResult(com.oshare.airdrop.send.SendIntents.pickerIntent(), PICK_FILES);
        } catch (ActivityNotFoundException none) {
            picking = false;
            Log.w(TAG, "no document picker on this device", none);
            subtitleText = L10n.tr("这台机器没有文件选择器", "此裝置沒有檔案選擇器", "No file picker on this device", "このデバイスにはファイル選択アプリがありません", "이 기기에 파일 선택기가 없습니다");
            if (subtitle != null) {
                subtitle.setText(subtitleText);
            }
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_FILES) {
            return;
        }
        picking = false;

        Intent share = com.oshare.airdrop.send.SendIntents.shareOf(result, data);
        if (share == null) {
            panel.close();
            return;
        }
        setIntent(share);
        startIntake(share);
    }


    /**
     * 页面走了。
     *
     * <p>只记「页面不在了」，不停传输：{@link SendSession} 把「页面」和「字节」分成两个布尔，
     * 正是为了这一刻——人把应用划掉时，传输该继续跑完，云也该继续在。
     *
     * <p># 取消的落点要不要一起撤
     *
     * <p>**只看有没有传输在跑**。这里原来无条件 {@code unregister}，注释说「页面销毁之后按下去
     * 只会调到一个已经没有传输可停的对象上」——那句话是错的：{@link #live} 和 {@link #cancelling}
     * 是这一页的字段，页面对象本身还活着（发送线程正握着它），socket 也还开着。撤掉注册的结果
     * 不是「按了没用」，而是**卡片上那颗【取消发送】变成一颗彻底不响的按钮**——而人把面板划走
     * 正是为了去看别的，那时能按的只剩卡片。
     *
     * <p>没有传输在跑时照旧撤掉：{@code SendHost.canceller} 是静态的，不撤就等于把一个已经
     * 销毁的页面永久留在那里。有传输在跑时留着，等这一趟自己收尾再撤——见发送线程里那两处
     * {@code pageGone} 的判断。
     */
    @Override
    protected void onDestroy() {
        HotspotState.removeWatcher(hotspotWatcher);
        // STA 共存的会话因子：发送页关了。会话是否还剩监听一个因子，由控制器自己判断。
        if (sendSessionActive) {
            RadioSession.setSendActive(this, false);
            SendSession.closed();
            sendSessionActive = false;
        }
        // 2026-11-29：**主动退出面板 = 关闭这次邀请。**
        //
        // 这是用户给的那条终止条件（面板上有它，就不需要超时了）：
        //
        //   「我主动退出发送界面你也关闭这个邀请，因为用户想要再一次发送文件必定要经过
        //    点头像取消或者关闭面板重开这一步操作。」
        //
        // 这句话是对的，而且比超时更准：等待阶段真正的问题是「对面那个弹窗最后怎么办」，
        // 而人关掉面板就是一个明确的意思——这件事我不等了。对口那个弹窗随之消失，
        // 也省得它在对面屏幕上一直挂着。
        //
        // 只在**还没开始走字节**时取消。已经在传的那一趟不能因为面板被划走就中断：
        // 上面那段注释说的正是这个——人把面板划走是为了去看别的，不是要停下传输。
        if (phase != SendPhase.IDLE && waitingForPeer) {
            Log.i(TAG, "leaving the panel while still waiting for the peer: cancelling");
            cancelSend();
        }
        if (intakeCancel != null) {
            intakeCancel.set(true);
        }
        intakePending = false;
        queuedPeer = null;
        clearFiles();
        pageGone = true;
        if (phase == SendPhase.IDLE) {
            SendHost.unregister(cardCancel);
        }
        // 评审 P1-14：销毁时把静态侧的回调摘干净（有传输在跑的那一段由 settle() 收尾时
        // 自己清，见上面那条 if）。detach 里刻意不动 replay——卡片上的【重试】要靠它。
        SendHost.detach(this);
        if (panel != null) {
            panel.destroyNow();
            panel = null;
        }
        super.onDestroy();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (preview()) {
            return;
        }
        syncHotspotState();
    }

    private void startDiscovery() {
        if (peers != null || hotspotBlocked || preview()) {
            return;
        }
        // 顺序是有意义的：先敲门，再问路。BLE 广播是 iPhone 把 AirDrop 服务拉起来的那声
        // 敲门，mDNS 查询是问路。反过来的话，第一轮查询问的是一台还没开门的设备。
        wake();
        peers = new Peers(this, this);
        peers.start();
    }

    private void stopDiscovery() {
        // 这一页要走了，别再为一个已经没人看的格子排重算。
        if (stage != null) {
            stage.removeCallbacks(settleDue);
            stage.removeCallbacks(bleRefresh);
        }
        if (peers != null) {
            peers.stop();
            peers = null;
        }
        // 人离开了这一页，就别再叫对端起床：但若接收服务仍在运行，BLE 广播由接收侧
        // 共享使用，不得在此误关（否则接收端再也叫不醒 iPhone）。
        if (!ReceiveService.running()) {
            Native.bleStop();
        }
    }

    /** 同步个人热点状态：面板尚未构建时不抢跑；面板已展示时按实时热点态启停发现。 */
    private void syncHotspotState() {
        if (panel == null) {
            return;
        }
        boolean blocked = HotspotState.active(this) && phase == SendPhase.IDLE;
        if (blocked) {
            hotspotBlocked = true;
            if (sendSessionActive) {
                RadioSession.setSendActive(this, false);
                SendSession.closed();
                sendSessionActive = false;
            }
            stopDiscovery();
            found = new ArrayList<>();
            reachable = new ArrayList<>();
            return;
        }
        hotspotBlocked = false;
        if (!sendSessionActive) {
            SendSession.opened();
            RadioSession.setSendActive(this, true);
            sendSessionActive = true;
        }
        if (started && !preview()) {
            startDiscovery();
        }
    }

    /**
     * 发那条叫醒 iPhone 的 AirDrop BLE 广播。
     *
     * <p>这一层不运任何数据，它只是让对端把 8770 端口上的服务打开。没有它，我们这边的
     * 查询会一路走到无线侧（抓包能看见，每两秒一帧，`_airdrop._tcp.local`、跳数 255、地址
     * 帧尾都对），回包一个也没有——因为对端"无线开着、服务没开"，而帧再怎么对也开不了一扇
     * 没装的门。
     *
     * <p>权限没给就先要，要到再发：{@code BLUETOOTH_ADVERTISE} 在 API 31+ 是运行时权限。
     * 用户拒绝也不拦着搜索——已经醒着的对端照样会答。
     */
    /**
     * BLE 唤醒 tag 轮换周期：
     * - 列表为空（雷达等待新设备开 AirDrop）：2 秒轮换新 3 字节随机 tag，防止 iPhone 在关闭态
     *   已对旧 `(RPA, tag)` 去重、打开 AirDrop 后白等太久才被叫醒；
     * - 列表非空：6 秒低频轮换，确保多设备场景下第二台刚开 AirDrop 的 iPhone 也能被及时叫醒；
     * - goodbye / 端口首拒连事件驱动 reknock 冷却：350 ms（合并同一轮休眠并发信号，不挡 480 ms 补敲与第二台设备）。
     */
    private static final long BLE_REFRESH_EMPTY_MS = 2_000L;
    private static final long BLE_REFRESH_ACTIVE_MS = 8_000L;
    private static final long BLE_REKNOCK_COOLDOWN_MS = 350L;
    private volatile long lastReknockAt;

    private final Runnable bleRefresh = new Runnable() {
        @Override
        public void run() {
            if (!started || hotspotBlocked || isFinishing() || isDestroyed()) {
                return;
            }
            if (phase == SendPhase.IDLE
                    && !RadioSession.isTransferring()
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                            == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                            == PackageManager.PERMISSION_GRANTED) {
                reknock(SendActivity.this);
            }
            if (stage != null) {
                long nextMs = found.isEmpty() ? BLE_REFRESH_EMPTY_MS : BLE_REFRESH_ACTIVE_MS;
                stage.postDelayed(this, nextMs);
            }
        }
    };

    private static void reknock(android.content.Context ctx) {
        Native.bleStop();
        say(Native.bleAdvertise(ctx));
    }

    @Override
    public void onPortRefused() {
        if (!started || hotspotBlocked || isFinishing() || isDestroyed()
                || phase != SendPhase.IDLE || RadioSession.isTransferring()) {
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastReknockAt < BLE_REKNOCK_COOLDOWN_MS) {
            return;
        }
        lastReknockAt = now;
        wakeQuietly();
        // 事件驱动 reknock 刚换过新 tag：把周期性 bleRefresh 往后重置，避免几百毫秒后
        // 再无意义地停/启一次 BLE 广播打断对端扫描窗口。
        LinearLayout host = stage;
        if (host != null) {
            host.post(() -> {
                if (!started || isFinishing() || isDestroyed() || stage == null) {
                    return;
                }
                stage.removeCallbacks(bleRefresh);
                long nextMs = found.isEmpty() ? BLE_REFRESH_EMPTY_MS : BLE_REFRESH_ACTIVE_MS;
                stage.postDelayed(bleRefresh, nextMs);
            });
        }
    }

    private void wake() {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_ADVERTISE,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN}, ASK_BLE);
            return;
        }
        reknock(this);
        if (stage != null) {
            stage.removeCallbacks(bleRefresh);
            stage.postDelayed(bleRefresh, found.isEmpty() ? BLE_REFRESH_EMPTY_MS : BLE_REFRESH_ACTIVE_MS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] granted, int[] state) {
        super.onRequestPermissionsResult(request, granted, state);
        if (request != ASK_BLE || hotspotBlocked) {
            return;
        }
        // 拒绝是允许的结局：这条路只是"叫醒"，不是"通信"。页面不会因此变成一张错误页。
        reknock(this);
        if (stage != null) {
            stage.removeCallbacks(bleRefresh);
            stage.postDelayed(bleRefresh, found.isEmpty() ? BLE_REFRESH_EMPTY_MS : BLE_REFRESH_ACTIVE_MS);
        }
    }

    /**
     * 把广播的现状写进日志。
     *
     * <p>句子是 Rust 写的（{@code ble::explained}），这里只落笔：状态机在那边，话也该由
     * 那边说，否则同一个原因会有两种措辞，而人只会在其中一种里找线索。
     */
    private static void say(byte[] line) {
        if (line == null) {
            Log.w("OPAirDrop", "ble: (no state line)");
            return;
        }
        String text = new String(line, java.nio.charset.StandardCharsets.UTF_8);
        if (text.startsWith("failed: ")) {
            Log.w("OPAirDrop", "ble: " + text);
        } else {
            Log.i("OPAirDrop", "ble: " + text);
        }
    }

    /**
     * 调试用：{@code am start … -e preview 5} 时拿假设备把版式演出来，不真的搜索。
     *
     * <p>真机上凑不齐那么多台对端，而「一行放几个、在第几个折行、长名字会不会顶出格子」只有看着
     * 截图才改得动。只在 debug 包里认这个参数；release 包里这段是死的。
     */
    private boolean preview() {
        if (!BuildConfig.DEBUG) {
            return false;
        }
        int count = getIntent().getIntExtra("preview", 0);
        if (count <= 0) {
            return false;
        }
        // 名字故意长短不一：一格 86dp，装不下就该被省略号截掉，而不是把旁边那台挤走。
        // 前五个按名字与机型分别归成 iPhone / iPad / MacBook / iMac / 其他，五种图标一屏看全。
        String[] names = {"张三的 iPhone 15 Pro", "iPad Air", "MacBook Pro", "iMac", "林子"};
        String[] models = {"iPhone17,1", "iPad14,8", "Mac15,6", "iMac21,1", ""};
        long now = System.currentTimeMillis();
        List<Peers.Peer> fake = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Peers.Peer peer = new Peers.Peer("preview-" + i);
            peer.host = "fake" + i + ".local";
            peer.address = "fe80::" + (i + 1);
            peer.port = 8770;
            peer.model = models[i % models.length];
            peer.seenAt = now;
            peer.portAt = now;
            peer.readyAt = now;
            realNames.put(peer.name, names[i % names.length]);
            fake.add(peer);
        }
        stage.postDelayed(() -> {
            reachable = fake;
            found = fake;
            renderStage();
        }, 400);
        return true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        stopDiscovery();
        // 息屏或退到后台且无进行中传输时立即释放发送会话占位，避免阻止 AWDL 息屏休眠。
        if (sendSessionActive && phase == SendPhase.IDLE) {
            RadioSession.setSendActive(this, false);
            SendSession.closed();
            sendSessionActive = false;
        }
    }

    /**
     * 日夜切换：不重建 Activity，只换一张表再重画。
     *
     * <p>这里**不能**调 {@code recreate()}：那一瞬间正在传的那条线程还握着一个已经没人看的
     * 视图，进度会停住，而文件还在传——界面与事实分成两半。重画视图树没有这个问题，
     * 因为进度存在 {@link DeviceGrid} 里，视图只是把它画出来。
     */
    @Override
    public void onConfigurationChanged(Configuration next) {
        super.onConfigurationChanged(next);
        // 密度与布局指标缓存在这里刷新：manifest 声明了 configChanges="density|orientation|screenSize|screenLayout"，
        // 改字体/显示大小或旋转不会重建 Activity——缓存不刷新的话，之后的 dp() 与布局都按旧指标算。
        float nextDensity = getResources().getDisplayMetrics().density;
        boolean layoutChanged = Math.abs(nextDensity - density) > 0.001f
                || next.orientation != lastOrientation
                || next.screenWidthDp != lastScreenWidthDp;
        density = nextDensity;
        lastOrientation = next.orientation;
        lastScreenWidthDp = next.screenWidthDp;
        Scheme fresh = schemeOf(next);
        boolean themeChanged = fresh.light != S.light;
        if (!themeChanged && !layoutChanged) {
            return;
        }
        S = fresh;
        if (panel != null) {
            panel.refreshTheme();
            rebuild();
        }
    }

    // ------------------------------------------------------------------ 面板宿主（SendPanel 的读口）

    @Override public float density() {
        return density;
    }

    @Override public boolean light() {
        return S.light;
    }

    @Override public int sheetColor() {
        return S.bg;
    }

    @Override public int glassTint() {
        return (S.bg & 0x00FFFFFF) | 0xD0000000;
    }

    @Override public void radarWake() {
        if (radarView != null) {
            radarView.wake();
        }
    }

    @Override public void onShellReady() {
        rebuild();
    }

    @Override public void onPanelClosed() {
        finish();
    }

    /** 把内容整棵重建。配置变更、以及第一次搭骨架时都走这里。 */
    private void rebuild() {
        FrameLayout content = panel.contentView();
        if (content == null) {
            return;
        }
        content.removeAllViews();
        grid.clearViews();

        // 底层：设备显示区（向上延伸至顶栏后方，clipToPadding=false）+ 底部说明卡
        LinearLayout bodyCol = new LinearLayout(this);
        bodyCol.setOrientation(LinearLayout.VERTICAL);
        bodyCol.setPadding(dp(20), 0, dp(20), 0);
        bodyCol.setClipChildren(false);
        bodyCol.setClipToPadding(false);

        stage = new ClipStageLayout(this);
        stage.setOrientation(LinearLayout.VERTICAL);
        // 设备列表从左上角排起，所以这一层不能被居中；空态的雷达自己带居中。
        stage.setGravity(Gravity.TOP);
        stage.setClipChildren(false);
        stage.setClipToPadding(false);
        bodyCol.addView(stage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View bottom = bottomCard();
        bodyCol.addView(bottom);

        content.addView(bodyCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 中层：分隔线上方的透明 GPU 实时模糊层（RenderNode + TileMode.DECAL）。
        // 平时完全透明不绘制任何底色/矩形阴影；仅在显示设备且上滑设备显示区时，
        // 对穿入分隔线上方的设备图标与文字单独做同帧全分辨率 GPU 高斯模糊并平滑淡入/淡出。
        TopDeviceBlurView veil = new TopDeviceBlurView(this, stage, dp(20));
        topFrostVeil = veil;
        content.addView(veil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));

        // 顶层：返回按钮 + 标题文字（隔空投送 / 本设备）+ 分隔线，始终保持清晰不被遮罩模糊
        LinearLayout headerOverlay = new LinearLayout(this);
        headerOverlay.setOrientation(LinearLayout.VERTICAL);
        headerOverlay.setPadding(dp(20), 0, dp(20), 0);
        headerOverlay.setClipChildren(false);
        headerOverlay.setClipToPadding(false);
        headerOverlay.addView(topBar());
        View divider = headerDivider();
        headerOverlay.addView(divider);
        content.addView(headerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        Runnable syncHeaderMetrics = () -> {
            int headerH = headerOverlay.getHeight();
            int dividerBottom = divider.getBottom();
            if (headerH <= 0 || dividerBottom <= 0) {
                return;
            }
            headerHeightPx = headerH;
            applyStageHeaderInset();
            // 遮罩底缘严格对齐分隔线底部（不含 divider.bottomMargin），绝不向下溢出。
            syncSendTopFrostVeil(content, dividerBottom);
        };
        headerOverlay.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> syncHeaderMetrics.run());
        content.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> syncHeaderMetrics.run());

        // 拖动面板时只将文字/分隔线/舞台/底部卡片提升为硬件层，保持返回按钮与顶部模糊遮罩在主渲染通道中，
        // 避免 OplusViewBackgroundRenderEffect 进入离屏 FBO 后在下滑过程中变灰。
        panel.setLayerTargets(topTitles, divider, stage, bottom);
        panel.setFixedBottomCard(bottom);

        renderStage();
        // 上面换了 stage，旧 stage 上排着的那次「等名字到期」跟着一起没了（回调挂在视图上），
        // 不在这儿重排，那几台正在等名字的设备就要等到下一条 mDNS 才知道该上屏了。
        armSettle(System.currentTimeMillis());
    }

    private void syncSendTopFrostVeil(FrameLayout content, int dividerBottom) {
        if (topFrostVeil == null || dividerBottom <= 0) {
            return;
        }
        int padTop = content.getPaddingTop();
        // 严格覆盖面板顶部到分隔线底缘，下缘与分隔线完全一致不向下溢出；
        // 同时让 stage 清晰层在分隔线处裁剪，避免未模糊文字穿透到遮罩区。
        int veilH = padTop + dividerBottom;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) topFrostVeil.getLayoutParams();
        if (lp.height != veilH || lp.topMargin != -padTop) {
            lp.height = veilH;
            lp.topMargin = -padTop;
            topFrostVeil.setLayoutParams(lp);
        }
        topFrostVeil.setSourceOffsetY(padTop);
        if (stage != null) {
            stage.setTopClipY(dividerBottom);
        }
    }

    private void updateTopFrostVeil(float travelPx) {
        if (topFrostVeil == null) {
            return;
        }
        if (found.isEmpty() || travelPx <= 0.5f) {
            topFrostVeil.setStrength(0f);
            return;
        }
        float fadeSpan = Math.max(1f, dp(20));
        float strength = Math.min(1f, Math.max(0f, travelPx / fadeSpan));
        topFrostVeil.setStrength(strength);
    }


    /**
     * 此刻屏上那个雷达。空态才有，设备列表一出来就没有了。
     *
     * <p>留一个引用是为了「叫醒」这条唯一的路：{@link SendPanel} 停下它之后，能把帧循环挂回去的
     * 只有发起停下的那个人，而它手上只有这个字段（见 {@link #radarWake()}）。
     */
    private SendViews.Radar radarView;
    /** 标题下方「本设备：……」那一行，异步拿到一加互传账号昵称后原位刷新。 */
    private TextView selfLine;
    /** 顶栏标题容器（拖动时单独提升为硬件层，避开左侧原生玻璃返回键）。 */
    private View topTitles;
    /** 分隔线上方的透明 GPU 实时模糊层（仅对穿入顶栏的设备图标/文字做模糊，无底色无矩形阴影）。 */
    private TopDeviceBlurView topFrostVeil;
    /** 顶栏 + 分隔线实测高度，用于给设备滚动区与雷达区设置顶部内边距。 */
    private int headerHeightPx;

    private void applyStageHeaderInset() {
        if (stage == null || stage.getChildCount() == 0) {
            return;
        }
        View child = stage.getChildAt(0);
        int topInset = headerHeightPx;
        if (child instanceof RubberScrollView) {
            int targetTop = topInset + dp(8);
            if (child.getPaddingTop() != targetTop) {
                child.setPadding(0, targetTop, 0, dp(8));
            }
        } else if (child.getPaddingTop() != topInset) {
            child.setPadding(0, topInset, 0, 0);
        }
    }
    /** 进程内缓存的一加互传账号展示名（与 OShare share_config.xml key_account 一致）。 */
    private static volatile String cachedOshareAccount;
    private static final java.util.concurrent.atomic.AtomicBoolean loadingOshareAccount =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // ------------------------------------------------------------------ 顶部

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, dp(14), 0, dp(10));
        bar.setClipChildren(false);
        bar.setClipToPadding(false);

        // 返回键：完整复刻 ColorOS 17 相册 COUIToolbar 圆形返回按钮的原生背景模糊、双层混合、
        // TYPE_FRAMEWORK_CIRCLE_1 边光内阴影、焦散外阴影与光源几何。
        int backSize = dp(44);
        FrameLayout back = new FrameLayout(this);
        com.oshare.airdrop.ui.GlassDialog.applyGalleryBackButton(back, backSize / 2f, S.light);
        android.widget.ImageView arrow = new android.widget.ImageView(this);
        arrow.setImageResource(R.drawable.ic_back);
        // 用文字色给箭头上色，深浅色主题都跟得上；写死白色在浅色下会看不见。
        arrow.setColorFilter(S.text);
        arrow.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        back.addView(arrow, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
        back.setClickable(true);
        back.setFocusable(true);
        back.setContentDescription(L10n.tr("返回", "返回", "Back", "戻る", "뒤로"));
        back.setOnClickListener(view -> panel.close());
        com.oshare.airdrop.ui.GlassDialog.attachTouchMotion(back);
        bar.addView(back, new LinearLayout.LayoutParams(backSize, backSize));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(14), 0, 0, 0);
        topTitles = titles;

        TextView title = new TextView(this);
        title.setText(L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop"));
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(S.text);
        titles.addView(title);

        TextView self = new TextView(this);
        self.setTextSize(12.5f);
        self.setTextColor(S.light ? 0xFF2B2D30 : 0xFFE6E6E6);
        self.setPadding(0, dp(3), 0, 0);
        self.setText(selfSubtitle());
        selfLine = self;
        titles.addView(self);
        refreshOshareAccount();

        bar.addView(titles);
        return bar;
    }

    /** 标题栏与设备区域之间的细分隔线：左右与 column 内边距（返回键左缘）对齐且对称。 */
    private View headerDivider() {
        View line = new View(this);
        line.setBackgroundColor(S.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                Math.max(1, Math.round(density * 0.6f)));
        lp.bottomMargin = dp(4);
        line.setLayoutParams(lp);
        return line;
    }

    // ------------------------------------------------------------------ 中部

    /** 按当前状态（搜索 / 有设备）重画中部。 */
    private void renderStage() {
        if (stage == null) {
            return;
        }
        int prevScrollY = 0;
        if (stage.getChildCount() == 1 && stage.getChildAt(0) instanceof ScrollView existing) {
            prevScrollY = existing.getScrollY();
        }
        stage.removeAllViews();
        // 上一帧的雷达已经随 removeAllViews 脱离窗口，它的帧循环由 onDetachedFromWindow 停掉；
        // 这里把引用也放掉，免得还回去的时候叫醒一个不在屏上的。
        radarView = null;
        grid.clearViews();

        if (found.isEmpty()) {
            panel.setDeviceScrollView(null);
            updateTopFrostVeil(0f);
            // 空态自己居中：外面这一层已经改成顶部对齐，留给设备列表从左上角排。
            LinearLayout middle = new LinearLayout(this);
            middle.setOrientation(LinearLayout.VERTICAL);
            middle.setGravity(Gravity.CENTER);

            SendViews.Radar radar = new SendViews.Radar(this, S.accent, S.light, density);
            radarView = radar;
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(180), dp(180));
            size.gravity = Gravity.CENTER_HORIZONTAL;
            middle.addView(radar, size);

            TextView hint = new TextView(this);
            hint.setText(searching);
            hint.setTextSize(14);
            // 浅色玻璃背后常是亮而杂的壁纸，次级灰（#5F6368）压上去发虚；浅色改用更深的墨灰并加中等字重。
            hint.setTextColor(S.light ? 0xFF2E3136 : S.textDim);
            hint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            hint.setGravity(Gravity.CENTER);
            hint.setPadding(0, dp(20), 0, 0);
            middle.addView(hint);

            stage.addView(middle, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            applyStageHeaderInset();
            return;
        }

        // 从文件信息下面那行的左上角开始，向右排，排满一行折到下一行。行首对齐，不整行居中。
        //
        // 这条对齐规则是数出来的，不是审美：格子宽度取「整行平分」，即 320dp 可用宽度分三格，
        // 每格 106dp。于是
        //   一台   —— 第一格，靠左；
        //   两台   —— 第二台的中心正好落在屏幕中线上（20dp + 一格半 = 屏宽一半）；
        //   三台   —— 第一台与第三台到中线的距离相等，互为镜像。
        // 如果改整行居中，两台时整行会整体右移半格，第二台就离开中线了——那是不对的。
        //
        // 用平分而不是死板的 86dp：三台 86dp 塞进 320dp，右边会空出小半屏，看着像没排完。
        int span = getResources().getDisplayMetrics().widthPixels - dp(40);
        int columns = Math.max(1, span / dp(CELL_DP));
        int cellW = span / columns;
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setGravity(Gravity.START);
        rows.setClipChildren(false);
        rows.setClipToPadding(false);
        LinearLayout row = null;
        for (int i = 0; i < found.size(); i++) {
            if (i % columns == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                // 顶对齐：名字有的占一行有的占两行，居中会让同一行的头像高低错开。
                row.setGravity(Gravity.TOP);
                row.setClipChildren(false);
                row.setClipToPadding(false);
                rows.addView(row, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            row.addView(grid.cell(this, found.get(i)), new LinearLayout.LayoutParams(
                    cellW, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        // 设备可能比这一屏多（一间办公室里同时开着十几台）。支持正常滚动与 iOS 柔性无畸变上拉回弹，
        // 列表刷新时保留滚动位置，并将有效上滑位移实时同步给顶部渐隐模糊遮罩。
        RubberScrollView scroller = new RubberScrollView(this, rows, this::updateTopFrostVeil);
        scroller.setVerticalScrollBarEnabled(true);
        scroller.setScrollbarFadingEnabled(true);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setClipChildren(false);
        scroller.setClipToPadding(false);
        // 顶部留白 = 顶栏高度 + 8dp：保持与分隔线视觉间距不变，且滚动/弹性上拉时图标能穿过分隔线滑入模糊遮罩下方。
        scroller.setPadding(0, headerHeightPx + dp(8), 0, dp(8));
        scroller.addView(rows, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        stage.addView(scroller, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
        applyStageHeaderInset();
        panel.setDeviceScrollView(scroller);
        if (prevScrollY > 0) {
            final int restoreY = prevScrollY;
            scroller.post(() -> {
                scroller.scrollTo(0, restoreY);
                updateTopFrostVeil(restoreY);
            });
        } else {
            updateTopFrostVeil(0f);
        }
    }

    /**
     * 可在分隔线处裁剪清晰绘制的舞台容器：正常绘制时只显示分隔线以下清晰内容；
     * 当 {@link TopDeviceBlurView} 录制顶部模糊层时临时放开裁剪，让穿入分隔线上方的设备被 GPU 模糊。
     */
    private static final class ClipStageLayout extends LinearLayout {
        private int topClipY;
        boolean bypassTopClip;

        ClipStageLayout(android.content.Context context) {
            super(context);
        }

        void setTopClipY(int y) {
            if (topClipY != y) {
                topClipY = y;
                invalidate();
            }
        }

        @Override
        protected void dispatchDraw(android.graphics.Canvas canvas) {
            if (!bypassTopClip && topClipY > 0) {
                int save = canvas.save();
                canvas.clipRect(0, topClipY, getWidth(), getHeight());
                super.dispatchDraw(canvas);
                canvas.restoreToCount(save);
                return;
            }
            super.dispatchDraw(canvas);
        }
    }

    /**
     * 分隔线上方的透明 GPU 模糊遮罩：使用全分辨率 {@link android.graphics.RenderNode} +
     * {@code RenderEffect.createBlurEffect(..., Shader.TileMode.DECAL)} 仅模糊进入顶栏的设备元素，
     * 空白区域完全透明（零灰底、零黑影、零文字抖动），随设备区上滑淡入、回弹归位淡出。
     */
    private static final class TopDeviceBlurView extends View {
        private final ClipStageLayout source;
        private final int sourceOffsetX;
        private int sourceOffsetY;
        private float strength;
        private float lastRadius = -1f;
        private final android.graphics.RenderNode blurNode =
                new android.graphics.RenderNode("SendTopDeviceBlur");

        TopDeviceBlurView(android.content.Context context, ClipStageLayout source, int sourceOffsetX) {
            super(context);
            this.source = source;
            this.sourceOffsetX = sourceOffsetX;
            setWillNotDraw(false);
        }

        void setSourceOffsetY(int offsetY) {
            if (sourceOffsetY != offsetY) {
                sourceOffsetY = offsetY;
                invalidate();
            }
        }

        void setStrength(float value) {
            float clamped = Math.min(1f, Math.max(0f, value));
            boolean changed = Math.abs(clamped - strength) > 0.002f;
            strength = clamped;
            if (changed || strength > 0f) {
                invalidate();
            }
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            if (strength <= 0.005f || source == null || !canvas.isHardwareAccelerated()) {
                return;
            }
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float density = getResources().getDisplayMetrics().density;
            float radius = Math.max(1f, (8.0f * density) * strength);
            if (android.os.Build.VERSION.SDK_INT >= 31 && Math.abs(radius - lastRadius) >= 0.4f) {
                lastRadius = radius;
                blurNode.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(
                        radius, radius, android.graphics.Shader.TileMode.DECAL));
            }
            blurNode.setPosition(0, 0, w, h);
            blurNode.setAlpha(strength * 0.88f);
            android.graphics.RecordingCanvas rc = blurNode.beginRecording(w, h);
            rc.save();
            rc.translate(sourceOffsetX, sourceOffsetY);
            source.bypassTopClip = true;
            try {
                source.draw(rc);
            } finally {
                source.bypassTopClip = false;
            }
            rc.restore();
            blurNode.endRecording();

            int save = canvas.save();
            canvas.clipRect(0, 0, w, h);
            canvas.drawRenderNode(blurNode);
            canvas.restoreToCount(save);
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                blurNode.setRenderEffect(null);
            }
            blurNode.discardDisplayList();
            lastRadius = -1f;
        }
    }

    /**
     * 设备显示区滚动容器：禁用 Android 拉伸畸变，在内容未满屏或滚至底部继续上滑时
     * 以底部为锚点执行 iOS 风格柔性阻尼上移（纯平移、无畸变）与平滑弹簧回弹。
     */
    private static final class RubberScrollView extends ScrollView {
        interface TravelListener {
            void onTravel(float totalUpwardPx);
        }

        private final View innerContent;
        private final TravelListener listener;
        private final int slop;
        private float downRawX;
        private float downRawY;
        private float pullStartRawY;
        private boolean pulling;
        private float overscrollPx;
        private boolean hardwareLayer;
        private android.animation.ValueAnimator springAnim;

        RubberScrollView(android.content.Context context, View innerContent, TravelListener listener) {
            super(context);
            this.innerContent = innerContent;
            this.listener = listener;
            this.slop = android.view.ViewConfiguration.get(context).getScaledTouchSlop();
        }

        @Override
        protected void onScrollChanged(int l, int t, int oldl, int oldt) {
            super.onScrollChanged(l, t, oldl, oldt);
            notifyTravel();
        }

        private void setContentHardwareLayer(boolean on) {
            if (hardwareLayer == on) {
                return;
            }
            hardwareLayer = on;
            innerContent.setLayerType(on ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE, null);
        }

        private void cancelSpring() {
            if (springAnim != null) {
                springAnim.cancel();
                springAnim = null;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            cancelSpring();
        }

        private void setOverscroll(float px) {
            overscrollPx = Math.max(0f, px);
            if (overscrollPx > 0f) {
                setContentHardwareLayer(true);
            }
            // 硬件层纹理平滑平移，配合同帧 RealtimeBlurView 抓取，避免文字穿过遮罩时的抖动。
            innerContent.setTranslationY(-overscrollPx);
            if (overscrollPx == 0f && !pulling && springAnim == null) {
                setContentHardwareLayer(false);
            }
            notifyTravel();
        }

        private void notifyTravel() {
            if (listener != null) {
                listener.onTravel(getScrollY() + overscrollPx);
            }
        }

        private float iOsRubberBand(float pullPx) {
            if (pullPx <= 0f) {
                return 0f;
            }
            float d = getResources().getDisplayMetrics().density;
            float dim = Math.min(Math.max(getHeight(), d * 180f), d * 240f);
            float c = 0.28f;
            return (pullPx * dim * c) / (dim + pullPx * c);
        }

        @Override
        public boolean onInterceptTouchEvent(android.view.MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                pulling = false;
                cancelSpring();
            } else if (action == android.view.MotionEvent.ACTION_MOVE) {
                float dy = ev.getRawY() - downRawY;
                float dx = Math.abs(ev.getRawX() - downRawX);
                if (dy < -slop && (-dy) > dx && !canScrollVertically(1)) {
                    pulling = true;
                    pullStartRawY = ev.getRawY();
                    android.view.ViewParent p = getParent();
                    if (p != null) {
                        p.requestDisallowInterceptTouchEvent(true);
                    }
                    return true;
                }
            }
            return super.onInterceptTouchEvent(ev);
        }

        @Override
        public boolean onTouchEvent(android.view.MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                pulling = false;
                cancelSpring();
                super.onTouchEvent(ev);
                return true;
            }
            if (action == android.view.MotionEvent.ACTION_MOVE) {
                float dy = ev.getRawY() - downRawY;
                float dx = Math.abs(ev.getRawX() - downRawX);
                if (!pulling && dy < -slop && (-dy) > dx && !canScrollVertically(1)) {
                    pulling = true;
                    pullStartRawY = ev.getRawY();
                    android.view.ViewParent p = getParent();
                    if (p != null) {
                        p.requestDisallowInterceptTouchEvent(true);
                    }
                }
                if (pulling) {
                    float pull = pullStartRawY - ev.getRawY();
                    if (pull >= 0f) {
                        setOverscroll(iOsRubberBand(pull));
                        return true;
                    }
                    setOverscroll(0f);
                    pulling = false;
                }
                return super.onTouchEvent(ev);
            }
            if (action == android.view.MotionEvent.ACTION_UP
                    || action == android.view.MotionEvent.ACTION_CANCEL) {
                boolean wasPulling = pulling;
                pulling = false;
                if (overscrollPx > 0.5f) {
                    cancelSpring();
                    springAnim = android.animation.ValueAnimator.ofFloat(overscrollPx, 0f);
                    springAnim.setDuration(320);
                    springAnim.setInterpolator(new android.view.animation.DecelerateInterpolator(2.0f));
                    springAnim.addUpdateListener(a -> setOverscroll((Float) a.getAnimatedValue()));
                    springAnim.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            springAnim = null;
                            if (overscrollPx == 0f && !pulling) {
                                setContentHardwareLayer(false);
                            }
                        }
                    });
                    springAnim.start();
                    if (wasPulling) {
                        return true;
                    }
                } else {
                    setOverscroll(0f);
                    setContentHardwareLayer(false);
                }
            }
            return super.onTouchEvent(ev);
        }
    }

    @Override
    public void onPeers(List<Peers.Peer> peers, String problem) {
        if (!started || pageGone || isFinishing() || hotspotBlocked) {
            return;
        }
        reachable = peers;
        searching = problem != null ? problem
                : L10n.tr("正在搜索附近设备……", "正在搜尋附近裝置……", "Searching for nearby devices…", "近くのデバイスを検索中…", "근처 기기 검색 중…");
        long now = System.currentTimeMillis();
        settle(now);
        probeNames(now);
    }

    /**
     * 排一次「窗口到期就重算」，时间是还没上屏的那几台里最近的那个期限。
     *
     * <p>只给还在窗口里的排：窗口已经过的那台在 {@link #settle} 里必然被放上屏，再为它排一次
     * 就是排一个 {@code 0 毫秒} 的即时任务，而重算又会为它再排一次——那就成了空转。
     *
     * <p>每次都是「删掉旧的、按最早的期限重排」，晚到的设备不会把先到的那台往后推。
     */
    private void armSettle(long now) {
        stage.removeCallbacks(settleDue);
        if (!started || pageGone || isFinishing()
                || (BuildConfig.DEBUG && getIntent().getIntExtra("preview", 0) > 0)) {
            return;
        }
        long due = Long.MAX_VALUE;
        for (Peers.Peer peer : reachable) {
            if (!peer.connectable() || known(peer) != null) {
                continue;
            }
            long window = peer.readyAt + NAME_HOLD_MS;
            if (window > now) {
                due = Math.min(due, window);
            }
        }
        // 最多 1 秒重排一次，确保服务窗口过期或名字重试无需干等 2 秒。
        long wait = due == Long.MAX_VALUE ? 1_000 : Math.min(1_000, due - now);
        stage.postDelayed(settleDue, Math.max(50, wait));
    }

    /**
     * 按「能连的」算出「该上屏的」，然后画。
     *
     * <p>两张表分开，是因为名字要连上去问才知道，而人在屏上看到的是「一格头像 + 一行名字」。
     * 以前这两件事同时发生：格子画出来的那一刻名字还没有，于是先写型号，一两秒后再被真名换
     * 掉——2026-11-18 的现场是这样：
     *
     * <pre>
     *   iPhone 出现了，下方先写「附近设备」，随即被真名替换成真名
     * </pre>
     *
     * <p>「附近设备」是最坏的一种占位：它连「这是台 iPhone」都没说出来，而且换的那一下，宽度
     * 和高度都可能变，看着像列表在抖。既然真名几乎一定到（{@link #NAME_HOLD_MS} 说的就是多
     * 久），就别先画一个假的——等名字到了，头像和名字一起出现。
     *
     * <p>等不到也不能让设备隐形：过了那一小段时间照型号显示，这是「问了它不答」唯一的出路。
     */
    private void settle(long now) {
        List<Peers.Peer> usable = new ArrayList<>();
        boolean activePresent = false;
        boolean transferBusy = RadioSession.isTransferringOrJustEnded(now);
        for (Peers.Peer peer : reachable) {
            boolean activeSend = phase != SendPhase.IDLE
                    && ((peer.name != null && peer.name.equals(liveSendPeer))
                    || (!liveSendAddress.isEmpty() && peer.address != null
                            && liveSendAddress.equals(Addresses.bare(peer.address))));
            if (activeSend) {
                activePresent = true;
                liveSendSnapshot = peer;
            }
            if (activeSend || listed(peer, known(peer), now, transferBusy)) {
                usable.add(peer);
            }
        }
        if (phase != SendPhase.IDLE && !activePresent && liveSendSnapshot != null) {
            usable.add(liveSendSnapshot);
        }
        boolean wasNonEmpty = !found.isEmpty();
        found = usable;
        if (wasNonEmpty && found.isEmpty() && stage != null) {
            // 最后一台设备刚确认离场、回到雷达搜索态：立刻将 BLE 轮换切回快档（2 秒），
            // 避免沿用 6 秒慢档导致对方立刻重开 AirDrop 时白等 4~5 秒。
            stage.removeCallbacks(bleRefresh);
            stage.postDelayed(bleRefresh, BLE_REFRESH_EMPTY_MS);
        }

        // 设备集合没变就不重建：重建会把正在跑的那圈进度丢掉一帧，而进度每秒来两次。
        if (!grid.tracked().equals(namesOf(usable))) {
            renderStage();
        }

        // 名字可能在这一轮才到（型号、缓存、刚问回来的真名），而设备集合没变——那种情况下
        // 不重建整屏，只把那一行字与设备图标换掉。
        for (Peers.Peer peer : usable) {
            grid.name(peer.name, label(peer));
            grid.kind(peer.name, kind(peer));
        }

        // 还在等名字的那几台，到点得有人再来算一次：报文不一定来，见 {@link #armSettle}。
        armSettle(now);
    }

    /**
     * 这一台现在能不能上屏。
     *
     * <p>三条判据，顺序就是它们的强弱：
     *
     * <ol>
     *   <li><b>能连才算有这台设备</b>——地址和端口都到齐（{@link Peers.Peer#connectable()}）。</li>
     *   <li><b>知道真名就直接上</b>——{@code known} 非空（本次问到的、或上次按地址存下的）。</li>
     *   <li><b>还没有真名时，只有「型号」这一个占位可以上屏</b>，而且要等过 {@link #NAME_HOLD_MS}：
     *       型号到了说明它是一条完整的 mDNS 记录（「iPhone」说得对，换名时宽度也不会翻倍），
     *       真名通常几百毫秒内就到，多等这一下能省掉一次换字。连型号都没有的是
     *       {@link Peers#recall} 从磁盘造的那条——它没有 TXT，能上屏的名字只剩
     *       {@code kind()} 的兜底文案「附近设备」。那不是设备名，是这一侧的自白；
     *       用户 2026-11-27 明确要求「只允许真实设备显示」，所以宁可等
     *       {@link #probeName} 把真名问回来，也不画一个假格子。</li>
     * </ol>
     *
     * <p>抽成静态方法是为了能在桌面 JVM 上钉住（{@code LivenessFloorTest}）：这三条判据是
     * 「屏幕上出现什么」的唯一来源，值得有测试。
     */
    public static boolean listed(Peers.Peer peer, String known, long now) {
        return listed(peer, known, now, false);
    }

    public static boolean listed(Peers.Peer peer, String known, long now, boolean transferBusy) {
        if (!peer.connectable()) {
            return false;
        }
        // 传输期（含后台接收）内，Peers.isBusy() 主动暂停了 8770 探活与 BLE 唤醒，对端也在专心发流，
        // seenAt/portAt 超过 4 秒不刷新属正常现象；只要对端传输前曾存活且未被明确标 gone，
        // 就冻结 4 秒过期判定，避免发送面板在接收文件时把在线设备误清。
        if (transferBusy) {
            if (peer.gone || Math.max(peer.seenAt, peer.portAt) == 0) {
                return false;
            }
        } else if (!peer.serviceAlive(now)) {
            return false;
        }
        if (known != null) {
            return true;
        }
        if (!peer.identified()) {
            return false;
        }
        return now - peer.readyAt >= NAME_HOLD_MS;
    }

    /**
     * 缓存里没有名字的设备，后台问一次 {@code /Discover}。
     *
     * <p>按稳定地址去重：hash 与 UUID 每次广播都变，用它们当键会让同一台设备每秒重查一遍。
     * 问不到的地址留个时刻，隔 {@link #NAME_RETRY_MS} 再试——问一次要连 TLS，但一直不试就等
     * 于这格子永远没名字。
     *
     * <p>这一圈走的是**能连的全部**，不只是上屏的那些：正因为还在等名字的那几台没上屏，它们
     * 才最需要这一问。反过来的话（只问已经上屏的），等待就永远结束不了。
     */
    private void probeNames(long now) {
        for (Peers.Peer peer : reachable) {
            if (!peer.connectable()) {
                continue;
            }
            String key = PeerNames.key(peer);
            if (key == null) {
                continue;
            }
            // 已经知道名字的也要继续探测：`/Discover` 现在不只是「取名」，它是**判据**——
            // 连得上=服务开着，被拒=服务关着（见 Peers.Peer.serviceDown）。所以这里不再
            // 因为「缓存里有名字」就跳过，只按 {@link #NAME_RETRY_MS} 限流。
            Long tried = probed.get(key);
            long retryGap = (known(peer) == null || PeerNames.apple(peer) == null)
                    ? NAME_RETRY_UNKNOWN_MS
                    : NAME_RETRY_MS;
            if (tried != null && now - tried < retryGap) {
                continue;
            }
            probed.put(key, now);
            probeName(peer);
        }
    }

    /**
     * 一台设备在界面上叫什么。
     *
     * <p>三道来源，一道比一道准：本次会话问到的真名 → 上次按稳定地址存下的真名 → 占位。
     *
     * <p>**占位从来不是实例名**。以前直接画 {@code peer.name}，而 iPhone 的实例名是一串每
     * 分钟换一次的 hash：打开发送面板先看见乱码，一两秒后它自己变成真名。那一下闪动既没有
     * 信息，也让人以为列表出错了。现在占位用型号（{@link Peers.Peer#kind()}）——「一台
     * iPhone」说得对，而且它和真名的差别只是前缀，换上去时宽度不会突然翻倍。
     */
    private String label(Peers.Peer peer) {
        String known = known(peer);
        return known == null ? peer.kind() : known;
    }

    /**
     * 这台设备的真名，知道的话；不知道返回 {@code null}。
     *
     * <p>两道来源，都是「对方自己说的」：本次会话里 {@code /Discover} 刚问到的，或上次按稳定
     * 地址存下的。{@link #label} 在场，{@link #onPeers} 拿它决定这一台该不该上屏——所以它单独
     * 一个方法，两处必须是同一个答案。
     */
    private String known(Peers.Peer peer) {
        String name = realNames.get(peer.name);
        return name != null ? name : PeerNames.get(peer);
    }

    
    /** 表里现在这一台。设备可能被清掉又重新加回来，那时地址、端口都该用新的。 */
    private Peers.Peer current(String name) {
        for (Peers.Peer peer : found) {
            if (peer.name.equals(name)) {
                return peer;
            }
        }
        return null;
    }

    private static java.util.Set<String> namesOf(List<Peers.Peer> peers) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (Peers.Peer peer : peers) {
            names.add(peer.name);
        }
        return names;
    }


    /**
     * 停下正在跑的那一次。
     *
     * <p>关 socket 而不是发信号：传输线程此刻多半停在 {@code read} 上等对端回话，唯一能把它
     * 叫醒的只有「这条连接没了」。异常会在发送线程里抛出，走和失败同一条收尾路径，只是说法
     * 不同——{@link #cancelling} 记着这次是谁做的决定。
     *
     * <p># 三件容易写漏的事
     *
     * <p>**一、{@code cancelling} 要先置，哪怕没有连接可关。** 原来这里是
     * {@code if (live == null) return;} 打头，等于「还没连上时点取消什么也不算」。从点下那台
     * 设备到第一条连接建立，中间要过一次 DNS/SRP 查询、一次 TCP、一次 TLS 握手——2–5 秒。
     * 这个窗口里人点了取消：{@code cancelling} 没置、socket 没有、{@code sending} 还是 true，
     * 于是屏幕上没有反应，人也发不出第二次（{@link #send} 开头就被 {@code sending} 挡回去）。
     * 现在先把话记下，传输线程走到下一个检查点（{@link #transfer} 开头、{@link #open} 建完、
     * {@code /Ask} 换连接）就会自己中止。
     *
     * <p>**二、close 不能在主线程做。** 这个方法是视图点击进来的，也就是主线程；而
     * {@code live} 是 {@code SSLSocket}，它的 {@code close()} 会先写一个 TLS {@code close_notify}
     * ——一次真实的网络写。{@link HangUp#now} 把它挪到后台线程，并且用 {@code SO_LINGER(0)}
     * 让它发的是 RST 而不是 FIN：对面 iPhone 该看到「这次传被中止了」，而不是「传完了」。
     *
     * <p>**三、换连接的空档里，集合里两条都在。** {@code /Discover} 那条答完就作废，
     * {@code second} 会先关掉它再新建一条，于是有那么一瞬 {@link #live} 里装着新旧两条。
     * 这不是缺陷而是冗余：多余的那条关掉也没事（{@link HangUp#now} 对已经关掉的 socket
     * 是幂等的），少装一条才是缺陷。兜底仍然是上面那句 {@code cancelling}：{@link #open} 建完
     * 连接会再看一眼它。
     *
     * <p>**四、多流并行之后要关的是全部。** 见 {@link #live} 的类注释。
     */
    private void cancelSend() {
        if (phase == SendPhase.IDLE) {
            return;
        }
        phase = SendPhase.CANCELLING;
        // 这一趟问过人就被人取消了，它那次 /Ask 永远不会有结算（{@link #sAskTotal} 只在
        // 结算路径更新）。不记这一位，下一趟的结算会把「取消的那次 + 这次」算成同一趟问了
        // 两个窗——2026-11-30 那条「a second /Ask on one tap」正是这么来的误报。
        sCancelledSinceReport = true;
        // 2026-11-30：**还在等对面点接受时，用 FIN，不用 RST。**
        //
        // 那一刻 iPhone 屏幕上是一张待处理的邀请卡，管它的是苹果的接收侧状态机。RST 在
        // iOS 眼里是「网络出错」，不是「这次传被取消了」——`HangUp.refuse` 那张四模式 A/B
        // 表测的就是这件事（RST 静默重试、纯 FIN 才认结束）。RST 掉一张邀请卡，卡片状态机
        // 留在原地，人下次再发就叠出第二张一模一样的卡。
        //
        // 已经开传之后再取消仍用 RST：那时对面在读数，RST 让它立刻标失败，正是要的效果
        // （见 `HangUp.now` 的对称性说明）。
        boolean inviting = waitingForPeer;
        Log.i(TAG, "send cancelled by the person"
                + (inviting ? " (still an invitation: closing with FIN)" : ""));
        hangUpAll(inviting);
    }

    /**
     * 把当前登记着的连接全部掐掉。
     *
     * <p>先取快照再逐个关：{@link HangUp#now} 会另起线程去写网络，若在遍历里边关边让别人
     * 往里登记，会撞上 {@link java.util.ConcurrentModificationException}——而这条路径上抛异常
     * 的后果是「点了取消没反应」。
     */
    private void hangUpAll() {
        hangUpAll(false);
    }

    /** 同上；{@code politely} 为真时用 FIN 而不是 RST，理由见 {@link #cancelSend}。 */
    private void hangUpAll(boolean politely) {
        Socket[] all;
        synchronized (live) {
            all = live.toArray(new Socket[0]);
        }
        for (Socket one : all) {
            if (politely) {
                HangUp.refuse(one);
            } else {
                HangUp.now(one);
            }
        }
    }

    /**
     * 一趟发送结束后的收尾：三个「正在跑」的标记一起放回空闲。
     *
     * <p>两个收尾点（成功、失败）原来各写一遍这三行。分开写的问题不是重复，而是**两处都少了
     * 同一件事**：页面在发送途中被划走时，{@link #onDestroy} 特意没有摘掉 {@link #cardCancel}
     * （摘了卡片上那颗【取消发送】就成了一颗不响的按钮），于是这件事必须由「传输真的结束」
     * 这一刻来做，否则 {@link SendHost} 会一直握着一个已销毁的页面。
     */
    private void settle() {
        phase = SendPhase.IDLE;
        waitingForPeer = false;
        if (radioTransferActive) {
            radioTransferActive = false;
            RadioSession.leaveTransfer(this);
        }
        if (peers != null) {
            peers.setTransferring(false);
        }
        // 这一趟结束了：清掉「正在发给谁」，否则下次点它会误判成「点的是同一台」。
        liveSendPeer = "";
        liveSendAddress = "";
        liveSendSnapshot = null;
        live.clear();
        if (pageGone) {
            SendHost.unregister(cardCancel);
        }
    }

    // ------------------------------------------------------------------ 底部

    /** 说明卡：和参照一样，告诉人为什么对面还没出现。 */
    private View bottomCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        // 75% 透明：背后是玻璃面板，卡片只压暗一点点，不再是一块实心补丁。
        card.setBackground(round(alpha(S.card, 0.75f), 22));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(20);
        card.setLayoutParams(params);

        TextView head = new TextView(this);
        head.setText(L10n.tr("未看到附近 Apple 设备？", "未看到附近 Apple 裝置？", "Don't see nearby Apple devices?", "近くに Apple デバイスが表示されませんか？", "근처에 Apple 기기가 보이지 않나요?"));
        head.setTextSize(15);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setTextColor(S.text);
        card.addView(head);

        card.addView(tipLine(L10n.tr("打开双方设备蓝牙", "開啟雙方裝置藍牙", "Turn on Bluetooth on both devices", "両方のデバイスで Bluetooth をオンにする", "양쪽 기기에서 블루투스 켜기"), dp(10)));
        card.addView(tipLine(L10n.tr("将 Apple 设备隔空投送设为「所有人（10分钟）」", "將 Apple 裝置的 AirDrop 設為「所有人（10 分鐘）」", "Set AirDrop on the Apple device to \"Everyone for 10 Minutes\"", "Apple デバイスの AirDrop を「すべての人（10 分間のみ）」にする", "Apple 기기의 AirDrop을 '모든 사람(10분 동안)'으로 설정"), dp(6)));
        card.addView(tipLine(L10n.tr("保持 Apple 设备屏幕唤醒状态", "保持 Apple 裝置螢幕喚醒狀態", "Keep the Apple device screen awake", "Apple デバイスの画面をオンのままにする", "Apple 기기 화면을 켜 둔 상태로 유지"), dp(6)));
        return card;
    }

    /** 说明卡里的一行：前面一个小圆点，后面一句话。 */
    private TextView tipLine(String text, int top) {
        TextView line = new TextView(this);
        line.setText("•  " + text);
        line.setTextSize(13);
        line.setTextColor(S.textDim);
        line.setPadding(0, top, 0, 0);
        return line;
    }

    // ------------------------------------------------------------------ 传输

    private void startIntake(Intent source) {
        if (intakeCancel != null) {
            intakeCancel.set(true);
        }
        AtomicBoolean cancel = new AtomicBoolean(false);
        intakeCancel = cancel;
        intakePending = true;
        queuedPeer = null;
        clearFiles();
        totalBytes = 0;
        subtitleText = L10n.tr("正在准备文件…", "正在準備檔案…", "Preparing files…", "ファイルを準備中…", "파일 준비 중…");
        if (subtitle != null) {
            subtitle.setText(subtitleText);
        }
        AppExecutors.io().execute(() -> intake(source, cancel));
    }

    private void intake(Intent source, AtomicBoolean cancel) {
        ShareIntake.Progress progress = (copied, total) -> runOnUiThread(() -> {
            if (cancel.get() || intakeCancel != cancel || isDestroyed() || isFinishing()) {
                return;
            }
            if (total > 0) {
                int pct = (int) Math.min(99L, (copied * 100L) / total);
                subtitleText = L10n.fmt(
                        "正在准备文件… %d%% (%s / %s)", "正在準備檔案… %d%% (%s / %s)",
                        "Preparing files… %d%% (%s / %s)", "ファイルを準備中… %d%% (%s / %s)",
                        "파일 준비 중… %d%% (%s / %s)",
                        pct, size(copied), size(total));
            } else {
                subtitleText = L10n.fmt(
                        "正在准备文件… %s", "正在準備檔案… %s",
                        "Preparing files… %s", "ファイルを準備中… %s",
                        "파일 준비 중… %s",
                        size(copied));
            }
            if (subtitle != null) {
                subtitle.setText(subtitleText);
            }
        });
        ShareIntake.Batch batch = ShareIntake.resolve(this, source, cancel, progress);
        runOnUiThread(() -> {
            if (cancel.get() || batch.cancelled || intakeCancel != cancel
                    || isDestroyed() || isFinishing()) {
                batch.closeQuietly();
                return;
            }
            intakePending = false;
            clearFiles();
            files.addAll(batch.items);
            totalBytes = 0;
            for (ShareIntake.Item item : files) {
                totalBytes += item.length;
            }
            Log.i(TAG, "intake: " + files.size() + " file(s), " + totalBytes + " bytes"
                    + " (zeroCopy=" + batch.zeroCopyCount
                    + ", fdZeroCopy=" + batch.fdZeroCopyCount
                    + ", copied=" + batch.copiedCount + ")"
                    + (batch.problem == null ? "" : ", problem: " + batch.problem));
            String nothingToSend = L10n.tr("没有可发送的内容", "沒有可傳送的內容", "Nothing to send", "送信できる内容がありません", "전송할 내용이 없습니다");
            subtitleText = files.isEmpty()
                    ? (batch.problem == null ? nothingToSend : batch.problem)
                    : L10n.fmt(
                            "%d 个文件 · %s", "%d 個檔案 · %s", "%d file(s) · %s", "%d 件のファイル · %s", "%d개 파일 · %s",
                            files.size(), size(totalBytes));
            if (subtitle != null) {
                subtitle.setText(subtitleText);
            }
            if (files.isEmpty()) {
                android.widget.Toast.makeText(
                        SendActivity.this,
                        L10n.tr("无效文件，请重新选择", "無效檔案，請重新選擇", "Invalid file; please choose again", "無効なファイルです。もう一度選択してください", "유효하지 않은 파일입니다. 다시 선택하세요"),
                        android.widget.Toast.LENGTH_SHORT).show();
                queuedPeer = null;
                if (panel != null) {
                    panel.close();
                } else {
                    finish();
                }
                return;
            }
            if (queuedPeer != null) {
                Peers.Peer pending = queuedPeer;
                queuedPeer = null;
                if (!files.isEmpty() && phase == SendPhase.IDLE) {
                    send(pending);
                } else if (files.isEmpty()) {
                    status(pending, batch.problem == null ? nothingToSend : batch.problem);
                }
            }
        });
    }

    private void send(Peers.Peer peer) {
        if (phase != SendPhase.IDLE) {
            return;
        }
        // 2026-11-28 取证：一次正常投送只该有**一次** send()。真机日志里出现了连续 6 次
        // `send to …`（19:20:57 起每 4–7 秒一次），`asktotal` 随之每次 +1，对端因此弹出 6 张
        // 一模一样的接收卡——**这就是用户报的「多个弹窗」**，与多车道无关（当前代码固定一条
        // 车道，一次 /Ask）。
        //
        // 门卫是上面那句 `phase != IDLE`，所以能被重复进入只可能是**上次跑完时 phase 又变回了
        // IDLE**，而外面还有东西在叫我。把调用栈打出来，一次就能看清是谁。
        StackTraceElement[] entry = new Throwable().getStackTrace();
        StringBuilder trail = new StringBuilder();
        for (int i = 1; i < Math.min(entry.length, 7); i++) {
            trail.append(entry[i].getMethodName()).append(" <- ");
        }
        Log.i(TAG, "send() entered, phase was IDLE, caller: " + trail);
        if (intakePending) {
            queuedPeer = peer;
            status(peer, L10n.tr("正在准备文件…", "正在準備檔案…", "Preparing files…", "ファイルを準備中…", "파일 준비 중…"));
            return;
        }
        if (files.isEmpty()) {
            status(peer, L10n.tr("没有可发送的内容", "沒有可傳送的內容", "Nothing to send", "送信できる内容がありません", "전송할 내용이 없습니다"));
            return;
        }
        // 先起名字，再置 {@link #sending}：反过来的话，中间那一瞬 sending 已经是 true 而键
        // 还是上一次那个，卡片上的取消会越过 cardCancel 里「是不是这一次」的判断。
        sendSession = UUID.randomUUID().toString();
        liveSendPeer = peer.name == null ? "" : peer.name;
        liveSendAddress = peer.address == null ? "" : Addresses.bare(peer.address);
        liveSendSnapshot = peer;
        phase = SendPhase.SENDING;
        if (peers != null) {
            peers.setTransferring(true);
        }
        // 上一趟的取消残留不需要清：phase 赋 SENDING 已把它覆盖——枚举只有一个值，
        // 不存在「两个位一真一假」的组合（这正是取代两个布尔的理由）。
        final int fileTotal = files.size();
        SendSession.began();
        Log.i(TAG, "send to " + peer.name + " — " + peer.address + ":" + peer.port
                + " host=" + peer.host + ", " + fileTotal + " file(s)");
        status(peer, L10n.tr("正在连接…", "正在連線…", "Connecting…", "接続中…", "연결 중…"));
        // 失败时卡上那颗【重试】要落回这里。把「再发一遍」记成动作本身，而不是记一对参数：
        // 这一次要发的东西全在 {@link #files} 里、发去哪全在这个 peer 上，写第二份就是第二个
        // 会过期的副本。
        // 也从这一刻起卡片接手这块屏幕。两边的数字取自下面同一个进度回调，不各算一遍。
        // 标题上的名字用 {@link #label}：这里多半还只有「iPhone」，握手那一步会把它换成真名。
        SendHost.begin(sendSession, label(peer), L10n.fmt(
                "%d 个文件", "%d 個檔案", "%d file(s)", "%d 件のファイル", "%d개 파일", fileTotal));

        List<String> paths = new ArrayList<>();
        List<ParcelFileDescriptor> sendFds = new ArrayList<>();
        try {
            for (ShareIntake.Item item : files) {
                if (item.isFd()) {
                    ParcelFileDescriptor dup = item.pfd.dup();
                    sendFds.add(dup);
                    paths.add("fd:" + dup.getFd() + ":" + item.displayName);
                } else {
                    paths.add(item.file.getAbsolutePath());
                }
            }
        } catch (IOException dupFailed) {
            for (ParcelFileDescriptor d : sendFds) {
                try {
                    d.close();
                } catch (Throwable ignored) {
                }
            }
            Log.w(TAG, "send failed to dup fd: " + dupFailed);
            settle();
            SendSession.ended();
            String unreadableMsg = L10n.tr("文件无法读取", "無法讀取檔案", "Cannot read file", "ファイルを読み込めません", "파일을 읽을 수 없습니다");
            status(peer, unreadableMsg);
            SendHost.finished(sendSession, label(peer), SendHost.FAILED, unreadableMsg, false);
            return;
        }

        // 每次投送都重读一次表，和接收端一样：改完设置不必重启应用，下一次点设备就是新值。
        // 读在起线程之前，是因为「开几条流」这一件事必须在动手之前定下来，而建连超时那三个
        // 数字要发给每一条流——分开读会读到表的两份副本，N 条流用 N 套超时。
        SettingsScreen tuned = Tuning.read(this);
        // 一条流：那就是一趟完整的「发现、请求、发档案」。2026-11-20 之前这里按
        // `client.streams` 切 N 组并行，实测两条流合计吞吐与单流相同（3.02–3.25 对
        // 2.97–3.14，Plan.md §3.3.1），而对面手机上要多弹一次确认框，第二框晚点就白丢
        // 三分之一的时间窗——所以那个旋钮删了，这里固定一条。
        //
        // 仍然是「一组文件」而不是「一列文件」：{@link #sendLanes} 收的就是分组，留着这个
        // 形状，将来真要复测多流时不必把这几十行再写一遍。分组的前提没变——一个文件分不给
        // 两条流，因为 /Ask 报的是一份份带类型、带图标的条目，/Upload 送的是它们的 DVZip，
        // 协议里没有「某个文件的第 N 段」这种说法。
        List<List<String>> lanes = Collections.singletonList(paths);
        Log.i(TAG, "send uses " + lanes.size() + " lane(s) for " + paths.size() + " file(s)");

        AppExecutors.net().execute(() -> {
            // 这一趟走到哪儿了。写在对象里是因为它由进度回调填、由 catch 读。
            //
            // 两件事必须分开记：{@code moving} 是「对面已经点了接受」（进度相位进了 SENDING），
            // 它决定超时那句该说「没有接受」还是「不再回应」；{@code bytes} 是「有多少字节真的
            // 写进了那几条 socket」，它决定中断那句该不该怪环境。前者推不出后者——刚进 SENDING
            // 相位时可能一个字节都还没写出去；后者也推不出前者，因为 setSoTimeout 那一下
            // 看的就是相位。
            SendPipeline.Flight flight = new SendPipeline.Flight(lanes.size());
            // 2026-11-28：每次发送都从零开始记车道进度。`sLanes` 是静态的，不清空的话上一次
            // 传输的 (done, whole) 会留在里面，把这次的合计分母撑大——真机上表现为卡片
            // 永远停在「发送中 0%」（0 B / 11.9 MiB），进度再也不动。
            sLanes.clear();
            try {
                long moved = sendLanes(peer, lanes, flight, tuned, fileTotal);
                runOnUiThread(() -> {
                    settle();
                    SendSession.ended();
                    // 环褪回未开始：留着满圈会读成「还在跑」，而它已经跑完了。
                    grid.removeProgress(peer.name);
                    redrawProgress(peer.name);
                    status(peer, L10n.fmt("已发送 · %s", "已傳送 · %s", "Sent · %s", "送信完了 · %s", "전송 완료 · %s", size(moved)));
                    // 终态。卡片只在 SUCCESS 上放成功的动画，所以这个码不能换成别的。
                    SendHost.finished(sendSession, label(peer), SendHost.SUCCESS,
                            L10n.fmt("%d 个文件 · %s", "%d 個檔案 · %s", "%d file(s) · %s", "%d 件のファイル · %s", "%d개 파일 · %s", fileTotal, size(moved)), false);
                });
            } catch (Exception failed) {
                // 先把这个决定记下来：下面那段 lambda 里 phase 会被清回 IDLE，那时再问就
                // 只会得到 false，标题永远是「发送失败」。
                boolean stopped = phase == SendPhase.CANCELLING;
                if (stopped) {
                    // 人按下的停不是故障。这条走 I 而不是 W：日志是要拿去读的，一个 W 会把
                    // 「他说不要了」读成一次事故。异常名照留——它是「确实断在这条 socket 上」
                    // 的证据（HangUp 关掉之后，这里必然是 Socket is closed）。
                    Log.i(TAG, "send stopped: " + peer.name + " — " + failed);
                } else {
                    Log.w(TAG, "send failed: " + peer.name, failed);
                }
                // 对端说「不收」是这条链上唯一一种不算故障的失败：连接通了、TLS 握手成了、
                // /Discover 回了 200、连名字都拿到了，缺的只有那台手机上的一档设置。所以
                // 它有自己的说法——英文那一句（"… is not accepting files"）留给日志，页面
                // 上要说的是该去改什么。类型是 Rust 那边给的（status::REFUSED 对应
                // RefusedException），不是在这里比对文案：比文案判定了，改一次措辞就会
                // 悄悄退化成「发送失败」。
                boolean refused = failed instanceof RefusedException;
                // 第三种「不算故障」的失败：对面出示的证书不是它广播的那一份。和「不收」一样，
                // 该说的不是「发送失败」，而是「对面不是它说的那台机器、已经停了」。类型由
                // {@link PeerMismatch} 给，理由同上：文案会改，类型不会。
                boolean impostor = failed instanceof PeerMismatch;
                // 等不到回答。分成两档说，是因为人要做的事不同：还没走字节，等的是对面手机
                // 上那一下「接受」；走了一半才超时，是对面不再读这条连接了。
                boolean timedOut = failed instanceof SocketTimeoutException;
                // 连都没连上。这一支从「连接被中断」里分出来的理由：它说的不是「传着传着断了」，
                // 而是「对面此刻根本没在收」。2026-11-27 11:45 的真机现场——后台那次 /Discover
                // 取名把 iPhone 的接收窗口用完就关了，两秒后点发送得到 ECONNREFUSED，
                // 卡片却写「连接被中断 · 保持两台设备都亮屏」，人只会去查屏幕亮度。
                boolean unopened = failed instanceof java.net.ConnectException;
                String rawMsg = failed.getMessage();
                boolean localArchiveError = rawMsg != null
                        && (rawMsg.contains("cpio ") || rawMsg.contains("zip ")
                        || rawMsg.contains("No such file"));
                String message = stopped ? L10n.tr("已取消", "已取消", "Cancelled", "キャンセルされました", "취소됨")
                        // 2026-11-29：「对方拒绝」→「已拒绝」。
                        // 面板上那台设备的名字就在这一行的左边，再写「对方」是重复；
                        // 而「已拒绝」说的是**这件事的状态**，不是**那个人的态度**——
                        // 后者在一个几百毫秒的自动决定里未必成立（可能是对面屏幕锁着）。
                        : refused ? L10n.tr("已拒绝", "已拒絕", "Declined", "辞退されました", "거절됨")
                        : impostor ? L10n.tr("对方身份不符", "對方身分不符", "Peer identity mismatch", "相手の身元が一致しません", "상대방 신원 불일치")
                        : timedOut ? (flight.moving.get()
                                ? L10n.tr("对方不再回应", "對方無回應", "Peer stopped responding", "相手からの応答がありません", "상대방 응답 없음")
                                : L10n.tr("对方没有接受", "對方未接受", "Peer did not accept", "相手が受け入れませんでした", "상대방이 수락하지 않음"))
                        : unopened ? L10n.tr("对方没有在接收", "對方未開啟接收", "Peer is not receiving", "相手が受信待機していません", "상대방이 수신 중이 아님")
                        : localArchiveError ? L10n.tr("文件打包失败", "檔案打包失敗", "Failed to package files", "ファイルのパッケージに失敗", "파일 패키징 실패")
                        // 原文（"Connection reset" 之类）只进日志：页面那行是给站在两台手机
                        // 中间的人看的，他要知道的是「还得再试一次」，不是异常类名。
                        : L10n.tr("连接被中断", "連線已中斷", "Connection interrupted", "接続が中断されました", "연결이 중단됨");
                // 「谁、为什么、去改哪里」这句是给「手机在别人手里」那一刻写的，所以只点名
                // 设置和屏幕。名字那一截留到主线程再拼：真名是握手时问回来的，而这里是发送
                // 线程——在这一侧读 realNames 会和一个正在写的 UI 线程撞上，而且读到的多半
                // 还是发送开始前那个占位。标题不在这里写：那一句由 {@link SendHost#label}
                // 按状态码给，两处各写一份就会有两套说法。
                runOnUiThread(() -> {
                    settle();
                    SendSession.ended();
                    grid.removeProgress(peer.name);
                    redrawProgress(peer.name);
                    status(peer, message, refused);
                    // 2026-11-29 用户规格：失败卡只写一句原因，不再写「该去哪改设置」。
                    //
                    // 原来这里拼的是一整段指导（「保持亮屏、别切走隔空投送，再点一次设备
                    // 重试」之类），装进一张带【完成】、不会自己消失的卡。现在那张卡换成
                    // 「隔空投送失败」+ 一句原因、5 秒自销（{@code LiveCard.failedBrief}），
                    // 所以这里只给结论：`message` 正是面板那一行用的同一句话（「连接被中断」
                    // 「对方身份不符」「对方没有在接收」），一处措辞、两个表面，不会互相打脸。
                    //
                    // 该改设置、该亮屏那些指导仍在：页面底部那张说明卡，以及面板那一行。
                    // 那是「下一步做什么」，不是「刚才发生了什么」——两件事不该挤在同一行。
                    // 各有各的码：人按了取消是 1009，对面不收是 1008，等不到回答是 1010，
                    // 其余（含「对方身份不符」「连接被中断」）都是失败。卡片按这个码选动画
                    // 和那行字，不读上面那几个布尔——词表只有这一份。
                    // 2026-11-29 修：这里原来传的是 `peer.name`——那是 **mDNS 实例名**
                    // （形如 `1a2b3c4d5e6f`），而完成卡第二行写的是「已发送到「X」」，
                    // 用户看到的就是那串哈希。设备名要取 {@link #label}（真名，
                    // 由 /Discover 问回来或上次缓存），和面板列表、进度卡用的是同一个来源。
                    // 最后一个参数是「这一趟是人自己按取消结束的吗」——它决定屏上留不留
                    // 一张「隔空投送已取消」。
                    //
                    // `stopped` 为真只有一个来源：{@link #cancelSend} 把 phase 置成
                    // CANCELLING，而那三个调用点全是人的动作（面板格子、卡片按钮、
                    // 退出发送界面）。所以 `stopped` 就等价于「人取消」。
                    //
                    // 反过来，「对面在传输中途取消」这一支 `stopped` 是 false：我们这边看到的
                    // 是连接被断（`SocketException` / `EOFException`），而对面已经点过接受
                    // ——那正是 `moving`。这种情况下用户的卡片不该凭空消失，它会换成那张
                    // 5 秒的「隔空投送已取消」。
                    boolean byPerson = stopped;
                    // 2026-11-29：判据去掉 {@code sentBytes() > 0}。用户要求「只要点了
                    // 接受就显示取消卡，哪怕一个字节都还没发出去」：对面点了接受又立刻
                    // 取消，字节数可能是 0，但那一趟确实已经开始过，人需要看到「已取消」
                    // 而不是一张凭空消失的进度卡。
                    boolean peerCancelledMidway = !stopped
                            && flight.moving.get()
                            && !refused && !timedOut && !impostor && !localArchiveError;
                    SendHost.finished(sendSession, label(peer),
                            (byPerson || peerCancelledMidway) ? SendHost.CANCELLED
                                    : refused ? SendHost.REFUSED
                                    : timedOut ? SendHost.TIMEOUT
                                    : SendHost.FAILED,
                            message,
                            byPerson);
                });
            } finally {
                for (ParcelFileDescriptor d : sendFds) {
                    try {
                        d.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /**
     * 一条流的界面侧：读表、开连接的账目（{@link #open}）与进度回执，协议侧全在
     * {@link SendPipeline#transfer}。
     *
     * <p>{@code paths} 是这一条流要送的**那几份**文件——不是全部；{@code lane} 是它在
     * {@link SendPipeline.Flight} 里占的格子。
     */
    private byte[] transfer(Peers.Peer peer, List<String> paths, SendPipeline.Flight flight, int lane,
            SettingsScreen tuned, int fileTotal) throws Exception {
        // 表读不出来就是 null，下面每个取数都会回落到常量——握手这个界不该因为设置文件坏了而
        // 从「等 12 秒」变成「不等」。
        int connectMs = (int) Tuning.ms(tuned, "client.connect_timeout_ms", CONNECT_TIMEOUT_MS);
        // **不再读设置表里的 `client.read_timeout_ms`。**
        //
        // 那一行的默认值是 15000，而它描述的是「多久收不到任何字节」——在 `/Ask` 这一段里，
        // 「收不到字节」的每一秒都是**正常的**（对面在看弹窗）。把它读进来，无论设成多少都是
        // 在替对面的人决定他有多少时间。要恢复有限等待，改上面那个常量，不要改表。
        int readMs = ASK_READ_TIMEOUT_MS;
        int uploadReadMs =
                (int) Tuning.ms(tuned, "client.upload_read_timeout_ms", UPLOAD_READ_TIMEOUT_MS);

        return SendPipeline.transfer(peer, paths, lane, flight, live,
                // 两个取消源合成一个判定：人按的停，或者另一条流先倒下（abort 一置，剩下的
                // 流不该再让对面多弹一次窗）。
                () -> phase == SendPhase.CANCELLING || flight.abort.get(),
                connectMs, readMs, uploadReadMs,
                settingsText(), senderName(), modelName(), senderId(), totalBytes,
                this::open,
                new SendPipeline.LaneWatch() {
                    @Override public void name(String peerName) {
                        // Rust 在发送线程上回调；改视图必须回到主线程。
                        runOnUiThread(() -> showRealName(peer, peerName));
                    }

                    @Override public void phase(int p, int ln, long done, long whole, boolean last) {
                        runOnUiThread(() -> {
                            switch (p) {
                                case Native.Progress.READY -> {
                                    // 几条流各自握手，但界面只有一行字。已经有别的流在发字节了，
                                    // 就不能把「发送中 45%」退回「正在请求发送…」。
                                    if (flight.moving.get()) {
                                        return;
                                    }
                                    Log.i(TAG, "lane " + ln + ": ready (handshake done, asking)");
                                    // 2026-11-29：这一档也不投卡了。握手完成到人点接受之间
                                    // 只有几百毫秒，为它换一次卡片形状，系统就要撤卡重投，
                                    // 轨道从零重播一遍——代价远大于它提供的信息。
                                    status(peer, L10n.tr("已连接，正在请求发送…", "已連線，正在請求傳送…", "Connected, requesting…", "接続済み、送信をリクエスト中…", "연결됨, 전송 요청 중…"));
                                }
                                case Native.Progress.WAITING -> {
                                    if (flight.moving.get()) {
                                        return;
                                    }
                                    // 2026-11-29：记下「正在等对面点接受」。
                                    // `onDestroy` 要据此决定关面板时该不该取消这趟邀请——
                                    // 对面还没开始传，关面板就等于说「不等了」。
                                    waitingForPeer = true;
                                    Log.i(TAG, "lane " + ln + ": waiting (the person has been asked)");
                                    // 2026-11-29：**不再投卡**，只更新面板那一行。
                                    // 用户要的是「等待中...」，因为「等待对方接受…」把「对方」
                                    // 这个词说了两遍（面板上那台设备的名字就在旁边），而且
                                    // 「接受」比实际发生的事窄——对面可能只是还没看手机。
                                    status(peer, L10n.tr("等待中...", "等待中...", "Waiting…", "待機中…", "대기 중…"));
                                }
                                case Native.Progress.SENDING -> {
                                    // 对面点了接受，字节开始走。这一档之后关面板不该再
                                    // 取消：传输已经在进行，人划走面板只是为了看别的，
                                    // 中断它会把已经发出去的半路文件作废。
                                    waitingForPeer = false;
                                    // 仅在对端同意 /Ask、真正开始 /Upload 时才进入传输期独占裁决（且小文件自动免断网）。
                                    if (!radioTransferActive) {
                                        radioTransferActive = true;
                                        RadioSession.enterTransfer(SendActivity.this, whole);
                                    }
                                    // 2026-11-28：`whole` 是**这一次投送的总字节**（全部文件，
                                    // 点发送那一刻就定死），而 `done` 只是**这一条车道**已发的
                                    // 字节。之前直接算 done/whole，分母是总量、分子是单车道，
                                    // 多车道时永远偏小——真机「文字 73%、条才 45%」的真凶。
                                    // 正确做法：done 按 lane 累加，whole 用参数（不能累加，它
                                    // 每条车道给的都是同一个总量）。
                                    sLanes.put(ln, new long[] { done });
                                    long sumDone = 0;
                                    for (long[] lane : sLanes.values()) {
                                        sumDone += lane[0];
                                    }
                                    long allDone = Math.min(sumDone, whole);
                                    long allWhole = whole;
                                    grid.progress(peer.name,
                                            allWhole == 0 ? 0f : Math.min(1f, (float) allDone / allWhole));
                                    redrawProgress(peer.name);
                                    long pctVal = allWhole == 0 ? 0 : allDone * 100 / allWhole;
                                    String count = L10n.fmt("发送中 %d%%", "傳送中 %d%%", "Sending %d%%", "送信中 %d%%", "전송 중 %d%%", pctVal);
                                    // 2026-11-27：列表文字原来每帧都更新、卡片却按节拍更新，
                                    // 同一时刻显示两个数（真机见过 39% vs 59%）。现在只有卡片
                                    // 真的投出去那一帧才同步文字，两个数字永远一致。
                                    // 胶囊标题用真名（/Discover 带回的那个），不是 hash。
                                    // 用发送启动时捕获的 fileTotal，避免传输中关闭 SendActivity 触发
                                    // onDestroy()->clearFiles() 后流体云卡退化成「0 个文件」。
                                    String fileCount = L10n.fmt("%d 个文件", "%d 個檔案", "%d file(s)", "%d 件のファイル", "%d개 파일", fileTotal);
                                    int permilleVal = allWhole == 0 ? -1
                                            : (int) Math.min(com.oshare.airdrop.receive.LiveCard.PROGRESS_MAX,
                                                    Math.round(allDone * 1000.0 / allWhole));
                                    if (SendHost.progress(sendSession, label(peer),
                                            allWhole == 0 ? -1 : (int) (allDone * 100 / allWhole),
                                            permilleVal,
                                            fileCount + (whole == 0 ? ""
                                                    : " · " + size(allDone) + " / " + size(allWhole)))) {
                                        status(peer, count);
                                    }
                                }
                                case Native.Progress.DONE -> {
                                    if (!last) {
                                        return;
                                    }
                                    Log.i(TAG, "lane " + ln + ": done (all bytes written, "
                                            + "waiting for the reports)");
                                    grid.progress(peer.name, 1f);
                                    redrawProgress(peer.name);
                                    status(peer, L10n.tr("已发送，等待确认…", "已傳送，等待確認…", "Sent, awaiting confirmation…", "送信済み、確認待ち…", "전송됨, 확인 대기 중…"));
                                }
                                default -> {
                                }
                            }
                        });
                    }
                });
    }
    /*
     * 这里原来有两个方法：`streamCount()`（读 `client.streams`，再按文件数封顶）和
     * `share()`（大文件优先的贪心装箱，把文件摊成 N 组、各组字节数尽量接近）。
     *
     * 2026-11-20 连同那行设置一起删掉，理由不是「没用过」，是**测过了不提速**：两条流
     * 合计 3.02–3.25 MB/s，单流 2.97–3.14，叠加是假的（Plan.md §3.3.1）；而每多一条流，
     * 对面 iPhone 上就多弹一次「接受」。装箱那段逻辑本身是对的，将来若要复测，照这几条
     * 重写即可：大文件先摆、每次放进当时最空的那一组（按数量均分会把「视频 + 一张照片」
     * 和「八张照片」配成一组，两者差两个数量级）；组内保持人选的原始顺序，好让日志和对面
     * 那份清单读起来还是原来那个顺序。上限永远是文件数——一个文件分不给两条流。
     */

    /**
     * 把这一趟送出去：几条流同时各跑一趟完整对话，等它们全部收尾。
     *
     * <p># 为什么是 N 次完整的 FFI 调用，而不是在 Rust 里并行
     *
     * <p>协议规定一条连接只承载一个请求（{@code /Discover} 一条、{@code /Ask}+{@code /Upload}
     * 另一条），所以「多流」没有别的实现方式：它就是 N 趟独立投送。把它做成 N 次
     * {@link Native#sendWithProgress} 调用，Rust 那边一行都不用改——每条流照旧是「发现、
     * 请求、发档案」，各自的 {@code Client}、各自的连接、各自的计数器，{@code crates/ffi}
     * 里也没有任何全局可变状态会被它们踩到（那个 {@code Mutex} 在 BLE 那边）。
     *
     * <p>代价是一条流一次 {@code /Ask}：N 条流，对面手机上就问 N 次「接受」。所以现在固定
     * 只有一条（§3.3.1 的实测），这个形状留着只是为了将来复测时不必重写。
     *
     * <p># 一条倒下就全停
     *
     * <p>对面拒了其中一次请求、或者那条连接断了，剩下的几条没有继续的意义：这次投送已经
     * 不是一个完整的交付。所以第一条抛出异常时置 {@link Flight#abort} 并掐掉全部连接，
     * 由调用方那句 {@code catch} 统一说这一次的结论——而不是让 N 条流各说一遍。
     */
    private long sendLanes(Peers.Peer peer, List<List<String>> lanes, SendPipeline.Flight flight,
                           SettingsScreen tuned, int fileTotal) throws Exception {
        byte[][] frames = new byte[lanes.size()][];
        CountDownLatch finished = new CountDownLatch(lanes.size());
        for (int lane = 0; lane < lanes.size(); lane++) {
            int index = lane;
            AppExecutors.net().execute(() -> {
                try {
                    frames[index] = transfer(peer, lanes.get(index), flight, index, tuned, fileTotal);
                } catch (Throwable failed) {
                    flight.abort.set(true);
                    if (flight.failure.compareAndSet(null, failed)) {
                        Log.i(TAG, "lane " + index + " stopped the whole send: " + failed);
                        hangUpAll();
                    }
                } finally {
                    finished.countDown();
                }
            });
        }
        finished.await();
        Throwable failed = flight.failure.get();
        if (failed instanceof Exception) {
            throw (Exception) failed;
        }
        if (failed != null) {
            throw new IOException(String.valueOf(failed), failed);
        }
        // 每条流回的帧各自带一行 {@code bytes}，加起来才是这一次真的送出去多少。
        long bytes = 0;
        // {@code asktotal} 是进程累计，不能相加：取最大值，再和上一趟比。见下面那行日志。
        long askTotal = -1;
        for (byte[] frame : frames) {
            if (frame != null) {
                SendPipeline.Report report = SendPipeline.Report.parse(
                        new String(frame, java.nio.charset.StandardCharsets.UTF_8));
                bytes += report.bytes;
                askTotal = Math.max(askTotal, report.askTotal);
            }
        }
        // 「发送一次弹了几个窗」的判据。一次点击应当只让累计值加 1；加 2 就是本进程里多问了
        // 一次人。上一趟的累计值存在静态字段里，因为跨点击的对比只能靠它。见
        // {@code crates/ffi/src/send.rs} 的 {@code ASKS_SENT}。
        if (askTotal >= 0) {
            long before = sAskTotal;
            boolean cancelled = sCancelledSinceReport;
            sAskTotal = askTotal;
            sCancelledSinceReport = false;
            long asked = before < 0 ? -1 : askTotal - before;
            // 被取消的那一趟也算进差值，所以只有「这段时间没取消过」时，差值才是「同一趟问了
            // 几个窗」。2026-11-30：那条「a second /Ask on one tap」正是取消一次 + 重发一次
            // 凑出来的误报。
            boolean twice = asked > 1 && !cancelled;
            Log.i(TAG, "send asked " + (asked < 0 ? "? (first send this process)" : asked + " time(s)")
                    + " — asktotal " + askTotal
                    + (cancelled && asked > 1 ? " (a cancelled send in between)" : "")
                    + (twice ? "  << a second /Ask on one tap" : ""));
        }
        return bytes;
    }

    /**
     * 连一次，握手完，返回一条能收发字节的 TLS 连接。
     *
     * <p>{@link #live} 在握手之前就装着裸 socket、握手之后换成 TLS 那一层：取消只有一条路
     * ——把 socket 关掉——而握手正卡着的时候，能关的也只有下面那条。
     *
     * <p># 握手只认它广播的那份证书
     *
     * <p>上下文按对端的 {@code fingerprint} 建（{@code Identity.clientContext}），所以对面
     * 出示的证书必须正好哈希成它在 TXT 里登出来的那个值。这不是「多一层校验」的洁癖：发现和
     * 连接是两次独立的交换，中间谁都可以插进来先答查询、再拿自己的证书完成握手。钉住之后，
     * 答查询的那台机器必须同时握着那张证书的私钥。
     *
     * <p>指纹为空时照常连接（2026-11-24 实测：真实 iPhone 在所有人模式下不发 h=，
     * 评审 P1-18 的拒发方案因此回退）。指纹在场时钉住照旧生效。
     */
    /**
     * 开一条到对方的连接，并把它登记成「当前这条可以被取消」。
     *
     * <p>连接本身在 {@link #connectTls}——预查询那条不碰 live 的连接也走它，证书钉住的逻辑
     * 因此只有一份。
     */
    private SSLSocket open(Peers.Peer peer, int connectMs, int readMs, SendPipeline.Flight flight)
            throws IOException {
        Socket raw = connectWaking(peer, connectMs, readMs);
        // 裸 socket 先登记：握手要几百毫秒，人在那期间点取消，能关的只有这一条。
        live.add(raw);
        SSLSocket tls = null;
        try {
            tls = SendPipeline.connectTls(peer, raw);
            // 换成 TLS 那一层。同一个描述符，但取消时要关的是会写 {@code close_notify} 的那个。
            // 先加新的再摘旧的：反过来的话，两步之间取消会两手空空（见 {@link #live} 第三点）。
            live.add(tls);
            live.remove(raw);
            // 真取消了就抛出去，由下面那个 catch 把刚建成的这条关掉，别让传输白跑一趟
            // /Discover。/Ask 之前那一条同理由 {@code second} 里的检查兜住。
            if (phase == SendPhase.CANCELLING || flight.abort.get()) {
                throw new IOException("cancelled during the connection");
            }
            return tls;
        } catch (IOException failed) {
            live.remove(raw);
            if (tls != null) {
                live.remove(tls);
            }
            SendPipeline.closeQuietly(tls != null ? tls : raw);
            throw failed;
        }
    }

    /**
     * 连一次；被拒（端口没开）就叫一声蓝牙再连，最多三次。
     *
     * <p># 为什么值得这么写
     *
     * <p>iPhone 的隔空投送接收端是**被唤醒才开**的：我们为了在列表里显示真名，会在设备出现
     * 之后立刻做一次后台 {@code /Discover}（{@link #probeName}），那次连接用完，它就关。
     * 2026-11-27 11:45 的现场：11:45:55.891 取名字成功，11:45:58.1 敲门就是 ECONNREFUSED，
     * 11:46:02 点发送 → 直接失败；作为对照，11:47:07 那一轮名字已经缓存、没有后台探测，
     * 两次连接都一次成功。
     *
     * <p>所以「端口拒绝」这一类失败补一次唤醒重试：面板开着时 BLE 广播一直在发，再叫一声
     * 通常一两秒内就能把对面的接收端拉回来。三次都拒才算真失败——那时文案（
     * 「对方没有在接收」）说的是实话，也没有把「对面真的关了」误报成网络故障。
     */
    private Socket connectWaking(Peers.Peer peer, int connectMs, int readMs) throws IOException {
        java.net.ConnectException refused = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                Log.i(TAG, "connect to " + peer.name + " refused, waking it again (attempt "
                        + (attempt + 1) + " of 3)");
                wakeQuietly();
                try {
                    Thread.sleep(900);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                return SendPipeline.rawSocket(peer, connectMs, readMs);
            } catch (java.net.ConnectException refusedNow) {
                refused = refusedNow;
            }
        }
        throw refused != null ? refused : new IOException("the connection was cancelled");
    }

    /**
     * 后台线程上的 BLE 唤醒：不碰权限对话框、不碰 UI，只发一次广播。
     *
     * <p>和 {@link #wake()} 分开：那个会 {@code requestPermissions}，只能在主线程调。
     */
    private void wakeQuietly() {
        try {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE)
                    != PackageManager.PERMISSION_GRANTED) {
                return;
            }
            reknock(getApplicationContext());
        } catch (Throwable failed) {
            Log.w(TAG, "唤醒对端失败：" + failed);
        }
    }

    /**
     * 后台问一台设备「你叫什么」，不开始传输。
     *
     * <p>只在缓存没有这台设备时跑。连接与握手走 {@link #rawSocket}/{@link #connectTls}，和真正
     * 发送用的是同一套（证书钉住也在内），但绝不碰 {@link #live}——否则一次后台查询会把正在
     * 传的那条连接顶掉。问完就关：{@code /Discover} 只发一条请求，对面不会弹窗。
     */
    private void probeName(Peers.Peer peer) {
        if (PeerNames.get(peer) != null && PeerNames.apple(peer) != null) {
            return;
        }
        AppExecutors.net().execute(() -> {
            SettingsScreen tuned = Tuning.read(this);
            int connectMs = (int) Tuning.ms(tuned, "client.connect_timeout_ms", CONNECT_TIMEOUT_MS);
            int readMs = Math.max(DISCOVER_READ_TIMEOUT_MS,
                    (int) Tuning.ms(tuned, "client.read_timeout_ms", DISCOVER_READ_TIMEOUT_MS));
            try {
                SendPipeline.DiscoverInfo info = SendPipeline.discover(peer, connectMs, readMs,
                        settingsText(), senderName(), modelName(), senderId());
                PeerNames.putApple(peer, info.appleCert);
                String name = info.name;
                if (!name.trim().isEmpty()) {
                    // 探测成功 = 它的服务此刻开着。同步清掉 gone/knocks 并刷新时间，把名字缓存住。
                    long okAt = System.currentTimeMillis();
                    peer.serviceDown = false;
                    peer.gone = false;
                    peer.knocks = 0;
                    peer.reknockAt = 0;
                    peer.portAt = okAt;
                    peer.seenAt = okAt;
                    PeerNames.put(peer, name);
                    runOnUiThread(() -> showRealName(peer, name));
                    Log.i(TAG, "probed name for " + peer.name + " -> " + name
                            + " (appleCert=" + info.appleCert + ")");
                }
            } catch (java.net.ConnectException refused) {
                // **明确被拒**：它在链路上活着，但隔空投送服务关着。这是判据里最硬的一条
                // 「关着」——不用等任何窗口，立刻把那一格清掉（下一次探测成功会立刻回来）。
                peer.serviceDown = true;
                Log.i(TAG, "probe refused for " + peer.name
                        + ": air drop service is not listening — hiding it now");
            } catch (Exception failed) {
                // 超时/其它失败：可能是链路抖动，也可能是对面锁屏。不改结论，下一轮再问。
                // 不记日志——每台每 8 秒一次，会把日志冲掉。
            }
        });
    }

    /** 写一句状态。存进表里，重建之后还能重放。 */
    private void status(Peers.Peer peer, String line) {
        status(peer, line, false);
    }

    /**
     * 写一句状态，并决定它是普通色还是告警色（真话在 {@link DeviceGrid#status}）。
     *
     * <p>{@code alarm} 传 {@code true} 的只有「对方拒绝」这一种：它不是一个过渡中的进度，
     * 而是这一轮投送的结论，和其余几行（正在连接…、已发送…）不是一类话。
     */
    private void status(Peers.Peer peer, String line, boolean alarm) {
        grid.status(peer.name, line, alarm);
    }

    /**
     * /Discover 应答带回了对方自己起的名字：把格子上那行占位换掉。
     *
     * <p>真名在发现阶段拿不到（iPhone 广播的 mDNS 实例名是每分钟换一次的 hash），只有连上、
     * 问过 /Discover 才知道。所以这里允许改变已经画出来的视图，也把真名记进 {@link #realNames}：
     * 重建（重扫、换主题）之后那一行仍要是真名，不能退回去显示占位。
     */
    private void showRealName(Peers.Peer peer, String real) {
        if (real == null || real.trim().isEmpty()) {
            return;
        }
        realNames.put(peer.name, real);
        PeerNames.put(peer, real);
        // 名字到的那一刻就重算，而不是等下一个报文。
        //
        // 这一台很可能正压在 {@link #settle} 的「等名字」窗口里、还没上屏：那时 DeviceGrid 的账本里
        // 没有它，单独去换那一行字什么都不会发生，而它下一次有机会出现要等 mDNS 再来一条——
        // iPhone 重复答同一个地址时那条记录不算「变了」，连重画都不会触发。重算一次，头像和
        // 这个名字就会一起出现，而不是先画个占位再被换掉。
        settle(System.currentTimeMillis());
        Log.i(TAG, "peer name from /Discover: " + peer.name + " -> " + real);
    }

    /** 按账本重画某一台的环（真话在 {@link DeviceGrid#redrawProgress}）。视图可能不在。 */
    private void redrawProgress(String name) {
        grid.redrawProgress(name);
    }

    @Override
    public void onBackPressed() {
        panel.close();
    }

    // ------------------------------------------------------------------ 小工具

    private static Scheme schemeOf(Configuration configuration) {
        int mode = configuration.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return Scheme.of(mode != Configuration.UI_MODE_NIGHT_YES);
    }

    private Drawable round(int color, float radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radiusDp));
        return shape;
    }

    /** 取一个颜色的 rgb，把 alpha 换成 {@code fraction}（0–1）。深浅色都从同一张表取色。 */
    private static int alpha(int color, float fraction) {
        return Color.argb(Math.round(Color.alpha(color) * fraction),
                Color.red(color), Color.green(color), Color.blue(color));
    }

    private int dp(float value) {
        return Ui.dp(density, value);
    }

    private static String modelName() {
        return com.oshare.airdrop.send.OshareIdentity.modelName();
    }

    /**
     * 本机在对方手机上的身份，装一次就是这一个值。
     *
     * <p>它**不是** `TransferID`。那个是一次传输的名字，每次点设备都会重新生成；`SenderID`
     * 是这台设备的身份，iPhone 按它归并「同一个发送方」，所以每次换一个值等于每次都让自己
     * 变成一个陌生设备。派生自证书（{@link Identity#senderId()}）同时拿到稳定性和「不用另存
     * 一份」。
     *
     * <p>缓存不是为了省 CPU，是为了省一次密钥生成：身份不存在时 {@code loadOrCreate} 会当场
     * 生成一份证书，那是几百毫秒；放在第二次点设备上白等没有意义。
     */
    private String senderId() throws IOException, GeneralSecurityException {
        String known = senderId;
        if (known == null) {
            known = new IdentityStore(getFilesDir()).loadOrCreate(senderName()).senderId();
            senderId = known;
            // 真机上唯一能核对的东西就是这一行：两次投送之间它必须一模一样。不一样，就是接收
            // 端把同一台手机记成了两台，而这在对面手机上是看不到原因的一串同名记录。
            Log.i(TAG, "sender id " + known);
        }
        return known;
    }

    private DeviceKind kind(Peers.Peer peer) {
        if (peer == null) {
            return DeviceKind.OTHER;
        }
        boolean appleCert = Boolean.TRUE.equals(PeerNames.apple(peer));
        return DeviceKind.classify(peer.model, label(peer), appleCert);
    }

    /**
     * 发送面板标题下方的「本设备：……」：与一加互传 {@code IOSShareActivity}（{@code ShareActivity.W0}）
     * 保持完全一致。
     *
     * <ul>
     *   <li>账号名（{@code %1$s}）：读取一加互传 {@code share_config.xml} 的 {@code key_account}，
     *       {@code nameModified=true} 取 {@code userName}，否则取 {@code accountName}；</li>
     *   <li>设备名（{@code %2$s}）：优先取蓝牙名称（与 {@code com.oplus.oshare.utils.y.h} 一致），
     *       拿不到时回退系统设备名与 {@link android.os.Build#MODEL}；</li>
     *   <li>有账号名时显示「本设备：账号名（设备名）」，无账号名时显示「本设备：设备名」。</li>
     * </ul>
     */
    private String selfSubtitle() {
        String device = oshareDeviceName();
        String account = cachedOshareAccount;
        if (account != null && !account.isEmpty()) {
            return L10n.fmt(
                    "本设备：%s（%s）", "本裝置：%s（%s）", "This device: %s (%s)",
                    "このデバイス：%s（%s）", "이 기기: %s (%s)",
                    account, device);
        }
        return L10n.fmt(
                "本设备：%s", "本裝置：%s", "This device: %s",
                "このデバイス：%s", "이 기기: %s",
                device);
    }

    /** 对齐一加互传 {@code com.oplus.oshare.utils.y.h(Context)}：蓝牙名称 → 系统设备名 → Build.MODEL。 */
    private String oshareDeviceName() {
        return com.oshare.airdrop.send.OshareIdentity.deviceName(this);
    }

    /** 后台读取一加互传本地账号缓存，拿回后刷新标题下方「本设备：……」一行。 */
    private void refreshOshareAccount() {
        if (!loadingOshareAccount.compareAndSet(false, true)) {
            return;
        }
        AppExecutors.io().execute(() -> {
            try {
                String name = com.oshare.airdrop.send.OshareIdentity.readAccountName();
                if (name != null) {
                    cachedOshareAccount = name;
                    runOnUiThread(() -> {
                        if (!pageGone && !isFinishing() && selfLine != null) {
                            selfLine.setText(selfSubtitle());
                        }
                    });
                }
            } finally {
                loadingOshareAccount.set(false);
            }
        });
    }

    /** 我在这台机器上的名字：设置里的 {@code device.name}，没设就用系统设备名。 */
    private String senderName() {
        String text = settingsText();
        if (text != null) {
            for (String line : text.split("\n")) {
                int equals = line.indexOf('=');
                if (equals > 0 && line.substring(0, equals).trim().equals("device.name")) {
                    String value = line.substring(equals + 1).trim();
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        }
        return Listener.systemName(this);
    }

    /**
     * 存下来的设置文本，读不出来就给 null——那与「什么都没设」是同一件事。
     *
     * <p>发送侧只读 {@code http.response_limit} 一行，却把整份文本传下去：以后发送端再
     * 认一行，就不必再长一个参数，也不必在 Java 这边再维护一份键名。
     */
    private String settingsText() {
        try {
            byte[] text = Native.loadSettings(SettingsFile.of(this).getAbsolutePath());
            return new String(text, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception unreadable) {
            // 读不出来就用默认：这一项不是必填，而挡住发送是比默认值更坏的答案。
            return null;
        }
    }

    /** 全项目只有这一种字节读法（评审 4.2 曾有三份）：{@link Explains#bytes}。 */
    private static String size(long bytes) {
        return Explains.bytes(bytes);
    }
}
