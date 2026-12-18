package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.Identity;

import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.Native;
import com.oshare.airdrop.send.SendSession;

import android.content.Context;
import com.oshare.airdrop.Log;

/**
 * 接收端的广播（评审拆分路线：从 {@code Listener} 里切出来的发现层）——mDNS 记录
 * （{@link Responder}）与蓝牙二十字节这两层「这台机器可以被发现」的实现，同一生命周期，
 * 分开启停会让中间那段变成「mDNS 说在、蓝牙说不在」，而对端只信后者。
 *
 * <p>状态行（{@code aside}）与生命周期（起/停）都收在这里；Listener 只保留「谁在问」
 * 与「什么时候该问」。
 */
public final class Announcer {

    private static final String TAG = "OPAirDrop";
    /** 接收端 BLE 0x05 敲门脉冲时长：连发 4 秒（约 40 帧低延迟广播）足以唤醒已开分享面板的 iPhone，随后自动停播防双机互敲与误唤醒路人。 */
    private static final long RECEIVE_BLE_PULSE_MS = 4_000L;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /** 广播状态变了（起来/失败/停了），页面该刷新一下。 */
    public interface Tell {
        public void say();
    }

    private final Context context;
    private final Tell tell;
    private final Object lock = new Object();
    /**
     * The announcer: the half of discovery that makes this device appear in a share sheet.
     *
     * <p>Owned here, and started only after {@code Listener.PORT} is actually bound, because the two are
     * one promise: a receiver that accepts nothing but announces anyway is worse than an
     * invisible one — it is a device a person taps and then waits on. Every caller that starts
     * the receiver therefore gets the announcement for free, and there is exactly one place
     * where the pair can drift apart.
     *
     * <p>Guarded by {@link #lock}.
     */
    private Responder announcer;

    /**
     * 这一次生命周期里已经有人去造 {@link Responder} 了。
     *
     * <p>{@link #announcer} 非 null 不足以回答这个问题：从「决定要造」到「把它放进去」之间隔着
     * {@code ServiceId.loadOrCreate} 的读文件与 {@link Responder} 的构造，那几毫秒里
     * {@link #beginAnnouncing} 可以被第二个人叫到。2026-11-18 真机上量到过，两条线程各造了一个：
     *
     * <pre>
     *   19:38:52.680  27364  ble: starting
     *   19:38:52.681  27362  ble: starting
     *   19:38:52.682  27367  announcing 7f5ed39dbd10 at air.local:8770 on awdltun0
     *   19:38:52.683  27370  announcing 7f5ed39dbd10 at air.local:8770 on awdltun0
     * </pre>
     *
     * <p>那两条线程是 {@code start()} 里的 {@link #beginAnnouncing} 和 {@link StackKeeper} 那侧
     * 链路一就绪就打来的 {@link #retryAnnouncing}——真机上链路通常比磁贴早，所以这一撞是常规
     * 路径而不是边角。后果不是多几行日志：{@link #announcer} 只装得下一个，先造的那个成了孤儿，
     * 它的 socket 与两条线程没人收，{@link #endAnnouncing} 也永远不会停它。于是「关」之后仍有人
     * 每三秒公告一次——对端看见一台点了却没人接的设备。
     *
     * <p>用一位独立的标志而不是让 {@link #announcer} 早点非 null：那个人造到一半就抛异常时，
     * 留一个空的 {@link #announcer} 会让 {@link #retryAnnouncing} 以为「有对象了，重启它」，
     * 而重启一个构造失败的对象救不回任何东西。
     *
     * <p>Guarded by {@link #lock}；{@link #endAnnouncing} 里落回 false，下一次启动是新的一次。
     */
    private boolean begun;

    /**
     * Why there is no announcer, when there is none for a reason worth saying.
     *
     * <p>Separate from {@link Responder#aside()} because it is written before the announcer
     * exists — an unreadable service-id file means there is no object to ask.
     */
    private volatile String asideProblem = "";

