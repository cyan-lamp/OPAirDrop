package com.oshare.airdrop.net;

import com.oshare.airdrop.L10n;

import com.oshare.airdrop.Log;
import com.oshare.airdrop.StackState;

import android.content.Context;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 解包内核模块并通过 {@code su} 执行 {@code awdl-stack.sh}。
 *
 * <p>1. 将 {@code assets/kernel/} 按 SHA-256 增量解包到应用私有目录 {@code files/kernel/}；
 * 2. 直接在私有目录运行 {@code awdl-stack.sh}（若遇受限 SELinux 无法从私有目录 {@code insmod}，
 * 由脚本内 {@code insmod_safe} 自动暂存 {@code /data/local/tmp/opairdrop-ko/} 重试并清理）；
 * 3. 输出逐行实时写入诊断日志（保留真实时间戳），脚本结束后读取 {@code files/stack-state} 回执。
 *
 * <p># Why the manifest is checked twice
 *
 * <p>Once here, against what the APK shipped, so a partially extracted file is re-extracted; and
 * once on the device by {@code sha256sum -c}, so a stale payload from an older build is replaced
 * rather than silently loaded. A kernel module that is one build behind does not fail — it
 * loads, and then behaves like the older code, which is the worst kind of bug to chase.
 *
 * <p># Why the receipt is the return value
 *
 * <p>Because it is the only thing that knows what happened. The exit status of {@code boot} is
 * the script's, and the script exits 0 in cases a person should be told about (a partial
 * bring-up: link up, daemon dead). {@link StackState} turns the line into a sentence; nothing
 * here invents one.
 */
public final class DriverSetup {
    /** 应用私有运行目录（/data/user/0/<pkg>/files/kernel），卸载自动清理，不再复制一份到 /data/local/tmp。 */
    private static final String ASSETS = "kernel";
    /** 旧版运行目录：首次在新目录运行成功后顺手清理其中的旧运行载荷（不碰用户手工抓包文件）。 */
    private static final String LEGACY_PAYLOAD = "/data/local/tmp/opairdrop";
    /** The manifest staged next to the modules; see {@code stageKernelAssets} in build.gradle. */
    private static final String MANIFEST = "SHA256SUMS";
    private static final String LOADED_KO_FP_FILE = "stack-ko-sha";
    private static final String POWER_REQ_FILE = "power-req";
    private static final String POWER_STATE_FILE = "power-state";
    private static final long POWER_ACK_MS = 600L;
    private static final long POWER_DONE_MS = 10_000L;
    /**
     * 只是起点：每次发请求前都会抬到 {@code power-req} / {@code power-state} 里已有序号之上
     * （见 {@link #tryCtlPower}）。单靠墙钟时，时间一往回调，awdld 就把新请求全当旧序号丢掉，
     * 每次休眠/唤醒都要白等 {@link #POWER_ACK_MS} 再走 su，而且没有任何提示。
     */
    private static final AtomicLong POWER_SEQ = new AtomicLong(System.currentTimeMillis());
    /** 脚本拿不到驱动栈锁（另一个装/卸/休眠/唤醒正在跑）时的退出码，见 awdl-stack.sh 的 {@code locked}。 */
    static final int STACK_BUSY_RC = 23;
    /** awdld 已接手 power-req 却超过 {@link #POWER_DONE_MS} 没给结果；与 coreutils timeout 同值。 */
    static final int CTL_TIMEOUT_RC = 124;
    static final int SLEEP_DEFERRED_RC = -3;
    private static volatile String bundledKoFingerprint;
    /**
     * How long {@code boot} is given before the app stops waiting for an answer.
     *
     * <p>Five minutes, against the 25 s the script needs, because the number is not a schedule —
     * it is the point past which a caller that is still blocked is being lied to. The measured
     * 289 s cold boot this used to hide is now the script's problem, not the caller's: it came
     * from the app being parked by the ROM's freezer for the whole run, and {@code boot} now
     * moves it out of the frozen cgroup before it starts working.
     */
    private static final int TIMEOUT_SECONDS = 300;

    /**
     * {@link #run}'s answer when the script is still going.
     *
     * <p>Not an exit status: nothing exited. It exists so that a caller can tell "the script
     * failed" from "the script has not finished", which need opposite responses from the tile.
     */
    public static final int STILL_RUNNING = -2;

    /**
     * Whether a bring-up is in flight, for two callers that would otherwise race.
     *
     * <p>The swap is 25 seconds long, and it is not idempotent while it runs: the second
     * {@code boot} would find no marker for this boot, would not see the modules loaded yet,
     * and would start its own {@code svc wifi disable} and {@code insmod} on top of the
     * first — which is exactly the interleaving that leaves a phone with no Wi-Fi driver.
     * A second press, or a page that was rebuilt while the first one was still running,
     * both land here rather than on the script.
     */
    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    private DriverSetup() {}

