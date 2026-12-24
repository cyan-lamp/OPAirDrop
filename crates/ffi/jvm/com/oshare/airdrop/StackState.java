package com.oshare.airdrop;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * The bring-up receipt, as the app reads it.
 *
 * <p># What it is
 *
 * <p>{@code awdl-stack.sh boot} writes one line to {@code files/stack-state} on every exit,
 * including the ones that only produce a protocol number, and that line is the only thing the
 * app is allowed to show about the link. Three shapes:
 *
 * <pre>
 *   stack up boot=a1b2c3d4 iface=wonder0 freq=5745 ll=fe80::... wifi=0 daemon=28854 tun=up
 *   stack partial boot=a1b2c3d4 iface=wonder0 freq=5745 ll=fe80::... wifi=1 daemon=none tun=absent
 *   stack failed boot=a1b2c3d4 rc=16 stage=driver-swap detail=wonder.ko loaded but registered no wiphy
 * </pre>
 *
 * <p># Why the receipt names a boot
 *
 * <p>Because it outlives what it describes. {@code files/stack-state} is an ordinary file in
 * the app's data directory; nothing deletes it at shutdown. After a reboot it still says
 * {@code stack up ... daemon=28854}, and every word of that is about a phone state that no
 * longer exists — no modules, no {@code wonder0}, and a pid that belongs to nothing. Showing
 * it unchanged is the worst failure this screen can have: it says the opposite of the truth at
 * exactly the moment the person is looking at the phone wondering why nothing can see it.
 *
 * <p>{@code awdl-stack.sh} had already solved this for itself ({@code same_boot
 * "$STATE/stack-boot"}); the receipt simply did not carry the answer. Now it does, and the
 * comparison happens here, against {@code /proc/sys/kernel/random/boot_id} — world-readable,
 * so no {@code su} and no extra process to ask.
 *
 * <p>Neither side naming a boot is not a mismatch. This class is also compiled against a
 * desktop JDK for {@link StackCheck}, where {@code /proc} holds no such file; "I cannot tell
 * which boot this is" must not turn every receipt in the checks into a stale one. Nor is
 * {@code boot=unknown}, which is the script saying the same thing about itself.
 *
 * <p># Why it is parsed and not printed
 *
 * <p>Printing the line is tempting and wrong: it is English key=value written for a log, and
 * the two questions a person has — "is it working" and "if not, which step" — are both
 * answerable from it but neither is spelled in it. So the fields are pulled out and the
 * sentence is written here, in one place, where a check can drive every shape the script can
 * produce. The receipt itself still goes to the log verbatim; this class never rewrites it.
 *
 * <p># Why a failed receipt is not the same as no receipt
 *
 * <p>No file means the script never got that far — it was not run, or it was killed, or the
 * copy failed. A failure means it ran and stopped at a named step. Collapsing the two into
 * "something went wrong" throws away the only part that is actionable: {@code stage} and
 * {@code rc} say whether the phone lost its Wi-Fi driver ({@code driver-swap}) or never got to
 * the swap at all ({@code wifi}, {@code precondition}).
 *
 * <p>No Android type appears here on purpose: the JVM check compiles this class against a
 * desktop JDK and drives it with a scratch directory.
 */
public final class StackState {
    /** Where {@code boot_receipt} in {@code tools/awdl-stack.sh} publishes the line. */
    public static final String RECEIPT = "stack-state";

    /** The interface the tap creates. Spelled once; {@code awdl-stack.sh} uses the same word. */
    public static final String IFACE = "wonder0";

    /**
     * Where the kernel keeps this boot's id.
     *
     * <p>Mode 0444, so the app can read it without {@code su}. It is read on every {@link
     * #read} rather than cached: it is one small file, and a stale cache of "which boot is
     * this" would be the same mistake this class exists to prevent.
     */
    private static final String BOOT_ID = "/proc/sys/kernel/random/boot_id";

    /** Where the stack stands, as the receipt's second word says. */
    public enum Standing {
        /** Link up, daemon running, tunnel open — everything the receipt can promise. */
        UP,
        /** The link is up but something after it is not; {@link State#missing()} says what. */
        PARTIAL,
        /** The script stopped at a named step. {@link State#stage()} and {@link State#rc()}. */
        FAILED,
        /** A line this build does not recognise — an older or newer script. */
        UNKNOWN
    }

    private StackState() {}

    /** One receipt line, split into the things the page asks of it. */
    public static final class State {
        private final String line;
        private final Standing standing;
        private final String fields;
        private final String detail;
        private final boolean stale;

        private State(String line, Standing standing, String fields, String detail,
                String currentBoot) {
            this.line = line;
            this.standing = standing;
            this.fields = fields;
            this.detail = detail;
            // A mismatch is only claimed when both sides really name a boot. Three shapes
            // deliberately do not count as evidence of an older boot: this machine not naming
            // its own id (the JVM check has no /proc), and `boot=unknown`, which is the script
            // saying it could not read its id — a run that just succeeded must not be reported
            // as stale because of that. A receipt with no `boot=` field at all is the one shape
            // that *is* stale: it predates the field, so it cannot be about this boot.
            String receiptBoot = field("boot");
            this.stale = !currentBoot.isEmpty()
                    && !"unknown".equals(receiptBoot)
                    && !currentBoot.equalsIgnoreCase(receiptBoot);
        }

        /** The whole line, for the log. Empty when nothing was written. */
        public String line() {
            return line;
        }

        /** Whether anything was written at all. */
        public boolean present() {
            return !line.isEmpty();
        }

        /** Where the stack stands. */
        public Standing standing() {
            return standing;
        }

        /**
         * Whether the receipt promises everything it can, about this boot: link, daemon, tunnel.
         *
         * <p>Staleness is folded in on purpose. Every caller that asks this question is really
         * asking "is AWDL up now", and a receipt from the previous boot can only answer it by
         * lying: the modules it names were unloaded by the reboot.
         */
        public boolean up() {
            return standing == Standing.UP && !stale;
        }