    /**
     * 协议栈说它在广播了没有。
     *
     * <p>这一位存在的理由只有一个：{@code overBluetooth} 是一次性的敲门，敲不开就
     * 结束了，不像 socket 那样会重连。而「先拨开关、再在权限框上点允许」是最常见的顺序——
     * 那次敲门必然发生在权限到手之前。没有这一位，就没有任何依据判断「现在再敲一次」是否
     * 有意义，只能盲目重试或者永远不试。
     *
     * <p>判据只认 {@code advertising}。原来是「开头不是 {@code failed: } 就算醒了」，那会把
     * {@code starting} 也算成已醒——而 {@code starting} 恰恰是后台线程那次调用**唯一**的返回：
     * {@code bleAdvertise()} 把注册投给电台线程之后立刻读状态，读到的一定是刚置上的
     * {@code starting}。于是 {@link StackKeeper} 那每八秒一次的补敲一旦发生，这一位就永远停在
     * true；后来栈真的回了 {@code failed:}，{@link #reannounce} 也再不会被放行——而它要补的
     * 正是「点完允许、重新敲一次」那个窟窿。
     */
    private volatile boolean announced;
    /** 接收端短脉冲 BLE 广播是否已按计划停播（避免 StackKeeper 每 8 秒误重新拉起形成双机互敲循环）。 */
    private volatile boolean blePulseCompleted;
    private Runnable pendingBlePulseStop;

    private static final java.util.concurrent.atomic.AtomicInteger SERVICE_SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 通知 {@code awdld} 更新 AWDL PSF/MIF 中的 {@code TLV_SERVICE_PARAMS}（TLV 6）及递增 {@code sui}：
     * 真机抓包证实 iPhone 关闭 AirDrop 时撤除 TLV 6、重新开启时递增 {@code sui}，
     * 否则发送面板保持 {@code awdld} 唤醒时 iPhone 不会刷新缓存，既看不到新开的接收、也清不掉已关的接收。
     */
    private static void writeServiceState(Context context, boolean active) {
        int seq = SERVICE_SEQ.incrementAndGet();
        java.io.File target = new java.io.File(context.getFilesDir(), "service-state");
        String payload = (active ? "on " : "off ") + seq + "\n";
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            out.write(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException ignored) {
            // Best effort: awdld 仍按既有状态运行。
        }
    }

    public Announcer(Context context, Tell tell) {
        this.context = context;
        this.tell = tell;
    }

    public void begin(Identity identity) {
        // 一道闸，先占位再干活。理由见 {@link #begun}：先造后发的话，两条线程会各造一个，
        // 而只有一个能被停掉。
        synchronized (lock) {
            if (begun) {
                return;
            }
            begun = true;
            blePulseCompleted = false;
            cancelBlePulseStopLocked();
        }
        try {
            ServiceId service = ServiceId.loadOrCreate(context.getFilesDir());
            Responder announcing = new Responder(
                    context,
                    service.current,
                    service.stale,
                    Responder.hostNameFor(identity.computerName()),
                    identity.certHash(),
                    Listener.PORT,
                    Responder.DEFAULT_INTERFACE,
                    tell::say);
            asideProblem = "";
            synchronized (lock) {
                if (!begun) {
                    // end() ran while Responder was being built; do not start an orphan.
                    return;
                }
                announcer = announcing;
            }
            writeServiceState(context, true);
            announcing.start();
        } catch (RuntimeException refused) {
            // 造不出来就把位子还回去，{@link #retryAnnouncing} 才还有下一次机会——它那一段
            // 「上一次连 Responder 都没造出来」说的正是这里。占着位子不放会让链路随后就绪
            // 时也只是安静地看着，而人对面看到的是一台不存在的设备。
            synchronized (lock) {
                begun = false;
            }
            asideProblem = L10n.fmt("广播未起：%s", "廣播未啟動：%s", "Broadcast failed: %s", "ブロードキャスト未開始：%s", "브로드캐스트 시작 안 됨: %s", refused);
            Log.w(TAG, "announcer could not be created", refused);
            return;
        }
        // 第二层公告：蓝牙。iPhone 的隔空投送先听这二十字节，听见了才把 AWDL 上的服务叫起来，
        // 之后才轮得到上面那条 mDNS 记录被读到。少这一层时，「查询发得完全正确、每两秒一次、
        // 却谁都不答」正是它会表现成的样子——对端在每一层都在，只是没人听 8770。
        //
        // 与 mDNS 同一个生命周期：两者都是「这台机器现在可以被发现」这句话的实现，分开启停会
        // 让中间那段变成「mDNS 说在、蓝牙说不在」，而对端只信后者。
        overBluetooth(true);
    }

