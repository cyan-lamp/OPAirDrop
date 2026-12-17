package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.FeaturePage;
import com.oshare.airdrop.ui.GlassDialog;
import com.oshare.airdrop.ui.HomePage;
import com.oshare.airdrop.ui.IconView;
import com.oshare.airdrop.receive.Listener;
import com.oshare.airdrop.receive.LiveCard;
import com.oshare.airdrop.hook.Lsp;
import com.oshare.airdrop.receive.Notices;
import com.oshare.airdrop.ui.NotificationGuideDialog;
import com.oshare.airdrop.ui.RealtimeBlurView;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.ui.SettingsFile;
import com.oshare.airdrop.ui.SettingsPage;
import com.oshare.airdrop.ui.SnapPager;
import com.oshare.airdrop.ui.SplashOverlay;
import com.oshare.airdrop.net.HotspotState;
import com.oshare.airdrop.net.StackKeeper;
import com.oshare.airdrop.ui.Ui;
import com.oshare.airdrop.ui.UiPrefs;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;

/**
 * 应用外壳：三页横向翻页，一块顶部霜面，一颗浮动标题胶囊，一条浮动导航胶囊。
 *
 * <p># 层级为什么是这个顺序
 *
 * <p>{@code FrameLayout root → SnapPager（铺满）→ frostVeil → noticeWrap → topBar → navBar}。
 * 顺序就是 z 序：霜面盖在内容上，标题胶囊盖在霜面上，导航胶囊在最上层。翻页器必须是最底
 * 层的那一个，因为它同时是模糊的**捕获根**——{@link RealtimeBlurView#setCaptureRoot} 会把
 * 它的 {@code RenderNode} 离线录一遍再模糊。捕获根不能是浮动面板的祖先，否则录制会重入到
 * 自己（"Recording currently in progress"），所以面板是它的兄弟，不是它的子节点。
 *
 * <p># 三处的模糊是同一张配方
 *
 * <p>顶部遮罩、标题胶囊、导航胶囊的模糊参数逐项相同：{@code blurRadius 5f}、liquid-glass
 * 饱和提升、对角高光、不透明度 240、同一种染色。差一项就会露馅——底部胶囊比顶部通透时，
 * 两块玻璃读起来是两种材料。
 *
 * <p># 一切边界都跟着滚动
 *
 * <p>静止在页顶时，标题胶囊只有文字，没有边框、没有阴影、没有霜面；正文往上滚过 28dp 的
 * 过程中，霜面、双边描边、投影一起长出来，滚回顶部再一起退掉。这不是装饰：一页正文顶到
 * 状态栏下面时，没有这层霜，字会从时钟底下穿过去。
 *
 * <p># 只有两页会重画
 *
 * <p>接收端状态一变，首页和功能页都要重画；设置页不重画，因为那里可能有改了一半还没保存的
 * 输入，而状态变化恰好会在人正打字的时候发生。切走时它才被丢掉，回来时按最新读一次表。
 */
public final class MainActivity extends Activity {
    /** 底栏三格，顺序就是页序。 */
    private static String[] tabTitles() {
        return new String[] {
            L10n.tr("首页", "首頁", "Home", "ホーム", "홈"),
            L10n.tr("功能", "功能", "Features", "機能", "기능"),
            L10n.tr("设置", "設定", "Settings", "設定", "설정")
        };
    }

    private static final int TAB_COUNT = 3;

    /**
     * 底栏三格的图标，用 NAV_ 那一组而不是页内那组。
     *
     * <p>页内的图标是 44dp 图标砖里的 22dp 图形，四周有主色底托着，线条可以细；底栏一格里
     * 只有 22dp 见方，没有底托，同一个图形缩到这儿会糊成一团。NAV_ 那三个是按 22dp 重画的：
     * 房子（首页）、三条滑杆（功能页全是开关）、齿轮（设置）。
     */
    private static final int[] TAB_ICONS = {
            IconView.NAV_HOME, IconView.NAV_FEATURE, IconView.NAV_SETTINGS};

    /** 重建（换深浅色、字体大小、旋转）之后停回原来那一页。 */
    private static final String KEY_TAB = "tab";

    /**
     * 「这次是被人点名下叫来的，权限可以问得强硬一点」。
     *
     * <p>只有一个发送方：控制中心的【AirDrop】磁贴。它是 Service，自己弹不出权限框，只能把人
     * 送到这一页；而它传过来的这个标记，就是「他刚点了开」这件事的唯一凭据——有了它，系统已经
     * 不再弹的那些权限可以被直接落到设置页，而没有它就只能弹框，不能把人扔进设置。
     */
    public static final String EXTRA_PERMISSIONS = "ask_permissions";

    /**
     * 从磁贴进来，而且落点要是功能页。
     *
     * <p>磁贴只控制应用层的监听，它不建内核栈——建栈要关二十五秒 Wi-Fi，那只有功能页那个按钮
     * 该做（理由见 {@code StackKeeper} 的类注释）。于是「开着监听，但 {@code awdltun0} 不在」
     * 这一种状态需要一个去处：人点磁贴，就把人送到唯一能解决它的那一页，而不是让他对着一个
     * 亮着却谁也看不见的开关猜。
     */
    public static final String EXTRA_FEATURE = "open_feature";

    /**
     * 「应用在前台」的标记文件名。
     *
     * <p>放在 {@code files/} 下，root 侧那个解冻看护者只 {@code stat} 它一下：存在就是在
     * 前台，不必打开、不必解析。名字与 {@code awdl-stack.sh} 里的 {@code FOREGROUND_FLAG}
     * 是同一个词。
     */
    public static final String FOREGROUND_FLAG = "foreground";

    private Listener listener;
    /** 当前这套配色。深色与浅色各一张表，见 {@link Scheme}。 */
    private Scheme S;
    private Chrome chrome;

    private FrameLayout root;
    private SnapPager pager;
    private FrameLayout[] pages;

    /** 顶部全宽霜面：从屏幕顶端铺到胶囊底边再往下一个胶囊高。 */
    private RealtimeBlurView frostVeil;
    private RealtimeBlurView topBlur;
    private RealtimeBlurView navBlur;
    private RealtimeBlurView noticeBlur;

    private FrameLayout topBar;
    private View topDivider;
    private FrameLayout navBar;
    private LinearLayout navContent;
    private FrameLayout noticeWrap;
    private TextView noticeBar;
    private LinearLayout tabsRow;
    private View[] tabIndicators;
    private IconView[] tabIcons;
    private TextView[] tabLabels;

    private String visualSig;

    private int currentTab;
    private int insetTop;
    private int insetBottom;

    /** 标题边界的当前进度 [0..1]，用来跳过重复写入。 */
    private float topEdge = -1f;
    /** 导航胶囊此刻是展开还是收起。 */
    private boolean navShown = true;
    /** 收起 / 展开那一口气泡动画。触摸驱动的形变要能把它掐掉。 */
    private ValueAnimator navMorph;

    /**
     * 设置页只在真的要看它时才建。
     *
     * <p>建出来就一直留着，直到切走：重建会把没保存的输入扔掉，而状态变化引起的重画恰好
     * 会在人正打字的时候发生。
     */
    private SettingsPage settings;
    private Lsp.Listener lspListener;
    private HotspotState.Watcher hotspotWatcher;
    private Runnable bootReceiptListener;
    private android.os.FileObserver stackStateObserver;
    private final Runnable debouncedStackRefresh = () -> {
        if (!isDestroyed() && !com.oshare.airdrop.net.DriverSetup.running()) {
            refresh();
        }
    };

    private boolean lightMode;

    /**
     * 这一页有没有在启动时递过一次权限请求。
     *
     * <p>{@code onWindowFocusChanged} 会因为权限框出现、消失反复回调，没有这个位就会变成
     * 「弹框 → 失焦 → 关框 → 又弹框」的循环。位只在本页存活期内有效：重建（换主题、转屏）后
     * 重来一次也无害，{@link Notices#first} 自己会挡住「已经问过」的那几条。
     */
    private boolean askedOnOpen;

    /** 当前正在展示的「流体云与横幅通知」引导弹窗，防止多次聚焦或切回时叠出第二张。 */
    private Dialog visualDialog;

    /** 刚从「前往开启」跳去系统通知管理页，回到本页时给出一次明确回执。 */
    private boolean returningFromVisualSettings;