        /**
         * Whether the receipt is about a boot that has ended.
         *
         * <p>True only when both sides name a boot and the names differ. A phone that is off the
         * stack after a reboot still holds the previous line, and every field in it — the pid
         * above all — describes something that no longer exists.
         */
        public boolean stale() {
            return stale;
        }

        /** The boot the receipt was written on, or empty when it does not say. */
        public String boot() {
            return field("boot");
        }

        /** {@code wonder0} or {@code absent}. */
        public String iface() {
            return field("iface");
        }

        /** Whether the interface exists, without asking whether it carries anything. */
        public boolean ifacePresent() {
            return IFACE.equals(iface());
        }

        /** The link's frequency in MHz, or 0 when the receipt does not name one. */
        public int freqMhz() {
            return number(field("freq"));
        }

        /** The link-local address the daemon advertises, or empty. */
        public String linkLocal() {
            return field("ll");
        }

        /** The daemon's pid, or 0 when the receipt says it did not start. */
        public int daemonPid() {
            return number(field("daemon"));
        }

        /** Whether the daemon has its tunnel ({@code tun=up}). */
        public boolean tunnelUp() {
            return "up".equals(field("tun"));
        }

        /**
         * Whether Wi-Fi is on, or null when the receipt could not read it.
         *
         * <p>Three answers, not two: {@code wifi=unknown} is the script saying it could not
         * tell, and folding that into "off" would let the page claim the phone is offline
         * while it is not.
         */
        public Boolean wifiOn() {
            String word = field("wifi");
            if ("1".equals(word)) {
                return Boolean.TRUE;
            }
            if ("0".equals(word)) {
                return Boolean.FALSE;
            }
            return null;
        }

        /** The step a failure stopped at: {@code wifi}, {@code precondition}, {@code driver-swap}. */
        public String stage() {
            return field("stage");
        }

        /** The script's exit code for a failure, or 0. */
        public int rc() {
            return number(field("rc"));
        }

        /** The script's own reason for a failure, in its words. */
        public String detail() {
            return detail;
        }

        /** What is missing after a partial success, as one of {@code link}, {@code daemon}, {@code tunnel}. */
        public String missing() {
            if (!ifacePresent()) {
                return "link";
            }
            if (daemonPid() == 0) {
                return "daemon";
            }
            if (!tunnelUp()) {
                return "tunnel";
            }
            return "";
        }

        /**
         * The state in one sentence, for the line under the switch.
         *
         * <p>Every sentence is either a quote of the receipt or a statement about the receipt —
         * never a guess about the radio. That is why "AWDL 已就绪" is not said when the receipt
         * only says {@code stack partial}: something is missing, and the page names it.
         */
        public String subtitle() {
            if (!present()) {
                return L10n.tr(
                        "还没有回执：驱动没有装过，或者脚本没有跑到写回执这一步",
                        "尚未收到回執：驅動尚未安裝，或腳本未執行到寫入回執的步驟",
                        "No receipt yet: driver not installed or setup script did not finish",
                        "応答なし：ドライバ未導入、またはスクリプトが応答書き込み前に終了しました",
                        "응답 없음: 드라이버가 설치되지 않았거나 스크립트가 완료되지 않았습니다");
            }
            if (stale) {
                // Two sentences, because "it worked last time" and "it failed last time" are
                // different news about this boot — and the same news about the next step.
                return standing == Standing.UP
                        ? L10n.tr(
                                "上次开机装好过，这次开机还没装",
                                "上次開機曾安裝成功，本次開機尚未安裝",
                                "Installed on previous boot; not installed since reboot",
                                "前回の起動時は導入済みでしたが、再起動後は未導入です",
                                "이전 부팅에서 설치되었으나 이번 부팅에서는 아직 설치되지 않았습니다")
                        : L10n.tr(
                                "回执是上次开机写的，这次开机还没装过",
                                "回執為上次開機寫入，本次開機尚未安裝",
                                "Receipt is from previous boot; not installed since reboot",
                                "前回の起動時の応答です。再起動後はまだ導入していません",
                                "이전 부팅의 응답입니다. 이번 부팅에서는 아직 설치하지 않았습니다");
            }
            switch (standing) {
                case UP:
                    return L10n.fmt(
                            "已就绪：AWDL 在 %s 上以 %d MHz 建链，守护进程与隧道都在",
                            "已就緒：AWDL 在 %s 上以 %d MHz 建鏈，守護行程與通道皆正常",
                            "Ready: AWDL link up on %s at %d MHz, daemon and tunnel active",
                            "準備完了：AWDL は %s（%d MHz）でリンク確立済み、デーモンとトンネル稼働中",
                            "준비 완료: AWDL이 %s(%d MHz)에서 연결되었으며 데몬과 터널이 실행 중입니다",
                            iface(), freqMhz());
                case PARTIAL:
                    return L10n.fmt(
                            "只成功了一半：%s（回执：%s）",
                            "僅成功一半：%s（回執：%s）",
                            "Partially up: %s (receipt: %s)",
                            "一部のみ起動：%s（応答：%s）",
                            "일부만 실행됨: %s(응답: %s)",
                            missingInWords(), line);
                case FAILED:
                    if ("preflight".equals(stage())) {
                        String reason = preflightSubtitle();
                        return L10n.fmt(
                                "没装成：%s%s",
                                "安裝失敗：%s%s",
                                "Install failed: %s%s",
                                "導入失敗：%s%s",
                                "설치 실패: %s%s",
                                reason,
                                rc() > 0 ? L10n.fmt("（rc=%d）", "（rc=%d）", " (rc=%d)", "（rc=%d）", "(rc=%d)", rc()) : "");
                    }
                    return L10n.fmt(
                            "没装成：%s（rc=%d）",
                            "安裝失敗：%s（rc=%d）",
                            "Install failed: %s (rc=%d)",
                            "導入失敗：%s（rc=%d）",
                            "설치 실패: %s(rc=%d)",
                            stageInWords(), rc());
                default:
                    return L10n.fmt(
                            "回执看不懂：「%s」",
                            "無法辨識回執：「%s」",
                            "Unrecognized receipt: \"%s\"",
                            "不明な応答：「%s」",
                            "알 수 없는 응답: \"%s\"",
                            line);
            }
        }

