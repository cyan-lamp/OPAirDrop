package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.SettingsScreen;
import com.oshare.airdrop.StackState;

import com.oshare.airdrop.App;
import com.oshare.airdrop.net.BleWakeScanner;
import com.oshare.airdrop.net.BootDriver;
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

    /**
     * 输入浮窗那张卡的圆角，单位 dp。
     *
     * <p>22 不是随便挑的：它就是 {@code Chrome.CARD_RADIUS}，页面里每一张卡的圆角。浮窗是从
     * 「保存位置」那一行里弹出来的，如果它比那一行所属的卡更圆或更方，看起来就像另一个 App 的
     * 控件飘在上面。同一档半径让它是「那张卡被拎起来了」，而不是「弹了个对话框」。
     *
     * <p>这里抄一份常量而不是直接读 {@code Chrome.CARD_RADIUS}，是因为那个字段是 private——
     * 页面与 Chrome 之间只走方法，不互相翻对方的常量表。要改就两处一起改，注释互相指着。
     */
    private static final float SHEET_RADIUS_DP = 22f;

    /**
     * 弹窗玻璃的模糊半径，dp——交给 {@link PanelGlass#radius}（收物理像素，过 dp()）。
     *
     * <p>20 这档原来在 RealtimeBlurView 上是 5 的四倍：浮窗是 86% 屏宽、一两百 dp 高的一
     * 整块，背后是整页文字，太浅的半径只够把字糊成灰色轮廓，人眼仍认得出哪一行。换成系统
     * 模糊之后单位不同了，但「这一张卡要够糊才算一张卡」的结论不变，20dp 起步。
     */
    private static final float SHEET_BLUR_RADIUS = 20f;

    /**
     * 浮窗里输入框、取消、保存三件东西的底色不透明度，单位 0-255。
     *
     * <p>0xBF = 191 ≈ 75%。这三块原来是实底（{@code cardHi} / {@code accent} 原样），压在
     * 一片强模糊的霜面上显得像贴上去的三张纸；给到 75%，霜面的明暗能从底下透上来一点，它们
     * 才像长在这张卡上的一层。
     */
    private static final int SHEET_CONTROL_ALPHA = 0xBF;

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
    private TextView exclusive5gValue;
    private TextView bleWakeValue;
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
        body.addView(driverCard(), chrome.margins(0, 8));
        body.addView(autoBootCard(), chrome.margins(0, 8));

        // STA 共存已由驱动层自动处理（2.4 GHz DBS + 5 GHz 149 SCC + 5 GHz 非 DFS MCC）；
        // 针对物理上无法避免的 5 GHz 异频（非 149）/ DFS 冲突，提供传输期按需独占射频开关。
        body.addView(chrome.sectionTitle(L10n.tr("无线共存", "無線共存", "Wireless coexistence", "ワイヤレス共存", "무선 공존")), chrome.margins(6, 0));
        body.addView(exclusive5gCard(), chrome.margins(0, 8));

        body.addView(chrome.sectionTitle(L10n.tr("省电策略", "省電策略", "Power saving", "省電力", "절전 정책")), chrome.margins(6, 0));
        body.addView(bleWakeCard(), chrome.margins(0, 8));

        body.addView(chrome.sectionTitle(L10n.tr("通知管理", "通知管理", "Notifications", "通知管理", "알림 관리")), chrome.margins(6, 0));
        body.addView(liveAutoCloseCard(), chrome.margins(0, 8));

        // 接收文件保存位置原先在设置页的「接收」里。那一块撤了，但这一项是唯一还在用的接收设置，
        // 于是单独拎出来放在这里：它和驱动/射频一样是「按了就换行为」的东西，留一席之地。
        body.addView(chrome.sectionTitle(L10n.tr("保存位置", "儲存位置", "Save location", "保存先", "저장 위치")), chrome.margins(6, 0));
        body.addView(directoryCard(), chrome.margins(0, 8));

        // 设备显示：原来在设置页叫「设备」，是一行文本设置（对端看到的名字）。它是「改完对端
        // 立刻读到什么」的行为，和这一页其余「拨一下就换行为」的东西同类，于是搬过来。原先还有
        // 第二行改机型，已撤——理由见 deviceCard()。
        body.addView(chrome.sectionTitle(L10n.tr("设备显示", "裝置顯示", "Device display", "デバイス表示", "기기 표시")), chrome.margins(6, 0));
        body.addView(deviceCard(), chrome.margins(0, 8));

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
        driverBusy = DriverSetup.running();
        StackState.State state = StackState.read(filesDir());
        // stop 不清回执文件：卸载后 stack-state 里还是那行「stack up」，boot 又没变，于是按回执
        // 读出来仍是「已就绪」——刚好说反。用一份持久标记记住「人按过卸载且成功」，重画时以它
        // 为准，直到下一次装成功才清掉。安装只会置回，不会凭空冒出「已就绪」。
        boolean uninstalled = uninstalled();
        boolean updateAvail = !driverBusy && !uninstallBusy && !uninstalled
                && DriverSetup.driverUpdateAvailable(host);
        LinearLayout card = chrome.card();

        LinearLayout head = chrome.row();
        head.addView(chrome.text(L10n.tr("内核驱动", "核心驅動", "Kernel driver", "カーネルドライバ", "커널 드라이버"), 16, true, S.text),
                chrome.mm(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        driverPill = chrome.statusPill(
                driverBusy ? L10n.tr("正在装", "安裝中", "Installing", "インストール中", "설치 중")
                        : uninstallBusy ? L10n.tr("正在卸", "卸載中", "Uninstalling", "削除中", "제거 중")
                        : uninstalled ? L10n.tr("未安装", "未安裝", "Not installed", "未インストール", "미설치")
                        : updateAvail ? L10n.tr("有新驱动", "有新驅動", "Update available", "更新あり", "업데이트 있음")
                        : standingLabel(state),
                driverBusy || uninstallBusy || updateAvail ? S.accent
                        : uninstalled ? S.gray : standingColor(state));
        head.addView(driverPill);
        card.addView(head);

        boolean installedNow = !uninstalled && state.up();
        String noteText;
        int noteInk;
        if (driverBusy) {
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
        card.addView(driverNote);

        // 卸载在左、安装在右，同一行各占一半：卸载是「回到原厂」的退路，装是常规动作。
        // 未安装或装/卸进行中时禁用卸载按钮，防止误点或并发操作内核模块。
        card.setClipChildren(false);
        card.setClipToPadding(false);
        LinearLayout actions = chrome.row();
        actions.setClipChildren(false);
        actions.setClipToPadding(false);
        uninstallButton = chrome.ghostButton(
                uninstallBusy
                        ? L10n.tr("正在卸…", "卸載中…", "Uninstalling…", "削除中…", "제거 중…")
                        : L10n.tr("卸载", "卸載", "Uninstall", "アンインストール", "제거"),
                view -> startUninstall());
        driverButton = chrome.mainButton(
                driverBusy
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
        card.addView(actions, chrome.mm(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT, 0f));
        boolean busy = driverBusy || uninstallBusy;
        boolean canUninstall = !busy && installedNow;
        uninstallButton.setEnabled(canUninstall);
        uninstallButton.setAlpha(canUninstall ? 1f : 0.45f);
        driverButton.setEnabled(!busy);
        driverButton.setAlpha(busy ? 0.5f : 1f);

        // 仅在异常/安装失败时展示底层回执原文，正常已就绪或未安装时保持卡片清爽。
        boolean showReceipt = !uninstalled && state.present() && !state.stale() && !state.up();
        driverReceipt = chrome.caption(receiptText(state));
        driverReceipt.setTextColor(receiptColor(state));
        driverReceipt.setPadding(0, chrome.dp(10), 0, 0);
        driverReceipt.setVisibility(showReceipt ? View.VISIBLE : View.GONE);
        card.addView(driverReceipt);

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
            chrome.setPill(driverPill, L10n.tr("正在装", "安裝中", "Installing", "インストール中", "설치 중"), S.accent);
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
            chrome.setPill(driverPill, L10n.tr("正在卸", "卸載中", "Uninstalling", "削除中", "제거 중"), S.accent);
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

    private View autoBootCard() {
        LinearLayout card = chrome.rowCard();
        boolean on = BootDriver.enabled(host);

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        autoBootValue = chrome.text(onOff(on), 14, false, S.textDim);
        trailing.addView(autoBootValue);

        SettingsPage.DoubleChevronView chevron = new SettingsPage.DoubleChevronView(host, S.textDim);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                chrome.dp(14), chrome.dp(18));
        chevronLp.leftMargin = chrome.dp(6);
        trailing.addView(chevron, chevronLp);

        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("开机自动加载驱动", "開機自動載入驅動", "Auto-load driver on boot", "起動時にドライバを自動読込", "부팅 시 드라이버 자동 로드"),
                L10n.tr("开机解锁后后台静默建链", "開機解鎖後背景靜默建鏈", "Silently bring up AWDL after unlocking", "起動後のロック解除時にバックグラウンドで自動構築", "부팅 후 잠금 해제 시 백그라운드에서 자동 구성"),
                trailing);
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> showToggleOptionDropdown(
                card, row,
                BootDriver.enabled(host),
                L10n.tr("设备重启后需手动在上方点击安装驱动", "裝置重啟後需手動在上方點擊安裝驅動", "Manually tap Install above after each reboot", "再起動後に上から手動でドライバをインストールします", "재부팅 후 위에서 수동으로 드라이버를 설치해야 합니다"),
                L10n.tr("开机解锁后后台静默加载驱动并自动休眠省电（请确保系统已允许本应用自启动）", "開機解鎖後背景靜默載入驅動並自動休眠省電（請確保系統已允許本應用自啟動）", "Silently loads the driver after unlocking and sleeps to save battery (ensure auto-start is allowed)", "ロック解除後にドライバを自動読込して省電力待機します（自動起動を許可してください）", "잠금 해제 후 백그라운드에서 드라이버를 로드하고 절전 대기합니다(자동 실행 허용 필요)"),
                opt -> {
                    BootDriver.setEnabled(host, opt);
                    if (autoBootValue != null) {
                        autoBootValue.setText(onOff(opt));
                    }
                }));
        return card;
    }

    private View exclusive5gCard() {
        LinearLayout card = chrome.rowCard();
        boolean on = RadioSession.transferExclusive5gEnabled(host);

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        exclusive5gValue = chrome.text(onOff(on), 14, false, S.textDim);
        trailing.addView(exclusive5gValue);

        SettingsPage.DoubleChevronView chevron = new SettingsPage.DoubleChevronView(host, S.textDim);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                chrome.dp(14), chrome.dp(18));
        chevronLp.leftMargin = chrome.dp(6);
        trailing.addView(chevron, chevronLp);

        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("传大文件时临时断开冲突 5G Wi-Fi", "傳大檔案時暫時中斷衝突 5G Wi-Fi", "Pause conflicting 5 GHz Wi-Fi for large files", "大容量転送時に競合する 5GHz Wi-Fi を一時切断", "대용량 전송 시 충돌하는 5GHz Wi-Fi 일시 해제"),
                L10n.tr("避免异频或窄频宽 5G Wi-Fi 拖慢速度，传完自动恢复", "避免異頻或窄頻寬 5G Wi-Fi 拖慢速度，傳完自動恢復", "Prevents off-channel or narrow 5 GHz Wi-Fi slowdown; reconnects automatically", "異チャネル・狭帯域 5GHz Wi-Fi による速度低下を防ぎ、完了後に自動復帰", "다른 채널·협대역 5GHz Wi-Fi 속도 저하를 방지하고 완료 후 자동 복구"),
                trailing);
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> showToggleOptionDropdown(
                card, row,
                RadioSession.transferExclusive5gEnabled(host),
                true,
                L10n.tr("全程保持 Wi-Fi 不断开，连接异频或 149 信道窄频宽（<80 MHz）5G Wi-Fi 时走共存模式（速度可能明显下降）", "全程保持 Wi-Fi 不中斷，連線異頻或 149 頻道窄頻寬（<80 MHz）5G Wi-Fi 時走共存模式（速度可能明顯下降）", "Keep Wi-Fi connected throughout; uses coexistence mode on off-channel or narrow (<80 MHz) ch 149 5 GHz Wi-Fi (may reduce speed)", "常に Wi-Fi 接続を維持します。異チャネルや狭帯域（<80 MHz）5GHz 接続時は共存モードになり速度が低下する場合があります", "항상 Wi-Fi 연결을 유지합니다. 다른 채널 또는 협대역(<80 MHz) 5GHz Wi-Fi에서는 공존 모드로 동작해 속도가 느려질 수 있습니다"),
                L10n.tr("连接非 149 信道 5G Wi-Fi（含 DFS）或 149 信道窄频宽（<80 MHz）Wi-Fi 传输 ≥50 MB 大文件时，临时断开 Wi-Fi 跑满速，传完自动重连（<50 MB 小文件及 2.4G / 6G / 149 信道 80 MHz Wi-Fi 不受影响）", "連線非 149 頻道 5G Wi-Fi（含 DFS）或 149 頻道窄頻寬（<80 MHz）Wi-Fi 傳輸 ≥50 MB 大檔案時，暫時中斷 Wi-Fi 跑滿速，傳完自動重連（<50 MB 小檔案及 2.4G / 6G / 149 頻道 80 MHz Wi-Fi 不受影響）", "Temporarily disconnects conflicting 5 GHz Wi-Fi (non-ch 149, DFS, or <80 MHz) for ≥50 MB transfers to run at full speed, then reconnects (2.4/6 GHz, 80 MHz ch 149, and <50 MB files are unaffected)", "非 149ch（DFS 含む）や狭帯域（<80 MHz）の 5GHz Wi-Fi 接続時に 50 MB 以上を転送する際、一時切断して最高速で転送し完了後に自動再接続します（2.4/6GHz・149ch 80MHz・50MB 未満は影響なし）", "비-149채널(DFS 포함) 또는 협대역(<80 MHz) 5GHz Wi-Fi에서 50 MB 이상 파일 전송 시 일시 해제하여 최대 속도로 전송 후 자동 재연결합니다(2.4/6GHz, 149ch 80MHz 및 50 MB 미만 파일은 영향 없음)"),
                opt -> {
                    RadioSession.setTransferExclusive5g(host, opt);
                    if (exclusive5gValue != null) {
                        exclusive5gValue.setText(onOff(opt));
                    }
                }));
        return card;
    }

    private View bleWakeCard() {
        LinearLayout card = chrome.rowCard();
        boolean on = BleWakeScanner.enabled(host);

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        bleWakeValue = chrome.text(onOff(on), 14, false, S.textDim);
        trailing.addView(bleWakeValue);

        SettingsPage.DoubleChevronView chevron = new SettingsPage.DoubleChevronView(host, S.textDim);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                chrome.dp(14), chrome.dp(18));
        chevronLp.leftMargin = chrome.dp(6);
        trailing.addView(chevron, chevronLp);

        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("BLE 按需唤醒（省电）", "BLE 按需喚醒（省電）", "BLE wake-on-demand (power saving)", "BLE オンデマンド起動（省電力）", "BLE 온디맨드 깨우기(절전)"),
                L10n.tr("亮屏待机休眠 AWDL，检测到 Apple 设备分享时秒级唤醒", "亮屏待機休眠 AWDL，偵測到 Apple 裝置分享時秒級喚醒", "Sleeps AWDL while idle and wakes instantly when a nearby Apple device shares", "待機中は AWDL をスリープし、Apple デバイスの共有を検知すると瞬時に起動", "대기 중 AWDL을 절전하고 Apple 기기 공유 감지 시 즉시 깨우기"),
                trailing);
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> showToggleOptionDropdown(
                card, row,
                BleWakeScanner.enabled(host),
                true,
                L10n.tr("亮屏开接收时全程保持 AWDL 常醒（最快发现，功耗较高）", "亮屏開接收時全程保持 AWDL 常醒（最快發現，功耗較高）", "Keep AWDL always awake while receiving (fastest discovery, higher battery use)", "受信中は常に AWDL を維持します（最速検知、消費電力増）", "수신 중 AWDL을 항상 깨워 둡니다(가장 빠른 탐색, 배터리 소모 증가)"),
                L10n.tr("仅开蓝牙硬件过滤待机，检测到附近 Apple 设备打开隔空投送时自动唤醒（对齐原生 iOS，省电）", "僅開藍牙硬體過濾待機，偵測到附近 Apple 裝置開啟 AirDrop 時自動喚醒（對齊原生 iOS，省電）", "Idle with Bluetooth hardware filter only; wakes automatically when a nearby Apple device opens AirDrop (matches native iOS, saves battery)", "Bluetooth ハードウェアフィルタのみで待機し、近くの Apple デバイスが AirDrop を開くと自動起動します（iOS と同等、省電力）", "블루투스 하드웨어 필터로만 대기하다 근처 Apple 기기가 AirDrop을 열면 자동 깨우기(iOS와 동일, 절전)"),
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
        return card;
    }

    private View liveAutoCloseCard() {
        LinearLayout card = chrome.rowCard();
        boolean on = LiveCard.autoCloseEnabled(host);

        LinearLayout trailing = chrome.row();
        trailing.setGravity(Gravity.CENTER_VERTICAL);
        liveAutoCloseValue = chrome.text(onOff(on), 14, false, S.textDim);
        trailing.addView(liveAutoCloseValue);

        SettingsPage.DoubleChevronView chevron = new SettingsPage.DoubleChevronView(host, S.textDim);
        LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                chrome.dp(14), chrome.dp(18));
        chevronLp.leftMargin = chrome.dp(6);
        trailing.addView(chevron, chevronLp);

        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("流体云自动关闭", "流體雲自動關閉", "Auto-dismiss Live Alerts", "ライブアラートを自動で閉じる", "라이브 알림 자동 닫기"),
                L10n.tr("发送或接收完成卡 5 秒后自动销卡", "傳送或接收完成卡 5 秒後自動銷卡", "Auto-dismiss completed transfer cards after 5 seconds", "送受信完了カードを 5 秒後に自動で閉じます", "송수신 완료 카드를 5초 후 자동으로 닫습니다"),
                trailing);
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, () -> showToggleOptionDropdown(
                card, row,
                LiveCard.autoCloseEnabled(host),
                L10n.tr("完成卡常驻流体云，需手动点击「完成」或「打开文件」后关闭", "完成卡常駐流體雲，需手動點擊「完成」或「開啟檔案」後關閉", "Keep completed card in Live Alerts until you tap Done or Open file", "完了カードは「完了」または「ファイルを開く」をタップするまで表示し続けます", "완료 카드를 '완료' 또는 '파일 열기'를 누를 때까지 라이브 알림에 유지합니다"),
                L10n.tr("发送或接收完成卡弹出 5 秒后自动销卡，不再占用流体云胶囊", "傳送或接收完成卡彈出 5 秒後自動銷卡，不再佔用流體雲膠囊", "Dismiss completed send/receive cards automatically after 5 seconds", "完了カード表示から 5 秒後に自動で閉じ、カプセルを占有しません", "완료 카드 표시 5초 후 자동으로 닫아 라이브 알림 공간을 비웁니다"),
                opt -> {
                    LiveCard.setAutoCloseEnabled(host, opt);
                    if (liveAutoCloseValue != null) {
                        liveAutoCloseValue.setText(onOff(opt));
                    }
                }));
        return card;
    }

    private interface BooleanConsumer {
        void accept(boolean value);
    }

    private void showToggleOptionDropdown(View anchor, View rowView, boolean current,
                                          String offDesc, String onDesc,
                                          BooleanConsumer onSelect) {
        showToggleOptionDropdown(anchor, rowView, current, false, offDesc, onDesc, onSelect);
    }

    private void showToggleOptionDropdown(View anchor, View rowView, boolean current,
                                          boolean defaultOn,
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
        rowHighlight.setCornerRadius(chrome.dp(22));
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
        String[] labels = defaultOn
                ? new String[]{
                        L10n.tr("关闭", "關閉", "Off", "オフ", "꺼짐"),
                        L10n.tr("打开（默认）", "開啟（預設）", "On (default)", "オン（デフォルト）", "켜짐(기본값)")}
                : new String[]{
                        L10n.tr("关闭（默认）", "關閉（預設）", "Off (default)", "オフ（デフォルト）", "꺼짐(기본값)"),
                        L10n.tr("打开", "開啟", "On", "オン", "켜짐")};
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
            chrome.setPill(driverPill, standingLabel(state), standingColor(state));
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
                return S.green;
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

    /**
     * 设备显示：对端在列表里看到的名字。
     *
     * <p>名字空着的时候对端读到的是这台手机在系统里的名字（设置 → 关于手机 → 设备名称，
     * 蓝牙广播的也是它；{@code Listener.systemName} 的兜底链，和 Rust 那边
     * {@code settings::name} 是同一条），副标题要把「此刻真正生效的那个值」写出来，否则空行
     * 会被读成「对端什么都看不到」。
     *
     * <p># 这里原本还有第二行，改「对端看到的机型」，已经撤掉
     *
     * <p>撤的理由不是嫌多，是<b>它下面没有东西可改</b>：机型这一项的全部作用就是喂
     * {@code /Ask} 的应答和名字的兜底，而这两处读的是同一张设置表；改了它，对端看到的
     * 列表条目里的名字会跟着变——一个「机型」输入框悄悄改掉了「名字」，这比没有这个框更
     * 容易让人困惑。真正要改名字的人用上面那一行就够，剩下的人要的是系统报的那个型号。
     * {@code device.model} 这个键留在设置表里（Rust 侧、协议应答都还读它），只是这一页不再
     * 提供修改入口。
     */
    private View deviceCard() {
        LinearLayout card = chrome.rowCard();

        TextView[] nameSub = new TextView[1];
        LinearLayout nameRow = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("对端看到的名字", "對方看到的名稱", "Name shown to peers", "相手に通知される名前", "상대방에게 표시되는 이름"),
                nameLine(),
                chrome.text("›", 20, true, S.textDim), nameSub);
        nameDisplayValue = nameSub[0];
        chrome.addRow(card, nameRow, chrome.rowHeight());
        // 卡片里只剩这一行，四个角都给满：CORNERS_TOP/BOTTOM 是给「上下两行拼一张卡」用的，
        // 单行用它会得到一对平角压在卡片圆角上。
        chrome.setRowAction(nameRow, true, Scheme.CORNERS_ALL,
                () -> askSetting("device.name",
                        L10n.tr("对端看到的名字", "對方看到的名稱", "Name shown to peers", "相手に通知される名前", "상대방에게 표시되는 이름"),
                        L10n.tr("留空则用系统设备名（蓝牙名称）", "留空則使用系統裝置名稱（藍牙名稱）", "Leave blank to use system device name", "空欄の場合はシステムのデバイス名を使用", "비워 두면 시스템 기기 이름 사용"),
                        () -> {
                            if (nameDisplayValue != null) {
                                nameDisplayValue.setText(nameLine());
                            }
                        }));
        return card;
    }

    /** 对端此刻会读到的名字；名字留空时注明它其实是系统设备名。 */
    private String nameLine() {
        String shown = listener.peerName();
        if (!storedText("device.name").isEmpty()) {
            return shown;
        }
        return L10n.fmt(
                "%s（名字留空，用的是系统设备名）",
                "%s（名稱留空，使用系統裝置名稱）",
                "%s (system device name)",
                "%s（空欄のためシステム名を使用）",
                "%s (시스템 기기 이름 사용)",
                shown);
    }

    /** 一行存下来的原文（去空白）；表读不出来或没这一行就是空串。 */
    private String storedText(String key) {
        SettingsScreen fresh = settingsNow();
        SettingsScreen.Setting setting = fresh == null ? null : fresh.setting(key);
        return setting == null ? "" : setting.value().trim();
    }

    private TextView directoryValue;

    private View directoryCard() {
        LinearLayout card = chrome.rowCard();
        TextView[] sub = new TextView[1];
        LinearLayout row = chrome.featureRow(
                IconView.NO_ICON,
                L10n.tr("接收文件保存位置", "接收檔案儲存位置", "Received files folder", "受信ファイルの保存先", "수신 파일 저장 위치"),
                directoryLine(),
                chrome.text("›", 20, true, S.textDim), sub);
        directoryValue = sub[0];
        chrome.addRow(card, row, chrome.rowHeight());
        chrome.setRowAction(row, true, Scheme.CORNERS_ALL, this::askDirectory);
        return card;
    }

    /** 目录那行的副标题：填了就显示自定义路径，留空时展示当前默认保存目录。 */
    private String directoryLine() {
        // 现读盘，不依赖构造时那份 screen：保存之后要立刻显示新值，而 screen 是 final 的旧快照。
        SettingsScreen fresh = settingsNow();
        SettingsScreen.Setting setting = fresh == null ? null : fresh.setting("receive.directory");
        String value = setting == null ? "" : setting.value().trim();
        return value.isEmpty()
                ? L10n.tr(
                        "DCIM/AirDrop（媒体）· Download/AirDrop（其他）",
                        "DCIM/AirDrop（媒體）· Download/AirDrop（其他）",
                        "DCIM/AirDrop (media) · Download/AirDrop (other)",
                        "DCIM/AirDrop（メディア）· Download/AirDrop（その他）",
                        "DCIM/AirDrop(미디어) · Download/AirDrop(기타)")
                : value;
    }

    /** 弹一个输入框改保存位置；框里是存下来的原文，不是加了说明的副标题。 */
    private void askDirectory() {
        askSetting("receive.directory",
                L10n.tr("接收文件保存位置", "接收檔案儲存位置", "Received files folder", "受信ファイルの保存先", "수신 파일 저장 위치"),
                L10n.tr("留空则按文件类型分目录保存", "留空則依檔案類型分目錄儲存", "Leave blank to sort by file type", "空欄の場合はファイル種別ごとに保存", "비워 두면 파일 유형별 기본 폴더에 저장"),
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
    private void askSetting(String key, String title, String hint, Runnable onSaved) {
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

        Dialog dialog = GlassDialog.create(host, chrome, content, true, 0.86f,
                ViewGroup.LayoutParams.WRAP_CONTENT);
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
        dialog.show();
    }

    /**
     * 浮窗那张卡：玻璃打底，内容压在上面。
     *
     * <p>模糊与 SendActivity 的面板同一套（{@link PanelGlass}，系统 GPU 合成，评审 4.2
     * 的「两套模糊圆角弹窗」在此合并）。卡片本体先是一块圆角实底——拿不到系统玻璃时它
     * 就是卡片本身，读得清；拿到玻璃后 background 被模糊 Drawable 顶掉，再叠一层圆角
     * 半透明染色保可读性（见 {@link #installSheetGlass}）。
     */
    private View sheet(String title, EditText field, String key, Runnable onSaved, Dialog dialog) {
        int radius = chrome.dp(SHEET_RADIUS_DP);

        LinearLayout content = chrome.column();
        content.setPadding(chrome.dp(22), chrome.dp(20), chrome.dp(22), chrome.dp(18));
        content.addView(chrome.text(title, 17, true, S.text));
        // 输入框与两颗按钮的底色统一压到 75%（见 washControl）。圆角沿用 Chrome 里
        // darkInput / ghostButton / mainButton 各自那一档（14 / 16 / 16），不顺手统一成一个
        // 数：14 的输入框配 16 的按钮，两个角不一样圆，上下挨着就看得出来。
        washControl(field, S.cardHi, 14);
        content.addView(field, chrome.margins(14, 0));

        LinearLayout actions = chrome.row();
        TextView cancel = chrome.ghostButton(L10n.tr("取消", "取消", "Cancel", "キャンセル", "취소"), view -> dialog.dismiss());
        TextView save = chrome.mainButton(L10n.tr("保存", "儲存", "Save", "保存", "저장"), view -> {
            // 先关窗再写：写成功了要弹一条「已保存」，而那条提示挂在主界面的通知条上，
            // 浮窗还盖着的时候它会被挡在下面。
            dialog.dismiss();
            saveSetting(key, field.getText().toString(), onSaved);
        });
        washControl(cancel, S.cardHi, 16);
        washControl(save, S.accent, 16);
        LinearLayout.LayoutParams cancelLp = chrome.mm(0, chrome.dp(46), 1f);
        cancelLp.rightMargin = chrome.dp(10);
        actions.addView(cancel, cancelLp);
        actions.addView(save, chrome.mm(0, chrome.dp(46), 1f));
        content.addView(actions, chrome.margins(18, 0));

        // 卡片本体：圆角实底打底——拿不到系统玻璃时它就是卡片本身，读得清。拿到玻璃后
        // 这张底会被模糊 Drawable 顶掉（见 installSheetGlass），所以两条路都读得清。
        FrameLayout card = new FrameLayout(host);
        GradientDrawable base = new GradientDrawable();
        base.setCornerRadius(radius);
        base.setColor(S.card);
        card.setBackground(base);

        // 玻璃在卡片 attach 出自己的 ViewRootImpl 之后装（PanelGlass 从 ViewRootManager
        // 拿模糊 Drawable，而那要等窗口挂上）——attach 回调里再 post 一拍，窗口就绪。
        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                card.post(() -> installSheetGlass(card));
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
            }
        });

        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return card;
    }

    /**
     * 给弹窗卡片装系统级模糊（评审 4.2 的「两套模糊圆角弹窗」合并：与 SendActivity 的
     * 面板同一套 {@link PanelGlass}，模糊走 GPU 合成，不再是 {@link RealtimeBlurView} 的
     * 应用层逐帧采样）。
     *
     * <p>必须在窗口真正 show 之后调用——{@link PanelGlass} 要从 {@code ViewRootManager} 拿
     * 模糊 Drawable，而那要等卡片 attach 出自己的 ViewRootImpl。拿不到就什么都不做：卡片
     * 留在圆角实底上，读得清，只是不是玻璃。
     */
    private void installSheetGlass(FrameLayout card) {
        int radius = chrome.dp(SHEET_RADIUS_DP);
        PanelGlass glass = PanelGlass.attach(card);
        if (glass == null) {
            Log.i(TAG, "sheet glass: unavailable, solid background");
            return;
        }
        boolean round = glass.corners(radius, radius);
        boolean blur = glass.radius(chrome.dp(SHEET_BLUR_RADIUS));
        card.setBackground(glass.drawable());
        // 可读性染色：玻璃是透的，标题和按钮之间的空隙会直接露出桌面。叠一层圆角半透明
        // （与原来 RealtimeBlurView 那层 tint 同色同值），放在 setForeground 上——背景位
        // 已经被模糊 Drawable 占了。
        GradientDrawable tint = new GradientDrawable();
        tint.setCornerRadius(radius);
        tint.setColor((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        card.setForeground(tint);
        Log.i(TAG, "sheet glass: " + glass.source() + " radius=" + chrome.dp(SHEET_BLUR_RADIUS)
                + (blur ? "" : "(rejected)") + " corner=" + radius + (round ? "" : "(rejected)"));
    }

    /** 浮窗的宽度：屏宽的 86%。窗口和内容测量必须用同一个数，差一点量出来的高度就是错的。 */
    private int sheetWidth() {
        return (int) (host.getResources().getDisplayMetrics().widthPixels * 0.86f);
    }


    /**
     * 把浮窗里一件控件的实底换成 75% 不透明的同色底，圆角不变。
     *
     * <p># 为什么重新画一张，而不是改原来那张
     *
     * <p>{@code GradientDrawable} 只进不出：{@code setColor} 之后没有 {@code getColor}，读不回
     * {@code darkInput} / {@code ghostButton} / {@code mainButton} 当时填的是哪个色。而这三个
     * 颜色都有出处（{@link Scheme#cardHi}、{@link Scheme#accent}），调用方本来就拿着——直接再
     * 画一张，比给 Chrome 加三个「带 alpha」的重载干净：那三个重载只有这里会用。
     *
     * <p># 为什么只改这三件
     *
     * <p>设置页、关于页里的同一个 {@code darkInput} 仍然是不透明实底。它们底下没有霜面，压到
     * 75% 只会把页面底色透出来，看起来像没画完。这一条限定在浮窗内。
     *
     * @param control  输入框或按钮
     * @param color    它原来的实底色（只看低 24 位）
     * @param radiusDp 圆角，必须和控件原来那一档一致（14 是输入框、16 是按钮）
     */
    private void washControl(View control, int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor((color & 0x00FFFFFF) | SHEET_CONTROL_ALPHA << 24);
        control.setBackground(bg);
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
}