    /** The app-private copy of the payload. */
    public static File dir(Context context) {
        return new File(context.getFilesDir(), ASSETS);
    }

    /**
     * 当前是否已装过驱动但内核里运行的是旧版 `.ko`（例如从 1.0.1 覆盖升级到 1.0.2 后尚未换驱动）。
     *
     * <p>纯读文件比对，不调用 {@code su}：比对 APK 内 {@code assets/kernel/SHA256SUMS} 中
     * {@code qca_cld3_peach_v2.ko} + {@code wonder.ko} 的 SHA-256 与本次开机装驱动时落盘的
     * {@code files/stack-ko-sha}（1.0.1 未写该文件，因此覆盖升级后自动识别为有新驱动）。
     */
    public static boolean driverUpdateAvailable(Context context) {
        if (context == null) {
            return false;
        }
        Context app = context.getApplicationContext();
        StackState.State state = StackState.read(app.getFilesDir());
        if (!state.up()) {
            return false;
        }
        String target = bundledKoFingerprint(app);
        if (target == null || target.isEmpty()) {
            return false;
        }
        File fpFile = new File(app.getFilesDir(), LOADED_KO_FP_FILE);
        if (!fpFile.isFile()) {
            return true;
        }
        try (FileInputStream in = new FileInputStream(fpFile)) {
            String loaded = read(in).trim();
            if (target.equals(loaded)) {
                return false;
            }
            // 若本机在安装期对 qca_cld3_peach_v2.ko 做了白名单 CRC 同步，stack-ko-sha 记录的是同步后 SHA，
            // 只要它对应的基线仍是当前 APK 随包原版，则不视为“有新驱动”。
            int colon = target.indexOf(':');
            if (colon > 0) {
                String baseQca = target.substring(0, colon);
                String wonderSha = target.substring(colon + 1);
                String syncedQca = KoCrcSync.cachedPatchedShaForBase(dir(app), baseQca);
                if (!syncedQca.isEmpty() && (syncedQca + ":" + wonderSha).equals(loaded)) {
                    return false;
                }
            }
            return true;
        } catch (IOException ignored) {
            return true;
        }
    }

    static String bundledQcaSha(Context context) {
        String fp = bundledKoFingerprint(context);
        if (fp == null || fp.isEmpty()) {
            return "";
        }
        int colon = fp.indexOf(':');
        return colon > 0 ? fp.substring(0, colon) : "";
    }

    private static String bundledKoFingerprint(Context context) {
        String cached = bundledKoFingerprint;
        if (cached != null) {
            return cached;
        }
        try {
            Map<String, String> entries = parseManifest(
                    read(context.getAssets().open(ASSETS + "/" + MANIFEST)));
            String peach = entries.get("qca_cld3_peach_v2.ko");
            String wonder = entries.get("wonder.ko");
            if (peach != null && wonder != null) {
                cached = peach + ":" + wonder;
                bundledKoFingerprint = cached;
                return cached;
            }
        } catch (IOException ignored) {
        }
        return "";
    }

    /**
     * Parses {@code SHA256SUMS} into {@code filename -> sha256}, ignoring comments, blank lines,
     * and any path-traversal entry containing {@code /} or {@code ..}.
     */
    static Map<String, String> parseManifest(String manifest) {
        Map<String, String> out = new LinkedHashMap<>();
        if (manifest == null || manifest.isEmpty()) {
            return out;
        }
        for (String line : manifest.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int space = trimmed.indexOf(' ');
            if (space <= 0) {
                continue;
            }
            String hash = trimmed.substring(0, space).trim();
            String name = trimmed.substring(space + 1).trim();
            if (hash.isEmpty() || name.isEmpty() || name.contains("/") || name.contains("..")) {
                continue;
            }
            out.put(name, hash);
        }
        return out;
    }

    /** What a run produced: the script's own lines, its status, and the receipt as a sentence. */
    public static final class Result {
        private final int code;
        private final List<String> lines;
        private final StackState.State state;
        private final String problem;

        private Result(int code, List<String> lines, StackState.State state, String problem) {
            this.code = code;
            this.lines = Collections.unmodifiableList(lines);
            this.state = state;
            this.problem = problem;
        }

        /** The script's exit status, or -1 when it never ran (no root, no script). */
        public int code() {
            return code;
        }

        /** Everything the script said, in order, for the log. */
        public List<String> lines() {
            return lines;
        }

        /** The receipt, parsed. Never null; {@link StackState.State#present()} says if anything. */
        public StackState.State state() {
            return state;
        }

        /** Why the run could not happen at all, or empty. Not the same as a failed receipt. */
        public String problem() {
            return problem;
        }

        /** The one sentence the page shows. */
        public String subtitle() {
            return problem.isEmpty() ? state.subtitle() : problem;
        }
    }