    private void overBluetooth(boolean forceNewTag) {
        try {
            if (forceNewTag) {
                // 若发送面板已先打开并广播过旧随机 BLE tag，iPhone 早已处理完那次唤醒并进入退避；
                // 此刻开启接收必须强制轮换一次全新 3 字节 BLE tag，触发对端立即重查 _airdrop._tcp。
                Native.bleStop();
            }
            String line = new String(Native.bleAdvertise(context), java.nio.charset.StandardCharsets.UTF_8);
            Log.i(TAG, "ble: " + line);
            // Rust 侧把四态压成这一行（idle / starting / advertising / failed: 原因），而这里
            // 要回答的是**「现在还有一份注册在栈上吗」**，不是「这一次敲成功了吗」。
            //
            // `starting` 必须算没醒：它只说明话递出去了、回话还没到（后台线程那次调用的唯一
            // 返回），而 {@link #retryAnnouncing} 与 {@link #reannounce} 靠这一位决定「再敲
            // 一次还有没有意义」。再敲一次本身不要紧——{@code bleAdvertise} 见到 {@code
            // is_awake} 就直接回流状态行，不会重复注册。
            //
            // `already started` 要算醒：那是栈在说「已经有一份在播」（{@code ADVERTISE_FAILED_
            // ALREADY_STARTED}，见 {@code ble::explained}）。它比我们这本账更权威，所以照旧认它。
            announced = line.startsWith("advertising") || line.contains("already started");
            if (announced) {
                blePulseCompleted = false;
                scheduleBlePulseStop();
            }
        } catch (Throwable refused) {
            // 一个没有蓝牙权限的接收端仍然能在 8770 上收东西，所以这里不是错误路径。
            announced = false;
            Log.w(TAG, "ble advertisement did not start: " + refused);
        }
    }

    /** 转发由发送面板 5353 socket 截获的单播/组播 mDNS 查询给接收端应答。 */
    public void forwardMdnsQuery(byte[] packet, java.net.InetAddress address, java.net.SocketAddress from) {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        if (announcing != null) {
            announcing.handleExternalQuery(packet, address, from);
        }
    }

    /** 记录交互过的对端 IPv6（如 8770 建连或发送面板发现的 iPhone），供单播公告与单播 PTR TTL=0 撤回。 */
    public void rememberPeer(java.net.InetAddress peer) {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        if (announcing != null) {
            announcing.rememberPeer(peer);
        } else {
            Responder.rememberPeerStatic(peer);
        }
    }

    /** 当前 mDNS socket 是否已绑在最新 ifindex 的 awdltun0 上。 */
    public boolean boundToCurrentInterface() {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        return announcing != null && announcing.boundToCurrentInterface();
    }

