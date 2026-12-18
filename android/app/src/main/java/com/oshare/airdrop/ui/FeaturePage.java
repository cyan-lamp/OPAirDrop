package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.SettingsScreen;
import com.oshare.airdrop.StackState;

import com.oshare.airdrop.App;
import com.oshare.airdrop.net.AwdlPower;
import com.oshare.airdrop.net.BleWakeScanner;
import com.oshare.airdrop.net.BootDriver;
import com.oshare.airdrop.net.BootModuleManager;
import com.oshare.airdrop.net.DriverSetup;
import com.oshare.airdrop.net.RadioSession;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.receive.LiveCard;
import com.oshare.airdrop.Log;
import com.oshare.airdrop.MainActivity;
import com.oshare.airdrop.SendActivity;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * 功能页：装驱动、卸载驱动，加一根共享 Wi-Fi 射频的开关。
 *
 * <p># 这一页有哪几块
 *
 * <p>驱动、射频、保存位置、设备显示。接收开关在首页（接收文件那一行），其余几个开关随「脱离
 * 一加互传」一起删掉（同名文件固定加编号、不再跟随互传），传输状态也不需要了。驱动管装和
 * 卸——有时候要恢复原厂驱动和网络环境；射频是唯一还留着的开关，因为它拨错了手机就上不了网；
 * 保存位置决定文件落哪个目录；设备显示决定对端在列表里看到什么名字。
 *
 * <p># 驱动为什么在最前面
 *
 * <p>它一天只按一次，按完之后整天都不再碰——按「常用程度」排，它应该在最下面。但它换的是
 * 手机的内核驱动：下面那张卡说的是「此刻的链路」，而冷启动之后 {@code wonder0} 根本还不存在，
 * 那张卡在说的是一个没有的东西。把前提放在末尾，等于让最要紧的那件事要滚过一张「此刻没有链路」
 * 的卡才找得到。所以它排第一，而它下面那句话也只说一件事：这条链路现在到哪一步了。
 */
public final class FeaturePage {
    private static final String TAG = "OPAirDrop";

    /** 安装进行时的状态提示，告知用户 Wi-Fi 会短暂断开以免误以为异常。 */
    private static String runningLine() {
        return L10n.tr(
                "正在安装驱动并建链，约 15 秒，期间 Wi-Fi 会短暂断开…",
                "正在安裝驅動並建鏈，約 15 秒，期間 Wi-Fi 會短暫斷開…",
                "Installing driver and bringing up AWDL (~15s). Wi-Fi will disconnect briefly…",
                "ドライバをインストールしてリンクを構築中（約 15 秒）。一時的に Wi-Fi が切断されます…",
                "드라이버 설치 및 링크 구성 중(약 15초). 잠시 Wi-Fi가 끊어집니다…");
    }
    /** 驱动卡片内常驻副标题。 */
    private static String driverSubtitle() {
        return L10n.tr(
                "安装约 15 秒，设备重启后需重新安装",
                "安裝約 15 秒，裝置重啟後需重新安裝",
                "Takes ~15s; reinstall required after device reboot",
                "インストールに約 15 秒かかります。再起動後は再インストールが必要です",
                "설치에 약 15초 소요되며, 기기 재부팅 후 다시 설치해야 합니다");
    }
    private static String onOff(boolean on) {
        return on
                ? L10n.tr("打开", "開啟", "On", "オン", "켜짐")
                : L10n.tr("关闭", "關閉", "Off", "オフ", "꺼짐");
    }

    private final Activity host;
    private final Chrome chrome;
    private final Scheme S;
    private final Listener listener;
    /** 这页读到的那份表；每次切到本页都重新打开，别的页改过的值才会被看见。 */
    private final SettingsScreen screen;
    /** 整页重画的入口；只有一件事之后用得着它，见 {@link #showDriver}。 */
    private final Runnable onChanged;

    /**
     * 驱动卡上的四个零件：徽章、那句话、按钮、回执原文。
     *
     * <p>装一次要半分钟，这半分钟里这四样都得变（按钮置灰、跳秒、最后换成回执），而这一页
     * 不重建——所以留着引用就地改。
     */
    private TextView driverPill;
    private TextView driverNote;
    private TextView uninstallButton;
    private TextView driverButton;
    private TextView driverReceipt;
    private TextView autoBootValue;
    private TextView autoBootSub;
    private boolean autoBootBusy;
    private TextView exclusive5gValue;
    private TextView bleWakeValue;
    private TextView socialFreqValue;
    private boolean socialFreqSwitching;
    private TextView liveAutoCloseValue;

    /** 卸载在跑。和安装互斥：两个都动内核模块，一起来只会把回执写乱。 */
    private boolean uninstallBusy;

    /**
     * 这一页自己记的「正在装」。
     *
     * <p>与 {@link DriverSetup#running()} 并存不是重复：那个是跨页面重建的真相，这个是这一页
     * 那一轮跳秒的开关。启动那一刻 {@code RUNNING} 还没置上，只看它的话计时器会立刻退出。
     */
    private boolean driverBusy;

    /** 第几轮装驱动。换一轮就 +1，旧轮的计时器和回调凭这个认出自己已经过期。 */
    private int driverRun;

    public FeaturePage(Activity host, Chrome chrome, Listener listener, SettingsScreen screen,
                Runnable onChanged) {
        this.host = host;
        this.chrome = chrome;
        this.S = chrome.scheme();
        this.listener = listener;
        this.screen = screen;
        this.onChanged = onChanged;
    }

    public View view() {
        LinearLayout body = chrome.pageBody();

        // 驱动排在最前，尽管它一天只按一次（每次重启按一次）。理由在类注释「驱动为什么在
        // 最前面」那一段：冷启动之后 wonder0 根本不存在，下面每一张卡说的都是一个还没建起来
        // 的链路。放在最底下的话，最要紧的那件事要滚过三张「此刻没有链路」的卡才找得到。
        body.addView(chrome.sectionTitle(L10n.tr("驱动", "驅動", "Driver", "ドライバ", "드라이버")));
        body.addView(driverCard(), chrome.margins(0, 14));

        body.addView(chrome.sectionTitle(L10n.tr(
                "传输与设备", "傳輸與裝置", "Transfer & Device", "転送とデバイス", "전송 및 기기")), chrome.margins(4, 0));
        body.addView(transferAndDeviceCard(), chrome.margins(0, 14));

        return chrome.scroller(body);
    }

