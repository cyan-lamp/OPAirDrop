package com.oshare.airdrop.hook;

import com.oshare.airdrop.App;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * hans 限网豁免：接收前自检一条 ip6tables 规则，不在就补上（2026-12-01 重写）。
 *
 * <p># 它守的是什么
 *
 * <p>ColorOS 的 netd 会把「被认为是后台应用」的 uid 写进两张 BPF 表，{@code oplus_fw_OUTPUT}
 * 上挂的 {@code skfilter_*_hans} 据此丢包：
 *
 * <pre>
 *   157  app_hans_limit_map   限网名单 —— 丢所有包（sendto 返回 EPERM）
 *   132  app_tcp_fin_dro      丢 TCP FIN —— 连接关不干净
 * </pre>
 *
 * <p>132 那个的症状特别有迷惑性：**数据其实传到了，只是 FIN 发不出去**，所以应用侧看到的是
 * 传输到一半 `Software caused connection abort`。2026-12-01 23:41 那次隔空投送失败
 * （传到 43%、4.1 MiB、`closed=false`）就是它。
 *
 * <p># 为什么从「轮询删 key」改成「插 iptables 规则」
 *
 * <p>删 key 是治标：netd 写完我们再删，中间那个窗口就是丢包窗口。2026-11-29 的实测记录是
 * **摘除 1955 次仍然断流**，而且旧实现只管 157、没管 132，所以 132 里会一直留着我们的 uid。
 *
 * <p>现在这条规则插在 OUTPUT 链**第 1 位**，在 {@code fw_OUTPUT}（hans 的 DROP 挂在这里）
 * 之前就 RETURN。包根本没进 hans 的判定，两张表都不用管：
 *
 * <pre>
 *   -A OUTPUT -m owner --uid-owner &lt;uid&gt; -j RETURN
 *   -A OUTPUT -j fw_OUTPUT
 * </pre>
 *
 * <p>入站不需要额外规则：{@code -m owner} 只对出站包有效（owner 是 socket 的属性），
 * 我们的 ACK 走 OUTPUT，第 1 条 RETURN 已经把双向 TCP 保住。
 *
 * <p># 为什么必须写在应用里
 *
 * <p>`/data/adb/service.d` 的开机脚本在 APatch 上**从未被执行过**（2026-11-27 实测守护
 * 进程不在、pidfile 里是死 pid）。2026-12-01 23:40 又验证了一次：规则 15:50 插过，
 * 到 23:40 已经不在，`fw_OUTPUT` 直接生效、传输断在 43%。
 *
 * <p>写进服务里就没有这层不确定：服务一起来就自检，之后定时复核；规则被系统清掉后
 * 最迟一个周期就会补回。
 *
 * <p># 失败是静默的
 *
 * <p>没有 root（su 不可用）时这一层就等于不存在，但绝不抛、不挡任何功能——它只是兜底。
 */
public final class HansGuard {

    private static final String TAG = "OPAirDrop";

    /**
     * 复核周期已取消（2026-12-02 00:2x 用户要求）。
     *
     * <p>原来每 10 秒跑一次 `su -c ip6tables ...`，纯属浪费：规则一旦插上就会一直在，
     * 只有「系统重启」或「ColorOS 防火墙重置」才会丢，而这两种情况都发生在
     * **很长时间没有收发**之后。所以改成只在真正要用的时刻各写一次：
     * 接收前、发送前。
     *
     * <p>开机那一次交给 `/data/adb/service.d/99-opairdrop-netfix.sh`（它本来就是
     * 一次性执行、不常驻），应用这边不再自己起循环。
     */
    private static boolean started;

    /** 存「上次插规则时用的 uid」，用来在 uid 漂移后清掉旧规则。 */
    private static final String PREFS = "hans";
    private static final String KEY_UID = "rule_uid";
    private static Context app;

    private HansGuard() {
    }

    /**
     * 只记下 Context，供发送/接收前调用 {@link #ensure} 时做 uid 迁移判断。
     *
     * <p>**不再起任何循环**（2026-12-02 00:2x）。旧实现在这里 `postDelayed` 一个
     * 每 10 秒跑 `su -c ip6tables` 的任务，纯属浪费电：规则插上就在，只有系统重启
     * 或防火墙重置才会丢，而那两种情况都发生在长时间没有收发之后。
     */
    public static void start(Context context) {
        if (started) {
            return;
        }
        started = true;
        app = context == null ? null : context.getApplicationContext();
        Log.i(TAG, "hans guard: 已就绪，规则在服务启动、每次接收/发送前各写一次（不轮询）");
        // 启动时补一次。放后台线程：这里要起 su，不能在服务 onCreate 的主线程上卡住。
        Thread warm = new Thread(() -> ensure("服务启动"), "hans-start");
        warm.setDaemon(true);
        warm.start();
    }

