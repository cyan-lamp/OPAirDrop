package com.oshare.airdrop.net;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 跑一条外部命令（几乎总是 {@code su -c …}）并在限定时间内拿回它说了什么。
 *
 * <p># 为什么要有这一个类
 *
 * <p>2026-12-08 全盘审查前，应用里有 5 处各自手写的 {@code ProcessBuilder("su", …)}，
 * 其中 3 处（{@code HansGuard.ensure}、{@code RadioSession.readLiveStaMhz / isDown}）是
 * <b>先把输出读到 EOF、再调 {@code waitFor(timeout)}</b>。这样写超时永远走不到：su 卡在
 * 授权弹窗或脚本挂住时，读那一步就无限阻塞，后面的 {@code waitFor(5s)} 只对已经退出的
 * 进程生效。{@code DriverSetup.exec} 早在 2026-11 就因为同一个坑改成了「读线程 + waitFor
 * 掌钟」，这里把那套做法收成唯一实现，其它调用点不再各写一份。
 *
 * <p># 约定
 *
 * <ul>
 *   <li>输出在独立守护线程上读，{@code waitFor} 独占计时——超时就是超时，与输出多少无关。</li>
 *   <li>超时即 {@code destroyForcibly()}。会改系统状态、不能半路杀的长脚本（驱动装卸）不走
 *       这里，仍由 {@link DriverSetup} 自己管：那里超时<b>故意不杀</b>。</li>
 *   <li>不打日志、不碰 Android API：纯 JVM 可测（见 {@code SuTest}），日志由调用方按自己的
 *       语境写。</li>
 * </ul>
 */
public final class Su {

    /** 读完进程退出后残留输出的最长等待：管道里剩的通常是几十字节。 */
    private static final long DRAIN_GRACE_MS = 500;

    /** 常见临时 root / KSU / APatch / Magisk 的 su 绝对路径兜底（仅当 PATH 中找不到 su 时启用）。 */
    private static final String[] SU_FALLBACK_PATHS = {
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/vendor/bin/su",
    };

    private static volatile String cachedSuBin;

    private Su() {
    }

    /**
     * 解析当前环境可用的 {@code su} 路径：默认返回 {@code "su"}（走系统 PATH），
     * 仅在找不到时探测常见临时 root 路径并缓存，兼容非标准 PATH 的临时 root 环境。
     */
    public static String suBinary() {
        String cached = cachedSuBin;
        if (cached != null) {
            return cached;
        }
        String pathEnv = System.getenv("PATH");
        if (pathEnv != null) {
            for (String dir : pathEnv.split(":")) {
                if (dir.isEmpty()) {
                    continue;
                }
                java.io.File candidate = new java.io.File(dir, "su");
                if (candidate.exists()) {
                    cachedSuBin = "su";
                    return "su";
                }
            }
        }
        for (String fallback : SU_FALLBACK_PATHS) {
            java.io.File candidate = new java.io.File(fallback);
            if (candidate.exists()) {
                cachedSuBin = fallback;
                return fallback;
            }
        }
        return "su";
    }

    /** 清除缓存的 su 路径（如临时 root 重新挂载或重测授权时）。 */
    public static void resetSuCache() {
        cachedSuBin = null;
    }

    /** 一次执行的结果。 */
    public static final class Result {
        /** 进程是否起来了（找不到 {@code su} 时为 false）。 */
        public final boolean started;
        /** 是否超时被杀。 */
        public final boolean timedOut;
        /** 退出码；没起来或超时时为 -1。 */
        public final int exit;
        /** 收到的输出（按调用方要求可含 stderr），UTF-8 解码。 */
        public final String output;
        /** 没起来时的原因，否则为空串。 */
        public final String error;

        Result(boolean started, boolean timedOut, int exit, String output, String error) {
            this.started = started;
            this.timedOut = timedOut;
            this.exit = exit;
            this.output = output;
            this.error = error;
        }

        /** 起来了、按时退出、退出码 0。 */
        public boolean ok() {
            return started && !timedOut && exit == 0;
        }

        /** 第一行非空输出（去首尾空白）；没有则空串。 */
        public String firstLine() {
            for (String line : output.split("\n")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
            }
            return "";
        }
    }

    /** {@code su -c command}，stdout 与 stderr 合流。 */
    public static Result sh(String command, long timeoutMs) {
        return exec(timeoutMs, true, suBinary(), "-c", command);
    }

    /** {@code su -c command}，只收 stdout（stderr 照读照丢，免得管道写满卡住对方）。 */
    public static Result shStdout(String command, long timeoutMs) {
        return exec(timeoutMs, false, suBinary(), "-c", command);
    }

    /**
     * 跑任意 argv。
     *
     * @param timeoutMs  从进程起来开始算的总时限
     * @param withStderr true 则 stderr 并入 {@link Result#output}
     */
    public static Result exec(long timeoutMs, boolean withStderr, String... argv) {
        Process process;
        try {
            process = new ProcessBuilder(argv).redirectErrorStream(withStderr).start();
        } catch (IOException | RuntimeException failed) {
            return new Result(false, false, -1, "", String.valueOf(failed.getMessage()));
        }
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        Thread out = pump(process.getInputStream(), sink, "su-out");
        Thread err = withStderr ? null : pump(process.getErrorStream(), null, "su-err");
        try {
            if (!process.waitFor(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(true, true, -1, text(sink), "");
            }
            out.join(DRAIN_GRACE_MS);
            if (err != null) {
                err.join(DRAIN_GRACE_MS);
            }
            return new Result(true, false, process.exitValue(), text(sink), "");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new Result(true, true, -1, text(sink), "interrupted");
        } finally {
            // 已退出的进程上调用无害；它关掉三条管道，读线程随之结束。
            process.destroy();
        }
    }

    /** 起一条守护线程把流读空；{@code sink} 为 null 时只丢弃。 */
    private static Thread pump(InputStream stream, ByteArrayOutputStream sink, String name) {
        Thread reader = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream in = stream) {
                int n;
                while ((n = in.read(buffer)) > 0) {
                    if (sink != null) {
                        synchronized (sink) {
                            sink.write(buffer, 0, n);
                        }
                    }
                }
            } catch (IOException closed) {
                // 进程被杀或管道关闭：已收到的部分照样有效。
            }
        }, name);
        reader.setDaemon(true);
        reader.start();
        return reader;
    }

    private static String text(ByteArrayOutputStream sink) {
        synchronized (sink) {
            return new String(sink.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