    /**
     * 驱动：一颗按钮，加一行回执。
     *
     * <p># 为什么这一页要有一颗「装驱动」的按钮
     *
     * <p>在这之前，装驱动是在电脑上敲 {@code adb shell su -c "sh awdl-stack.sh boot"}。那件事
     * 不能在重启之后由 App 自己做——{@code su} 要人来按，而开机自启一个 {@code su} 调用等于
     * 把提权做成常驻。所以做成一颗按了才发生的按钮：整包资产在 APK 里，按下去解包、交给
     * {@code su}、跑脚本，人只需要点一下。
     *
     * <p># 为什么显示的是回执的那一句，而不是这里编的一句
     *
     * <p>这条链路有四种失败，每一种要说的话都不一样（Wi-Fi 关不掉、原厂驱动卸不掉、装上了
     * 但没注册出 wiphy、链路起来了守护进程没起）。这些话只有脚本知道，{[@code StackState]}
     * 负责把它们翻成人话，这一页只负责印。要是这里再写一句「安装失败，请重试」，那四种失败
     * 就都变成了同一句话——而人正是靠这四种的区别决定下一步做什么（换内存？关 HAL？重启？）。
     *
     * <p># 为什么按钮下面是回执原文
     *
     * <p>人话会概括，原文不会。{@code stack failed rc=16 stage=driver-swap detail=...} 那一行
     * 是排障时唯一能贴给别人看的东西，所以它原样留着，缩到 12.5sp、灰的，不跟人话抢。唯一的
     * 例外是它来自上一次开机：那时前面垫一句「上次开机：」，见 {@link #receiptText}。
     *
     * <p># 为什么回执要认开机
     *
     * <p>{@code files/stack-state} 是个普通文件，关机不会清掉它。重启之后它还写着
     * {@code daemon=28854}，而那个进程早就不存在——照原样画出来，就是在这个人正举着手机想
     * 「为什么对面看不见我」的时候，告诉他「已就绪」。所以这里问 {@link
     * StackState.State#stale()}，回执不是本次开机的就一律降级：徽章灰、按钮退回「装驱动并建链」、
     * 原文带前缀。
     */
    private View driverCard() {
        // 跨页面重建的「正在装」只有 DriverSetup 知道：这一页在半分钟里被切走再切回来时，
        // 新一轮实例读到的 RUNNING 还是 true，于是接着画那颗灰按钮，而不是又给一颗能按的。
        boolean adopting = BootModuleManager.isAdopting();
        driverBusy = !adopting && DriverSetup.running();
        StackState.State state = StackState.read(filesDir());
        // stop 不清回执文件：卸载后 stack-state 里还是那行「stack up」，boot 又没变，于是按回执
        // 读出来仍是「已就绪」——刚好说反。用一份持久标记记住「人按过卸载且成功」，重画时以它
        // 为准，直到下一次装成功才清掉。安装只会置回，不会凭空冒出「已就绪」。
        boolean uninstalled = uninstalled();
        boolean updateAvail = !adopting && !driverBusy && !uninstallBusy && !uninstalled
                && DriverSetup.driverUpdateAvailable(host);
        LinearLayout card = chrome.rowCard();
        card.setClipChildren(false);
        card.setClipToPadding(false);

        LinearLayout top = chrome.column();
        top.setPadding(chrome.dp(18), chrome.dp(16), chrome.dp(18), chrome.dp(16));
        top.setClipChildren(false);
        top.setClipToPadding(false);

        LinearLayout head = chrome.row();
        head.addView(chrome.text(L10n.tr("内核驱动", "核心驅動", "Kernel driver", "カーネルドライバ", "커널 드라이버"), 16, true, S.text),
                chrome.mm(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        driverPill = chrome.statusLabel(
                adopting ? L10n.tr("启动中", "啟動中", "Starting", "起動中", "시작 중")
                        : driverBusy ? L10n.tr("正在装", "安裝中", "Installing", "インストール中", "설치 중")
                        : uninstallBusy ? L10n.tr("正在卸", "卸載中", "Uninstalling", "削除中", "제거 중")
                        : uninstalled ? L10n.tr("未安装", "未安裝", "Not installed", "未インストール", "미설치")
                        : updateAvail ? L10n.tr("有新驱动", "有新驅動", "Update available", "更新あり", "업데이트 있음")
                        : standingLabel(state),
                adopting || driverBusy || uninstallBusy || updateAvail ? S.accent
                        : uninstalled ? S.gray : standingColor(state));
        head.addView(driverPill);
        top.addView(head);

        boolean installedNow = !uninstalled && state.up();
        String noteText;
        int noteInk;
        if (adopting) {
            noteText = L10n.tr(
                    "开机驱动已就绪，正在启动守护进程…",
                    "開機驅動已就緒，正在啟動守護進程…",
                    "Boot drivers loaded; starting daemon…",
                    "起動時ドライバは導入済み、デーモンを起動中…",
                    "부팅 드라이버 준비 완료, 데몬 시작 중…");
            noteInk = S.textDim;
        } else if (driverBusy) {
            noteText = runningLine();
            noteInk = S.textDim;
        } else if (uninstallBusy) {
            noteText = L10n.tr(
                    "正在卸载驱动、恢复原厂驱动与网络环境…",
                    "正在卸載驅動、恢復原廠驅動與網路環境…",
                    "Uninstalling driver and restoring stock Wi-Fi driver…",
                    "ドライバをアンインストールして純正ドライバとネットワーク環境を復元中…",
                    "드라이버를 제거하고 순정 드라이버와 네트워크 환경을 복원하는 중…");
            noteInk = S.textDim;
        } else if (updateAvail) {
            noteText = L10n.tr(
                    "检测到新版内核驱动，点击更新自动卸旧装新（约 15 秒，期间 Wi-Fi 会短暂断开）",
                    "偵測到新版核心驅動，點擊更新自動卸舊裝新（約 15 秒，期間 Wi-Fi 會短暫斷開）",
                    "New kernel driver detected. Tap Update to replace it automatically (~15s, Wi-Fi will disconnect briefly).",
                    "新しいカーネルドライバが検出されました。「ドライバを更新」で自動置換します（約 15 秒、一時的に Wi-Fi が切断されます）。",
                    "새 커널 드라이버가 감지되었습니다. 업데이트를 눌러 자동으로 교체하세요(약 15초, 잠시 Wi-Fi가 끊어집니다).");
            noteInk = S.accent;
        } else if (!uninstalled && state.present() && !state.stale() && !state.up()) {
            noteText = state.subtitle();
            noteInk = noteColor(state);
        } else {
            noteText = driverSubtitle();
            noteInk = S.textDim;
        }
        driverNote = chrome.text(noteText, 13.5f, false, noteInk);
        driverNote.setPadding(0, chrome.dp(6), 0, chrome.dp(14));
        top.addView(driverNote);

        // 卸载在左、安装在右，同一行各占一半：卸载是「回到原厂」的退路，装是常规动作。
        // 未安装或装/卸进行中时禁用卸载按钮，防止误点或并发操作内核模块。
        LinearLayout actions = chrome.row();
        actions.setClipChildren(false);
        actions.setClipToPadding(false);
        uninstallButton = chrome.ghostButton(
                uninstallBusy
                        ? L10n.tr("正在卸…", "卸載中…", "Uninstalling…", "削除中…", "제거 중…")
                        : L10n.tr("卸载", "卸載", "Uninstall", "アンインストール", "제거"),
                view -> startUninstall());
        driverButton = chrome.mainButton(
                adopting
                        ? L10n.tr("启动中…", "啟動中…", "Starting…", "起動中…", "시작 중…")
                        : driverBusy
                        ? L10n.tr("正在装…", "安裝中…", "Installing…", "インストール中…", "설치 중…")
                        : updateAvail
                        ? L10n.tr("更新驱动", "更新驅動", "Update driver", "ドライバを更新", "드라이버 업데이트")
                        : buttonLabel(state),
                view -> startDriver());
        GlassDialog.styleCardSecondary(chrome, S, uninstallButton);
        GlassDialog.styleCardPrimary(chrome, S, driverButton);
        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, btnH, 1f);
        actions.addView(uninstallButton, half);
        LinearLayout.LayoutParams halfRight = new LinearLayout.LayoutParams(0, btnH, 1f);
        halfRight.setMargins(chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP), 0, 0, 0);
        actions.addView(driverButton, halfRight);
        top.addView(actions, chrome.mm(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0f));
        boolean busy = adopting || driverBusy || uninstallBusy;
        boolean canUninstall = !busy && installedNow;
        uninstallButton.setEnabled(canUninstall);
        uninstallButton.setAlpha(canUninstall ? 1f : 0.45f);
        driverButton.setEnabled(!busy);
        driverButton.setAlpha(busy ? 0.5f : 1f);

        // 仅在异常/安装失败时展示底层回执原文，正常已就绪、未安装或正在接管开机驱动时保持卡片清爽。
        boolean showReceipt = !adopting && !uninstalled && state.present() && !state.stale() && !state.up();
        driverReceipt = chrome.caption(receiptText(state));
        driverReceipt.setTextColor(receiptColor(state));
        driverReceipt.setPadding(0, chrome.dp(10), 0, 0);
        driverReceipt.setVisibility(showReceipt ? View.VISIBLE : View.GONE);
        top.addView(driverReceipt);

        card.addView(top);
        card.addView(chrome.divider(), chrome.insetDivider());
        addAutoBootRow(card);

        if (driverBusy) {
            // 这一页是「半路接上」的：那一轮不归它启动，但跳秒得从它这里接着数。
            followDriver(++driverRun, 0);
        }
        return card;
    }

