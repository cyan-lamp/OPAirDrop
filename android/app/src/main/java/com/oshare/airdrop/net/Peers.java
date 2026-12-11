package com.oshare.airdrop.net;

import com.oshare.airdrop.Identity;

import com.oshare.airdrop.App;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.Native;
import com.oshare.airdrop.SendActivity;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.net.DatagramPacket;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 找附近能收 AirDrop 的对端。
 *
 * <p># 为什么用 Java 的 socket，而报文交给 Rust
 *
 * <p>「在哪块网卡上找」是这一层唯一知道、而协议层无法知道的事：对端可能在 {@code awdltun0}
 * 上（AWDL，iPhone 唯一认的那条链路），也可能在 {@code wlan0} 上（同一局域网内的 Mac）。
 * 两条路问的不是同一个组播组——前者是 {@code ff02::fb}，后者是 {@code 224.0.0.251}——
 * 所以地址族跟着网卡走。
 * 组播组的加入、网卡的挑选、组播锁，全是 Android 的活。反过来，DNS 报文的名字压缩和各种
 * 越界，{@code crates/mdns} 已经带着测试做过一遍，所以这里只把字节交给
 * {@link Native#mdnsRecords(byte[])} 去读。
 *
 * <p># 为什么不返回「设备」，而是返回「记录」
 *
 * <p>一台设备不在一个报文里。PTR 说有这么个实例，SRV 说它监听哪个端口、主机名是什么，
 * A/AAAA 才给出地址，TXT 里才有型号——这四样常常分两三个报文到，顺序也不定。谁要是按
 * 「一个报文一台设备」去拼，就会漏掉大半；按「凑齐了才算」去拼，就会永远凑不齐。所以
 * Rust 只报它看见的记录，这里的 {@link #absorb} 负责把它们按实例名归拢。
 *
 * <p># 生命周期
 *
 * <p>一次浏览一个线程，{@link #stop} 之后线程在 1 秒内退出（接收超时就是这么久）。页面关掉
 * 就停：没人看着的组播订阅是耗电，也是「为什么这个应用在后台还在发包」的答案。
 */
public final class Peers {

    private static final String TAG = "OPAirDrop";

    /** mDNS 的端口。数字本体在 {@link MdnsLink.Channel#PORT}。 */
    private static final int PORT = MdnsLink.Channel.PORT;


    /** 服务类型后缀：实例名去掉它才是给人看的名字。 */
    private static final String SUFFIX = "._airdrop._tcp.local";

    /**
     * 手上有可连的对端时，多久重问一次。对端掉线时 ARP/AWDL 都不会通知，只能靠反复问。
     *
     * <p>1 秒（原 2 秒）：抓包确认 iPhone 是应答查询的（查询后 0.5–0.8 秒回），所以问得勤一点，
     * 打开 AirDrop 后发现自己快一倍。耗电代价很小——一条 40 字节的组播，每秒一次。
     */
    private static final long ASK_EVERY_MS = 1000;

    /**
     * 一台可连的都没有时，多久重问一次。
     *
     * <p>这一档专为「一开就看见」：手上空的，最坏情况是「它刚开、我刚问过」，白等一整秒。300
     * 毫秒把这段空白压到感觉不出来。代价是空列表期间每秒三条约 40 字节的组播——只有在面板开着
     * 且什么都没找到时才是这个节奏，一旦有人立刻退回一秒。
     */
    private static final long ASK_EAGER_MS = 300;

    /**
     * 连着几次敲不通才认它走了。
     *
     * <p>「敲不通」在这条链路上不是一种解释，是好几种：AirDrop 关了、设备走了、SYN 被 AWDL 的
     * 时隙调度吃了、**端口的接收窗口这一刻就是关着的**。前两种该删，后两种不该。两次是最小的能
     * 区分「丢一包」和「根本不在」的样本数，而代价只有 {@link #KNOCK_EVERY_MS}（600 毫秒）
     * ——比 20 秒便宜三十倍。
     *
     * <p>但两次敲空**不足以**判死，还得看它有没有在说话，见 {@link #QUIET_BEFORE_GONE_MS}：
     * 一台不停宣告的 iPhone 可以让 8770 关着而自己一直在，那时按敲空删除就是纯粹的闪烁。
     */
    /**
     * 敲空几次认它走了。
     *
     * <p>2026-11-30：2 → 3。敲门现在不看安静（见 {@code LivenessState.knockDue}），两次样本
     * 之间只隔 400 ms，端口偶发一次拒绝就会让一台在身边的 iPhone 闪一下。三次把窗口拉到
     * 1.2 秒，而用户要的 1~2 秒仍然满足。
     */
    private static final int KNOCK_FAILS = 4;

    /**
     * 端口守望多久问一次 8770。
     *
     * <p># 它补的是 mDNS 看不见的那两个沿
     *
     * <p>2026-11-19 19:15 那次两端同时记录（App 日志 + 从设备侧每 0.8 秒 {@code nc -6 -z … 8770}），
     * 两个沿第一次都有数：
     * <pre>
     * 19:15:44.93  8770 关（r=0→1）
     * 19:15:46.37  它说的最后一包 mDNS   ← 端口已经关了，它又替自己说了 1.44 秒
     * 19:15:48.78  dropped              ← 3.9 秒，后面这 2.4 秒是我自己的静默等待加两次敲门
     * 19:15:59.84  8770 开（r=1→0）
     * 19:16:02.48  suspect（记录这才回来）
     * 19:16:02.73  ready                ← 2.9 秒，这 2.6 秒里我按 300 毫秒一档问了 8–9 次，无人应答
     * </pre>
     *
     * <p>两段浪费长在同一个地方：**我只看 mDNS**。关掉之后它有 1.44 秒余温，打开之后要 2.6 秒
     * 才答得上话，而这两段时间里端口的状态早就翻过去了。端口是内核态的事实，让它来说「沿在哪」，
     * 比等对端开口早得多。
     *
     * <p>1 秒是取样周期。判死仍要 {@link #KNOCK_FAILS} 两次独立样本，所以丢一拍不影响结论，
     * 只让「走了」晚一秒被发现；而每台每秒一个 SYN、且只在面板开着时才发，代价比 mDNS 自己
     * 一秒一次的查询还小。
     *
     * <p>周期是「两次取样的间隔」，不是「睡多久」：探测本身是阻塞的（{@link #WATCH_TIMEOUT_MS}），
     * 固定睡 1 秒会让真实周期变成 1 秒 + 探测耗时，相位一路往后漂。19:28 那一轮端口
     * {@code 35.774} 就开了，守望 {@code 37.808} 才看见它——2.03 秒，比一个周期还长，漂掉的那
     * 一截就藏在这里。
     */
    private static final long WATCH_EVERY_MS = 250;
    private static final long WATCH_ASK_EVERY_MS = 1_000;
    private static final int RECALL_TIMEOUT_MS = 600;
    private static final long RECALL_COOLDOWN_MS = 1_500;

    /**
     * 一台被敲门证死之后，这个地址的那个「死」字保留多久。
     *
     * <p># 它治的是「删了又回来」
     *
     * <p>2026-11-19 18:16 的日志里，关掉 AirDrop 之后那台 iPhone 回来了四趟：
     * <pre>
     * 18:16:42 dropped … after 2 unanswered knocks (6504 ms of mDNS silence)
     * 18:16:45 ready   … 16 seconds later, same name, same address
     * 18:16:52 dropped … 2 unanswered knocks
     * 18:16:55 ready   …
     * </pre>
     * 每一趟它都答了完整的 SRV/TXT/A。也就是说 <b>AirDrop 关了之后，iOS 的 mDNS 应答器还会
     * 拿缓存把它的服务记录继续答一阵子</b>——A 记录、SRV 都还在，只有 8770 那个端口真的没人接了。
     * 这两种信号打架时，能当判据的只有后者：端口是内核态的事实，缓存应答只是它还没来得及
     * 忘掉自己说过什么。
     *
     * <p>所以删掉的那一刻给地址记一个墓碑，之后这条地址上的记录再怎么齐全，也只能先进
     * {@link Peer#unproven}——不上列表，先敲一次门。敲通就当场撤销、立刻显示；敲不通就继续
     * 当它走了。墓碑过期之后一切照旧，免得一次历史结论压住一台真的回来的设备。
     *
     * <p>两分钟是「缓存应答不会活这么久」的量级：真机那四趟波动持续了 31 秒。而 AirDrop
     * 重新打开时记录一到就会被敲通，所以这个长度不会让人等——只影响「多久之后不再追究」。
     */
    /** 上一次打「三种新鲜度」那行的时刻，见 {@link #expire()} 里的标定块。 */
    private long lastSeenTrace;

    /** 上次记日志时那一串「谁在、在哪」。 */
    private static final long BURIED_MS = 120_000;

    /**
     * 一台设备的隔空投送服务「多久没给出正面证据就不再上屏」。
     *
     * <p>正面证据只有两种：它答了我们的 mDNS 查询（{@link Peer#seenAt}），或 8770 接通了
     * （{@link Peer#portAt}）。RST 不算——用户关掉 AirDrop 之后它照样回 RST，按 RST 续命
     * 就会「对方早关了，这边还挂着」（2026-11-27 下午的现场）。
     *
     * <p>取 4.5 秒的理由：发送页开着时我们每 0.3–1 秒问一次，实测 iPhone 的应答节奏
     * 1090 ms（`browse: rhythm: … speaks every 1090 ms`）；4.5 秒是四个应答周期，够容两次
     * 丢包与一次应答器休眠，又短到人关掉 AirDrop 之后几乎立刻看见那格消失。
     */
    /**
     * 一台设备的隔空投送服务「多久没给出正面证据就不再上屏」。
     *
     * <p>正面证据只有两种：它答了我们的 mDNS 查询（{@link Peer#seenAt}），或 8770 接通了
     * （{@link Peer#portAt}）。
     *
     * <p># 12 秒是怎么来的（2026-11-27 定，别再猜）
     *
     * <p>参考实现是我们能拿到的最硬的证据：Google Mosey（Quick Share 的 AWDL 提供者）判
     * 对端过期的宽限期 = `availability_period(16 TU) × 96 = 1.572864 s`（NDK 反汇编见
     * Weverses 的 `patch-mosey-peer-grace.py`；他们把乘数改成 384 → **6.29 s** 以容忍 iPhone
     * 抖动）。这说明「判离场」本来就是超时，业界取值 1.6–6.3 秒。
     *
     * <p>但他们用的是对端在 **AWDL 广告里声明的 availability period**，稳定在 16 TU；
     * 我们能用的是 mDNS 应答，实测最长空窗 **11.1 秒**（我们自己的真机曲线）。所以窗口取
     * 12 秒 = 11.1 × 1.08 的余量：放着不动不消失；关掉 AirDrop 后约 12 秒清除。
     *
     * <p>**不能更短**——短于 11.1 秒必然误删（这一整天反复验证过）。想更快只有一条路：
     * 让对端答得更勤（我们能做的只有“更勤地问”和“组播+单播双发”）。
     */
    public static final long SERVICE_WINDOW_MS = 4_000;

    /**
     * 只收到 RST（设备在链路上、8770 没开）时，那格还留多久。
     *
     * <p>30 秒是取舍：短了会「放一会儿就消失」（用户 12 点的反馈），长了会「AirDrop 早关了还挂着」。
     * 这个窗口里格子仍然可点——点下去会走「被拒 → 自动唤醒重试 3 次」，若对面其实开着，多半能发成。
     */
    public static final long LINK_WINDOW_MS = 30_000;

    /**
     * 连发几个预热的空包。三个，因为内核的未解析队列默认只留三个。
     *
     * <p>第一个包触发 NS，后两个排进队列，等 NA 一来三个一起出去——这条路径上丢一个包太常见
     * （见下），多两个的代价是零。
     */
    private static final int WARM_PULSES = 3;

    /** 预热打的端口，RFC 863 的 discard。对面不监听也无所谓，见 {@link #WARM_PULSES}。 */
    private static final int WARM_PORT = 9;

    /**
     * 同一条地址多久之内不重复预热，毫秒。
     *
     * <p>邻居条目在 REACHABLE 之间是 30 秒（{@code base_reachable_time}），过了变 STALE——
     * STALE 不阻塞发包（内核对 STALE 的做法是先把包发出去、同时补一条 NS），所以预热一次能
     * 顶一整段。这个数定得比 30 秒短，是因为旧条目会被回收，没必要赌它一定在；又比「人挑文件」
     * 长得多，所以面板开着的十几秒里每台设备只会被预热一次。
     */
    private static final long WARM_EVERY_MS = 20_000;

    /**
     * 静默超过多久，就对这台对端单独问一句（单播）。
     *
     * <p>1.5 秒：它健康时约每秒说一次话，1.5 秒还没声音说明至少漏了一包，这时候叫它一声最
     * 划算；再短就变成每秒额外一次单播，白占空口——而 AWDL 的空口时间正是丢包的原因之一。
     * 见 {@link #prompt}。
     */
    private static final long PROMPT_AFTER_MS = 1_500;

    /**
     * 量节奏时，短于这个的间隔不采样。
     *
     * <p>同一轮应答常被拆成 PTR/SRV/TXT 几个包，前后只差几毫秒；把它当「它的说话周期」记下来
     * 只是噪音。200 毫秒以下的一律看作同一次说话。
     */
    private static final long QUIET_MIN_MS = 200;

    /**
     * 节奏的平滑系数：新的间隔占多少。
     *
     * <p>0.3 大约是「记住最近三四帧」。取 1 会被一次丢包带到沟里，取 0.05 又跟不上真实变化。
     */
    private static final double RHYTHM_ALPHA = 0.3;

    /**
     * 量节奏时，长于这个的间隔不采样。
     *
     * <p>超过四秒的空白不是它的节奏，是它真的安静过（或者我们自己的查询丢了）。算进平均值只
     * 会让这个数失去意义。
     */
    private static final long RHYTHM_CEIL_MS = 4_000;

    /**
     * 攒够几个间隔就写一行统计。
     *
     * <p>这一行答的是一个靠猜猜不出来的问题：**对端到底隔多久说一次话**。08:05 那一轮的答案
     * 是「答，约每秒一次，从不在问」（{@code q=0 a=5} 每 5 秒），健康时最长安静 752 毫秒。
     * 阈值就是据此定的，见 {@link #EXPIRE_MS}。
     */
    private static final int RHYTHM_SAMPLES = 10;

    /** 一台对端。字段可变，因为它是被几条记录先后填满的。 */
    public static final class Peer {
        /**
         * 实例名，去掉 {@link #SUFFIX}。
         *
         * <p>**这不是给人看的名字**。iPhone 广播的实例名是一串每分钟换一次的不透明 hash，把它
         * 画到界面上就是乱码——早先发送面板正是这么做的，于是先看见一串十六进制，一两秒后它才
         * 变成真名。真名要连上之后问 {@code /Discover} 才有，缓存见 {@link PeerNames}；在那之前
         * 用 {@link #kind()} 顶上。这个字段还剩两个用处：做 {@code peers} 表的键，以及进日志。
         */
        public final String name;
        /** SRV 指向的主机名，同时用作 {@code Host} 头。 */
        public String host = "";
        /** SRV 的端口。0 表示还没收到 SRV。 */
        public int port;
        /** 最合适的那个地址：优先链路本地 IPv6（AWDL 只跑这个）。 */
        public String address = "";
        /**
         * 发现它时用的那块网卡的索引。
         *
         * <p>只对链路本地 IPv6 有用，但那时非它不可：{@code fe80::} 不带「从哪块网卡出去」，
         * 内核不会去尝试，直接回 EINVAL。
         */
        public int scope;
        /** TXT 里的型号，用来在列表里区分「这是台 iPhone 还是 Mac」。 */
        public String model = "";
        /**
         * TXT 里的证书指纹，键名是 {@code h}，用来钉住握手时它出示的那份证书。
         *
         * <p>键名只有一字符是 Apple 定的，不是缩写失误：TXT 是一串两字符起步的短串，常读的
         * 键都短。这里曾经按 {@code phash} 读——一个自造的名字——对谁都不命中，于是每条连接
         * 都落在下面的「没有可比的值」分支上，校验等于是哑的。
         *
         * <p>空串表示没收到这一项——TXT 分几条记录到达，可能只到了型号；也可能是对端没发。
         * 这两种情况在这一侧分不开，所以处理成同一件事：**没有可比的值就不比**，照常连
         * （见 {@code Identity.clientContext}），但发送日志里会记一行。
         */
        public String fingerprint = "";
        /**
         * 最后一次听到它的时刻，{@link System#currentTimeMillis()}。
         *
         * <p>语义是「关于它的任何一条记录到了」，不是「它的字段变了」。这两者以前混在一起：
         * 地址那条记录只在地址变得「更好」时才刷新这个时刻，于是同一台设备反复答同一个地址时，
         * 它明明在应答，却被算成沉默——{@link #expire} 于是把它删掉。
         */
        public long seenAt;

        /**
         * 最后一次「从这个地址收到任意一个包」的时刻。
         *
         * <p>和 {@link #seenAt} 的差别是「答了」与「还在说话」：iPhone 在分享页里会**主动**不停地
         * 问 {@code _airdrop._tcp.local}，那些查询包里一条记录都没有，{@link #absorb} 看不见它们，
         * 于是以前它明明在链路上喊着，我们却按沉默算，两秒半就把它删了——这正是「关了 AirDrop
         * 之后反复闪」和「开着却偶尔消失」同一处病根的两种表现。
         */
        public long heardFrom;

        /**
         * 最后一次「它的 8770 接了我的连接」的时刻。
         *
         * <p>这是全表最硬的一条「还在」：TCP 连得上，就说明这台设备此刻在这条链路上、并且
         * 活着。它必须算进 {@link LivenessState#lastHeard}，否则会出现 2026-11-27 11:49 那种
         * 现场——iPhone 的 8770 每分钟都答得好好的，可它的 mDNS 应答器一声不吭，于是「沉默」
         * 一直涨，20 秒后我们把这台明明连得上的设备从列表里删掉。
         *
         * <p>不更新它就等于只信 mDNS 一种证据；而端口和 mDNS 是两条独立的证据，哪条在场都算在。
         */
        public long portAt;

        /**
         * 最后一次「收到 RST」的时刻：它在链路上活着，但 8770 没开。
         *
         * <p>这条证据只说明「设备在」，**不能**说明「它的隔空投送开着」——用户关掉 AirDrop 之后
         * 它照样回 RST。所以它只用来避免「设备明明在、却被当成走了」的误判（比如留墓碑、
         * 不立刻删表项），**不参与「上不上屏」**，也不续 {@link #portAt} 的命。
         * 上屏判据见 {@link #serviceAlive}。
         */
        public long linkAt;

        /**
         * 最近一次 `/Discover` 的结论：对方**明确拒绝**（{@code ECONNREFUSED}）时置真。
         *
         * <p>这是四条候选判据里唯一成立的：BLE 广播不随 AirDrop 开关变化（实测 90 秒帧数不变）、
         * presence/驱动槽位只代表「在链路」、mDNS 应答最长中断 11.1 秒、goodbye 不存在。
         * 而 `/Discover` 是**直接问它的服务**：连得上就是开着，被拒就是关着——不需要等超时。
         *
         * <p>一旦被拒，列表里那格就该立刻消失；下一次探测成功再立刻回来。
         */
        public boolean serviceDown;

        /**
         * 它的隔空投送服务这一刻还算不算「开着」。
         *
         * <p>三条正面证据任一条成立：它答了我们的 mDNS 查询（{@link #seenAt}）、8770 接通了
         * （{@link #portAt}）、或最近 15 秒内 `/Discover` 成功过（也是刷新 {@link #portAt}）。
         * 反过来，`/Discover` 明确被拒（{@link #serviceDown}）就**立刻**判为关着，不等任何窗口。
         */
        public boolean serviceAlive(long now) {
            // 经过 BLE reknock + 1.15 s 复核窗口仍连续拒连（gone=true），说明对端确实已关
            // AirDrop 而非 20.8 秒周期休眠，立刻隐藏（~1.2 秒离场，对齐 iPhone 体验），不必再苦等 4 秒。
            if (this.gone) {
                return false;
            }
            if (this.reknockAt > 0 && now - this.reknockAt < LivenessState.VERIFY_WINDOW_MS + 1_000) {
                return true;
            }
            return now - Math.max(this.seenAt, this.portAt) < Peers.SERVICE_WINDOW_MS;
        }

        /**
         * 实测出来的「它多久说一次话」，毫秒。0 表示还没测出来。
         *
         * <p>**平滑值，用来读，不用来判。** 判定要的是「最坏情况下它安静多久」，那是
         * {@link #gapMax}，不是平均值：一台每秒说一次、偶尔隔 1.6 秒的设备，平均值看着很健康，
         * 丢一包就安静三秒。所以 {@link #timeout} 拿 {@code gapMax} 算，这里只留给日志和
         * {@code probe:} 那一行——「对端到底是什么行为」的唯一实测记录。
         */
        public long period;

        /** 量到过的间隔里最小、最大的那个，只为日志里那一行统计。0 表示还没量过。 */
        public long gapMin;
        public long gapMax;

        /** 已经量了几个间隔。 */
        public int gaps;

        /**
         * 最后一次「它主动问了一句」的时刻；{@code questions} 是问到几包。
         *
         * <p>查询包和应答包是**两种不同的信号**，这里是它们的分界线：应答受 mDNS 的重复抑制
         * 约束（同一份记录不会答得太勤），所以一台活着的设备可以合法地安静两三秒；而「问」是
         * 它自己在发起，没有抑制，节奏稳得多——iPhone 在分享页里就一直问。
         *
         * <p>所以「它走了没有」这件事要分开判：问答两条流，哪条都不该拿另一条的节奏去套。
         */
        public long askedAt;
        public int questions;

        /** 收到几包应答（含记录的那些）。只为日志里那一行统计。 */
        public int replies;

        /** 「它凑齐地址和端口」这一刻是否已经记过日志。见 {@link #absorb}。 */
        public boolean reported;

        /**
         * 这一轮静默里是否已经单播叫过它一声。
         *
         * <p>只为让日志别刷屏：一次静默叫一次，它一说话就重置。见 {@link #prompt}。
         */
        public boolean prompted;

        /**
         * 这一台正在被敲门（TCP 探测在跑）。
         *
         * <p>没有它，{@link #expire} 每 250 毫秒扫一遍，一次用满 {@link #KNOCK_TIMEOUT_MS} 的
         * 探测就会叠出十几个。探测自己会改 {@link #knocks}，叠着跑等于一个人投两次票。
         */
        public boolean knocking;

        /** 上一次敲门的时刻，用来拉开间隔（{@link #KNOCK_EVERY_MS}）。 */
        public long knockedAt;

        /** 连着敲不通几次。敲通一次归零，见 {@link #knock}。 */
        public int knocks;

        /**
         * 收到 TTL=0 goodbye 或首次端口拒连后触发 BLE reknock 并进入快速 8770 复核的起始时刻（0 表示未在复核）。
         *
         * <p>复核期间设备保持上屏（吸收 iOS 每 ~20.8 秒的自然会话休眠，做到零闪烁）；若在
         * {@link LivenessState#VERIFY_WINDOW_MS} 内重新连上 8770 则立刻清零，若持续拒连满窗口则置
         * {@link #gone} 立刻清屏。
         */
        public long reknockAt;

        /**
         * 敲不通到 {@link #KNOCK_FAILS} 次，已经判定它走了。
         *
         * <p>**它不改「显不显示」，只改「还等不等」。** 这一位没有任何一处参与
         * {@link #snapshot} 或 {@link #connectable()}，列表里那一格在置位之后照旧画着。它省掉的
         * 是 {@link #expire} 里那条 20 秒的沉默阈值：端口已经开口说过「不接」了，没必要再数秒。
         *
         * <p># 置位之后不是立刻删
         *
         * <p>这里原来说「置位之后 expire 立刻删，不再等 {@link #CONNECTABLE_MS}」，现在不成立了。
         * {@code expire} 先看 {@code now - lastHeard(peer)}：不到 {@link #QUIET_BEFORE_GONE_MS}
         * 就<b>留着不删，而且故意不清这一位</b>——端口那笔账是真的，只是还没到能动手的时候；
         * 这段时间里它要是开口，{@link #alive} 会把这一位翻回去。过了 3 秒才立碑删除。
         * 3 秒是 19:50 那四次「一删一放」换来的数字，理由全在 {@link #QUIET_BEFORE_GONE_MS}。
         *
         * <p># 它写入哪里
         *
         * <p>一处写 {@code true}：{@link #knock} 连续 {@link #KNOCK_FAILS} 次敲不通。
         *
         * <p>五处写 {@code false}，把「它还在」的所有证据来源都覆盖上：
         * <ul>
         *   <li>{@link #knock} 敲通——内核握手，全表最硬的一条证据；</li>
         *   <li>{@link #alive} 端口守望敲通——每秒一次的同一类证据，存在的意义是别让一次瞬时
         *       丢包留下的那个 1 一直挂在账上；</li>
         *   <li>{@link #receive} 收到它任何一个包——它说话了。唯一的例外是它正挂着
         *       {@link #unproven}：那种情况它的账只能由 {@code knock} 结，否则缓存应答就能
         *       推翻内核给的 RST，18:16 那四趟回魂就是这么发生的；</li>
         *   <li>{@link #recall} 冷启动按旧名单敲通；</li>
         *   <li>{@link #resurrect} 墓碑还没冷、端口又开了。</li>
         * </ul>
         *
         * <p>注意 mDNS 的 {@code gone}（TTL=0 的 goodbye，见 {@link #absorb}）**不写这一位**：
         * 它直接把对端从表里 remove 掉，比这里快得多，两套机制互不相干。
         *
         * <p>所以判断可以错，但不能错得让一台还在的设备永久消失。
         */
        public boolean gone;

        /**
         * 这一台是「刚被敲死、又靠 mDNS 记录冒出来」的，还没验明正身。
         *
         * <p>置位的对端不进列表（见 {@link #snapshot}），只做一件事：等 {@link #knock} 的结果。
         * 敲通立刻清掉并显示，敲不通继续按走了处理。理由见 {@link #BURIED_MS}——AirDrop 关了
         * 以后 iOS 还会用缓存继续答 mDNS，光凭记录分不出「还在」和「刚走」。
         */
        public boolean unproven;

        /**
         * 它**第一次**凑齐地址和端口的时刻，也就是它在列表里第一次可能出现的那一刻。
         *
         * <p>页面拿它当「还可以等一下名字」的起点：真名要连上去问 {@code /Discover} 才有，
         * 而先画一个占位名再改成真名，人看到的是名字在跳。0 表示还不知道能不能连。
         */
        public long readyAt;

        public Peer(String name) {
            this.name = name;
        }

        /** 能不能连：地址和端口都有了才算。 */
        public boolean connectable() {
            return port > 0 && !address.isEmpty();
        }

        /**
         * 还不知道真名时，这台设备该叫什么。
         *
         * <p>取 TXT 里的型号而不是 {@link #name}：型号是「它是什么」，实例名是「它这一次叫
         * 什么」——后者对人多半没有意义，对 iPhone 则是一串每分钟换一次的 hash。
         *
         * <p>回落到「附近设备」而不是空着：一个没有名字的格子看着像坏了。
         */
        public String kind() {
            String model = this.model == null ? "" : this.model.trim();
            if (model.startsWith("iPhone")) {
                return "iPhone";
            }
            if (model.startsWith("iPad")) {
                return "iPad";
            }
            if (model.startsWith("iPod")) {
                return "iPod";
            }
            if (model.startsWith("Watch")) {
                return "Apple Watch";
            }
            if (model.startsWith("Mac")) {
                return "Mac";
            }
            if (model.startsWith("Android")) {
                return "Android";
            }
            return "附近设备";
        }

        /**
         * 有没有「它是什么」这一栏：TXT 里的 {@link #model} 到了。
         *
         * <p>空串表示还没收到，或者对端根本没发——这两种在这一侧分不开。没有型号的设备
         * 只能靠 {@link #kind()} 的兜底文案上屏，而那句话不是设备名，是这一侧的自白；
         * 界面于是宁愿等一次 {@code /Discover} 把真名问回来（见 {@code SendActivity.settle}）。
         */
        public boolean identified() {
            return this.model != null && !this.model.trim().isEmpty();
        }
    }

    /** 有变化时回调。{@code problem} 非空表示这一轮出过事，列表可能因此是空的。 */
    public interface Watcher {
        public void onPeers(List<Peer> peers, String problem);

        /**
         * 首次敲门遇到端口拒连（miss 1）时回调：由发送页立刻触发一次新 tag 的 BLE reknock，
         * 在 150–300 ms 内把 18 秒自然休眠的 iPhone 重新拉起，避免后续 miss 2/3 误判掉线。
         */
        default void onPortRefused() {
        }
    }

    private final Context context;
    private final Watcher watcher;
    /** UI 节流推送（评审拆分路线的第 6 刀）：快照的变化推给主线程、节流日志。 */
    private final PeersFeed feed;
    /** 按实例名归拢，插入顺序就是它们被发现的顺序——列表不该每次刷新都重排。 */
    private final Map<String, Peer> peers = new LinkedHashMap<>();

    /**
     * 被敲门证死的地址（不带 scope），值是那块碑——证死的时刻，连同那台设备当时的样子。
     *
     * <p>它比 {@link Peer} 活得久：对端一删，表里就没有记录记得「这台刚被验过、确实不在」，
     * 下一包缓存应答就能把它原样加回来——这正是 18:16 那四趟回魂的机制。墓碑是那张留在
     * 表外的账，和 {@link #peers} 用同一把锁。理由和时限见 {@link #BURIED_MS}。
     */
    private final Map<String, Grave> buried = new LinkedHashMap<>();

    /**
     * 已经预热过的地址（不带 scope）到时刻。
     *
     * <p>只在浏览线程里读写，和 {@link #peers} 同一条线程，所以不需要锁——{@link #warm} 的
     * 调用点和置位点都在 {@link #absorb} 里。
     */
    private final Map<String, Long> warmed = new LinkedHashMap<>();

    /**
     * 一条墓碑：被证死的那台设备（连同它自己说过的名字、型号、指纹、地址和端口），以及时刻。
     *
     * <p># 为什么留整只 {@link Peer}，而不只留端口
     *
     * <p>因为「它回来了」这件事**不必等 mDNS**。它被证死之前说过自己是谁，墓碑只是把它留在
     * 表外；端口一开，那台设备就已经在全表最硬的判据上成立了（见 {@link #knock}），剩下的只是
     * 一个名字。19:28 的实测把这两件事的代价分得很清楚：端口 {@code 19:28:35.774} 就开了，
     * 记录 {@code 38.600} 才回来——中间那 2.8 秒里它一次都没答我们的查询，因为它的 mDNS 注册
     * 还没做完（见 {@link #watch}）。等记录，等的是一句它此刻还说不出来的话。
     */
    private static final class Grave {
        public final Peer peer;
        public final long when;
        /**
         * 守望已经量到「它的端口通了」。
         *
         * <p>它不是结论，是一张便条：只看不写的人（{@link #watch}）把看到的写在便条上，动手
         * 的人（浏览线程，见 {@link #resurrect}）照着便条把事办完。**{@code peers} 这张表只有
         * 浏览线程改**——{@link #absorb} 遍历它时不加锁，跨线程 put 会抛
         * {@code ConcurrentModificationException}，而那个异常会顺着 {@link #loop} 的 catch
         * 把整条浏览掐掉。为了早 250 毫秒，不值得冒这个。
         */
        public boolean answered;

        public Grave(Peer peer, long when) {
            this.peer = peer;
            this.when = when;
        }
    }

    /**
     * 敲门的线程，一条就够。
     *
     * <p>探测是阻塞的（最长 {@link #KNOCK_TIMEOUT_MS}），绝不能挂在 {@link #loop} 上——那是每
     * 250 毫秒一拍的循环，一次探测就能拖掉四拍，收包跟着迟到。串行也是对的：同一时刻旁边
     * 顶多几台设备，排队等一轮比开一堆线程抢 AWDL 的时隙好。
     */
    private final ScheduledExecutorService knocker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread worker = new Thread(task, "opairdrop-knock");
        worker.setDaemon(true);
        return worker;
    });

    /**
     * 守望的线程，和 {@link #knocker} 分开。
     *
     * <p>守望自己也要阻塞（{@link #reachable} 最长 {@link #KNOCK_TIMEOUT_MS}），挤进敲门那条
     * 单线程队列就会把真正的敲门顺序往后推——而敲门晚一拍，列表就多挂一秒假格子。分开之后
     * 两边各跑各的，汇合点只有 {@link #knockNow}：守望只负责「该问了」，记账仍然只有一处。
     */
    private final ExecutorService watchdog = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "opairdrop-watch");
        worker.setDaemon(true);
        return worker;
    });

    /**
     * 往执行器上排一件事，stop() 之后到来的排队安静丢弃。
     *
     * <p>评审 P1-15 让 stop() 会 {@code shutdownNow()} 执行器——而 {@code loop} 的最后一拍
     * 可能正好在关门之后还想排一次敲门（{@code RejectedExecutionException} 在普通线程上
     * 就是进程死亡）。这里的语义是：面板已经关了，任何迟到的排队都没有意义。
     */
    private void submit(ExecutorService executor, Runnable task) {
        try {
            executor.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            // 停了的实例不再收活。
        }
    }

    private void schedule(ScheduledExecutorService executor, Runnable task, long delayMs) {
        try {
            executor.schedule(task, Math.max(0L, delayMs), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException closed) {
            // 停了的实例不再收活。
        }
    }


    private volatile boolean running;
    /**
     * 上一包把表改到了没有。浏览线程自己写自己读；{@link #receive} 置位，{@link #loop} 清位。
     */
    private boolean dirty;
    /** 这一次浏览是什么时候开始的，用来量「对端多久出现在列表里」。 */
    private long startedAt;
private Thread thread;
    /**
     * 链路侧的有状态部分：socket、组播锁、绑定的网卡（{@link MdnsLink.Channel}）。
     * 「这块 socket 听得见吗」的判定账目（foreign/deafWait/nextRebind 那一组）还在这里——
     * 那是重开策略的活，不是链路的活。
     */
    private final MdnsLink.Channel channel = new MdnsLink.Channel();

    /**
     * 还在不在原来那块网卡上——每 {@link #REBIND_CHECK_MS} 核一次。
     *
     * <p>2026-11-18 抓包时撞上的真实现场：把这台的 AirDrop 关掉再打开，`awdltun0` 被拆了
     * 重建，index 变了，而 socket 绑的还是旧那块。于是 {@code send} 静默失败（异常被下面的
     * 「一次发不出去就等下一轮」吞掉）、{@code receive} 一直超时——**一个字的日志都没有**，
     * 列表停在上一次的内容上再也不动，直到人退出这一页再进来。浏览线程本身是活的，只是聋了。
     */
    private int sendFails;

    /**
     * 自 {@link #open()} 起，读到过几条**别人**的地址记录。
     *
     * <p>这是「我们到底听不听得见」唯一可靠的判据，{@code heard} 那一类计数不行：自己的宣告
     * 会绕回来，一台没开 AirDrop 的手机旁边也照样有别人的组播，两个都让「收到过包」为真，而
     * 真正要问的是「别人说的话进来了没有」。
     *
     * <p>0 加上问过几次，就是 {@link #DEAF_QUERIES} 说的那种哑：发得出去，收不到。
     */
    private int foreign;

    /**
     * 最后一次读到**别人**地址记录的时刻，{@link System#currentTimeMillis()}。
     *
     * <p>{@link #foreign} 是累计数，一旦不为零就永远不为零，于是「我刚才还听得见吗」这个问题
     * 它答不了——而这正是「40 秒里一台设备都没出现」时最需要回答的：我们是听不见，还是对面
     * 没说话。两个原因的处理完全不同（一个要重开 socket，一个只能等）。
     *
     * <p>{@code volatile} 是 {@link #watch} 逼出来的：它在另一条线程上拿这个数当「现在该不该
     * 去敲谁的门」的门槛，而写它的只有浏览线程。没有它，那个循环可能永远读不到更新——于是要
     * 么一直以为链路是静的（守望白跑），要么一直以为链路是通的（在聋的时候照样敲）。
     */
    private volatile long lastForeign;

    /**
     * 本次浏览里，听到过别人的地址记录没有。**不随 socket 重开清零。**
     *
     * <p>它只回答一件事：我们还有没有「对端多久说一次话」的底。有底的时候，沉默才有意义，
     * 才能拿去和 {@link #DEAF_SILENCE_MS} 比；没底的时候（刚打开发送面板），沉默什么都说明
     * 不了，只能数自己开过几次口。
     *
     * <p>不能用 {@link #foreign} 代劳：那个是**每块 socket 自己**的账，{@link #open} 会清零，
     * 于是「刚重开」和「刚启动」长得一模一样。2026-11-19 17:20 那一轮的抖动正是这么来的——
     * 重开之后 {@code lastForeign} 是 0，程序以为又从零开始了，而实际上它已经听了九十秒。
     */
    private boolean heardEver;

    /** 当前这块 socket 是什么时候开的，{@link System#currentTimeMillis()}。 */
    private long openedAt;

    /**
     * 当前这块 socket 开出之后，组播问过几次。
     *
     * <p>和 {@code loop()} 里那个 {@code asked} 不是一回事：那个跨 socket 累计，只用来打
     * 「问了多少次一包未收」那一行。判「哑」必须用**这块 socket** 的数——冷启动那一档说的是
     * 「我刚开、按 300 毫秒一次问了四声、一声都没回」，它在重开之后也该从零开始。
     */
    private int askedSinceOpen;

    /** 下一次「哑了」检查允许重开 socket 的时刻。 */
    private long nextDeaf;

    /** 下次重开要等多久。见 {@link #DEAF_RETRY_MS}。 */
    private long deafWait = DEAF_RETRY_MS;

    /** 下一次核网卡的时间。 */
    private long nextRebind;

    /**
     * 每隔多久核一次网卡。
     *
     * <p>1 秒：AirDrop 开关是人的动作，列表在两秒内跟上就够了；再密就是白烧电。这一条不负责
     * 「对端走了多久算走」（那是 {@link #expire} 的事），只负责「我是不是还在听」。
     */
    private static final long REBIND_CHECK_MS = 1_000;
    /** 尚未绑上 awdltun0（例如刚打开发送面板、AWDL 正在唤醒）时，按 200 ms 快速探测网卡就绪。 */
    private static final long REBIND_WAIT_AWDL_MS = 200;

    /** 连续几次发不出去就认定这块 socket 已经不属于这条链路。 */
    private static final int REBIND_FAILS = 3;

    /**
     * 至少问过几次，才允许认定「我们在发、但听不见」。
     *
     * <p>4 次：冷启动时按 {@link #ASK_EAGER_MS} 问是 4 × 300 = 1.2 秒，够长，不至于把一台答得
     * 慢的对端误判成聋；够短，人还站在分享面板前面。
     *
     * <p>**它只管冷启动那一半**，不是通用时间门槛：一次都没听见过时没有「它多久说一次」的底，
     * 只能数自己开过几次口（4 × 300 = 1.2 秒）。听见过之后换成 {@link #DEAF_SILENCE_MS}，
     * 因为那时候要问的是「安静了多久」，而这个数是按次计的不是按时间计的。
     */
    private static final int DEAF_QUERIES = 4;

    /**
     * 链路安静了多久，才允许认定「我们聋了、该重开 socket」。**20 秒，不是 4 秒。**
     *
     * <p># 4 秒是错的，17:20 那一轮把它打穿了
     *
     * <p>原来这里直接用 {@link #LINK_QUIET_MS}（4 秒），理由是「和 {@code expire()} 问的是
     * 同一件事，就用同一个数」。问的事确实相同，但**要做的动作不同**：那边只是「先别删」，
     * 猜错一次没有任何代价；这边要拆掉 socket 再建一块，猜错一次就把正在路上的一串应答全丢了。
     * 同一个误差，两种代价，就不该共用一个数。
     *
     * <p>2026-11-19 17:20（{@code CONNECTABLE_MS} 抬到 20 秒之后的第一轮）：
     * <pre>
     * 17:20:38.892 deaf: 16 queries sent, nothing from anyone for 4082 ms — reopening
     * 17:20:43.647 deaf: 21 queries … for 20374 ms
     * 17:20:53.938 deaf: 30 queries … for 30415 ms
     * 17:21:13.997 deaf: 57 queries … for 5769 ms
     * 17:21:21.526 deaf: 65 queries … for 4047 ms
     * 17:21:26.780 deaf: 70 queries … for 4054 ms
     * 17:21:32.049 deaf: 75 queries … for 4085 ms
     * 17:21:46.087 deaf: 87 queries … for 82564 ms
     * </pre>
     * 九十秒里重开了八次。旁边只有一台 iPhone，而它的应答器是成段休眠的（答几包、睡六到八秒，
     * 见 {@link #CONNECTABLE_MS}）——**于是「四秒没人说话」在这条链路上是常态**，我们把这个
     * 常态当成了自己的故障，一圈一圈地拆 socket。这是自己给自己制造的丢包。
     *
     * <p># 20 秒是和 {@link #LINK_DEAD_MS} 同一个数，但理由不同
     *
     * <p>那个数是「不知道就先别删」的天花板，这个数是「再不动手就是装死」的下限，两个都落在
     * 「沉默到我们已经没有信息了」这一刻——真到了这里，删掉它和重开一次赌一把是同一件事，
     * 做哪个都不比另一个更武断。
     *
     * <p># 另外，中途变聋从来没被观测到过
     *
     * <p>这条路修的是一类**假想**故障。唯一像它的现场是 17:10 那次静默 130 秒，后来用
     * {@code /proc/net/dev} 量清楚了：{@code awdltun0} 的 RX 字节和包数 20 秒里一个没动、
     * TX 涨了 55 个包——对面一个字都没发，不是我们聋了，重开 socket 也救不了（那一轮重开过，
     * 没有用）。所以这条路径只剩兜底意义，**宁可慢，不要吵**。
     */
    private static final long DEAF_SILENCE_MS = 20_000;

    /**
     * 第一次重开 socket 之前等多久；之后每哑一次翻倍，直到 {@link #DEAF_CEIL_MS}。
     *
     * <p>翻倍这件事只在 2026-11-19 18:52 之后才真的生效：在那之前每轮都被复位回这个数，
     * 于是重开间隔恒等于 {@link #DEAF_SILENCE_MS}。复位现在只发生在「真收到别人的地址记录」
     * 那一刻，也就是唯一能证明「不再聋了」的证据出现的时候。
     *
     * <p>表里一台都没有时直接跳到 {@link #DEAF_CEIL_MS}，理由在 browse 循环里那段注释：
     * 空表的沉默不是聋，是没人说话。
     */
    private static final long DEAF_RETRY_MS = 5_000;

    /**
     * 重开间隔的上限。
     *
     * <p>重开会放掉组播锁再拿回来，而「一个人都没有」是这一页最正常的状态之一。一分钟一次是
     * 「还醒着、但不慌」的位置：边上真来了一台，最多一分钟之后就有一位新的赢家。
     */
    private static final long DEAF_CEIL_MS = 60_000;

    /**
     * 本机所有网卡上的地址。
     *
     * <p>自己的接收端在宣告时，组播会绕回来把自己也发现一遍——「本设备：青」和列表里那台
     * 一模一样，点下去就是自己发给自己。这不是理论上的可能：只要接收端开着，它就一定发生。
     */
    private final Set<String> own = new HashSet<>();

    public Peers(Context context, Watcher watcher) {
        this.context = context.getApplicationContext();
        this.watcher = watcher;
        this.feed = new PeersFeed(watcher);
    }

    private static volatile Peers activeInstance;
    private volatile boolean wakeNudged;
    private volatile long lastRecallAt;

    /** AWDL 唤醒或策略路由修复完成后调用：立即让正在运行的发送页重绑 awdltun0、发查询并复核旧名单。 */
    public static void nudgeAwake() {
        Peers current = activeInstance;
        if (current != null && current.running) {
            current.wakeNudged = true;
        }
    }

    private static final class ExternalPacket {
        final byte[] data;
        final InetAddress source;
        ExternalPacket(byte[] data, InetAddress source) {
            this.data = data;
            this.source = source;
        }
    }

    private final java.util.concurrent.ConcurrentLinkedQueue<ExternalPacket> externalQueue =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    /** 接收由 {@link Responder} 5353 socket 截获的远端 mDNS 报文，避免本端发送面板因单播被抢而触发 deaf。 */
    public static void deliverExternalPacket(byte[] data, InetAddress source) {
        Peers current = activeInstance;
        if (current != null && current.running && data != null && data.length > 0 && source != null) {
            if (current.externalQueue.size() < 64) {
                current.externalQueue.offer(new ExternalPacket(data, source));
            }
        }
    }

    /** 开始浏览。重复调用没有副作用。 */
    public void start() {
        if (running) {
            return;
        }
        running = true;
        activeInstance = this;
        thread = new Thread(this::loop, "opairdrop-browse");
        thread.setDaemon(true);
        thread.start();
    }

    /** 停止浏览并放掉组播锁。可以在任何线程调用。 */
    public void stop() {
        running = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        externalQueue.clear();
        MulticastSocket held = channel.socket();
        if (held != null) {
            held.close();
        }
        // 评审 P1-15：这两个执行器是每次进发送页 new Peers 时建的，不停的话每次进
        // 出页面都漏两条常驻线程（探针最长阻塞 KNOCK_TIMEOUT_MS，shutdownNow 让它们
        // 从下一次阻塞里被打断出来）。
        knocker.shutdownNow();
        watchdog.shutdownNow();
    }

    /**
     * 当前快照，供页面的第一次绘制用。
     *
     * <p>探明是「刚走、缓存应答还在冒充」的那些不上这里（{@link Peer#unproven}）。过滤放在
     * 出口而不是入口：记录本身照收不误，表和节奏统计都不受影响，只是先不让人看见。
     */
    public List<Peer> snapshot() {
        synchronized (peers) {
            return dedupe(peers.values());
        }
    }

    /**
     * 按身份键收一遍，只留「听得更新」的那条。
     *
     * <p>一台设备在表里可能同时有两条记录：表的键是 mDNS 实例名，而 iPhone 的实例名每分钟
     * 换一次（Apple 的隐私设计），换个名就是新记录；冷启动时 {@link #recall} 还会按磁盘里的
     * **上一次**的名字再造一条。界面按地址缓存真名（{@link PeerNames}），于是两条记录画出来
     * 是同一个名字、占两格，下一拍再被 {@link #expire} 的 retired 收掉——这就是「先两格、
     * 随即变回一格」。这里只治「看见两格」：表、判定、墓碑一概不动（根因是键选错，换键要
     * 对齐落盘格式，见 Plan.md §6.10-1）。
     *
     * <p>抽成静态方法是为了能在桌面 JVM 上直接测（{@code LivenessFloorTest}）。
     */
    public static List<Peer> dedupe(java.util.Collection<Peer> all) {
        long now = System.currentTimeMillis();
        Map<String, Peer> byIdentity = new LinkedHashMap<>(all.size());
        for (Peer peer : all) {
            if (peer.unproven) {
                continue;
            }
            // **不在这里按「服务开着吗」过滤**：过滤一旦发生在数据层，被隐藏的那台就同时从
            // `reachable` 里消失了，`/Discover` 探测再也轮不到它——它只能等 mDNS 重新宣布才回来。
            // 判据属于显示层（`SendActivity.listed`），数据层要保留全部候选，探测才转得动。
            String key = identity(peer);
            Peer kept = byIdentity.get(key);
            // 同一个身份留「听得更新」的那条：换名之后，新记录才是对端此刻在用的实例，
            // 旧记录的名字已经过期。相等时保留先入表的那条，列表顺序因此稳定。
            if (kept == null || LivenessState.lastHeard(peer) > LivenessState.lastHeard(kept)) {
                byIdentity.put(key, peer);
            }
        }
        return new ArrayList<>(byIdentity.values());
    }

    /**
     * 同一台设备的身份键：地址优先，其次主机名，最后才是实例名。
     *
     * <p>和 {@link PeerNames#key} 用的是同一条规则（按地址去掉 scope、小写），两处必须是
     * 同一个答案——名字按哪个键缓存，去重就该按哪个键。
     */
    private static String identity(Peer peer) {
        if (!peer.address.isEmpty()) {
            return "a:" + Addresses.bare(peer.address);
        }
        if (!peer.host.isEmpty()) {
            return "h:" + peer.host.toLowerCase(java.util.Locale.ROOT);
        }
        return "n:" + peer.name;
    }

    /**
     * 现在有几台能连的。
     *
     * <p>查询节奏按它分档，见 {@link #ASK_EAGER_MS}。数「能连」而不是数「听过」：只到了一条
     * SRV、地址还没回来的那些还上不了列表，人在屏幕上看到的仍然是空的，那时问得勤才有意义。
     */
    private int ready() {
        synchronized (peers) {
            int ready = 0;
            for (Peer peer : peers.values()) {
                if (peer.connectable() && !peer.unproven && !peer.gone) {
                    ready++;
                }
            }
            return ready;
        }
    }

    private void loop() {
        String problem = null;
        try {
            open();
            byte[] query = Native.mdnsQuery();
            long nextAsk = 0;
            int asked = 0;
            int heard = 0;
            // 先把「此刻还没有对端」记一笔。下面只在收到包时才 announce，缺了这一句，
            // 一台身边什么都没有的手机，在日志里和「根本没开始问」长得一模一样。
            feed.publish(snapshot(), null);
            startedAt = System.currentTimeMillis();
            // 冷启动先按上一次的名单并行敲一遍门：不阻塞 knocker，mDNS 得等对方开口，敲门不用。
            launchRecall();
            // 守望和询问同时起步：mDNS 那两个沿看不见的部分全靠它，见 {@link #watch}。
            submit(watchdog, this::watch);
            // 一次浏览一套账。这两个是字段而不是局部变量，因为它们要跨 socket 活下来；但跨
            // 「关掉面板再打开」就没有意义了——那时候链路、对端、我们绑的 socket 全是新的。
            heardEver = false;
            deafWait = DEAF_RETRY_MS;
            while (running) {
                long now = System.currentTimeMillis();
                if (now >= nextAsk) {
                    send(query);
                    asked++;
                    askedSinceOpen++;
                    // 一台能连的都没有时前 10 秒高频查询（300 ms）保证秒现，超过 10 秒自动退避到 1000 ms 省电。
                    boolean eager = ready() == 0 && (now - startedAt) < 10_000L;
                    nextAsk = now + (eager ? ASK_EAGER_MS : ASK_EVERY_MS);
                    // 组播那一份可能谁也没收到。对已经静了一会儿的对端再单独叫一声，见
                    // {@link #prompt}——这一步是为了让「沉默」这件事本身变少，而不是让阈值更耐沉默。
                    prompt(query);
                    // 问了半分钟仍然一包未收。这和「答了但记录凑不齐」是两回事：后者会走
                    // announce 的 partial records 分支，前者连一个字节都没回来，通常意味着
                    // 组播没出得去这块网卡，或者对端不在这条链路上。
                    if (heard == 0 && asked % 15 == 0) {
                        Log.w(TAG, "browse: " + asked + " queries sent, nothing came back");
                    }
                }
                dirty = false;
                if (receive()) {
                    heard++;
                }
                while (!externalQueue.isEmpty()) {
                    ExternalPacket ext = externalQueue.poll();
                    if (ext != null && processPacket(ext.data, ext.source, null, false)) {
                        heard++;
                    }
                }
                // 过期检查放在这里，而不是只放在收包超时里。
                //
                // 5353 上从来不是只有我们在说话：打印机、投屏、别人的 AirPlay 一直在广播。
                // 只要它们来得比 250 毫秒密，socket.receive() 就一直不超时，挂在超时上的
                // 过期检查就一次都不会跑——关掉 AirDrop 的那台于是永远挂着，要重进面板才消失。
                // 这是「关了还显示」的真正原因，和 EXPIRE_MS 是几秒无关。
                if (expire() > 0) {
                    dirty = true;
                }
                // 还在不在原来那块网卡上。AirDrop 一开一关就把 awdltun0 换了一个，而 socket
                // 不会自己跟过去——它只是安静地不再收发。检查放在过期检查之后：先按「没有新
                // 记录」把该走的走掉，再换网卡重新问，两步互不遮挡。
                boolean nudged = wakeNudged;
                if (nudged) {
                    wakeNudged = false;
                }
                if (nudged || now >= nextRebind) {
                    boolean onAwdl = MdnsLink.AWDL_TUN.equals(channel.bound());
                    nextRebind = now + (onAwdl ? REBIND_CHECK_MS : REBIND_WAIT_AWDL_MS);
                    if (rebind() || nudged) {
                        nextAsk = 0;
                        if (MdnsLink.AWDL_TUN.equals(channel.bound())) {
                            launchRecall();
                        }
                    }
                }
                // 「在发、但听不见」——和「没人应答」是两件事，必须分开。
                //
                // 2026-11-18 冷启动的现场：从相册分享第一次打开发送面板，查询每 300 毫秒发一次、
                // `ip -s link show awdltun0` 上 TX 一路涨，RX 一动不动，30 秒里一台设备都没出现；
                // 下滑关掉面板再分享打开，537 毫秒就 ready。原因是 5353 上不止我们一个 socket——
                // 接收端（Responder）在我们之后 28 毫秒也绑了同一个端口，而内核把**单播**报文只
                // 交给最后绑的那一个。查询带着 QU 位（见 `crates/ffi/src/browse.rs`），对端的应答
                // 于是全是单播，一条条都进了接收端，浏览这一路一个字节也看不到。
                //
                // 不试图指定谁先绑——那要看两条线程谁先跑完 bind，而 bind 之后还会被 AirDrop 的
                // 开关重来一次。做法是：听不见就把自己的 socket 重开一遍，重开的那个一定是最新的，
                // 单播于是回到我们这边。重开之后接收端会失去单播，但它在 AWDL 上只靠组播活着
                // （实测 iPhone 在浏览链路上只答不问，见 {@link #CONNECTABLE_MS}），而面板一关
                // 我们就让出端口，它下一个包照样收得到。
                // 判据必须是「**最近**还听得见吗」，不能是 `foreign == 0`。`foreign` 是累计数
                // （见 {@link #foreign}）：冷启动时它是 0，但只要听见过一次就永远不为 0，于是
                // 中途变聋永远触发不了重开。2026-11-19 17:10 这一轮就是这样：`foreign` 冻在 34
                // 一动不动、空了 130 秒，而自愈条件一次都没成立——`lastForeign` 本来是专为回答
                // 这个问题加的，`expire()` 已经在用它，这里漏了。
                //
                // 两条路分开判，因为能用的量不同，而**分界线是「本次浏览听见过没有」**
                // （{@link #heardEver}），不是「这块 socket 听见过没有」。两块的区别是重开：
                // 重开会把 `lastForeign` 清零，于是「刚重开」和「刚启动」长得一模一样，而 17:20
                // 那一轮的抖动就是被这个假象点着的——重开完立刻走冷启动那条、`asked` 又早过百、
                // 条件恒真，五秒后接着重开。
                //   · 一次都没听见过（冷启动）→ 没有「它多久说一次」的底，只能数**这块 socket**
                //     问了几次，4 × {@link #ASK_EAGER_MS} = 1.2 秒。用时间门槛会把这条路从
                //     1.2 秒拖到 20 秒，而冷启动正是人站在面板前面干等的那一段。
                //   · 听见过之后 → 用安静了多久，门槛是 {@link #DEAF_SILENCE_MS}（20 秒）。
                //     重开之后计时从 {@link #openedAt} 重新起，不然 `lastForeign == 0` 会被算成
                //     「从纪元开始就没声音」。
                long quiet = now - (lastForeign == 0 ? openedAt : lastForeign);
                boolean deaf = heardEver ? quiet > DEAF_SILENCE_MS : askedSinceOpen >= DEAF_QUERIES;
                boolean empty;
                synchronized (peers) {
                    empty = peers.isEmpty();
                }
                // 退避的复位**不在这里**。以前这里是 `else if (!deaf …) deafWait = DEAF_RETRY_MS`，
                // 而 reopen() 会把 `lastForeign` 清零、`quiet` 改从 `openedAt` 起算——于是「刚
                // 重开」立刻被当成「不聋了」，退避每轮都被洗回 5 秒，翻倍那行代码一次也没生效过。
                // 2026-11-19 18:39 的现场：连着六行 `nothing from anyone for 20 05x ms`，一次
                // 40 秒都没有。复位挪到真正收到别人的地址记录那里（见 absorb 的 `addr` 分支）。
                if (deaf && now >= nextDeaf) {
                    // 表里一台都没有的时候，沉默是**意料之中**的：这条链路上没有谁该说话。拆
                    // socket 治不了这件事，而每拆一次都要把路上的应答丢掉一遍（见
                    // {@link #DEAF_SILENCE_MS}）。所以这条路退到最长的那一档，只当慢速自检。
                    //
                    // 为什么敢这么慢：发现新设备走的是**组播**（它自己 announce）加 TCP 敲门
                    // （{@link #knock}），两条路都不经过「查询的单播应答」。所以表空时放慢，
                    // 不会拖慢「边上新来一台」的显示速度——被拖慢的只有「我们连组播都聋了」
                    // 这种更少见的情形，而那种情形还有 {@link #rebind} 每秒在核网卡。
                    long wait = empty ? DEAF_CEIL_MS : deafWait;
                    nextDeaf = now + wait;
                    deafWait = Math.min(deafWait * 2, DEAF_CEIL_MS);
                    trace("deaf: " + askedSinceOpen + " queries on this socket, nothing from"
                            + " anyone for " + quiet + " ms — reopening the socket (someone"
                            + " else may be bound to 5353, or the link is down)"
                            + (empty ? "; the list is empty, so this is the slow probe" : ""));
                    sendFails = 0;
                    reopen();
                }
                if (dirty) {
                    feed.publish(snapshot(), null);
                }
            }
        } catch (Throwable failure) {
            // 找不到对端不是异常情况：手机上没开 Wi-Fi、没有 wonder0、或者对端就是不在，
            // 都会走到这里一次。页面要能说出是哪一种，所以把原因带出去。
            problem = failure.getMessage() == null ? failure.toString() : failure.getMessage();
            Log.w(TAG, "browse stopped: " + problem, failure);
        } finally {
            close();
            if (running) {
                feed.publish(snapshot(), problem);
            }
        }
    }




    /**
     * 重开一块 socket，并把「这块 socket 自己」的账目归零。
     *
     * <p>链路侧（挑网卡、建 socket、加组、拿锁）在 {@link MdnsLink.Channel#open}；这里只管
     * 账目：这块 socket 得自己证明听得见——上一次听到的别人的地址不算数，那可能来自上一个
     * socket；但「本次浏览听见过没有」（{@code heardEver}）不能跟着清零，重开之后的沉默和
     * 启动时的沉默是两件事，前者有底、后者没有。
     */
    private void open() throws Exception {
        trace(channel.open(context));
        collectOwnAddresses();
        foreign = 0;
        lastForeign = 0;
        openedAt = System.currentTimeMillis();
        askedSinceOpen = 0;
    }

    private void close() {
        channel.close();
    }
    /**
     * 网卡换了就把 socket 搬到新那块上。
     *
     * <p>两种触发，说的都是同一件事——**这个 socket 已经不在听了**，而不是「我在听，只是没人
     * 说话」。后者归 {@link #expire}，前者归这里；混在一处就会把「对端走了」误判成「我聋了」。
     *
     * <p>搬完不清空表：对端的地址是它自己的，换条链路也还成立；真正过期的会由 {@link #expire}
     * 按沉默时长走掉。清空反而会让列表闪一下再回来。
     */
    private boolean rebind() {
        // 分两档，因为「该搬去哪」和「该不该等」是同一个问题的两面。
        //
        // 2026-11-18 21:57 实测的现场：杀掉 awdld，awdltun0 没了。那时按「换一块能用的」
        // 来理解这件事，就会搬到 wonder0 上——它也在 AWDL 名单里，所以兜底那一条拦不住它。
        // 搬过去之后每 250 毫秒发一次查询、每次 sendto 都 ENETUNREACH（那条路没有 IPv6 默认
        // 路由），攒够三次又不通，再触发一次 rebind，再开一次 socket：一分钟里把自己开关了
        // 几十遍，而 iPhone 根本不在那条路上。
        //
        // 所以绑在 awdltun0 上时就只认 awdltun0，它没了就原地等（链路回来时 index 一定是新的，
        // 下一次检查自然会搬过去——实测 1.3 秒）；绑在别处时才贪心，见到 awdltun0 就搬。
        NetworkInterface nic = MdnsLink.AWDL_TUN.equals(channel.bound()) ? MdnsLink.named(MdnsLink.AWDL_TUN) : MdnsLink.link(true);
        if (nic == null && MdnsLink.AWDL_TUN.equals(channel.bound())) {
            // 不是 socket 哑了，是整条链路不在。sendFails 一起归零：留着它只会在链路回来时
            // 白白多触发一次重开。
            sendFails = 0;
            return false;
        }
        int index = nic == null ? 0 : nic.getIndex();
        boolean moved = index != channel.nicIndex();
        boolean deaf = sendFails >= REBIND_FAILS;
        if (!moved && !deaf) {
            return false;
        }
        trace("rebinding: " + (moved
                ? "link moved to " + (nic == null ? "default" : nic.getName())
                        + " (" + channel.nicIndex() + " → " + index + ")"
                : sendFails + " sends in a row went nowhere"));
        sendFails = 0;
        reopen();
        int freshIndex = channel.nicIndex();
        if (freshIndex != 0) {
            synchronized (peers) {
                for (Peer peer : peers.values()) {
                    peer.scope = freshIndex;
                }
                for (Grave grave : buried.values()) {
                    grave.peer.scope = freshIndex;
                }
            }
        }
        return true;
    }

    /**
     * 关掉重开一块 socket，其余什么都不动。
     *
     * <p>两种场合用它：网卡换了（{@link #rebind}），和「在发但听不见」（{@link #loop}）。
     * 后者的道理是内核的一条规矩：几个 socket 用 {@code SO_REUSEADDR} 绑同一个端口时，**单播**
     * 报文只交给最后绑的那一个。重开就是把我们放回那一位——不需要知道谁先谁后，也不用和接收端
     * 商量，重开的那一个一定是最新的。
     *
     * <p>重开失败只记一行，线程活着：这一页还开着，人随时会把 AirDrop 再打开一次，而下一轮
     * 检查（{@link #REBIND_CHECK_MS}）会再试。
     */
    private void reopen() {
        close();
        try {
            open();
        } catch (Exception failed) {
            trace("reopen failed: " + failed);
        }
    }

    /** 记下本机地址，用来把自己从对端列表里认出来。 */
    private void collectOwnAddresses() {        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress address : Collections.list(nic.getInetAddresses())) {
                    own.add(Addresses.bare(address.getHostAddress()));
                }
            }
        } catch (Exception ignored) {
            // 拿不到就只是挡不住自己，不影响找人。
        }
    }

    /** 去掉 {@code %wlan0} 这样的 scope 后缀再比：同一条链路本地地址在两块网卡上写法不同。 */
    

    private void send(byte[] query) {
        try {
            channel.socket().send(new DatagramPacket(query, query.length, channel.group(), PORT));
            sendFails = 0;
        } catch (Exception ignored) {
            // 一次发不出去就等下一轮：组播本来就不保证送达，把一次失败当失败会误报。
            // 但连着几次就不是运气了——见 {@link #sendFails} 与 {@link #rebind}。
            sendFails++;
        }
    }

    /**
     * 对静了一会儿的、能连的对端，单独问一句（单播）。
     *
     * <p># 为什么光有组播查询不够
     *
     * <p>组播那一份每秒发一次，但它有两个地方会**无声地**丢：链路本身（AWDL 的时隙调度在两端
     * 不同步时会周期性丢包），和对端的重复应答抑制（同一份记录不会答得太勤）。两处都不报错，
     * 我们能看到的只有「它静了」——而「它静了」正是 {@link #expire} 用来判死的输入。也就是说：
     * 判死的输入本身是个不可靠信号。
     *
     * <p># 单播为什么不一样
     *
     * <p>mDNS 的规矩是收到单播查询就要单播应答（RFC 6762 §6.7），没有「刚答过所以先不说话」的
     * 余地——重复抑制针对的是组播。所以这一句发出去，它还在，就一定会回。盲区于是从「等它自己
     * 开口」变成「一问一答」，后者只要几百毫秒。
     *
     * <p># 不记 {@link #sendFails}
     *
     * <p>那个计数判的是「这块网卡还在不在」。一台刚走掉的设备的单播失败会把它推到
     * {@link #REBIND_FAILS}，触发一次毫无必要的重开——而重开会放掉组播锁再拿回来。
     */
    private void prompt(byte[] query) {
        long now = System.currentTimeMillis();
        if (isBusy()) {
            return;
        }
        for (Peer peer : snapshot()) {
            if (!peer.connectable() || now - LivenessState.lastHeard(peer) < PROMPT_AFTER_MS) {
                // 它刚说过话，下一次静默重新算起。
                peer.prompted = false;
                continue;
            }
            try {
                channel.socket().send(new DatagramPacket(query, query.length, address(peer), PORT));
                if (!peer.prompted) {
                    peer.prompted = true;
                    // 这一行是「单播到底管不管用」唯一的证据：它之后要紧跟一条 quiet 归零的
                    // pulse，或者紧跟一个 dropped——两者都说明这次叫醒了没有。
                    trace("prompted " + peer.name + " by unicast after "
                            + (now - LivenessState.lastHeard(peer)) + " ms of silence");
                }
            } catch (Exception unreachable) {
                // 它可能真的走了，也可能这个地址暂时不可用。等下一轮再叫，这里不是判断的地方。
            }
        }
    }

    /**
     * 收一个报文。
     *
     * @return 收到了一包（不管里面有没有我们认得的东西）。表有没有被改到另记在 {@link #dirty}
     *         上——两者必须分开：别的服务的广播会不停地把「收到」置真，而它一次也不该引起重画。
     */
    private boolean receive() {
        MulticastSocket sock = channel.socket();
        if (sock == null) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
        byte[] buffer = new byte[1500];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        try {
            sock.receive(packet);
        } catch (java.net.SocketTimeoutException idle) {
            // 超时不再是过期检查的唯一入口，见 {@link #loop}。
            return false;
        } catch (Exception closed) {
            return false;
        }
        byte[] data = new byte[packet.getLength()];
        System.arraycopy(packet.getData(), packet.getOffset(), data, 0, data.length);
        return processPacket(data, packet.getAddress(), packet.getSocketAddress(), true);
    }

    private boolean processPacket(byte[] data, InetAddress source, java.net.SocketAddress from,
            boolean forwardQuery) {
        // 先认人，再看包里写了什么。
        //
        // 顺序很重要：iPhone 在分享页里不停地问 _airdrop._tcp.local，那些查询包里一条记录都
        // 没有，mdnsRecords 返回空，absorb 什么也不会做——可这一包本身恰恰是「它还在」最硬的
        // 证据。以前只在解析出记录时才算「听到了」，于是它明明在链路上喊着，我们却按沉默算。
        //
        // 空包 = 它在问，非空 = 它在答。这两种节奏不一样，过期判据也不一样，见 {@link #heard}。
        boolean question;
        String lines = "";
        try {
            lines = new String(Native.mdnsRecords(data), java.nio.charset.StandardCharsets.UTF_8);
            question = lines.trim().isEmpty();
            if (absorb(lines)) {
                dirty = true;
            }
        } catch (Exception notForUs) {
            // 5353 上还有别的服务在广播：打印机、投屏、别人的 AirPlay。不是错误。
            question = true;
            lines = "";
        }
        if (forwardQuery && source != null) {
            com.oshare.airdrop.receive.Listener.rememberPeer(source);
        }
        if (forwardQuery && question && from != null) {
            com.oshare.airdrop.receive.Listener.forwardMdnsQuery(data, source, from);
        }
        heard(source, question);
        return true;
    }

    /**
     * 某一台在说话——按源地址认人，顺手量一下它的节奏。
     *
     * <p># 为什么按地址认，不按包里写的名字
     *
     * <p>查询包里没有名字。要把它归到某一台设备头上，唯一的线索就是「这一包从谁的地址发
     * 过来」，而 {@link Peer#address} 正是我们知道的那个地址。
     *
     * <p># 为什么顺手量节奏
     *
     * <p>{@link #EXPIRE_MS} 原来是个常数，可「沉默多久算走」本来就该跟着对方的说话频率走：
     * iPhone 在分享页里约每秒问一次，退出分享页就彻底安静。量出来的节奏让阈值自动贴合——它
     * 话多，阈值就短，关掉 AirDrop 后消失得快；它话少，阈值就跟着放宽，不会把一台只是答得慢
     * 的设备误删。见 {@link #timeout}。
     *
     * <p>实例名每分钟换一次（Apple 的隐私设计），换一次就是一条新记录、一个新 {@code Peer}，
     * 量到的节奏也跟着从头开始——这没关系：新实例建出来一两秒内就会收到它下一帧查询，节奏很
     * 快就能重新量到，而那段时间用的 {@link #EXPIRE_MS} 兜底并不比原来差。
     */
    private void heard(InetAddress source, boolean question) {
        if (source == null) {
            return;
        }
        String from = Addresses.bare(source.getHostAddress());
        long now = System.currentTimeMillis();
        synchronized (peers) {
            for (Peer peer : peers.values()) {
                // 地址还没到（只收到 SRV）的这台认不出来，它会走 absorb 里 seenAt 那条路。
                if (peer.address.isEmpty() || !Addresses.bare(peer.address).equals(from)) {
                    continue;
                }
                if (question) {
                    peer.questions++;
                    peer.askedAt = now;
                } else {
                    peer.replies++;
                }
                long gap = peer.heardFrom == 0 ? 0 : now - peer.heardFrom;
                peer.heardFrom = now;
                // 2026-12-07：不再在 heard() 里清零 peer.knocks / peer.gone。
                // iPhone 关闭 AirDrop 后，同一 fe80:: 地址仍会发 AirPlay/CompanionLink/分享页查询
                // 与 1–2 秒 mDNS 缓存应答；若任意来包就抹掉 knocks/gone，会把已关闭的 iPhone 重新
                // 顶回面板（幽灵回弹）或把 3 次敲门计数清零拖慢离场。端口恢复只认真实 TCP 8770 接通
                // （knock / watch / revive / probeName）。
                // 太短：同一次说话被拆成了几个包。太长：它中间真的安静过，那不叫节奏。
                if (gap < QUIET_MIN_MS || gap > RHYTHM_CEIL_MS) {
                    continue;
                }
                peer.period = peer.period <= 0
                        ? gap
                        : Math.round(peer.period * (1 - RHYTHM_ALPHA) + gap * RHYTHM_ALPHA);
                peer.gapMin = peer.gapMin == 0 ? gap : Math.min(peer.gapMin, gap);
                peer.gapMax = Math.max(peer.gapMax, gap);
                if (++peer.gaps == RHYTHM_SAMPLES) {
                    // 一行统计，答的是「它到底隔多久说一次话」——EXPIRE_FLOOR_MS 的依据。
                    trace("rhythm: " + peer.name + " speaks every " + peer.period + " ms ("
                            + peer.gaps + " gaps, " + peer.gapMin + "–" + peer.gapMax + " ms, q="
                            + peer.questions + " a=" + peer.replies + ")");
                }
            }
        }
    }

    /**
     * 把记录行并进表里，返回是否有变化。
     *
     * <p>四种行：{@code srv 实例 主机 端口}、{@code addr 主机 地址}、
     * {@code txt 实例 键 值}、{@code gone 实例}（TTL=0 的 goodbye）。地址记录挂在主机名上，不是实例名上——所以一台还没收到 SRV 的
     * 主机的地址先存着，等 SRV 到了自然就对上。
     */
    private boolean absorb(String lines) {
        boolean changed = false;
        // 这一轮有没有新的一台进列表——有就重写一次磁盘名单，见 {@link #remember}。
        boolean entering = false;
        long batchNow = System.currentTimeMillis();
        List<Peer> goodbyeVerify = null;
        synchronized (peers) {
            String[] rows = lines.split("\n");
            for (String row : rows) {
                if (row.isEmpty()) {
                    continue;
                }
                String[] field = row.split("\t", -1);
                // gone 只有两段（实例名里不含 tab），其余至少三段。
                if (field.length < (field.length > 0 && "gone".equals(field[0]) ? 2 : 3)) {
                    continue;
                }
                // srv 与 txt 各有四段，addr 有三段；缺一段就跳过这一行，让后面的行照常读。
                if ((field[0].equals("srv") || field[0].equals("txt")) && field.length < 4) {
                    continue;
                }
                switch (field[0]) {
                    case "gone" -> {
                        // TTL=0 goodbye：iOS 在「所有人（10 分钟）」状态下每 ~20.8 秒自然会话到期也会发
                        // TTL=0 goodbye 并短暂关闭 8770（2026-12-08 真机日志实证），因此不能对正在上屏的
                        // 可连设备一刀切删除——否则每次 20.8 秒休眠都会造成 0.5–5 秒闪烁离场再回弹。
                        //
                        // 正确做法：
                        // · 正在上屏的可连设备：暂留表内保持上屏，立即触发新 tag BLE reknock 并在 1.15 s
                        //   窗口内快速复核 8770——自然休眠会在 105–883 ms 内唤醒（零闪烁），真正关闭
                        //   AirDrop 则在 ~1.2 s 内连续拒连并立刻清屏；
                        // · 未上屏/已隐藏/残缺记录：直接移除并立墓碑。
                        String instance = field[1].endsWith(SUFFIX)
                                ? field[1].substring(0, field[1].length() - SUFFIX.length())
                                : field[1];
                        List<Peer> removed = new ArrayList<>();
                        java.util.Iterator<Peer> it = peers.values().iterator();
                        while (it.hasNext()) {
                            Peer candidate = it.next();
                            if (!instance.equals(candidate.name) && !field[1].equals(candidate.host)) {
                                continue;
                            }
                            if (candidate.connectable() && !candidate.unproven && !candidate.gone) {
                                if (goodbyeVerify == null) {
                                    goodbyeVerify = new ArrayList<>();
                                }
                                goodbyeVerify.add(candidate);
                            } else {
                                removed.add(candidate);
                                it.remove();
                            }
                        }
                        if (!removed.isEmpty()) {
                            long byeAt = System.currentTimeMillis();
                            for (Peer victim : removed) {
                                if (victim.connectable()) {
                                    buried.put(Addresses.bare(victim.address), new Grave(victim, byeAt));
                                }
                            }
                            trace("goodbye " + field[1] + " — removed inactive record immediately");
                            changed = true;
                        }
                    }
                    case "srv" -> {
                        Peer peer = peer(field[1]);
                        peer.host = field[2];
                        peer.port = PeerMemory.parsePort(field[3]);
                        touch(peer);
                        changed = true;
                    }
                    case "addr" -> {
                        if (own.contains(Addresses.bare(field[2]))) {
                            // 自己的宣告绕回来了。这里原来只做「不填地址」，于是这个实例会一直
                            // 挂在表里：地址永远空（所以永远 partial）、记录又一直刷新（所以永远
                            // 不过期），最后变成一行常驻的
                            // `nothing connectable yet (1 instance(s) with partial records)`——
                            // 表里明明空了却写着 1，把「对面真的走了」这件事盖住了。
                            //
                            // 地址是自己的，就证明**这个 host 就是我们**。实例名每分钟换一次，
                            // 所以按 host 整个收掉，而不是只收这一条。
                            if (peers.values().removeIf(peer -> field[1].equals(peer.host))) {
                                changed = true;
                            }
                            continue;
                        }
                        // 别人的地址进来了——不论这条记录最后有没有用上，它都证明了一件事：
                        // 这条 socket 听得见。{@link #foreign} 只记这个，不记「谁说的」。
                        foreign++;
                        lastForeign = System.currentTimeMillis();
                        heardEver = true;
                        // 真有人答了，退避从头开始。以前这一句在 browse 循环里按「不聋」复位，
                        // 而「刚重开」天生就是不聋（`quiet` 从 `openedAt` 起算），于是它每轮
                        // 都把退避洗回最短档——见 browse 循环里那段注释。
                        deafWait = DEAF_RETRY_MS;
                        // 地址行属于主机名，回填给所有指向这台主机的实例。
                        for (Peer peer : peers.values()) {
                            if (peer.host.equals(field[1])) {
                                // 先记「听到了」，再看地址有没有变——两件事。
                                //
                                // 以前这一句在 if 里面，于是同一台设备反复答同一个地址时，
                                // 它答得再勤也算沉默：地址没「变好」，时刻就不刷新。
                                // 这不是理论问题——应答本来就是重复的，所以正确实现的
                                // responder 永远刷新不了它，{@link #expire} 于是把一台明明
                                // 在应答的设备删掉，过一秒又被下一条 SRV 加回来。
                                touch(peer);
                                String address = field[2];
                                if (Addresses.better(address, peer.address)) {
                                    peer.address = address;
                                    changed = true;
                                }
                            }
                        }
                    }
                    case "txt" -> {
                        // 两个键各有去处：型号决定列表里画什么，指纹决定这条连接能连到谁。
                        // 其余键（flags 等）这一侧不读，`browse.rs` 也只报了这三个。
                        // 指纹那一项的键名是 `h`——对端就是这么发的，见 `Responder.java`。
                        if ("model".equals(field[2])) {
                            Peer peer = peer(field[1]);
                            touch(peer);
                            peer.model = field[3];
                            changed = true;
                        } else if ("h".equals(field[2])) {
                            Peer peer = peer(field[1]);
                            touch(peer);
                            peer.fingerprint = field[3].trim();
                            changed = true;
                        }
                    }
                    default -> { }
                }
            }
            // 换实例名的那个新对端，先把地址从旧的上面接过来，再往下判「能不能连」。
            // 顺序压在这里而不是循环开头：同一条报文里常常带着新实例的 SRV 和旧实例的 goodbye，
            // 先把这一轮读完，接过来的地址才不会立刻被下一行抹掉。
            changed |= inherit();
            // 一台设备凑齐「地址 + 端口」的那一刻记一笔。
            //
            // 这是人眼在列表里看见它的时刻，也是「对方一开 AirDrop，我们多久显示」唯一的可测
            // 证据。没有这一行，这件事只能靠感觉形容（「有时候要等一会儿」），也就没法回答
            // 「还能不能再快」。
            long now = System.currentTimeMillis();
            for (Peer peer : peers.values()) {
                // 这条地址刚被敲门证死过（见 {@link #BURIED_MS}）：记录齐全也不算数，先藏起来
                // 等一次验证。AirDrop 关掉之后 iOS 会拿缓存继续答 mDNS，记录和端口会给出相反
                // 的答案，而这里只信端口。
                if (!peer.unproven && peer.connectable()) {
                    Grave dead = buried.get(Addresses.bare(peer.address));
                    if (dead != null && now - dead.when < BURIED_MS) {
                        peer.unproven = true;
                        peer.reported = false;
                        trace("suspect " + peer.name + "@" + peer.address
                                + ": records are back but this address was proved gone "
                                + ((now - dead.when) / 1000) + " s ago — knocking before showing it");
                    }
                }
                // 已标记 gone 的旧表项若本轮又收到了新鲜 AirDrop 记录（例如关后再开），
                // 不等 watch() 周期，立刻敲门验证 8770：通则 ~15 ms 秒回屏，不通则零闪烁。
                if (peer.gone && peer.connectable() && peer.seenAt >= batchNow) {
                    knockNow(peer, now);
                }
                if (peer.connectable() && !peer.reported && !peer.unproven) {
                    peer.reported = true;
                    peer.readyAt = now;
                    entering = true;
                    trace("ready " + peer.name + "@" + peer.address + ":" + peer.port
                            + " after " + (now - startedAt) + " ms of browsing");
                    // 它刚变得能连，也就是「人可能在挑文件」的那一刻。趁这段时间把邻居解析做掉，
                    // 等 SYN 真的要出去时不必再等一次 NS 的重传（见 {@link #warm}）。
                    warm(peer, now);
                }
            }
        }
        // 名单只在有新的一台进列表时重写：写盘是异步的，但没必要每收一包就攒一次。
        if (entering) {
            remember();
        }
        if (goodbyeVerify != null) {
            for (Peer candidate : goodbyeVerify) {
                beginVerify(candidate, "goodbye");
            }
        }
        return changed;
    }

    /**
     * 让还没拿到地址的新实例，从同一台主机的旧实例那里把地址接过来。
     *
     * <p># 为什么必须有这一步
     *
     * <p>iPhone 的实例名每分钟换一次（Apple 的隐私设计），换的时候它先发新实例的 SRV，再撤掉旧的。
     * 而「能连」要求地址和端口都在，<b>地址挂在主机名上、要等另一条 addr 记录</b>——于是换名字的
     * 那一段里，表里同时躺着：一个还在沉默的旧实例，和一个只有端口没有地址的新实例。旧实例被
     * {@link #expire} 判死删掉，新实例又还上不了列表，{@code ready() == 0}。人看到的就是
     * 「设备自己消失了，过几秒又回来」——而它从头到尾都是同一台手机，地址一次都没变。
     *
     * <p>2026-11-19 15:57 的日志正是这一刻：{@code dropped … after 2727 ms} 之后紧跟一行
     * {@code nothing connectable yet (1 instance(s) with partial records)}——被删的是旧名字，
     * 留下的那一个就是新名字，它缺的只是地址。
     *
     * <p># 凭什么敢把地址抄过去
     *
     * <p>SRV 里的主机名（{@code xxx.local}）属于机器，不属于实例。同一个主机名下的所有实例，
     * 地址就是同一个，所以这不是猜，是读出来的结论。抄的只有地址和指纹——节奏统计不抄：那是
     * 旧实例的样本，新实例自己会重新量。
     *
     * <p># 交完就把旧的删掉
     *
     * <p>留着等 {@link #expire} 的 {@code retired} 那一圈再删，表里会有最多 250 毫秒同时躺着
     * 两个同地址的实例，而 {@link #announce} 与界面的重画都按实例名去重——那 250 毫秒里屏上是
     * 两格一模一样的设备。既然地址已经交接完，旧的这一格就没有存在理由了。
     *
     * @return 表有没有被改动过（交给了谁、或者删掉了谁）
     */
    private boolean inherit() {
        boolean changed = false;
        // 先在快照上找、再写回 peer，避免边遍历边改表。
        List<Peer> all = new ArrayList<>(peers.values());
        for (Peer peer : all) {
            if (!peer.address.isEmpty() || peer.host.isEmpty()) {
                continue;
            }
            for (Peer other : all) {
                if (other == peer || !peer.host.equals(other.host) || other.address.isEmpty()) {
                    continue;
                }
                peer.address = other.address;
                peer.scope = other.scope;
                if (peer.fingerprint.isEmpty()) {
                    peer.fingerprint = other.fingerprint;
                }
                if (other.gone) {
                    peer.unproven = true;
                    peer.reported = false;
                }
                trace("inherited " + peer.address + " for " + peer.name + " from " + other.name
                        + " — same host, so it is the same device under a new instance name");
                peers.remove(other.name);
                changed = true;
                break;
            }
        }
        return changed;
    }

    /**
     * 把记下来的地址变成能直接交给 socket 的 {@link InetAddress}。
     *
     * <p>链路本地 IPv6 必须带 scope：内核要知道从哪块网卡发出去。不带的话 {@code connect}
     * 既不超时也不拒绝，而是立刻回 {@code EINVAL}——看起来像对端不可达，其实请求本身就不合法。
     * 发现它的时候我们手里正好有那块网卡，所以记在 {@link Peer#scope} 上带过来。
     */
    public static InetAddress address(Peer peer) throws IOException {
        InetAddress parsed = InetAddress.getByName(peer.address);
        if (!(parsed instanceof Inet6Address) || !parsed.isLinkLocalAddress()) {
            return parsed;
        }
        Inet6Address v6 = (Inet6Address) parsed;
        int scope = v6.getScopeId();
        if (scope == 0) {
            scope = peer.scope;
        }
        if (scope == 0) {
            // 一条线索都没有时交还给系统：它至少还能在单网卡的情况下猜对。
            return v6;
        }
        return Inet6Address.getByAddress(null, v6.getAddress(), scope);
    }

    /**
     * 趁人还在挑文件，先让内核把对端的邻居解析做掉。
     *
     * <p># 省掉的是什么
     *
     * <p>链路本地 IPv6 的第一跳不是路由，是邻居解析：内核先要问一句「这个 {@code fe80::} 是谁」，
     * 拿到应答才能把包递到二层。而 AWDL 的信道按时隙开合，那条 NS 一旦落在关着的窗口里就得等
     * 重传。上游 {@code houji-airdrop} 量过同一件事：首次 {@code /Discover} 建连 **1.761 秒**，
     * 其中绝大部分是首包 SYN 吃了一次 1 秒的 RTO；而三秒之后正式 {@code /Upload} 建连只要
     * **8 毫秒**——同一台设备、同一条链路，差别只在邻居表里有没有那条记录。
     *
     * <p>一秒在我们这儿更贵：它在慢启动之前把整档速率白吃掉一次，而用户在分享面板上看见设备
     * 到点发送常常只隔一两秒，等的人会以为卡住了。
     *
     * <p># 为什么落在「刚能连」这一刻
     *
     * <p>那是 {@link #absorb} 里唯一知道「地址和端口都齐了」的地方：比「收到第一条 SRV」晚
     * （地址挂在主机名上，常常分两包到），又比用户点发送早得多。提前到这里，NS 与 NA 的往返
     * 就发生在人挑文件的时候，SYN 出去时邻居条目已经是 REACHABLE。
     *
     * <p># 为什么是 UDP 而不是 {@code connect()}
     *
     * <p>TCP 会在对面留下一次半截握手——端口是开的，它会接受，然后被我们立刻关掉，在 AirDrop
     * 的记录里留一笔没人要的连接。而这里要的只是「让内核去问一句它是谁」，一个字节的 UDP 打到
     * {@code discard} 就够，对端连套接字都不会创建。收不到应答也无所谓：**NS 已经发出去了，
     * 那才是这条预热唯一的产出。**
     */
    private void warm(Peer peer, long now) {
        if (peer.address.isEmpty() || peer.port == 0) {
            return;
        }
        String key = Addresses.bare(peer.address);
        Long last = warmed.get(key);
        if (last != null && now - last < WARM_EVERY_MS) {
            return;
        }
        // 一条地址一条记录，设备走了不会自己消失。攒到几十条就清空重建：它是纯缓存，
        // 重建的代价只是一次多余的预热，而逐条淘汰要记两倍的状态。
        if (warmed.size() > 64) {
            warmed.clear();
        }
        warmed.put(key, now);
        submit(knocker, () -> sendWarm(peer));
    }

    /** {@link #warm} 的活儿。跑在 {@link #knocker} 上：send 不阻塞，三个包是一瞬间的事。 */
    private void sendWarm(Peer peer) {
        InetAddress target;
        try {
            target = address(peer);
        } catch (IOException no) {
            trace("warm " + peer.name + ": no usable address (" + no.getMessage() + ")");
            return;
        }
        byte[] one = new byte[1];
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(null);
            // 显式绑一个 IPv6 通配地址：无参构造绑的是 IPv4 的 0.0.0.0，往 fe80:: 发会落到
            // 另一套栈上。绑失败也不影响结果，所以外面的 catch 一起兜住。
            socket.bind(new InetSocketAddress(InetAddress.getByName("::"), 0));
            for (int i = 0; i < WARM_PULSES; i++) {
                socket.send(new DatagramPacket(one, one.length, target, WARM_PORT));
            }
            trace("warm " + peer.name + "@" + peer.address + ": " + WARM_PULSES
                    + " probes out, the first SYN will not wait for a neighbour");
        } catch (Exception failed) {
            trace("warm " + peer.name + "@" + peer.address + " failed: " + failed);
        } finally {
            if (socket != null) {
                socket.close();
            }
        }
    }

    /**
     * 这台主机的新地址是否比手上的更该用。
     *
     * <p>链路本地 IPv6 优先，因为 AWDL 只有它；其次是任何 IPv6；最后才是 IPv4。地址越「具体」
     * 越好用：{@code fe80::} 上连着的那台 iPhone 是唯一能收文件的路径，而 {@code 192.168}
     * 上那台多半是另一个人。
     */
    
    
    /** 取出（或建出）一台对端。实例名去掉服务后缀才是名字。 */
    private Peer peer(String instance) {
        String name = instance.endsWith(SUFFIX)
                ? instance.substring(0, instance.length() - SUFFIX.length())
                : instance;
        Peer peer = peers.get(name);
        if (peer == null) {
            peer = new Peer(name);
            touch(peer);
            peer.scope = channel.nicIndex();
            peers.put(name, peer);
        }
        return peer;
    }

    /**
     * 记一笔「关于它的记录到了」。
     *
     * <p>**只刷 {@link Peer#seenAt}，不碰 {@link Peer#heardFrom}**：后者是「收到过几个包」的
     * 计时器，由 {@link #receive} 那一侧独占。这里也刷的话，间隔永远是 0（absorb 先跑，heard
     * 后跑，瞬间就被填成当前时刻），节奏量不出来——真机上第一次跑就是 `gaps=0`，一行样本都
     * 没攒到。两个时刻记的是两件事，就该由两条路径各自维护。
     */
    private static void touch(Peer peer) {
        peer.seenAt = System.currentTimeMillis();
    }

    /**
     * 丢掉太久没再出现的对端，返回丢掉的个数。
     *
     * <p>每轮循环都调一次（收包 250 毫秒超时，所以大约每 250 毫秒一次），不只在收包超时时调
     * ——理由见 {@link #loop}，那是「关了还显示」的根因。
     */
    private int expire() {
        long now = System.currentTimeMillis();
        // 我们这侧还听得见吗？`lastForeign` 是「最后一条**别人的**地址记录」的时刻，自己的宣告
        // 绕回来不算（那一条在上面被 own 挡掉了）。它一停，表里每一台的「沉默」就同时开始涨，
        // 因为它们量的是同一件事：这条 socket 上还有没有声音。
        boolean deaf = LivenessState.deaf(lastForeign, now);
        synchronized (peers) {
            if (isBusy()) {
                return 0;
            }
            // 先办「回来了」，再办「走了」。这一步必须在浏览线程上：守望量到了就写在碑上，
            // 表的改动集中在这里，{@link #absorb} 那些不加锁的遍历才不会撞上并发修改。
            resurrect();
            int before = peers.size();
            // 「还在」的证据有两个来源：它答了（seenAt，记录解析出来了），或者它只是在说话
            // （heardFrom，查询包）。后者以前根本不算数，于是一台明明在链路上不停发查询的
            // iPhone，会因为「没答出我们能解析的记录」被删掉——手机就在手边、AirDrop 开着，
            // 列表里却是空的，过一秒它又被下一帧查询带回列表。这就是「闪烁」。
            peers.values().removeIf(peer -> {
                // 判定在 LivenessState（锁内零 IO 的状态机），这里只执行它的决定：立碑、
                // 留日志、投递敲门。谁、沉默多久、按什么阈值这些数字下面用得到。
                long silence = now - LivenessState.lastHeard(peer);
                switch (LivenessState.decide(peer, now, deaf)) {
                    case KEEP:
                        return false;
                    case KNOCK_NOW:
                        // 冒出来的可疑对端不等阈值：它本来就不是靠沉默被发现的，是「记录说有、
                        // 端口说没有」这对矛盾。等到期只会在屏幕上多挂几秒假的格子。
                        knockNow(peer, now);
                        return false;
                    case KNOCK:
                        // 还没到期，但已经静得够久了：敲一下门，把「它在睡」和「它走了」分开。
                        // 这一句是 20 秒门槛的解药——两条路（deaf 与 timeout）都要等 20 秒，
                        // 而敲门只要 1.2 + 0.6 + 0.6 秒就能给出答案。
                        knockIfDue(peer, silence, now);
                        return false;
                    case DROP_GONE:
                        // 敲过门了，而且它没应。这条路比按沉默删短得多，因为它的证据不在 mDNS 上：
                        // 一台关掉 AirDrop 的 iPhone 会话全静，但它的 8770 也一起不接了——那个
                        // 「不接」是 knock 量出来的，和「睡了几秒」这种时间猜测没关系。
                        //
                        // 先把墓碑立上再删。删掉之后表里再没有一件事记得「这个地址刚被验过」，
                        // 而下一包缓存应答一两秒就到——没有这块碑，它原样就回来了，见 #BURIED_MS。
                        if (!peer.address.isEmpty()) {
                            buried.put(Addresses.bare(peer.address), new Grave(peer, now));
                        }
                        // 措辞改了两次。第一次：这条路也要安静满地板才删，所以它不是
                        // 「不靠沉默、只看端口」，而是两件事同时成立。第二次（2026-11-27
                        // 真机现场）：地板不再是常数，而是 mDNS 那条 20 秒的沉默线——
                        // 端口回绝只说明「现在发不出去」，不说明「它不在」；按常数删会把一台
                        // 就在手边的 iPhone 删掉（用户报的第 2 条）。见 `LivenessState.goneFloor`。
                        long floor = LivenessState.goneFloor(peer);
                        trace("dropped " + peer.name + "@" + peer.address + " after " + peer.knocks
                                + " unanswered knocks at port " + peer.port + ", once its silence passed "
                                + floor + " ms (" + silence
                                + " ms, rhythm " + peer.period + " ms, max " + peer.gapMax
                                + " ms) — the port said no and the quiet outlasted the floor");
                        return true;
                    case DROP_SILENT:
                        // 删掉的那一刻必须写清楚：谁、沉默多久、按什么阈值、节奏是多少、样本几个。
                        // 只看到「列表空了」是调不动阈值的——而这条路径的每个数都只能用真机上的
                        // 行为来定。后两个数（gaps / max）是阈值里唯一可变的那个来源，不写下来就
                        // 分不清「按 2.2 秒兜底删的」和「按实测的丢包宽度删的」。
                        trace("dropped " + peer.name + "@" + peer.address + " after " + silence
                                + " ms of silence (threshold " + LivenessState.timeout(peer)
                                + ", rhythm " + peer.period
                                + " ms, gaps " + peer.gaps + ", max " + peer.gapMax + " ms"
                                + (deaf ? ", link silent " + (lastForeign == 0
                                        ? "since open" : "for " + (now - lastForeign) + " ms") : "") + ")");
                        return true;
                }
                throw new AssertionError("unreachable");
            });
            // 一台设备只有一个当前实例，但实例名每分钟换一次（Apple 的隐私设计）。
            //
            // 以前旧的靠「再也收不到它的 SRV」自然过期；现在 {@link #heard} 按地址续命，
            // 旧名字会被新名字的包一起喂活，于是在列表里出现一模一样的两格——这正是「先看见
            // 一个名字、一瞬间又变成另一个」的另一半真相。地址没变、名字换了，收掉旧的。
            List<Peer> alive = new ArrayList<>(peers.values());
            for (Peer older : alive) {
                if (older.address.isEmpty()) {
                    continue;
                }
                for (Peer newer : alive) {
                    // 可疑的那一个不能顶掉能看见的那一个：同一台设备换名字时，新名字要是还没
                    // 验明正身，收掉旧名字的结果就是「屏幕上唯一那台也一起没了」。
                    if (newer == older || newer.unproven
                            || !Addresses.bare(newer.address).equals(Addresses.bare(older.address))) {
                        continue;
                    }
                    if (newer.seenAt > older.seenAt) {
                        peers.remove(older.name);
                        trace("retired " + older.name + " — same address as " + newer.name);
                        break;
                    }
                }
            }
            // 判据标定（2026-11-27）：每约 5 秒打一行每台对端的三种「新鲜度」。
            // 要回答的问题只有一个——**它答不答我们的 mDNS 查询**能不能代表「AirDrop 开着」。
            // presence（守护侧 PSF）只能证明它在链路上：实测切「仅联系人」、锁屏时它照样每秒发，
            // 年龄一直 6–112 ms。所以「服务开没开」只能看这一行里的 seen_ms。
            if (now - lastSeenTrace >= 5_000) {
                lastSeenTrace = now;
                for (Peer peer : peers.values()) {
                    trace("seen " + peer.name + " seen_ms=" + (now - peer.seenAt)
                            + " heard_ms=" + (now - peer.heardFrom)
                            + " tcp_ms=" + (peer.portAt == 0 ? -1 : now - peer.portAt)
                            + " link_ms=" + (peer.linkAt == 0 ? -1 : now - peer.linkAt));
                }
            }
            // 墓碑只留这么久。过期之后这条地址再冒出来就是一台普通的新设备——一次历史结论
            // 不该永久压住一台真的回来的手机。
            buried.values().removeIf(grave -> now - grave.when >= BURIED_MS);
            return before - peers.size();
        }
    }

    /**
     * 该敲就敲：安静够久、没在敲、间隔也到了。
     *
     * <p>只在账还没到期时调用（见 {@link #expire}），所以它管的是「提前知道」，不是「判死」——
     * 判死在 {@link #knock} 拿到结果之后。
     */
    private volatile boolean transferring;

    /** 发送或接收大文件传输中暂停后台 8770 探活与单播催问，避免 AWDL 满载时反复超时抢占射频。 */
    public void setTransferring(boolean busy) {
        transferring = busy;
    }

    private boolean isBusy() {
        return transferring || RadioSession.isTransferring();
    }

    private void knockIfDue(Peer peer, long silence, long now) {
        if (isBusy() || !LivenessState.knockDue(peer, silence, now)) {
            return;
        }
        peer.knockedAt = now;
        peer.knocking = true;
        submit(knocker, () -> knock(peer));
    }

    /**
     * 不管安静多久，下一拍就敲——只给 {@link Peer#unproven} 用。
     *
     * <p>它和 {@link #knockIfDue} 的差别只有那个 {@link #KNOCK_AFTER_MS}：正常对端要等它静
     * 一会儿，因为它们此刻在列表里、删错了人能看见；可疑对端不在列表里，早一秒验完就早一秒
     * 出结果，等它毫无收益。
     */
    private void knockNow(Peer peer, long now) {
        synchronized (peers) {
            if (isBusy() || !LivenessState.knockOverdue(peer, now)) {
                return;
            }
            peer.knockedAt = now;
            peer.knocking = true;
        }
        submit(knocker, () -> knock(peer));
    }

    /**
     * 敲一次门，把结果记到那一台上。
     *
     * <p>成功和失败在这条链路上的含义不对称，所以处理也不对称：
     *
     * <p>**连得上 = 它还在**，而且这是全表最硬的一条证据。握手是内核完成的，应用层睡着不影响，
     * 所以它能把「应答器在睡」和「AirDrop 关了」彻底分开——前者端口还开着，后者不开。续的是
     * {@link Peer#heardFrom}，语义对得上：「它还在」。
     *
     * <p>**连不上 = 可疑**，但不是判决。SYN 可能被 AWDL 的时隙调度吃掉，也可能只是这一秒链路
     * 忙。所以连着 {@link #KNOCK_FAILS} 次才置 {@link Peer#gone}，而且 {@link #heard} 随时能
     * 把它翻回来——判断可以错，但不能错得让一台还在的设备永久消失。
     */
    /**
     * 收到 TTL=0 goodbye 或首次端口拒连后，启动「BLE reknock + 1.15 s 快速 8770 复核」：
     * <ul>
     *   <li>若对端仍是「所有人（10 分钟）」只是 20.8 s 自然会话休眠：新 tag BLE 广播会在
     *       105–883 ms 内重新拉起 8770，期间保持上屏，彻底零闪烁；</li>
     *   <li>若对端确实关闭了 AirDrop / 切仅联系人 / 锁屏：约 1.15 s 连续复核拒连后立刻置
     *       {@code gone=true} 清屏。</li>
     * </ul>
     */
    private void beginVerify(Peer peer, String trigger) {
        if (isBusy() || !running) {
            return;
        }
        long started;
        synchronized (peers) {
            if (peers.get(peer.name) != peer || !peer.connectable() || peer.unproven || peer.gone) {
                return;
            }
            if (peer.reknockAt > 0) {
                // 已在复核窗口内（例如同一轮收到多包重复 goodbye 或 watch/knock 并发撞上）：
                // 绝不重置起始时刻，免得拉长离场时间。
                return;
            }
            started = System.currentTimeMillis();
            peer.reknockAt = started;
            peer.knocks = 0;
            peer.knocking = true;
            peer.knockedAt = started;
        }
        trace("verify: " + peer.name + " triggered by " + trigger
                + " — pulsing BLE reknock & verifying port " + peer.port + " for "
                + LivenessState.VERIFY_WINDOW_MS + " ms");
        watcher.onPortRefused();
        schedule(knocker, () -> verifyStep(peer, started), LivenessState.REKNOCK_GRACE_MS);
    }

    private void verifyStep(Peer peer, long started) {
        if (!running) {
            return;
        }
        if (isBusy()) {
            synchronized (peers) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
            }
            return;
        }
        synchronized (peers) {
            if (peers.get(peer.name) != peer || peer.reknockAt != started || peer.gone) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
                return;
            }
            peer.knockedAt = System.currentTimeMillis();
        }
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(peer, PortProbe.VERIFY_TIMEOUT_MS);
        long now = System.currentTimeMillis();
        long took = now - before;
        long nextDelay = -1;
        boolean markedGone = false;
        boolean needRouteRepair = false;
        synchronized (peers) {
            if (peers.get(peer.name) != peer || peer.reknockAt != started) {
                if (peer.reknockAt == started) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                }
                return;
            }
            if (why == null) {
                int priorFails = peer.knocks;
                long elapsed = now - started;
                peer.reknockAt = 0;
                peer.knocking = false;
                peer.knocks = 0;
                peer.gone = false;
                peer.unproven = false;
                peer.heardFrom = now;
                peer.seenAt = now;
                peer.portAt = now;
                if (peer.readyAt == 0) {
                    peer.readyAt = now;
                }
                if (!peer.address.isEmpty()) {
                    buried.remove(Addresses.bare(peer.address));
                }
                trace("verify: " + peer.name + " woke up at port " + peer.port + " in " + took
                        + " ms (" + elapsed + " ms after BLE reknock, after " + priorFails
                        + " misses) — stayed visible with zero flicker");
                return;
            }
            if (PortProbe.ourFault(why)) {
                peer.reknockAt = 0;
                peer.knocking = false;
                if (MdnsLink.AWDL_TUN.equals(channel.bound())) {
                    needRouteRepair = true;
                }
                trace("verify: " + peer.name + " routing error (" + why + ") — cancelling verify");
            } else {
                if (PortProbe.refused(why)) {
                    peer.linkAt = now;
                }
                peer.knocks++;
                long elapsed = now - started;
                nextDelay = LivenessState.verifyNextDelayMs(started, peer.knocks, now);
                if (nextDelay < 0) {
                    peer.reknockAt = 0;
                    peer.knocking = false;
                    if (!peer.gone) {
                        peer.gone = true;
                        markedGone = true;
                    }
                    trace("verify: " + peer.name + " still closed at port " + peer.port + " after "
                            + peer.knocks + " probes over " + elapsed + " ms (" + why
                            + ") — hiding now");
                } else {
                    trace("verify: " + peer.name + " port " + peer.port + " closed in " + took
                            + " ms (" + elapsed + " ms elapsed, miss " + peer.knocks
                            + ") — rechecking in " + nextDelay + " ms");
                }
            }
        }
        if (needRouteRepair) {
            AwdlPower.repairLink(context);
            return;
        }
        if (markedGone) {
            feed.publish(snapshot(), null);
            return;
        }
        if (nextDelay >= 0) {
            schedule(knocker, () -> verifyStep(peer, started), nextDelay);
        }
    }

    private void knock(Peer peer) {
        if (isBusy()) {
            synchronized (peers) {
                peer.knocking = false;
            }
            return;
        }
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(peer);
        long took = System.currentTimeMillis() - before;
        boolean startVerify = false;
        boolean markedGone = false;
        boolean revived = false;
        boolean needRouteRepair = false;
        synchronized (peers) {
            peer.knocking = false;
            if (why == null) {
                // 敲通了：这条地址的墓碑当场撤销。可疑对端或已隐藏(gone)对端连上 8770 后必须
                // 立刻 feed.publish() 刷新 UI，不再干等下一包 mDNS 改动。
                boolean doubt = peer.unproven;
                revived = doubt || peer.gone;
                peer.unproven = false;
                if (!peer.address.isEmpty()) {
                    buried.remove(Addresses.bare(peer.address));
                }
                long now = System.currentTimeMillis();
                if (doubt) {
                    peer.reported = true;
                    peer.readyAt = now;
                    trace("knock: " + peer.name + " answered at port " + peer.port + " in " + took
                            + " ms — that was only cached records, it is really here");
                }
                if (peer.knocks > 0) {
                    trace("knock: " + peer.name + " answered at port " + peer.port + " in " + took
                            + " ms after " + peer.knocks + " misses — still here, just quiet");
                }
                if (peer.readyAt == 0) {
                    peer.readyAt = now;
                }
                peer.knocks = 0;
                peer.reknockAt = 0;
                peer.gone = false;
                peer.heardFrom = now;
                peer.seenAt = now;
                // 端口答过也算「还在」的硬证据，见 {@link Peer#portAt}。
                peer.portAt = now;
            } else if (PortProbe.ourFault(why)) {
                // 第三种失败不能算它的账：`Network is unreachable` / `No route to host` 说明本机
                // 路由表（如 table 1087 / pref 100）被系统冲掉，触发一次异步自愈修复。
                boolean doubt = peer.unproven;
                if (doubt) {
                    peer.unproven = false;
                    if (!peer.address.isEmpty()) {
                        buried.remove(Addresses.bare(peer.address));
                    }
                    revived = true;
                }
                if (MdnsLink.AWDL_TUN.equals(channel.bound())) {
                    needRouteRepair = true;
                }
                trace("knock: " + peer.name + " at port " + peer.port + " did not even leave"
                        + " — " + why + " after " + took + " ms; that is our routing, not"
                        + " their answer, so it does not count as a miss"
                        + (doubt ? " (showing it anyway)" : ""));
            } else if (!peer.unproven && !peer.gone && PortProbe.refused(why)) {
                peer.linkAt = System.currentTimeMillis();
                trace("knock: " + peer.name + " refused at port " + peer.port + " in " + took
                        + " ms — handing off to BLE reknock + fast verify");
                startVerify = true;
            } else {
                peer.knocks++;
                // 耗时和异常名一起打：用满超时 = 路上静默丢弃；几十毫秒就 Connection refused =
                // 对面明确回了个 RST。后者比前者硬，但两者都说明那个端口后面没人接。
                trace("knock: " + peer.name + " no answer at port " + peer.port + " in " + took
                        + " ms (" + why + ") — miss " + peer.knocks + " of " + KNOCK_FAILS);
                if (peer.knocks >= KNOCK_FAILS) {
                    if (!peer.gone) {
                        markedGone = true;
                    }
                    peer.gone = true;
                    trace("knock: " + peer.name + " did not answer at port " + peer.port + " "
                            + peer.knocks + " times in a row — marking it gone");
                }
            }
        }
        if (needRouteRepair) {
            AwdlPower.repairLink(context);
        }
        if (startVerify) {
            beginVerify(peer, "knock refused port " + peer.port);
            return;
        }
        if (revived || markedGone) {
            feed.publish(snapshot(), null);
        }
    }

    /**
     * 把此刻能连的设备写进磁盘。
     *
     * <p>写「能连的」而不是「见过的」：不能连的记下来也没有用，下次敲门一定敲不通，白白花掉
     * 一次 {@link #KNOCK_TIMEOUT_MS} 的可能。理由和名单的作用见 {@link #PREFS}。
     */
    private void remember() {
        StringBuilder list = new StringBuilder();
        int kept = 0;
        synchronized (peers) {
            for (Peer peer : peers.values()) {
                if (kept >= PeerMemory.REMEMBERED_MAX) {
                    break;
                }
                // 可疑的不记：它此刻正被怀疑已经走了，记下来等于把怀疑变成下一次的默认。
                if (!peer.connectable() || peer.unproven || own.contains(Addresses.bare(peer.address))) {
                    continue;
                }
                if (list.length() > 0) {
                    list.append('\n');
                }
                list.append(peer.name).append('\t').append(peer.address)
                        .append('\t').append(peer.port);
                kept++;
            }
        }
        PeerMemory.save(context, list.toString());
    }

    /**
     * 冷启动时按旧名单先敲一遍门，敲通就当场显示。
     *
     * <p>这是列表里唯一不靠 mDNS 的一条路，所以它只在「等 mDNS 明显要花掉几秒」的场合赢。
     * 敲不通就什么都不做——**不显示比显示了再删掉好**，这也正是它敢用旧名单的原因：
     * 名字可能过时（iPhone 每分钟换一个实例名），但地址不会，而且判据仍是端口开不开。
     *
     * <p>跑在敲门线程上，不占浏览线程：单个用满超时是 {@link #KNOCK_TIMEOUT_MS}，而浏览线程
     * 每 300–1000 毫秒要发一次查询，被它卡住就把「等 mDNS」这件事本身也拖慢了。
     */
    /**
     * 并行且不阻塞 {@link #knocker} 的冷启动名单复核：最多 6 条历史记录同时用短超时（600 ms）
     * 试连，连上即刻上屏；未绑上 {@code awdltun0} 时跳过 {@code fe80::} 避免在 {@code wlan0}
     * 上白耗超时。
     */
    private void launchRecall() {
        long now = System.currentTimeMillis();
        if (now - lastRecallAt < RECALL_COOLDOWN_MS) {
            return;
        }
        lastRecallAt = now;
        final boolean onAwdl = MdnsLink.AWDL_TUN.equals(channel.bound());
        final int nicIndex = channel.nicIndex();
        List<String[]> entries = PeerMemory.load(context);
        for (String[] field : entries) {
            String name = field[0];
            String address = field[1];
            int port = PeerMemory.parsePort(field[2]);
            if (name.isEmpty() || address.isEmpty() || port <= 0
                    || own.contains(Addresses.bare(address))) {
                continue;
            }
            if (!onAwdl && address.toLowerCase(java.util.Locale.ROOT).startsWith("fe80:")) {
                continue;
            }
            Thread worker = new Thread(() -> recallOne(name, address, port, nicIndex, onAwdl),
                    "opairdrop-recall-" + name);
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void recallOne(String name, String address, int port, int nicIndex, boolean onAwdl) {
        if (!running) {
            return;
        }
        Peer probe = new Peer(name);
        probe.address = address;
        probe.port = port;
        probe.scope = nicIndex;
        sendWarm(probe);
        long before = System.currentTimeMillis();
        String why = PortProbe.probe(probe, RECALL_TIMEOUT_MS);
        long took = System.currentTimeMillis() - before;
        if (!running) {
            return;
        }
        if (why != null) {
            if (onAwdl && PortProbe.ourFault(why)) {
                AwdlPower.repairLink(context);
            }
            trace("recall: " + name + "@" + address + ":" + port + " did not answer in "
                    + took + " ms (" + why + ") — leaving it to mDNS");
            return;
        }
        synchronized (peers) {
            Peer peer = peers.get(name);
            if (peer == null) {
                peer = new Peer(name);
                peer.scope = channel.nicIndex();
                peers.put(name, peer);
            }
            if (peer.address.isEmpty()) {
                peer.address = address;
            }
            if (peer.port <= 0) {
                peer.port = port;
            }
            long now = System.currentTimeMillis();
            peer.unproven = false;
            peer.gone = false;
            peer.knocks = 0;
            peer.reknockAt = 0;
            peer.reported = true;
            peer.readyAt = now;
            peer.seenAt = now;
            peer.heardFrom = now;
            peer.portAt = now;
            trace("recall: " + name + "@" + address + ":" + port + " answered in " + took
                    + " ms — showing it after " + (now - startedAt)
                    + " ms of browsing, before mDNS says anything");
        }
        feed.publish(snapshot(), null);
    }

    /**
     * 端口守望：不等 mDNS 开口，每秒直接问一次 8770 开不开。
     *
     * <p>它只做两件事，都是「mDNS 看不见、端口看得见」的那两个沿。
     *
     * <p># 在列表里的：端口一关就交给敲门去核
     *
     * <p>AirDrop 关掉之后它还会拿缓存答我们 1.44 秒（19:15:44.93 关的端口，最后一包到 46.37
     * 才停）。这 1.44 秒里「沉默」一毫秒都没攒够，{@link #knockIfDue} 于是什么也不做——它其实
     * 早就走了，我们却在等一段永远不会开始的安静。这里直接量端口，失败就转 {@link #knockNow}：
     * 判死仍然只归 {@link #knock} 那笔账管，守望只把「什么时候该问」提前了。
     *
     * <p># 埋在土里的：端口一开就放回列表，不等记录
     *
     * <p>19:15:59.84 端口就开了，记录到 19:16:02.48 才回来，中间 2.6 秒按 300 毫秒一档问了
     * 8–9 次都没人应。当时我以为是查询没带「请单播回」（QU）那一位，查过了：{@code
     * crates/ffi/src/browse.rs} 里查询的 class 就是 {@code CLASS_IN | CLASS_UNICAST}，位一直在。
     * 19:28 又量了一遍，两次的落点是同一个数：
     * <pre>
     * 19:15:59.84  8770 开
     * 19:16:02.48  suspect（记录回来）        ← 端口开后 2.64 秒
     *
     * 19:28:35.774 8770 开
     * 19:28:37.808 grave（看见端口开了，当场单播问了一句）
     * 19:28:38.600 suspect（记录回来）        ← 端口开后 2.83 秒
     * </pre>
     *
     * <p>问与不问，记录都在端口开后 2.6–2.8 秒回来；而问了的那次，是问完 0.79 秒之后才回来——
     * 一个来回在这条链路上只要十几毫秒（敲门实测 9–13 毫秒，见 {@link #WATCH_TIMEOUT_MS}）。
     * 结论：**那 2.6 秒里它答不上来，不是没听见，是它还没注册完**。一句它此刻说不出来的记录，
     * 问几遍都说不出来。所以守望不再指望查询，改为直接把墓碑里那台设备放回列表（见
     * {@link #revive}）：端口开着的那一秒它就已经在全表最硬的判据上成立了，名字晚一两秒对齐
     * 不影响任何一件事。
     *
     * <p>墓碑**不在这里撤**，也不在这里上屏：守望只把「端口通了」写在碑上（{@link
     * Grave#answered}），由浏览线程在下一拍把它放回列表（{@link #resurrect}）。表的写权只归
     * 浏览线程一处，判据也还是那一条：TCP connect 通了——这条路上没有第二种「还在」的定义。
     */
    private void watch() {
        long next = System.currentTimeMillis();
        long lastAskAt = 0;
        while (running) {
            // 睡到「下一拍」，不是「睡一拍」：探测本身是阻塞的，固定 sleep 会把真实周期拉成
            // 节拍 + 探测耗时，相位一路往后漂。
            next += WATCH_EVERY_MS;
            long wait = next - System.currentTimeMillis();
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException stopped) {
                    return;
                }
            } else {
                next = System.currentTimeMillis();
            }
            if (!running) {
                return;
            }
            if (isBusy()) {
                continue;
            }
            long now = System.currentTimeMillis();
            boolean shouldAsk = now - lastAskAt >= WATCH_ASK_EVERY_MS;
            if (shouldAsk) {
                lastAskAt = now;
            }
            // 先把墓碑抄一份出来：下面每一次探测都是阻塞的，绝不能攥着 peers 那把锁跑。
            List<String> addresses = new ArrayList<>();
            List<Grave> graves = new ArrayList<>();
            synchronized (peers) {
                for (Map.Entry<String, Grave> entry : buried.entrySet()) {
                    addresses.add(entry.getKey());
                    graves.add(entry.getValue());
                }
            }
            for (int i = 0; i < graves.size(); i++) {
                Grave grave = graves.get(i);
                String address = addresses.get(i);
                if (grave.answered) {
                    continue;
                }
                if (channel.nicIndex() != 0) {
                    grave.peer.scope = channel.nicIndex();
                }
                String graveWhy = PortProbe.probe(grave.peer, PortProbe.WATCH_TIMEOUT_MS);
                if (graveWhy != null) {
                    if (MdnsLink.AWDL_TUN.equals(channel.bound()) && PortProbe.ourFault(graveWhy)) {
                        AwdlPower.repairLink(context);
                    }
                    continue;
                }
                synchronized (peers) {
                    if (buried.get(address) == grave) {
                        grave.answered = true;
                    }
                }
            }
            boolean deaf = LivenessState.deaf(lastForeign, now);
            List<Peer> watching;
            synchronized (peers) {
                watching = new ArrayList<>(peers.values());
            }
            for (Peer peer : watching) {
                if (shouldAsk && peer.connectable()) {
                    ask(peer);
                }
                if (!peer.connectable() || peer.unproven || peer.knocking || peer.reknockAt > 0) {
                    continue;
                }
                if (!peer.gone && now - peer.knockedAt < LivenessState.KNOCK_EVERY_MS) {
                    continue;
                }
                String why = PortProbe.probe(peer, PortProbe.WATCH_TIMEOUT_MS);
                if (why == null) {
                    long okAt = System.currentTimeMillis();
                    boolean wasGone;
                    synchronized (peers) {
                        wasGone = peer.gone;
                        peer.portAt = okAt;
                        peer.seenAt = okAt;
                        peer.heardFrom = okAt;
                        peer.reknockAt = 0;
                        if (peer.knocks > 0 || peer.gone) {
                            peer.knocks = 0;
                            peer.gone = false;
                        }
                    }
                    if (wasGone) {
                        trace("watch: " + peer.name + " port " + peer.port + " reopened — showing immediately");
                        feed.publish(snapshot(), null);
                        ask(peer);
                    }
                    continue;
                }
                if (PortProbe.ourFault(why)) {
                    if (MdnsLink.AWDL_TUN.equals(channel.bound())) {
                        AwdlPower.repairLink(context);
                    }
                    continue;
                }
                if (PortProbe.refused(why)) {
                    peer.linkAt = System.currentTimeMillis();
                    // 收到 RST 时若对端当前仍显示在屏上（!peer.gone），直接原地触发 BLE reknock +
                    // 快速 8770 复核，省掉多一轮 TCP 往返。
                    if (!peer.gone && !peer.knocking && peer.reknockAt == 0) {
                        beginVerify(peer, "watch refused port " + peer.port);
                    }
                    continue;
                }
                if (peer.gone) {
                    continue;
                }
                if (deaf) {
                    continue;
                }
                knockNow(peer, System.currentTimeMillis());
            }
        }
    }

    /**
     * 把守望已经量到「端口通了」的墓碑放回列表。跑在浏览线程上，由 {@link #expire} 每拍叫一次。
     *
     * <p>只在浏览线程改表，理由写在 {@link Grave#answered} 上。代价是这批设备要等下一拍
     * （收包超时是 250 毫秒）才上屏——和它替掉的那 2.8 秒比，250 毫秒不值得去抢。
     */
    private void resurrect() {
        List<String> ready = new ArrayList<>();
        for (Map.Entry<String, Grave> entry : buried.entrySet()) {
            if (entry.getValue().answered) {
                ready.add(entry.getKey());
            }
        }
        // 先收名字再动手：revive 会删 entries，边遍历边删是另一条 CME。
        for (String address : ready) {
            Grave grave = buried.get(address);
            if (grave != null) {
                revive(address, grave);
            }
        }
    }

    /**
     * 端口答了：把墓碑里那台设备放回列表，不等它的记录。
     *
     * <p># 凭什么现在就敢上屏
     *
     * <p>「连得上 = 还在」是全表最硬的一条证据（见 {@link #knock}），而这里做的和它一模一样：
     * 一次 TCP connect。它通了，就已经是最强的结论，没有第二条判据能说它不在——所以
     * 「等记录 → 发现可疑 → 敲门 → 上屏」这条链里，**头一步是纯等待**。19:28 的实测：端口
     * {@code 19:28:35.774} 就开了，记录 {@code 38.600} 才回来，那 2.8 秒里它一次都没答我们
     * （见 {@link #watch}）：它在注册，不在回答。
     *
     * <p># 名字会短暂是旧的，而这不是问题
     *
     * <p>碑里存的是它被证死之前的样子，实例名可能已经过期（Apple 每分钟换一次）。列表画的
     * 却是 {@link Peer#kind()}——TXT 里的型号，见 {@link Peer#name} 的说明——实例名只做表键和
     * 日志。等真正的记录在一两秒后回来，新实例名会带着同一台机器的地址走 {@link #inherit}，
     * 旧的那格自动退掉。**指纹也是旧的**，但证书不会在两分钟内换：真换了，握手那一关会拒绝，
     * 而不是在这条路上错认。
     *
     * <p># 为什么不排一次敲门
     *
     * <p>{@link #knock} 拿到的就是同一个 connect 的结果，再敲一遍只多一次往返，还要排在
     * {@link #recall} 后面排队。唯一的实质差别是它顺手撤碑——这里也撤，并且撤在同一把锁里。
     */
    private void revive(String address, Grave grave) {
        long now = System.currentTimeMillis();
        Peer back;
        synchronized (peers) {
            // 这一拍之前别人可能已经办完了：{@link #knock} 成功会撤碑。碑不在就什么都别做
            // ——判据只有这一处。
            if (buried.get(address) != grave) {
                return;
            }
            buried.remove(address);
            // 记录有可能先一步把它带回来了，那一份此刻挂着 unproven 藏在表外。表里那份比碑新
            // （记录是刚读到的，碑是两分钟前的样子），所以优先用它；表里没有才把碑那份放回去。
            Peer known = peers.get(grave.peer.name);
            back = known == null ? grave.peer : known;
            if (known == null) {
                peers.put(back.name, back);
            }
            if (back.port <= 0) {
                back.port = grave.peer.port;
            }
            if (channel.nicIndex() != 0) {
                back.scope = channel.nicIndex();
            }
            back.unproven = false;
            back.gone = false;
            back.knocks = 0;
            back.reknockAt = 0;
            back.knocking = false;
            back.reported = true;
            back.readyAt = now;
            // 三个时刻都得是现在：seenAt / heardFrom / portAt 全部同步刷新。
            back.seenAt = now;
            back.heardFrom = now;
            back.portAt = now;
            dirty = true;
        }
        trace("revived " + back.name + "@" + address + ":" + back.port + " — its port answered "
                + ((now - grave.when) / 1000) + " s after the tombstone, so it is here;"
                + " the records can catch up on their own");
        // 还是要问一句：真正要对齐的是型号和指纹（都在 TXT 里），而碑里那份可能已经隔了
        // 一个实例名的周期。这一句不参与判决，只为让名字早一点到位。
        ask(back);
    }

    /**
     * 守望的一次成功探测：它还在。
     *
     * <p>不能只「什么都不做」。{@link Peer#knocks} 是「连着几次敲不通」的账，而它原来只有
     * {@link #knock} 成功时才会清零。守望比 {@link #knockIfDue} 勤得多——一秒一次——于是
     * **一次瞬时丢包留下的那个 1 会一直挂在账上**，等哪天再丢一包就凑满 {@link #KNOCK_FAILS}
     * 变成一次误删，而两次失败可能隔着十分钟。连得上就是全表最硬的那条「还在」的证据，这里
     * 把账清掉，语义和 {@link #knock} 里那一句完全一样。
     */
    private void alive(Peer peer) {
        synchronized (peers) {
            peer.knocks = 0;
            peer.gone = false;
        }
    }

    /**
     * 单播问一句：把这条查询直接发给它的 5353。
     *
     * <p>和 {@link #prompt} 发的是同一串字节（带 QU 位，见 {@code crates/ffi/src/browse.rs}），
     * 差别只在「谁能当收信人」：那边只问在列表里的，这条问的是一个具体地址。
     *
     * <p>**它不参与判决**，只为让记录早一点到。19:28 量过：刚注册完的那台对端对着单播查询
     * 0.79 秒才答，而这 0.79 秒里它本来也会自己宣告——所以这一句省不下那 2.6 秒的注册时间，
     * 别指望它。它值钱的地方是「已经上屏了，但型号和指纹还是旧的」那一小段：问一句能让它们
     * 早一两百毫秒对齐。
     */
    private void ask(Peer peer) {
        MulticastSocket open = channel.socket();
        if (open == null || open.isClosed()) {
            return;
        }
        try {
            byte[] query = Native.mdnsQuery();
            open.send(new DatagramPacket(query, query.length, address(peer), PORT));
        } catch (Exception lost) {
            // 地址暂时不可用，或者 socket 刚被关掉。下一拍再来，这里不是判断的地方。
        }
    }

    /** 把当前列表送到主线程。合并成一次回调，避免一屏几十次刷新。 */
    /** 浏览这一层的状态很少变，变的时候留一行；多了反而看不见。 */
    private static void trace(String line) {
        Log.i(TAG, "browse: " + line);
    }

}