        /**
         * A short, human-readable failure or partial reason for the in-app floating notice pill.
         *
         * <p>Returns empty when the stack is up, stale, or absent (caller falls back to a generic
         * message when needed). Preflight failures parse the hardware/kernel details emitted by
         * {@code awdl-stack.sh} into direct localized reasons such as unsupported SoC or Wi-Fi chip.
         */
        public String notice() {
            if (!present() || stale || up()) {
                return "";
            }
            if (standing == Standing.PARTIAL) {
                switch (missing()) {
                    case "link":
                        return L10n.tr(
                                "AWDL 链路未建立",
                                "AWDL 連線未建立",
                                "AWDL link not established",
                                "AWDL リンクが確立されていません",
                                "AWDL 링크가 설정되지 않았습니다");
                    case "daemon":
                        return L10n.tr(
                                "AWDL 守护进程未启动",
                                "AWDL 守護行程未啟動",
                                "AWDL daemon not running",
                                "AWDL デーモンが起動していません",
                                "AWDL 데몬이 실행되지 않았습니다");
                    case "tunnel":
                        return L10n.tr(
                                "AWDL 隧道未建立",
                                "AWDL 通道未建立",
                                "AWDL tunnel not established",
                                "AWDL トンネルが確立されていません",
                                "AWDL 터널이 설정되지 않았습니다");
                    default:
                        return "";
                }
            }
            if (standing != Standing.FAILED) {
                return "";
            }
            int code = rc();
            String stage = stage();
            if ("preflight".equals(stage) || code == 20 || code == 21 || code == 22 || code == 24) {
                return preflightNotice();
            }
            switch (stage) {
                case "wifi":
                    return L10n.tr(
                            "Wi-Fi 状态切换失败",
                            "Wi-Fi 狀態切換失敗",
                            "Failed to toggle Wi-Fi state",
                            "Wi-Fi 状態の切り替えに失敗しました",
                            "Wi-Fi 상태 전환에 실패했습니다");
                case "precondition":
                    return L10n.tr(
                            "检测到残留驱动，请重启手机后再试",
                            "偵測到殘留驅動，請重新啟動手機後再試",
                            "Leftover driver detected; please reboot and try again",
                            "前回のドライバが残っています。再起動後にお試しください",
                            "이전 드라이버가 남아 있습니다. 재부팅 후 다시 시도하세요");
                case "driver-swap":
                    switch (code) {
                        case 10:
                            return L10n.tr(
                                    "卸载原厂 Wi-Fi 驱动失败",
                                    "卸載原廠 Wi-Fi 驅動失敗",
                                    "Failed to unload stock Wi-Fi driver",
                                    "純正 Wi-Fi ドライバのアンロードに失敗しました",
                                    "기본 Wi-Fi 드라이버 언로드에 실패했습니다");
                        case 11:
                        case 12:
                        case 13:
                        case 14:
                        case 15:
                            return L10n.tr(
                                    "加载 AWDL 驱动模块失败",
                                    "載入 AWDL 驅動模組失敗",
                                    "Failed to load AWDL driver modules",
                                    "AWDL ドライバモジュールの読み込みに失敗しました",
                                    "AWDL 드라이버 모듈 로드에 실패했습니다");
                        case 16:
                            return L10n.tr(
                                    "驱动加载后未注册出网卡",
                                    "驅動載入後未註冊網路卡",
                                    "Driver loaded but registered no network interface",
                                    "ドライバは読み込まれましたがインターフェースが登録されませんでした",
                                    "드라이버가 로드되었으나 네트워크 인터페이스가 등록되지 않았습니다");
                        case 18:
                            return L10n.tr(
                                    "卸载原厂驱动被系统或 Root 拒绝（权限受限）",
                                    "卸載原廠驅動被系統或 Root 拒絕（權限受限）",
                                    "Unloading stock driver denied by kernel or Root (EPERM)",
                                    "純正ドライバのアンロードがシステムまたは Root により拒否されました（権限不足）",
                                    "기본 드라이버 언로드가 시스템 또는 Root에 의해 거부됨(권한 제한)");
                        default:
                            return code > 0
                                    ? L10n.fmt(
                                            "换驱动失败（rc=%d）",
                                            "更換驅動失敗（rc=%d）",
                                            "Driver swap failed (rc=%d)",
                                            "ドライバ切替失敗（rc=%d）",
                                            "드라이버 교체 실패(rc=%d)",
                                            code)
                                    : L10n.tr(
                                            "换驱动失败",
                                            "更換驅動失敗",
                                            "Driver swap failed",
                                            "ドライバ切替失敗",
                                            "드라이버 교체 실패");
                    }
                default:
                    return "";
            }
        }