    /**
     * 按下去：置灰、起线程、回主线程收尾。
     *
     * <p>{@link DriverSetup#boot} 会阻塞半分钟（等 {@code su}、等脚本），所以只能在别的线程
     * 里跑；主线程上那半分钟是「无响应」对话框，而这个 App 的自用场景里，人正是在盯着这一页
     * 看它动。
     *
     * <p>名字在这里读，不在线程里读：{@code screen} 是这一页的东西，跨线程读它就是一份没人
     * 保证的盘面。名字留空就是让守护进程用手机的主机名（{@code device.name} 的说明里写着
     * 同一件事），所以空串是正常输入，不是缺失。
     */
    private void startDriver() {
        if (driverBusy || DriverSetup.running() || driverButton == null) {
            return;
        }
        driverBusy = true;
        int run = ++driverRun;
        SettingsScreen.Setting named = screen.setting("device.name");
        String airdropName = named == null ? "" : named.value().trim();
        // Logged at entry, not only at the end: a run on a phone without root dies in under a
        // second and produces no script output, so this line is the only proof of *when* it
        // started — which is what tells a stray press apart from the page running it itself.
        Log.i(TAG, "driver| press run=" + run);

        if (uninstallButton != null) {
            uninstallButton.setEnabled(false);
            uninstallButton.setAlpha(0.45f);
        }
        driverButton.setEnabled(false);
        driverButton.setAlpha(0.5f);
        driverButton.setText(L10n.tr("正在装…", "安裝中…", "Installing…", "インストール中…", "설치 중…"));
        if (driverPill != null) {
            chrome.setStatusLabel(driverPill, L10n.tr("正在装", "安裝中", "Installing", "インストール中", "설치 중"), S.accent);
        }
        driverNote.setTextColor(S.textDim);
        driverNote.setText(runningLine());
        followDriver(run, 0);

        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            DriverSetup.Result result = DriverSetup.boot(host, airdropName);
            host.runOnUiThread(() -> showDriver(run, result));
        });
    }

    /**
     * 卸载：跑 {@code awdl-stack.sh stop}，卸掉打过补丁的驱动、恢复原厂驱动和网络环境。
     *
     * <p>和安装走同一条 su 通道（{@link DriverSetup#run}），只是参数是 stop；它是「有时候我也要用
     * 回原厂」的那条退路，装/卸期间两个按钮都置灰，避免两个改内核的动作叠在一起。
     */
    private void startUninstall() {
        if (uninstallBusy || driverBusy || DriverSetup.running() || uninstallButton == null) {
            return;
        }
        uninstallBusy = true;
        uninstallButton.setEnabled(false);
        uninstallButton.setAlpha(0.5f);
        uninstallButton.setText(L10n.tr("正在卸…", "卸載中…", "Uninstalling…", "削除中…", "제거 중…"));
        driverButton.setEnabled(false);
        driverButton.setAlpha(0.5f);
        if (driverPill != null) {
            chrome.setStatusLabel(driverPill, L10n.tr("正在卸", "卸載中", "Uninstalling", "削除中", "제거 중"), S.accent);
        }
        driverNote.setTextColor(S.textDim);
        driverNote.setText(L10n.tr(
                "正在卸载驱动、恢复原厂驱动与网络环境…",
                "正在卸載驅動、恢復原廠驅動與網路環境…",
                "Uninstalling driver and restoring stock Wi-Fi driver…",
                "ドライバをアンインストールして純正ドライバとネットワーク環境を復元中…",
                "드라이버를 제거하고 순정 드라이버와 네트워크 환경을 복원하는 중…"));
        followUninstall(0);

        com.oshare.airdrop.AppExecutors.io().execute(() -> {
            DriverSetup.Result result = DriverSetup.run("stop", host);
            host.runOnUiThread(() -> showUninstall(result));
        });
    }

    private void followUninstall(int seconds) {
        if (!uninstallBusy || uninstallButton == null || !uninstallButton.isAttachedToWindow()) {
            return;
        }
        uninstallButton.setText(L10n.fmt(
                "正在卸… %d 秒", "卸載中… %d 秒", "Uninstalling… %ds", "削除中… %d 秒", "제거 중… %d초",
                seconds));
        uninstallButton.postDelayed(() -> followUninstall(seconds + 1), 1000);
    }

    private void addAutoBootRow(LinearLayout card) {
        boolean on = BootDriver.enabled(host);

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        autoBootValue = chrome.text(onOff(on), 14, false, S.textDim);
        trailing.addView(autoBootValue);

        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chevronLp.leftMargin = chrome.dp(4);
        chevronLp.gravity = Gravity.CENTER_VERTICAL;
        trailing.addView(chrome.doubleChevron(), chevronLp);

        TextView[] subRef = new TextView[1];
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("开机自动加载驱动", "開機自動載入驅動", "Auto-load driver on boot", "起動時にドライバを自動読込", "부팅 시 드라이버 자동 로드"),
                autoBootSubtitle(on),
                trailing, subRef);
        autoBootSub = subRef[0];
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_BOTTOM, () -> {
            if (autoBootBusy) {
                return;
            }
            showToggleOptionDropdown(
                    row, row, S.cornersBottom(),
                    BootDriver.enabled(host),
                    L10n.tr("重启后需手动点击上方「安装」加载驱动，关闭时自动清理开机模块", "重啟後需手動點擊上方「安裝」載入驅動，關閉時自動清理開機模組", "Manually tap Install after reboot; removes the boot module when disabled", "再起動後は手動でインストール（オフ時に起動モジュールを自動削除）", "재부팅 후 수동 설치(꺼짐 시 부팅 모듈 자동 삭제)"),
                    L10n.tr("校验 SM8850 / 6.12-android16 / WCN7851 后自动部署零挂载开机模块，无管理器时自动降级为解锁后静默加载", "校驗 SM8850 / 6.12-android16 / WCN7851 後自動部署零掛載開機模組，無管理器時自動降級為解鎖後靜默載入", "Verifies SM8850 / 6.12-android16 / WCN7851 and deploys a zero-mount boot module (falls back to post-unlock loading without a Root manager)", "SM8850 / 6.12-android16 / WCN7851 を検証後にゼロマウント起動モジュールを配置（マネージャ不在時はロック解除後読込へフォールバック）", "SM8850 / 6.12-android16 / WCN7851 검증 후 제로 마운트 부팅 모듈을 배포합니다(관리자 없을 시 잠금 해제 후 로드)"),
                    opt -> {
                        if (opt == BootDriver.enabled(host)) {
                            return;
                        }
                        autoBootBusy = true;
                        if (autoBootValue != null) {
                            autoBootValue.setText(opt
                                    ? L10n.tr("校验中…", "校驗中…", "Checking…", "確認中…", "확인 중…")
                                    : L10n.tr("关闭中…", "關閉中…", "Disabling…", "無効化中…", "끄는 중…"));
                        }
                        com.oshare.airdrop.AppExecutors.io().execute(() -> {
                            if (opt) {
                                BootModuleManager.ActionResult res = BootModuleManager.enableWithCheck(host);
                                host.runOnUiThread(() -> {
                                    autoBootBusy = false;
                                    boolean nowOn = BootDriver.enabled(host);
                                    if (autoBootValue != null) {
                                        autoBootValue.setText(onOff(nowOn));
                                    }
                                    if (autoBootSub != null) {
                                        autoBootSub.setText(autoBootSubtitle(nowOn));
                                    }
                                    if (res.ok) {
                                        chrome.say(res.message);
                                    } else {
                                        showBootCheckFailureDialog(res.message);
                                    }
                                });
                            } else {
                                BootModuleManager.disable(host);
                                host.runOnUiThread(() -> {
                                    autoBootBusy = false;
                                    if (autoBootValue != null) {
                                        autoBootValue.setText(onOff(false));
                                    }
                                    if (autoBootSub != null) {
                                        autoBootSub.setText(autoBootSubtitle(false));
                                    }
                                    chrome.say(L10n.tr(
                                            "已关闭开机自动加载并清理模块",
                                            "已關閉開機自動載入並清理模組",
                                            "Boot auto-load disabled and module removed",
                                            "起動時自動読込を無効化しモジュールを削除しました",
                                            "부팅 자동 로드를 끄고 모듈을 제거했습니다"));
                                });
                            }
                        });
                    });
        });
    }

    private String autoBootSubtitle(boolean on) {
        if (!on) {
            return L10n.tr(
                    "校验硬件与内核后开机自动加载",
                    "校驗硬體與核心後開機自動載入",
                    "Auto-load on boot after hardware & kernel check",
                    "ハードウェア・カーネル検証後に起動時自動読込",
                    "하드웨어·커널 검증 후 부팅 시 자동 로드");
        }
        if (BootDriver.isModuleMode(host)) {
            return L10n.tr(
                    "零挂载开机模块（OTA 异常自动自禁）",
                    "零掛載開機模組（OTA 異常自動停用）",
                    "Zero-mount boot module (auto-disables on mismatch)",
                    "ゼロマウント起動モジュール（不一致時は自動無効化）",
                    "제로 마운트 부팅 모듈(불일치 시 자동 비활성화)");
        }
        return L10n.tr(
                "解锁后后台静默加载",
                "解鎖後背景靜默載入",
                "Post-unlock background loading",
                "ロック解除後のバックグラウンド読込",
                "잠금 해제 후 백그라운드 로드");
    }

    private void showBootCheckFailureDialog(String message) {
        if (host.isFinishing() || host.isDestroyed()) {
            return;
        }
        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);

        FrameLayout surface = new FrameLayout(host);
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(chrome.dp(22), chrome.dp(22), chrome.dp(22), chrome.dp(18));

        TextView title = chrome.text(
                L10n.tr("无法开启开机自动加载", "無法開啟開機自動載入", "Cannot Enable Boot Auto-Load", "起動時自動読込を有効にできません", "부팅 자동 로드를 켤 수 없음"),
                17.5f, true, GlassDialog.titleColor(S));
        card.addView(title);

        TextView body = chrome.text(message, 13.5f, false, GlassDialog.subColor(S));
        body.setLineSpacing(chrome.dp(3), 1f);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bodyLp.topMargin = chrome.dp(12);
        bodyLp.bottomMargin = chrome.dp(18);
        card.addView(body, bodyLp);

        TextView okBtn = chrome.mainButton(
                L10n.tr("知道了", "知道了", "Got it", "閉じる", "확인"),
                v -> dialog.dismiss());
        GlassDialog.stylePrimary(chrome, S, okBtn, 999);
        card.addView(okBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP)));

        GlassDialog.installBlur(host, surface, S, chrome.dp(GlassDialog.RADIUS_DP));
        surface.addView(card, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog.setContentView(surface);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = Math.min(chrome.dp(336), host.getResources().getDisplayMetrics().widthPixels - chrome.dp(40));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }
        dialog.show();
    }

    private View transferAndDeviceCard() {
        LinearLayout card = chrome.rowCard();

        // 1. AWDL 5G 社交信道 (149 / 44) — 顶部圆角行
        boolean ch44On = isCh44Enabled();
        LinearLayout chTrailing = chrome.row();
        chTrailing.setGravity(Gravity.CENTER_VERTICAL);
        socialFreqValue = chrome.text(socialFreqLabel(ch44On), 14, false, S.textDim);
        chTrailing.addView(socialFreqValue);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chLp.leftMargin = chrome.dp(4);
        chLp.gravity = Gravity.CENTER_VERTICAL;
        chTrailing.addView(chrome.doubleChevron(), chLp);

        LinearLayout chRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("AWDL 5G 信道", "AWDL 5G 頻道", "AWDL 5G channel", "AWDL 5G チャネル", "AWDL 5G 채널"),
                AwdlPower.CH44_SUPPORTED
                        ? L10n.tr("切换 AWDL 社交信道", "切換 AWDL 社交頻道", "Switch AWDL social channel", "AWDL ソーシャルチャネルを切替", "AWDL 소셜 채널 전환")
                        : L10n.tr("SM8850 驱动暂仅支持 149 信道", "SM8850 驅動暫僅支援 149 頻道", "The SM8850 driver supports channel 149 only for now", "SM8850 ドライバは現在チャネル 149 のみ対応", "SM8850 드라이버는 현재 채널 149만 지원"),
                chTrailing);
        chrome.addRow(card, chRow, chrome.rowHeight());
        chrome.setRowAction(chRow, true, Scheme.CORNERS_TOP, () -> {
            if (!AwdlPower.CH44_SUPPORTED) {
                // SM8850 驱动还是 Fixed149（见 AwdlPower.CH44_SUPPORTED），切到 44 只会让链路起不来。
                chrome.say(L10n.tr(
                        "44 信道需要驱动适配，SM8850 版暂不支持",
                        "44 頻道需要驅動適配，SM8850 版暫不支援",
                        "Channel 44 needs driver support that the SM8850 build does not have yet",
                        "チャネル 44 にはドライバ対応が必要で、SM8850 版は未対応です",
                        "채널 44는 드라이버 지원이 필요하며 SM8850 버전은 아직 지원하지 않습니다"));
                return;
            }
            if (socialFreqSwitching || driverBusy || uninstallBusy
                    || DriverSetup.running() || BootModuleManager.isAdopting()) {
                chrome.say(L10n.tr(
                        "驱动或信道正在操作中，请稍候",
                        "驅動或頻道正在作業中，請稍候",
                        "Driver or channel switch is in progress; please wait",
                        "ドライバまたはチャネル切替が進行中です。しばらくお待ちください",
                        "드라이버 또는 채널 전환이 진행 중입니다. 잠시 기다려 주세요"));
                return;
            }
            if (RadioSession.isTransferring()) {
                chrome.say(L10n.tr(
                        "正在传输文件，请传输完成后再切换信道",
                        "正在傳輸檔案，請傳輸完成後再切換頻道",
                        "Transfer in progress; switch channel after it completes",
                        "転送中です。完了後にチャネルを切り替えてください",
                        "파일 전송 중입니다. 전송이 완료된 후 채널을 전환해 주세요"));
                return;
            }
            showToggleOptionDropdown(
                    chRow, chRow, S.cornersTop(),
                    isCh44Enabled(),
                    L10n.tr("149 信道", "149 頻道", "Channel 149", "チャネル 149", "채널 149"),
                    L10n.tr("44 信道", "44 頻道", "Channel 44", "チャネル 44", "채널 44"),
                    L10n.tr("5745 MHz，中国大陆与北美默认社交信道", "5745 MHz，中國大陸與北美預設社交頻道", "5745 MHz, default social channel in CN/US", "5745 MHz、標準のソーシャルチャネル", "5745 MHz, 기본 소셜 채널"),
                    L10n.tr("5220 MHz，海外/日欧港版 iPhone 常用社交信道", "5220 MHz，海外/日歐港版 iPhone 常用社交頻道", "5220 MHz, common social channel for overseas/JP/EU/HK iPhones", "5220 MHz、海外/日本版 iPhone 向けソーシャルチャネル", "5220 MHz, 해외/일본/유럽 iPhone용 소셜 채널"),
                    this::onSelectSocialChannel);
        });

        card.addView(chrome.divider(), chrome.insetDivider());

        // 2. AWDL 传输期独占 5G
        boolean ex5gOn = RadioSession.transferExclusive5gEnabled(host);
        LinearLayout ex5gTrailing = chrome.row();
        ex5gTrailing.setGravity(Gravity.CENTER_VERTICAL);
        exclusive5gValue = chrome.text(onOff(ex5gOn), 14, false, S.textDim);
        ex5gTrailing.addView(exclusive5gValue);
        LinearLayout.LayoutParams ex5gLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ex5gLp.leftMargin = chrome.dp(4);
        ex5gLp.gravity = Gravity.CENTER_VERTICAL;
        ex5gTrailing.addView(chrome.doubleChevron(), ex5gLp);

        LinearLayout ex5gRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("AWDL 传输期独占 5G", "AWDL 傳輸期獨佔 5G", "Dedicated 5 GHz during AWDL transfer", "AWDL 転送中の 5GHz 専有", "AWDL 전송 중 5GHz 단독 사용"),
                L10n.tr("临时断开冲突 5G Wi-Fi，传完自动重连", "暫時中斷衝突 5G Wi-Fi，傳完自動重連", "Pause conflicting 5 GHz Wi-Fi and reconnect after", "競合 5GHz を一時切断し完了後に自動再接続", "충돌 5GHz 일시 해제 후 완료 시 자동 재연결"),
                ex5gTrailing);
        chrome.addRow(card, ex5gRow, chrome.rowHeight());
        chrome.setRowAction(ex5gRow, true, null, () -> showToggleOptionDropdown(
                ex5gRow, ex5gRow, null,
                RadioSession.transferExclusive5gEnabled(host),
                true,
                L10n.tr("全程保持 Wi-Fi 连接，冲突 5G 频段下传输速度可能下降", "全程保持 Wi-Fi 連線，衝突 5G 頻段下傳輸速度可能下降", "Keep Wi-Fi connected; speed may drop on conflicting 5 GHz bands", "Wi-Fi 接続を常時維持（競合 5GHz 帯では速度が低下する場合あり）", "Wi-Fi 연결 항상 유지(충돌 5GHz 대역에서 속도 저하 가능)"),
                L10n.tr("传输 ≥50 MB 文件遇冲突 5G Wi-Fi 时临时断开跑满速，传完自动重连", "傳輸 ≥50 MB 檔案遇衝突 5G Wi-Fi 時暫時中斷跑滿速，傳完自動重連", "Temporarily pause conflicting 5 GHz Wi-Fi for ≥50 MB transfers for full speed, then reconnect", "50 MB 以上の転送時に競合 5GHz Wi-Fi を一時切断して最高速化し、完了後に自動再接続", "50 MB 이상 전송 시 충돌 5GHz Wi-Fi를 일시 해제해 최대 속도로 전송 후 자동 재연결"),
                opt -> {
                    RadioSession.setTransferExclusive5g(host, opt);
                    if (exclusive5gValue != null) {
                        exclusive5gValue.setText(onOff(opt));
                    }
                }));

        card.addView(chrome.divider(), chrome.insetDivider());

        // 3. 蓝牙按需唤醒
        boolean bleOn = BleWakeScanner.enabled(host);
        LinearLayout bleTrailing = chrome.row();
        bleTrailing.setGravity(Gravity.CENTER_VERTICAL);
        bleWakeValue = chrome.text(onOff(bleOn), 14, false, S.textDim);
        bleTrailing.addView(bleWakeValue);
        LinearLayout.LayoutParams bleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bleLp.leftMargin = chrome.dp(4);
        bleLp.gravity = Gravity.CENTER_VERTICAL;
        bleTrailing.addView(chrome.doubleChevron(), bleLp);

        LinearLayout bleRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("蓝牙按需唤醒", "藍牙按需喚醒", "Bluetooth wake-on-demand", "Bluetooth オンデマンド起動", "블루투스 온디맨드 깨우기"),
                L10n.tr("待机休眠 AWDL，检测到分享时唤醒", "待機休眠 AWDL，偵測到分享時喚醒", "Sleep AWDL when idle, wake on share", "待機中は休止し、共有検知で起動", "대기 시 절전, 공유 감지 시 깨우기"),
                bleTrailing);
        chrome.addRow(card, bleRow, chrome.rowHeight());
        chrome.setRowAction(bleRow, true, null, () -> showToggleOptionDropdown(
                bleRow, bleRow, null,
                BleWakeScanner.enabled(host),
                true,
                L10n.tr("接收开启时保持 AWDL 常醒，发现最快但功耗较高", "接收開啟時保持 AWDL 常醒，發現最快但功耗較高", "Keep AWDL awake while receiving; fastest discovery with higher battery use", "受信中は AWDL を常時起動（最速検知・消費電力増）", "수신 중 AWDL 항상 유지(가장 빠른 탐색, 배터리 소모 증가)"),
                L10n.tr("仅用蓝牙硬件过滤待机，检测到附近 Apple 设备分享时自动唤醒", "僅用藍牙硬體過濾待機，偵測到附近 Apple 裝置分享時自動喚醒", "Idle with Bluetooth filter only; wake automatically when a nearby Apple device shares", "Bluetooth フィルタのみで待機し、近くの Apple デバイス共有時に自動起動", "블루투스 필터로만 대기하다 근처 Apple 기기 공유 시 자동 깨우기"),
                opt -> {
                    BleWakeScanner.setEnabled(host, opt);
                    if (bleWakeValue != null) {
                        bleWakeValue.setText(onOff(opt));
                    }
                    if (opt && !BleWakeScanner.hasPermission(host)) {
                        host.requestPermissions(
                                new String[]{android.Manifest.permission.BLUETOOTH_SCAN}, 0x51A0);
                    }
                }));

        card.addView(chrome.divider(), chrome.insetDivider());

        // 3. 流体云自动关闭
        boolean liveOn = LiveCard.autoCloseEnabled(host);
        LinearLayout liveTrailing = chrome.row();
        liveTrailing.setGravity(Gravity.CENTER_VERTICAL);
        liveAutoCloseValue = chrome.text(onOff(liveOn), 14, false, S.textDim);
        liveTrailing.addView(liveAutoCloseValue);
        LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        liveLp.leftMargin = chrome.dp(4);
        liveLp.gravity = Gravity.CENTER_VERTICAL;
        liveTrailing.addView(chrome.doubleChevron(), liveLp);

        LinearLayout liveRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("流体云自动关闭", "流體雲自動關閉", "Auto-dismiss Live Alerts", "ライブアラートを自動で閉じる", "라이브 알림 자동 닫기"),
                L10n.tr("传输完成 5 秒后自动收起", "傳輸完成 5 秒後自動收起", "Auto-dismiss completed card after 5s", "完了カードを 5 秒後に自動で閉じる", "완료 카드를 5초 후 자동으로 닫기"),
                liveTrailing);
        chrome.addRow(card, liveRow, chrome.rowHeight());
        chrome.setRowAction(liveRow, true, null, () -> showToggleOptionDropdown(
                liveRow, liveRow, null,
                LiveCard.autoCloseEnabled(host),
                L10n.tr("传输完成卡保持显示，需手动点击后收起", "傳輸完成卡保持顯示，需手動點擊後收起", "Keep completed transfer card visible until dismissed manually", "完了カードを表示したままにし、手動操作で閉じます", "완료 카드를 유지하며 직접 닫을 때까지 표시"),
                L10n.tr("传输完成 5 秒后自动收起流体云卡片", "傳輸完成 5 秒後自動收起流體雲卡片", "Automatically dismiss completed Live Alert card after 5 seconds", "転送完了の 5 秒後にライブアラートカードを自動で閉じます", "전송 완료 5초 후 라이브 알림 카드를 자동으로 닫습니다"),
                opt -> {
                    LiveCard.setAutoCloseEnabled(host, opt);
                    if (liveAutoCloseValue != null) {
                        liveAutoCloseValue.setText(onOff(opt));
                    }
                }));

        card.addView(chrome.divider(), chrome.insetDivider());

        // 4. 保存位置
        TextView[] dirSub = new TextView[1];
        LinearLayout dirRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("保存位置", "儲存位置", "Save location", "保存先", "저장 위치"),
                directoryLine(screen),
                chrome.rightChevron(), dirSub);
        directoryValue = dirSub[0];
        chrome.addRow(card, dirRow, chrome.rowHeight());
        chrome.setRowAction(dirRow, true, null, () -> askDirectory(dirRow, null));

        card.addView(chrome.divider(), chrome.insetDivider());

        // 5. 设备名称
        TextView[] nameSub = new TextView[1];
        LinearLayout nameRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("设备名称", "裝置名稱", "Device name", "デバイス名", "기기 이름"),
                nameLine(screen),
                chrome.rightChevron(), nameSub);
        nameDisplayValue = nameSub[0];
        chrome.addRow(card, nameRow, chrome.rowHeight());
        chrome.setRowAction(nameRow, true, Scheme.CORNERS_BOTTOM,
                () -> askSetting(nameRow, S.cornersBottom(), "device.name",
                        L10n.tr("设备名称", "裝置名稱", "Device name", "デバイス名", "기기 이름"),
                        L10n.tr("默认使用系统设备名", "預設使用系統裝置名稱", "Defaults to system device name", "既定でシステムのデバイス名を使用", "기본적으로 시스템 기기 이름 사용"),
                        () -> {
                            if (nameDisplayValue != null) {
                                nameDisplayValue.setText(nameLine());
                            }
                        }));

        return card;
    }

    private interface BooleanConsumer {
        void accept(boolean value);
    }

    private void showToggleOptionDropdown(View anchor, View rowView, float[] rowCorners, boolean current,
                                          String offDesc, String onDesc,
                                          BooleanConsumer onSelect) {
        showToggleOptionDropdown(anchor, rowView, rowCorners, current, false, offDesc, onDesc, onSelect);
    }

    private void showToggleOptionDropdown(View anchor, View rowView, float[] rowCorners, boolean current,
                                          boolean defaultOn,
                                          String offDesc, String onDesc,
                                          BooleanConsumer onSelect) {
        String offLabel = defaultOn
                ? L10n.tr("关闭", "關閉", "Off", "オフ", "꺼짐")
                : L10n.tr("关闭（默认）", "關閉（預設）", "Off (default)", "オフ（デフォルト）", "꺼짐(기본값)");
        String onLabel = defaultOn
                ? L10n.tr("打开（默认）", "開啟（預設）", "On (default)", "オン（デフォルト）", "켜짐(기본값)")
                : L10n.tr("打开", "開啟", "On", "オン", "켜짐");
        showToggleOptionDropdown(anchor, rowView, rowCorners, current, offLabel, onLabel, offDesc, onDesc, onSelect);
    }

    private void showToggleOptionDropdown(View anchor, View rowView, float[] rowCorners, boolean current,
                                          String offLabel, String onLabel,
                                          String offDesc, String onDesc,
                                          BooleanConsumer onSelect) {
        if (host.isFinishing() || host.isDestroyed()) {
            return;
        }
        int[] loc = new int[2];
        anchor.getLocationOnScreen(loc);
        int anchorWidth = anchor.getWidth();
        int anchorHeight = anchor.getHeight();
        int screenH = host.getResources().getDisplayMetrics().heightPixels;

        final boolean[] dismissing = {false};
        final Runnable[] closeRef = new Runnable[1];
        Dialog popup = new Dialog(host) {
            @Override
            public void cancel() {
                if (closeRef[0] != null) {
                    closeRef[0].run();
                } else {
                    super.cancel();
                }
            }
        };
        popup.requestWindowFeature(Window.FEATURE_NO_TITLE);
        popup.setCanceledOnTouchOutside(true);

        int radius = chrome.dp(26);
        int titleColor = GlassDialog.titleColor(S);
        int bodyColor = S.textDim;
        int dividerColor = S.light ? 0x1A000000 : 0x1AFFFFFF;
        int popupW = chrome.dp(256);
        int shadowPadX = chrome.dp(12);
        int shadowPadY = chrome.dp(6);

        FrameLayout card = GlassDialog.newBlurCard(host);
        card.setBackground(null);
        card.setForeground(GlassDialog.popupEdgeForeground(
                radius, host.getResources().getDisplayMetrics().density, S.light));
        GlassDialog.pinRoundOutline(card, radius);

        View sideShadow = GlassDialog.newPopupOuterShadow(host, radius, shadowPadX, shadowPadY, S.light);
        FrameLayout shadowHost = new FrameLayout(host) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int cardWSpec = MeasureSpec.makeMeasureSpec(popupW, MeasureSpec.EXACTLY);
                card.measure(cardWSpec, heightSpec);
                int totalW = popupW + shadowPadX * 2;
                int totalH = card.getMeasuredHeight() + shadowPadY * 2;
                setMeasuredDimension(totalW, totalH);
                sideShadow.measure(
                        MeasureSpec.makeMeasureSpec(totalW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(totalH, MeasureSpec.EXACTLY));
            }

            @Override
            protected void onLayout(boolean changed, int l, int t, int r, int b) {
                sideShadow.layout(0, 0, getMeasuredWidth(), getMeasuredHeight());
                card.layout(shadowPadX, shadowPadY,
                        shadowPadX + card.getMeasuredWidth(),
                        shadowPadY + card.getMeasuredHeight());
            }
        };
        shadowHost.setClipChildren(false);
        shadowHost.setClipToPadding(false);
        shadowHost.setAlpha(0f);
        shadowHost.setScaleX(0.90f);
        shadowHost.setScaleY(0.90f);

        GlassDialog.OptionPopupList list = GlassDialog.newOptionList(host, S, shadowHost, false);
        list.setPadding(0, chrome.dp(4), 0, chrome.dp(4));

        GradientDrawable rowHighlight = new GradientDrawable();
        if (rowCorners != null && rowCorners.length == 4) {
            rowHighlight.setCornerRadii(new float[] {
                    chrome.dp(rowCorners[0]), chrome.dp(rowCorners[0]),
                    chrome.dp(rowCorners[1]), chrome.dp(rowCorners[1]),
                    chrome.dp(rowCorners[2]), chrome.dp(rowCorners[2]),
                    chrome.dp(rowCorners[3]), chrome.dp(rowCorners[3])});
        } else {
            rowHighlight.setCornerRadius(0f);
        }
        rowHighlight.setColor(S.ripple);
        rowHighlight.setAlpha(255);
        if (rowView != null) {
            rowView.setForeground(rowHighlight);
        }

        Runnable closePopup = () -> {
            if (dismissing[0]) {
                return;
            }
            dismissing[0] = true;
            list.stopMotion();
            shadowHost.animate()
                    .alpha(0f)
                    .scaleX(0.90f)
                    .scaleY(0.90f)
                    .setDuration(140)
                    .setInterpolator(new AccelerateInterpolator(1.3f))
                    .setUpdateListener(anim -> {
                        if (rowView != null) {
                            rowHighlight.setAlpha(Math.round(255f * (1f - anim.getAnimatedFraction())));
                            rowView.invalidateDrawable(rowHighlight);
                        }
                    })
                    .withEndAction(() -> {
                        if (rowView != null) {
                            rowView.setForeground(null);
                        }
                        if (popup.isShowing()) {
                            popup.dismiss();
                        }
                    })
                    .start();
        };
        closeRef[0] = closePopup;

        boolean[] values = {false, true};
        String[] labels = {offLabel, onLabel};
        String[] descs = {offDesc, onDesc};

        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                View div = new View(host);
                div.setBackgroundColor(dividerColor);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, chrome.dp(0.6f)));
                divLp.leftMargin = chrome.dp(18);
                divLp.rightMargin = chrome.dp(18);
                list.addView(div, divLp);
            }
            boolean opt = values[i];
            boolean selected = (opt == current);

            LinearLayout item = chrome.row();
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(chrome.dp(18), chrome.dp(12), chrome.dp(16), chrome.dp(12));

            LinearLayout textCol = chrome.column();
            TextView tv = chrome.text(labels[i], 15f, selected, titleColor);
            TextView sub = chrome.text(descs[i], 12f, false, bodyColor);
            sub.setPadding(0, chrome.dp(3), 0, 0);
            sub.setLineSpacing(chrome.dp(2), 1f);
            textCol.addView(tv);
            textCol.addView(sub);
            item.addView(textCol, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView check = chrome.text(selected ? "✓" : "", 15.5f, true, titleColor);
            check.setPadding(chrome.dp(10), 0, 0, 0);
            item.addView(check);

            list.addOption(item, () -> {
                onSelect.accept(opt);
                closePopup.run();
            });
        }

        GlassDialog.installBlur(host, card, S, radius);
        card.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        shadowHost.addView(sideShadow);
        shadowHost.addView(card);

        int estHeight = chrome.dp(170);
        boolean openUp = loc[1] + estHeight > screenH - chrome.dp(32);

        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> {
                    shadowHost.setPivotX(shadowPadX + popupW);
                    shadowHost.setPivotY(openUp
                            ? Math.max(shadowPadY, shadowHost.getHeight() - shadowPadY)
                            : shadowPadY);
                    shadowHost.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(170)
                            .setInterpolator(new DecelerateInterpolator(1.8f))
                            .start();
                });
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        int dragPadX = chrome.dp(20);
        int dragPadY = chrome.dp(18);
        FrameLayout dragHost = GlassDialog.wrapPopupForDrag(host, shadowHost, dragPadX, dragPadY, closePopup);
        popup.setContentView(dragHost, new ViewGroup.LayoutParams(
                popupW + (shadowPadX + dragPadX) * 2, ViewGroup.LayoutParams.WRAP_CONTENT));

        Window window = popup.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = Math.max(chrome.dp(4), loc[0] + anchorWidth - popupW - shadowPadX) - dragPadX;
            lp.y = (openUp
                    ? Math.max(chrome.dp(24), loc[1] + anchorHeight - estHeight)
                    : loc[1]) - shadowPadY - dragPadY;
            lp.width = popupW + (shadowPadX + dragPadX) * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(lp);
        }

        popup.setOnDismissListener(d -> {
            if (rowView != null) {
                rowView.setForeground(null);
            }
        });
        chrome.trackDialog(popup);
        popup.show();
    }

    private boolean uninstalled() {
        return BootDriver.uninstalled(host);
    }

    private void setUninstalled(boolean value) {
        BootDriver.setUninstalled(host, value);
    }

    /** 卸载收尾：不论成败都整页重画——盘面（原厂驱动）已经变了，就地改四个控件改不完。 */
    private void showUninstall(DriverSetup.Result result) {
        uninstallBusy = false;
        Log.i(TAG, "uninstall| code=" + result.code()
                + (result.problem().isEmpty() ? "" : " problem=" + result.problem()));
        boolean ok = result.problem().isEmpty() && result.code() == 0;
        if (ok) {
            // 置位后重画，徽章才会从旧回执的「已就绪」改成「未安装」。
            setUninstalled(true);
            chrome.say(L10n.tr(
                    "已卸载驱动，恢复原厂驱动与网络环境",
                    "已卸載驅動，恢復原廠驅動與網路環境",
                    "Driver uninstalled; stock Wi-Fi driver restored",
                    "ドライバをアンインストールし、純正ドライバとネットワーク環境を復元しました",
                    "드라이버가 제거되었으며 순정 드라이버와 네트워크 환경이 복원되었습니다"));
        } else {
            chrome.say(L10n.fmt(
                    "卸载未成功：%s", "卸載未成功：%s", "Uninstall failed: %s", "アンインストール失敗：%s", "제거 실패: %s",
                    result.subtitle()));
        }
        // 整页重画，让驱动徽章、note、按钮、回执都回到「原厂」的真实状态。
        refreshSelf();
    }

    /** 让 MainActivity 重画这一页（它才有 pages[] 的句柄）。 */
    private void refreshSelf() {
        if (onChanged != null) {
            onChanged.run();
        }
    }

    /**
     * 跳秒。
     *
     * <p>半分钟没有数字在动，就是一个看起来卡死的界面。数字也只到这一步为止：脚本的输出要等
     * 它整条跑完才有（{@code ProcessBuilder} 那一头是块读的），编一个假的进度条比没有更糟。
     *
     * <p>三重退出：这一轮被新的一轮接管、页面已经拆掉、或者收尾那一次已经把按钮改回可按。
     * 第二重和 {@code followAnswer} 里那句同一个理由——切走之后这个循环只在对一堆没人看的
     * TextView 赋值。
     */
    private void followDriver(int run, int seconds) {
        if (run != driverRun || driverButton == null || !driverButton.isAttachedToWindow()) {
            return;
        }
        if (!driverBusy) {
            return;
        }
        driverButton.setText(L10n.fmt(
                "正在装… %d 秒", "安裝中… %d 秒", "Installing… %ds", "インストール中… %d 秒", "설치 중… %d초",
                seconds));
        driverButton.postDelayed(() -> followDriver(run, seconds + 1), 1000);
    }

    /**
     * 收尾：把回执写成这一页的样子。
     *
     * <p>成功时整页重画：这一轮动过的东西比这张卡多得多——守护进程起来了、{@code radio-state}
     * 换了、链路是新的。其余几张卡说的都是「此刻」，就地改四个控件改不完它们；而盘面上已经是
     * 新的真相了，重画一遍比重画一半便宜。
     *
     * <p>失败时就地改，不重画：失败没有改变盘面上任何别的东西，重画只会把人的滚动位置丢掉，
     * 让他重新找一遍刚才按的那颗按钮——失败之后要接着按的正是它。
     */
    private void showDriver(int run, DriverSetup.Result result) {
        if (run != driverRun) {
            // 这一轮已经过期：更新的一轮接管了这张卡，它的回执才该显示。
            return;
        }
        driverBusy = false;
        StackState.State state = result.state();
        if (!result.problem().isEmpty()) {
            // The one thing worth having in the log when the screen says "没有 root": the run
            // never reached the script, so there are no lines above to explain it.
            Log.i(TAG, "driver| problem| " + result.problem());
        }
        if (driverButton != null) {
            driverButton.setEnabled(true);
            driverButton.setAlpha(1f);
            driverButton.setText(buttonLabel(state));
        }
        if (driverPill != null) {
            chrome.setStatusLabel(driverPill, standingLabel(state), standingColor(state));
        }
        if (driverNote != null) {
            driverNote.setText(result.subtitle());
            driverNote.setTextColor(
                    result.problem().isEmpty() ? noteColor(state) : S.red);
        }
        if (driverReceipt != null) {
            driverReceipt.setText(receiptText(state));
            driverReceipt.setTextColor(receiptColor(state));
            driverReceipt.setVisibility(state.present() ? View.VISIBLE : View.GONE);
        }
        // 有 problem 时回执是上一轮的（例如另一个驱动操作正在跑、这次被拒），哪怕它写着 up
        // 也不是这一次装成的，不能报「已就绪」。
        if (!state.up() || !result.problem().isEmpty()) {
            String notice = !result.problem().isEmpty() ? result.problem() : state.notice();
            chrome.say(notice.isEmpty()
                    ? L10n.tr("没装成，原因在卡片上", "未安裝成功，原因見卡片", "Install failed; see card for details", "インストールに失敗しました。詳細はカードを確認してください", "설치에 실패했습니다. 카드에서 원인을 확인하세요")
                    : notice);
            return;
        }
        // 装成功，清掉「已卸载」标记：下一次重画才会按新回执显示「已就绪」。
        setUninstalled(false);
        chrome.say(L10n.tr("AWDL 已就绪", "AWDL 已就緒", "AWDL is ready", "AWDL の準備ができました", "AWDL 준비 완료"));
        if (onChanged != null) {
            onChanged.run();
        }
    }

    /** 徽章上那几个字：只区分回执的几种样子，不重复下面那句话。 */
    private String standingLabel(StackState.State state) {
        if (!state.present()) {
            return L10n.tr("未装", "未安裝", "Not installed", "未インストール", "미설치");
        }
        if (state.stale()) {
            // 回执在，但它说的是上一次开机。用「本次未装」而不是「已就绪」：冷启动之后
            // wonder0 根本不存在，这时候说就绪是这一页能犯的最坏的错——人正拿着手机看
            // 为什么对面看不见自己。
            return L10n.tr("本次未装", "本次未安裝", "Needs reinstall", "再起動後未導入", "재부팅 후 미설치");
        }
        switch (state.standing()) {
            case UP:
                return L10n.tr("已就绪", "已就緒", "Ready", "準備完了", "준비 완료");
            case PARTIAL:
                return L10n.tr("一半", "部分就緒", "Partial", "一部稼働", "일부 준비");
            case FAILED:
                return L10n.tr("失败", "失敗", "Failed", "失敗", "실패");
            default:
                return L10n.tr("看不懂", "未知狀態", "Unknown", "不明", "알 수 없음");
        }
    }

    private int standingColor(StackState.State state) {
        if (!state.present() || state.stale()) {
            // 灰，和「未装」同一个颜色：这两种情况下该做的事是同一件——按下去。
            return S.gray;
        }
        switch (state.standing()) {
            case UP:
                return S.accent;
            case PARTIAL:
                // 一半不是坏：链路在，守护进程没起。用橙色是因为它既不该被读成成功，也还没到
                // 「重装驱动」那一步——该做的是看回执里缺的那一样。
                return S.orange;
            case FAILED:
                return S.red;
            default:
                return S.gray;
        }
    }

    /**
     * 安装按钮上那几个字：一律「安装」。
     *
     * <p>不按回执分「装驱动并建链 / 重新装一次 / 再试一次」：对人来说按下去都是同一件事——装。
     * 回执的细节在卡片上那句话和回执原文里，不该再挤到按钮上。boot 认本轮标记，装过之后再按
     * 走短路径，几秒就回，所以「安装」既是第一次也是重试时该说的话。
     */
    private String buttonLabel(StackState.State state) {
        return L10n.tr("安装", "安裝", "Install", "インストール", "설치");
    }

    /**
     * 卡片上那句话的颜色。
     *
     * <p>旧回执里的失败不该标红：那一轮已经过去了，红字会把人指向一个不存在的问题。红色只
     * 留给本次开机真的失败的那一次。
     */
    private int noteColor(StackState.State state) {
        return state.failed() && !state.stale() ? S.red : S.textDim;
    }

    private int receiptColor(StackState.State state) {
        return noteColor(state);
    }

    /**
     * 回执原文，加上「这条不是本次开机的」这层说明。
     *
     * <p>行本身一个字不改：日志里、{@link StackState} 里都是原样，这里只在前面垫五个字。但
     * 不垫不行——原封不动摆上去，人读到的是「daemon=28854 在跑」，而冷启动之后那个 pid 连
     * 进程号都可能已经被别人用了。
     */
    private String receiptText(StackState.State state) {
        if (!state.present()) {
            return "";
        }
        return state.stale()
                ? L10n.tr("上次开机：", "上次開機：", "Previous boot: ", "前回の起動：", "이전 부팅: ") + state.line()
                : state.line();
    }

    /**
     * 保存位置一行：显示当前生效的目录，点一下弹输入框改。
     *
     * <p>值取自设置表 receive.directory；空的意思是按文件类型分目录保存，这一句写在副标题里，
     * 免得空值被读成「没设置好」。写盘走 SettingsScreen 的校验 + save，和设置页同一套，错误的
     * 路径会被库挡下来并说清楚原因。
     */
    /** 设备显示那一行的副标题引用，保存后就地刷新。 */
    private TextView nameDisplayValue;

    /** 对端此刻会读到的名字；名字留空时注明它其实是系统设备名。 */
    private String nameLine() {
        return nameLine(settingsNow());
    }

    private String nameLine(SettingsScreen source) {
        String shown = listener.peerName();
        if (!storedText(source, "device.name").isEmpty()) {
            return shown;
        }
        return L10n.fmt(
                "%s（默认使用系统设备名）",
                "%s（預設使用系統裝置名稱）",
                "%s (default: system device name)",
                "%s（既定でシステムのデバイス名を使用）",
                "%s (기본적으로 시스템 기기 이름 사용)",
                shown);
    }

    /** 一行存下来的原文（去空白）；表读不出来或没这一行就是空串。 */
    private String storedText(SettingsScreen source, String key) {
        SettingsScreen resolved = source != null ? source : settingsNow();
        SettingsScreen.Setting setting = resolved == null ? null : resolved.setting(key);
        return setting == null ? "" : setting.value().trim();
    }

    private TextView directoryValue;

    /** 目录那行的副标题：填了就显示自定义路径，留空时展示当前默认保存目录。 */
    private String directoryLine() {
        return directoryLine(settingsNow());
    }

    private String directoryLine(SettingsScreen source) {
        SettingsScreen resolved = source != null ? source : settingsNow();
        SettingsScreen.Setting setting = resolved == null ? null : resolved.setting("receive.directory");
        String value = setting == null ? "" : setting.value().trim();
        return value.isEmpty()
                ? "DCIM/AirDrop · Download/AirDrop"
                : value;
    }

    /** 弹一个输入框改保存位置；框里是存下来的原文，不是加了说明的副标题。 */
    private void askDirectory(View rowView, float[] rowCorners) {
        askSetting(rowView, rowCorners, "receive.directory",
                L10n.tr("接收文件保存位置", "接收檔案儲存位置", "Received files folder", "受信ファイルの保存先", "수신 파일 저장 위치"),
                L10n.tr("默认按文件类型分目录保存", "預設依檔案類型分目錄儲存", "Defaults to folders by file type", "既定ではファイル種別ごとに保存", "기본적으로 파일 유형별 폴더에 저장"),
                () -> {
                    if (directoryValue != null) {
                        directoryValue.setText(directoryLine());
                    }
                });
    }

    /**
     * 弹一个输入框改一行文本设置。所有「点一下弹框改一个字符串」的行共用：目录、名字。
     *
     * <p># 为什么不再用 {@code AlertDialog}
     *
     * <p>因为它给不了这个形状。{@code AlertDialog} 的内容区长在系统主题的那张纸上：直角的
     * 窗口背景、系统给的标题字号、系统给的按钮排布。圆角只能靠给窗口塞一张圆角 drawable 假装
     * 出来，而那张纸本身还在——四个角会露出底下那层方角。霜面更没法做：模糊要一个能跟着卡片
     * 走的 {@link RealtimeBlurView}，也就是一个我们能往里放子视图的容器。
     *
     * <p>所以换成自绘的 {@link Dialog}：窗口背景设成全透明，卡片自己长成什么样就是什么样。
     * 卡片里面是一层系统模糊 + 一层内容，玻璃与发送面板同一套（{@link PanelGlass}、同一档
     * 半径与染色），所以它读起来就是「面板那种玻璃」，而不是另一种玻璃。
     *
     * @param key      设置表的键
     * @param title    对话框标题
     * @param hint     输入框占位提示
     * @param onSaved  保存成功后回调，用来就地刷新那一行
     */
    private void askSetting(View rowView, float[] rowCorners, String key, String title, String hint, Runnable onSaved) {
        SettingsScreen fresh = settingsNow();
        SettingsScreen.Setting stored = fresh == null ? null : fresh.setting(key);
        EditText field = chrome.darkInput(hint);
        field.setInputType(InputType.TYPE_CLASS_TEXT);
        field.setText(stored == null ? "" : stored.value());
        field.setSelection(field.getText().length());
        field.setTextColor(GlassDialog.titleColor(S));
        field.setHintTextColor(GlassDialog.subColor(S));
        field.setBackground(GlassDialog.innerBoxBgWhite(chrome, S, 14));

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));
        content.addView(chrome.text(title, 17, true, GlassDialog.titleColor(S)));
        content.addView(field, chrome.margins(14, 0));

        LinearLayout actions = chrome.row();
        final Dialog[] ref = new Dialog[1];
        TextView cancel = chrome.ghostButton(L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"), view -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
        });
        TextView save = chrome.mainButton(L10n.tr("保存", "儲存", "Save", "保存", "저장"), view -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            saveSetting(key, field.getText().toString(), onSaved);
        });
        GlassDialog.styleDialogSecondary(chrome, S, cancel);
        GlassDialog.styleDialogPrimary(chrome, S, save);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams cancelLp = chrome.mm(0, btnH, 1f);
        cancelLp.rightMargin = chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP);
        actions.addView(cancel, cancelLp);
        actions.addView(save, chrome.mm(0, btnH, 1f));
        content.addView(actions, chrome.margins(18, 0));

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.86f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        GlassDialog.bindRowHighlight(dialog, rowView, chrome, S, rowCorners);
        ref[0] = dialog;
        Window window = dialog.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }

        dialog.setOnShowListener(shown -> {
            field.requestFocus();
            field.postDelayed(() -> {
                InputMethodManager keyboard = host.getSystemService(InputMethodManager.class);
                if (keyboard != null) {
                    keyboard.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
                }
            }, 100);
        });
        chrome.trackDialog(dialog);
        dialog.show();
    }

    /** 写一行文本设置；成功回调刷新，失败把库给的原因说出来。 */
    private void saveSetting(String key, String value, Runnable onSaved) {
        SettingsScreen fresh = settingsNow();
        if (fresh == null) {
            chrome.say(L10n.tr("设置读不出来，没保存", "設定無法讀取，未儲存", "Could not read settings; not saved", "設定を読み込めないため保存できませんでした", "설정을 읽을 수 없어 저장하지 못했습니다"));
            return;
        }
        fresh.set(key, value);
        List<String> problems;
        try {
            problems = fresh.save();
        } catch (IOException failed) {
            chrome.say(L10n.fmt("没保存成功：%s", "儲存失敗：%s", "Save failed: %s", "保存に失敗しました：%s", "저장 실패: %s", failed.getMessage()));
            return;
        }
        if (!problems.isEmpty()) {
            chrome.say(problems.get(0));
            return;
        }
        if ("device.name".equals(key) && listener != null && listener.running()) {
            // 接收端正在运行时同步刷新对外广播名，无需用户手动开关一次 AirDrop。
            listener.rebindAnnouncing();
        }
        onSaved.run();
        chrome.say(L10n.tr("已保存", "已儲存", "Saved", "保存しました", "저장됨"));
    }

    /** 现开一份设置表：这一页的 screen 可能已经旧了，拿旧快照保存会覆盖别处的改动。 */
    private SettingsScreen settingsNow() {
        try {
            return SettingsScreen.open(SettingsFile.of(host).toPath());
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private java.io.File filesDir() {
        return host.getFilesDir();
    }

    private File socialFreqFile() {
        // 放在应用自有的 files/ 目录（与 power-req / stack-state 同级，u0_a* 可读写，root 可读），
        // 避免写入 root 专有的 files/kernel/state/ 触发 AccessDeniedException 静默失效。
        return new File(filesDir(), "social-freq");
    }

    private boolean isCh44Enabled() {
        if (!AwdlPower.CH44_SUPPORTED) {
            return false;
        }
        File f = socialFreqFile();
        if (!f.isFile()) {
            return false;
        }
        try {
            String v = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return "5220".equals(v);
        } catch (IOException e) {
            Log.w(TAG, "channel| read social-freq failed: " + e.getMessage());
            return false;
        }
    }

    private void setCh44Enabled(boolean ch44) {
        File f = socialFreqFile();
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
        }
        try {
            if (ch44) {
                java.nio.file.Files.write(f.toPath(),
                        "5220\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } else {
                java.nio.file.Files.deleteIfExists(f.toPath());
            }
        } catch (IOException e) {
            Log.w(TAG, "channel| write social-freq failed: " + e.getMessage());
        }
    }

    private void onSelectSocialChannel(boolean targetCh44) {
        boolean prevCh44 = isCh44Enabled();
        if (targetCh44 == prevCh44) {
            return;
        }
        if (socialFreqSwitching || driverBusy || uninstallBusy
                || DriverSetup.running() || BootModuleManager.isAdopting()) {
            return;
        }
        if (RadioSession.isTransferring()) {
            chrome.say(L10n.tr(
                    "正在传输文件，请传输完成后再切换信道",
                    "正在傳輸檔案，請傳輸完成後再切換頻道",
                    "Transfer in progress; switch channel after it completes",
                    "転送中です。完了後にチャネルを切り替えてください",
                    "파일 전송 중입니다. 전송이 완료된 후 채널을 전환해 주세요"));
            return;
        }

        StackState.State state = StackState.read(filesDir());
        boolean installedNow = !uninstalled() && state.up();
        boolean updateAvail = installedNow && DriverSetup.driverUpdateAvailable(host);
        if (!installedNow || updateAvail) {
            showChannelDriverDialog(targetCh44, installedNow);
            return;
        }

        socialFreqSwitching = true;
        setCh44Enabled(targetCh44);
        if (socialFreqValue != null) {
            socialFreqValue.setText(L10n.tr("切换中…", "切換中…", "Switching…", "切替中…", "전환 중…"));
        }
        AwdlPower.switchSocialChannel(host, (ok, hotSwitched) -> {
            socialFreqSwitching = false;
            if (ok) {
                if (socialFreqValue != null) {
                    socialFreqValue.setText(socialFreqLabel(targetCh44));
                }
                chrome.say(targetCh44
                        ? L10n.tr("已切换至信道 44 (5220 MHz)", "已切換至頻道 44 (5220 MHz)", "Switched to channel 44 (5220 MHz)", "チャネル 44 (5220 MHz) に切り替えました", "채널 44 (5220 MHz)로 전환되었습니다")
                        : L10n.tr("已切换至信道 149 (5745 MHz)", "已切換至頻道 149 (5745 MHz)", "Switched to channel 149 (5745 MHz)", "チャネル 149 (5745 MHz) に切り替えました", "채널 149 (5745 MHz)로 전환되었습니다"));
            } else {
                setCh44Enabled(prevCh44);
                if (socialFreqValue != null) {
                    socialFreqValue.setText(socialFreqLabel(prevCh44));
                }
                chrome.say(L10n.tr(
                        "信道切换失败，请稍后重试或更新驱动",
                        "頻道切換失敗，請稍後重試或更新驅動",
                        "Channel switch failed; retry or update the driver",
                        "チャネル切替に失敗しました。再試行するかドライバを更新してください",
                        "채널 전환에 실패했습니다. 다시 시도하거나 드라이버를 업데이트해 주세요"));
            }
        });
    }

    /**
     * 未装驱动或当前加载的是旧版驱动时，以与应用内/系统仲裁弹窗一致的居中磨砂玻璃材质弹窗提示用户。
     * 点「更新驱动」/「安装驱动」会先写入目标信道，再直接拉起 {@link #startDriver()}，一次完成驱动更新与信道生效。
     */
    private void showChannelDriverDialog(boolean targetCh44, boolean installedOldDriver) {
        int titleColor = GlassDialog.titleColor(S);
        int subColor = GlassDialog.subColor(S);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));

        String title = installedOldDriver
                ? L10n.tr("需要先更新驱动", "需要先更新驅動", "Driver Update Required", "ドライバの更新が必要です", "드라이버 업데이트 필요")
                : L10n.tr("需要先安装驱动", "需要先安裝驅動", "Driver Installation Required", "ドライバのインストールが必要です", "드라이버 설치 필요");
        content.addView(chrome.text(title, 17, true, titleColor));

        String chName = targetCh44 ? "44 (5220 MHz)" : "149 (5745 MHz)";
        String body = installedOldDriver
                ? L10n.fmt(
                        "切换至信道 %s 需要先重新安装新版内核驱动（约 15 秒，期间 Wi-Fi 会短暂断开）。更新完成后将自动生效，后续切换信道可秒级完成。",
                        "切換至頻道 %s 需要先重新安裝新版核心驅動（約 15 秒，期間 Wi-Fi 會短暫斷開）。更新完成後將自動生效，後續切換頻道可秒級完成。",
                        "Switching to channel %s requires updating to the new kernel driver (~15s; Wi-Fi will disconnect briefly). The new channel will apply automatically once updated, and future switches will be instant.",
                        "チャネル %s に切り替えるには新しいカーネルドライバの再導入が必要です（約 15 秒、一時的に Wi-Fi が切断されます）。更新後に自動適用され、以降は即座に切り替えられます。",
                        "채널 %s(으)로 전환하려면 새 커널 드라이버를 다시 설치해야 합니다(약 15초, 잠시 Wi-Fi가 끊어집니다). 업데이트 후 자동 적용되며 이후 전환은 즉시 이루어집니다.",
                        chName)
                : L10n.fmt(
                        "切换至信道 %s 需要先安装新版内核驱动（约 15 秒，期间 Wi-Fi 会短暂断开）。是否现在安装驱动？",
                        "切換至頻道 %s 需要先安裝新版核心驅動（約 15 秒，期間 Wi-Fi 會短暫斷開）。是否現在安裝驅動？",
                        "Switching to channel %s requires installing the kernel driver first (~15s; Wi-Fi will disconnect briefly). Install now?",
                        "チャネル %s に切り替えるにはカーネルドライバのインストールが必要です（約 15 秒、一時的に Wi-Fi が切断されます）。今すぐインストールしますか？",
                        "채널 %s(으)로 전환하려면 먼저 커널 드라이버를 설치해야 합니다(약 15초, 잠시 Wi-Fi가 끊어집니다). 지금 설치할까요?",
                        chName);
        TextView msg = chrome.text(body, 13.5f, false, subColor);
        msg.setLineSpacing(0f, 1.3f);
        content.addView(msg, chrome.margins(10, 0));

        final Dialog[] ref = new Dialog[1];
        LinearLayout actions = chrome.row();
        TextView cancel = chrome.ghostButton(
                L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"),
                v -> {
                    if (ref[0] != null) {
                        ref[0].dismiss();
                    }
                });
        GlassDialog.styleDialogSecondary(chrome, S, cancel);

        String actionLabel = installedOldDriver
                ? L10n.tr("更新驱动", "更新驅動", "Update Driver", "ドライバを更新", "드라이버 업데이트")
                : L10n.tr("安装驱动", "安裝驅動", "Install Driver", "ドライバをインストール", "드라이버 설치");
        TextView confirm = chrome.mainButton(actionLabel, v -> {
            if (ref[0] != null) {
                ref[0].dismiss();
            }
            setCh44Enabled(targetCh44);
            if (socialFreqValue != null) {
                socialFreqValue.setText(socialFreqLabel(targetCh44));
            }
            startDriver();
        });
        GlassDialog.styleDialogPrimary(chrome, S, confirm);

        int btnH = chrome.dp(GlassDialog.DIALOG_BUTTON_HEIGHT_DP);
        LinearLayout.LayoutParams leftLp = chrome.mm(0, btnH, 1f);
        leftLp.rightMargin = chrome.dp(GlassDialog.DIALOG_BUTTON_GAP_DP);
        actions.addView(cancel, leftLp);
        actions.addView(confirm, chrome.mm(0, btnH, 1f));
        content.addView(actions, chrome.margins(18, 0));

        Dialog dialog = GlassDialog.create(host, chrome, content, false, 0.86f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        ref[0] = dialog;
        dialog.show();
    }

    private static String socialFreqLabel(boolean ch44) {
        return ch44
                ? L10n.tr("44 (海外)", "44 (海外)", "44 (Overseas)", "44 (海外)", "44 (해외)")
                : L10n.tr("149 (默认)", "149 (預設)", "149 (Default)", "149 (標準)", "149 (기본)");
    }
}