    /**
     * Brings the stack up: unpack, copy, run {@code boot}, read the receipt.
     *
     * <p>Blocking, and it must not be called on the main thread — it waits up to five minutes
     * for the phone. Only one runs at a time; see {@link #RUNNING}.
     */
    public static Result boot(Context context, String name) {
        if (!RUNNING.compareAndSet(false, true)) {
            return new Result(-1, new ArrayList<>(), StackState.read(context.getFilesDir()),
                    L10n.tr("正在装驱动，这一次要先跑完", "正在安裝驅動，請等待目前作業完成", "Driver installation is already running; please wait", "ドライバをインストール中です。完了までお待ちください", "드라이버 설치가 진행 중입니다. 완료될 때까지 기다려 주세요"));
        }
        boolean answered = true;
        try {
            // 临时 root 可能在冷启动后手动重新注入，每次装驱动前清除旧的 su 路径缓存重新探测。
            Su.resetSuCache();
            File local = dir(context);
            try {
                unpack(context, local);
            } catch (IOException e) {
                String detail = e.getMessage();
                if (detail == null || detail.trim().isEmpty()) {
                    detail = e.getClass().getSimpleName();
                }
                return new Result(-1, new ArrayList<>(), StackState.read(context.getFilesDir()),
                        L10n.fmt("解包失败：%s", "解壓失敗：%s", "Unpack failed: %s", "展開に失敗しました：%s", "압축 해제 실패: %s", detail));
            }
            KoCrcSync.syncIfNeeded(context, local, bundledQcaSha(context));
            Result result = exec(command(local.getAbsolutePath(), "boot " + quote(name)),
                    context, "driver", true, false);
            answered = result.code() != STILL_RUNNING;
            if (result.code() == 0) {
                AwdlPower.onBooted();
                AwdlPower.evaluate(context);
                BootModuleManager.syncIfNeededAsync(context);
            }
            if (answered) {
                RootInfo.probe(context, null);
            }
            return result;
        } finally {
            if (answered) {
                RUNNING.set(false);
            }
        }
    }

    /** Whether a bring-up is in flight. The page uses it to draw the run it did not start. */
    public static boolean running() {
        return RUNNING.get();
    }

    /**
     * Runs {@code awdl-stack.sh <arguments>} through {@code su} directly from the app-private
     * {@code files/kernel} directory (no duplicate copy into {@code /data/local/tmp}).
     */
    public static Result run(String arguments, Context context) {
        String runtimeDir = dir(context).getAbsolutePath();
        String logPrefix = arguments.startsWith("stop") ? "uninstall" : "driver";
        return exec(command(runtimeDir, runtimeDir, arguments), context, logPrefix, false, false);
    }

    /** Alias for {@link #running()} used by {@link AwdlPower} to avoid overlapping boot. */
    public static boolean busy() {
        return running();
    }

    public static Result watch(Context context) {
        return runRuntime("watch", context);
    }

    /** Conservative 5G scan-blindness check & self-healing reload (no-op when 5G is healthy). */
    public static Result heal5g(Context context) {
        return runRuntime("heal-5g", context, "heal-5g");
    }

    /** 仅增量同步脚本与守护进程（不动 `.ko`），确保零 su 控制通道调用的是新版 {@code awdl-stack.sh}。 */
    public static void syncRuntimeScripts(Context context) {
        if (context == null) {
            return;
        }
        try {
            unpackRuntimeOnly(context.getApplicationContext(), dir(context.getApplicationContext()));
        } catch (IOException ignored) {
        }
    }

    /** Lightweight suspend: prefers zero-su `awdld` ctl channel (kernel hot-suspend + persistent awdltun0); falls back to `su` script. */
    public static Result sleep(Context context) {
        if (AwdlPower.otherProcessActive(context)) {
            return deferredSleep(context.getFilesDir());
        }
        Result fast = tryCtlPower(context, "sleep");
        if (fast != null) {
            return fast;
        }
        // su 回退不常走，但走到时往往正是出问题的时候，逐行记下来。
        if (AwdlPower.otherProcessActive(context)) {
            return deferredSleep(context.getFilesDir());
        }
        return runRuntime("sleep", context, "sleep-su");
    }

    private static Result deferredSleep(File filesDir) {
        return new Result(SLEEP_DEFERRED_RC, Collections.emptyList(), StackState.read(filesDir),
                "radio in use");
    }

    /** Full interface teardown suspend (tears down wonder0 & awdltun0; used for 149 <-> 44 channel switch). */
    public static Result sleepFull(Context context) {
        Result fast = tryCtlPower(context, "sleep-full");
        if (fast != null) {
            return fast;
        }
        return runRuntime("sleep", context, "sleep-su");
    }