        private String preflightSubtitle() {
            switch (rc()) {
                case 20:
                    return L10n.tr(
                            "驱动文件缺失，请尝试重新安装应用",
                            "驅動檔案缺失，請嘗試重新安裝應用程式",
                            "Driver files missing; please reinstall the app",
                            "ドライバファイルが見つかりません。アプリを再インストールしてください",
                            "드라이버 파일이 없습니다. 앱을 다시 설치해 주세요");
                case 21:
                    return L10n.tr(
                            "暂不支持当前系统内核版本（KMI 不匹配）",
                            "暫不支援目前系統核心版本（KMI 不相符）",
                            "Unsupported kernel version (KMI mismatch)",
                            "現在のカーネルバージョンは未対応です（KMI 不一致）",
                            "현재 커널 버전은 지원되지 않습니다(KMI 불일치)");
                case 22:
                    return L10n.fmt(
                            "%s，目前仅支持骁龙 8 至尊版 + WCN7850/7851",
                            "%s，目前僅支援 Snapdragon 8 Elite + WCN7850/7851",
                            "%s; currently only Snapdragon 8 Elite + WCN7850/7851 is supported",
                            "%s（現在は Snapdragon 8 Elite + WCN7850/7851 のみ対応）",
                            "%s (현재 Snapdragon 8 Elite + WCN7850/7851만 지원)",
                            preflightNotice());
                case 24: {
                    String mods = extractConflictingModules(detail());
                    if (!mods.isEmpty()) {
                        return L10n.fmt(
                                "检测到冲突的 Root 模块（%s）挂载了同名 Wi-Fi/wonder 驱动，请先在 Root 管理器中禁用或卸载该模块并重启后再安装",
                                "偵測到衝突的 Root 模組（%s）掛載了同名 Wi-Fi/wonder 驅動，請先在 Root 管理器中停用或移除該模組並重啟後再安裝",
                                "Conflicting Root module (%s) mounts a competing Wi-Fi/wonder driver; disable or remove it in your Root manager, reboot, and retry",
                                "競合する Root モジュール（%s）が同名の Wi-Fi/wonder ドライバをマウントしています。Root マネージャーで無効化または削除して再起動後に再試行してください",
                                "충돌하는 Root 모듈(%s)이 동일한 Wi-Fi/wonder 드라이버를 마운트하고 있습니다. Root 관리자에서 비활성화 또는 제거 후 재부팅하여 다시 시도하세요",
                                mods);
                    }
                    return L10n.tr(
                            "检测到冲突的 Root 模块挂载了同名 Wi-Fi/wonder 驱动，请先在 Root 管理器中禁用或卸载并重启后再安装",
                            "偵測到衝突的 Root 模組掛載了同名 Wi-Fi/wonder 驅動，請先在 Root 管理器中停用或移除並重啟後再安裝",
                            "A conflicting Root module mounts a competing Wi-Fi/wonder driver; disable or remove it, reboot, and retry",
                            "競合する Root モジュールが同名の Wi-Fi/wonder ドライバをマウントしています。無効化または削除して再起動後に再試行してください",
                            "충돌하는 Root 모듈이 동일한 Wi-Fi/wonder 드라이버를 마운트하고 있습니다. 비활성화 또는 제거 후 재부팅하여 다시 시도하세요");
                }
                default:
                    return stageInWords();
            }
        }

        private String preflightNotice() {
            switch (rc()) {
                case 20:
                    return L10n.tr(
                            "驱动文件缺失，请重新安装应用",
                            "驅動檔案缺失，請重新安裝應用程式",
                            "Driver files missing; please reinstall the app",
                            "ドライバファイルが見つかりません。アプリを再インストールしてください",
                            "드라이버 파일이 없습니다. 앱을 다시 설치해 주세요");
                case 21:
                    return L10n.tr(
                            "暂不支持当前系统内核版本",
                            "暫不支援目前系統核心版本",
                            "Unsupported system kernel version",
                            "現在のカーネルバージョンは未対応です",
                            "현재 시스템 커널 버전은 지원되지 않습니다");
                case 22:
                    return unsupportedHardwareNotice(detail());
                case 24: {
                    String mods = extractConflictingModules(detail());
                    if (!mods.isEmpty()) {
                        return L10n.fmt(
                                "检测到冲突 Root 模块（%s），请先禁用并重启",
                                "偵測到衝突 Root 模組（%s），請先停用並重啟",
                                "Conflicting Root module (%s) detected; disable and reboot first",
                                "競合する Root モジュール（%s）を検出。無効化して再起動してください",
                                "충돌하는 Root 모듈(%s) 감지됨. 비활성화 후 재부팅하세요",
                                mods);
                    }
                    return L10n.tr(
                            "检测到冲突 Root 模块，请先禁用并重启",
                            "偵測到衝突 Root 模組，請先停用並重啟",
                            "Conflicting Root module detected; disable and reboot first",
                            "競合する Root モジュールを検出。無効化して再起動してください",
                            "충돌하는 Root 모듈 감지됨. 비활성화 후 재부팅하세요");
                }
                default:
                    return L10n.tr(
                            "安装前预检未通过",
                            "安裝前預檢未通過",
                            "Pre-install check failed",
                            "導入前チェックに失敗しました",
                            "설치 전 사전 검사에 실패했습니다");
            }
        }

