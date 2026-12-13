package com.oshare.airdrop.send;

import com.oshare.airdrop.Log;
import com.oshare.airdrop.ui.GlassDialog;
import com.oshare.airdrop.ui.PanelGlass;
import com.oshare.airdrop.R;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.SendActivity;
import com.oshare.airdrop.ui.Ui;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

/**
 * 发送面板的壳（评审拆分路线：从 {@code SendActivity} 切出来的最后一块）。
 *
 * <p>这里管三件互相牵连的事：把面板放进一个独立窗口（Dialog + 系统模糊 + 圆角染色）、
 * 把它从上滑进来、以及拦住纵向拖动决定回弹还是滑出。位置只有一个真相 {@link #placed}，
 * {@code top} 和 {@code translationY} 都是它的投影——模糊按视图 bounds 采样，所以位移
 * 必须改真正的 {@code top}，不能只动渲染层。
 *
 * <p>内容不在这里。{@link Host#onShellReady()} 把填充权交回 Activity（那里有设备账本、
 * 标题、雷达和传输状态），{@link #contentView()} 是它拿到的容器。反过来，手势要动的东西
 * 也全在这一层：返回键、标题上的返回按钮和下滑都走 {@link #close()}；雷达在拖动时照常转，
 * 层切换可能吞掉它的一次 invalidate，还层之后由 {@link Host#radarWake()} 补一次。
 */
public final class SendPanel {

    /** Activity 侧的读口与出口：颜色来自 Scheme，内容与页面收尾在 Activity。 */
    public interface Host {
        public float density();

        public boolean light();

        /** 没有玻璃时那块不透明页底。 */
        public int sheetColor();

        /** 盖在模糊之上的染色。 */
        public int glassTint();

        /** 层还回去之后把雷达的帧循环挂回来。 */
        public void radarWake();

        /** 壳搭好了，现在把内容填进 {@link SendPanel#contentView()}。 */
        public void onShellReady();

        /** 面板窗口已关，Activity 随之结束。 */
        public void onPanelClosed();
    }

    /** 上滑进来的时长。比系统对话框略慢：它是整块面板在动，不是一个小窗在淡入。 */
    private static final int ENTER_MS = 340;
    /** 下滑走人的时长。要短：手指已经做了决定，动画只是收尾。 */
    private static final int EXIT_MS = 220;
    /** 回弹的时长。 */
    private static final int SPRING_MS = 240;

    /**
     * 跟手的阻尼：每个输入事件把「还差的距离」走掉这么多。
     *
     * <p>匀速拖动时它有一个恒定的稳态误差，大小是「每个事件走过的位移 × (1−k)/k」。这里取
     * 0.5，也就是误差等于一个事件的位移：以每秒 1000 像素拖、120Hz 输入算，约 8 像素，不到
     * 半个指甲盖；慢慢拖时误差不到 1 像素。手指一停，目标不再移动，这个误差在几个事件内归零
     * ——所以它是「跟得上但有一点分量」，不是「一直落后一截」。
     *
     * <p>为什么必须有它：输入事件是离散的，屏幕是 120Hz，而手指不是。没有阻尼，位置就是每来
     * 一个事件跳一下；有了它，位置是连续的。这也是「阻尼调大一点」能被感知到的唯一方式。
     */
    private static final float FOLLOW = 0.5f;

    /** 面板顶部留空高度（对齐一加互传 IOSShareActivity 的 coui_panel_min_padding_top = 40dp）。 */
    private static final float TOP_OFFSET_DP = 40f;

    /** 面板顶部的圆角（对齐一加互传 IOSShareActivity 实测 180px @ 640dpi = 45dp）。 */
    private static final float CORNER_DP = 45f;

    /** 面板背景的实时模糊半径：浅色与深色统一 81dp（深色 54dp 再加 50%，浅色同半径配合通透混合模式）。 */
    private static final float BLUR_LIGHT_DP = 81f;
    private static final float BLUR_DARK_DP = 81f;

    /** 面板模糊背景之上叠加的 35% 罩层：浅色用灰白色亮罩、深色用黑色暗罩（仅作用于面板玻璃内部，不压暗底层页面）。 */
    private static final int GLASS_LIGHT_SCRIM = 0x59F2F3F5;
    private static final int GLASS_DARK_SCRIM = 0x59000000;

    /**
     * 往下拖出去多远才算「要关」。按面板高度的比例算，不是固定像素——这块面板在不同分辨率上
     * 高度差很多，写死像素在小屏上会变成「一碰就走」。
     *
     * <p>一开始是 0.18（不到五分之一）。太浅了：手指在面板上往下带一下、想够到下面的内容，
     * 只要越过这条线、抬手时又带了一点速度，面板就关掉了。而「我要关掉」和「我想往下看看」
     * 在中段本来就是分不清的，得过了三成才算意图明确。
     *
     * <p>甩动（速度过阈值）不看这一条：短促、方向明确，没有「想够内容」这种解释。
     */
    private static final float LEAVE_FRACTION = 0.28f;

    private final Host host;
    private final Context context;
    private float density;

