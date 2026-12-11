package com.oshare.airdrop;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全应用共享的命名后台线程池，替代各处零散的 {@code new Thread(...).start()}。
 *
 * <ul>
 *   <li>{@link #io()}：短时磁盘、设置、root 命令、IPC、UI 异步加载任务。</li>
 *   <li>{@link #net()}：并行网络探测、发送通道、连接清理等阻塞式 socket 任务。</li>
 * </ul>
 *
 * <p>所有工作线程均为 daemon，不阻止进程退出，并带统一前缀便于线程转储与日志排查。
 */
public final class AppExecutors {
    private static final ExecutorService IO =
            Executors.newCachedThreadPool(namedFactory("opairdrop-io", true));
    private static final ExecutorService NET =
            Executors.newCachedThreadPool(namedFactory("opairdrop-net", true));

    private AppExecutors() {}

    /** 通用 I/O、本地命令与轻量后台任务池。 */
    public static ExecutorService io() {
        return IO;
    }

    /** 并行网络请求、端口探测与传输任务池。 */
    public static ExecutorService net() {
        return NET;
    }

    /** 创建带递增编号的命名 {@link ThreadFactory}。 */
    public static ThreadFactory namedFactory(String prefix, boolean daemon) {
        AtomicInteger seq = new AtomicInteger(1);
        return runnable -> {
            Thread t = new Thread(runnable, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(daemon);
            return t;
        };
    }

    /** 创建单线程命名 {@link ThreadFactory}（名称固定，不追加序号）。 */
    public static ThreadFactory singleFactory(String name, boolean daemon) {
        return runnable -> {
            Thread t = new Thread(runnable, name);
            t.setDaemon(daemon);
            return t;
        };
    }
}
