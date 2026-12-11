package com.oshare.airdrop.net;

import com.oshare.airdrop.StackState;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Getting the kernel modules onto the phone and running the bring-up script.
 *
 * <p># What it does, in order
 *
 * <p>1. Unpacks {@code assets/kernel/} into the app's own {@code files/kernel/}, skipping any
 * file whose SHA-256 already matches the manifest. 2. Hands the directory to {@code su} with
 * one command that copies it to {@code /data/local/tmp/opairdrop} — only when the copy there
 * does not already match — and runs {@code awdl-stack.sh boot}. 3. Reads the receipt the script
 * publishes and returns it, already parsed.
 *
 * <p># Why two directories and not one
 *
 * <p>{@code insmod} from an app-private directory is denied by SELinux, so the modules have to
 * live somewhere the kernel will accept; {@code /data/local/tmp} is where the driver has been
 * loaded from all along. The app cannot write there (it is {@code shell}-owned), so the copy is
 * done by the same {@code su} that loads the modules. That is also why the two steps are not
 * separate calls: two {@code su} invocations would double the prompt and could leave the
 * payload half-copied with no receipt saying so.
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

    /**
     * The run that outlived its deadline, if any.
     *
     * <p>Only {@link #running()} reads it, and only to answer the question the flag alone cannot:
     * a timeout keeps {@link #RUNNING} up so that the next tap cannot stack a second {@code boot}
     * on a half-finished driver swap — but if that swap then finishes on its own, nothing is left
     * to lower the flag, and the page would say "还在装驱动" until the app restarted. This is the
     * handle that lets it notice.
     */
    private static volatile Process overran;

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
            return !target.equals(loaded);
        } catch (IOException ignored) {
            return true;
        }
    }

    private static String bundledKoFingerprint(Context context) {
        String cached = bundledKoFingerprint;
        if (cached != null) {
            return cached;
        }
        try {
            String manifest = read(context.getAssets().open(ASSETS + "/" + MANIFEST));
            String peach = null;
            String wonder = null;
            for (String line : manifest.split("\n")) {
                String trimmed = line.trim();
                int space = trimmed.indexOf(' ');
                if (space < 0) {
                    continue;
                }
                String hash = trimmed.substring(0, space);
                String name = trimmed.substring(space + 1).trim();
                if ("qca_cld3_peach_v2.ko".equals(name)) {
                    peach = hash;
                } else if ("wonder.ko".equals(name)) {
                    wonder = hash;
                }
            }
            if (peach != null && wonder != null) {
                cached = peach + ":" + wonder;
                bundledKoFingerprint = cached;
                return cached;
            }
        } catch (IOException ignored) {
        }
        return "";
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
                    "正在装驱动，这一次要先跑完");
        }
        boolean answered = false;
        try {
            // 临时 root 可能在冷启动后手动重新注入，每次装驱动前清除旧的 su 路径缓存重新探测。
            Su.resetSuCache();
            File local = dir(context);
            try {
                unpack(context, local);
            } catch (IOException e) {
                answered = true;
                return new Result(-1, new ArrayList<>(), StackState.read(context.getFilesDir()),
                        "解包失败：" + e.getMessage());
            }
            Result result = run("boot " + quote(name), context);
            answered = result.code() != STILL_RUNNING;
            if (result.code() == 0) {
                AwdlPower.onBooted();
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
        if (!RUNNING.get()) {
            return false;
        }
        Process late = overran;
        if (late != null && !late.isAlive()) {
            // 超时的那一轮其实已经结束了。放开闸门，让下一次 boot 走幂等那条路：
            // 它读的是脚本自己写的回执，比这里的任何猜测都准。
            overran = null;
            RUNNING.set(false);
            return false;
        }
        return true;
    }

    /**
     * Runs {@code awdl-stack.sh <arguments>} through {@code su} directly from the app-private
     * {@code files/kernel} directory (no duplicate copy into {@code /data/local/tmp}).
     */
    public static Result run(String arguments, Context context) {
        String runtimeDir = dir(context).getAbsolutePath();
        return exec(command(runtimeDir, runtimeDir, arguments), context);
    }

    /** Alias for {@link #running()} used by {@link AwdlPower} to avoid overlapping boot. */
    public static boolean busy() {
        return running();
    }

    public static Result watch(Context context) {
        return runRuntime("watch", context);
    }

    /** Lightweight suspend: tears down wonder0/opairsharerx0/awdld to release wakelocks. */
    public static Result sleep(Context context) {
        return runRuntime("sleep", context);
    }

    /** Lightweight resume: brings wonder0/opairsharerx0/awdld back in ~1 s without rmmod,
     * refreshing userspace `awdld` / `awdl-stack.sh` if the APK was updated via `install -r`. */
    public static Result wake(Context context) {
        return runRuntime("wake", context);
    }

    private static Result runRuntime(String action, Context context) {
        File local = dir(context);
        try {
            unpackRuntimeOnly(context, local);
        } catch (IOException ignored) {
            // Fall back to existing script/daemon in files/kernel if assets cannot unpack.
        }
        String d = local.getAbsolutePath();
        String cmd = "D=" + quote(d) + "\n"
                + "L=" + quote(LEGACY_PAYLOAD) + "\n"
                + "if [ ! -d \"$D/state\" ] && [ -d \"$L/state\" ]; then\n"
                + "  mkdir -p \"$D/state\" && cp -af \"$L/state\"/. \"$D/state\"/ 2>/dev/null || true\n"
                + "fi\n"
                + "chmod 755 \"$D/awdl-stack.sh\" \"$D/awdld\" 2>/dev/null || true\n"
                + "BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" " + action + "\n";
        return exec(cmd, context);
    }

    /**
     * Runs one shell line through {@code su} and collects what it said.
     *
     * <p>Split out of {@link #run} so that {@link #watch} can hand in a command without the
     * payload check; everything else about the call -- the reader thread, the deadline, the
     * refusal to kill a script that outlived it -- is the same for both.
     */
    private static Result exec(String command, Context context) {
        List<String> lines = new ArrayList<>();
        Process process;
        try {
            process = new ProcessBuilder(Su.suBinary(), "-c", command).redirectErrorStream(true).start();
        } catch (IOException noSu) {
            Su.resetSuCache();
            return new Result(-1, lines, StackState.read(context.getFilesDir()),
                    "没有 root：找不到 su（" + noSu.getMessage() + "）");
        }
        StringBuilder output = new StringBuilder();
        // Read on a thread of its own, and let `waitFor` own the clock.
        //
        // What used to be here read the pipe to EOF *before* calling `waitFor`, so the timeout
        // could only ever be reached by a script that had already exited: a hung boot was both
        // unbounded and silent. The deadline is time spent by the script, so it has to be
        // enforced by something that is not blocked on the script's output.
        Thread reader = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream in = process.getInputStream()) {
                int n;
                while ((n = in.read(buffer)) > 0) {
                    synchronized (output) {
                        output.append(new String(buffer, 0, n, StandardCharsets.UTF_8));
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
            process.destroy();
            return new Result(-1, lines, StackState.read(context.getFilesDir()),
                    "调用 su 被中断");
        }
        if (!finished) {
            // Deliberately not `destroy()`. `su` does not forward the signal to the shell it
            // started, so killing the wrapper would leave the driver swap half done and still
            // running as root -- the one outcome worse than waiting. The script publishes its
            // own receipt when it is done, so the honest answer is "not yet" and the app's next
            // tick reads the real one.
            if (RUNNING.get()) {
                // So that {@link #running()} can tell "the caller gave up waiting" from "the
                // script is still working": this reference is the only thing that knows.
                overran = process;
            }
            return new Result(STILL_RUNNING, drain(output, lines),
                    StackState.read(context.getFilesDir()),
                    "脚本 " + TIMEOUT_SECONDS + " 秒仍在运行");
        }
        // Only if it is ours. This line used to clear the field unconditionally, which was
        // harmless while `run` had one caller; with `watch` on the same path it is not: a guard
        // start finishing while a timed-out `boot` still owns the handle would drop it, and then
        // `running()` answers "yes" for as long as the app lives -- greying out both buttons on
        // the feature page with nothing running.
        if (overran == process) {
            overran = null;
        }
        int code = process.exitValue();
        drain(output, lines);
        String rootProblem = detectRootFailure(code, lines);
        if (!rootProblem.isEmpty()) {
            Su.resetSuCache();
            return new Result(code, lines, StackState.read(context.getFilesDir()), rootProblem);
        }
        return new Result(code, lines, StackState.read(context.getFilesDir()), "");
    }

    /**
     * 区分「脚本跑了但某一步失败」与「su 存在但未授权 / 临时 root 已失效」：
     * 后者脚本压根没跑起来，没有写回执；若直接返回空 problem，界面会回退显示旧回执，误导用户。
     */
    private static String detectRootFailure(int code, List<String> lines) {
        if (code == 0) {
            return "";
        }
        for (String line : lines) {
            if (line.startsWith("BOOT_RESULT ")
                    || line.startsWith("STOCK_DRIVERS_")
                    || line.startsWith("DRIVER_SWAP_")
                    || line.startsWith("PREFLIGHT_FAILED ")
                    || line.startsWith("WIFI_BEFORE=")
                    || line.startsWith("stack already")) {
                return "";
            }
        }
        if (lines.isEmpty()) {
            return "Root 授权未通过或已失效（exit=" + code + "），请在 Root 管理器中授权或重新激活临时 Root";
        }
        String first = lines.get(0);
        String lower = first.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("permission denied")
                || lower.contains("not allowed")
                || lower.contains("access denied")
                || lower.contains("denied")
                || lower.contains("inaccessible")
                || lower.contains("not found")
                || lower.contains("must run as root")
                || lower.startsWith("su:")) {
            return "Root 授权未通过或已失效（exit=" + code + "）：" + first;
        }
        return "";
    }

    /**
     * Appends what the reader thread has produced so far.
     *
     * <p>Guarded because it is called while that thread may still be running -- that is the whole
     * point of the timeout path. Whatever arrived late is not lost: it is appended to a buffer
     * nobody reads again, which is cheaper than a lock held across a blocking read.
     */
    private static List<String> drain(StringBuilder output, List<String> lines) {
        String text;
        synchronized (output) {
            text = output.toString();
        }
        for (String line : text.split("\n")) {
            if (!line.trim().isEmpty()) {
                lines.add(line.trim());
            }
        }
        return lines;
    }

    /**
     * The command handed to {@code su -c}.
     *
     * <p>Three parts: make the payload directory, refresh it only if the hashes say it is stale,
     * run the script. The refresh is conditional because the payload is 38 MB and {@code start}
     * may be pressed several times a session; it is a {@code sha256sum -c} of the manifest that
     * was copied along with the modules, so the answer is about the bytes on the device and not
     * about what this build believes it shipped.
     *
     * <p>{@code chmod 755} is repeated after every copy rather than once: {@code cp} from an
     * app directory produces 0600 files (the app's umask follows it), and a helper without the
     * execute bit fails with EACCES deep inside the script, where the message is about the
     * tap rather than about the file.
     */
    public static String command(String payload, String source, String arguments) {
        StringBuilder sb = new StringBuilder();
        sb.append("D=").append(quote(payload)).append("\n");
        sb.append("S=").append(quote(source)).append("\n");
        sb.append("L=").append(quote(LEGACY_PAYLOAD)).append("\n");
        sb.append("mkdir -p \"$D\" || exit 90\n");
        if (!payload.equals(source)) {
            sb.append("if ! (cd \"$D\" && sha256sum -c \"$S/").append(MANIFEST).append("\" >/dev/null 2>&1); then\n");
            sb.append("  cp -f \"$S\"/* \"$D\"/ || exit 91\n");
            sb.append("fi\n");
        } else {
            // 首次从旧目录 /data/local/tmp/opairdrop 迁入 App 私有目录时，顺手迁走 state 并清理旧运行载荷。
            sb.append("if [ -d \"$L\" ] && [ \"$D\" != \"$L\" ]; then\n");
            sb.append("  if [ ! -d \"$D/state\" ] && [ -d \"$L/state\" ]; then\n");
            sb.append("    mkdir -p \"$D/state\" && cp -af \"$L/state\"/. \"$D/state\"/ 2>/dev/null || true\n");
            sb.append("  fi\n");
            sb.append("  rm -rf \"$L/state\" \"$L/awdl-stack.sh\" \"$L/awdld\" \"$L/wonder-ven\" ")
                    .append("\"$L/SHA256SUMS\" \"$L/link-freq\" \"$L/qca_cld3_peach_v2.ko\" ")
                    .append("\"$L/mac80211.ko\" \"$L/opairshare_wonder_provider.ko\" \"$L/wonder.ko\" 2>/dev/null || true\n");
            sb.append("  rmdir \"$L\" 2>/dev/null || true\n");
            sb.append("fi\n");
        }
        sb.append("chmod 755 \"$D/awdl-stack.sh\" \"$D/wonder-ven\" \"$D/awdld\" || exit 92\n");
        sb.append("BASE=\"$D\" exec sh \"$D/awdl-stack.sh\" ").append(arguments).append("\n");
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
        String manifest = read(context.getAssets().open(ASSETS + "/" + MANIFEST));
        int written = 0;
        for (String line : manifest.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int space = trimmed.indexOf(' ');
            if (space < 0) {
                continue;
            }
            String hash = trimmed.substring(0, space);
            String name = trimmed.substring(space + 1).trim();
            if (name.isEmpty() || name.contains("/")) {
                // The manifest is ours, so a path here means it was tampered with or written
                // by a build that changed shape. Refusing is cheaper than explaining a traversal.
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
            written++;
            if (name.equals("awdl-stack.sh") || name.equals("wonder-ven") || name.equals("awdld")) {
                target.setExecutable(true, false);
            }
        }
        return written;
    }

    /** Fast check/extract of userspace-only files (`awdld` + `awdl-stack.sh`, ~550 KB total) so
     * `wake()` never runs a stale daemon after an in-place APK update (`adb install -r`). */
    private static void unpackRuntimeOnly(Context context, File local) throws IOException {
        if (!local.isDirectory() && !local.mkdirs()) {
            return;
        }
        String manifest = read(context.getAssets().open(ASSETS + "/" + MANIFEST));
        for (String line : manifest.split("\n")) {
            String trimmed = line.trim();
            int space = trimmed.indexOf(' ');
            if (space < 0) {
                continue;
            }
            String hash = trimmed.substring(0, space);
            String name = trimmed.substring(space + 1).trim();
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