    /** 全屏外层容器：承载顶部半透明暗罩（点空白可关闭）以及距顶 40dp 的面板本体。 */
    private final FrameLayout backdrop;
    /** 面板背后的半透明暗罩，随拖动/滑入滑出平滑淡入淡出。 */
    private final View scrim;
    /** 面板顶缘外侧的柔和抬升阴影（内部完全镂空，不透黑也不压暗整屏）。 */
    private final EdgeShadow edgeShadow;
    /** 面板在父容器中的自然顶部偏移（40dp = 一加互传 coui_panel_min_padding_top）。 */
    private int baseTopPx;
    /** 根：负责下滑关闭与上滑进入。它在配置变更时**不**重建，重建的是它里面的内容。 */
    private final Sheet sheet;
    /** 内容容器。Activity 的 {@code rebuild} 清空它再填。 */
    private FrameLayout content;
    /**
     * 拖动期间需要提升为 {@link View#LAYER_TYPE_HARDWARE} 的子视图列表。
     * <p>用于避开顶部使用 {@code OplusViewBackgroundRenderEffect} 的原生玻璃返回按钮：
     * 若把整个 {@code content} 放进离屏硬件层，返回按钮的背景渲染效果会脱离实时背景通道，
     * 导致下滑拖动期间按钮变灰。
     */
    private final java.util.List<View> layerTargets = new java.util.ArrayList<>();
    /** 面板的窗口。它不参与任务栈，也就不会被系统摆成小窗、不会在最近任务里留一张卡。 */
    private Dialog dialog;
    /** 正在跑的那段位移（上滑、回弹、滑出）。按下时要能把它停掉。 */
    private ValueAnimator slide;
    private final Runnable installGlassTask = this::installGlass;
    private Runnable slideInTask;
    private final Runnable closeFallback = () -> {
        if (this.closing) {
            dismissPanel();
        }
    };
    /** 面板背景的实时模糊；{@code null} 表示这台机器给不了，走纯色退路。 */
    private PanelGlass glass;
    /** 盖在模糊之上的染色层（无原生 OplusBlurParam 材质时的退路）。 */
    private View tint;
    /** 面板上方左右圆角像素值（固定 45dp，对齐一加互传 IOSShareActivity）。 */
    private float topCornerPx;

    /**
     * 面板**应当**画在哪（相对它自己的自然位置 0）。位置只有这一个真相。
     *
     * <p>{@code top} 和 {@code translationY} 都是它的投影，见 {@link #apply()}。
     *
     * <p>为什么需要一个字段而不是读 {@code getTop()}：视图的位置不是只有我们在改。布局一遍
     * ——到 inset、换主题、设备列表重建、文字变了要重新量——父容器就会把子视图摆回它自己算出来
     * 的那个位置，也就是 0。以前 {@link #place} 拿 {@code getTop()} 当「现在在哪」，于是一次
     * 布局之后，下一帧算出「从 0 走到 y」的整段差，把面板又整个推回去：屏幕上就是上滑到一半
     * 突然顿一下、甚至来回弹。
     */
    private float placed;

    /** 正在滑出。防止连按两次返回键跑两遍动画。 */
    private boolean closing;
    /** 正在拖动 / 正在做位移动画。它决定雷达要不要每 32ms invalidate 一次。 */
    private boolean dragging;
    /** 圆形前置摄像头底缘距屏幕顶部的像素坐标，用于限制面板刚性上滑顶部不超过摄像头底部。 */
    private int cameraBottomPx;
    /** 设备列表滚动区（仅在显示设备态非空）：手指落在此区域上滑时由设备区做柔性回弹，面板不拦截。 */
    private View deviceScrollView;
    /** 底部提示卡片：面板上滑时以卡片顶部（即设备显示区底部）为轴保持卡片静止不跟随上浮。 */
    private View fixedBottomCard;

    public SendPanel(Context context, Host host) {
        this.context = context;
        this.host = host;
        this.density = host.density();
        this.baseTopPx = dp(TOP_OFFSET_DP);
        this.topCornerPx = dp(CORNER_DP);
        this.backdrop = new FrameLayout(context);
        this.scrim = new View(context);
        this.scrim.setOnClickListener(view -> close());
        this.edgeShadow = new EdgeShadow(context);
        this.sheet = new Sheet(context);
    }

    private int dp(float value) {
        return Ui.dp(density, value);
    }

    // ------------------------------------------------------------------ 窗口

    /**
     * 给面板装上那块会跟着它走的玻璃。
     *
     * <p>必须在 attach 之后：模糊 Drawable 由 {@code ViewRootImpl} 创建，而它是 attach 的产物。
     * {@link View#post} 恰好满足这一点——视图还没 attach 时，排进去的 Runnable 会等到 attach
     * 之后才跑。
     *
     * <p>拿不到就什么也不做，面板保持 {@link Host#sheetColor()} 那个不透明页底：一块实心的纸，
     * 不是玻璃，但读得清、拖得动。
     */
    private float blurDp() {
        return host.light() ? BLUR_LIGHT_DP : BLUR_DARK_DP;
    }

    private void installGlass() {
        PanelGlass panel = PanelGlass.attach(sheet);
        if (panel == null) {
            // 这台机器没有那两条隐藏路径。面板留在不透明页底上——能读、能拖，只是不是玻璃。
            Log.i("OPAirDrop", "panel glass: unavailable, solid background");
            return;
        }
        glass = panel;
        // 使用标准圆角模式（smoothCorner=false），与 sheet 的圆角 Outline 与边界描边逐像素对齐，消除顶角错位。
        boolean material = panel.applyMaterial(host.light(), false);
        boolean round = panel.corners(topCornerPx, 0f);
        int radiusPx = dp(blurDp());
        boolean blur = panel.radius(radiusPx);
        sheet.setBackground(panel.drawable());
        tintSheet();
        sheet.invalidateOutline();
        Log.i("OPAirDrop", "panel glass: " + panel.source()
                + " material=" + material
                + " radius=" + radiusPx + (blur ? "" : "(rejected)")
                + " corner=" + Math.round(topCornerPx) + (round ? "" : "(rejected)"));
    }

    /** 系统栏图标跟着深浅走。主题里那两条只在窗口创建时生效一次。 */
    private void applyWindowBars() {
        Window window = dialog == null ? null : dialog.getWindow();
        WindowInsetsController controller = window == null ? null : window.getInsetsController();
        if (controller == null) {
            return;
        }
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(host.light() ? mask : 0, mask);
    }