    private void scheduleBlePulseStop() {
        synchronized (lock) {
            cancelBlePulseStopLocked();
            Runnable[] holder = new Runnable[1];
            Runnable stopTask = () -> {
                synchronized (lock) {
                    if (pendingBlePulseStop != holder[0]) {
                        return;
                    }
                    pendingBlePulseStop = null;
                    if (!begun || !announced) {
                        return;
                    }
                    blePulseCompleted = true;
                    announced = false;
                }
                if (!SendSession.active()) {
                    try {
                        Log.i(TAG, "ble pulse done (4s), stopped: "
                                + new String(Native.bleStop(), java.nio.charset.StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {
                    }
                }
            };
            holder[0] = stopTask;
            pendingBlePulseStop = stopTask;
            MAIN.postDelayed(stopTask, RECEIVE_BLE_PULSE_MS);
        }
    }

    private void cancelBlePulseStopLocked() {
        if (pendingBlePulseStop != null) {
            MAIN.removeCallbacks(pendingBlePulseStop);
            pendingBlePulseStop = null;
        }
    }

    /** 立即触发一次 mDNS 宣告（热恢复复用了旧 awdltun0 socket 时免重建直接宣告）。 */
    public void announceNow() {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        if (announcing != null) {
            announcing.announceNow();
        }
    }

    public void reannounce() {
        synchronized (lock) {
            if (announcer == null || announced || blePulseCompleted) {
                return;
            }
        }
        overBluetooth(false);
    }

    /**
     * 链路刚建好之后，把广播再起一次。幂等，可以从任何线程调用。
     *
     * <p>{@link #reannounce} 补的是「蓝牙那一下敲早了」，这一位补的是另一条、也是 2026-11-18
     * 真机上量到的那条：接收端起来的时候 AWDL 链路还不存在，{@link Responder#bind()} 抛
     * {@code 没有网卡 awdltun0}，{@code aside()} 从此一直写着「广播未起」——而链路在二十五秒
     * 后才建好。那之后有两条路，旧代码两条都没有：等下一次 {@code start()}（要人去关再开一次
     * 开关），或者就这么听着 8770 而谁也找不到。
     *
     * <p>一道闸，与 {@code reannounce} 同一个理由：接收端没在跑就不叫——广播「我在这儿、来发
     * 给我」而 8770 没在听，是比看不见更坏的一种存在。已经在跑的那一半不再直接返回：mDNS 与
     * 蓝牙是「这台机器可以被发现」的两层，只坏一层时这一句才有事可做（见下面的注释）。
     *
     * <p>{@link Responder#start()} 允许这样被叫第二次：它在失败路径上会把 opener 清掉，那时候
     * 再叫一次就是真的重新 bind 一次（看 {@code Responder#open} 里的注释，那里写的就是这个
     * 场景）。
     */
    public void retry(Identity who) {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        if (announcing == null) {
            // 上一次连 Responder 都没造出来（读 service-id 就失败了）。身份在手就再试一次，
            // 那会重走一遍读文件与起蓝牙广播。
            if (who != null) {
                begin(who);
            }
            return;
        }
        if (announcing.running()) {
            if (!announced && !blePulseCompleted) {
                overBluetooth(false);
            }
            return;
        }
        announcing.start();
    }

    /** 仅预热 BLE 广播（不触碰 mDNS/awdltun0），供 AWDL 唤醒前并行拉起发现信号（自动 4 秒短脉冲停播）。 */
    public void prewarmBle() {
        synchronized (lock) {
            blePulseCompleted = false;
            cancelBlePulseStopLocked();
        }
        if (!announced) {
            overBluetooth(false);
        }
    }

    public boolean end() {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
            announcer = null;
            // 下一次 start 是新的一次「谁去公告」，{@link #begun} 得跟着这条生命周期一起回来。
            begun = false;
            blePulseCompleted = false;
            cancelBlePulseStopLocked();
        }
        boolean stoppedResponder = announcing != null;
        if (announcing != null) {
            announcing.stop();
        }
        writeServiceState(context, false);
        // 两盏灯一起灭：只停 mDNS 会让蓝牙继续广播「我在这儿」，而对端听见之后连上来的是一
        // 个已经不在听的端口。
        //
        // 这一位跟着一起复位，因为它是「这一次生命周期的广播发出去了没有」；下一次 start 是
        // 新的一次，得重新问一遍。
        announced = false;
        // 发送面板仍打开时保留其 BLE 唤醒广播；仅在发送面板未激活时一并关闭 BLE。
        if (!SendSession.active()) {
            try {
                Log.i(TAG, "ble stopped: " + new String(Native.bleStop(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (Throwable refused) {
                Log.w(TAG, "ble advertisement did not stop: " + refused);
            }
        }
        return stoppedResponder;
    }

    /**
     * 「为什么对面看不见我」那一行的现在版本。
     *
     * <p>与 {@code Listener.state()} 分开写：接收端可以在听而广播没起来，那个组合
     * （「正在监听」+ 空的分享面板）最会把人引到错的地方去。一切正常时返回空串，
     * 让状态行自己说话。
     */
    public String aside() {
        Responder announcing;
        synchronized (lock) {
            announcing = announcer;
        }
        if (announcing != null) {
            return announcing.aside();
        }
        return asideProblem;
    }
}
