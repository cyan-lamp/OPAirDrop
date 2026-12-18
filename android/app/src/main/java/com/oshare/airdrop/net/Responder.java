package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.Identity;

import com.oshare.airdrop.App;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.Native;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The {@code _airdrop._tcp} responder: the half of discovery that makes this device appear in
 * another phone's share sheet.
 *
 * <p># Why this exists at all
 *
 * <p>A share sheet is a listener, not a poller. Measured against a real phone, the whole log of
 * a session held exactly one mDNS question: the sheet is built from whatever announcements arrive
 * while it is open, and it evicts an entry a couple of seconds after the last one. There is
 * therefore no request to answer that would have made the device appear — being in the list *is*
 * the announcement arriving. A receiver that never announces is a receiver nobody can send to,
 * however correctly it listens on 8770.
 *
 * <p># Why the socket is here and the records are in Rust
 *
 * <p>Which interface to join the group on, and the multicast lock that keeps the kernel from
 * dropping the traffic once the screen goes off, are Android's business. What the four records
 * say, in which order, with which lifetimes, and what a given question is entitled to receive —
 * all of that is {@code crates/ffi/src/respond.rs}, where it is tested on the host against the
 * legacy implementation that was the only version ever proven to appear in the sheet. This class
 * is the socket, the schedule, and the shutdown.
 *
 * <p># Why {@code awdltun0} and not {@code wonder0}
 *
 * <p>{@code wonder0} carries the same link-local and is the address the phone used to answer to,
 * but the driver delivers almost nothing back into an ethernet vif — over a 35 second run 9295
 * frames arrived on the radio and {@code wonder0}'s receive counter moved by eight — and what it
 * does emit on the way out is an ordinary 802.11 data frame, which the peer drops one layer above
 * the MAC. A tun carries plain IPv6 both ways, and {@code awdld} puts the AWDL framing underneath
 * it.
 *
 * <p># The cadence
 *
 * <p>Three seconds. Not the sixty an mDNS responder would use on a wired LAN, and not the eight
 * this app started with: eight left an entry with two seconds of headroom against the phone's own
 * eviction timer, so one lost frame was enough to make the device vanish from a panel that had
 * already listed it. Three gives three independent chances inside that timer, and it is
 * affordable only because this side asks nobody anything — a receiver is found, it does not find.
 * Every question sent from here would be a multicast round the peer has to answer, competing for
 * the same air slots the TLS handshake needs.
 *
 * <p># What this class deliberately does not do
 *
 * <p>It does not harvest the announcements of others into a peer list; that list is {@link Peers}'
 * job, on the interface a Mac would be reachable over. It does not pause while a transfer is
 * running, because {@link Listener} cannot tell a completed handshake from a connection that was
 * abandoned, and pausing on a bare accept is the mistake the legacy stack measured and retracted:
 * a phone in its retry loop opened thirty-three connections, finished one handshake, and kept the
 * announcer silent throughout.
 *
 * <p>It does not send queries, and it does not answer questions about anything but AirDrop.
 */
public final class Responder {

    private static final String TAG = "OPAirDrop";

    /** The port mDNS owns. One socket holds it, for answering and announcing alike. */
    public static final int PORT = 5353;

    /** The IPv6 multicast group mDNS uses. There is no IPv4 group here on purpose. */
    public static final String GROUP = "ff02::fb";

    /** The interface {@code awdld} creates; see the class comment for why not {@code wonder0}. */
    public static final String DEFAULT_INTERFACE = "awdltun0";

    /** Longest datagram we will look at. A responder answer with several records fits easily. */
    private static final int MAX_PACKET = 9000;

    /** 周期公告间隔（ms）：对齐 iOS 原生分享页 ~1000 ms 的公告节奏；配合 awdld 二层 DMS 单播投递。 */
    private static final long ANNOUNCE_MS = 1000L;

    /** Resolution of the schedule; also the granularity at which a stop is noticed. */
    private static final long TICK_MS = 150L;

    /** 刚开启接收时的首轮连发次数与间隔（5 包跨 0..720 ms，快速命中稀疏时隙下的 iPhone 分享页）。 */
    private static final int STARTUP_BURST = 5;
    private static final long BURST_GAP_MS = 180L;

    /** 收到对端任意 mDNS 包（说明对端此刻醒在 ch149 上）时，顺势补发一次 announce 的最短冷却。 */
    private static final long PEER_AWAKE_COOLDOWN_MS = 250L;

    /**
     * How often the interface pin is re-checked.
     *
     * <p>The pin lives in the kernel as an interface index, and this app rebuilds its link on
     * purpose: {@code awdld} creates {@code awdltun0} on every start, and each new interface gets
     * a new index. A socket still pinned to the old number answers every send with
     * {@code ENETUNREACH} while the link looks healthy from the outside.
     */
    private static final long ARM_CHECK_MS = 2_000L;

    /**
     * How many copies of the withdrawal go out when the socket closes.
     *
     * <p>One is what RFC 6762 §10.1 asks for on a link where a multicast frame is heard by
     * everyone awake. Here the peer sleeps in slots, so one frame is one chance. Three is not
     * spread over announcements the way the legacy stack spread it — the socket is closing, and
     * there is no next tick to ride on — so they leave back to back, which still triples the odds
     * without making a caller wait seconds for a stop to finish.
     */
    private static final int WITHDRAW_COPIES = 6;

    /** 撤回包之间的间隔（ms）：6 包跨 0 / 150 / 300 / 450 / 600 / 750 ms，既完整覆盖稀疏时隙又
     * 在 AwdlPower.SLEEP_DELAY_MS（1200 ms）挂起前留出 450 ms 排空余量。 */
    private static final long WITHDRAW_GAP_MS = 150L;

    /** {@code RECORD_PTR} and friends: which of the records an announcement carries. */
    public static final int RECORD_PTR = 1;
    public static final int RECORD_SRV = 2;
    public static final int RECORD_TXT = 4;
    public static final int RECORD_ADDRESS = 8;
    /**
     * NSEC：「我没有 A 记录，别等它」。
     *
     * <p>2026-11-27：Apple 设备会问 IPv4 的 A 记录，不回答就一直等，可能推迟把我们显示出来。
     * airdrop-linux（kimsherry）的实测注释写明了这一点（"This says there is none, so they stop
     * waiting for it"）。Rust 侧 {@code respond.rs} 已经能生成这条记录，但原来这里没把位传下去，
     * 所以真机上一条都没发出去（抓包：awdltun0 上是 4 条记录的 328 字节包）。
     */
    public static final int RECORD_NSEC = 16;
    public static final int RECORD_ALL =
            RECORD_PTR | RECORD_SRV | RECORD_TXT | RECORD_ADDRESS | RECORD_NSEC;