    /** 换配色或配置变更时重刷密度/布局指标、材质、模糊半径、染色层与系统栏；没有玻璃时它就是不透明的页底。 */
    public void refreshTheme() {
        float nextDensity = host.density();
        if (Math.abs(nextDensity - density) > 0.001f) {
            density = nextDensity;
            baseTopPx = dp(TOP_OFFSET_DP);
            topCornerPx = dp(CORNER_DP);
            int shadowPadPx = dp(EdgeShadow.PAD_DP);
            int shadowHeightPx = shadowPadPx + Math.round(topCornerPx) + dp(8);
            ViewGroup.LayoutParams sLp = edgeShadow.getLayoutParams();
            if (sLp instanceof FrameLayout.LayoutParams shadowLp) {
                shadowLp.height = shadowHeightPx;
                shadowLp.topMargin = Math.max(0, baseTopPx - shadowPadPx);
                edgeShadow.setLayoutParams(shadowLp);
            }
            ViewGroup.LayoutParams shLp = sheet.getLayoutParams();
            if (shLp instanceof FrameLayout.LayoutParams sheetLp) {
                sheetLp.topMargin = baseTopPx;
                sheetLp.bottomMargin = -baseTopPx;
                sheet.setLayoutParams(sheetLp);
            }
            sheet.invalidateOutline();
            sheet.requestApplyInsets();
        }
        applyWindowBars();
        if (glass != null) {
            glass.applyMaterial(host.light(), false);
            glass.corners(topCornerPx, 0f);
            glass.radius(dp(blurDp()));
            sheet.invalidate();
        }
        sheet.setForeground(GlassDialog.sheetBorderForeground(density, host.light(), topCornerPx));
        edgeShadow.invalidate();
        tintSheet();
    }

    /** 叠在模糊之上的染色层：浅色叠 35% 灰白色亮罩、深色叠 35% 黑色暗罩，增强前景文字对比度。 */
    private void tintSheet() {
        if (tint == null) {
            return;
        }
        if (glass != null && glass.hasMaterial()) {
            tint.setBackground(shape(host.light() ? GLASS_LIGHT_SCRIM : GLASS_DARK_SCRIM));
            return;
        }
        tint.setBackground(shape(glass != null ? host.glassTint() : host.sheetColor()));
    }

    /** 面板轮廓：上两角圆、下两角方——它是从底边长出来的一整块，底边在屏幕外面。 */
    private GradientDrawable shape(int color) {
        GradientDrawable shape = new GradientDrawable();
        float radius = topCornerPx;
        shape.setCornerRadii(new float[]{radius, radius, radius, radius, 0f, 0f, 0f, 0f});
        shape.setColor(color);
        return shape;
    }

    // ------------------------------------------------------------------ 骨架