        private static String unsupportedHardwareNotice(String detail) {
            if (detail == null || detail.isEmpty()) {
                return L10n.tr(
                        "暂不支持当前设备平台或 Wi-Fi 芯片",
                        "暫不支援目前裝置平台或 Wi-Fi 晶片",
                        "Unsupported device platform or Wi-Fi chip",
                        "この端末のプラットフォームまたは Wi-Fi チップは未対応です",
                        "현재 기기 플랫폼 또는 Wi-Fi 칩은 지원되지 않습니다");
            }
            String lower = detail.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("unsupported platform")) {
                String plat = extractPlatform(detail);
                String friendly = friendlyPlatform(plat);
                if (!friendly.isEmpty()) {
                    return L10n.fmt(
                            "暂不支持该设备处理器（%s）",
                            "暫不支援此裝置處理器（%s）",
                            "Unsupported device processor (%s)",
                            "この端末のプロセッサは未対応です（%s）",
                            "지원되지 않는 프로세서입니다(%s)",
                            friendly);
                }
                if (!plat.isEmpty()) {
                    return L10n.fmt(
                            "暂不支持该设备处理器（%s）",
                            "暫不支援此裝置處理器（%s）",
                            "Unsupported device processor (%s)",
                            "この端末のプロセッサは未対応です（%s）",
                            "지원되지 않는 프로세서입니다(%s)",
                            plat);
                }
                return L10n.tr(
                        "暂不支持该设备处理器",
                        "暫不支援此裝置處理器",
                        "Unsupported device processor",
                        "この端末のプロセッサは未対応です",
                        "지원되지 않는 기기 프로세서입니다");
            }
            if (lower.contains("unsupported wi-fi chip") || lower.contains("unsupported wi-fi driver")) {
                String chip = identifyWifiChip(detail);
                if (!chip.isEmpty()) {
                    return L10n.fmt(
                            "暂不支持%s Wi-Fi 芯片",
                            "暫不支援 %s Wi-Fi 晶片",
                            "Unsupported %s Wi-Fi chip",
                            "%s Wi-Fi チップは未対応です",
                            "%s Wi-Fi 칩은 지원되지 않습니다",
                            chip);
                }
                String rawPci = extractWifiPciId(detail);
                if (!rawPci.isEmpty()) {
                    return L10n.fmt(
                            "暂不支持当前 Wi-Fi 芯片（%s）",
                            "暫不支援目前 Wi-Fi 晶片（%s）",
                            "Unsupported Wi-Fi chip (%s)",
                            "現在の Wi-Fi チップは未対応です（%s）",
                            "현재 Wi-Fi 칩은 지원되지 않습니다(%s)",
                            rawPci);
                }
                String loaded = extractDetailField(detail, "loaded");
                if (!loaded.isEmpty() && !"none".equalsIgnoreCase(loaded)) {
                    return L10n.fmt(
                            "暂不支持当前 Wi-Fi 驱动（%s）",
                            "暫不支援目前 Wi-Fi 驅動（%s）",
                            "Unsupported Wi-Fi driver (%s)",
                            "現在の Wi-Fi ドライバは未対応です（%s）",
                            "현재 Wi-Fi 드라이버는 지원되지 않습니다(%s)",
                            loaded);
                }
                return L10n.tr(
                        "暂不支持当前 Wi-Fi 芯片",
                        "暫不支援目前 Wi-Fi 晶片",
                        "Unsupported Wi-Fi chip",
                        "現在の Wi-Fi チップは未対応です",
                        "현재 Wi-Fi 칩은 지원되지 않습니다");
            }
            return L10n.tr(
                    "暂不支持当前设备平台或 Wi-Fi 芯片",
                    "暫不支援目前裝置平台或 Wi-Fi 晶片",
                    "Unsupported device platform or Wi-Fi chip",
                    "この端末のプラットフォームまたは Wi-Fi チップは未対応です",
                    "현재 기기 플랫폼 또는 Wi-Fi 칩은 지원되지 않습니다");
        }

        private static String extractPlatform(String detail) {
            String prefix = "unsupported platform:";
            int idx = detail.toLowerCase(java.util.Locale.ROOT).indexOf(prefix);
            if (idx < 0) {
                return "";
            }
            String rest = detail.substring(idx + prefix.length()).trim();
            int end = 0;
            while (end < rest.length() && !Character.isWhitespace(rest.charAt(end))
                    && rest.charAt(end) != '(') {
                end++;
            }
            return rest.substring(0, end).trim();
        }

        private static String friendlyPlatform(String plat) {
            if (plat == null || plat.isEmpty()) {
                return "";
            }
            String snap = L10n.tr("骁龙", "Snapdragon", "Snapdragon", "Snapdragon", "Snapdragon");
            String dim = L10n.tr("天玑", "天璣", "Dimensity", "Dimensity", "Dimensity");
            switch (plat.toLowerCase(java.util.Locale.ROOT)) {
                case "pineapple":
                    return snap + " 8 Gen 3";
                case "kalama":
                    return snap + " 8 Gen 2";
                case "taro":
                    return snap + " 8 Gen 1";
                case "lahaina":
                    return snap + " 888";
                case "kona":
                    return snap + " 865";
                case "cliffs":
                    return snap + " 8s Gen 3";
                case "tuna":
                    return snap + " 8s Gen 4";
                case "crow":
                    return snap + " 7 Gen 3";
                case "mt6991":
                    return dim + " 9400";
                case "mt6989":
                    return dim + " 9300";
                case "mt6985":
                    return dim + " 9200";
                case "mt6983":
                    return dim + " 9000";
                case "mt6899":
                    return dim + " 8400";
                case "mt6897":
                    return dim + " 8300";
                default:
                    return "";
            }
        }

        private static String identifyWifiChip(String detail) {
            String pciId = extractWifiPciId(detail);
            String mapped = friendlyWifiPci(pciId);
            if (!mapped.isEmpty()) {
                return mapped;
            }
            String qcom = L10n.tr("高通", "高通", "Qualcomm", "Qualcomm", "Qualcomm");
            String loaded = extractDetailField(detail, "loaded").toLowerCase(java.util.Locale.ROOT);
            if (loaded.contains("qca_cld3_kiwi_v2")) {
                return qcom + " WCN7850/7851";
            }
            if (loaded.equals("qca_cld3_kiwi") || loaded.contains("qca_cld3_kiwi,")
                    || loaded.endsWith(",qca_cld3_kiwi")) {
                return qcom + " WCN7850/7851 (v1)";
            }
            if (loaded.contains("qca_cld3_qca6490") || loaded.contains("qca_cld3_hsp")) {
                return qcom + " WCN6855";
            }
            if (loaded.contains("qca_cld3_qca6750")) {
                return qcom + " WCN6750";
            }
            return "";
        }