    /** Each record keeps its own published lifetime. */
    public static final int TTL_AS_PUBLISHED = -1;

    /**
     * What {@link #txt()} publishes, as one ordered map.
     *
     * <p>Four keys, and each one is load-bearing:
     *
     * <p>{@code flags} is the capability word in decimal — {@code 13311} = {@code 0x33ff},
     * which is the exact word an iPhone publishes for itself. It is decimal because that is how
     * the field is read: the same phone's own entry in a neighbouring record says
     * {@code flags=13311}, and an earlier build of the legacy app published the hex spelling
     * {@code 9e1b}, which parses as {@code 9} — still a legal word, so the mistake never failed
     * loudly, it just silently dropped the one bit that says a sender may ask. A receiver with
     * neither of the two bits the protocol requires (mixed types, pipelining) is discarded
     * before it is ever resolved, which is why this is not decoration.
     *
     * <p>Where {@code 0x33ff} comes from, and why it is copied verbatim rather than reasoned
     * about: a capture of this device's own AWDL link ({@code .work/tmp/air1.pcap},
     * frame 3) holds an Apple vendor-specific action frame — OUI {@code 00:17:f2}, category
     * {@code 0x7f}, transmitter {@code 86:b2:eb:36:35:3d} — whose TXT payload is
     * {@code flags=13311} next to the service UUID
     * {@code fb21a1ba-07a1-4ee3-b466-d7a7379ff84f}. That transmitter is not this one; this
     * device's own record in the same file is {@code h=857B86CE…} / {@code flags=137} from
     * {@code c2:1e:af:43:00:d0}. So {@code 0x33ff} is what an iPhone says about itself, captured
     * on the wire, and every value below that is not it was a guess.
     *
     * <p>Which bits, from three independent readings of the same field: the OpenDrop-derived
     * {@code AirDropReceiverFlags} table, the {@code omdrop} protocol spec's MDNS-4, and
     * arXiv 2606.26967 §3.2. They agree bit for bit, and they agree on two bits that matter
     * for how quickly a sender can reach this device:
     *
     * <p>{@code 0x002} {@code SupportsDVZip} — the upload body may arrive as DVZip blocks. The
     * spec's MDNS-5 says what its absence costs: "Without {@code SupportsDVZip}, senders upload
     * gzip", and the paper describes the same bit as "enables adaptive compression". A sender
     * that cannot use DVZip buffers the whole archive before it can compress it as one stream.
     *
     * <p>{@code 0x004} {@code SupportsPipelining} — a sender may start uploading while the
     * question is still on screen. The paper is explicit that reception and consent are separate
     * gates: "Upload data streams into memory while the Ask prompt is displayed; the semaphore
     * gates processing, not reception." Advertising it is what tells a sender it may begin
     * early instead of waiting for the answer to come back.
     *
     * <p>Two earlier values, both of them wrong, and the record of what they actually were
     * because the difference is the whole point:
     *
     * <p>{@code 137} = {@code 0x0089} — URL sharing, mixed types, Discover. The spec's own
     * "minimal receiver" example, which is what this was written as. Mandatory bits only, and
     * neither {@code 0x002} nor {@code 0x004}.
     *
     * <p>{@code 2185} = {@code 0x0889} — introduced to add those two bits, and it did not. The
     * arithmetic in the comment that shipped with it claims {@code 137 | 0x002 | 0x004}, but
     * that is {@code 143} = {@code 0x008f}; {@code 2185 & 0x002} and {@code 2185 & 0x004} are
     * both zero, and {@code 2185 ^ 137} is {@code 0x0800}. So the run that "tested DVZip and
     * pipelining" advertised neither, added a bit the reference phone does not set, and any
     * conclusion drawn from it was about nothing. {@code 0x33ff} sets both bits and clears that
     * one.
     *
     * <p>{@code 0x33ff} also sets {@code 0x040 SupportsIris}, {@code 0x100}, {@code 0x200},
     * {@code 0x1000} and {@code 0x2000}, and this comment does not claim to know what the last
     * four do. They are here because they are in the reference word and the alternative is
     * another guess: MDNS-5's "MUST NOT advertise a capability it doesn't implement" is about
     * not promising a pipeline this device will not run, and what these bits buy a sender is
     * unknown — whereas a word that differs from every phone's is a word a sender can branch on.
     * The one bit that is *cleared* is {@code 0x800}, which is clear in the reference word and
     * which the {@code 2185} run set by accident; whatever it means, no phone sets it.
     *
     * <p>{@code fl} is the same word under the name the older drafts used. iOS reads
     * {@code flags}; the drafts this code grew up on say {@code fl}. Both, because a word we
     * publish twice costs twelve bytes and a word a peer cannot find costs the device.
     *
     * <p>{@code h} is the SHA-256 of this device's certificate, which is what a sender pins
     * before it will trust a self-signed handshake. It is the fingerprint of the very identity
     * the TLS socket was built from — handed in rather than looked up here, so the two cannot
     * disagree: publishing one certificate and presenting another makes every sender see a device
     * that does not match its own advertisement, and the rejection happens on their screen where
     * there is nothing to read. Uppercase hex without separators, which is the shape iOS writes.
     *
     * <p>{@code model} is what the device calls itself, {@link Listener#systemModel()} — the
     * same string the {@code /Ask} answer carries as {@code ReceiverModelName}. It is published
     * because it is the one thing a peer is known to read from this record: this crate's own
     * {@code browse.rs} reads {@code model} off every iPhone it finds.
     *
     * <p>It is <em>not</em> the field that decides whether an iPhone transcodes. An earlier
     * note here claimed it was, on the strength of Apple's "HEVC for supported devices, H.264
     * for all other devices" — but publishing {@code model} changed nothing measurable: a
     * 93 MB clip still arrived as 26.5 MB. The branch Apple describes is taken on
     * {@code ReceiverMediaCapabilities} in the {@code /Discover} answer, not on this record,
     * which is why that blob is the thing worth being careful with (see
     * {@code opairdrop_airdrop::MEDIA_CAPABILITIES}).
     */
    private Map<String, String> txt() {
        Map<String, String> pairs = new LinkedHashMap<>();
        pairs.put("h", certHash);
        pairs.put("model", Listener.systemModel());
        pairs.put("fl", FLAGS);
        pairs.put("flags", FLAGS);
        return pairs;
    }