    /**
     * uid 漂移时把上一条规则删掉。
     *
     * <p>重装应用会让 uid 变化（这台机见过 10409 与 10449）。规则里写的是**当时**的 uid，
     * 不清就会留一条指向旧 uid 的放行——而旧 uid 可能被系统重新分配给别的应用，
     * 那条规则就成了「替不相干的 App 开后门」。
     *
     * <p>除了安全，还有一层实际问题：留着旧规则会让人对着 `ip6tables -S` 数不明白
     * 到底哪条在起作用（2026-12-01 排查时就因此多绕了一圈）。
     *
     * @return 需要顺带执行的前置命令（可能为空串）
     */
    private static String migrateOldUid(int uid) {
        if (app == null) {
            return "";
        }
        int previous = app.getSharedPreferences(PREFS, 0).getInt(KEY_UID, uid);
        if (previous > 0 && previous != uid) {
            Log.i(TAG, "hans guard: uid 从 " + previous + " 变成 " + uid + "，清掉旧 uid 的放行规则");
            return " ip6tables -t filter -D oplus_fw_OUTPUT -m owner --uid-owner " + previous
                    + " -j RETURN 2>/dev/null;"
                    + " ip6tables -t filter -D OUTPUT -m owner --uid-owner " + previous
                    + " -j RETURN 2>/dev/null;";
        }
        return "";
    }

    /**
     * 自检并补插放行规则。**接收前应当直接调这个**，不要等定时器。
     *
     * <p># 规则插在哪
     *
     * <p>优先插在 {@code oplus_fw_OUTPUT} 的**第 1 条**——hans 的 DROP 就在这条链里，
     * 插在它前面只绕开它一个，包照常经过 {@code customize_OUTPUT}、{@code oem_out}、
     * {@code st_OUTPUT} 这些 ColorOS 自己的链。
     *
     * <p>2026-12-01 23:49 的教训：一开始按旧脚本的做法插在 **OUTPUT 第 1 条**，那会让
     * 我们的包**跳过后面所有链**（RETURN 不会恢复执行后续规则）。那次传输 1% 就
     * `Software caused connection abort`，而 hans 的 DROP 计数一个都没涨——说明断的不是
     * hans，是跳过链带来的副作用。所以现在只插到链内部，不改变其它链的处理顺序。
     *
     * <p>没有 {@code oplus_fw_OUTPUT}（别的 ROM）时才退回 OUTPUT 第 1 条：那种系统上
     * 本来也没有 hans 挂在那里，退回去至少不会更糟。
     *
     * @param why 触发原因，只进日志，便于对照真机时间线
     * @return true 表示规则在（本来就对，或这次插上了）
     */
    public static boolean ensure(String why) {
        int uid = Process.myUid();
        // 两条规则缺一不可，方向不同、匹配方式也不同：
        //   出站：hans 的 egress filter 挂在 oplus_fw_OUTPUT，按 uid 匹配；
        //   入站：ingress filter 挂在 oplus_fw_INPUT，而 **-m owner 对入站包无效**
        //         （owner 是 socket 的属性，入站包还没归属），只能按接口放行。
        //         awdltun0 是 AWDL 隧道，只承载隔空投送流量，放行它不影响别的应用。
        // 2026-12-02 00:0x 实测：只做入站之后 `RETURN 7834 pkts / 11M`，数据确实进来了。
        String target = migrateOldUid(uid)
                + " if ip6tables -t filter -S oplus_fw_INPUT >/dev/null 2>&1; then"
                + "   ip6tables -t filter -S oplus_fw_INPUT 2>/dev/null | grep -q -- '-i awdltun0 '"
                + "   || ip6tables -t filter -I oplus_fw_INPUT 1 -i awdltun0 -j RETURN 2>/dev/null;"
                + " fi;"
                + " if ip6tables -t filter -S oplus_fw_OUTPUT >/dev/null 2>&1; then CHAIN=oplus_fw_OUTPUT;"
                + " else CHAIN=OUTPUT; fi;"
                + " if ip6tables -t filter -S $CHAIN 2>/dev/null | grep -q -- '--uid-owner " + uid + " '; then"
                + "   echo PRESENT;"
                + " elif ip6tables -t filter -I $CHAIN 1 -m owner --uid-owner " + uid
                + " -j RETURN 2>/dev/null; then"
                + "   echo INSERTED:$CHAIN;"
                + " else echo FAILED; fi;"
                // 旧版本插在 OUTPUT 里的那条一并清掉，免得两条并存时又回到「跳过所有链」。
                + " ip6tables -t filter -D OUTPUT -m owner --uid-owner " + uid
                + " -j RETURN 2>/dev/null; true";
        try {
            java.lang.Process process = new ProcessBuilder("su", "-c", target)
                    .redirectErrorStream(true)
                    .start();
            String verdict = null;
            try (BufferedReader out = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = out.readLine()) != null) {
                    if (line.startsWith("PRESENT") || line.startsWith("INSERTED")
                            || line.equals("FAILED")) {
                        verdict = line;
                    }
                }
            }
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly();
                Log.i(TAG, "hans guard: su 超时（" + why + "）");
                return false;
            }
            process.destroy();
            if (app != null) {
                app.getSharedPreferences(PREFS, 0).edit().putInt(KEY_UID, uid).apply();
            }
            if (verdict != null && verdict.startsWith("INSERTED")) {
                // 这一行就是「规则曾经丢了」的证据，用户报断流时可以对着时间看。
                Log.i(TAG, "hans guard: 放行规则不在，已补插（" + why + "，uid=" + uid
                        + "，链=" + verdict.substring("INSERTED:".length()) + "）");
            } else if (verdict == null || verdict.equals("FAILED")) {
                Log.i(TAG, "hans guard: 补插失败（" + why + "），大概是没 root");
                return false;
            }
            return true;
        } catch (Throwable failed) {
            // 没 su / 进程起不来：这一层没有，静默。它只是兜底，不是功能前提。
            return false;
        }
    }

    private static String key(String low, String high) {
        return low + " " + high + " 0x00 0x00";
    }
}