        private static String friendlyWifiPci(String pciId) {
            if (pciId == null || pciId.isEmpty()) {
                return "";
            }
            String qcom = L10n.tr("高通", "高通", "Qualcomm", "Qualcomm", "Qualcomm");
            String id = pciId.toLowerCase(java.util.Locale.ROOT);
            switch (id) {
                case "17cb:1107":
                    return qcom + " WCN7850/7851";
                case "17cb:110c":
                    return qcom + " WCN7850/7851 (v1)";
                case "17cb:1103":
                    return qcom + " WCN6855";
                case "17cb:1101":
                    return qcom + " WCN6850";
                case "17cb:1104":
                    return qcom + " WCN6750";
                default:
                    if (id.startsWith("14c3:")) {
                        return L10n.tr("联发科", "聯發科", "MediaTek", "MediaTek", "MediaTek");
                    }
                    if (id.startsWith("14e4:")) {
                        return L10n.tr("博通", "博通", "Broadcom", "Broadcom", "Broadcom");
                    }
                    return "";
            }
        }

        private static String extractWifiPciId(String detail) {
            String pci = extractDetailField(detail, "pci");
            if (pci.isEmpty() || "none".equalsIgnoreCase(pci)) {
                return "";
            }
            String fallback = "";
            String[] items = pci.split(",");
            for (String raw : items) {
                String item = raw.trim();
                if (item.isEmpty()) {
                    continue;
                }
                String cls = "";
                int paren = item.indexOf('(');
                String id = item;
                if (paren >= 0) {
                    id = item.substring(0, paren).trim();
                    int close = item.indexOf(')', paren);
                    cls = (close > paren ? item.substring(paren + 1, close) : item.substring(paren + 1))
                            .trim().toLowerCase(java.util.Locale.ROOT);
                }
                // 0x06xxxx are PCIe root ports / bridges, never Wi-Fi endpoints.
                if (cls.startsWith("06") || cls.startsWith("0x06")) {
                    continue;
                }
                if (cls.startsWith("02") || cls.startsWith("0x02")) {
                    return id.toLowerCase(java.util.Locale.ROOT);
                }
                if (fallback.isEmpty()) {
                    fallback = id.toLowerCase(java.util.Locale.ROOT);
                }
            }
            return fallback;
        }

        private static String extractConflictingModules(String detail) {
            if (detail == null || detail.isEmpty()) {
                return "";
            }
            String prefix = "conflicting root module:";
            int at = detail.toLowerCase(java.util.Locale.ROOT).indexOf(prefix);
            if (at < 0) {
                return "";
            }
            String rest = detail.substring(at + prefix.length()).trim();
            int paren = rest.indexOf('(');
            if (paren >= 0) {
                rest = rest.substring(0, paren).trim();
            }
            return rest;
        }