    /** {@code 0x33ff} in the decimal the field is read as; see {@link #txt()}. */
    private static final String FLAGS = "13311";

    private final Context context;
    private final String instance;
    private final String host;
    /** The certificate fingerprint published as {@code h}; see {@link #txt()}. */
    private final String certHash;
    private final int port;
    private final String interfaceName;

    /** Told when {@link #aside()} starts saying something; null when nobody is listening. */
    private final Runnable onChange;

    /** Guards the fields below, which the UI thread reads through {@link #running()} etc. */
    private final Object lock = new Object();
    /** 发送互斥：保证 stop() 发出 TTL=0 撤回包后，绝不会再有在途 announce() 晚到写回对端缓存。 */
    private final Object sendLock = new Object();

    /**
     * The one socket, once it is open.
     *
     * <p>Volatile because the receive loop, the schedule and the sender all read it without
     * taking {@link #lock} — the lock guards the transitions, not every use, and a stale read
     * here would mean a thread happily sending on a socket that {@link #stop()} already closed.
     */
    private volatile MulticastSocket socket;
    private Thread opener;
    private Thread receiveThread;
    private Thread tickThread;
    private Thread byeThread;
    private volatile MulticastSocket byeSocket;
    private WifiManager.MulticastLock multicastLock;
    private volatile boolean running;

    /**
     * Pacing of the bind retry, and the thread that runs it.
     *
     * <p>Two seconds, not a backoff. The failure this retries is "the tunnel does not exist
     * yet", and the tunnel appears on a scale of seconds; a backoff would spend a minute
     * away from a link that is already there, and every one of those seconds is a device
     * that answers on 8770 and announces nothing.
     */
    private static final long RETRY_MS = 2000L;
    private Thread retrier;

    /** The group address, scoped to the interface where the platform allows it. */
    private volatile InetAddress group;
    private volatile int armedIndex = -1;
    private volatile long armedCheckedAt;

    /** When the last announcement actually left, in wall-clock millis; {@code 0} forces one. */
    private volatile long announcedAt;
    private volatile long lastMulticastReplyAt;

    /** Why the announcer is not doing its job, worded for a person; empty when it is. */
    private volatile String trouble = "";

    /**
     * Names this device used to answer to, waiting for a socket to be withdrawn through.
     *
     * <p>Guarded by {@link #lock}; emptied the first time the socket opens, because after that
     * the withdrawal is a send and there is nothing left to remember.
     */
    private final List<String> ghosts = new ArrayList<>();