    private final Runnable noticeHide = this::hideNotice;
    private final Runnable coldStartCheck = () -> AppUpdater.checkOnColdStart(this, chrome);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        App.syncLocale(this);
        UiPrefs.applyLayoutDirection(this);
        lightMode = UiPrefs.isLightMode(this);
        S = Scheme.of(this, lightMode);
        visualSig = UiPrefs.visualSignature(this);
        UiPrefs.applySystemBars(this, S);
        chrome = new Chrome(this, S);
        chrome.setNotice(this::showNotice);
        // 页面不知道胶囊的存在，所以由外壳把两件动画接上：内容上滑时导航胶囊沉下去，每一次
        // 滚动都让顶部玻璃按滚动进度重新长一遍。
        chrome.setScrollHooks(new Chrome.ScrollHooks() {
            @Override
            public void onScrollDirection(boolean up) {
                setNavVisible(!up);
            }

            @Override
            public void onScrollChanged() {
                updateTopEdge();
            }
        });
        // 进程里那一个接收端，接到现在这个页面。旋转屏幕时拿到的还是同一个对象，所以正在
        // 进行的传输不会被转一下手机打断。
        // 评审 P1-16：listener 的状态变化只画在首页——回调走 refreshHome，不把设置页
        // 也重建一遍（那要在 UI 线程读一次盘）。一次接收状态变化的 5+ 次回调全都受益。
        listener = Listener.open(this, () -> runOnUiThread(this::refreshHome));
        // LSPosed 框架的连接是进程级的（App.onCreate 注册），绑定/作用域变化到这里重画首页：
        // 「LSPosed 框架」行的三态（已生效/作用域未齐/未连接）全部来自这组回调。
        lspListener = () -> runOnUiThread(() -> {
            if (!isDestroyed() && currentTab == 0) {
                refreshHome();
            }
        });
        Lsp.addListener(lspListener);
        hotspotWatcher = active -> runOnUiThread(() -> {
            if (!isDestroyed() && currentTab == 0) {
                refreshHome();
            }
        });
        HotspotState.addWatcher(hotspotWatcher);
        bootReceiptListener = () -> runOnUiThread(() -> {
            if (!isDestroyed()) {
                refresh();
            }
        });
        com.oshare.airdrop.net.BootModuleManager.addReceiptListener(bootReceiptListener);
        stackStateObserver = new android.os.FileObserver(
                getFilesDir(),
                android.os.FileObserver.CLOSE_WRITE
                        | android.os.FileObserver.MOVED_TO
                        | android.os.FileObserver.DELETE) {
            @Override
            public void onEvent(int event, String path) {
                if ("stack-state".equals(path) || "stack-ko-sha".equals(path)) {
                    runOnUiThread(() -> {
                        if (root != null && !isDestroyed()) {
                            root.removeCallbacks(debouncedStackRefresh);
                            root.postDelayed(debouncedStackRefresh, 150);
                        }
                    });
                }
            }
        };
        stackStateObserver.startWatching();
        if (state == null) {
            getSplashScreen().setOnExitAnimationListener(
                    android.window.SplashScreenView::remove);
            initRootShell();
            setContentView(root);
            SplashOverlay.attach(this);
            // 首帧仅渲染轻量的 SplashOverlay，让开屏双环在桌面放大进场过程中即刻起绘；
            // 主界面三页与模糊层紧随首帧之后在遮罩下方静默装配。
            root.post(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                populateUiIntoRoot();
                applyInsets();
                refresh();
            });
            // 冷启动 1.5s 后自动后台检查新版本，避开开屏动画。
            root.postDelayed(coldStartCheck, 1500);
        } else {
            setContentView(buildUi());
        }
        // 深色/浅色切换会让这个 Activity 整个重建（uiMode 不在 configChanges 里，也不该在：
        // 颜色、模糊配方、启动资源全都要跟着换）。不记住停在哪一页，人一换主题就被弹回首页。
        if (state != null) {
            int tab = state.getInt(KEY_TAB, 0);
            if (tab != 0) {
                commitTab(tab, false);
            }
        }
        // 权限不在这里问：这一页此刻还不是一个活着的窗口，弹出去的框可能根本不会出现。
        // 见 onWindowFocusChanged。
    }

    /**
     * 打开应用就把入场券问齐。
     *
     * <p>放在窗口拿到焦点之后，而不是 {@code onCreate} 里：{@code requestPermissions} 需要这一页
     * 已经是一个「活着的窗口」。在 {@code onCreate} 里直接叫，系统有时收下这次请求却一个框都
     * 不弹——人看到的是应用正常打开、什么都没发生，而三条权限一条都没拿到。
     *
     * <p>只问从没问过的那几条（{@link Notices#first}）。这个应用只有一件事可做，打开它就是表示
     * 了意图，所以第一次进来就把话说清楚；但人拒绝过之后不再重复弹框——系统对被拒两次的权限会
     * 静默失败，重复问只会把「他不想给」演成「点了没反应」。缺口改由首页那颗胶囊和副标题说。
     */
    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus || askedOnOpen) {
            return;
        }
        askedOnOpen = true;
        openPermissions();
    }

    /**
     * 把缺的权限补上：先说话，再问。
     *
     * <p>入场券不齐时，接收端有两条互不相干的原因会静默失聪：
     *
     * <p>**缺通知**：8770 在听、iPhone 也找得到这台机器，而「有人要发给你文件」这句话一个字
     * 也送不到人眼前——对面六十秒后拿到 401，本机安安静静。1.0.0 装上之后就是这样：全仓只有
     * 蓝牙那条权限有申请点，通知这条从来没有，而 Android 13 起新装应用的通知默认是关的，于是
     * 邀请一次都没出现过。
     *
     * <p>**缺蓝牙广播**：反过来的安静。通知这条路是通的，可这台机器在对端的扫描里根本不存在，
     * 于是从来没有人发起邀请——也就没有通知可发。这条过去只在发送页申请（发送端也要广播），
     * 于是**只收不发的人**永远拿不到它。
     *
     * <p>提示条只在接收端已经在跑时才出：那时开关是绿的、东西进不来，这句话是在解释一个真实
     * 的矛盾。接收端没跑的时候不出——人还没表示要收东西，先摆一条「收不到邀请」，是在替他回答
     * 一个他还没问的问题。
     */
    private void openPermissions() {
        if (Notices.allowed(this)) {
            LiveCard.prepareChannels(this);
        }
        if (Notices.ready(this)) {
            maybeAskVisual(false);
            return;
        }
        // 这一下是被控制中心那块磁贴叫来的吗？叫来的意思是：他刚点了「开」，明确要能被发现，
        // 所以缺的那几条值得连设置页一起用上——系统不再弹框的时候，那是唯一的出路。
        // 单纯打开应用没有这个待遇：一进来就把人扔进系统设置，是最快的卸载理由之一。
        Intent came = getIntent();
        boolean insisted = came != null && came.getBooleanExtra(EXTRA_PERMISSIONS, false);
        if (insisted) {
            // 只对这一次生效。留着它，转个屏重建出来的这一页会以为自己又被人从磁贴点了一次。
            came.removeExtra(EXTRA_PERMISSIONS);
        }
        // 缺口只在「有人要收东西」时才说：接收端在跑，或他刚从磁贴点名要开。其余情况先不说——
        // 人还没表示要收东西，摆一条「收不到邀请」是在替他回答一个他还没问的问题。
        boolean collecting = insisted || ReceiveService.listening(this);
        String gap = collecting ? Notices.gap(this) : null;
        if (gap != null) {
            // 先说话，再问。权限框会盖住这条气泡，但人关掉框之后读到的还是它——而如果他点了
            // 拒绝，这句话就是屏幕上唯一还站着的解释。
            showNotice(gap, S.orange);
        }
        if (!Notices.allowed(this) || !Notices.radio(this)) {
            if (insisted) {
                Notices.ensure(this);
            } else {
                Notices.first(this);
            }
            return;
        }
        // 通知和蓝牙都齐了，缺的只可能是「后台能不能活着」。这一条弹的不是权限框，是会盖住
        // 整屏的系统确认框，所以分两种问法：他刚点过磁贴就随叫随问；单纯打开应用只问一次
        // （见 Notices.unseenAwake）——启动时把整屏交给一个对话框，和启动时把人扔进设置页
        // 是同一类冒犯。
        if (insisted || (collecting && Notices.unseenAwake(this))) {
            Notices.wake(this);
            return;
        }
        maybeAskVisual(false);
    }

    /**
     * 首次启动引导开启「流体云显示实时活动」与「横幅通知」。
     *
     * <p>{@code force=false} 时只在两项任一未开、通知总开关已放行且此前从未引导过时弹出；
     * {@code force=true} 用于用户主动点击首页提示行时立刻弹出。
     */
    public void showNotificationGuide() {
        maybeAskVisual(true, null);
    }

    public void showNotificationGuide(View anchorRow) {
        maybeAskVisual(true, anchorRow);
    }

    private void maybeAskVisual(boolean force) {
        maybeAskVisual(force, null);
    }

    private void maybeAskVisual(boolean force, View anchorRow) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (!Notices.allowed(this)) {
            return;
        }
        LiveCard.prepareChannels(this);
        if (!force && Notices.visualReady(this)) {
            return;
        }
        if (!force && !Notices.unseenVisual(this)) {
            return;
        }
        if (visualDialog != null && visualDialog.isShowing()) {
            return;
        }
        boolean hasPromoted = Notices.promoted(this);
        boolean hasBanner = Notices.banner(this);
        Log.i("OPAirDrop", "showing notification display guide (promoted=" + hasPromoted
                + ", banner=" + hasBanner + ", force=" + force + ")");
        visualDialog = NotificationGuideDialog.show(
                this,
                chrome,
                hasPromoted,
                hasBanner,
                () -> {
                    Notices.markVisualAsked(this);
                    visualDialog = null;
                },
                () -> {
                    visualDialog = null;
                    returningFromVisualSettings = true;
                    Notices.openNotificationDisplay(this);
                });
        if (anchorRow != null) {
            com.oshare.airdrop.ui.GlassDialog.bindRowHighlight(
                    visualDialog, anchorRow, chrome, S, Scheme.CORNERS_TOP);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(KEY_TAB, currentTab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (visualSig != null && !visualSig.equals(UiPrefs.visualSignature(this))) {
            reloadUiSmoothly();
        }
        // 人在看着这台手机，而 ColorOS 的 HANS 只在应用退到后台、长时间没有 binder 事件时才
        // 停它。把这件事写成一个文件，是为了让 root 侧那个解冻看护能在人不需要它的时候退出：
        // 它每两秒写一次 cgroup.procs，那不是「看着手机」时该有的开销。
        markForeground(true);
        AppUpdater.resumePendingInstall(this);
        // 从系统设置回来时，互传的范围可能已经变了，而设置文件也可能被改过——重新对齐一次
        // 比追着问哪一处变了便宜。重复调用只对齐、不重复注册观察者，见 ReceiveService.follow。
        ReceiveService.follow(this);
        // 另一件事：人可能是刚去系统设置里把蓝牙权限勾上的。那次「允许」不经过我们的回调，
        // 而接收端启动时敲的那次广播门已经落空了——回到这一页是唯一能补上的时机。内部有两
        // 道闸（没在跑、已经发出去），所以每次进来都调是安全的。
        Listener.of(this).reannounce();
        if (returningFromVisualSettings) {
            returningFromVisualSettings = false;
            String visualGap = Notices.visualGap(this);
            showNotice(visualGap == null
                            ? L10n.tr(
                                    "流体云与横幅通知已开启",
                                    "流體雲與橫幅通知已開啟",
                                    "Live Alerts and banner notifications are enabled",
                                    "Live Alerts とバナー通知が有効になりました",
                                    "Live Alerts 및 배너 알림이 켜졌습니다")
                            : visualGap,
                    visualGap == null ? S.green : S.orange);
        } else if (askedOnOpen && Notices.allowed(this) && Notices.radio(this)
                && !Notices.unseenAwake(this) && Notices.unseenVisual(this)) {
            // 刚从「允许后台运行」系统框回到应用，接着引导开启流体云实时活动与横幅通知。
            maybeAskVisual(false);
        }
        refresh();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        App.syncLocale(this);
        UiPrefs.applyLayoutDirection(this);
        if (visualSig != null && !visualSig.equals(UiPrefs.visualSignature(this))) {
            reloadUiSmoothly();
        }
    }

    /**
     * 原地重建主界面并用旧画面快照做 220ms 平滑淡出过渡，消除语言/风格/深浅色切换时的黑闪。
     */
    public void reloadUiSmoothly() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        android.graphics.Bitmap snapshot = UiPrefs.captureSnapshot(root);
        int savedTab = currentTab;
        int savedScrollY = 0;
        if (pages != null && savedTab >= 0 && savedTab < pages.length) {
            ScrollView sc = scrollIn(pages[savedTab]);
            if (sc != null) {
                savedScrollY = sc.getScrollY();
            }
        }
        if (navMorph != null) {
            navMorph.cancel();
            navMorph = null;
        }
        if (noticeWrap != null) {
            noticeWrap.removeCallbacks(noticeHide);
            noticeWrap.animate().cancel();
        }
        if (chrome != null) {
            chrome.dismissTrackedDialogs();
        }
        frostVeil = null;
        topBlur = null;
        navBlur = null;
        noticeBlur = null;
        topDivider = null;
        navContent = null;
        tabIndicators = null;
        topEdge = -1f;
        navShown = true;

        App.syncLocale(this);
        UiPrefs.applyLayoutDirection(this);
        lightMode = UiPrefs.isLightMode(this);
        S = Scheme.of(this, lightMode);
        visualSig = UiPrefs.visualSignature(this);
        UiPrefs.applySystemBars(this, S);

        chrome = new Chrome(this, S);
        chrome.setNotice(this::showNotice);
        chrome.setScrollHooks(new Chrome.ScrollHooks() {
            @Override
            public void onScrollDirection(boolean up) {
                setNavVisible(!up);
            }

            @Override
            public void onScrollChanged() {
                updateTopEdge();
            }
        });

        setContentView(buildUi());
        applyInsets();
        if (savedTab != 0) {
            commitTab(savedTab, false);
        }
        if (savedScrollY > 0 && pages != null && savedTab >= 0 && savedTab < pages.length) {
            ScrollView sc = scrollIn(pages[savedTab]);
            if (sc != null) {
                final int restoreY = savedScrollY;
                sc.post(() -> {
                    sc.scrollTo(0, restoreY);
                    updateTopEdge();
                    refreshGlass();
                });
            }
        }
        UiPrefs.playCrossFade(root, snapshot);
    }

    @Override
    protected void onPause() {
        // 在 super 之前落回去：从这一刻起这台手机不再被人看着，而看护者要开始工作。宁可让
        // 它早一轮醒来，也不要让它晚一轮——晚的那一轮里，iPhone 的分享面板正好是空的。
        markForeground(false);
        super.onPause();
    }

    /**
     * 「应用此刻在前台」这件事落到一个文件上，给 root 侧的看护者读。
     *
     * <p>为什么是文件而不是别的东西：看护者是 {@code awdl-stack.sh} 里一个每两秒转一圈的
     * root shell，它读不了 SharedPreferences（那要反序列化 XML，而且应用自己有进程内缓存），
     * 为一句话开一条 binder 或一个 socket 又太重。文件的存在性是最便宜、也最难说谎的判据。
     *
     * <p>写不进去不是错误路径：看护者读不到这个文件时按「不在前台」算，也就是多救一次。那一边
     * 的错误方向必须偏保守——少救一次是「设备看不见」，多救一次只是几毫秒 CPU。
     */
    private void markForeground(boolean front) {
        File flag = new File(getApplicationContext().getFilesDir(), FOREGROUND_FLAG);
        AppExecutors.io().execute(() -> {
            if (front) {
                try {
                    if (!flag.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        flag.createNewFile();
                    }
                } catch (IOException tooBusy) {
                    android.util.Log.w("OPAirDrop", "前台标记写不进去：" + tooBusy);
                }
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            flag.delete();
        });
    }

    /**
     * 权限框的答案。
     *
     * <p>要回一句话，是因为结果对人是完全不同的事实：齐了，这台机器从此能被叫醒；缺一条，
     * 接收端会一直绿着、一直收不到邀请。而「接收已开启」那句话说在两种情况下长得一模一样，
     * 所以差别的这一句只能由这里补。
     *
     * <p>一次会回来两条（{@link Notices#ensure} 把缺的一起递了出去），所以这里不去看
     * {@code granted} 数组，而是问那两条权限此刻的真实状态——数组只说了人点了什么，没说的
     * 是系统最终给了什么。
     */
    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] granted) {
        super.onRequestPermissionsResult(code, permissions, granted);
        com.oshare.airdrop.net.AwdlPower.evaluate(this);
        if (code != Notices.REQUEST) {
            return;
        }
        String gap = Notices.gap(this);
        // 现在这个回调也会在「刚打开应用」之后响一次，那时接收端可能还没开——所以齐了的话
        // 不说「可以收到邀请了」（那要有东西在听才成立），说一句两边都站得住的。
        showNotice(gap == null
                        ? L10n.tr(
                                "权限齐了，可以开始互传了",
                                "權限已齊全，可以開始互傳了",
                                "Permissions granted — ready to share",
                                "権限が揃いました。共有を開始できます",
                                "권한이 모두 허용되었습니다. 공유를 시작할 수 있습니다")
                        : gap,
                gap == null ? S.green : S.orange);
        if (Notices.allowed(this)) {
            LiveCard.prepareChannels(this);
        }
        // 权限框刚走完，人是主动的，这时候接上「允许后台运行」最顺——那一串框本来就是同一个
        // 动作：「让它真的收得到东西」。缺这一步，人刚点完两个允许，屏幕上剩下的仍是
        // 「后台被限网，点接收会断开」，而他下一步不知道该点哪儿。
        if (!Notices.ready(this) && Notices.allowed(this) && Notices.radio(this)) {
            Notices.wake(this);
        } else if (Notices.ready(this)) {
            // 后台白名单已经在了，直接接上「流体云显示实时活动」与「横幅通知」引导。
            maybeAskVisual(false);
        }
        // 接收端已经在跑，而蓝牙广播是它启动那一刻敲的一次门——那次敲在权限到手之前，必然
        // 落空。补这一下，人才不必为了「刚点过允许」再把开关拨一次。
        Listener.of(this).reannounce();
        // 首页那颗胶囊说的是同一件事，跟着重画一次，不必等下一次进出页面。
        // 只重建首页：离开屏幕这一刻没有设置变更可言（评审 P1-16）。
        refreshHome();
    }

    @Override
    protected void onDestroy() {
        if (navMorph != null) {
            navMorph.cancel();
            navMorph = null;
        }
        if (navBar != null) {
            navBar.animate().cancel();
        }
        if (noticeWrap != null) {
            noticeWrap.removeCallbacks(noticeHide);
            noticeWrap.animate().cancel();
        }
        if (root != null) {
            root.removeCallbacks(coldStartCheck);
        }
        if (visualDialog != null) {
            GlassDialog.dismissImmediately(visualDialog);
            visualDialog = null;
        }
        if (chrome != null) {
            chrome.dismissTrackedDialogs();
        }
        // 走的是这一页，不是接收端。人按下返回就停掉的接收端，会在离开屏幕的那一刻丢下一次
        // 传输，而 AirDrop 的全部意义就是没人看着它也在应答。解挂只是不再重画这一页。
        listener.unwatch();
        if (lspListener != null) {
            Lsp.removeListener(lspListener);
            lspListener = null;
        }
        if (hotspotWatcher != null) {
            HotspotState.removeWatcher(hotspotWatcher);
            hotspotWatcher = null;
        }
        if (bootReceiptListener != null) {
            com.oshare.airdrop.net.BootModuleManager.removeReceiptListener(bootReceiptListener);
            bootReceiptListener = null;
        }
        if (stackStateObserver != null) {
            stackStateObserver.stopWatching();
            stackStateObserver = null;
        }
        if (root != null) {
            root.removeCallbacks(debouncedStackRefresh);
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (currentTab != 0) {
            selectTab(0, true);
            return;
        }
        if (settings != null && settings.dirty()) {
            settings.confirmLeave(() -> {
                settings = null;
                pages[2].removeAllViews();
                finish();
            });
            return;
        }
        super.onBackPressed();
    }

    private int dp(float value) {
        return Ui.dp(getResources().getDisplayMetrics().density, value);
    }

    // ------------------------------------------------------------- 外壳

    private void initRootShell() {
        root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);
        // 让导航胶囊的 elevation 投影能溢出自己的边界
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            insetTop = bars.top;
            insetBottom = bars.bottom;
            applyInsets();
            return insets;
        });
    }

    private View buildUi() {
        initRootShell();
        root.setLayoutDirection(UiPrefs.isForceRtlEnabled(this)
                ? View.LAYOUT_DIRECTION_RTL
                : View.LAYOUT_DIRECTION_LTR);
        populateUiIntoRoot();
        return root;
    }

    private void populateUiIntoRoot() {
        pager = new SnapPager(this);
        pager.setFillViewport(true);
        pager.setBackgroundColor(S.bg);
        // 内容跟手横滑时不许露出发亮的边缘：边缘一旦发亮，页与页之间那道缝就成了视觉主体
        pager.setOverScrollMode(View.OVER_SCROLL_NEVER);
        root.addView(pager, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (S.useBlur) {
            root.addView(frostVeil(), new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0));
        }
        root.addView(notice(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        pages = new FrameLayout[] {
                holder(), holder(), holder(),
        };
        LinearLayout pagerRow = new LinearLayout(this);
        pagerRow.setOrientation(LinearLayout.HORIZONTAL);
        for (FrameLayout page : pages) {
            pagerRow.addView(page, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        pager.addView(pagerRow, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        pager.setOnPage(index -> selectTab(index, false));

        replacePage(0, new HomePage(this, chrome, listener, this::refreshHome).view());
        replacePage(1, featurePage());
        settings = new SettingsPage(this, chrome);
        replacePage(2, settings.view());

        root.addView(buildTopCapsule());
        root.addView(buildNavPill());

        // 翻页时每一帧都让三块玻璃重拍：只在 PreDraw 上刷新的话，滑动过程中霜面会停在上
        // 一页的背面，看起来像一层贴纸被拖着走。
        pager.setOnScrollListener(() -> {
            materializeSettingsAhead();
            refreshGlass();
            // 霜面的淡入进度跟着小数页位置走，于是切页时顶部玻璃是交叉溶解的
            updateTopEdge();
        });

        // 落点。磁贴带 EXTRA_FEATURE 来的时候直接停在功能页：那是唯一能建链的地方，而链路
        // 不在正是他被送过来的原因。只对这一次生效，理由与 EXTRA_PERMISSIONS 相同。
        Intent opening = getIntent();
        boolean feature = opening != null && opening.getBooleanExtra(EXTRA_FEATURE, false);
        if (feature) {
            opening.removeExtra(EXTRA_FEATURE);
        }
        selectTab(feature ? 1 : 0, false);
        SplashOverlay.bringToFrontIfAttached();
    }

    /** 一页的容器。页宽由 {@link SnapPager#onMeasure} 钉死。 */
    private FrameLayout holder() {
        FrameLayout page = new FrameLayout(this);
        page.setClipChildren(false);
        return page;
    }

    /**
     * 霜面的捕获根：整个翻页容器。
     *
     * <p>导航胶囊、顶部渐隐、通知条，以及功能页那个输入浮窗，糊的都是这一层——
     * {@link RealtimeBlurView} 取「背后是什么」的办法是把根视图软件重绘一遍，所以它需要
     * 一个确切的根，而不是「屏幕上碰巧压在下面的那些像素」。
     *
     * <p>功能页只能拿到 Activity，看不到这个字段。留一个包级读口，比让每个调用方自己
     * {@code findViewById} 猜一棵树稳：树一改，猜的地方不会报错，只会糊错。
     */
    public View blurRoot() {
        return pager;
    }

    /**
     * 顶部全宽霜面。
     *
     * <p>它是一张平板：没有圆角、没有描边、没有羽化——唯一的边界是底部那条由竖向渐变遮罩
     * 做出来的溶解。所以 {@code backing} 必须关掉：中途霜面强度不到 1 时，一块不透明底色会
     * 把底下正在滚的内容整块盖成灰浆，而不是让内容在玻璃里透出来。
     */
    private RealtimeBlurView frostVeil() {
        frostVeil = new RealtimeBlurView(this);
        frostVeil.setCaptureRoot(pager);
        frostVeil.setFill(S.bg);
        frostVeil.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
        frostVeil.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        frostVeil.setGlassLift(lightMode ? 8 : 0);
        frostVeil.setOpacity(255);
        frostVeil.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        frostVeil.setLiquidGlass(S.isLiquid());
        frostVeil.setCornerRadius(0f);
        frostVeil.setBackingEnabled(false);
        return frostVeil;
    }

    /**
     * 顶部遮罩的高度与渐隐带，跟着标题胶囊的几何走。
     *
     * <p>整块高度 = 胶囊顶 + 2.25 个胶囊高；胶囊那一整段是满霜（26px），往下再 1.25 个胶囊高
     * 缓出溶解到透明，配合更强的 26px 模糊消除下沿硬横线。
     */
    private void syncFrostVeil() {
        if (frostVeil == null || topBar == null || topBar.getHeight() == 0) {
            return;
        }
        int veilH;
        float fadeStart;
        if (S.isLiquid()) {
            float pillTop = topBar.getY();
            int pillH = topBar.getHeight();
            veilH = Math.round(pillTop + pillH * 2.25f);
            fadeStart = (pillTop + pillH) / Math.max(1f, veilH);
        } else {
            int barH = topBar.getHeight();
            veilH = barH + dp(18);
            fadeStart = barH / (float) Math.max(1, veilH);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) frostVeil.getLayoutParams();
        if (lp.height != veilH) {
            lp.height = veilH;
            frostVeil.setLayoutParams(lp);
        }
        if (veilH > 0) {
            frostVeil.setVerticalFade(fadeStart, 1f);
        }
    }

    private void applyInsets() {
        if (topBar == null || pager == null) {
            return;
        }
        if (S.isLiquid()) {
            FrameLayout.LayoutParams top =
                    (FrameLayout.LayoutParams) topBar.getLayoutParams();
            top.topMargin = Math.max(dp(8), insetTop);
            topBar.setLayoutParams(top);

            if (S.floatingNav) {
                FrameLayout.LayoutParams nav = (FrameLayout.LayoutParams) navBar.getLayoutParams();
                // 对齐 ColorOS 17 应用商店悬浮导航栏（72dp 容器居中 56dp 胶囊 + navigationBars 底部留白 = insetBottom + 8dp）
                nav.bottomMargin = insetBottom + dp(8);
                navBar.setLayoutParams(nav);

                FrameLayout.LayoutParams notice =
                        (FrameLayout.LayoutParams) noticeWrap.getLayoutParams();
                notice.bottomMargin = insetBottom + dp(82);
                noticeWrap.setLayoutParams(notice);
            } else {
                if (navContent != null) {
                    navContent.setPadding(0, 0, 0, insetBottom);
                } else {
                    navBar.setPadding(0, 0, 0, insetBottom);
                }
                FrameLayout.LayoutParams notice =
                        (FrameLayout.LayoutParams) noticeWrap.getLayoutParams();
                notice.bottomMargin = insetBottom + dp(70);
                noticeWrap.setLayoutParams(notice);
            }

            syncFrostVeil();
        } else if (S.floatingNav) {
            topBar.setPadding(0, insetTop, 0, 0);
            FrameLayout.LayoutParams nav = (FrameLayout.LayoutParams) navBar.getLayoutParams();
            nav.bottomMargin = insetBottom + dp(8);
            navBar.setLayoutParams(nav);

            FrameLayout.LayoutParams notice =
                    (FrameLayout.LayoutParams) noticeWrap.getLayoutParams();
            notice.bottomMargin = insetBottom + dp(82);
            noticeWrap.setLayoutParams(notice);

            syncFrostVeil();
        } else {
            topBar.setPadding(0, insetTop, 0, 0);
            if (navContent != null) {
                navContent.setPadding(0, 0, 0, insetBottom);
            } else {
                navBar.setPadding(0, 0, 0, insetBottom);
            }
            FrameLayout.LayoutParams notice =
                    (FrameLayout.LayoutParams) noticeWrap.getLayoutParams();
            notice.bottomMargin = insetBottom + dp(S.isMaterial3() ? 88 : 70);
            noticeWrap.setLayoutParams(notice);

            syncFrostVeil();
        }
        applyPageInsets();
    }

    /**
     * 页面正文让开系统栏、标题胶囊和导航胶囊。
     *
     * <p>内边距加在滚动容器上、且 {@code clipToPadding} 关着：静止时正文从胶囊下方开始，
     * 往上滚时从玻璃底下穿过去——霜面底下必须始终有东西在动，否则那块玻璃看起来就是一块
     * 纯色方块。
     *
     * <p>底部的 100dp 是给导航胶囊让位的通用量。这里曾经还要再叠一层：设置页底部浮着一条
     * 保存按钮行，它压在滚动区上面，外壳算内边距时看不见它，于是由页面自己声明一个
     * {@code Chrome.BottomInset} 补上那段。那颗按钮已经搬到诊断板块下面、跟着内容一起滚，
     * 不再有任何东西浮在滚动区之上，所以这一层连同那个接口一起撤了。
     */
    private void applyPageInsets() {
        if (pages == null) {
            return;
        }
        int topPad = insetTop + dp(S.isLiquid() ? 55 : (S.isMaterial3() ? 68 : 60));
        int botPad = insetBottom + dp(S.floatingNav
                ? 96
                : (S.isMaterial3() ? 92 : 74));
        for (FrameLayout page : pages) {
            ScrollView scroll = scrollIn(page);
            if (scroll == null) {
                continue;
            }
            scroll.setClipToPadding(false);
            scroll.setPadding(0, topPad, 0, botPad);
        }
    }

    /** 一页里那个纵向滚动容器；没有就返回 null（例如读不出设置时的纯文本页）。 */
    private static ScrollView scrollIn(View view) {
        if (view instanceof ScrollView) {
            return (ScrollView) view;
        }
        if (!(view instanceof ViewGroup)) {
            return null;
        }
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            ScrollView found = scrollIn(group.getChildAt(i));
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    // --------------------------------------------------------- 顶部胶囊

    private View buildTopCapsule() {
        if (!S.isLiquid()) {
            topBar = new FrameLayout(this);
            topBar.setBackgroundColor(S.barBg);

            LinearLayout barContent = chrome.column();
            FrameLayout titleRow = new FrameLayout(this);
            TextView title = chrome.text("OPAirDrop", 22, !S.isMaterial3(), S.text);
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL | Gravity.START);
            tlp.leftMargin = dp(20);
            titleRow.addView(title, tlp);
            barContent.addView(titleRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(S.isMaterial3() ? 64 : 56)));

            topDivider = new View(this);
            topDivider.setBackgroundColor(S.divider);
            topDivider.setAlpha(0f);
            barContent.addView(topDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));

            topBar.addView(barContent, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            topBar.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP));
            if (S.useBlur) {
                topBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> syncFrostVeil());
            }
            return topBar;
        }
        if (!S.useBlur) {
            topBar = new FrameLayout(this);
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setCornerRadius(dp(999));
            pillBg.setColor(android.graphics.Color.TRANSPARENT);
            topBar.setBackground(pillBg);
            topBar.setElevation(0f);

            LinearLayout line = chrome.row();
            line.setPadding(dp(11), dp(4), dp(11), dp(4));
            line.addView(chrome.text("OPAirDrop", 20, true, S.text));
            topBar.addView(line, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP);
            lp.leftMargin = dp(18);
            topBar.setLayoutParams(lp);
            return topBar;
        }
        // 只包住文字：模糊层不能参与 wrap_content 的测量（一个 MATCH_PARENT 的子视图会把
        // 胶囊撑成整屏），所以先把它藏起来量一次文字，再用确切的尺寸量一次让模糊铺满。
        topBar = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                boolean shown = topBlur.getVisibility() == VISIBLE;
                topBlur.setVisibility(GONE);
                super.onMeasure(widthSpec, heightSpec);
                topBlur.setVisibility(shown ? VISIBLE : GONE);
                super.onMeasure(
                        MeasureSpec.makeMeasureSpec(getMeasuredWidth(), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));
            }
        };
        topBar.setBackground(null);
        // 滚动时的那圈阴影来自圆角轮廓。clipToOutline 必须关：被用来裁剪的轮廓不再投影，
        // 而模糊层自己会裁掉圆角外的部分。
        topBar.setClipToOutline(false);
        topBar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        view.getHeight() / 2f);
            }
        });
        // 页顶没有边界，所以起点是 0；updateTopEdge 随滚动把它长出来
        topBar.setElevation(0f);

        topBlur = new RealtimeBlurView(this);
        topBlur.setCaptureRoot(pager);
        topBlur.setFill(S.bg);
        topBlur.setLiquidGlass(true);
        topBlur.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
        topBlur.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        // 深色下任何提亮都会让玻璃比页面亮，把边界重新画出来，所以那里保持中性
        topBlur.setGlassLift(lightMode ? 8 : 0);
        topBlur.setOpacity(255);
        topBlur.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
        topBlur.setGlow(true, lightMode ? 0x30000000 : 0x4DFFFFFF);
        topBlur.setSoftEdge(!lightMode, lightMode ? 0 : dp(14));
        topBlur.setRim(true, dp(1.4f),
                lightMode ? 0xB3FFFFFF : 0x73FFFFFF,
                lightMode ? 0x33FFFFFF : 0x1AFFFFFF);
        topBlur.setRimDual(true);
        topBlur.setRimStrength(0f);
        topBlur.setFrostStrength(0f);
        topBar.addView(topBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout line = chrome.row();
        // 紧凑：20sp 的标题不变，四周只留一点点
        line.setPadding(dp(11), dp(4), dp(11), dp(4));
        line.addView(chrome.text("OPAirDrop", 20, true, S.text));
        topBar.addView(line, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 圆角取高度的一半，任何字号下都是真胶囊
        topBar.post(() -> topBlur.setCornerRadius(topBar.getHeight() / 2f));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        // 左缘与卡片对齐（正文左右内边距 18dp）
        lp.leftMargin = dp(18);
        topBar.setLayoutParams(lp);
        // 霜面的高度和渐隐带挂在胶囊的几何上，位置一变就要重新对
        topBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> syncFrostVeil());
        return topBar;
    }

    // --------------------------------------------------------- 导航胶囊

    private View buildNavPill() {
        if (!S.floatingNav) {
            return buildDockedNavBar();
        }
        navBar = new FrameLayout(this);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(28));
        shape.setColor(S.navTint);
        if (!S.useBlur) {
            shape.setStroke(Math.max(1, dp(0.8f)), S.divider);
        }
        navBar.setBackground(shape);
        // 四周边界阴影与 ColorOS 17 应用商店原生悬浮导航栏边界材质（TYPE_FRAMEWORK_CAPSULE_3）：
        // clipToOutline 必须关——被裁剪的轮廓不再投影，而模糊层自己会裁。
        navBar.setClipToOutline(false);
        navBar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() > 0 ? view.getHeight() * 0.5f : dp(28);
                GlassDialog.setSmoothCapsuleOutline(outline, view.getWidth(), view.getHeight(), r);
            }
        });
        navBar.setElevation(dp(12));

        if (S.useBlur) {
            navBlur = new RealtimeBlurView(this);
            navBlur.setCaptureRoot(pager);
            navBlur.setCornerRadius(dp(28));
            navBlur.setFill(S.bg);
            navBlur.setLiquidGlass(true);
            navBlur.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
            navBlur.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
            navBlur.setGlassLift(lightMode ? 8 : 0);
            navBlur.setOpacity(255);
            navBlur.setTint((S.navTint & 0x00FFFFFF) | 0x4D << 24);
            // 按下时那团淡蓝色光：贴着手指走，松手淡出。范围 ×2。
            navBlur.setGlow(true, lightMode ? 0x597EC8FF : 0x5980D0FF);
            navBlur.setGlowScale(2f);
            navBlur.setGlowParticles(true);
            // 深色下只要跟着手指的那团光，不要卫星火花和白热引燃
            navBlur.setGlowPlain(!lightMode);
            navBar.addView(navBlur, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            View navEdgeOverlay = new View(this);
            navEdgeOverlay.setClickable(false);
            navEdgeOverlay.setFocusable(false);
            // 边界由上方 navEdgeOverlay 原生 OplusMaterialUtil（应用商店同款 TYPE_FRAMEWORK_CAPSULE_3）绘制；仅在原生材质生效时关闭手动描边。
            if (GlassDialog.applyNavBarMaterial(navEdgeOverlay, lightMode)) {
                navBlur.setRim(false, 0, 0, 0);
            }
            navBar.addView(navEdgeOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        tabsRow = chrome.row();
        tabsRow.setPadding(dp(10), dp(6), dp(10), dp(8));

        String[] titles = tabTitles();
        tabIcons = new IconView[TAB_COUNT];
        tabLabels = new TextView[TAB_COUNT];
        for (int i = 0; i < TAB_COUNT; i++) {
            LinearLayout tab = chrome.column();
            tab.setGravity(Gravity.CENTER);

            IconView icon = new IconView(this, TAB_ICONS[i]);
            tabIcons[i] = icon;
            tab.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));

            TextView label = chrome.text(titles[i], 11, false, S.textDim);
            label.setPadding(0, dp(3), 0, 0);
            tabLabels[i] = label;
            tab.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            tab.setLayoutParams(chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tabsRow.addView(tab);
        }

        // 整条胶囊是一个触面：轻点直接切换对应页；左右滑动时高亮光晕与图标高亮跟手滑动且不切页，
        // 跨格时轻震并预览高亮图标文字，松手后再切到高亮区域所在页。
        final float[] downX = {0f}, downY = {0f};
        final boolean[] moved = {false};
        final int[] hover = {-1};
        tabsRow.setOnTouchListener((view, ev) -> {
            float x = ev.getX(), y = ev.getY();
            ViewGroup group = (ViewGroup) view;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX[0] = x;
                    downY[0] = y;
                    moved[0] = false;
                    hover[0] = Math.min(TAB_COUNT - 1, Math.max(0,
                            (int) (x / Math.max(1f, view.getWidth()) * TAB_COUNT)));
                    navBar.animate().cancel();
                    cancelNavMorph();
                    group.getChildAt(hover[0]).animate().scaleX(0.94f).scaleY(0.94f)
                            .setDuration(90).start();
                    if (navBlur != null) {
                        navBlur.showGlow(x);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    if (!moved[0] && (Math.abs(x - downX[0]) > dp(6)
                            || Math.abs(y - downY[0]) > dp(14))) {
                        moved[0] = true;
                    }
                    if (moved[0]) {
                        int near = Math.min(TAB_COUNT - 1, Math.max(0,
                                (int) (x / Math.max(1f, view.getWidth()) * TAB_COUNT)));
                        if (near != hover[0]) {
                            if (hover[0] >= 0) {
                                group.getChildAt(hover[0]).animate()
                                        .scaleX(1f).scaleY(1f).setDuration(120).start();
                            }
                            hover[0] = near;
                            updateTabVisuals(near);
                            if (!view.performHapticFeedback(302)) {
                                view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                            }
                        }
                        group.getChildAt(near).animate().scaleX(0.94f).scaleY(0.94f)
                                .setDuration(120).start();
                        deformNav(x - downX[0], y - downY[0]);
                        if (navBlur != null) {
                            navBlur.moveGlow(x);
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    springNav();
                    if (hover[0] >= 0) {
                        group.getChildAt(hover[0]).animate()
                                .scaleX(1f).scaleY(1f).setDuration(140).start();
                    }
                    if (navBlur != null) {
                        navBlur.hideGlow();
                    }
                    if (!moved[0]) {
                        tapVibrate();
                    }
                    int target = hover[0];
                    if (target >= 0 && target != currentTab) {
                        selectTab(target, true);
                    } else {
                        updateTabs();
                    }
                    hover[0] = -1;
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    springNav();
                    if (hover[0] >= 0) {
                        group.getChildAt(hover[0]).animate()
                                .scaleX(1f).scaleY(1f).setDuration(140).start();
                    }
                    if (navBlur != null) {
                        navBlur.hideGlow();
                    }
                    updateTabs();
                    hover[0] = -1;
                    return true;
                default:
                    return false;
            }
        });
        navBar.addView(tabsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.leftMargin = dp(34);
        lp.rightMargin = dp(34);
        lp.bottomMargin = dp(8);
        navBar.setLayoutParams(lp);
        return navBar;
    }

    /** 通用固定底栏 / 悬浮胶囊底栏（支持所有风格与全局模糊）。 */
    private View buildDockedNavBar() {
        final boolean isFloat = S.floatingNav;
        navBar = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                // 固定底栏高度为 WRAP_CONTENT（随 insetBottom 变化），若直接让 MATCH_PARENT 的模糊层
                // 参与首轮测量会把底栏撑成整屏高盖住整个界面；先隐藏模糊层量出真实内容高度再铺满。
                if (!isFloat && navBlur != null) {
                    boolean shown = navBlur.getVisibility() == VISIBLE;
                    navBlur.setVisibility(GONE);
                    super.onMeasure(widthSpec, heightSpec);
                    navBlur.setVisibility(shown ? VISIBLE : GONE);
                    super.onMeasure(
                            MeasureSpec.makeMeasureSpec(getMeasuredWidth(), MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));
                } else {
                    super.onMeasure(widthSpec, heightSpec);
                }
            }
        };
        if (isFloat) {
            float radius = dp(S.isMaterial3() ? 33 : 30);
            if (S.useBlur) {
                navBar.setBackground(null);
                navBar.setClipToOutline(false);
                navBar.setOutlineProvider(new ViewOutlineProvider() {
                    @Override
                    public void getOutline(View view, Outline outline) {
                        float r = view.getHeight() > 0 ? view.getHeight() * 0.5f : radius;
                        outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
                    }
                });
                navBlur = new RealtimeBlurView(this);
                navBlur.setCaptureRoot(pager);
                navBlur.setCornerRadius(radius);
                navBlur.setFill(S.bg);
                navBlur.setLiquidGlass(false);
                navBlur.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
                navBlur.setSheen(lightMode ? 0x18FFFFFF : 0x20FFFFFF);
                navBlur.setGlassLift(lightMode ? 6 : 0);
                navBlur.setOpacity(245);
                navBlur.setTint((S.navTint & 0x00FFFFFF) | (lightMode ? 0xC4 : 0xCC) << 24);
                navBar.addView(navBlur, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(radius);
                bg.setColor(S.navTint);
                bg.setStroke(Math.max(1, dp(0.8f)), S.divider);
                navBar.setBackground(bg);
            }
            navBar.setElevation(dp(8));
        } else {
            if (S.useBlur) {
                navBar.setBackground(null);
                navBlur = new RealtimeBlurView(this);
                navBlur.setCaptureRoot(pager);
                navBlur.setCornerRadius(0f);
                navBlur.setFill(S.bg);
                navBlur.setLiquidGlass(S.isLiquid());
                navBlur.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
                navBlur.setSheen(lightMode ? 0x14FFFFFF : 0x1AFFFFFF);
                navBlur.setGlassLift(lightMode ? 4 : 0);
                navBlur.setOpacity(245);
                navBlur.setTint((S.navTint & 0x00FFFFFF) | (lightMode ? 0xC4 : 0xCC) << 24);
                navBar.addView(navBlur, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                navBar.setBackgroundColor(S.navTint);
            }
            if (S.isMaterial3()) {
                navBar.setElevation(dp(3));
            }
        }

        LinearLayout container = chrome.column();
        navContent = container;
        if (!isFloat && (S.isCoui() || S.isLiquid() || S.useBlur)) {
            View topLine = new View(this);
            topLine.setBackgroundColor(S.divider);
            container.addView(topLine, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
        }

        tabsRow = chrome.row();
        tabsRow.setGravity(Gravity.CENTER_VERTICAL);
        if (isFloat) {
            tabsRow.setPadding(dp(8), 0, dp(8), 0);
        }
        int barH = dp(isFloat ? (S.isMaterial3() ? 66 : 60) : (S.isMaterial3() ? 76 : 58));

        String[] titles = tabTitles();
        tabIcons = new IconView[TAB_COUNT];
        tabLabels = new TextView[TAB_COUNT];
        tabIndicators = S.isMaterial3() ? new View[TAB_COUNT] : null;

        for (int i = 0; i < TAB_COUNT; i++) {
            final int index = i;
            LinearLayout tab = chrome.column();
            tab.setGravity(Gravity.CENTER);
            tab.setClickable(true);
            tab.setFocusable(true);
            tab.setPadding(0, dp(isFloat ? 6 : (S.isMaterial3() ? 10 : 6)),
                    0, dp(isFloat ? 6 : (S.isMaterial3() ? 10 : 6)));
            tab.setOnClickListener(v -> {
                tapVibrate();
                if (index != currentTab) {
                    selectTab(index, true);
                }
            });

            if (S.isMaterial3()) {
                FrameLayout pillBox = new FrameLayout(this);
                View pill = new View(this);
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setCornerRadius(dp(16));
                pillBg.setColor(android.graphics.Color.TRANSPARENT);
                pill.setBackground(pillBg);
                tabIndicators[i] = pill;
                pillBox.addView(pill, new FrameLayout.LayoutParams(dp(64), dp(32), Gravity.CENTER));

                IconView icon = new IconView(this, TAB_ICONS[i]);
                tabIcons[i] = icon;
                pillBox.addView(icon, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
                tab.addView(pillBox, new LinearLayout.LayoutParams(dp(64), dp(32)));

                TextView label = chrome.text(titles[i], isFloat ? 11.5f : 12, false, S.textDim);
                label.setPadding(0, dp(isFloat ? 2 : 4), 0, 0);
                tabLabels[i] = label;
                tab.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            } else {
                IconView icon = new IconView(this, TAB_ICONS[i]);
                tabIcons[i] = icon;
                tab.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));

                TextView label = chrome.text(titles[i], 11, false, S.textDim);
                label.setPadding(0, dp(3), 0, 0);
                tabLabels[i] = label;
                tab.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            tab.setLayoutParams(chrome.mm(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            tabsRow.addView(tab);
        }

        container.addView(tabsRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barH));
        navBar.addView(container, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (isFloat) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, barH,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            lp.leftMargin = dp(24);
            lp.rightMargin = dp(24);
            lp.bottomMargin = dp(10);
            navBar.setLayoutParams(lp);
        } else {
            navBar.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM));
        }
        return navBar;
    }

    /**
     * 弹性形变：横向拖拽把胶囊向两边对称拉长（同时轻微压扁，面积近似守恒，像被拉扯的糖），
     * 纵向拖拽带阻尼地跟着手指走。
     */
    private void deformNav(float dx, float dy) {
        if (navBar == null) {
            return;
        }
        float w = navBar.getWidth(), h = navBar.getHeight();
        if (w == 0 || h == 0) {
            return;
        }
        navBar.animate().cancel();
        cancelNavMorph();
        float maxY = dp(36);
        float shiftY = maxY * (dy / (maxY + Math.abs(dy)));
        float amtY = Math.abs(shiftY) / maxY;
        // 横向拉伸：走过约 150dp 到达最大
        float amtX = Math.min(1f, Math.abs(dx) / dp(150));
        navBar.setTranslationX(0f);
        navBar.setTranslationY(shiftY * 0.30f);
        navBar.setPivotX(w / 2f);
        navBar.setPivotY(dy > 0 ? 0 : h);
        navBar.setScaleX(1f + 0.10f * amtX);
        navBar.setScaleY(1f + 0.05f * amtY - 0.04f * amtX);
    }

    /** 刚性释放：被拉长的胶囊直接弹回原状，不回摆。 */
    private void springNav() {
        if (navBar == null) {
            return;
        }
        navBar.animate().cancel();
        cancelNavMorph();
        navBar.animate().translationX(0f).translationY(0f)
                .scaleX(1f).scaleY(1f)
                .setDuration(200)
                .setInterpolator(new LinearInterpolator())
                .start();
    }

    private void cancelNavMorph() {
        if (navMorph != null) {
            navMorph.cancel();
        }
    }

    /** 系统那声「一下」的触感。没有马达的设备上什么也不做。 */
    private void tapVibrate() {
        try {
            VibratorManager manager = (VibratorManager) getSystemService(VIBRATOR_MANAGER_SERVICE);
            if (manager == null) {
                return;
            }
            Vibrator vibrator = manager.getDefaultVibrator();
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            vibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK));
        } catch (RuntimeException ignored) {
            // 触感是锦上添花：系统拒绝（省电模式、无权限）时不该让切页失败。
        }
    }

    /**
     * 沉浸式导航胶囊：往上滑时它朝屏幕底边中心沉下去像一颗气泡，往下滑时从同一个点重新
     * 鼓出来。竖向先动、横向滞后并带一点鼓包，所以读起来是被按下去而不是被缩小。
     */
    private void setNavVisible(boolean show) {
        if (!S.floatingNav || show == navShown || navBar == null) {
            return;
        }
        navShown = show;
        if (navMorph != null) {
            navMorph.cancel();
        }
        // 轴心是屏幕底边中心，不是胶囊自己的底边：沉下去和鼓出来必须共用同一个原点
        ViewGroup.LayoutParams glp = navBar.getLayoutParams();
        int bottomMargin = glp instanceof FrameLayout.LayoutParams
                ? ((FrameLayout.LayoutParams) glp).bottomMargin : 0;
        navBar.setPivotX(navBar.getWidth() / 2f);
        navBar.setPivotY(navBar.getHeight() + bottomMargin);
        // 从上一次被打断的位置接着走，但必须把起点与目标缩放钳在安全区间内：
        // 之前 widen = 0.10 * sx0 在反复上下滑动打断时会指数累乘（1.0 → 1.10 → 1.21 → …），
        // 把导航胶囊左右无限拉出屏幕。
        float tiny = 0.01f, tyMax = dp(24);
        float sx0 = Math.max(tiny, Math.min(1.10f, navBar.getScaleX()));
        float sy0 = Math.max(tiny, Math.min(1.05f, navBar.getScaleY()));
        float a0 = Math.max(0f, Math.min(1f, navBar.getAlpha()));
        float ty0 = Math.max(-dp(6), Math.min(tyMax, navBar.getTranslationY()));
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setInterpolator(new AccelerateDecelerateInterpolator());
        if (show) {
            animator.setDuration(380);
            float baseSx = Math.min(1f, sx0);
            animator.addUpdateListener(a -> {
                float p = (Float) a.getAnimatedValue();
                // 竖向领先：跑到 75% 时已经完全鼓起来
                float v = Math.min(1f, p / 0.75f);
                float lead = 1f - (1f - v) * (1f - v);
                float sy = sy0 + (1f - sy0) * lead;
                // 横向滞后，中途鼓过 1 再收（鼓包基准封顶 1.0，不随 sx0 叠加）
                float lag = Math.min(1f, p / 0.9f);
                float hcurve = lag < 0.5f
                        ? 2f * lag * lag
                        : 1f - 2f * (1f - lag) * (1f - lag);
                float bulge = 0.14f * (1f - baseSx) * (float) Math.sin(Math.PI
                        * Math.min(1f, Math.max(0f, (p - 0.5f) / 0.5f)));
                float sx = sx0 + (1f - sx0) * hcurve + bulge;
                // 浮上来时略微越过静止点
                float r = Math.min(1f, p / 0.8f);
                float rise = 1f - (1f - r) * (1f - r);
                navBar.setTranslationY(ty0 * (1f - rise)
                        - dp(5) * (float) Math.sin(Math.PI * p));
                float clampedSy = Math.max(tiny, Math.min(1.05f, sy));
                navBar.setScaleX(Math.max(tiny, Math.min(1.12f, sx)));
                navBar.setScaleY(clampedSy);
                // 透明度直接绑定竖向缩放：只要胶囊展开超过 36% 就保持完全不透明，
                // 绝不在快速上下滑动打断动画时停在半透明态。
                navBar.setAlpha(Math.min(1f, Math.max(0f, (clampedSy - tiny) / 0.35f)));
                if (navBlur != null) {
                    navBlur.invalidate();
                }
            });
            animator.addListener(new android.animation.AnimatorListenerAdapter() {
                private boolean cancelled;

                @Override
                public void onAnimationCancel(android.animation.Animator animation) {
                    cancelled = true;
                }

                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    if (!cancelled && navShown && navBar != null) {
                        navBar.setTranslationY(0f);
                        navBar.setScaleX(1f);
                        navBar.setScaleY(1f);
                        navBar.setAlpha(1f);
                        if (navBlur != null) {
                            navBlur.refresh();
                        }
                    }
                }
            });
        } else {
            animator.setDuration(320);
            float baseSx = Math.min(1f, sx0);
            animator.addUpdateListener(a -> {
                float p = (Float) a.getAnimatedValue();
                // 竖向先掉，把胶囊压扁
                float v = Math.min(1f, p / 0.7f);
                float sy = sy0 + (tiny - sy0) * v * v;
                // 横向停一拍，最后一次张开（以封顶 1.0 为基准，绝不叠加），然后收掉
                float lag = Math.min(1f, Math.max(0f, (p - 0.15f) / 0.85f));
                float hcurve = lag < 0.5f
                        ? 2f * lag * lag
                        : 1f - 2f * (1f - lag) * (1f - lag);
                float widen = Math.max(0f, baseSx - tiny) * 0.10f
                        * (float) Math.sin(Math.PI * Math.min(1f, p / 0.4f));
                float sx = sx0 + (tiny - sx0) * hcurve + widen;
                float clampedSy = Math.max(tiny, Math.min(1.05f, sy));
                navBar.setTranslationY(ty0 + (tyMax - ty0) * p * p);
                navBar.setScaleX(Math.max(tiny, Math.min(1.10f, sx)));
                navBar.setScaleY(clampedSy);
                // 仅在最后压扁收尾阶段淡出，避免中途变半透明
                navBar.setAlpha(Math.min(1f, Math.max(0f, (clampedSy - tiny) / 0.35f)));
            });
            animator.addListener(new android.animation.AnimatorListenerAdapter() {
                private boolean cancelled;

                @Override
                public void onAnimationCancel(android.animation.Animator animation) {
                    cancelled = true;
                }

                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    if (!cancelled && !navShown && navBar != null) {
                        navBar.setScaleX(tiny);
                        navBar.setScaleY(tiny);
                        navBar.setAlpha(0f);
                    }
                }
            });
        }
        navMorph = animator;
        animator.start();
    }

    // --------------------------------------------------------- 滚动联动

    /** 一页的霜面进度 [0..1]：正文滚过约 28dp 就到了满强度。 */
    private float pageScrollT(int index) {
        if (pages == null || index < 0 || index >= pages.length) {
            return 0f;
        }
        ScrollView scroll = scrollIn(pages[index]);
        return scroll == null
                ? 0f
                : Math.max(0f, Math.min(1f, scroll.getScrollY() / (float) dp(28)));
    }

    /**
     * 标题边界（双边描边 + 投影 + 霜面）跟着当前页的滚动进度长出来，滚回顶部再退掉。
     *
     * <p>两页之间按翻页器的**小数位置**插值：切页过程中可见的霜面必须在「旧页已滚」和「新
     * 页在顶」之间连续交叉，而不是在 {@code currentTab} 翻过去的那一下跳变。
     */
    private void updateTopEdge() {
        if (topBar == null || pages == null) {
            return;
        }
        float t = 0f;
        if (pager != null && pager.pageWidth > 0) {
            float frac = pager.getScrollX() / (float) pager.pageWidth;
            int i0 = Math.max(0, Math.min(pages.length - 1, (int) frac));
            int i1 = Math.max(0, Math.min(pages.length - 1, i0 + 1));
            float f = Math.max(0f, Math.min(1f, frac - i0));
            float t0 = pageScrollT(i0), t1 = pageScrollT(i1);
            t = t0 + (t1 - t0) * f;
        }
        if (t == topEdge) {
            return;
        }
        topEdge = t;
        if (!S.isLiquid()) {
            topBar.setBackgroundColor(blendColor(S.barBg, S.barScrolledBg, t));
            if (frostVeil != null) {
                frostVeil.setFrostStrength(t);
            }
            if (topDivider != null) {
                topDivider.setAlpha(S.isCoui() ? t : 0f);
            }
            return;
        }
        if (topBlur == null) {
            if (topBar.getBackground() instanceof GradientDrawable pillBg) {
                pillBg.setColor(blendColor(0x00000000, S.card, t));
            }
            topBar.setElevation(dp(8) * t);
            return;
        }
        // 霜面强度是独立的量，不是 view alpha：半透明的霜会让正文透上来变成一块灰浆
        topBlur.setFrostStrength(t);
        if (frostVeil != null) {
            frostVeil.setFrostStrength(t);
        }
        topBar.setElevation(dp(12) * t);
        topBlur.setRimStrength(t);
        // 深色下玻璃边缘保留宽羽化直到描边接手；浅色下不羽化，只让描边和阴影淡入
        if (!lightMode) {
            topBlur.setSoftEdge(true, dp(14) * (1f - t));
        }
    }

    private static int blendColor(int from, int to, float t) {
        float k = Math.max(0f, Math.min(1f, t));
        int a = Math.round(((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * k);
        int r = Math.round(((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * k);
        int g = Math.round(((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * k);
        int b = Math.round((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * k);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** 三块玻璃一起重拍。整页替换在模糊视图看来和「什么都没发生」一样，不重拍就留着旧背面。 */
    private void refreshGlass() {
        if (topBlur != null) {
            topBlur.refresh();
        }
        if (navBlur != null) {
            navBlur.refresh();
        }
        if (frostVeil != null) {
            frostVeil.refresh();
        }
        if (noticeBlur != null) {
            noticeBlur.refresh();
        }
    }

    // ------------------------------------------------------------- 切页

    private void selectTab(int index, boolean smooth) {
        if (pages == null || index < 0 || index >= pages.length) {
            return;
        }
        boolean leaving = currentTab == 2 && index != 2 && settings != null;
        if (leaving && settings.dirty()) {
            settings.confirmLeave(() -> commitTab(index, smooth));
            return;
        }
        commitTab(index, smooth);
    }

    private void commitTab(int index, boolean smooth) {
        currentTab = index;
        if (index == 2 && settings == null) {
            settings = new SettingsPage(this, chrome);
            replacePage(2, settings.view());
        }
        // 切走时不在这里删第 2 页：这一句跑在吸附动画**开始**的时候，那时设置页还占着大半个
        // 屏幕，一删就能看见它一边滑走一边变空。真正的删除在
        // {@link #materializeSettingsAhead} 里——等它整页滑出视口再删。
        pager.scrollToPage(index, smooth);
        updateTabs();
        setNavVisible(true);
        updateTopEdge();
    }

    /**
     * 手指刚把功能页拖出屏幕、还没松手时，先把设置页画出来。
     *
     * <p>设置页平时不存在——它只在真的停到第 2 页上时才建，切走就丢。于是「从功能页横滑过去」
     * 这条路上，手指拖动的那几百毫秒里右边一直是空的：松手吸附完成，设置页才凭空出现。读起来
     * 就是「切页没有跟手动画」——其实跟手是有的，只是没有东西可跟。首页滑到功能页看不出这个
     * 问题，因为功能页一直在。
     *
     * <p>两个阈值之间留了一段回滞：过三分之一页就建，退回「一整个功能页」才丢。用同一个阈值
     * 收放的话，手指在线上来回抖两下，就会反复把这一页建了又删。
     *
     * <p>退回去要丢掉，是因为它手里那份表是建的时候读的：留着它，功能页改过东西之后滑进来会
     * 看到旧值，一按保存又把旧值写回去。
     */
    private void materializeSettingsAhead() {
        if (settings == null && pages != null && pages.length > 2) {
            settings = new SettingsPage(this, chrome);
            replacePage(2, settings.view());
        }
    }

    private void updateTabVisuals(int activeTab) {
        for (int i = 0; i < TAB_COUNT; i++) {
            boolean selected = i == activeTab;
            if (S.isMaterial3() && !S.floatingNav) {
                tabIcons[i].setColor(selected ? S.navIndicatorFg : S.textDim);
                tabLabels[i].setTextColor(selected ? S.text : S.textDim);
                tabLabels[i].setTypeface(selected
                        ? android.graphics.Typeface.DEFAULT_BOLD
                        : android.graphics.Typeface.DEFAULT);
                if (tabIndicators != null && tabIndicators[i] != null) {
                    GradientDrawable bg = (GradientDrawable) tabIndicators[i].getBackground();
                    bg.setColor(selected ? S.navIndicator : android.graphics.Color.TRANSPARENT);
                    tabIndicators[i].animate()
                            .scaleX(selected ? 1f : 0.72f)
                            .setDuration(180).start();
                }
            } else {
                tabIcons[i].setColor(selected ? S.accent : S.textDim);
                tabLabels[i].setTextColor(selected ? S.accent : S.textDim);
                if (S.floatingNav) {
                    tabIcons[i].animate().scaleX(selected ? 1.12f : 1f)
                            .scaleY(selected ? 1.12f : 1f).setDuration(180).start();
                }
            }
        }
    }

    private void updateTabs() {
        updateTabVisuals(currentTab);
    }

    /**
     * 重画会变的那两页。
     *
     * <p>首页和功能页说的全是「此刻」——监听在不在、最后收到了什么、互传范围是什么——拿着
     * 上一次的 View 去刷新，等于维护两份真相。设置页不在这里：见类注释最后一段。
     */
    private void refresh() {
        if (pages == null || isFinishing() || isDestroyed()) {
            return;
        }
        replacePage(0, new HomePage(this, chrome, listener, this::refreshHome).view());
        replacePage(1, featurePage());
        updateTabs();
    }

    /**
     * Listener 状态或 root 授权变了：只重建首页（评审 P1-16）。
     *
     * <p>一次接收状态变化 listener 会回调 5+ 次，每次都把两页全量重建（包括在 UI 线程
     * 读一次设置盘）的旧做法，换来的只有滚动条归零和一次读盘延迟。状态画在首页上，
     * 首页重建就够了；设置页只有「设置真的变了」时才需要动，那条路走 {@link #refresh()}。
     */
    /** 供首页提示条直达「功能」页（如检测到新版内核驱动待更新）。 */
    public void openFeatureTab() {
        selectTab(1, true);
    }

    private void refreshHome() {
        if (pages == null || isFinishing() || isDestroyed()) {
            return;
        }
        replacePage(0, new HomePage(this, chrome, listener, this::refreshHome).view());
        updateTabs();
    }

    private void replacePage(int index, View content) {
        FrameLayout page = pages[index];
        // 评审 P1-16：换页保留滚动位置。listener 状态每拍重建首页，不保留的话人正在
        // 看的位置直接归零；换页本来就是「同一页换一口气」，不是「翻到顶」。
        int top = 0;
        if (page.getChildCount() > 0 && page.getChildAt(0) instanceof android.widget.ScrollView old) {
            top = old.getScrollY();
        }
        page.removeAllViews();
        page.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyPageInsets();
        if (top > 0 && content instanceof android.widget.ScrollView sc) {
            // 在首帧绘制前恢复滚动位置（OnPreDrawListener），避免先画一帧 scrollY=0 再跳回造成的整页闪烁与残影。
            final int restoreTo = top;
            sc.getViewTreeObserver().addOnPreDrawListener(
                    new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override
                        public boolean onPreDraw() {
                            sc.getViewTreeObserver().removeOnPreDrawListener(this);
                            if (sc.getScrollY() != restoreTo) {
                                if (sc instanceof com.oshare.airdrop.ui.BounceScrollView bsv) {
                                    bsv.restoreScrollY(restoreTo);
                                } else {
                                    sc.scrollTo(0, restoreTo);
                                }
                            }
                            updateTopEdge();
                            refreshGlass();
                            return true;
                        }
                    });
        }
        refreshGlass();
    }

    /**
     * 功能页，顺手把表读出来给它。
     *
     * <p>读不出来时不画一个空页：那一页上的每个开关都要写回同一个文件，没有表就没有可以写
     * 的地方。这时给一张卡片说明白，指向设置页那个删除按钮。
     */
    private View featurePage() {
        SettingsScreen screen;
        try {
            screen = SettingsScreen.open(SettingsFile.of(this).toPath());
        } catch (IOException | RuntimeException failed) {
            return brokenFeaturePage(failed);
        }
        return new FeaturePage(this, chrome, listener, screen, this::refresh).view();
    }

    private View brokenFeaturePage(Exception failed) {
        LinearLayout body = chrome.pageBody();
        body.addView(chrome.sectionTitle(L10n.tr("接收", "接收", "Receive", "受信", "수신")));
        LinearLayout card = chrome.card();
        card.addView(chrome.text(L10n.tr(
                "设置读不出来", "無法讀取設定", "Cannot read settings", "設定を読み込めません", "설정을 읽을 수 없습니다"),
                16, true, S.text));
        TextView why = chrome.caption(L10n.fmt(
                "开关没有可写的地方：%s",
                "開關沒有可寫入的位置：%s",
                "No writable location for switches: %s",
                "スイッチの保存先に書き込めません：%s",
                "스위치 설정을 저장할 수 없습니다: %s",
                failed.getMessage()));
        why.setPadding(0, dp(3), 0, 0);
        card.addView(why);
        TextView hint = chrome.caption(L10n.tr(
                "到「设置」页可以删除那个文件后重试。",
                "前往「設定」頁刪除該檔案後重試。",
                "Go to Settings to delete the file and try again.",
                "「設定」タブでファイルを削除してからやり直してください。",
                "'설정' 탭에서 해당 파일을 삭제한 후 다시 시도하세요."));
        hint.setPadding(0, dp(8), 0, 0);
        card.addView(hint);
        body.addView(card, chrome.margins(0, 16));
        return chrome.scroller(body);
    }

    // ------------------------------------------------------------- 提示条

    /**
     * 浮动提示条：一颗真正的玻璃胶囊，落在导航胶囊上方。
     *
     * <p>外层容器必须从文字那一层推导尺寸：模糊子视图的默认测量会吃掉整个可用空间
     * （{@code AT_MOST} 下按最大可用值算），直接把胶囊撑成整屏。
     */
    private View notice() {
        if (!S.useBlur) {
            noticeWrap = new FrameLayout(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(S.isMaterial3() ? 12 : 999));
            int snackBg = S.light ? 0xF02B2B2E : (S.isMaterial3() ? 0xF2E6E1E5 : 0xF038383C);
            bg.setColor(snackBg);
            noticeWrap.setBackground(bg);
            noticeWrap.setElevation(dp(6));

            int snackFg = (!S.light && S.isMaterial3()) ? 0xFF1C1B1F : 0xFFFFFFFF;
            noticeBar = chrome.text("", 13.5f, false, snackFg);
            noticeBar.setGravity(Gravity.CENTER);
            noticeBar.setPadding(dp(18), dp(11), dp(18), dp(11));
            noticeWrap.addView(noticeBar, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            noticeWrap.setVisibility(View.GONE);
            return noticeWrap;
        }
        float noticeRadius = dp(S.isLiquid() ? 26 : 16);
        noticeWrap = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                measureChild(noticeBar, widthSpec, heightSpec);
                setMeasuredDimension(
                        resolveSize(noticeBar.getMeasuredWidth(), widthSpec),
                        resolveSize(noticeBar.getMeasuredHeight(), heightSpec));
                noticeBlur.measure(
                        MeasureSpec.makeMeasureSpec(getMeasuredWidth(), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));
            }
        };
        noticeWrap.setElevation(dp(8));
        noticeWrap.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), noticeRadius);
            }
        });

        noticeBar = chrome.text("", 13, true, S.text);
        noticeBar.setGravity(Gravity.CENTER);
        noticeBar.setBackground(null);
        noticeBar.setPadding(dp(18), dp(11), dp(18), dp(11));

        noticeBlur = new RealtimeBlurView(this);
        noticeBlur.setCaptureRoot(pager);
        noticeBlur.setCornerRadius(noticeRadius);
        noticeBlur.setFill(S.bg);
        noticeBlur.setLiquidGlass(S.isLiquid());
        noticeBlur.setBlurRadius(RealtimeBlurView.RADIUS_26PX);
        noticeBlur.setSheen(lightMode ? 0x1FFFFFFF : 0x26FFFFFF);
        noticeBlur.setGlassLift(lightMode ? 8 : 0);
        noticeBlur.setOpacity(240);
        noticeBlur.setTint((S.navTint & 0x00FFFFFF) | (S.isLiquid() ? 0x4D : 0xC4) << 24);
        noticeBlur.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), noticeRadius);
            }
        });
        noticeBlur.setClipToOutline(true);
        noticeWrap.addView(noticeBlur, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        noticeWrap.addView(noticeBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        noticeWrap.setVisibility(View.GONE);
        return noticeWrap;
    }

    private void showNotice(String message, int color) {
        if (noticeWrap == null) {
            return;
        }
        root.removeCallbacks(noticeHide);
        noticeBar.setText(message);
        if (S.useBlur) {
            noticeBar.setTextColor(color);
        }
        noticeWrap.setVisibility(View.VISIBLE);
        noticeWrap.setAlpha(0f);
        noticeWrap.setTranslationY(dp(12));
        noticeWrap.animate().alpha(1f).translationY(0f).setDuration(180).start();
        root.postDelayed(noticeHide, 3600);
    }

    private void hideNotice() {
        if (noticeWrap == null || noticeWrap.getVisibility() != View.VISIBLE) {
            return;
        }
        noticeWrap.animate().alpha(0f).translationY(dp(12)).setDuration(160)
                .withEndAction(() -> noticeWrap.setVisibility(View.GONE)).start();
    }

    /*
     * 曾经在这里的 liveProbe(String) 已经删掉了。
     *
     * 它拿一段假进度把 LiveCard 演一遍——「这台机器的系统愿不愿意把我们的通知提升到状态栏
     * 那颗胶囊里」这件事**没有任何回调**，只有屏幕能回答，所以当时只能发一条真的看。
     * 2026-11-19 那张卡已经在真机上跑通（邀请、进度、完成、失败、取消五种形态都验过），这个
     * 问题有了常设答案，探针就不必再带着一段会过期的假数据走。
     *
     * 要再问一次的话（换了机型、换了 ROM），LiveCard.invite/update/finish 都是包内可见的，
     * 二十行就能重新搭起来，比维护一份假进度便宜。
     */
}