        private static String extractDetailField(String detail, String key) {
            String needle = key + "=";
            int at = detail.indexOf(needle);
            if (at < 0) {
                return "";
            }
            int start = at + needle.length();
            int end = start;
            int depth = 0;
            while (end < detail.length()) {
                char c = detail.charAt(end);
                if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    if (depth == 0) {
                        break;
                    }
                    depth--;
                } else if (c == ';' || Character.isWhitespace(c)) {
                    break;
                }
                end++;
            }
            return detail.substring(start, end).trim();
        }

        /** Whether the row should be drawn as a failure. */
        public boolean failed() {
            return standing == Standing.FAILED;
        }

        /**
         * The step a failure stopped at, in a person's words, with the code explained where the
         * code is specific.
         *
         * <p>The codes are {@code load_stack}'s, and the two that recur have causes worth naming
         * rather than numbering: {@code 16} is the load that succeeds and registers nothing
         * (usually -12 for memory when the HAL is already down, or -12 for the HAL when it is
         * not), and {@code 10} is the one that leaves the phone without Wi-Fi if forced.
         */
        public String stageInWords() {
            String stage = stage();
            if (stage.isEmpty()) {
                return L10n.tr("原因没有写", "未記錄原因", "reason not recorded", "理由不明", "사유가 기록되지 않음");
            }
            switch (stage) {
                case "preflight":
                    return L10n.tr(
                            "安装前预检未通过",
                            "安裝前預檢未通過",
                            "Pre-install check failed",
                            "導入前チェックに失敗",
                            "설치 전 사전 검사 실패")
                            + codeInWords()
                            + (detail().isEmpty() ? "" : L10n.tr("：", "：", ": ", "：", ": ") + detailInWords());
                case "wifi":
                    return L10n.tr(
                            "Wi-Fi 这一步没过",
                            "Wi-Fi 步驟失敗",
                            "Wi-Fi step failed",
                            "Wi-Fi ステップで失敗",
                            "Wi-Fi 단계 실패")
                            + (detail().isEmpty() ? "" : L10n.tr("：", "：", ": ", "：", ": ") + detailInWords());
                case "precondition":
                    return L10n.tr(
                            "这个 boot 里还有我们的模块在跑，但没有本轮标记，为安全停手",
                            "本次開機仍有本應用模組在執行，但缺少本輪標記，為安全起見已停止",
                            "Modules from this app are still loaded in this boot without a session marker; stopped for safety",
                            "この起動で本アプリのモジュールが残存しているため安全のため中止しました",
                            "현재 부팅에 모듈이 남아 있어 안전을 위해 중단했습니다");
                case "driver-swap":
                    return L10n.tr("换驱动失败", "更換驅動失敗", "Driver swap failed", "ドライバ切替に失敗", "드라이버 교체 실패")
                            + codeInWords();
                default:
                    return L10n.fmt(
                            "停在 %s 这一步",
                            "停在 %s 步驟",
                            "Stopped at stage %s",
                            "%s ステップで停止",
                            "%s 단계에서 중단됨",
                            stage) + codeInWords();
            }
        }

        private String missingInWords() {
            switch (missing()) {
                case "link":
                    return L10n.fmt(
                            "%s 不存在，链路没建起来",
                            "%s 不存在，連線未建立",
                            "%s is absent; link did not come up",
                            "%s が存在せず、リンクを確立できませんでした",
                            "%s이(가) 없어 링크가 설정되지 않았습니다",
                            IFACE);
                case "daemon":
                    return L10n.tr(
                            "链路起来了，但守护进程没起",
                            "連線已建立，但守護行程未啟動",
                            "Link is up, but daemon did not start",
                            "リンクは確立しましたが、デーモンが起動していません",
                            "링크는 설정되었으나 데몬이 시작되지 않았습니다");
                case "tunnel":
                    return L10n.tr(
                            "守护进程起了，但没有隧道",
                            "守護行程已啟動，但通道未建立",
                            "Daemon is running, but tunnel is missing",
                            "デーモンは起動していますが、トンネルがありません",
                            "데몬은 실행 중이나 터널이 없습니다");
                default:
                    return L10n.tr(
                            "回执自称成功却缺东西",
                            "回執回報成功但缺少元件",
                            "Receipt reported partial status with missing component",
                            "応答は一部成功を示していますが要素が不足しています",
                            "응답은 부분 성공이나 구성 요소가 누락되었습니다");
            }
        }

        private String codeInWords() {
            switch (rc()) {
                case 10:
                    return L10n.tr(
                            "（rc=10：卸不掉原厂 qca 驱动）",
                            "（rc=10：無法卸載原廠 qca 驅動）",
                            " (rc=10: could not unload stock qca driver)",
                            "（rc=10：純正 qca ドライバをアンロードできません）",
                            "(rc=10: 기본 qca 드라이버 언로드 불가)");
                case 11:
                    return L10n.tr(
                            "（rc=11：装不上 opairshare_wonder_provider.ko）",
                            "（rc=11：無法載入 opairshare_wonder_provider.ko）",
                            " (rc=11: failed to load opairshare_wonder_provider.ko)",
                            "（rc=11：opairshare_wonder_provider.ko の読み込みに失敗）",
                            "(rc=11: opairshare_wonder_provider.ko 로드 실패)");
                case 12:
                    return L10n.tr(
                            "（rc=12：装不上打过补丁的 qca_cld3_kiwi_v2.ko）",
                            "（rc=12：無法載入修補版 qca_cld3_kiwi_v2.ko）",
                            " (rc=12: failed to load patched qca_cld3_kiwi_v2.ko)",
                            "（rc=12：パッチ済み qca_cld3_kiwi_v2.ko の読み込みに失敗）",
                            "(rc=12: 패치된 qca_cld3_kiwi_v2.ko 로드 실패)");
                case 13:
                    return L10n.tr(
                            "（rc=13：卸不掉原厂 mac80211）",
                            "（rc=13：無法卸載原廠 mac80211）",
                            " (rc=13: could not unload stock mac80211)",
                            "（rc=13：純正 mac80211 をアンロードできません）",
                            "(rc=13: 기본 mac80211 언로드 불가)");
                case 14:
                    return L10n.tr(
                            "（rc=14：装不上打过补丁的 mac80211.ko）",
                            "（rc=14：無法載入修補版 mac80211.ko）",
                            " (rc=14: failed to load patched mac80211.ko)",
                            "（rc=14：パッチ済み mac80211.ko の読み込みに失敗）",
                            "(rc=14: 패치된 mac80211.ko 로드 실패)");
                case 15:
                    return L10n.tr(
                            "（rc=15：insmod wonder.ko 失败）",
                            "（rc=15：insmod wonder.ko 失敗）",
                            " (rc=15: insmod wonder.ko failed)",
                            "（rc=15：insmod wonder.ko に失敗）",
                            "(rc=15: insmod wonder.ko 실패)");
                case 16:
                    return L10n.tr(
                            "（rc=16：wonder.ko 装上了但没注册出 wiphy，多半是 -12：HAL 没停干净或内存不够）",
                            "（rc=16：wonder.ko 已載入但未註冊 wiphy，多半是 -12：HAL 未完全停止或記憶體不足）",
                            " (rc=16: wonder.ko loaded but registered no wiphy; likely -12: HAL still running or low memory)",
                            "（rc=16：wonder.ko は読み込み済みですが wiphy 未登録。HAL 未停止またはメモリ不足の可能性があります）",
                            "(rc=16: wonder.ko가 로드되었으나 wiphy가 등록되지 않음. HAL 미종료 또는 메모리 부족 가능성)");
                case 18:
                    return L10n.tr(
                            "（rc=18：rmmod 被拒绝 Operation not permitted，请检查 Root 完整授权与 Capabilities，并排查限制模块装卸的安全或隐藏模块）",
                            "（rc=18：rmmod 被拒絕 Operation not permitted，請檢查 Root 完整授權與 Capabilities，並排查限制模組裝卸的安全或隱藏模組）",
                            " (rc=18: rmmod denied with Operation not permitted; check full Root capabilities and security/hide modules restricting module unloading)",
                            "（rc=18：rmmod が Operation not permitted で拒否されました。Root の完全権限とモジュール制限を行うセキュリティ/隠蔽モジュールを確認してください）",
                            "(rc=18: rmmod가 Operation not permitted로 거부됨. Root 전체 권한 및 모듈 언로드를 제한하는 보안/숨김 모듈을 확인하세요)");
                case 20:
                    return L10n.tr(
                            "（rc=20：缺少驱动模块文件，请尝试重新安装应用）",
                            "（rc=20：缺少驅動模組檔案，請嘗試重新安裝應用程式）",
                            " (rc=20: missing driver modules; please reinstall the app)",
                            "（rc=20：ドライバモジュール不足。アプリを再インストールしてください）",
                            "(rc=20: 드라이버 모듈 파일 누락. 앱을 다시 설치해 주세요)");
                case 21:
                    return L10n.tr(
                            "（rc=21：驱动与当前系统内核版本不匹配）",
                            "（rc=21：驅動與目前系統核心版本不相符）",
                            " (rc=21: driver does not match current kernel version)",
                            "（rc=21：ドライバが現在のカーネルバージョンと一致しません）",
                            "(rc=21: 드라이버가 현재 커널 버전과 일치하지 않습니다)");
                case 22:
                    return L10n.tr(
                            "（rc=22：当前设备平台或 Wi-Fi 芯片不兼容，仅支持 SM8750 + WCN7850/7851）",
                            "（rc=22：目前裝置平台或 Wi-Fi 晶片不相容，僅支援 SM8750 + WCN7850/7851）",
                            " (rc=22: incompatible platform or Wi-Fi chip; only SM8750 + WCN7850/7851 is supported)",
                            "（rc=22：非対応のプラットフォームまたは Wi-Fi チップです。SM8750 + WCN7850/7851 のみ対応）",
                            "(rc=22: 호환되지 않는 플랫폼 또는 Wi-Fi 칩입니다. SM8750 + WCN7850/7851만 지원)");
                case 24:
                    return L10n.tr(
                            "（rc=24：检测到冲突的 Root 模块挂载了同名 Wi-Fi/wonder 驱动，请先禁用或卸载并重启）",
                            "（rc=24：偵測到衝突的 Root 模組掛載了同名 Wi-Fi/wonder 驅動，請先停用或移除並重啟）",
                            " (rc=24: conflicting Root module mounts competing Wi-Fi/wonder driver; disable/remove and reboot)",
                            "（rc=24：競合する Root モジュールが Wi-Fi/wonder ドライバをマウントしています。無効化・削除後に再起動してください）",
                            "(rc=24: 충돌하는 Root 모듈이 Wi-Fi/wonder 드라이버를 마운트하고 있습니다. 비활성화/제거 후 재부팅하세요)");
                default:
                    return L10n.fmt("（rc=%d）", "（rc=%d）", " (rc=%d)", "（rc=%d）", "(rc=%d)", rc());
            }
        }

        private String detailInWords() {
            return detail().isEmpty()
                    ? L10n.tr("没说原因", "未說明原因", "no reason given", "理由不明", "사유 없음")
                    : detail();
        }

        /** The value of {@code key=} in the line, or empty. */
        private String field(String key) {
            String needle = key + "=";
            // Leading space so the first pair matches the same pattern as the rest; `at` then
            // indexes the space before the key, and everything is cut from the padded string.
            String padded = " " + fields;
            int at = padded.indexOf(" " + needle);
            if (at < 0) {
                return "";
            }
            int start = at + 1 + needle.length();
            int end = start;
            while (end < padded.length() && !Character.isWhitespace(padded.charAt(end))) {
                end++;
            }
            return padded.substring(start, end);
        }
    }

    /** Reads the receipt. A missing file is not an error: it is "the script never ran". */
    public static State read(File dir) {
        return read(dir, currentBoot());
    }

    /** Same, with the boot named by the caller — the checks drive both outcomes on a
     *  machine that may or may not have {@code /proc} (评审 P1-23 的 CI 教训). */
    public static State read(File dir, String currentBoot) {
        return parse(firstLine(new File(dir, RECEIPT)), currentBoot);
    }

    /** Reads a receipt from text, for a caller that already has it. */
    public static State parse(String text) {
        return parse(text, currentBoot());
    }

    /**
     * Reads a receipt as if the phone had been on {@code currentBoot} since it was written.
     *
     * <p>The explicit boot is what lets {@link StackCheck} drive both outcomes on a desktop,
     * where {@link #currentBoot()} answers "".
     */
    public static State parse(String text, String currentBoot) {
        String line = text == null ? "" : text.trim();
        if (line.isEmpty()) {
            return new State("", Standing.UNKNOWN, "", "", currentBoot);
        }
        // `detail=` is the only field whose value contains spaces and it is always last, so the
        // line is cut there first rather than relying on the split to stop somewhere sensible.
        String head = line;
        String detail = "";
        int at = line.indexOf(" detail=");
        if (at >= 0) {
            detail = line.substring(at + " detail=".length()).trim();
            head = line.substring(0, at);
        }
        String[] words = head.split("\\s+");
        Standing standing = Standing.UNKNOWN;
        if (words.length >= 2 && "stack".equals(words[0])) {
            switch (words[1]) {
                case "up":
                    standing = Standing.UP;
                    break;
                case "partial":
                    standing = Standing.PARTIAL;
                    break;
                case "failed":
                    standing = Standing.FAILED;
                    break;
                default:
                    break;
            }
        }
        // Everything after "stack <word>" is `k=v` pairs; kept as one string for `field()`.
        String fields = head;
        int firstSpace = head.indexOf(' ');
        if (firstSpace >= 0) {
            int second = head.indexOf(' ', firstSpace + 1);
            fields = second < 0 ? "" : head.substring(second + 1);
        }
        return new State(line, standing, fields, detail, currentBoot);
    }

    /**
     * This boot's short id, or "" when this machine does not name one.
     *
     * <p>Cut at the first dash to match {@code boot_short()} in {@code awdl-stack.sh}, which
     * does the same with {@code cut -d- -f1}; the two have to agree on the spelling or every
     * receipt would read as stale.
     */
    public static String currentBoot() {
        String id = firstLine(new File(BOOT_ID));
        int dash = id.indexOf('-');
        return dash < 0 ? id : id.substring(0, dash);
    }

    private static int number(String word) {
        if (word == null || word.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(word);
        } catch (NumberFormatException notANumber) {
            return 0;
        }
    }

    /** The first line of {@code file}, trimmed; empty for a missing or unreadable file. */
    private static String firstLine(File file) {
        String text;
        try {
            text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (IOException absent) {
            return "";
        }
        int newline = text.indexOf('\n');
        String line = newline < 0 ? text : text.substring(0, newline);
        return line.trim();
    }
}