    /** 搭壳。内容由 {@link Host#onShellReady()} 回填——那是 Activity 的账。 */
    public void build() {
        sheet.setBackground(shape(host.sheetColor()));
        sheet.setForeground(GlassDialog.sheetBorderForeground(density, host.light(), topCornerPx));

        // 圆角只有一个来源：这个裁剪（对齐一加互传 IOSShareActivity 顶部 45dp 大圆角）。
        sheet.setClipToOutline(true);
        sheet.setOutlineProvider(new android.view.ViewOutlineProvider() {
            private final RectF box = new RectF();
            private final Path path = new Path();

            @Override
            public void getOutline(View view, Outline outline) {
                float corner = topCornerPx;
                box.set(0f, 0f, view.getWidth(), view.getHeight());
                path.reset();
                path.addRoundRect(box,
                        new float[]{corner, corner, corner, corner, 0f, 0f, 0f, 0f},
                        Path.Direction.CW);
                // 上圆下方是凸的，可以走 setConvexPath；Outline 自己的 setRoundRect 只能四角同值。
                outline.setConvexPath(path);
            }
        });

        // 染色层：仅在非原生材质退路下生效（原厂 OplusBlurParam 自带 blendColor/mixColor，无额外描边）。
        tint = new View(context);
        tint.setBackground(shape(host.sheetColor()));
        sheet.addView(tint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        content = new FrameLayout(context);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        sheet.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 面板顶部已距屏幕顶 40dp（对齐 IOSShareActivity coui_panel_min_padding_top），
        // 内部顶部留白 10dp（合计 50dp = 200px，对齐 IOSShareActivity panel_content），
        // 底部多延伸 baseTopPx 的余量（sheetLp.bottomMargin = -baseTopPx）并在 content.paddingBottom 补齐，
        // 这样面板刚性上滑时底部紧贴屏幕底缘绝不露缝（以面板底部为轴）。
        sheet.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            android.view.DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null && !cutout.getBoundingRectTop().isEmpty()) {
                android.graphics.Rect r = cutout.getBoundingRectTop();
                if (r.bottom > 0 && r.bottom < bars.top) {
                    cameraBottomPx = r.bottom;
                } else if (r.width() > 0 && r.width() < bars.top) {
                    // ColorOS 上 boundingRectTop.bottom 常与状态栏等高，圆形挖孔直径为 r.width() 且垂直居中于状态栏
                    cameraBottomPx = Math.round(bars.top * 0.5f + r.width() * 0.5f);
                } else {
                    cameraBottomPx = Math.round(bars.top * 0.72f);
                }
            } else {
                cameraBottomPx = Math.round(bars.top * 0.72f);
            }
            int topPad = Math.max(dp(10), bars.top - baseTopPx);
            content.setPadding(0, topPad, 0, bars.bottom + baseTopPx);
            return insets;
        });

        backdrop.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 外阴影视图仅覆盖面板顶缘 + 圆角条带（上方留出 PAD_DP 给高斯模糊向外柔化扩散）。
        int shadowPadPx = dp(EdgeShadow.PAD_DP);
        int shadowHeightPx = shadowPadPx + Math.round(topCornerPx) + dp(8);
        FrameLayout.LayoutParams shadowLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, shadowHeightPx);
        shadowLp.topMargin = Math.max(0, baseTopPx - shadowPadPx);
        backdrop.addView(edgeShadow, shadowLp);
        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        sheetLp.topMargin = baseTopPx;
        sheetLp.bottomMargin = -baseTopPx;
        backdrop.addView(sheet, sheetLp);

        host.onShellReady();
    }

    /** Activity 重建内容时拿到的容器。 */
    public FrameLayout contentView() {
        return content;
    }

    /**
     * 把面板放进一个独立窗口。
     *
     * <p># 为什么是 Dialog，而不是 Activity 自己的窗口
     *
     * <p>Activity 的窗口归系统的窗口管理摆布：从相册分享进来时会被塞进自由窗口（小窗），离开后
     * 还会在最近任务里留一张卡。Dialog 的窗口不参与这套逻辑——它只是浮在当前 Activity 之上的
     * 一层，没有任务、不进最近任务。一加互传也是这么做的：`IOSShareActivity` 是 Activity，
     * 面板由 `COUIBottomSheetDialog` 承载；那个 Dialog 的窗口是 `setLayout(-1,-1)` 全屏，和
     * 我们这里一样。
     *
     * <p>Activity 自己用 {@code windowNoDisplay}，屏幕上一个像素都不画。
     */
    public void show() {
        dialog = new Dialog(context, R.style.SendPanelDialog);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(android.graphics.Color.TRANSPARENT));
            // 面板会移到屏幕下方再滑上来，布局不能把它裁在窗口里。
            window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS);
            // 不加窗口级 FLAG_DIM_BEHIND 暗罩，保持背后页面原亮度与毛玻璃通透感；
            // 顶部 40dp 透明空白区仍由 scrim 接管点击关闭。
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0f);
        }
        dialog.setContentView(backdrop);
        // 顶部 40dp 空白区点击关闭由 scrim 的 OnClickListener 走滑出动画，不走 Dialog 瞬时 dismiss。
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnDismissListener(dismissed -> host.onPanelClosed());
        dialog.show();

        refreshTheme();
        // 玻璃要等 attach 之后才装得上（模糊 Drawable 由 ViewRootImpl 创建）。
        sheet.post(installGlassTask);
    }

    /**
     * 先藏起来，等量出高度，再挪到屏幕下方滑上来。
     *
     * <p>不用 {@code onPreDraw} 里 {@code return false} 那一招（取消首帧、下一帧才是动画的
     * 第一帧）：真机上它把整个页面停在了一件都没画的状态——首帧被取消，动画的 invalidate
     * 又被吞掉，窗口有 surface、{@code HAS_DRAWN}，屏幕上却只有背后的桌面。窗口本身是透明
     * 的，所以「先不可见一帧」看不出任何东西，代价为零。
     */
    public void slideIn() {
        sheet.setVisibility(View.INVISIBLE);
        edgeShadow.setVisibility(View.INVISIBLE);
        slideInTask = () -> {
            slideInTask = null;
            if (closing || dialog == null || !dialog.isShowing()) {
                return;
            }
            int height = sheet.getHeight();
            place(height > 0 ? height : dp(600));
            sheet.setVisibility(View.VISIBLE);
            edgeShadow.setVisibility(View.VISIBLE);
            layer(true);
            slideTo(offset(), 0f, ENTER_MS, new DecelerateInterpolator(1.6f),
                    () -> layer(false));
        };
        sheet.post(slideInTask);
    }

    /**
     * 把面板从当前位置动画到 {@code to}。
     *
     * <p>用 {@link ValueAnimator} 而不是 {@code sheet.animate()}：后者只会写 {@code translationY}，
     * 而位移必须走 {@link #place}（真正的 top），否则模糊不跟着面板走。
     */
    private void slideTo(float from, float to, int duration, android.animation.TimeInterpolator curve,
                         Runnable end) {
        cancelSlide();
        ValueAnimator animator = ValueAnimator.ofFloat(from, to);
        animator.setDuration(duration);
        animator.setInterpolator(curve);
        animator.addUpdateListener(frame -> place((Float) frame.getAnimatedValue()));
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (slide == animator) {
                    slide = null;
                }
                if (end != null) {
                    end.run();
                }
            }
        });
        slide = animator;
        animator.start();
    }

    /** 停掉正在跑的位移。按下时要做的第一件事就是它。 */
    private void cancelSlide() {
        if (slide != null) {
            ValueAnimator running = slide;
            slide = null;
            running.cancel();
        }
    }

    /**
     * 把面板提升成一个硬件层，或还回去。
     *
     * <p># 为什么位移必须走层
     *
     * <p>{@code setTranslationY} 不是一次「搬动」，它会让这个 View 连同整棵子树重新绘制一遍：
     * 每一帧都要重新栅格化这块 1440×3168 上的全部文字、再走一遍那条全屏圆角描边路径。文字在
     * 每一帧落到略微不同的亚像素位置上，抗锯齿结果就跟着变——肉眼看到的就是**字在抖**。
     *
     * <p>层之后，内容只栅格化一次，之后每帧只是把这张纹理挪个位置，由合成器完成。
     *
     * <p># 为什么在按下时就建，而不是第一帧移动时
     *
     * <p>建层本身要渲染一遍整棵树、再分配一张全屏纹理——几十毫秒。放在移动的第一帧做，那几
     * 十毫秒就变成了「手指先动了、面板没跟上」。按下到开始移动之间通常有几十毫秒的空档，正好
     * 用掉它：那一刻画面还没位移，慢一点也看不出来。
     */
    /** 注册当前显示的设备列表滚动区（雷达空态传 {@code null}）。 */
    public void setDeviceScrollView(View scrollView) {
        this.deviceScrollView = scrollView;
    }

    /** 注册底部提示卡片：面板上滑时以卡片顶部（设备显示区底部）为轴保持卡片原位不动。 */
    public void setFixedBottomCard(View bottomCard) {
        this.fixedBottomCard = bottomCard;
        if (fixedBottomCard != null) {
            fixedBottomCard.setTranslationY(placed < 0f ? -placed : 0f);
        }
    }

    /** 面板刚性上滑允许的最大位移（保证面板顶缘绝不超过圆形前置摄像头底部）。 */
    private float maxUpwardPullPx() {
        float minTop = cameraBottomPx > 0 ? cameraBottomPx : dp(29);
        return Math.max(0f, baseTopPx - minTop);
    }

    /** 刚性上滑阻尼曲线：无畸变纯位移，渐近上限 {@link #maxUpwardPullPx()}。 */
    private float rigidUpwardOffset(float pullPx) {
        float limit = maxUpwardPullPx();
        if (limit <= 0f || pullPx <= 0f) {
            return 0f;
        }
        return (float) (limit * (1.0 - Math.exp(-pullPx / (limit * 2.2f + 1f))));
    }

    /** 指定拖动期间提升为硬件层的子视图（避开挂有实时背景模糊的返回按钮）。 */
    public void setLayerTargets(View... views) {
        layerTargets.clear();
        if (views != null) {
            for (View v : views) {
                if (v != null) {
                    layerTargets.add(v);
                }
            }
        }
        if (dragging) {
            for (View v : layerTargets) {
                v.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            }
        }
    }

    private void layer(boolean on) {
        // 只把内容子树（或指定的 layerTargets）提升为硬件层，不提升挂着 BackgroundBlurDrawable 的
        // sheet 本身，也不提升挂着 OplusViewBackgroundRenderEffect 的返回按钮祖先：
        // 把带实时背景模糊的视图放进 LAYER_TYPE_HARDWARE 会脱离实时模糊通道，导致拖动期间变灰。
        int type = on ? View.LAYER_TYPE_HARDWARE : View.LAYER_TYPE_NONE;
        if (!layerTargets.isEmpty()) {
            for (View target : layerTargets) {
                target.setLayerType(type, null);
            }
        } else if (content != null) {
            content.setLayerType(type, null);
        }
        // 2026-12-08 起拖动期间雷达照常转（用户要求）：层里雷达的 invalidate 只让 HWUI 重绘
        // 那一块脏区，不会重新栅格化文字，所以不会带来「字在抖」。
        dragging = on;
        if (!on) {
            // 还回层之后把雷达叫醒。
            //
            // 只 invalidate 面板不够：层里的子 View 各自有一份已经录好的显示列表，父容器重放
            // 一遍并不会重新调它们的 onDraw，于是雷达那个「画完再排下一帧」的自我续命就没被
            // 挂回去——手指抬起来了，环却停在上一次画到的那一圈。见 {@link SendViews.Radar#wake}。
            if (!layerTargets.isEmpty()) {
                for (View target : layerTargets) {
                    target.invalidate();
                }
            } else if (content != null) {
                content.invalidate();
            }
            // Radar.wake 内部统一走带去重的 schedule()：只有一条心跳，叫几次都不会加速。
            // 层切换吞掉的那次 invalidate 由它补上，不必再 post 第二遍。
            host.radarWake();
        }
    }

    // ------------------------------------------------------------------ 关闭

    /**
     * 下滑关闭的根。
     *
     * <p>它同时是内容的父，所以这里拦手势不会漏掉任何一块：从标题、雷达、说明卡上往下拉，
     * 走的都是同一个判定。
     */
    private final class Sheet extends FrameLayout {
        private final int slop;
        private final int fling;
        private VelocityTracker tracker = VelocityTracker.obtain();
        /**
         * 按下那一刻的**屏幕**坐标，不是视图坐标。
         *
         * <p>这是整段手势里唯一必须小心的地方：`event.getY()` 是相对**接住事件的这个视图**算的，
         * 而拖动时移动的恰恰就是这个视图。于是面板每往下走一像素，后续事件的 `getY()` 就少一像素，
         * 手指的真实位移被自己抵消掉一半——手指走 800 像素，面板只走 400。更要紧的是这个抵消带
         * 反馈：本帧算出来的位移会影响下一帧读到的坐标，手指有一像素噪声，面板就来回荡一像素。
         * 这就是「整个界面上下抖动」，和模糊、硬件层、雷达都无关，关掉哪一个都还在。
         *
         * <p>`getRawX/Y()` 相对屏幕，视图怎么移动都不变，反馈回路从根上没有了。
         */
        private float downRawY;
        private float downRawX;
        /**
         * 按下那一刻面板已经在的位置。
         *
         * <p>位移必须相对**这里**算，不能相对 0：一次没滑走的手势结束后，回弹动画的最后一帧
         * 和下一次按下之间可能只隔了几十毫秒，面板停在半路；若还按「手指位移 = 面板位移」，
         * 第一个 MOVE 就会把它从半路拽回顶部——看起来是手指一按，面板自己跳了一下，接着怎么
         * 拖都对不上。真机上撞到的就是这个。
         */
        private float startTop;
        /**
         * 按下去之后真正画出来的位置（{@code getTop()}）。
         *
         * <p>它只在「往下走」和「明显往回拖」时更新，小幅回退保持不动——见 MOVE 分支里的注释。
         * 和 {@link #startTop} 分开是因为两者含义不同：一个是基准，一个是当前落点。
         */
        private float shown;
        /** 这一次触摸里模糊是否已经关掉了。只在第一帧 MOVE 上做一次，不是每帧。 */
        private boolean moving;

        public Sheet(Context context) {
            super(context);
            ViewConfiguration configuration = ViewConfiguration.get(context);
            slop = configuration.getScaledTouchSlop();
            // 三倍最小速度：这个手势要「甩」，不是「慢慢挪一点点」。
            fling = configuration.getScaledMinimumFlingVelocity() * 3;
        }

        /**
         * 布局之后把位置按住。
         *
         * <p>父容器每次布局都会把子视图摆到它算出来的位置——对这个面板来说是 0。上滑、回弹、
         * 滑出、跟手这四段位移全部写成「真实的 top」，所以一次布局就是一次打回原点：面板正在
         * 往上滑，屏幕中间忽然闪一帧回到最上面，再被下一帧推回来。一次手势里只要夹进两次布局，
         * 读起来就是「抖」。
         *
         * <p>这些布局从外面来，不由我们决定：系统栏 inset 到达、发现设备后中部重建、标题下那行
         * 小字从「正在准备……」变成「1 个文件 · 5 B」——每条都发生在上滑那 340 毫秒里。
         *
         * <p>所以位置不交给父容器：它想摆在哪不重要，{@link #placed} 说了算。这里用
         * {@code onLayout} 收拾，是因为 {@code ViewGroup.layout} 是 final——框架在把 frame
         * 设成 0 之后才回调到这里，正好剩下最后一步能改。
         */
        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            super.onLayout(changed, left, top, right, bottom);
            apply();
            if (android.util.Log.isLoggable("OPAirDrop", android.util.Log.DEBUG)
                    && (slide != null || dragging)) {
                Log.d("OPAirDrop", "layout during motion: asked=" + top
                        + " kept=" + getTop() + " slide=" + (slide != null));
            }
        }

        /**
         * 把事件换算到屏幕坐标再交给速度追踪器。
         *
         * <p>理由和 {@link #downRawY} 一样：`VelocityTracker` 看到的是事件自带的坐标，而事件坐标
         * 是相对当前 `top` 的。拖动中 `top` 一直在变，直接喂进去算出来的「速度」里混着面板自己
         * 抵消掉的那一半，甩一下会被判成没甩。加上此刻的 `top` 就还原成屏幕坐标，位移纯粹来自
         * 手指。
         *
         * <p>用副本是因为 `offsetLocation` 会改写事件本身，而事件还要继续往下传。
         */
        private VelocityTracker ensureTracker() {
            if (tracker == null) {
                tracker = VelocityTracker.obtain();
            }
            return tracker;
        }

        void recycleTracker() {
            if (tracker != null) {
                tracker.recycle();
                tracker = null;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            recycleTracker();
        }

        private void track(MotionEvent event) {
            MotionEvent copy = MotionEvent.obtain(event);
            copy.offsetLocation(getLeft(), getTop());
            ensureTracker().addMovement(copy);
            copy.recycle();
        }

        /**
         * 抬手时把层还回去——不管这一次触摸最后被谁接住。
         *
         * <p>点一个按钮、点一格设备，DOWN 之后就往子 view 去了，{@link #onTouchEvent} 再也
         * 不会被调用，于是那里的 {@code layer(false)} 永远等不到。留下来的不只是「层一直挂着」：
         * 雷达在 DOWN 那一刻已经停了，而它停下来之后就没人会再叫它——**点一下界面，搜索动画
         * 就死在那一圈上**。这是人一眼就看得见的那种坏。
         *
         * <p>拖动那条路不在这里收尾：那时 {@code moving} 为真，层要跟着回弹动画一起还回去
         * （见 {@link SendPanel#springBack()}）。提前还掉，回弹的那三百毫秒就会重新逐帧
         * 栅格化，抖的正是它。
         */
        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            // 先记下来：onTouchEvent 的 UP 分支会把 moving 清掉，等 super 返回之后就读不到了。
            boolean dragged = moving;
            boolean handled = super.dispatchTouchEvent(event);
            if (!dragged && !closing
                    && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                layer(false);
            }
            return handled;
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    moving = false;
                    // 上一个回弹或上滑可能还在跑。它每帧都在写位置，和手指写的那个互相覆盖
                    // ——同一帧里先被动画拉回、再被手指推开，读起来就是整个窗口在上下摆。
                    // 先让它停，位置从此只由手指决定。
                    cancelSlide();
                    // 上一段滑出被这一下按停，closing 要放掉：见 onTouchEvent 里的同名分支。
                    closing = false;
                    // 停在哪就从哪接着拖：见 {@link #startTop}。
                    startTop = offset();
                    shown = startTop;
                    ensureTracker().clear();
                    track(event);
                    return false;
                }
                case MotionEvent.ACTION_MOVE -> {
                    float dy = event.getRawY() - downRawY;
                    float dx = Math.abs(event.getRawX() - downRawX);
                    boolean pullDown = dy > slop && dy > dx
                            && !canChildScrollUp(this, downRawX, downRawY);
                    boolean pullUp = dy < -slop && (-dy) > dx
                            && maxUpwardPullPx() > 0f
                            && !isPointInView(deviceScrollView, downRawX, downRawY);
                    if (pullDown || pullUp) {
                        track(event);
                        // 一旦确认是要拖，就把面板内容提升成硬件层：见 {@link SendPanel#layer}。
                        if (!moving) {
                            moving = true;
                            dragging = true;
                            layer(true);
                        }
                        return true;
                    }
                    return false;
                }
                default -> {
                    return false;
                }
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            // 滑出的过程中不接受新的拖动，但**按下**例外：见下面那一支——滑到一半又把手按
            // 回来是「我不想关」，不是「失灵」。
            if (closing && event.getActionMasked() != MotionEvent.ACTION_DOWN) {
                return true;
            }
            track(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN -> {
                    downRawX = event.getRawX();
                    downRawY = event.getRawY();
                    moving = false;
                    cancelSlide();
                    // 上一段滑出被这一下按停：把 closing 放掉，否则它会一直为真，而上面那个
                    // 判断会把此后**每一次**触摸都吞掉——面板从此完全不动，看起来就是卡死。
                    // 这是只能靠真机发现的：close() 的 finish 挂在动画的 end action 上，
                    // 动画被取消，那个 end action 就永远不会跑。
                    closing = false;
                    startTop = offset();
                    shown = startTop;
                    return true;
                }
                case MotionEvent.ACTION_MOVE -> {
                    // 空白处按下时 DOWN 由这个 ViewGroup 自己接住（没有子 view 要它），
                    // 于是后续 MOVE 不进 onInterceptTouchEvent，直接到这里。提升层要在这里
                    // 也做一次，否则从标题或雷达上开始拖，整段都还在每帧重绘。
                    //
                    // 但判据必须和 onInterceptTouchEvent 那条一模一样：按下时手指总会抖几像素，
                    // 没有 slop 这道门，一次「只是点一下」也会 layer(true) → dragging=true →
                    // 雷达停转，直到抬手才恢复。用户看到的就是「碰哪哪停、手走了才转」。
                    float rawDy = event.getRawY() - downRawY;
                    float rawDx = Math.abs(event.getRawX() - downRawX);
                    boolean pullDown = rawDy > slop && rawDy > rawDx;
                    boolean pullUp = rawDy < -slop && (-rawDy) > rawDx
                            && maxUpwardPullPx() > 0f
                            && !isPointInView(deviceScrollView, downRawX, downRawY);
                    if (!moving && !(pullDown || pullUp)) {
                        // 还没确认是要拖：不建层、不停雷达，位置也不跟手。
                        return true;
                    }
                    if (!moving) {
                        moving = true;
                        dragging = true;
                        layer(true);
                    }
                    float rawTarget = startTop + rawDy;
                    float target;
                    if (rawTarget >= 0f) {
                        target = rawTarget;
                    } else if (!isPointInView(deviceScrollView, downRawX, downRawY)) {
                        target = -rigidUpwardOffset(-rawTarget);
                    } else {
                        target = 0f;
                    }
                    shown += (target - shown) * FOLLOW;
                    if (Math.abs(target - shown) < 0.35f) {
                        shown = target;
                    }
                    place(shown);
                    if (android.util.Log.isLoggable("OPAirDrop", android.util.Log.DEBUG)) {
                        Log.d("OPAirDrop", "drag finger=" + rawDy
                                + " panel=" + (shown - startTop) + " top=" + getTop()
                                + " frac=" + getTranslationY());
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    boolean dragged = moving;
                    moving = false;
                    if (!dragged) {
                        // 只是点了一下：层是按下时建的。还层这件事统一在
                        // {@link #dispatchTouchEvent} 里做——那里连「被子 view 接住的点击」
                        // 也收得到，而这里收不到。所以这一支什么也不做，只把手势状态清掉。
                        return true;
                    }
                    if (offset() < 0f) {
                        springBackRigid();
                        return true;
                    }
                    float velocity = 0f;
                    if (tracker != null) {
                        tracker.computeCurrentVelocity(1000);
                        velocity = tracker.getYVelocity();
                    }
                    boolean leave = offset() > getHeight() * LEAVE_FRACTION || velocity > fling;
                    if (leave) {
                        close();
                    } else {
                        springBack();
                    }
                    return true;
                }
                default -> {
                    return true;
                }
            }
        }
        private static boolean isPointInView(View view, float rawX, float rawY) {
            if (view == null || view.getVisibility() != View.VISIBLE || !view.isAttachedToWindow()) {
                return false;
            }
            int[] loc = new int[2];
            view.getLocationOnScreen(loc);
            // 排除顶部为顶栏预留的 paddingTop（设备滚动区向上延伸至顶栏后方以实现模糊穿越，
            // 但顶栏本身属于「非设备显示区」，手指落在顶栏上滑应触发面板刚性上滑）。
            int activeTop = loc[1] + view.getPaddingTop();
            return rawX >= loc[0] && rawX < loc[0] + view.getWidth()
                    && rawY >= activeTop && rawY < loc[1] + view.getHeight();
        }

        private static boolean canChildScrollUp(View view, float rawX, float rawY) {
            if (view.getVisibility() != View.VISIBLE) {
                return false;
            }
            int[] loc = new int[2];
            view.getLocationOnScreen(loc);
            if (rawX < loc[0] || rawX >= loc[0] + view.getWidth()
                    || rawY < loc[1] || rawY >= loc[1] + view.getHeight()) {
                return false;
            }
            if (view instanceof ViewGroup group) {
                for (int i = group.getChildCount() - 1; i >= 0; i--) {
                    if (canChildScrollUp(group.getChildAt(i), rawX, rawY)) {
                        return true;
                    }
                }
            }
            return view.canScrollVertically(-1);
        }
    }

    private void springBack() {
        slideTo(offset(), 0f, SPRING_MS, new DecelerateInterpolator(1.6f),
                () -> layer(false));
    }

    /** 刚性上滑后的干脆回弹（无过冲、无畸变）。 */
    private void springBackRigid() {
        slideTo(offset(), 0f, 220, new DecelerateInterpolator(2.2f),
                () -> layer(false));
    }

    /**
     * 把面板放到 y（相对它在父容器里的自然位置 0）。
     *
     * <p># 为什么不用 translationY
     *
     * <p>面板背景是一块系统给的 {@code BackgroundBlurDrawable}，它按**视图的 bounds** 去采样
     * 背后那块区域。`translationY` 只是渲染层的偏移：`top` 没变，bounds 没变，于是模糊采样的
     * 还是原来那一块，只是被 canvas 平移了——背景和内容对不上，而且每一帧对不上的量都不同，
     * 读起来就是「整个界面在抖」。
     *
     * <p>`offsetTopAndBottom` 改的是视图真正的 `top`，bounds 跟着变，模糊跟着走。一加互传那个
     * 底部弹层拖动时用的也是这一条（`COUIBottomSheetBehavior` 里就是 offset）。
     *
     * <p>代价是它只活到下一次布局：父容器一布局就把 `top` 摆回 0。所以这里不拿 `top` 当位置的
     * 真相，而是先记进 {@link #placed}，由 {@link #apply} 每帧重新投影——布局把 `top` 冲掉了，
     * 下一帧（以及 {@link Sheet#onLayout} 里那一次）再按 `placed` 摆回去。
     */
    private void place(float y) {
        if (y != y) {
            return;   // NaN：动画被取消时出现过一次，别把它写进位置
        }
        placed = y;
        apply();
    }

    /**
     * 把 {@link #placed} 投影到 {@code top}、{@code translationY} 与背景暗罩透明度上。
     *
     * <p>布局之后必须再调一次：一次布局会把 {@code top} 摆回 {@link #baseTopPx}（面板在父容器里的自然位置）。
     * {@link Sheet#onLayout} 里就干这件事。
     */
    private void apply() {
        // 整数部分给 top：模糊按视图的 bounds 采样，bounds 必须是整数像素，否则每帧都要替
        // 视图取一次整，模糊区域会在两个像素之间跳。
        double floor = Math.floor(placed);
        int whole = baseTopPx + (int) floor;
        int delta = whole - sheet.getTop();
        if (delta != 0) {
            sheet.offsetTopAndBottom(delta);
        }
        int shadowDelta = (whole - edgeShadow.padTopPx()) - edgeShadow.getTop();
        if (shadowDelta != 0) {
            edgeShadow.offsetTopAndBottom(shadowDelta);
        }
        // 小数部分给渲染层。1400 像素高的面板，手指慢速拖动时每个事件只走零点几像素，全压进
        // top 就只能取整：走三帧才动一像素，读起来是「一格一格地跳」。这不到一像素的余量交给
        // translationY，合成器按亚像素插值，位移就是连续的。
        float sub = (float) (placed - floor);
        sheet.setTranslationY(sub);
        edgeShadow.setTranslationY(sub);
        // 上滑（placed < 0）时以提示卡片顶部（设备显示区底部）为轴：卡片反向抵消面板上移，保持静止；
        // 下滑关闭（placed >= 0）时卡片随面板整体滑出。
        if (fixedBottomCard != null) {
            fixedBottomCard.setTranslationY(placed < 0f ? -placed : 0f);
        }
    }

    /**
     * 面板顶部圆角轮廓外侧的单层高斯柔化抬升阴影：
     * 仅占顶部约 70dp 条带并启用单次 {@code BlurMaskFilter} 高斯模糊，同时用 {@code clipOutPath}
     * 彻底挖空面板内部，既无多层色带阶梯、也不透黑或压暗整屏。
     */
    private final class EdgeShadow extends View {
        static final float PAD_DP = 20f;
        private final int padPx;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final Path innerPath = new Path();
        private final RectF box = new RectF();

        EdgeShadow(Context context) {
            super(context);
            this.padPx = dp(PAD_DP);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setMaskFilter(new android.graphics.BlurMaskFilter(
                    dp(11), android.graphics.BlurMaskFilter.Blur.NORMAL));
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
        }

        int padTopPx() {
            return Math.min(baseTopPx, padPx);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            int padTop = padTopPx();
            if (w <= 0 || h <= padTop) {
                return;
            }
            float sheetTop = padTop;
            float c = topCornerPx;

            innerPath.reset();
            box.set(0f, sheetTop, w, h + c);
            innerPath.addRoundRect(box, new float[]{c, c, c, c, 0f, 0f, 0f, 0f}, Path.Direction.CW);

            canvas.save();
            canvas.clipOutPath(innerPath);
            paint.setColor(host.light() ? 0x24000000 : 0x38000000);
            canvas.drawPath(innerPath, paint);
            canvas.restore();
        }
    }

    /** 面板此刻真正画在哪。就是 {@link #placed}——不读 {@code getTop()}，理由见那里。 */
    private float offset() {
        return placed;
    }

    /** 滑出屏幕再结束。返回键与下滑走同一条路，读起来是同一个动作。 */
    public void close() {
        if (closing) {
            return;
        }
        closing = true;
        // 返回键那条路没有拖动过，层还没建；滑出去的这段同样要走层。
        layer(true);
        slideTo(offset(), sheet.getHeight(), EXIT_MS,
                new AccelerateInterpolator(1.4f), this::dismissPanel);
        // 兜底。上面那个 end action 挂在动画上，而动画是可以被下一次按下取消的——那一刻
        // finish 就永远不会来，页面停在一半、closing 一直为真。带着 closing 再判一次：中途
        // 被按停时那个标记已经被清掉，这一下什么也不做。
        sheet.removeCallbacks(closeFallback);
        sheet.postDelayed(closeFallback, EXIT_MS + 150);
    }

    /** 宿主 Activity 销毁时同步释放动画、回调、速度追踪器与窗口，杜绝 WindowLeaked。 */
    public void destroyNow() {
        closing = true;
        cancelSlide();
        sheet.removeCallbacks(installGlassTask);
        sheet.removeCallbacks(closeFallback);
        if (slideInTask != null) {
            sheet.removeCallbacks(slideInTask);
            slideInTask = null;
        }
        sheet.recycleTracker();
        if (dialog != null) {
            dialog.setOnDismissListener(null);
            if (dialog.isShowing()) {
                try {
                    dialog.dismiss();
                } catch (IllegalArgumentException ignored) {
                }
            }
            dialog = null;
        }
    }

    /** 关掉面板窗口，Activity 随之结束（Dialog 的 dismiss 回调里 finish）。 */
    private void dismissPanel() {
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        } else {
            host.onPanelClosed();
        }
    }
}