    /** A matching in-flight sleep also needs a wake, even while awdltun0 is still live. */
    public static boolean isDaemonSleeping(Context context) {
        if (context == null) {
            return false;
        }
        File stateFile = new File(context.getApplicationContext().getFilesDir(), POWER_STATE_FILE);
        if (!stateFile.isFile()) {
            return false;
        }
        return daemonSleeping(readPowerState(stateFile), new File(context.getFilesDir(), POWER_REQ_FILE));
    }

    static boolean daemonSleeping(String line, File requestFile) {
        if (line != null && line.startsWith("working ")) {
            String request = readPowerState(requestFile);
            return ("sleep " + parsePowerSeq(line)).equals(request);
        }
        return line != null && line.startsWith("sleeping ");
    }

    /** Age in ms since {@code awdld} last observed a live AWDL peer presence frame, or {@link Long#MAX_VALUE} if absent. */
    public static long lastDaemonPeerActivityAgeMs(Context context) {
        if (context == null) {
            return Long.MAX_VALUE;
        }
        File f = new File(context.getApplicationContext().getFilesDir(), "peer-activity");
        if (!f.isFile()) {
            return Long.MAX_VALUE;
        }
        String line = readPowerState(f);
        if (line == null || line.isEmpty()) {
            return Long.MAX_VALUE;
        }
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 1) {
            return Long.MAX_VALUE;
        }
        try {
            long ts = Long.parseLong(parts[0]);
            long age = System.currentTimeMillis() - ts;
            return age < 0 ? 0L : age;
        } catch (NumberFormatException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Lightweight resume: prefers zero-su `awdld` ctl channel; falls back to `su` script. */
    public static Result wake(Context context) {
        Result fast = tryCtlPower(context, "wake");
        if (fast != null) {
            return fast;
        }
        // cmd_wake 可能转进整套 cmd_boot（换驱动、开关 Wi-Fi），这一段必须在日志里看得见。
        return runRuntime("wake", context, "wake-su");
    }

    /**
     * Sends {@code sleep <seq>} or {@code wake <seq>} directly to the resident root {@code awdld}
     * daemon via {@code files/power-req} (avoiding repeated {@code su} forks on screen/BLE events).
     * Returns {@code null} if {@code awdld} is not running, never acknowledges, or reports failure,
     * so callers fall back to the {@code su} script. Once it has acknowledged, a timeout is a
     * failure ({@link #CTL_TIMEOUT_RC}) instead: the daemon's own script is still running then.
     */
    private static Result tryCtlPower(Context context, String verb) {
        File filesDir = context.getFilesDir();
        File stateFile = new File(filesDir, POWER_STATE_FILE);
        if (!stateFile.isFile()) {
            return null;
        }
        File reqFile = new File(filesDir, POWER_REQ_FILE);
        String seqStr;
        try {
            seqStr = publishPowerRequest(filesDir, reqFile, stateFile, verb);
        } catch (IOException e) {
            Log.w("OPAirDrop", "power-ctl| write failed: " + e.getMessage());
            return "sleep".equals(verb) ? deferredSleep(filesDir) : null;
        }
        return awaitPowerResult(filesDir, stateFile, reqFile, verb, seqStr);
    }

    // Serialize the sequence allocation and rename across PIDs, never the acknowledgement wait.
    private static synchronized String publishPowerRequest(File filesDir, File reqFile,
            File stateFile, String verb) throws IOException {
        File tmpFile = new File(filesDir, POWER_REQ_FILE + ".tmp");
        try (FileOutputStream lock = new FileOutputStream(new File(filesDir, "power.lock"), true);
                java.nio.channels.FileLock ignored = lock.getChannel().lock()) {
            // Stay above the daemon's high-water mark even after a wall-clock rollback.
            long floor = Math.max(lastPowerSeq(reqFile), lastPowerSeq(stateFile));
            POWER_SEQ.accumulateAndGet(floor, Math::max);
            String seqStr = Long.toString(POWER_SEQ.incrementAndGet());
            try (FileOutputStream out = new FileOutputStream(tmpFile)) {
                out.write((verb + " " + seqStr + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
            if (!tmpFile.renameTo(reqFile)) {
                throw new IOException("cannot publish " + reqFile);
            }
            return seqStr;
        }
    }

    private static Result awaitPowerResult(File filesDir, File stateFile, File reqFile,
            String verb, String seqStr) {
        String wantDone = ("sleep".equals(verb) || "sleep-full".equals(verb))
                ? ("sleeping " + seqStr) : ("awake " + seqStr);
        String working = "working " + seqStr;
        String failedPrefix = "failed " + seqStr;

        long startMs = android.os.SystemClock.elapsedRealtime();
        boolean acked = false;
        while (true) {
            long elapsed = android.os.SystemClock.elapsedRealtime() - startMs;
            String line = readPowerState(stateFile);
            if (line != null) {
                if ("sleep".equals(verb) && line.equals("awake " + seqStr)) {
                    return deferredSleep(filesDir);
                }
                if (line.equals(wantDone)) {
                    Log.i("OPAirDrop", "power-ctl| " + verb + " ok (" + elapsed + "ms, zero-su)");
                    return new Result(0, Collections.singletonList("CTL_POWER " + line),
                            StackState.read(filesDir), "");
                }
                if (line.equals(failedPrefix) || line.startsWith(failedPrefix + " ")) {
                    Log.w("OPAirDrop", "power-ctl| " + verb + " daemon failed (" + line + "), fallback su");
                    return null;
                }
                if (line.equals(working)) {
                    acked = true;
                }
            }
            if ("sleep".equals(verb) && lastPowerSeq(reqFile) > Long.parseLong(seqStr)) {
                return deferredSleep(filesDir);
            }
            if (!acked && elapsed >= POWER_ACK_MS) {
                Log.i("OPAirDrop", "power-ctl| " + verb + " no ack in " + elapsed + "ms, fallback su");
                return null;
            }
            if (elapsed >= POWER_DONE_MS) {
                // 走到这里一定已经 acked：awdld 接手了，它的 sleep-iface / wake-iface 还在跑。
                // 这时回退 su 会和它同时动 wonder0（两边一起 link_up），所以按失败交还给
                // AwdlPower，由它的退避决定什么时候再试。
                Log.w("OPAirDrop", "power-ctl| " + verb + " still running after " + elapsed
                        + "ms; not falling back to su while awdld owns it");
                return new Result(CTL_TIMEOUT_RC,
                        Collections.singletonList("CTL_POWER timeout " + verb + " " + seqStr),
                        StackState.read(filesDir),
                        L10n.fmt("awdld 处理 %s 超过 %d 秒", "awdld 處理 %s 超過 %d 秒", "awdld %s timed out after %ds", "awdld の %s 処理が %d 秒を超えました", "awdld %s 처리가 %d초를 초과했습니다", verb, POWER_DONE_MS / 1000L));
            }
            try {
                Thread.sleep(acked ? 40L : 25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /** {@code power-req} / {@code power-state} 文件里那一行的序号；文件不在或读不出时为 0。 */
    private static long lastPowerSeq(File file) {
        if (!file.isFile()) {
            return 0L;
        }
        return parsePowerSeq(readPowerState(file));
    }

    /**
     * 取 {@code "<动作> <序号> [原因…]"} 的第二个字段：{@code wake 12}、{@code awake 12}、
     * {@code failed 12 wake-iface rc=1} 都是 12。不是这个形状时为 0。
     */
    static long parsePowerSeq(String line) {
        if (line == null) {
            return 0L;
        }
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 2) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(parts[1]));
        } catch (NumberFormatException notASeq) {
            return 0L;
        }
    }

    private static String readPowerState(File stateFile) {
        try (FileInputStream in = new FileInputStream(stateFile)) {
            return read(in).trim();
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Result runRuntime(String action, Context context) {
        return runRuntime(action, context, null);
    }

    /** {@code logPrefix} 非空时逐行落日志，同 {@link #run}。 */
    private static Result runRuntime(String action, Context context, String logPrefix) {
        File local = dir(context);
        try {
            unpackRuntimeOnly(context, local);
        } catch (IOException ignored) {
            // Fall back to existing script/daemon in files/kernel if assets cannot unpack.
        }
        String d = local.getAbsolutePath();
        String cmd = "D=" + quote(d) + "\n"
                + legacyMigrateSnippet(false)
                + "chmod 755 \"$D/awdl-stack.sh\" \"$D/awdld\" 2>/dev/null || true\n"
                + "BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" " + action + "\n";
        // wake can delegate to boot, and heal-5g can swap drivers. Never kill either mid-swap.
        return exec(cmd, context, logPrefix, false, "sleep".equals(action) || "watch".equals(action));
    }

    /**
     * Runs one shell line through {@code su} and collects what it said.
     *
     * <p>When {@code logPrefix} is non-null, each output line is logged immediately as it arrives
     * so long bring-up/teardown runs preserve real per-step timestamps in diagnostic logs.
     */
    private static Result exec(String command, Context context, String logPrefix,
            boolean ownsBoot, boolean canKill) {
        List<String> lines = new ArrayList<>();
        Process process;
        try {
            process = new ProcessBuilder(Su.suBinary(), "-c", command).redirectErrorStream(true).start();
        } catch (IOException noSu) {
            Su.resetSuCache();
            return new Result(-1, lines, StackState.read(context.getFilesDir()),
                    L10n.fmt("没有 root：找不到 su（%s）", "沒有 root：找不到 su（%s）", "No Root: su not found (%s)", "Root なし：su が見つかりません（%s）", "Root 없음: su를 찾을 수 없음(%s)", noSu.getMessage()));
        }
        // Read line-by-line on a dedicated daemon thread so `waitFor` owns the deadline AND
        // every line gets its real arrival timestamp in Diagnostics.
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    synchronized (lines) {
                        lines.add(trimmed);
                    }
                    if (logPrefix != null) {
                        Log.i("OPAirDrop", logPrefix + "| " + trimmed);
                    }
                }
            } catch (IOException closed) {
                // Losing the pipe says nothing that the exit status will not also say.
            }
        }, "stack-output");
        reader.setDaemon(true);
        reader.start();
        boolean finished;
        try {
            finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reap(process, ownsBoot, canKill);
            return new Result(canKill ? -1 : STILL_RUNNING, snapshotLines(lines),
                    StackState.read(context.getFilesDir()),
                    L10n.tr("调用 su 被中断", "呼叫 su 被中斷", "su call was interrupted", "su の呼び出しが中断されました", "su 호출이 중단되었습니다"));
        }
        if (!finished) {
            reap(process, ownsBoot, canKill);
            return new Result(canKill ? CTL_TIMEOUT_RC : STILL_RUNNING, snapshotLines(lines),
                    StackState.read(context.getFilesDir()),
                    L10n.fmt("脚本等待超时（%d 秒）", "腳本等待逾時（%d 秒）", "Script wait timed out after %ds", "スクリプトの待機が %d 秒でタイムアウトしました", "스크립트 대기 시간 초과(%d초)", TIMEOUT_SECONDS));
        }
        try {
            reader.join(500L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        int code = process.exitValue();
        List<String> collected = snapshotLines(lines);
        String rootProblem = detectRootFailure(code, collected);
        if (!rootProblem.isEmpty()) {
            Su.resetSuCache();
            return new Result(code, collected, StackState.read(context.getFilesDir()), rootProblem);
        }
        return new Result(code, collected, StackState.read(context.getFilesDir()),
                detectStackBusy(code, collected));
    }

    // A runtime command may overlap boot. Only the boot caller can hand off its gate.
    static Thread reap(Process process, boolean ownsBoot, boolean canKill) {
        if (canKill) {
            process.destroyForcibly();
        }
        Thread waiter = new Thread(() -> {
            closePipe(process.getOutputStream());
            try {
                while (true) {
                    try {
                        process.waitFor();
                        break;
                    } catch (InterruptedException ignored) {
                        // This thread owns cleanup until the child exits.
                    }
                }
            } finally {
                if (ownsBoot) {
                    RUNNING.set(false);
                }
                closePipe(process.getInputStream());
                closePipe(process.getErrorStream());
            }
        }, "stack-reaper");
        waiter.setDaemon(true);
        waiter.start();
        return waiter;
    }

    private static void closePipe(Closeable pipe) {
        try {
            pipe.close();
        } catch (IOException ignored) {
            // destroyForcibly or the output reader may have closed it already.
        }
    }

    private static List<String> snapshotLines(List<String> lines) {
        synchronized (lines) {
            return new ArrayList<>(lines);
        }
    }

    /**
     * 区分「脚本已拿到 root 但在某一步失败」与「su 存在但未授权 / 临时 root 已失效」：
     * 脚本每个入口在校验 {@code id -u == 0} 后首行固定打印 {@code STACK_SCRIPT_BEGIN}；
     * 若退出非零且从未出现该标记，说明压根没进到 root 脚本，直接报错而不回退展示旧回执。
     */
    static String detectRootFailure(int code, List<String> lines) {
        if (code == 0) {
            return "";
        }
        for (String line : lines) {
            if ("STACK_SCRIPT_BEGIN".equals(line)) {
                return "";
            }
        }
        if (lines.isEmpty()) {
            return L10n.fmt(
                    "Root 授权未通过或已失效（exit=%d），请在 Root 管理器中授权或重新激活临时 Root",
                    "Root 授權未通過或已失效（exit=%d），請在 Root 管理器中授權或重新啟用臨時 Root",
                    "Root permission denied or expired (exit=%d). Grant access in your Root manager or re-activate temporary Root.",
                    "Root 権限が拒否されたか失効しました（exit=%d）。Root 管理アプリで許可するか一時 Root を再有効化してください。",
                    "Root 권한이 거부되었거나 만료되었습니다(exit=%d). Root 관리자에서 권한을 허용하거나 임시 Root를 다시 활성화하세요.",
                    code);
        }
        return L10n.fmt(
                "Root 授权未通过或已失效（exit=%d）：%s",
                "Root 授權未通過或已失效（exit=%d）：%s",
                "Root permission denied or expired (exit=%d): %s",
                "Root 権限が拒否されたか失効しました（exit=%d）：%s",
                "Root 권한이 거부되었거나 만료되었습니다(exit=%d): %s",
                code, lines.get(0));
    }

    /**
     * 脚本拿不到驱动栈锁时以 {@link #STACK_BUSY_RC} 退出，只打一行 {@code STACK_BUSY}，不写回执。
     * 这时页面若照旧展示回执，会把上一次的「已就绪」当成这一次的结果，所以要给一句话。
     */
    static String detectStackBusy(int code, List<String> lines) {
        if (code != STACK_BUSY_RC) {
            return "";
        }
        for (String line : lines) {
            if (line.startsWith("STACK_BUSY")) {
                return L10n.tr(
                        "另一个驱动操作（安装、卸载、休眠或唤醒）正在进行，请稍后再试",
                        "另一個驅動作業（安裝、卸載、休眠或喚醒）正在進行，請稍後再試",
                        "Another driver operation (install, uninstall, sleep, or wake) is in progress; please try again shortly",
                        "別のドライバ操作（インストール・削除・スリープ・起動）が進行中です。少し待ってからお試しください",
                        "다른 드라이버 작업(설치, 제거, 절전 또는 깨우기)이 진행 중입니다. 잠시 후 다시 시도하세요");
            }
        }
        return "";
    }

    /**
     * Builds the {@code su -c} shell snippet that runs {@code awdl-stack.sh <arguments>} directly
     * inside {@code payload} (the app-private {@code files/kernel} directory).
     */
    public static String command(String payload, String source, String arguments) {
        return command(payload, arguments);
    }

    public static String command(String payload, String arguments) {
        StringBuilder sb = new StringBuilder();
        sb.append("D=").append(quote(payload)).append("\n");
        sb.append("mkdir -p \"$D\" || exit 90\n");
        sb.append(legacyMigrateSnippet(true));
        sb.append("chmod 755 \"$D/awdl-stack.sh\" \"$D/wonder-ven\" \"$D/awdld\" || exit 92\n");
        sb.append("BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" ").append(arguments).append("\n");
        return sb.toString();
    }

    /** Shell snippet migrating legacy {@code /data/local/tmp/opairdrop/state} into {@code $D/state}. */
    private static String legacyMigrateSnippet(boolean cleanupLegacyPayload) {
        StringBuilder sb = new StringBuilder();
        sb.append("L=").append(quote(LEGACY_PAYLOAD)).append("\n");
        sb.append("if [ -d \"$L\" ] && [ \"$D\" != \"$L\" ]; then\n");
        sb.append("  if [ ! -d \"$D/state\" ] && [ -d \"$L/state\" ]; then\n");
        sb.append("    mkdir -p \"$D/state\" && cp -af \"$L/state\"/. \"$D/state\"/ 2>/dev/null || true\n");
        sb.append("  fi\n");
        if (cleanupLegacyPayload) {
            sb.append("  rm -rf \"$L/state\" \"$L/awdl-stack.sh\" \"$L/awdld\" \"$L/wonder-ven\" ")
                    .append("\"$L/SHA256SUMS\" \"$L/link-freq\" \"$L/qca_cld3_peach_v2.ko\" ")
                    .append("\"$L/mac80211.ko\" \"$L/opairshare_wonder_provider.ko\" \"$L/wonder.ko\" 2>/dev/null || true\n");
            sb.append("  rmdir \"$L\" 2>/dev/null || true\n");
        }
        sb.append("fi\n");
        return sb.toString();
    }

    /**
     * Writes every asset whose local copy does not already match the manifest.
     *
     * <p>Returns how many files were written, which is 0 on every launch after the first —
     * unpacking 38 MB on each start would be a visible delay for no benefit.
     */
    public static int unpack(Context context, File local) throws IOException {
        if (!local.isDirectory() && !local.mkdirs()) {
            throw new IOException("建不了目录 " + local.getAbsolutePath());
        }
        String manifestText;
        Map<String, String> entries;
        try {
            manifestText = read(context.getAssets().open(ASSETS + "/" + MANIFEST));
            entries = parseManifest(manifestText);
        } catch (IOException e) {
            throw describeUnpackError(MANIFEST, local, e);
        }
        int written = 0;
        for (Map.Entry<String, String> e : entries.entrySet()) {
            String name = e.getKey();
            String hash = e.getValue();
            File target = new File(local, name);
            if (target.isFile() && hash.equals(sha256(target))) {
                continue;
            }
            if (KoCrcSync.QCA_KO_NAME.equals(name)
                    && KoCrcSync.isCachedValidForBase(local, target, hash)) {
                continue;
            }
            if (KoCrcSync.QCA_KO_NAME.equals(name)) {
                KoCrcSync.clearMeta(local);
            }
            // 父目录归属本应用，先 unlink 可避免历史 root:root 属主文件导致 FileOutputStream EACCES。
            if (target.exists()) {
                target.delete();
            }
            try (InputStream in = context.getAssets().open(ASSETS + "/" + name);
                 FileOutputStream out = new FileOutputStream(target)) {
                copy(in, out);
            } catch (IOException io) {
                target.delete();
                throw describeUnpackError(name, local, io);
            }
            written++;
            if (name.equals("awdl-stack.sh") || name.equals("wonder-ven") || name.equals("awdld")) {
                target.setExecutable(true, false);
            }
        }
        // 所有载荷解包校验完成后，再同步落盘 SHA256SUMS，确保 files/kernel/SHA256SUMS 与当前 APK 载荷一致。
        File manifestFile = new File(local, MANIFEST);
        String wantManifestSha = sha256(manifestText.getBytes(StandardCharsets.UTF_8));
        if (!manifestFile.isFile() || !wantManifestSha.equals(sha256(manifestFile))) {
            if (manifestFile.exists()) {
                manifestFile.delete();
            }
            try (FileOutputStream out = new FileOutputStream(manifestFile)) {
                out.write(manifestText.getBytes(StandardCharsets.UTF_8));
            } catch (IOException io) {
                manifestFile.delete();
                throw describeUnpackError(MANIFEST, local, io);
            }
        }
        return written;
    }

    private static IOException describeUnpackError(String name, File local, IOException cause) {
        String msg = cause.getMessage();
        String type = cause.getClass().getSimpleName();
        long freeMb = local.getUsableSpace() / (1024L * 1024L);
        String detail = (msg == null || msg.trim().isEmpty())
                ? (name + " (" + type + ", free=" + freeMb + "MB)")
                : (name + ": " + msg + " (" + type + ", free=" + freeMb + "MB)");
        return new IOException(detail, cause);
    }

    /** Fast check/extract of userspace-only files (`awdld` + `awdl-stack.sh`, ~550 KB total) so
     * `wake()` never runs a stale daemon after an in-place APK update (`adb install -r`). */
    private static void unpackRuntimeOnly(Context context, File local) throws IOException {
        if (!local.isDirectory() && !local.mkdirs()) {
            return;
        }
        Map<String, String> entries = parseManifest(
                read(context.getAssets().open(ASSETS + "/" + MANIFEST)));
        for (Map.Entry<String, String> e : entries.entrySet()) {
            String name = e.getKey();
            String hash = e.getValue();
            if (!"awdld".equals(name) && !"awdl-stack.sh".equals(name)) {
                continue;
            }
            File target = new File(local, name);
            if (target.isFile() && hash.equals(sha256(target))) {
                continue;
            }
            // 父目录归属本应用，先 unlink 可避免历史 root:root 属主文件导致 FileOutputStream EACCES。
            if (target.exists()) {
                target.delete();
            }
            try (InputStream in = context.getAssets().open(ASSETS + "/" + name);
                 FileOutputStream out = new FileOutputStream(target)) {
                copy(in, out);
            }
            target.setExecutable(true, false);
        }
    }

    /** SHA-256 of raw bytes, lowercase hex, or empty on error. */
    static String sha256(byte[] data) {
        if (data == null) {
            return "";
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(data);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException unreadable) {
            return "";
        }
    }

    /** SHA-256 of APK's bundled {@code assets/kernel/SHA256SUMS}, or empty when unreadable. */
    static String bundledManifestSha256(Context context) {
        if (context == null) {
            return "";
        }
        try (InputStream in = context.getAssets().open(ASSETS + "/" + MANIFEST)) {
            return sha256(read(in).getBytes(StandardCharsets.UTF_8));
        } catch (IOException unreadable) {
            return "";
        }
    }

    /** SHA-256 of a file, lowercase hex, or empty when it cannot be read. */
    public static String sha256(File file) {
        try (FileInputStream in = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) > 0) {
                digest.update(buffer, 0, n);
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b & 0xff));
            }
            return hex.toString();
        } catch (IOException | NoSuchAlgorithmException unreadable) {
            return "";
        }
    }

    /**
     * A shell word for the name, without deciding what a name may contain.
     *
     * <p>It used to keep only {@code [A-Za-z0-9._-]} and delete the rest, which meant a phone
     * called {@code 青(Air)} reached the daemon as {@code Air} and one called {@code 青} reached
     * it as nothing at all — silently, because the argument was still well formed. The name
     * travels to the MIF of every presence frame, so a wrong one is not cosmetic.
     *
     * <p>Control characters go, and only those: the string is spliced into a multi-line
     * {@code su -c} command, where a newline would end the script and start a second one.
     */
    public static String quote(String name) {
        if (name == null) {
            return "''";
        }
        String cleaned = name.replaceAll("\\p{Cntrl}", "");
        return "'" + cleaned.replace("'", "'\\''") + "'";
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(stream, out);
            return out.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static void copy(InputStream in, java.io.OutputStream out) throws IOException {
        byte[] buffer = new byte[1 << 16];
        int n;
        while ((n = in.read(buffer)) > 0) {
            out.write(buffer, 0, n);
        }
    }
}
