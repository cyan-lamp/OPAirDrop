package com.oshare.airdrop.receive;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.DecisionReceiver;
import com.oshare.airdrop.ui.Explains;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 有人要发东西过来时，问一次。
 *
 * <p># 为什么是通知，不是对话框
 *
 * <p>这一刻应用十有八九没有可见的页面——手机可能在桌上、屏幕黑着。从后台启动 Activity 在
 * Android 10 之后是被禁止的，而 {@code AlertDialog} 又必须有窗口。通知是唯一一个「不需要
 * 谁的许可就能出现在人眼前、并且能带按钮」的表面。流体云那张卡片接上之后，这里就是卡片
 * 不可用时的退路，消息内容不变。
 *
 * <p># 为什么答案要回到这里而不是就地处理
 *
 * <p>问的人和被问的人不在同一个线程上：{@code serve} 的那条线程停在 {@link #ask} 里等答案，
 * 而按钮的回调是广播，跑在主线程。中间这个 {@link Waiter} 就是那根线——一个闩、一个布尔值，
 * 别的一概不做。
 *
 * <p># 为什么键是 session，不是自增号
 *
 * <p>同一个问题现在有两个可能的所在：这一条通知，或者互传进程里那张卡片。它们各自在自己的
 * 进程、自己的线程上按下去，但必须松开同一个闩——否则人先在卡片上点了「接受」，通知还挂着
 * 等六十秒，超时之后把这次接收判成拒绝。两个进程只能靠一个字符串对齐，那就是 {@code session}。
 * 自增号只在本进程里有意义，所以这里改成按 {@code session} 索引，由 {@link ReceiveHost}
 * 产生并同时交给两边。
 *
 * <p># 为什么超时按拒绝算
 *
 * <p>没有回答不等于同意。六十秒不回答就收下一个没人看过的文件，比错过一次传输糟得多——
 * 后者对面可以再发一次，前者收下的东西没人认领。
 *
 * <p># 为什么是六十秒
 *
 * <p>这个数原来写的是三十秒，理由是「比发送端自己的超时早一点，好让框在对面放弃之前就消失」。
 * 现场把这个理由推翻了：人很多时候不在手机跟前——屏幕朝下扣在桌上、人在厨房——三十秒不够他
 * 走过来拿起手机，于是每一次都白等成拒绝。六十秒的代价是发送端多等半分钟，而它自己也有超时，
 * 真的等不及会先放手；我们到点回一个 401，比让它一直吊着强。所以这里不再追求「早于对面」，
 * 只追求「人来得及」。
 *
 * <p># 2026-11-23：三十秒，并且这次是为了「早于对面」
 *
 * <p>六十秒的代价在真机上露出来了：发送端自己也是六十秒判超时，两边同时到点，我们那条 401
 * 出门时对面已经不听——人看到的是 iPhone 那边「失败」，而不是「已拒绝」，而这两句话在
 * AirDrop 里是两件不同的事。三十秒留出整整半分钟，401 一定先到。
 *
 * <p>时序上这不是拍脑袋：我们这个数从**读完 /Ask 的 body** 开始算，对面的六十秒从它
 * **发出 /Ask** 开始算，中间隔着一次 TLS 往返与解析，本来就已经晚了一截。再加上三十秒对
 * 六十秒的差额，两边真正拉开。
 *
 * <p>代价是「人不在手机跟前」时更容易白等成拒绝（原来正因为这个从三十改成六十）。这一条
 * 是用户 2026-11-23 00:13 明确选的：宁可短，也要让对面看见「已拒绝」。
 */
public final class Confirmation {

    private static final String TAG = "OPAirDrop";

    /** 广播的动作：同意与拒绝。 */
    public static final String ACCEPT = "com.oshare.airdrop.CONFIRM_ACCEPT";
    public static final String DECLINE = "com.oshare.airdrop.CONFIRM_DECLINE";

    /**
     * 广播里带的键。
     *
     * <p>名字还叫 {@code id}——它从第一天起就是这个意思，改名只会让
     * {@link DecisionReceiver} 和已经装上的旧通知对不上。它现在装的是一个 session 字符串。
     */
    public static final String EXTRA_ID = "id";

    private static final String CHANNEL = "confirm";

    /** 通知 id 的起点。同一个时刻可能不止一笔，靠编号错开。 */
    private static final int NOTIFICATION_BASE = 0x0A20;

    /**
     * 等人回答多久的回落值。表读不出来时用这个数，所以它必须和表里的默认值一样。
     */
    private static final long TIMEOUT_MS = 25_000;

    /**
     * 等人回答多久——表里是 {@code receive.decision_timeout_ms}，上面是它成为一行之前的数。
     *
     * <p>这个数进文案（{@link #parse}）、进等待（{@link #ask}），也进卡片那条路
     * （{@code ReceiveHost}）——一个数，三个地方，都在这里取，因为「通知上说六十秒、实际
     * 五秒就放弃」这种错只有分开取才做得出来。
     */
    public static long decisionTimeout(Context context) {
        // 用户 2026-11-27 明确要求：邀请卡**只有人按了按钮才消失**，不能自动消失。
        // 原来这里是表里的 25 秒（{@code receive.decision_timeout_ms}），到点自动拒绝并撤卡——
        // 真机日志里「卡片弹出 → 24.5 秒后被 removeLiveAlert 撤掉、连胶囊一起没了」就是它。
        // 现在固定成一个足够大的值：对端的等待由它自己超时，我们这边一直挂着等人来点。
        return NO_TIMEOUT_MS;
    }

    /**
     * 「一直等」的上限。
     *
     * <p>不是真正的无限：一条邀请会占住一条 serving 线程（`Listener` 的 PEERS=8 槽位），
     * 24 小时足够覆盖任何真实场景（人就在旁边），又不会让一条被遗忘的连接永久占着槽位。
     */
    private static final long NO_TIMEOUT_MS = 24L * 60 * 60 * 1000;

    /** 正在等的那些问题，键是 session。 */
    private static final Map<String, Waiter> OPEN = new ConcurrentHashMap<>();

    private static final AtomicInteger NEXT = new AtomicInteger();

    private Confirmation() {}

    /**
     * 一次邀请里人能读到的两句话。
     *
     * <p>三个表面（通知、卡片、以及将来的任何一个）说的是同一件事，就必须说同样的话。所以
     * 措辞不再散在 {@code post} 里，而是从摘要一次解析出来，谁要谁拿。{@code summary} 是库给
     * 的那一行：{@code "名字\t件数\t字节数\t链接数\t文件名表\t链接表"}，后两段可以没有。
     */
    public static final class Offer {
        /** 对面叫什么。它是「要不要收这个人的东西」的唯一判断依据。 */
        public final String sender;

        /**
         * 这次要发过来的每一份：叫什么、多大。
         *
         * <p>空表有两个来源，而且都对：一次纯链接分享（{@code Items} 有、{@code Files}
         * 没有），或者对面是一个连文件名都不报的老发送端。两种情况下「哪几份」都是真的
         * 不知道，所以调用方说「文件信息未知」，而不是编一个。
         */
        public final List<Item> files;

        /**
         * 这次要发过来几个链接。{@code Items} 非空的 offer 就是它。
         *
         * <p>和 {@link #files} 并列而不是折进去：链接不是文件，收下来也不会是一个文件。
         * 但「一个链接都没有」和「有链接、没有文件」对人是两件不同的事，所以它得单独留着，
         * 让摘要和日志都说得准——把链接分享写成「文件信息未知」，是把我们知道的事说成不知道。
         */
        public final long links;

        /**
         * 这次要发过来的那些链接本身，按对面的顺序。
         *
         * <p>第六个字段才把 URL 送过界。{@link #links} 只说「几个」，而链接这东西的全部
         * 内容就是「哪一个」——收完之后没有文件可以点开，那串地址就是收到的全部。少了它，
         * 卡上会出现「1 个链接」和一颗按不出东西的【打开链接】。
         *
         * <p>它可能比 {@link #links} 短，甚至为空（老库只给五个字段）。两者不一致时以这个
         * 表为准：能点开的只有它。
         */
        public final List<String> urls;

        private final String body;

        /**
         * 等人回答的秒数。倒计时每一帧都要用它，所以它跟着 Offer 走，而不是让卡片那边
         * 再算一遍——两处各写一个数，注水的那一处迟早会说谎。
         */
        private final int seconds;
        /**
         * 每一份都声明了大小吗。实况（.pvt 目录）与混合场景 iPhone 只对普通文件报
         * {@code FileSize}——此时第三字段的总数只是**部分**，拿它当分母会画出「100%
         * 还在传」的假进度（2026-11-26 实测：5 张混合报 7.8 MB，实际 30 MB+）。
         */
        public final boolean fullySized;

        /** `/Ask` 报的件数。可能大于 {@link #files} 的条数（老发送端不发完整名单）。 */
        public final long declared;

        /** 对方声明的总字节数。**部分值**的情况见 {@link #fullySized}，不要直接当总数显示。 */
        public final long bytes;

        /** 对方机型（`SenderModelName`）。老发送端没有第七字段时为空串，不是 null。 */
        public final String model;

        private Offer(String sender, String model, String body, int seconds,
                      List<Item> files, long links, List<String> urls, boolean fullySized,
                      long declared, long bytes) {
            this.sender = sender;
            this.model = model == null ? "" : model;
            this.body = body;
            this.seconds = seconds;
            this.files = files;
            this.links = links;
            this.urls = urls;
            this.fullySized = fullySized;
            this.declared = declared;
            this.bytes = bytes;
        }

        /**
         * 第一行。2026-11-29 由「XXX 想给你发文件」改成固定的「隔空投送」。
         *
         * <p>改的理由是**层级**：原来第一行混着两件事——谁发的、要干什么。于是第二行只能
         * 放「几件多大」这种次要信息，而人最先想知道的其实是「这是隔空投送，不是别的通知」。
         * 把「隔空投送」提到标题，「谁 → 什么」都挪到第二行，标题就成了这条通知的身份，
         * 一眼可辨；而原来那句要读到第三行才知道是几张照片还是一个文件。
         */
        public String title() {
            return L10n.tr("隔空投送", "AirDrop", "AirDrop", "AirDrop", "AirDrop");
        }

        /**
         * 第二行：「「设备名」的「机型」想要共享」。
         *
         * <p>机型来自 `/Ask` 的 {@code SenderModelName}（`summary` 的第七个字段）。老发送端
         * 没有第七字段——那时只剩设备名，退化成「「设备名」想要共享」，而不是在句子里留一个
         * 空的「的」。
         *
         * <p>机型为空也要退化：iPhone 在某些状态下只报名字不报型号。
         */
        public String headline() {
            String name = sender == null || sender.isBlank()
                    ? L10n.tr("附近的设备", "附近的裝置", "Nearby device", "近くのデバイス", "근처 기기")
                    : sender;
            if (model == null || model.isBlank()) {
                return L10n.fmt(
                        "「%s」想要共享", "「%s」想要分享", "%s would like to share",
                        "「%s」が共有を希望しています", "'%s'님이 공유하려고 합니다", name);
            }
            return L10n.fmt(
                    "「%s」的「%s」想要共享", "「%s」的「%s」想要分享", "%s's %s would like to share",
                    "「%s」の「%s」が共有を希望しています", "'%s'의 %s이(가) 공유하려고 합니다", name, model);
        }

        /**
         * 第三行：几件、多大、叫什么。
         *
         * <p>2026-11-29 按用户要求重写，四种形状：
         *
         * <ol>
         *   <li>全是照片 → {@code 3 张照片 · 12.4 MiB}</li>
         *   <li>全是视频 → {@code 2 个视频 · 88 MiB}</li>
         *   <li>单个非照片非视频 → {@code 1 个文件 · 2.1 MiB · report.pdf}（带全名与后缀）</li>
         *   <li>其余（多个、或混合格式）→ {@code 4 个文件 · 30 MiB}</li>
         * </ol>
         *
         * <p>大小只在 {@link #fullySized} 时写。实况（`.pvt` 目录）与混合场景下 iPhone 对
         * 目录成员报 {@code FileSize: 0} 而不是缺字段，把部分值当总数会写出「100% 还在传」的
         * 假进度（2026-11-26 实测：5 张混合报 7.8 MB，实际 30 MB+）。所以实况照片在 `/Ask`
         * 阶段**只显示「1 张照片」不带大小**，等 `/Upload` 阶段才拿得到真实字节数——这一点
         * 已在真机上验证过。
         */
        public String detail() {
            // 纯链接不是文件，按它的真名说。这个词原来长在 title() 里（「想给你发链接」），
            // 标题改成固定文案后挪到这里。
            if (linksOnly()) {
                return L10n.fmt("%d 个链接", "%d 個連結", "%d link(s)", "%d 件のリンク", "링크 %d개", links);
            }
            List<Item> files = this.files;
            long count = declared > 0 ? declared : files.size();
            if (count <= 0) {
                return L10n.tr("没有内容", "沒有內容", "No content", "内容がありません", "내용 없음");
            }
            // 名单不全就叫不出类型（老发送端不发名单）。这时只能按件数说。
            boolean typed = !files.isEmpty() && files.size() == count;
            int photos = 0;
            int videos = 0;
            if (typed) {
                for (Item item : files) {
                    if (isPhotoName(item.name)) {
                        photos++;
                    } else if (isVideoName(item.name)) {
                        videos++;
                    }
                }
            }
            boolean allPhotos = typed && photos == count;
            boolean allVideos = typed && videos == count;
            // 单个「既不是照片也不是视频」的文件才报全名：那是人真正需要看见的东西——一个
            // 叫 `发票_2026.pdf` 的文件与一个叫 `IMG_0042.HEIC` 的照片，读法完全不同。
            boolean loneOther = typed
                    && count == 1
                    && photos == 0
                    && videos == 0
                    && !files.isEmpty();
            if (allPhotos) {
                return L10n.fmt("%d 张照片", "%d 張照片", "%d photo(s)", "%d 枚の写真", "사진 %d장", count) + measured();
            }
            if (allVideos) {
                return L10n.fmt("%d 个视频", "%d 部影片", "%d video(s)", "%d 件の動画", "동영상 %d개", count) + measured();
            }
            if (loneOther) {
                // 名字放在最后：前缀（「1 个文件 · 2.1 MiB」）每一项都是定长信息，读的人先扫它，
                // 再看名字。反过来名字一长就把大小挤到看不见的地方。
                return L10n.tr("1 个文件", "1 個檔案", "1 file", "1 件のファイル", "파일 1개") + measured() + " · " + files.get(0).name;
            }
            return L10n.fmt("%d 个文件", "%d 個檔案", "%d file(s)", "%d 件のファイル", "파일 %d개", count) + measured();
        }

        /** 「 · 12.4 MiB」，只有每一份都报了大小才有。 */
        private String measured() {
            return fullySized && bytes > 0 ? " · " + size(bytes) : "";
        }

        /**
         * 完成卡第二行：{@code 已接收「X」共享的} 或 {@code 已发送到「X」}。
         *
         * <p>2026-11-29 与邀请卡的 {@link #headline()} 成对：那个说的是「想要共享」，
         * 这个说的是「已共享完」。两处都带「」把名字圈出来——名字是对方起的，可能含空格、
         * 可能就是一个普通词，不加引号会和句子读串。
         *
         * @param received {@code true} 是接收侧（我们收到的），{@code false} 是发送侧
         */
        public String doneHeadline(boolean received) {
            String name = sender == null || sender.isBlank()
                    ? L10n.tr("附近的设备", "附近的裝置", "Nearby device", "近くのデバイス", "근처 기기")
                    : sender;
            return received
                    ? L10n.fmt("已接收「%s」共享的", "已接收「%s」分享的", "Received from %s", "「%s」から受信しました", "'%s'(으)로부터 수신됨", name)
                    : L10n.fmt("已发送到「%s」", "已傳送至「%s」", "Sent to %s", "「%s」に送信しました", "'%s'(으)로 전송됨", name);
        }

        /**
         * 这次是不是「只有链接」。
         *
         * <p>{@code files} 为空还有另一个来源：一个连文件名都不报的老发送端。那时
         * {@link #links} 是零，所以这里不会把它误认成链接分享。
         */
        private boolean linksOnly() {
            return files.isEmpty() && links > 0;
        }

        /**
         * 旧的一行正文，保留给日志与既有调用方。
         *
         * <p>2026-11-29 起卡片显示拆成 {@link #headline()} 与 {@link #detail()} 两行，这个方法
         * 不再是「屏幕上那句话」。它还留着是因为 {@code invite built:} 那行日志一直用它做
         * 对照——排查「卡片为什么说成这样」时，需要一处能一眼看全的文本。
         */
        public String body() {
            return headline() + " · " + detail();
        }

        /**
         * 同一句正文，把倒计时那个数字换成 {@code left}。
         *
         * <p>数字长在句子里，不是挂在句尾——「还有 58 秒」是一句旁注，「58 秒后无人应答将
         * 自动拒绝」是这件事本身的规则，人扫一眼就知道不点会怎样。
         */
        public String body(int left) {
            // 倒计时已彻底移除（2026-11-27 用户要求）：这句话只保留正文，不再拼任何秒数。
            // 方法留着是因为调用点都走 body()；下次清理时可以直接删掉这个重载。
            return body;
        }
    }

    /**
     * 一封邀请里的其中一份。
     *
     * <p>和传输完成之后那份的区别只有一个：这里没有落点。还没收，当然还没存到哪儿。
     *
     * <p>{@code size} 为负是「对面没说」，不是「零字节」。文件夹条目从来不带字节数，而
     * 一份真的空文件是 0——这两个在话里必须说得不一样，所以用负数表示未知。
     */
    public static final class Item {
        public final String name;
        public final long size;

        public Item(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    /**
     * 把库给的那一行摘要解析成两句人话。
     *
     * <p>{@code timeoutMs} 是这次邀请的寿命（{@link #decisionTimeout}）。它进文案是因为
     * 那句话得跟实际到点时刻对得上：写死「六十秒」而设置里是五秒的话，人会在第 5 秒看见
     * 一张卡自己变成「已放弃」，而卡上刚刚还说六十秒。
     */
    public static Offer parse(String summary, long timeoutMs) {
        String[] field = summary == null ? new String[0] : summary.split("\t", -1);
        String sender = field.length > 0 && !field[0].isBlank()
                ? field[0]
                : L10n.tr("附近的设备", "附近的裝置", "Nearby device", "近くのデバイス", "근처 기기");
        long declared = count(field, 1);
        long bytes = Math.max(count(field, 2), 0);
        long links = Math.max(count(field, 3), 0);
        // 纯链接分享是一个 `Files` 为空、`Items` 非空的 offer。只说件数会把它写成「0 个
        // 文件」——一句「没东西可收」的话，而人正是在这一刻决定收不收。
        StringBuilder what = new StringBuilder();
        if (declared != 0 || links == 0) {
            what.append(tally(entries(field, 4), declared));
        }
        if (links > 0) {
            if (what.length() > 0) {
                what.append(L10n.tr("、", "、", ", ", "、", ", "));
            }
            what.append(L10n.fmt("%d 个链接", "%d 個連結", "%d link(s)", "%d 件のリンク", "링크 %d개", links));
        }
        // 「当作拒绝」和结果页那句「已放弃」是两句话说了两件事。人没看见这条邀请、或者看见了
        // 还没来得及伸手，都不等于他拒绝了——发送端拿到的是同一个 401，但屏幕上说什么由这里
        // 决定。到点之后那张卡写的是「已放弃」，所以在还没到点的时候就得是同一句话。
        // 总大小只在「每一份都声明了大小」时才显示：实况（.pvt 目录）与混合场景下
        // iPhone 只对普通文件给 FileSize，把部分值当总大小会误导人（2026-11-26 实测：
        // 5 张混合只报 7.8 MB，实际 30 MB+；2 张「JPG + 实况」报 2.7 MB，实际 12.2 MB）。
        //
        // 判据是 **size <= 0**，不是 size < 0：/Ask 里 `.pvt`（还有其它目录成员）报的是
        // `FileSize: 0` 而**不是缺字段**，把它当成「一份 0 字节的文件」会让上面那两句相加
        // 恰好剩下普通文件的大小，看起来像个正常总数——这正是 2.7 MB 的来源。
        // 真实的 0 字节文件在分享面板里选不出来，所以这个判据不会误伤。
        boolean allSized = !entries(field, 4).isEmpty();
        for (Item item : entries(field, 4)) {
            if (item.size <= 0) {
                allSized = false;
                break;
            }
        }
        Offer built = new Offer(sender,
                // 第七字段是机型；老发送端只有六个字段，那时按没有处理（空串）。
                field.length > 6 ? field[6] : "",
                what + (allSized && bytes > 0 ? " · " + size(bytes) : ""),
                (int) seconds(timeoutMs), entries(field, 4), links, urls(field, 5), allSized,
                declared, bytes);
        // 这一行是为了回答「卡片上为什么还是六十秒」：它把**解析出来**的秒数与那张卡最终
        // 会显示的第二行一起打出来。如果这里已经是 30 而屏幕上仍是 60，那问题就在卡片
        // 之后（旧卡没收掉、或者另有投递路径）；如果这里还是 60，就说明 decisionTimeout
        // 读到的不是我们以为的那个数。
        Log.i(TAG, "invite built: " + timeoutMs + " ms -> \"" + built.body() + "\"");
        return built;
    }

    /**
     * 第六个字段：{@code 地址<RS>地址…}。
     *
     * <p>和第五个字段用同一个分隔符，理由也一样（见 {@link #entries}）。地址里的分隔符由
     * 库那一侧替换掉了，所以这里切一刀就是切对了。
     *
     * <p>空条目跳过。一个空格子不是「一个空链接」，它是「这一格没有」——把它当成地址传下去
     * 只会得到一次打不开的跳转。
     */
    private static List<String> urls(String[] field, int at) {
        if (field.length <= at || field[at].isEmpty()) {
            return Collections.emptyList();
        }
        List<String> list = new ArrayList<>();
        for (String entry : field[at].split("\u001e", -1)) {
            if (!entry.isBlank()) {
                list.add(entry);
            }
        }
        return list;
    }

    /**
     * 一次邀约的件数说明（2026-11-26 用户定的规格）：全部是照片说「N 张照片」，全部是
     * 视频说「N 个视频」，其余（纯其他、或照片视频混在一起）说「N 份文件」——混合时
     * 不分类，只报总数。iCloud 的实况照片在归档里是 {@code IMG_x.pvt} 包，算一张照片。
     *
     * <p>类型只认得出名字的那几份：老发送端不发名单（{@code entries} 为空）或者名单
     * 比 {@code declared} 短时，按「分不出来」处理，落回「N 份文件」。
     */
    public static String tally(List<Item> items, long declared) {
        List<String> names = new ArrayList<>(items.size());
        for (Item item : items) {
            names.add(item.name);
        }
        return tallyNames(names, declared);
    }

    /** 同上，收名字表（完成通知那份「收到 N 张照片」也用它）。 */
    public static String tallyNames(List<String> names, long declared) {
        long total = declared < 0 ? names.size() : declared;
        if (names.isEmpty() || names.size() != total) {
            String n = declared < 0 ? "?" : Long.toString(declared);
            return L10n.fmt("%s 份文件", "%s 個檔案", "%s file(s)", "%s 件のファイル", "파일 %s개", n);
        }
        int photos = 0;
        int videos = 0;
        for (String name : names) {
            if (isPhotoName(name)) {
                photos++;
            } else if (isVideoName(name)) {
                videos++;
            }
        }
        if (photos == total) {
            return L10n.fmt("%d 张照片", "%d 張照片", "%d photo(s)", "%d 枚の写真", "사진 %d장", photos);
        }
        if (videos == total) {
            return L10n.fmt("%d 个视频", "%d 部影片", "%d video(s)", "%d 件の動画", "동영상 %d개", videos);
        }
        return L10n.fmt("%d 份文件", "%d 個檔案", "%d file(s)", "%d 件のファイル", "파일 %d개", total);
    }

    private static boolean isPhotoName(String name) {
        switch (extension(name)) {
            case "jpg": case "jpeg": case "jpe": case "png": case "gif": case "webp":
            case "bmp": case "heic": case "heif": case "avif": case "dng": case "tif":
            case "tiff": case "raw": case "cr2": case "nef": case "arw": case "orf":
            case "rw2": case "pvt":
                return true;
            default:
                return false;
        }
    }

    private static boolean isVideoName(String name) {
        switch (extension(name)) {
            case "mp4": case "mov": case "m4v": case "mkv": case "webm": case "3gp":
            case "3g2": case "avi": case "wmv": case "flv": case "mpg": case "mpeg":
            case "ts": case "mts": case "m2ts":
                return true;
            default:
                return false;
        }
    }

    private static String extension(String name) {
        String file = name == null ? "" : name;
        int slash = file.lastIndexOf('/');
        if (slash >= 0) {
            file = file.substring(slash + 1);
        }
        int dot = file.lastIndexOf('.');
        return dot <= 0 ? "" : file.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    /** 一个超时写成整秒，给文案用。 */
    private static long seconds(long timeoutMs) {
        return Math.max(1, Math.round(timeoutMs / 1000.0));
    }

    /**
     * 第五个字段：{@code 名字<US>大小<RS>名字<US>大小…}。
     *
     * <p>没有这个字段、或者它是空的，都是一个空表。老库只给四个字段，而一次链接分享的
     * 第五个字段本来就该是空的——两种情形对这里的意思一样：哪几份，不知道。
     *
     * <p>名字里的分隔符由库那一侧就替换掉了（见 {@code summary_of}），所以这里按分隔符
     * 切开就是切对了，不需要再猜。
     */
    private static List<Item> entries(String[] field, int at) {
        if (field.length <= at || field[at].isEmpty()) {
            return Collections.emptyList();
        }
        List<Item> items = new ArrayList<>();
        for (String entry : field[at].split("\u001e", -1)) {
            if (entry.isEmpty()) {
                continue;
            }
            String[] pair = entry.split("\u001f", -1);
            // 名字为空说明对面发来一个没有 FileName 的条目。给一个能读的占位，而不是让
            // 卡片上出现一个空白行——那看起来像渲染坏了，而不是像对面没说。
            String name = pair[0].isBlank()
                    ? L10n.tr("文件", "檔案", "File", "ファイル", "파일")
                    : pair[0];
            items.add(new Item(name, pair.length > 1 ? count(pair, 1) : -1));
        }
        return items;
    }

    /** 问一次，并阻塞到有人回答或超时。没有 session 可用时（老路径）自己起一个。 */
    public static boolean ask(Context context, String summary) {
        return ask(context, "confirm-" + NEXT.incrementAndGet(), summary);
    }

    /**
     * 问一次，并阻塞到有人回答或超时。
     *
     * <p>会阻塞调用线程：调用它的是服务连接的那条线程，不是主线程。
     *
     * <p>{@code session} 是这个问题在两个进程里的同一个名字。同一个 session 再问一次会覆盖
     * 上一次挂着的通知，而不是叠一条新的——重问只该改内容，不该多出一个框。
     */
    public static boolean ask(Context context, String session, String summary) {
        long timeoutMs = decisionTimeout(context);
        Offer offer = parse(summary, timeoutMs);
        Waiter waiter = new Waiter(session, offer,
                NOTIFICATION_BASE + (NEXT.incrementAndGet() % 32));
        Waiter previous = OPEN.put(session, waiter);
        if (previous != null) {
            // 上一次还挂着：让停在它上面的那条线程按拒绝走掉，别把同一个问题问两遍。
            previous.accepted = false;
            previous.latch.countDown();
        }
        long askedAt = System.currentTimeMillis();
        try {
            post(context, session, waiter.notification, offer);
            waiter.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            Log.i(TAG, "confirm " + session + " " + (waiter.accepted ? "accepted" : "declined")
                    + " after " + (System.currentTimeMillis() - askedAt) + " ms");
            return waiter.accepted;
        } catch (InterruptedException interrupted) {
            // 接收端正在被关掉：按拒绝处理，并把中断还回去，让上层知道它该退出。
            //
            // 这一行也留着：服务端只有一条线程，中断标志一旦被置上就没人清，之后每一次
            // `await` 都会立刻抛出来——症状是「每个传输都被拒收」，而原因在这一行里。
            Log.i(TAG, "confirm " + session + " interrupted after "
                    + (System.currentTimeMillis() - askedAt) + " ms");
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException unavailable) {
            // 通知发不出去（渠道被禁用、系统拒收）：没有人会被问，所以不能收。
            //
            // 这一行是必须的，不是顺手加的：走这条路的结果是「每一次传输都被拒收」，
            // 而对端只会看到 401，本机什么也不显示。没有它，故障现场只剩一个「怎么发
            // 都发不过来」的抱怨。
            Log.w(TAG, "confirm " + session + " could not be shown: " + unavailable, unavailable);
            return false;
        } finally {
            OPEN.remove(session, waiter);
            cancel(context, waiter.notification);
        }
    }

    /**
     * 按钮的回调入口。重复回答、或者回答一个已经超时的问题，都不做任何事。
     *
     * <p>两条来路：通知上的按钮走 {@link DecisionReceiver}，卡片上的按钮由
     * {@link ReceiveHost} 送进来。它们带着同一串字符，所以这里不需要知道人在哪个表面上按的。
     */
    public static void answer(String session, boolean accepted) {
        if (session == null) {
            return;
        }
        Waiter waiter = OPEN.remove(session);
        if (waiter == null) {
            return;
        }
        Log.i(TAG, "confirm " + session + (accepted ? " accepted" : " declined") + " by the person");
        waiter.accepted = accepted;
        waiter.latch.countDown();
    }

    /** 这个请求还在等吗。给测试和排查用。 */
    public static boolean waiting(String session) {
        return session != null && OPEN.containsKey(session);
    }

    /** 一个等着被回答的问题。 */
    private static final class Waiter {
        public final String session;
        public final Offer offer;
        public final int notification;
        public final CountDownLatch latch = new CountDownLatch(1);
        public volatile boolean accepted;

        public Waiter(String session, Offer offer, int notification) {
            this.session = session;
            this.offer = offer;
            this.notification = notification;
        }
    }

    private static void post(Context context, String session, int notification, Offer offer) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) {
            // 没有通知服务就是没有人会被问到，和发不出去是同一件事，但这里的现场更早。
            Log.w(TAG, "confirm " + session + ": no notification manager");
            return;
        }
        if (manager.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL,
                    L10n.tr("接收确认", "接收確認", "Receive Confirmation", "受信確認", "수신 확인"),
                    NotificationManager.IMPORTANCE_HIGH);
            // 高优先级是必要的：这一条过期就作废，人得当场看见。
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }

        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                // 三行：身份 / 谁要共享 / 共享什么。2026-11-29 改成这个结构，见
                // Offer.title()、headline()、detail() 各自的注释。
                .setContentTitle(offer.title())
                .setContentText(offer.headline())
                // BigText 吃三行：ContentText 只有一行，标题之外的那两行都靠它。
                // 行与行之间用换行而不是空格——这三行是三个层级，不是一句话。
                .setStyle(new Notification.BigTextStyle()
                        .bigText(offer.headline() + "\n" + offer.detail()))
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(
                        null, L10n.tr("接受", "接受", "Accept", "受け入れる", "수락"), action(context, session, true, notification)).build())
                .addAction(new Notification.Action.Builder(
                        null, L10n.tr("拒绝", "拒絕", "Decline", "辞退", "거절"), action(context, session, false, notification)).build());
        manager.notify(notification, builder.build());
        Log.i(TAG, "confirm " + session + " posted as " + notification + ": "
                + offer.title() + " / " + offer.body());
    }

    /**
     * 「接收 / 拒绝」两个按钮的落点，给不是这条通知的另一个表面用（今天就是流体云那张卡）。
     *
     * <p>复用的是同一个 {@link DecisionReceiver} 与同一串 session：从哪个表面按下去，答案都
     * 落到同一个闩上，而那个闩在 {@code ReceiveHost} 手里。requestCode 固定成一对常量，是因为
     * 云端卡一次只有一张——按通知 id 派生反而会和通知那条路撞号。
     */
    public static PendingIntent decision(Context context, String session, boolean accepted) {
        return action(context, session, accepted, accepted ? 0x0B01 : 0x0B02);
    }

    private static PendingIntent action(Context context, String session, boolean accepted,
                                        int notification) {
        Intent intent = new Intent(context, DecisionReceiver.class)
                .setAction(accepted ? ACCEPT : DECLINE)
                .putExtra(EXTRA_ID, session);
        // 编号进 requestCode：两个动作、多个并发请求，用同一个 requestCode 会互相覆盖。
        // 2026-11-27 真机：两条邀请同时在场时，后发那条的按钮点了没反应——原本 requestCode 只按动作算，
        // 配 FLAG_UPDATE_CURRENT 会让两张卡共用一个 PendingIntent，后建的覆盖先建的 session。
        // 把 session 折进来：同一条邀请的同一动作永远同值，不同邀请互不相同。
        int requestCode = (notification * 2 + (accepted ? 1 : 0)) * 131
                + (session.hashCode() & 0xFFFF);
        return PendingIntent.getBroadcast(
                context, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void cancel(Context context, int notification) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.cancel(notification);
        }
    }

    /** 摘要里第 {@code at} 个字段的值；缺字段或者不是数字都给 -1，让调用方自己决定说法。 */
    private static long count(String[] field, int at) {
        if (field.length <= at || field[at].isBlank()) {
            return -1;
        }
        try {
            return Long.parseLong(field[at].trim());
        } catch (NumberFormatException notANumber) {
            return -1;
        }
    }

    /**
     * 全项目只有这一种字节读法（评审 4.2 曾有三份，单位还不统一）：
     * {@link Explains#bytes}，1024 进制、KiB/MiB、恒一位小数。
     */
    private static String size(long bytes) {
        return Explains.bytes(bytes);
    }
}
