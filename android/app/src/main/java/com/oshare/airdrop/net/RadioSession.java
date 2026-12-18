package com.oshare.airdrop.net;

import com.oshare.airdrop.RadioShare;

import com.oshare.airdrop.BleRadio;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.ReceiveService;
import com.oshare.airdrop.SendActivity;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「STA 共存」的会话控制器：什么时候该对 AP 连接做什么。
 *
 * <p># 会话是什么
 *
 * <p>会话 = 发送页开着 <b>或</b> 接收监听开着。会话中按开关控制 AP：
 *
 * <ul>
 *   <li>开关开（{@link RadioShare.Want#SHARE}）：请求共享，回执确认后看 STA 落点——
 *       AP 恰好在 149（5745 MHz）就是同信道共存，一个字节都不动；AP 不在 149 就断开
 *       热点（Wi-Fi 保持开启），跨信道的 45% 损耗不值得付。</li>
 *   <li>开关关（{@link RadioShare.Want#EXCLUSIVE}）：请求独占并断开热点，Wi-Fi 一样
 *       保持开启（守护与脚本在 2026-11-25 会话制改造后都不再关 Wi-Fi）。</li>
 * </ul>
 *
 * <p># 会话外的规则（用户的规则表，2026-11-25 定稿）
 *
 * <p>开关开：恢复 AP 关联。开关关：什么都不做——断开的状态保持下去，既不恢复也
 * 不再断开；用户手动连上的就让它连着。会话外两种状态都永不主动断开。
 *
 * <p># 热点怎么断、怎么恢复
 *
 * <p>用 root 的链路层原语 {@code ip link set wlan0 down/up}（2026-11-26 实测定稿）：
 * down 后 supplicant 立刻 DISCONNECTED（热点断了，Wi-Fi 总开关仍是开启状态），
 * up 后 autojoin 自动把关联接回 COMPLETED——恢复动作连 netId 都不需要。wonder0
 * 在同一芯片的另一个接口上，down 不影响 AWDL 链路。
 *
 * <p>为什么不用 WifiManager.disableNetwork：Android 12 起对非系统应用收口——
 * {@code getConnectionInfo} 的 networkId 恒为 -1（「cleared for non-owner」，
 * 2026-11-26 实测轮询 20 次全是 -1），{@code disableNetwork} 对用户的网络被
 * 系统静默忽略。这两条 API 在这台机器上都是摆设。
 *
 * <p># 三条线程纪律（2026-11-27 定，见 Plan.md §6.10-4 / §6.10-7）
 *
 * <ol>
 *   <li><b>本类所有 {@code su} 只跑在 {@code opairdrop-radio} 这一条线程上。</b>每条 su 都要
 *       {@code waitFor(3000)}，以前整条链跑在主线程上：最长 3 秒阻塞所有 {@code main.post}，
 *       期间界面刷新、对端快照、射频副标题一起卡住。</li>
 *   <li><b>裁决带代次。</b>以前 {@code reapply} 用 {@code removeCallbacksAndMessages(null)}
 *       清空主线程队列，顺带把已经排着的跨信道轮询和看门狗一起取消——「看门狗时灵时不灵」
 *       就是这么来的。现在只比代次：旧代次的轮询链自己退出，新代次重新开始。</li>
 *   <li><b>说的话要么是量到的，要么带时刻。</b>「热点已断开」这句以前在 {@code su} 返回之后
 *       就写，不管 wlan0 到底是什么状态；现在下发之后回读 {@code /sys/class/net/wlan0/flags}，
 *       写的是读回来的结论，失败时如实写「未生效」。这句话还有有效期（{@link #ACTION_HOLD_MS}），过期后
 *       副标题自动回落到磁盘回执 {@code radio-state}，不再停在最后一次动作上。</li>
 * </ol>
 */
public final class RadioSession {

    /** 会话的两个因子。任一为真即会话中。 */
    private static volatile boolean sendActive;
    private static volatile boolean listening;

    /** 看门狗开关与排程标志（exclusive 会话中周期性确保 down）。 */
    private static volatile boolean watchdogOn;
    private static volatile boolean watchdogScheduled;
    /** 大文件传输期冲突巡检（覆盖连续传输未连上、或传输中途自动连上/漫游到冲突 5G 的窗口）。 */
    private static volatile boolean conflictMonitorOn;
    private static volatile boolean conflictMonitorScheduled;
    private static volatile boolean lastObservedOperUp;
    private static volatile long lastStaProbeAt;
    private static volatile int lastLoggedStaMhz = -1;
    private static volatile int lastLoggedStaWidth = -1;
    /** 传输结束后延迟恢复 Wi-Fi 的代次，连续传输到来时取消恢复避免 wlan0 刚 UP 立刻撞进 MCC。 */
    private static final AtomicInteger TRANSFER_EPOCH = new AtomicInteger();
    private static volatile boolean restoreScheduled;
    private static volatile boolean exclusiveTransferActive;

    /**
     * 最近一次射频动作的人话，以及写下它的时刻。
     *
     * <p>回执（`radio-state`）只说守护的事，断开/恢复热点是应用自己干的，那句话只有这里有。
     * 但它是一个**动作**，不是**状态**：会话里做过一次动作之后状态可能又变了（系统把 wlan0
     * 拉回来、用户手动连上），所以它带有效期，过期就闭嘴，让磁盘回执说话。
     */
    private static volatile String lastAction;
    private static volatile long lastActionAt;

    /** 动作那句话的有效期：4 秒足够人看见一次反馈，又短到不会盖住随后变化的真实状态。 */
    private static final long ACTION_HOLD_MS = 4_000;

    /** 最近一次射频动作的人话；还没有动作、或动作已经过期时返回空串。 */
    public static String lastAction() {
        String line = lastAction;
        if (line == null || System.currentTimeMillis() - lastActionAt > ACTION_HOLD_MS) {
            return "";
        }
        return line;
    }

    private static void action(String line) {
        lastAction = line;
        lastActionAt = System.currentTimeMillis();
        Log.i("OPAirDrop", "STA 共存：" + line);
    }

    private static volatile Handler handler;

    private static Handler handler() {
        Handler h = handler;
        if (h == null) {
            synchronized (RadioSession.class) {
                h = handler;
                if (h == null) {
                    h = new Handler(Looper.getMainLooper());
                    handler = h;
                }
            }
        }
        return h;
    }

    /** 所有 su / ip link 只在这条线程上跑（纪律 1）。 */
    private static final ExecutorService RADIO = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "opairdrop-radio");
        thread.setDaemon(true);
        return thread;
    });

    /** 裁决代次：每来一次 {@link #reapply} 加一，旧代次的轮询与旧排队的 apply 自己退出（纪律 2）。 */
    private static final AtomicInteger GENERATION = new AtomicInteger();

    /** 最近一次进入本类的 Context，供后台线程与看门狗使用。 */
    private static volatile Context appContext;

    /** 独占看门狗的节拍（直读 /sys flags 零 su 开销）。 */
    private static final long WATCHDOG_TICK = 3_000;
    /** 传输中未断开态的冲突 5G 巡检节拍（仅 operstate 变为 up 或间隔到期才查 iw）。 */
    private static final long CONFLICT_MONITOR_TICK = 2_000;
    /** 稳态已关联期间复用 iw 检测漫游（如 2.4G → 5G）的最小间隔。 */
    static final long STEADY_OPER_UP_PROBE_INTERVAL_MS = 6_000;
    /** 传输结束后延迟恢复 wlan0 的防抖窗：覆盖连续收发间隔，避免刚 bringUp 就进来下一笔传输。 */
    static final long RESTORE_DELAY_MS = 2_500;
    /** 异频 5G Wi-Fi 传输期独占的最小文件体积门限（50 MiB）：小文件直接走 MCC 共存瞬间传完，避免断网重连打断前台联网。 */
    public static final long TRANSFER_EXCLUSIVE_MIN_BYTES = 50L * 1024L * 1024L;

    /** wlan0 的名字。ColorOS 的 STA 接口固定是它（共享模式也在这上面关联）。 */
    private static final String STA_IF = "wlan0";

    private static final String PREFS = "radio_coex";
    private static final String KEY_TRANSFER_EXCLUSIVE_5G = "transfer_exclusive_5g";
    private static final Pattern IW_FREQ_PATTERN = Pattern.compile("\\((\\d{4})\\s*MHz\\)");
    private static final Pattern IW_WIDTH_PATTERN = Pattern.compile("width:\\s*(\\d+)\\s*MHz");

    static final class StaRadio {
        final int mhz;
        final int widthMhz;

        StaRadio(int mhz, int widthMhz) {
            this.mhz = mhz;
            this.widthMhz = widthMhz;
        }
    }

    /** 活跃传输引用计数（发送 + 接收合计）。 */
    private static final AtomicInteger ACTIVE_TRANSFERS = new AtomicInteger(0);
    /** 是否因本次冲突 5 GHz 传输由本类主动断开了 wlan0（确保只恢复自己断开的接口）。 */
    private static volatile boolean pausedForTransfer;

    private RadioSession() {}

    /** 功能页开关：连在冲突 5 GHz（非 149 信道含 DFS，或 149 信道窄频宽 <80 MHz）Wi-Fi 时，是否在 ≥50 MiB 传输期间临时断开 Wi-Fi 提速（默认打开）。 */
    public static boolean transferExclusive5gEnabled(Context context) {
        if (context == null) {
            return true;
        }
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_TRANSFER_EXCLUSIVE_5G, true);
    }

    public static void setTransferExclusive5g(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        appContext = app;
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_TRANSFER_EXCLUSIVE_5G, enabled)
                .apply();
        Log.i("OPAirDrop", "射频共存：冲突 5G Wi-Fi 传输期避让=" + enabled);
        if (!enabled) {
            TRANSFER_EPOCH.incrementAndGet();
            cancelPendingRestore();
            stopConflictMonitor();
            submit(() -> {
                if (pausedForTransfer) {
                    stopWatchdog();
                    pausedForTransfer = false;
                    action("已关闭冲突 5G 传输期避让：恢复 Wi-Fi 连接");
                    bringUp();
                }
            });
        } else if (ACTIVE_TRANSFERS.get() > 0 && exclusiveTransferActive) {
            submit(() -> evaluateTransferConflict(app, true));
        }
    }

    /** 判断频率是否为冲突 5 GHz 信道（默认相对 149 / 5745 MHz 社交信道；2.4 GHz、6 GHz 与同频 80 MHz 返回 false）。 */
    static boolean isConflicting5gMhz(int mhz) {
        return isConflicting5g(mhz, 80, false, AwdlPower.SOCIAL_FREQ_CH149);
    }

    /**
     * 判断当前 STA 关联是否与指定 AWDL 5 GHz 社交信道（149 / 5745 MHz 或 44 / 5220 MHz）存在冲突：
     * <ul>
     *   <li>非当前 AWDL 社交信道的 5 GHz STA（异频 MCC / DFS）一律视为冲突；</li>
     *   <li>同频 80 MHz（149↔149 或 44↔44）走 80 MHz SCC 放行不断网；</li>
     *   <li>149 信道 20/40 MHz 在开启驱动层 {@code passthru_sta_149_wide} 超集 SCC 时放行不断网；
     *       44 信道 20/40 MHz 窄频保守按冲突处理以防 44 窄频拖慢 80 MHz AWDL；</li>
     *   <li>2.4 GHz（DBS）、6 GHz（SBS）与未关联均放行不断网。</li>
     * </ul>
     */
    static boolean isConflicting5g(int mhz, int widthMhz) {
        return isConflicting5g(mhz, widthMhz, false, AwdlPower.SOCIAL_FREQ_CH149);
    }

    static boolean isConflicting5g(int mhz, int widthMhz, boolean sta149WideEnabled) {
        return isConflicting5g(mhz, widthMhz, sta149WideEnabled, AwdlPower.SOCIAL_FREQ_CH149);
    }

    static boolean isConflicting5g(int mhz, int widthMhz, boolean sta149WideEnabled, int awdlFreqMhz) {
        if (mhz < 5000 || mhz >= 5955) {
            return false;
        }
        int activeAwdl = awdlFreqMhz > 0 ? awdlFreqMhz : AwdlPower.SOCIAL_FREQ_CH149;
        if (mhz == activeAwdl) {
            if (activeAwdl == AwdlPower.SOCIAL_FREQ_CH149 && sta149WideEnabled) {
                return false;
            }
            return widthMhz > 0 && widthMhz < 80;
        }
        return true;
    }

    static boolean parseBoolParam(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim();
        return "1".equals(s) || "Y".equalsIgnoreCase(s) || "true".equalsIgnoreCase(s);
    }

    private static boolean isSta149WideEnabled() {
        File f = new File("/sys/module/qca_cld3_peach_v2/parameters/passthru_sta_149_wide");
        if (f.canRead()) {
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                            new java.io.FileInputStream(f),
                            java.nio.charset.StandardCharsets.UTF_8))) {
                String line = br.readLine();
                if (line != null && !line.trim().isEmpty()) {
                    return parseBoolParam(line);
                }
            } catch (java.io.IOException ignored) {
            }
        }
        return parseBoolParam(Su.shStdout(
                "cat /sys/module/qca_cld3_peach_v2/parameters/passthru_sta_149_wide 2>/dev/null",
                1_500).firstLine());
    }

    /** 传输结束后给 {@code Peers.expire()} 刷宽限期的短交接窗（浏览线程 250 ms 一轮，1 s 留足余量）。 */
    private static final long TRANSFER_SETTLE_GRACE_MS = 1_000L;
    private static volatile long lastTransferEndedAt;

    /** 当前是否存在活跃的发送或接收传输会话。 */
    public static boolean isTransferring() {
        return ACTIVE_TRANSFERS.get() > 0;
    }

    /** 当前处于活跃传输期，或传输刚结束不到 1 秒（等待浏览线程刷新 peer liveness grace）。 */
    public static boolean isTransferringOrJustEnded(long now) {
        if (ACTIVE_TRANSFERS.get() > 0) {
            return true;
        }
        long ended = lastTransferEndedAt;
        return ended > 0 && now >= ended && now - ended < TRANSFER_SETTLE_GRACE_MS;
    }

    /** 收发传输开始时调用（未知大小时默认按需判定），必须与 {@link #leaveTransfer} 成对调用。 */
    public static void enterTransfer(Context context) {
        enterTransfer(context, 0L);
    }

    /**
     * 收发传输开始时调用，必须与 {@link #leaveTransfer} 成对调用。
     *
     * <p>当 {@code totalBytes > 0 && totalBytes < TRANSFER_EXCLUSIVE_MIN_BYTES}（50 MiB）时，
     * 直接走驱动层共存不临时断网，避免小图/文档触发 2–4 秒 Wi-Fi 重连开销。
     */
    public static void enterTransfer(Context context, long totalBytes) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        appContext = app;
        TRANSFER_EPOCH.incrementAndGet();
        cancelPendingRestore();
        int count = ACTIVE_TRANSFERS.incrementAndGet();
        Log.i("OPAirDrop", "射频共存：enterTransfer active=" + count + " bytes=" + totalBytes);
        if (count == 1) {
            BleRadio.enterTransferPowerSave();
        }
        // 零 su 通知 awdld 提前退出发现态 4/16 稀疏槽并预切 80 MHz WIDE，
        // 避免 /Upload 首包撞在稀疏槽边界拉高初始 RTT。
        signalTransferPrep(app);
        if (!transferExclusive5gEnabled(app)) {
            return;
        }
        if (totalBytes > 0 && totalBytes < TRANSFER_EXCLUSIVE_MIN_BYTES) {
            Log.i("OPAirDrop", "射频共存：小文件（" + totalBytes + " B < 50 MiB）保持 Wi-Fi 共存不断开");
            return;
        }
        exclusiveTransferActive = true;
        submit(() -> {
            if (ACTIVE_TRANSFERS.get() <= 0 || !transferExclusive5gEnabled(app)) {
                return;
            }
            evaluateTransferConflict(app, true);
        });
    }

    /** 零 su 写 {@code files/transfer-prep} 通知常驻 {@code awdld} 提前切满槽与 80 MHz WIDE。 */
    private static void signalTransferPrep(Context app) {
        try {
            File dir = app.getFilesDir();
            if (dir == null) {
                return;
            }
            File f = new File(dir, "transfer-prep");
            byte[] data = (System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8);
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(data);
            }
        } catch (Throwable ignored) {
            // Best effort: awdld 仍会在首包数据到达时自动切满槽与 WIDE。
        }
    }

    /** 收发传输结束（成功、失败、拒绝或取消）时调用，最后一个传输结束后延迟恢复 Wi-Fi。 */
    public static void leaveTransfer(Context context) {
        int count = ACTIVE_TRANSFERS.updateAndGet(v -> v > 0 ? v - 1 : 0);
        Log.i("OPAirDrop", "射频共存：leaveTransfer active=" + count);
        if (count > 0) {
            return;
        }
        lastTransferEndedAt = System.currentTimeMillis();
        exclusiveTransferActive = false;
        stopConflictMonitor();
        BleRadio.leaveTransferPowerSave();
        int epoch = TRANSFER_EPOCH.incrementAndGet();
        submit(() -> {
            if (ACTIVE_TRANSFERS.get() > 0 || epoch != TRANSFER_EPOCH.get()) {
                return;
            }
            if (pausedForTransfer) {
                scheduleDelayedRestore(epoch);
            }
        });
    }

    private static void evaluateTransferConflict(Context app, boolean initial) {
        if (ACTIVE_TRANSFERS.get() <= 0 || !exclusiveTransferActive || !transferExclusive5gEnabled(app)) {
            stopConflictMonitor();
            return;
        }
        if (pausedForTransfer) {
            stopConflictMonitor();
            if (initial) {
                Log.i("OPAirDrop", "射频共存：连续大文件传输，保持冲突 5G Wi-Fi 断开状态");
            }
            if (!watchdogOn) {
                startWatchdog();
            } else {
                ensureDown();
            }
            return;
        }
        if (maybePauseConflicting5g(app, initial)) {
            stopConflictMonitor();
            return;
        }
        // 即使当前尚未关联（STA=0 MHz，例如刚恢复 wlan0 仍在扫描/重连）或连在 2.4G/149-80MHz，
        // 大文件传输期间仍保持轻量巡检，防止传输中途系统自动连上或漫游到 5220 MHz / 149 窄频触发 MCC。
        startConflictMonitor();
    }

    /**
     * 检测当前 STA 是否处于冲突 5 GHz；若命中则立刻断开并启动独占看门狗，返回 true。
     */
    private static boolean maybePauseConflicting5g(Context app, boolean logNonConflict) {
        if (pausedForTransfer) {
            return true;
        }
        if (isDown()) {
            return false;
        }
        lastStaProbeAt = System.currentTimeMillis();
        lastObservedOperUp = isOperUp();
        StaRadio sta = readLiveStaRadio(app);
        int awdlFreq = AwdlPower.activeSocialFreq(app);
        boolean sta149Wide = awdlFreq == AwdlPower.SOCIAL_FREQ_CH149
                && sta.mhz == AwdlPower.SOCIAL_FREQ_CH149
                && sta.widthMhz > 0 && sta.widthMhz < 80
                && isSta149WideEnabled();
        if (!isConflicting5g(sta.mhz, sta.widthMhz, sta149Wide, awdlFreq)) {
            if (logNonConflict || sta.mhz != lastLoggedStaMhz || sta.widthMhz != lastLoggedStaWidth) {
                lastLoggedStaMhz = sta.mhz;
                lastLoggedStaWidth = sta.widthMhz;
                Log.i("OPAirDrop", "射频共存：当前 STA=" + sta.mhz + " MHz width=" + sta.widthMhz
                        + " MHz awdl=" + awdlFreq + " MHz"
                        + (sta149Wide ? " (149超集SCC)" : "")
                        + "，无需断开（2.4G / 6G / 同频 SCC / 未连接，传输期继续巡检）");
            }
            return false;
        }
        lastLoggedStaMhz = sta.mhz;
        lastLoggedStaWidth = sta.widthMhz;
        pausedForTransfer = true;
        String desc = sta.widthMhz > 0 ? (sta.mhz + " MHz / " + sta.widthMhz + " MHz") : (sta.mhz + " MHz");
        action("传输期避让：检测到冲突 5G Wi-Fi（" + desc + "，AWDL=" + awdlFreq + " MHz），临时断开 Wi-Fi 提速");
        startWatchdog();
        return true;
    }

    static boolean shouldProbeStaOnMonitorTick(boolean operUp, boolean wasOperUp, long elapsedSinceLastProbeMs) {
        if (!operUp) {
            return false;
        }
        if (!wasOperUp) {
            return true;
        }
        return elapsedSinceLastProbeMs >= STEADY_OPER_UP_PROBE_INTERVAL_MS;
    }

    static boolean shouldExecuteDelayedRestore(
            int scheduledEpoch, int currentEpoch, int activeTransfers, boolean paused) {
        return paused && activeTransfers <= 0 && scheduledEpoch == currentEpoch;
    }

    static boolean parseOperUp(String operstate) {
        return operstate != null && "up".equalsIgnoreCase(operstate.trim());
    }

    /** 从 {@code iw dev wlan0 info} 输出中解析当前关联频率与频宽；未关联返回 0 MHz，输出异常返回 null。 */
    static StaRadio parseIwStaRadio(String output) {
        if (output == null || output.isEmpty()) {
            return null;
        }
        for (String line : output.split("\n")) {
            if (line.contains("channel")) {
                Matcher fm = IW_FREQ_PATTERN.matcher(line);
                if (fm.find()) {
                    try {
                        int mhz = Integer.parseInt(fm.group(1));
                        int width = 0;
                        Matcher wm = IW_WIDTH_PATTERN.matcher(line);
                        if (wm.find()) {
                            width = Integer.parseInt(wm.group(1));
                        }
                        return new StaRadio(mhz, width);
                    } catch (NumberFormatException ignored) {
                        break;
                    }
                }
            }
        }
        // Wi-Fi 7 MLO 关联时 `iw dev wlan0 info` 只有 ssid、没有 channel 行；
        // 这不是「未关联」，交给调用方改读 `iw dev wlan0 link` 的 freq。
        if (IwOutput.associatedWithoutChannel(output)) {
            return null;
        }
        // iw 成功返回了 wlan0 接口信息但没有 channel 行，说明当前未关联（Wi-Fi 关闭或断开）；
        // 直接判为 0 MHz，绝不能穿透去读磁盘上陈旧的 radio-state。
        if (output.contains("Interface " + STA_IF)) {
            return new StaRadio(0, 0);
        }
        return null;
    }

    /** 优先实时读取 iw dev wlan0 info 的当前关联频率与频宽，拿不到时回退磁盘回执。 */
    private static StaRadio readLiveStaRadio(Context app) {
        // 旧写法先读到 EOF 再 waitFor(2000)：su 卡住时读那一步无限阻塞，而这条线程是
        // opairdrop-radio 唯一的工作线程（纪律 1），会把整条 STA 共存控制链一起挂死。
        Su.Result result = Su.shStdout("iw dev " + STA_IF + " info", 2_000);
        if (result.ok()) {
            StaRadio parsed = parseIwStaRadio(result.output);
            if (parsed != null) {
                return parsed;
            }
            if (result.output != null && result.output.contains("ssid ")) {
                Su.Result link = Su.shStdout("iw dev " + STA_IF + " link", 2_000);
                int mhz = link.ok() ? IwOutput.linkFreq(link.output) : 0;
                if (mhz > 0) {
                    return new StaRadio(mhz, 0);
                }
            }
        } else {
            Log.w("OPAirDrop", "实时读取 wlan0 频率失败（started=" + result.started
                    + " timedOut=" + result.timedOut + " exit=" + result.exit + "），回退回执");
        }
        try {
            return new StaRadio(RadioShare.read(app.getFilesDir()).staMhz(), 0);
        } catch (Throwable ignored) {
            return new StaRadio(0, 0);
        }
    }

    /** SendActivity 的生命周期挂点。 */
    public static void setSendActive(Context context, boolean active) {
        sendActive = active;
        reapply(context);
    }

    /** ReceiveService 的生命周期挂点（onStartCommand 起监听之后、onDestroy 停掉之后）。 */
    public static void setListening(Context context, boolean active) {
        listening = active;
        reapply(context);
    }

    /** 用户拨了开关：偏好变了，按当前会话状态立即重放一遍。 */
    public static void onWantChanged(Context context) {
        reapply(context);
    }

    /**
     * 按当前状态重放一遍射频请求。幂等，可以在任何线程调。
     *
     * <p>不清理主线程队列：清一次就把别人的排程（跨信道轮询、看门狗）一起删了。新代次
     * 一旦开始，旧代次的轮询链在下一拍自己看到代次变了就退出。
     */
    public static void reapply(Context context) {
        Context app = context.getApplicationContext();
        appContext = app;
        int mine = GENERATION.incrementAndGet();
        submit(() -> {
            if (mine != GENERATION.get()) {
                return;
            }
            apply(app);
        });
    }

    /** 排到射频线程上。已在射频线程时直接跑，避免自己排到自己后面去。 */
    private static void submit(Runnable task) {
        if (Thread.currentThread().getName().equals("opairdrop-radio")) {
            task.run();
            return;
        }
        RADIO.execute(task);
    }

    private static void apply(Context app) {
        boolean session = sendActive || listening;
        File dir = app.getFilesDir();
        Log.i("OPAirDrop", "射频自动共存：session=" + session + " send=" + sendActive
                + " listen=" + listening + " (全频段保持 Wi-Fi 不断开)");

        // 全频段自动共存（2.4 GHz DBS + 5 GHz 149 SCC + 5 GHz 非 DFS MCC）：
        // 发现与空闲期间保持 Wi-Fi 不断开；仅在「异频 5G 传输期独占」触发的活跃传输窗口内
        // 允许保持 wlan0 DOWN，其余时刻如发现 wlan0 处于 DOWN 则自动拉回 UP。
        if (pausedForTransfer && transferExclusive5gEnabled(app)
                && (ACTIVE_TRANSFERS.get() > 0 || (session && restoreScheduled))) {
            return;
        }
        boolean wasPausedByUs = pausedForTransfer;
        TRANSFER_EPOCH.incrementAndGet();
        cancelPendingRestore();
        stopConflictMonitor();
        stopWatchdog();
        pausedForTransfer = false;
        try {
            RadioShare.ask(dir, RadioShare.Want.SHARE);
        } catch (java.io.IOException failed) {
            Log.w("OPAirDrop", "射频请求写不进去：" + failed);
        }
        // 仅在我们曾因冲突 5G 主动拉下 wlan0 时才负责拉回 UP；
        // 用户主动关闭 Wi-Fi 或开启飞行模式时绝不强行 `ip link set wlan0 up`。
        if (wasPausedByUs && isDown()) {
            action("自动共存：恢复 Wi-Fi 接口连接");
            bringUp();
        }
    }

    /** 看门狗的一拍：先把排程标志清掉，再确认一次 down，最后重新排。 */
    private static final Runnable WATCHDOG_ROUND = () -> {
        watchdogScheduled = false;
        if (!watchdogOn) {
            return;
        }
        submit(() -> {
            if (!watchdogOn) {
                return;
            }
            ensureDown();
            scheduleWatchdog();
        });
    };

    private static void scheduleWatchdog() {
        if (watchdogScheduled || !watchdogOn) {
            return;
        }
        watchdogScheduled = true;
        handler().postDelayed(WATCHDOG_ROUND, WATCHDOG_TICK);
    }

    private static void startWatchdog() {
        watchdogOn = true;
        bringDown();
        scheduleWatchdog();
    }

    private static void stopWatchdog() {
        watchdogOn = false;
        watchdogScheduled = false;
        handler().removeCallbacks(WATCHDOG_ROUND);
    }

    /** 大文件传输期冲突巡检：直读 sysfs operstate（零 su），连上/漫游到冲突 5G 时立刻接管断开。 */
    private static final Runnable CONFLICT_MONITOR_ROUND = () -> {
        conflictMonitorScheduled = false;
        if (!conflictMonitorOn) {
            return;
        }
        submit(() -> {
            Context app = appContext;
            if (!conflictMonitorOn || app == null || ACTIVE_TRANSFERS.get() <= 0
                    || !exclusiveTransferActive || !transferExclusive5gEnabled(app)
                    || pausedForTransfer) {
                stopConflictMonitor();
                return;
            }
            if (!isDown()) {
                boolean operUp = isOperUp();
                boolean wasUp = lastObservedOperUp;
                lastObservedOperUp = operUp;
                long elapsed = System.currentTimeMillis() - lastStaProbeAt;
                if (shouldProbeStaOnMonitorTick(operUp, wasUp, elapsed)) {
                    if (maybePauseConflicting5g(app, false)) {
                        stopConflictMonitor();
                        return;
                    }
                }
            } else {
                lastObservedOperUp = false;
            }
            scheduleConflictMonitor();
        });
    };

    private static void startConflictMonitor() {
        conflictMonitorOn = true;
        scheduleConflictMonitor();
    }

    private static void scheduleConflictMonitor() {
        if (conflictMonitorScheduled || !conflictMonitorOn) {
            return;
        }
        conflictMonitorScheduled = true;
        handler().postDelayed(CONFLICT_MONITOR_ROUND, CONFLICT_MONITOR_TICK);
    }

    private static void stopConflictMonitor() {
        conflictMonitorOn = false;
        conflictMonitorScheduled = false;
        lastLoggedStaMhz = -1;
        lastLoggedStaWidth = -1;
        handler().removeCallbacks(CONFLICT_MONITOR_ROUND);
    }

    private static volatile Runnable pendingRestoreTask;

    private static void scheduleDelayedRestore(int epoch) {
        cancelPendingRestore();
        restoreScheduled = true;
        Runnable task = () -> {
            restoreScheduled = false;
            pendingRestoreTask = null;
            submit(() -> {
                if (!shouldExecuteDelayedRestore(
                        epoch, TRANSFER_EPOCH.get(), ACTIVE_TRANSFERS.get(), pausedForTransfer)) {
                    return;
                }
                stopWatchdog();
                pausedForTransfer = false;
                action("传输结束：自动恢复 5G Wi-Fi 连接");
                bringUp();
            });
        };
        pendingRestoreTask = task;
        handler().postDelayed(task, RESTORE_DELAY_MS);
    }

    private static void cancelPendingRestore() {
        restoreScheduled = false;
        Runnable task = pendingRestoreTask;
        if (task != null) {
            pendingRestoreTask = null;
            handler().removeCallbacks(task);
        }
    }

    /** 直读 /sys/class/net/wlan0/operstate（应用 UID 可读，零 su），判断 STA 是否已完成 AP 关联。 */
    private static boolean isOperUp() {
        File operFile = new File("/sys/class/net/" + STA_IF + "/operstate");
        if (!operFile.canRead()) {
            return false;
        }
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        new java.io.FileInputStream(operFile),
                        java.nio.charset.StandardCharsets.UTF_8))) {
            return parseOperUp(br.readLine());
        } catch (java.io.IOException ignored) {
            return false;
        }
    }

    /** 看门狗的一拍：独占会话期间确保热点是断开的。 */
    private static void ensureDown() {
        if (isDown()) {
            return;
        }
        action("看门狗：热点被系统拉回，重新断开");
        bringDown();
    }

    /** 下发一条 ip link 并回读，返回「量到的状态是否就是想要的那个」（纪律 3）。 */
    private static boolean setLink(boolean up) {
        Su.Result result = Su.sh("ip link set " + STA_IF + (up ? " up" : " down"), 3_000);
        if (!result.started) {
            Log.w("OPAirDrop", (up ? "恢复" : "断开") + "热点失败：" + result.error);
            return false;
        }
        return up != isDown();
    }

    private static boolean isDown() {
        // 判据是「接口被管理性地关掉了吗」，也就是 `IFF_UP` 那一位有没有置——它不带 scope，
        // 就是 `/sys/class/net/wlan0/flags` 的最低位。**不能用 `ip link` 的 `state`**：
        // wlan0 恢复后、还没关联上 AP 时 operstate 是 `NO-CARRIER ... state DOWN`，那是
        // 「没连着」不是「被关了」，按它判会把刚恢复成功的动作报成「未生效」
        // （2026-11-27 01:23 真机实测：`flags=0x1003`、`ip link` 里 UP 与 state DOWN 同时出现）。
        try {
            File flagsFile = new File("/sys/class/net/" + STA_IF + "/flags");
            String line = "";
            if (flagsFile.canRead()) {
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(
                                new java.io.FileInputStream(flagsFile),
                                java.nio.charset.StandardCharsets.UTF_8))) {
                    String first = br.readLine();
                    if (first != null) {
                        line = first.trim();
                    }
                } catch (java.io.IOException ignored) {
                }
            }
            if (line.isEmpty()) {
                line = Su.shStdout("cat /sys/class/net/" + STA_IF + "/flags", 3_000).firstLine();
            }
            if (line.isEmpty()) {
                return false;
            }
            return (Long.decode(line) & 0x1L) == 0;
        } catch (RuntimeException failed) {
            Log.w("OPAirDrop", "读 wlan0 状态失败：" + failed);
            return false;
        }
    }

    /**
     * 断开热点：链路层 down（Wi-Fi 总开关不动，supplicant 立刻 DISCONNECTED）。
     *
     * <p>回执写的是**读回来的**状态：{@code su} 退出 0 只说明命令被接受，不说明接口真的
     * down 了（系统侧可能立刻把它拉回来）。
     */
    private static void bringDown() {
        if (setLink(false)) {
            action("热点已断开（Wi-Fi 保持开启，wlan0 DOWN）");
            // 等 vdev 2 彻底销毁后触发驱动重同步 RX 环 / DBS lmac。
            Su.sh("sleep 0.25; printf '1' > /sys/module/qca_cld3_peach_v2/parameters/opairshare_aux_resync 2>/dev/null || true",
                    3_000);
        } else {
            action("断开热点未生效（wlan0 仍 UP）");
        }
    }

    /** 恢复热点：链路层 up（autojoin 自动把关联接回来），同样回读后再说话。 */
    private static void bringUp() {
        if (setLink(true)) {
            action("热点已恢复（wlan0 UP）");
        } else {
            action("恢复热点未生效（wlan0 仍 DOWN）");
        }
    }
}