    /** 最近在 awdltun0 上交互过的对端裸 IPv6（不含 %scope），发送时按当前 awdltun0 重绑 scope_id，避免重建隧道后旧 ifindex 失效。 */
    private static final long PEER_TTL_MS = 300_000L;
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> RECENT_PEERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * @param instance the bare DNS-SD label, i.e. {@link ServiceId#current}; escaped on the wire
     *     by the library, so a name containing a dot stays one name
     * @param ghosts the names this device used to answer to, i.e. {@link ServiceId#stale}; they
     *     are withdrawn as soon as there is a socket to withdraw them through, which is the only
     *     way a phone that cached one of them stops offering a receiver that no longer exists
     * @param host the full {@code something.local} the SRV record targets
     * @param certHash the SHA-256 of the certificate this device will present, i.e.
     *     {@link Identity#certHash()}; must be the same identity the TLS socket is built from,
     *     because a sender pins what it read here before it trusts the handshake
     * @param port the port a sender should connect to, i.e. {@link Listener#PORT}
     * @param onChange told, on whichever thread noticed, that {@link #aside()} has something to
     *     say; may be null. Without it a start that failed would only be visible to a page that
     *     happened to redraw after the failure, and the failure this class exists to report —
     *     no AWDL link — takes longer to happen than the redraw a switch press triggers.
     */
    public Responder(Context context, String instance, List<String> ghosts, String host, String certHash,
            int port, String interfaceName, Runnable onChange) {
        this.context = context.getApplicationContext();
        this.instance = instance;
        this.host = host;
        this.certHash = certHash == null ? "" : certHash;
        this.port = port;
        this.interfaceName = interfaceName;
        this.onChange = onChange;
        if (ghosts != null) {
            for (String ghost : ghosts) {
                if (ghost != null && !ghost.isEmpty() && !ghost.equals(instance)) {
                    this.ghosts.add(ghost);
                }
            }
        }
    }

    /**
     * The mDNS host label for a device name.
     *
     * <p>Dots become hyphens because this label is concatenated with {@code .local} and a dot
     * would make it two labels; everything that would need escaping on the wire is dropped. The
     * name a person reads travels to the sender in the {@code /Discover} answer, not in this
     * label, so nothing is lost by being strict here.
     */
    public static String hostNameFor(String deviceName) {
        StringBuilder label = new StringBuilder();
        String trimmed = deviceName == null ? "" : deviceName.trim();
        for (int i = 0; i < trimmed.length(); ) {
            int codePoint = trimmed.codePointAt(i);
            i += Character.charCount(codePoint);
            boolean ascii = codePoint < 0x80;
            boolean allowed = ascii
                    ? (Character.isLetterOrDigit(codePoint) || codePoint == '-' || codePoint == '_')
                    : !Character.isWhitespace(codePoint) && !Character.isISOControl(codePoint);
            if (allowed) {
                label.appendCodePoint(codePoint);
            } else if (label.length() > 0 && label.charAt(label.length() - 1) != '-') {
                label.append('-');
            }
        }
        int start = 0;
        while (start < label.length() && label.charAt(start) == '-') {
            start++;
        }
        label.delete(0, start);
        while (label.length() > 0 && label.charAt(label.length() - 1) == '-') {
            label.setLength(label.length() - 1);
        }
        String host = label.length() == 0 ? "opairdrop" : label.toString();
        // A single DNS label tops out at 63 bytes; truncate on a code point boundary.
        while (host.getBytes(StandardCharsets.UTF_8).length > 63) {
            host = host.substring(0, host.offsetByCodePoints(host.length(), -1));
        }
        return host.toLowerCase(Locale.ROOT) + ".local";
    }

    /**
     * The IPv6 link-local addresses of {@code name}, without the scope suffix.
     *
     * <p>The AAAA record carries the bare address: the peer learns the scope from the interface
     * the packet arrived on, and {@code fe80::1%awdltun0} is not a legal AAAA rdata.
     */
    public static List<String> linkLocalAddresses(String interfaceName) {
        if (interfaceName == null) {
            return Collections.emptyList();
        }
        NetworkInterface network;
        try {
            network = NetworkInterface.getByName(interfaceName);
        } catch (SocketException unavailable) {
            return Collections.emptyList();
        }
        if (network == null) {
            return Collections.emptyList();
        }
        List<String> addresses = new ArrayList<>();
        for (InterfaceAddress entry : network.getInterfaceAddresses()) {
            InetAddress address = entry.getAddress();
            if (!(address instanceof Inet6Address) || !address.isLinkLocalAddress()) {
                continue;
            }
            String text = address.getHostAddress();
            int scope = text.indexOf('%');
            if (scope >= 0) {
                text = text.substring(0, scope);
            }
            if (!addresses.contains(text)) {
                addresses.add(text);
            }
        }
        return addresses;
    }

    /** Whether the socket is open and the schedule is running. */
    public boolean running() {
        synchronized (lock) {
            return socket != null;
        }
    }

    /**
     * 当前 socket 是否已经绑定在目标网卡最新 {@code ifindex} 上。
     *
     * <p>{@code AwdlPower.doWake()} 收尾时会调 {@code rebindAnnouncing()}；若唤醒期间
     * {@code Responder} 自己的重试线程已经抢先绑上了新的 {@code awdltun0}，无需再拆掉重绑
     * （否则会在对端刚连上 `/Discover` 时白发一轮 {@code TTL=0} 撤回包并打断 BLE）。
     */
    public boolean boundToCurrentInterface() {
        MulticastSocket held;
        synchronized (lock) {
            held = socket;
        }
        if (held == null || interfaceName == null || armedIndex < 0) {
            return false;
        }
        try {
            NetworkInterface network = NetworkInterface.getByName(interfaceName);
            return network != null && network.getIndex() == armedIndex;
        } catch (SocketException unavailable) {
            return false;
        }
    }

    /**
     * One clause for the page, saying what the announcer is doing when it is not doing it.
     *
     * <p>Empty while all is well, because the receiving line is already busy saying something
     * true and a second "everything is fine" only takes space. Non-empty after a start that never
     * got a socket — which on this device usually means the AWDL link is not up, and that is
     * exactly the thing a person looking at an empty share sheet needs to know.
     */
    public String aside() {
        String problem = trouble;
        return problem.isEmpty() ? "" : L10n.fmt("广播未起：%s", "廣播未啟動：%s", "Broadcast failed: %s", "ブロードキャスト未開始：%s", "브로드캐스트 시작 안 됨: %s", problem);
    }

    /**
     * Opens the socket and starts answering, or records why it could not.
     *
     * <p>Returns immediately and reports failure through {@link #aside()}: the caller is the UI
     * thread, and binding a socket — plus resolving an interface that may be mid-rebuild — is I/O
     * that has no business there.
     */
    public void start() {
        Thread oldBye;
        MulticastSocket oldByeSocket;
        synchronized (lock) {
            if (opener != null || socket != null) {
                return;
            }
            oldBye = byeThread;
            byeThread = null;
            oldByeSocket = byeSocket;
            byeSocket = null;
            running = true;
            announcedAt = 0L;
            trouble = "";
            opener = daemon(this::open, "opairdrop-mdns-open");
        }
        // 快速「关→开」时立刻中止上一轮异步 TTL=0 撤回，防止旧撤回包把刚重新开启的实例打掉。
        interrupt(oldBye);
        closeQuietly(oldByeSocket);
    }

    /**
     * Takes the instance back and closes the socket.
     *
     * <p>The withdrawal is the whole reason this is not just a {@code close()}. A responder that
     * stops announcing is not a responder that has withdrawn anything: every record it ever sent
     * stays valid for the lifetime it carried, and the PTR here lives seventy-five minutes — an
     * hour and a quarter of a share sheet offering a device that stopped receiving. Records are
     * sent again with a zero lifetime, which is what a cache matches on: same name, same type,
     * zero, delete.
     *
     * <p>Sent from the caller's thread, and that is affordable: three datagrams are three
     * {@code sendto} calls, not three seconds. The legacy stack's {@code close()} intended the
     * same thing and never sent anything — its {@code withdraw} refused the instance it was
     * currently publishing, which on the way out is always the one that matters. The guard is
     * right at startup (withdrawing the name you are about to keep would delete yourself) and
     * wrong at shutdown, so the two are kept apart here: this method does not go through the
     * "is it still ours" check.
     */
    public void stop() {
        MulticastSocket held;
        Thread opening;
        Thread receiving;
        Thread ticking;
        Thread retrying;
        synchronized (lock) {
            running = false;
            held = socket;
            socket = null;
            // The opener is a real thread name here, not the receive loop: after a start whose
            // bind is still in flight, the thing that has to be told to give up is the thread
            // doing the binding. Leaving it unnamed would leak a binder that opens a socket
            // nobody is holding ten seconds after the switch went off.
            opening = opener;
            opener = null;
            receiving = receiveThread;
            receiveThread = null;
            ticking = tickThread;
            tickThread = null;
            retrying = retrier;
            retrier = null;
        }
        interrupt(opening);
        interrupt(receiving);
        interrupt(ticking);
        interrupt(retrying);
        if (held != null) {
            byte[] byePacket = buildWithdrawPacket(instance);
            InetAddress multicast = group;
            Log.i(TAG, "withdrawing " + instance + " (RFC 6762 multicast TTL=0)");
            // RFC 6762 §10.1 要求 goodbye 报文的三层目标必须是 ff02::fb（三层单播 TTL=0 会被
            // iOS mDNSResponder 防欺骗规则直接丢弃）；底层 awdld DMS 会自动把 ff02::fb 封装进
            // 面向已知 AWDL 对端 MAC 的 802.11 二层单播帧走 dp_tx 硬件 ACK 可靠送达。
            boolean sentFirst = false;
            synchronized (sendLock) {
                if (byePacket != null && multicast != null) {
                    try {
                        held.send(new DatagramPacket(byePacket, byePacket.length, multicast, PORT));
                        sentFirst = true;
                    } catch (IOException failed) {
                        Log.w(TAG, "mDNS withdrawal failed", failed);
                    }
                }
            }
            if (sentFirst && WITHDRAW_COPIES > 1) {
                final MulticastSocket closing = held;
                final byte[] packet = byePacket;
                final InetAddress dst = multicast;
                Thread bye = new Thread(() -> {
                    try {
                        for (int copy = 1; copy < WITHDRAW_COPIES; copy++) {
                            Thread.sleep(WITHDRAW_GAP_MS);
                            if (running || Thread.currentThread().isInterrupted()) {
                                return;
                            }
                            closing.send(new DatagramPacket(packet, packet.length, dst, PORT));
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } catch (IOException ignored) {
                        // 快速重开时 start() 主动关闭旧 socket 会触发此处，属正常取消。
                    } finally {
                        closeQuietly(closing);
                        synchronized (lock) {
                            if (byeSocket == closing) {
                                byeSocket = null;
                                byeThread = null;
                            }
                        }
                        if (!running) {
                            releaseLock();
                        }
                    }
                }, "opairdrop-mdns-bye");
                bye.setDaemon(true);
                synchronized (lock) {
                    if (!running) {
                        byeSocket = closing;
                        byeThread = bye;
                        bye.start();
                        return;
                    }
                }
                closeQuietly(closing);
            } else {
                closeQuietly(held);
            }
        }
        releaseLock();
    }

    /** Opens the socket and hands it to the two loops; the body of the opener thread. */
    private void open() {
        MulticastSocket opened;
        try {
            opened = bind();
        } catch (IOException | RuntimeException refused) {
            Log.w(TAG, "announcer could not start on " + interfaceName, refused);
            fail(refused);
            // Clearing the opener is what makes a second flip of the switch mean something. On
            // this device the usual failure is that the AWDL link is not up yet, i.e. exactly
            // the case where the person will fix it and try again -- and a guard that still
            // sees a finished opener would answer that second attempt with silence, which is
            // indistinguishable from the switch being broken.
            synchronized (lock) {
                opener = null;
            }
            // 失败之后自己接着试，而不是等人再拨一次开关。
            //
            // 这台机器上最常见的失败就是 `bind()` 抛「没有网卡 awdltun0」——接收端比 AWDL
            // 隧道早。原来只有两处会重试：`StackKeeper` 的 tick，和人来关再开一次。前者属于
            // 某个界面，App 重启而开关还开着的时候根本没人叫它；后者要人自己发现「面板里没有
            // 这台设备」。2026-11-21 凌晨连着两次都是这个形态：链路在、8770 在听、什么都不广播，
            // 于是谁都看不见。
            scheduleRetry();
            return;
        }

        boolean keep;
        boolean recovered = false;
        synchronized (lock) {
            // Hand over from "someone is opening" to "a socket exists" inside one hold of the
            // lock: two separate writes would leave a moment where both are null, and a start()
            // landing in that moment opens a second socket on a port that is already bound.
            opener = null;
            keep = running;
            if (keep) {
                socket = opened;
                if (!trouble.isEmpty()) {
                    trouble = "";
                    recovered = true;
                }
            }
        }
        if (!keep) {
            // A stop() arrived while we were binding. Nothing is published yet, so there is
            // nothing to withdraw; the multicast lock does have to go back, because stop() ran
            // before bind() got as far as acquiring it.
            closeQuietly(opened);
            releaseLock();
            return;
        }
        if (recovered) {
            notifyChange();
        }

        Thread recv = daemon(this::receiveLoop, "opairdrop-mdns-recv");
        Thread tick = daemon(this::tickLoop, "opairdrop-mdns-tick");
        synchronized (lock) {
            receiveThread = recv;
            tickThread = tick;
        }
        // Before the first announcement, so a peer that cached an older name of this device
        // stops offering it at the same moment it starts offering the current one.
        clearGhosts(opened);
        Log.i(TAG, "announcing " + instance + " at " + host + ":" + port + " on " + interfaceName);
    }

    /**
     * Withdraws every name this device used to answer to.
     *
     * <p>{@link ServiceId} remembers up to eight of them precisely so this moment can happen. A
     * crash in the middle of writing the file leaves it unparseable, the next start invents a new
     * name — which is right, a half-written one must not be reused — and the old name goes on
     * being offered by every phone that already cached it, for the seventy-five minutes the PTR
     * lives. A zero-lifetime announcement under the old name is the only way to take that back,
     * and it cannot be sent before a socket exists.
     */
    private void clearGhosts(MulticastSocket held) {
        List<String> old;
        synchronized (lock) {
            if (ghosts.isEmpty()) {
                return;
            }
            old = new ArrayList<>(ghosts);
            ghosts.clear();
        }
        for (String name : old) {
            withdraw(held, name, false);
        }
    }

    /**
     * Binds {@code [::]:5353} and joins the group on one interface.
     *
     * <p>One socket owns the port: it receives the queries it must answer and sends both the
     * announcements and the withdrawals, so there is no second socket to disagree with it about
     * what this device publishes.
     */
    private MulticastSocket bind() throws IOException {
        NetworkInterface network = NetworkInterface.getByName(interfaceName);
        if (network == null) {
            throw new IOException(L10n.fmt("没有网卡 %s（AWDL 链路没建）", "找不到網路介面 %s（AWDL 鏈路未建立）", "Interface %s not found (AWDL link is down)", "インターフェース %s がありません（AWDL リンク未構築）", "인터페이스 %s 없음(AWDL 링크 미연결)", interfaceName));
        }

        MulticastSocket opened = new MulticastSocket(null);
        try {
            // Before bind, and not after: the resolver on this platform also holds 5353 while a
            // link is shared, and without reuse the bind fails instead of sharing.
            opened.setReuseAddress(true);
            // The IPv6 wildcard explicitly. The group is a v6 address, and a socket bound to the
            // v4 wildcard on a dual-stack platform is a question about which family actually got
            // bound -- one that is answered differently by different runtimes.
            opened.bind(new InetSocketAddress(InetAddress.getByName("::"), PORT));
            opened.setNetworkInterface(network);
            InetAddress multicast = groupFor(interfaceName);
            opened.joinGroup(new InetSocketAddress(multicast, PORT), network);
            this.group = multicast;
            this.armedIndex = network.getIndex();
            this.armedCheckedAt = System.currentTimeMillis();
            // Every packet carries its hop limit, and the kernel's default for IPv6 multicast is
            // 1. A peer that enforces the mDNS rule on that field drops the packet before it looks
            // at the address, so without this the link is silent in a way that looks like a peer
            // that does not speak mDNS.
            if (!MulticastHop.raise(opened, MulticastHop.MDNS)) {
                Log.w(TAG, "hop limit left at the kernel default; a checking peer may drop us");
            }
        } catch (IOException failed) {
            closeQuietly(opened);
            throw failed;
        }

        // Without this lock the kernel drops multicast packets as soon as the screen goes off:
        // the power policy concludes nobody is listening.
        WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
        if (wifi != null) {
            WifiManager.MulticastLock lock = wifi.createMulticastLock("opairdrop-respond");
            lock.setReferenceCounted(false);
            lock.acquire();
            this.multicastLock = lock;
        }
        return opened;
    }

    /**
     * The group address, scoped when the platform lets us.
     *
     * <p>A scoped address pins the send to that interface even when the routing table has no
     * opinion about {@code ff02::fb} — and for a tun whose route lives in a policy table, that is
     * every time.
     */
    private static InetAddress groupFor(String interfaceName) throws IOException {
        try {
            return InetAddress.getByName(GROUP + "%" + interfaceName);
        } catch (IOException unscoped) {
            return InetAddress.getByName(GROUP);
        }
    }

    /** Receives one datagram at a time and answers the ones that ask about us. */
    private void receiveLoop() {
        byte[] buffer = new byte[MAX_PACKET];
        try {
            while (running) {
                MulticastSocket held = socket;
                if (held == null) {
                    break;
                }
                DatagramPacket incoming = new DatagramPacket(buffer, buffer.length);
                try {
                    held.receive(incoming);
                } catch (IOException stopped) {
                    if (running) {
                        Log.w(TAG, "mDNS receive failed", stopped);
                        fail(stopped);
                    }
                    break;
                }
                byte[] packet = new byte[incoming.getLength()];
                System.arraycopy(incoming.getData(), incoming.getOffset(), packet, 0, packet.length);
                InetAddress src = incoming.getAddress();
                if (!isOwnAddress(src)) {
                    rememberPeer(src);
                    // 双向协作：当接收端后 bind 5353 抢走单播时，把远端 mDNS 报文转发给发送面板
                    // Peers，避免 Peers 因收不到单播应答而触发 deaf 重开 socket 反抢 5353。
                    Peers.deliverExternalPacket(packet, src);
                    handleIncoming(packet, src, incoming.getSocketAddress());
                }
            }
        } finally {
            // Reaching here means the socket is gone or unusable; the page should say so rather
            // than keep claiming the device is visible.
            if (running) {
                fail(new IOException(L10n.tr("广播循环已结束", "廣播迴圈已結束", "Broadcast loop ended", "ブロードキャストループが終了しました", "브로드캐스트 루프가 종료됨")));
            }
        }
    }

    /**
     * 处理由外部（例如 {@link Peers} 发送面板的 5353 socket）截获并转发过来的 mDNS 查询包。
     *
     * <p>Linux/Android 上两个 SO_REUSEADDR 的 5353 socket 都能收到组播，但**单播**包只会交给
     * 最后 bind 的那个 socket。打开发送面板后 {@code Peers} 会重开 5353 抢走单播，导致 iPhone
     * 发来的单播 mDNS 查询被 {@code Peers} 丢弃、接收端收不到查询；通过这里转发即可无缝应答。
     */
    public void handleExternalQuery(byte[] packet, InetAddress address, SocketAddress from) {
        if (!running || packet == null || packet.length == 0 || socket == null) {
            return;
        }
        handleIncoming(packet, address, from);
    }

    private void handleIncoming(byte[] packet, InetAddress address, SocketAddress from) {
        // 严禁应答本机回环（如发送面板 Peers 每 300–500ms 发的 PTR QU 查询）：
        // 此前未在入口过滤 isOwnAddress，导致 Responder 向本机 lo 狂回 200+ 单播应答并不断重置
        // announcedAt，把 awdltun0 正常周期公告饿死长达 28 秒（打开发送面板时开接收迟迟不显示）。
        if (isOwnAddress(address)) {
            return;
        }
        rememberPeer(address);
        byte[] answer;
        try {
            answer = Native.mdnsReply(packet, instance, host, port, txtPairs(), addresses());
        } catch (IOException | RuntimeException notForUs) {
            // 5353 also carries printers, projectors and other people's AirPlay. A packet
            // that is not DNS, or one we have no business answering, is not a failure —
            // turning it into one would put an error line on the page every few seconds
            // in a flat full of devices.
            return;
        }
        if (answer.length == 0) {
            // 收到非本机的 mDNS 报文说明对端此刻正好醒在 ch149 时隙上：顺势补发一包
            // announce（带冷却防风暴），比盲等下一个周期更容易直接命中对端接收窗口。
            long now = System.currentTimeMillis();
            if (!isOwnAddress(address)
                    && now - announcedAt >= PEER_AWAKE_COOLDOWN_MS) {
                announcedAt = now;
                announce();
            }
            return;
        }
        // The first byte is the send mode: see Native#mdnsReply.
        // 真实对端发来 _airdrop._tcp 或本机名查询：刷新两阶段活性租约，防止长选图时误休眠。
        AwdlPower.onPeerActivity(context, "mdns");
        boolean unicast = answer[0] == 1;
        long now = System.currentTimeMillis();
        if (!unicast && now - lastMulticastReplyAt < 80L) {
            return;
        }
        byte[] body = Arrays.copyOfRange(answer, 1, answer.length);
        try {
            transmit(body, unicast ? from : null);
            if (!unicast) {
                lastMulticastReplyAt = now;
            }
            announcedAt = now;
        } catch (IOException failed) {
            Log.w(TAG, "mDNS answer failed", failed);
        }
    }

    /** 在已有 socket 上立刻补发一包公告（热恢复保活 awdltun0 时免重建直发）。 */
    public void announceNow() {
        if (!running || socket == null) {
            return;
        }
        com.oshare.airdrop.AppExecutors.net().execute(() -> {
            if (!running || socket == null) {
                return;
            }
            announcedAt = System.currentTimeMillis();
            announce();
        });
    }

    /** Announces on a schedule, and re-pins the socket when the link was rebuilt under it. */
    private void tickLoop() {
        // 刚开启接收时连发 3 包（间隔 150ms），避免单包撞上对端稀疏时隙而空等。
        for (int burst = 0; burst < STARTUP_BURST && running; burst++) {
            announcedAt = System.currentTimeMillis();
            announce();
            if (burst + 1 < STARTUP_BURST) {
                try {
                    Thread.sleep(BURST_GAP_MS);
                } catch (InterruptedException stop) {
                    return;
                }
            }
        }
        while (running) {
            long now = System.currentTimeMillis();
            if (now - armedCheckedAt >= ARM_CHECK_MS) {
                armedCheckedAt = now;
                rearm();
            }
            if (now - announcedAt >= ANNOUNCE_MS) {
                announcedAt = now;
                announce();
            }
            try {
                Thread.sleep(TICK_MS);
            } catch (InterruptedException stop) {
                break;
            }
        }
    }

    /** 判断入方向组播包是否来自本机自身地址，避免回环触发二次广播。 */
    private boolean isOwnAddress(InetAddress source) {
        if (source == null) {
            return false;
        }
        String bare = source.getHostAddress();
        if (bare == null) {
            return false;
        }
        int scope = bare.indexOf('%');
        if (scope >= 0) {
            bare = bare.substring(0, scope);
        }
        for (String own : addresses()) {
            if (bare.equalsIgnoreCase(own)) {
                return true;
            }
        }
        return false;
    }

    /** Publishes our four records once, as a response with id 0 and each record's own TTL. */
    private void announce() {
        MulticastSocket held = socket;
        if (held == null) {
            return;
        }
        byte[] packet;
        try {
            packet = Native.mdnsAnnounce(
                    instance, host, port, txtPairs(), addresses(), 0, RECORD_ALL, TTL_AS_PUBLISHED);
        } catch (RuntimeException refused) {
            // Only unchecked, because mdnsAnnounce does not declare IOException: a malformed
            // address is a bug on our side, not a condition to wait out.
            Log.w(TAG, "mDNS announcement could not be built", refused);
            fail(refused);
            return;
        }
        try {
            transmit(packet, null);
        } catch (IOException failed) {
            // Reported, not fatal: the next tick is a second away, and a single lost
            // announcement is what the cadence exists to absorb.
            Log.w(TAG, "mDNS announcement failed", failed);
        }
    }

    /** Sends our records again with a zero lifetime, so peers delete the instance. */
    private void withdraw(MulticastSocket held) {
        withdraw(held, instance, false);
    }

    /**
     * The same thing for an arbitrary name.
     *
     * <p>Separate from the announcement path on purpose: an announcement publishes what we are,
     * a withdrawal publishes that a name is over. The two differ only in the name and in the
     * zero, and keeping them apart is what lets one be sent on a schedule and the other only
     * when something ends.
     */
    private static String bareIpv6(InetAddress peer) {
        if (!(peer instanceof Inet6Address) || peer.isMulticastAddress() || peer.isLoopbackAddress()) {
            return null;
        }
        String hostAddr = peer.getHostAddress();
        if (hostAddr == null) {
            return null;
        }
        int scope = hostAddr.indexOf('%');
        return scope >= 0 ? hostAddr.substring(0, scope) : hostAddr;
    }

    /** 静态入口：即便接收端尚未启动，发送面板发现的对端 IPv6 也能先记下来供后续单播公告/撤回使用。 */
    public static void rememberPeerStatic(InetAddress peer) {
        String bare = bareIpv6(peer);
        if (bare != null) {
            RECENT_PEERS.put(bare, System.currentTimeMillis());
        }
    }

    /** 记录在 awdltun0 上出现过的对端 IPv6（mDNS 查询或 8770 /Discover 建连），关闭接收时直接单播撤回。 */
    public void rememberPeer(InetAddress peer) {
        String bare = bareIpv6(peer);
        if (bare == null || isOwnAddress(peer)) {
            return;
        }
        RECENT_PEERS.put(bare, System.currentTimeMillis());
    }

    private List<InetAddress> snapshotRecentPeers() {
        long cutoff = System.currentTimeMillis() - PEER_TTL_MS;
        List<InetAddress> out = new ArrayList<>();
        String[] own = addresses();
        for (Map.Entry<String, Long> entry : RECENT_PEERS.entrySet()) {
            String bare = entry.getKey();
            if (entry.getValue() < cutoff) {
                RECENT_PEERS.remove(bare, entry.getValue());
                continue;
            }
            boolean self = false;
            for (String mine : own) {
                if (bare.equalsIgnoreCase(mine)) {
                    self = true;
                    break;
                }
            }
            if (self) {
                continue;
            }
            try {
                out.add(InetAddress.getByName(
                        interfaceName != null ? bare + "%" + interfaceName : bare));
            } catch (IOException ignored) {
                // 网卡重建瞬间可能尚未就绪，跳过本次单播。
            }
        }
        return out;
    }

    private static void sendWithdrawRound(MulticastSocket sock, byte[] packet,
            List<InetAddress> unicastPeers, InetAddress multicast) throws IOException {
        for (InetAddress peer : unicastPeers) {
            try {
                sock.send(new DatagramPacket(packet, packet.length, peer, PORT));
            } catch (IOException ignored) {
                // 单播目标可能已切接口或离线，继续发给其余对端与组播。
            }
        }
        if (multicast != null) {
            sock.send(new DatagramPacket(packet, packet.length, multicast, PORT));
        }
    }

    private byte[] buildWithdrawPacket(String name) {
        try {
            // 撤回全部已发布服务记录（PTR + SRV + TXT + AAAA，TTL=0，不含 NSEC），
            // 确保 iOS mDNSResponder 与 sharingd 同步清理浏览条目与已解析服务缓存。
            return Native.mdnsAnnounce(name, host, port, txtPairs(), addresses(),
                    0, RECORD_PTR | RECORD_SRV | RECORD_TXT | RECORD_ADDRESS, 0);
        } catch (RuntimeException refused) {
            // Same reason as in announce(): mdnsAnnounce declares no checked exception, and a
            // withdrawal we cannot build is worth a line in the log, not a crash on the way out.
            Log.w(TAG, "mDNS withdrawal could not be built", refused);
            return null;
        }
    }

    private void withdraw(MulticastSocket held, String name, boolean spaced) {
        byte[] packet = buildWithdrawPacket(name);
        if (packet == null) {
            return;
        }
        InetAddress multicast = group;
        if (multicast == null) {
            return;
        }
        for (int copy = 0; copy < WITHDRAW_COPIES; copy++) {
            try {
                held.send(new DatagramPacket(packet, packet.length, multicast, PORT));
            } catch (IOException failed) {
                Log.w(TAG, "mDNS withdrawal failed", failed);
                return;
            }
            if (spaced && copy + 1 < WITHDRAW_COPIES) {
                try {
                    Thread.sleep(WITHDRAW_GAP_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Re-pins the socket when the interface it was bound to has been rebuilt.
     *
     * <p>Re-pinning on the same socket, rather than replacing it, keeps the bound port and the
     * receive loop untouched: no packet is dropped between two sockets, and no thread has to be
     * restarted.
     *
     * @return true when the pin moved, i.e. a failed send is worth retrying
     */
    private boolean rearm() {
        MulticastSocket held = socket;
        if (held == null || interfaceName == null) {
            return false;
        }
        try {
            NetworkInterface network = NetworkInterface.getByName(interfaceName);
            if (network == null) {
                // Mid-rebuild: forget the index so the next check re-pins unconditionally.
                armedIndex = -1;
                return false;
            }
            int index = network.getIndex();
            if (index == armedIndex) {
                return false;
            }
            held.setNetworkInterface(network);
            InetAddress multicast = groupFor(interfaceName);
            held.joinGroup(new InetSocketAddress(multicast, PORT), network);
            group = multicast;
            armedIndex = index;
            Log.i(TAG, "re-pinned the announcer to " + interfaceName + " (index " + index + ")");
            return true;
        } catch (IOException failed) {
            Log.w(TAG, "re-pin to " + interfaceName + " failed", failed);
            return false;
        }
    }

    /**
     * Sends to the group, or back to {@code unicastTo} when the querier asked for a direct
     * answer.
     *
     * <p>{@code ENETUNREACH} is retried once: on this device it almost always means the interface
     * behind the pin was rebuilt, which {@link #rearm()} repairs in place. A single retry is
     * enough — if the second attempt fails too, the link is genuinely down and the schedule will
     * come back to it.
     */
    private void transmit(byte[] packet, SocketAddress unicastTo) throws IOException {
        MulticastSocket held = socket;
        if (held == null) {
            throw new IOException(L10n.tr("广播未启动", "廣播未啟動", "Broadcast not started", "ブロードキャスト未開始", "브로드캐스트가 시작되지 않음"));
        }
        try {
            sendOnce(held, packet, unicastTo);
        } catch (IOException failed) {
            if (!unreachable(failed) || !rearm()) {
                throw failed;
            }
            sendOnce(held, packet, unicastTo);
        }
    }

    private void sendOnce(MulticastSocket held, byte[] packet, SocketAddress unicastTo)
            throws IOException {
        DatagramPacket datagram;
        if (unicastTo instanceof InetSocketAddress) {
            datagram = new DatagramPacket(packet, packet.length, unicastTo);
        } else {
            InetAddress multicast = group;
            if (multicast == null) {
                throw new IOException(L10n.tr("这个网卡上没有组播组", "此網路介面無多播群組", "No multicast group on this interface", "このインターフェースにマルチキャストグループがありません", "이 인터페이스에 멀티캐스트 그룹이 없습니다"));
            }
            datagram = new DatagramPacket(packet, packet.length, multicast, PORT);
        }
        synchronized (sendLock) {
            if (!running || held != socket) {
                return;
            }
            held.send(datagram);
        }
    }

    /** True when {@code error} is the kernel saying it has no route, not a real failure. */
    private static boolean unreachable(IOException error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && message.contains("ENETUNREACH")) {
                return true;
            }
        }
        return false;
    }

    /** The TXT pairs as the bridge takes them: {@code key=value}, in the order we publish. */
    private String[] txtPairs() {
        Map<String, String> pairs = txt();
        String[] lines = new String[pairs.size()];
        int at = 0;
        for (Map.Entry<String, String> pair : pairs.entrySet()) {
            lines[at++] = pair.getKey() + "=" + pair.getValue();
        }
        return lines;
    }

    /** This interface's link-local addresses, rebuilt on every send so a change shows up. */
    private String[] addresses() {
        List<String> found = linkLocalAddresses(interfaceName);
        return found.toArray(new String[0]);
    }

    private void fail(Throwable why) {
        String next = why.getMessage() == null || why.getMessage().isEmpty()
                ? why.toString()
                : why.getMessage();
        if (next.equals(trouble)) {
            return;
        }
        trouble = next;
        notifyChange();
    }

    private void notifyChange() {
        if (onChange != null) {
            try {
                onChange.run();
            } catch (RuntimeException ignored) {
                // A page that cannot be told is not a reason to lose the reason it wanted.
            }
        }
    }

    /**
     * Retries the bind every {@link #RETRY_MS} until there is a socket or the switch goes off.
     *
     * <p>One retrier at a time; it dies with the switch. {@link #start()} is what it calls, and
     * that method is already safe to call from anywhere -- it returns while an opener is in
     * flight and does the whole thing again once one is not.
     */
    private void scheduleRetry() {
        synchronized (lock) {
            if (!running || retrier != null) {
                return;
            }
            retrier = daemon(() -> {
                while (true) {
                    try {
                        Thread.sleep(RETRY_MS);
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    synchronized (lock) {
                        if (!running || socket != null) {
                            retrier = null;
                            return;
                        }
                        if (opener != null) {
                            continue;
                        }
                        // Launch opener directly under lock so a concurrent stop() cannot be
                        // undone by start() setting running = true outside the lock.
                        // Keep previous `trouble` until bind() actually succeeds so repeated
                        // 2s retries with the same error do not trigger redundant UI rebuilds.
                        announcedAt = 0L;
                        opener = daemon(this::open, "opairdrop-mdns-open");
                    }
                }
                synchronized (lock) {
                    retrier = null;
                }
            }, "opairdrop-mdns-retry");
        }
    }

    private void releaseLock() {
        WifiManager.MulticastLock held;
        synchronized (lock) {
            held = multicastLock;
            multicastLock = null;
        }
        if (held != null) {
            try {
                held.release();
            } catch (RuntimeException ignored) {
                // 没拿到或者已经放了。
            }
        }
    }

    private static Thread daemon(Runnable body, String name) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Asks a loop to finish early.
     *
     * <p>Interrupting is not how any of these threads is expected to stop — they all check
     * {@link #running} — but the schedule sleeps for up to {@link #TICK_MS} and the opener may be
     * waiting on an interface that is mid-rebuild. The interrupt only spares the caller from
     * sitting through that wait while a closed socket is still in scope.
     */
    private static void interrupt(Thread thread) {
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
    }

    private static void closeQuietly(MulticastSocket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (RuntimeException ignored) {
            // 已经关了。
        }
    }
}
