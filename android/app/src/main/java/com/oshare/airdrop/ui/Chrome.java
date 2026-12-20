package com.oshare.airdrop.ui;

import com.oshare.airdrop.R;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * 页面里所有零件的出处：卡片、行、徽章、按钮、图标砖、分隔线。
 *
 * <p># 为什么要有这一层
 *
 * <p>三个页面的行长得一样，而这套 UI 的「一样」是很具体的一串数字：卡片圆角 22dp、内边距
 * 18/16、行高 66dp、图标砖 44dp、砖与文字之间 12dp、分隔线从 74dp 处开始（= 18 内边距 + 44
 * 砖 + 12 间隙）。这些数字抄在三个文件里，改一次就要改三处，漏掉一处就是「这一页的行比那一页
 * 高两像素」——没人能说清哪里不对，但都看得出来。
 *
 * <p># 为什么带着配色进来
 *
 * <p>零件的颜色全部来自 {@link Scheme}。工具箱自己不去问「现在是不是深色」：那种判断散落在
 * 二十个方法里，只要有一处漏了，深色模式下就会出现一个白底的行。模式在构造时定下，之后每个
 * 零件只管取色。
 */
public final class Chrome {
    /** 卡片圆角。行内的按下高亮要跟它对齐，所以是公用的。 */
    private static final float CARD_RADIUS = 22f;
    /** 左侧图标边长（无方形底块，直接左对齐 ROW_PAD）。 */
    private static final int TILE = 24;
    /** 行内左右内边距。卡片自己是 0 内边距，全部下放到行上，按下高亮才能满幅。 */
    private static final int ROW_PAD = 18;
    /**
     * 正文左右留白，也就是卡片离屏幕边多远。三种风格、所有页面同一个数，卡片一样宽；璃光的
     * 标题胶囊与子页圆形返回键也对齐这条边。
     */
    public static final int PAGE_SIDE_DP = 18;
    /** 分组标题相对卡片左缘的缩进。三种风格一致，题头左缘都在屏幕边往里 PAGE_SIDE_DP + 6dp。 */
    private static final int SECTION_INSET_DP = 6;
    /** 图标与文字之间的间隙。 */
    private static final int GAP = 14;
    /** 设备信息类的行高。 */
    private static final int ROW_HEIGHT = 66;

    /**
     * 标题栏的高度：系统状态栏下面那一条。三种风格、主页与子页共用这一个数——COUI / Material 3
     * 的整条顶栏就是这么高，璃光的浮动胶囊与子页圆形返回键在这条带子里垂直居中，于是所有页面
     * 的标题文字落在同一条水平线上。
     */
    public static final int TITLE_BAR_DP = 56;
    /** 标题字号：主页「OPAirDrop」与子页返回键旁的页名同一个字号，一律粗体。 */
    public static final float TITLE_SP = 20f;
    /** 分组标题字号：三种风格、主页子页一样大（{@link #sectionTitle}）。 */
    public static final float SECTION_SP = 13f;
    /**
     * 正文与标题栏之间的留白。加上 {@link #pageBody} 自带的 4dp，第一行内容（分组标题或卡片）
     * 落在标题栏下沿往下 14dp：分组标题自己没有上留白，再近就顶到胶囊下沿上了。
     */
    private static final int BODY_GAP_DP = 10;

    /** 提示条：外壳里那颗浮动玻璃胶囊。页面自己弹 toast 的话，材质就断在那一处。 */
    public interface Notice {
        public void show(String message, int color);
    }

    /**
     * 滚动钩子：页面里的滚动容器把滚动位置交给外壳。
     *
     * <p>这两个回调是外壳的两件动画的触发源：导航胶囊在内容上滑时下沉、下滑时浮回；标题胶囊
     * 的霜面/描边/阴影跟着内容的滚动进度生长。页面自己不知道胶囊的存在，所以由外壳注册进来。
     */
    public interface ScrollHooks {
        /** {@code up=true} 表示内容往上滚（手指往上推），也就是用户在往下翻。 */
        public void onScrollDirection(boolean up);

        /** 每一次滚动位置变化。用于标题胶囊的边界进度。 */
        public void onScrollChanged();
    }

    private final Activity host;
    private final Scheme scheme;
    private Notice notice;
    private ScrollHooks hooks;
    private final Set<Dialog> trackedDialogs = Collections.newSetFromMap(new WeakHashMap<>());

    public Chrome(Activity host, Scheme scheme) {
        this.host = host;
        this.scheme = scheme;
    }

    public void trackDialog(Dialog dialog) {
        if (dialog != null) {
            UiPrefs.applyLayoutDirection(dialog, host);
            trackedDialogs.add(dialog);
        }
    }

    public void dismissTrackedDialogs() {
        if (trackedDialogs.isEmpty()) {
            return;
        }
        ArrayList<Dialog> snapshot = new ArrayList<>(trackedDialogs);
        trackedDialogs.clear();
        for (Dialog dialog : snapshot) {
            GlassDialog.dismissImmediately(dialog);
        }
    }

    public Scheme scheme() {
        return scheme;
    }

    public void setNotice(Notice sink) {
        notice = sink;
    }

    public void setScrollHooks(ScrollHooks sink) {
        hooks = sink;
    }

    /**
     * 说一句话，用外壳那颗浮动胶囊。
     *
     * <p># 为什么只有一种颜色
     *
     * <p>这颗胶囊是**同一块玻璃**：同一个 {@code noticeWrap}、同一个模糊半径、同一个圆角。
     * 既然外壳只有一条，文字就不该有三种颜色——以前调用方各自传 {@code S.red} / {@code S.green}
     * / {@code S.orange}，同一颗玻璃上跳出红字绿字，读起来像三条不同的提示条，而它们其实是同一
     * 条。现在颜色由这里定死成正文色，调用方只说「说什么」，不说「用什么颜色说」。
     *
     * <p>失败要不要标红，是另一个问题：标红的地方在这张卡片自己的副标题上（例如功能页回执那一
     * 行），那里有空间写清原因，而胶囊只有一行字、两秒半。
     *
     * <p>没有外壳时（单元里、或这一页自己 new 的 {@link Chrome}）什么也不做。
     */
    public void say(String message) {
        if (notice != null) {
            notice.show(message, scheme.text);
        }
    }

    public int dp(float value) {
        return Ui.dp(host.getResources().getDisplayMetrics().density, value);
    }

    // -------------------------------------------------------------- 容器

    public LinearLayout column() {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    public LinearLayout row() {
        LinearLayout line = new LinearLayout(host);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    /**
     * 一张卡片：按当前风格取圆角与表面色（璃光 22dp、COUI 16dp、Material 3 20dp）。左右内边距
     * 三种风格都是 {@link #ROW_PAD}，和整行按钮卡片里的行一样——同一页上两种卡片的内容左缘对齐。
     */
    public LinearLayout card() {
        LinearLayout box = column();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(scheme.card);
        bg.setCornerRadius(dp(scheme.cardRadiusDp));
        box.setBackground(bg);
        box.setPadding(dp(ROW_PAD), dp(16), dp(ROW_PAD), dp(16));
        return box;
    }

    /**
     * 装整行按钮的卡片：内边距清零。
     *
     * <p>卡片自带的内边距会让行缩在中间，按下高亮就只在中间那一块出现；清零之后行是满幅的，
     * 高亮从卡片边缘铺到另一侧边缘，和分隔线严格对齐。
     */
    public LinearLayout rowCard() {
        LinearLayout box = card();
        box.setPadding(0, 0, 0, 0);
        return box;
    }

    /**
     * 页面正文：左右留白 {@link #PAGE_SIDE_DP}（三种风格、所有页面一样，卡片一样宽），底部留给
     * 底栏。真正的让位在 applyInsets 里改。
     */
    public LinearLayout pageBody() {
        LinearLayout body = column();
        body.setClipChildren(false);
        body.setClipToPadding(false);
        body.setPadding(dp(PAGE_SIDE_DP), dp(4), dp(PAGE_SIDE_DP), dp(28));
        return body;
    }

    /**
     * 页面的滚动容器：正文装进来，顺带把滚动位置转给外壳。
     *
     * <p>背景必须透明——滚动容器默认是主题的窗口底色，不透明就会把身后的 {@code frostVeil}
     * 整块盖住，顶部渐近模糊当场失效（看起来像「模糊没生效」，其实是被挡了）。竖向滚动条也关
     * 掉，它是另一种材质。
     *
     * <p>{@code dy} 用 2dp 做阈值：滚动开始时会有 1px 级别的抖动，不设阈值的话胶囊会在手指刚
     * 碰上去的一瞬间抖一下。
     */
    public BounceScrollView scroller(LinearLayout body) {
        BounceScrollView scroll = new BounceScrollView(host);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.TRANSPARENT);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(body);
        final int[] dirAccum = {0};
        final int dirThreshold = dp(14);
        scroll.setOnScrollChangeListener((view, scrollX, scrollY, oldX, oldY) -> {
            int dy = scrollY - oldY;
            if (hooks != null) {
                if (!scroll.isRestoring() && dy != 0) {
                    if ((dirAccum[0] > 0 && dy < 0) || (dirAccum[0] < 0 && dy > 0)) {
                        dirAccum[0] = 0;
                    }
                    dirAccum[0] += dy;
                    if (dirAccum[0] > dirThreshold) {
                        dirAccum[0] = 0;
                        hooks.onScrollDirection(true);
                    } else if (dirAccum[0] < -dirThreshold) {
                        dirAccum[0] = 0;
                        hooks.onScrollDirection(false);
                    }
                }
                hooks.onScrollChanged();
            }
        });
        return scroll;
    }

    // -------------------------------------------------------------- 文字

    public TextView text(String value, float sizeSp, boolean bold, int color) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTypeface(bold
                ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                : Typeface.DEFAULT,
                bold ? Typeface.BOLD : Typeface.NORMAL);
        view.setTextColor(color);
        view.setTextDirection(UiPrefs.isForceRtlEnabled(host)
                ? View.TEXT_DIRECTION_RTL
                : View.TEXT_DIRECTION_LTR);
        return view;
    }

    public TextView caption(String value) {
        return text(value, 12.5f, false, scheme.textDim);
    }

    /** 标题文字：主页标题栏与子页顶栏共用（{@link #TITLE_SP}，粗体）。 */
    public TextView titleText(String value) {
        return text(value, TITLE_SP, true, scheme.text);
    }

    /**
     * 璃光浮动标题胶囊的高度，也是子页圆形返回键的直径：标题字加上下各 4dp，至少 36dp。两处都
     * 按这一个数排，主页胶囊和子页返回键才严格一样大。
     */
    public int capsuleHeight() {
        TextView sample = titleText("OPAirDrop");
        sample.setPadding(dp(11), dp(4), dp(11), dp(4));
        int unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        sample.measure(unspec, unspec);
        return Math.max(dp(36), sample.getMeasuredHeight());
    }

    /** 浮动胶囊 / 圆形返回键的上边距：在状态栏下那条 {@link #TITLE_BAR_DP} 高的带子里垂直居中。 */
    public int floatingTop(int insetTop, int height) {
        return insetTop + Math.max(0, (dp(TITLE_BAR_DP) - height) / 2);
    }

    /**
     * 正文滚动区的上内边距：状态栏 + 标题栏 + 留白。主页三页与子页都用它，正文从同一高度开始。
     * 大字号下璃光胶囊可能比标题栏还高，那时按胶囊算，正文不会钻到胶囊底下。
     */
    public int bodyTop(int insetTop) {
        int bar = dp(TITLE_BAR_DP);
        if (scheme.isLiquid()) {
            bar = Math.max(bar, capsuleHeight());
        }
        return insetTop + bar + dp(BODY_GAP_DP);
    }

    /**
     * 分组标题。字号（{@link #SECTION_SP}）、上下留白（上 0、下 8dp）和左缩进
     * （{@link #SECTION_INSET_DP}）三种风格一样：每一页正文的第一个分组标题都落在同一高度、
     * 一样大，左缘都在同一条竖线上，换风格、进子页都不跳。风格只体现在颜色、字重和字距上——
     * 璃光灰色粗体全大写宽字距；COUI 中性灰常规体；Material 3 主色粗体。
     */
    public TextView sectionTitle(String label) {
        TextView view;
        if (scheme.isMaterial3()) {
            view = text(label, SECTION_SP, true, scheme.accent);
            view.setAllCaps(false);
            view.setLetterSpacing(0.01f);
        } else if (scheme.isCoui()) {
            view = text(label, SECTION_SP, false, scheme.textDim);
            view.setAllCaps(false);
            view.setLetterSpacing(0.01f);
        } else {
            view = text(label, SECTION_SP, true, scheme.textDim);
            view.setAllCaps(true);
            view.setLetterSpacing(0.08f);
        }
        view.setPadding(dp(SECTION_INSET_DP), 0, dp(SECTION_INSET_DP), dp(8));
        return view;
    }

    // ------------------------------------------------------------ 布局参数

    public LinearLayout.LayoutParams mm(int width, int height, float weight) {
        return new LinearLayout.LayoutParams(width, height, weight);
    }

    public LinearLayout.LayoutParams margins(int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = mm(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f);
        lp.topMargin = dp(topDp);
        lp.bottomMargin = dp(bottomDp);
        return lp;
    }

    /**
     * 分隔线的参数。
     *
     * <p>一条空的 {@link View} 没有内在尺寸，高度不钉死就会塌成 0——分隔线消失这种事，在代码
     * 里看不出来，只有屏幕上少了一条线。
     */
    public LinearLayout.LayoutParams fixedDivider(int topDp, int bottomDp) {
        LinearLayout.LayoutParams lp = mm(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1), 0f);
        lp.topMargin = dp(topDp);
        lp.bottomMargin = dp(bottomDp);
        return lp;
    }

    /** 卡片内的分隔线：左端与左侧图标左缘（ROW_PAD）对齐，右侧等距留白，左右中心对称。 */
    public LinearLayout.LayoutParams insetDivider() {
        LinearLayout.LayoutParams lp = mm(ViewGroup.LayoutParams.MATCH_PARENT, dp(1), 0f);
        lp.leftMargin = dp(ROW_PAD);
        lp.rightMargin = dp(ROW_PAD);
        return lp;
    }

    /**
     * 卡片内的分隔线，左端与**没有图标砖**的那一行的文字左缘对齐（18dp）。
     *
     * <p># 为什么需要第二条线
     *
     * <p>{@link #insetDivider} 的 74 是「18 行内边距 + 44 图标砖 + 12 间隙」——那是行里**有**
     * 砖时文字起笔的位置。可{@code IconView.NO_ICON} 的行没有砖，文字从 18 起笔。拿 74 那条线
     * 去配它们，线就从标题字中间穿过去，左边凭空多出一截 56dp 的空当，右边反而短了。
     *
     * <p>关于页「开源许可」那两行（GNU 通用公共许可 / 第三方组件许可）就是这种情况：两行都
     * 是 {@code NO_ICON}，它们对齐的参照是文字，不是图标。原先功能页「设备显示」也是这种行，
     * 后来那两行只剩一行、中间不需要线了，这条参数就只服务关于页。
     */
    public LinearLayout.LayoutParams textDivider() {
        LinearLayout.LayoutParams lp = mm(ViewGroup.LayoutParams.MATCH_PARENT, dp(1), 0f);
        lp.leftMargin = dp(ROW_PAD);
        return lp;
    }

    public View divider() {
        View line = new View(host);
        line.setBackgroundColor(scheme.divider);
        return line;
    }

    // -------------------------------------------------------------- 徽章

    /** 带底色的小徽章，例如服务状态。 */
    public TextView badge(String label, int color) {
        TextView view = text(label, 12.5f, true, color);
        paintBadge(view, color);
        view.setPadding(dp(10), dp(4), dp(10), dp(4));
        return view;
    }

    public void setBadge(TextView view, String label, int color) {
        view.setText(label);
        view.setTextColor(color);
        paintBadge(view, color);
    }

    private void paintBadge(TextView view, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((color & 0x00FFFFFF) | 0x2A000000);
        bg.setCornerRadius(dp(999));
        view.setBackground(bg);
    }

    /** 被动状态胶囊：健康是绿的，不健康是红的。整行才是按钮，它自己不可点。 */
    public TextView statusPill(String label, int color) {
        TextView view = text(label, 13, true, color);
        view.setGravity(Gravity.CENTER);
        paintPill(view, color);
        view.setPadding(dp(14), dp(7), dp(14), dp(7));
        return view;
    }

    public void setPill(TextView view, String label, int color) {
        view.setText(label);
        view.setTextColor(color);
        paintPill(view, color);
    }

    /** 无胶囊底色的状态文字：仅以语义色呈现状态，保持卡片右侧留白清爽。 */
    public TextView statusLabel(String label, int color) {
        TextView view = text(label, 13.5f, true, color);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        view.setPadding(dp(6), dp(4), dp(2), dp(4));
        return view;
    }

    public void setStatusLabel(TextView view, String label, int color) {
        view.setText(label);
        view.setTextColor(color);
    }

    private void paintPill(TextView view, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor((color & 0x00FFFFFF) | 0x2E000000);
        bg.setCornerRadius(dp(999));
        bg.setStroke(dp(1), (color & 0x00FFFFFF) | 0x66000000);
        view.setBackground(bg);
    }

    // -------------------------------------------------------------- 按钮

    public TextView mainButton(String label, View.OnClickListener listener) {
        TextView button = text(label, 15, true, scheme.onAccent);
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(scheme.isLiquid() ? 16 : 999));
        bg.setColor(scheme.accent);
        button.setBackground(bg);
        button.setPadding(dp(20), dp(13), dp(20), dp(13));
        button.setOnClickListener(listener);
        pressable(button);
        return button;
    }

    public TextView ghostButton(String label, View.OnClickListener listener) {
        TextView button = text(label, 14, scheme.isMaterial3(), scheme.text);
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(scheme.isLiquid() ? 16 : 999));
        bg.setColor(scheme.cardHi);
        button.setBackground(bg);
        button.setPadding(dp(16), dp(11), dp(16), dp(11));
        button.setOnClickListener(listener);
        pressable(button);
        return button;
    }

    /** 按下去缩一下。缩放是唯一一个不改变布局的按下反馈。 */
    public void pressable(View view) {
        view.setOnTouchListener((target, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    target.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    target.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    /**
     * 整行的按下高亮：涟漪从手指落点扩散，松手淡出。
     *
     * <p>{@code cornerDp} 按 {左上, 右上, 右下, 左下} 给：卡片第一行圆上两角、最后一行圆下两
     * 角，中间的行不圆——否则卡片中间会浮出四个圆角。
     *
     * <p>不可点的行必须吃掉事件（返回 true），可点的行必须放行（返回 false）：放行才能走到
     * {@code performClick}，吃掉才能保证 UP 一定回到这一行，而不是被外层的滚动容器抢走、把
     * 高亮永远留在按下状态。
     *
     * <p>可点的行松手（UP）时不能自己清 pressed：listener 先于 {@code View.onTouchEvent}
     * 执行，而按住超过 TAP_TIMEOUT（100ms）后，系统判定点击只看 PFLAG_PRESSED——这里先清掉，
     * 那一下就不算点击，表现为「快点才有反应、正常按一下没反应」（2026-12-20 实测：按住
     * ≥100ms 必失败）。UP 交给 View 自己在 performClick 之后撤销；CANCEL 照旧在这里清。
     */
    public void pressableRow(View row, float[] cornerDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.RECTANGLE);
        // 遮罩只用 alpha：不透明白色，否则涟漪会被整个裁掉
        mask.setColor(0xFFFFFFFF);
        if (cornerDp != null) {
            float r0 = cornerDp[0] > 0f ? scheme.cardRadiusDp : 0f;
            float r1 = cornerDp[1] > 0f ? scheme.cardRadiusDp : 0f;
            float r2 = cornerDp[2] > 0f ? scheme.cardRadiusDp : 0f;
            float r3 = cornerDp[3] > 0f ? scheme.cardRadiusDp : 0f;
            mask.setCornerRadii(new float[] {
                    dp(r0), dp(r0),
                    dp(r1), dp(r1),
                    dp(r2), dp(r2),
                    dp(r3), dp(r3)});
        }
        RippleDrawable ripple = new RippleDrawable(
                ColorStateList.valueOf(scheme.ripple), null, mask);
        row.setBackground(ripple);
        row.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    ripple.setHotspot(event.getX(), event.getY());
                    view.setPressed(true);
                    break;
                case MotionEvent.ACTION_UP:
                    if (!view.isClickable()) {
                        view.setPressed(false);
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    break;
                default:
                    break;
            }
            return !view.isClickable();
        });
    }

    /** 整行当按钮：可点时挂高亮与动作，不可点时把两样都摘掉（那一行只显示状态）。 */
    public void setRowAction(View row, boolean enabled, float[] cornerDp, Runnable action) {
        if (enabled) {
            row.setOnClickListener(view -> action.run());
            pressableRow(row, cornerDp);
            return;
        }
        row.setOnClickListener(null);
        row.setOnTouchListener(null);
        row.setClickable(false);
        row.setLongClickable(false);
        row.setBackground(null);
    }

    // -------------------------------------------------------------- 行

    /**
     * 各行左侧简约双色图标（无方形底块，直接左对齐 ROW_PAD）：
     * - 璃光模式：彩色图标（按功能语义与深浅色区分）；
     * - COUI 模式：与行标题颜色保持一致（{@link Scheme#text}）；
     * - Material 3 模式：统一中性灰白（浅色深灰 #4B5563、深色柔白 #D4D4D8）。
     */
    public View iconTile(int iconType) {
        FrameLayout tile = new FrameLayout(host);
        int resId = homeIconRes(iconType);
        int tint = rowIconTint(iconType);

        if (resId != 0) {
            ImageView image = new ImageView(host);
            image.setImageResource(resId);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
            tile.addView(image, new FrameLayout.LayoutParams(
                    dp(TILE), dp(TILE), Gravity.CENTER));
        } else {
            IconView icon = new IconView(host, iconType);
            icon.setColor(tint);
            tile.addView(icon, new FrameLayout.LayoutParams(
                    dp(TILE), dp(TILE), Gravity.CENTER));
        }
        return tile;
    }

    private int rowIconTint(int iconType) {
        if (scheme.isCoui()) {
            return scheme.text;
        }
        if (scheme.isMaterial3()) {
            return scheme.light ? 0xFF4B5563 : 0xFFD4D4D8;
        }
        return liquidIconColor(iconType, scheme.light);
    }

    private int liquidIconColor(int iconType, boolean light) {
        switch (iconType) {
            case IconView.SEND:
                return light ? 0xFF2563EB : 0xFF5CA4FF;
            case IconView.RECEIVE:
                return light ? 0xFF10B981 : 0xFF34D399;
            case IconView.BELL:
                return light ? 0xFFF59E0B : 0xFFFBBF24;
            case IconView.SHIELD:
                return light ? 0xFF7C3AED : 0xFFA78BFA;
            case IconView.TERMINAL:
                return light ? 0xFFE11D48 : 0xFFFB7185;
            case IconView.PHONE:
                return light ? 0xFF0284C7 : 0xFF38BDF8;
            case IconView.CARD:
                return light ? 0xFF0D9488 : 0xFF2DD4BF;
            case IconView.KERNEL:
                return light ? 0xFFEA580C : 0xFFFB923C;
            case IconView.CHIP:
                return light ? 0xFF4F46E5 : 0xFF818CF8;
            case IconView.COLOROS:
                return light ? 0xFFEC4899 : 0xFFF472B6;
            case IconView.ANDROID:
                return light ? 0xFF16A34A : 0xFF4ADE80;
            case IconView.PATCH:
                return light ? 0xFF0891B2 : 0xFF22D3EE;
            case IconView.UPDATE:
                return light ? 0xFFC026D3 : 0xFFE879F9;
            case IconView.PERSONALIZE:
                return light ? 0xFF7C3AED : 0xFFA78BFA;
            case IconView.LANGUAGE:
                return light ? 0xFF0284C7 : 0xFF38BDF8;
            case IconView.COLOR_MODE:
                return light ? 0xFFF59E0B : 0xFFFBBF24;
            case IconView.UI_STYLE:
                return light ? 0xFF4F46E5 : 0xFF818CF8;
            case IconView.NAV_BAR:
                return light ? 0xFF0D9488 : 0xFF2DD4BF;
            case IconView.BLUR:
                return light ? 0xFF0891B2 : 0xFF22D3EE;
            case IconView.COLOR_STYLE:
                return light ? 0xFFEC4899 : 0xFFF472B6;
            case IconView.COLOR_SPEC:
                return light ? 0xFFEA580C : 0xFFFB923C;
            case IconView.LOG_LEVEL:
                return light ? 0xFFEA580C : 0xFFFB923C;
            case IconView.VIEW_LOG:
                return light ? 0xFF2563EB : 0xFF5CA4FF;
            case IconView.EXPORT_LOG:
                return light ? 0xFF10B981 : 0xFF34D399;
            case IconView.GROUP_CHAT:
                return light ? 0xFF0EA5E9 : 0xFF38BDF8;
            case IconView.ABOUT:
                return light ? 0xFF6366F1 : 0xFF818CF8;
            case IconView.REPO:
                return light ? 0xFF2563EB : 0xFF60A5FA;
            case IconView.LICENSE:
                return light ? 0xFF10B981 : 0xFF34D399;
            default:
                return scheme.accent;
        }
    }

    private static int homeIconRes(int iconType) {
        switch (iconType) {
            case IconView.SEND:
                return R.drawable.ic_home_send;
            case IconView.RECEIVE:
                return R.drawable.ic_home_receive;
            case IconView.BELL:
                return R.drawable.ic_home_bell;
            case IconView.SHIELD:
                return R.drawable.ic_home_lsp;
            case IconView.TERMINAL:
                return R.drawable.ic_home_root;
            case IconView.PHONE:
                return R.drawable.ic_home_phone;
            case IconView.CARD:
                return R.drawable.ic_home_build;
            case IconView.KERNEL:
                return R.drawable.ic_home_kernel;
            case IconView.CHIP:
                return R.drawable.ic_home_chip;
            case IconView.COLOROS:
                return R.drawable.ic_home_coloros;
            case IconView.ANDROID:
                return R.drawable.ic_home_android;
            case IconView.PATCH:
                return R.drawable.ic_home_patch;
            case IconView.UPDATE:
                return R.drawable.ic_home_update;
            default:
                return 0;
        }
    }

    private static int homeIconColorRes(int iconType) {
        switch (iconType) {
            case IconView.SEND:
                return R.color.home_icon_send;
            case IconView.RECEIVE:
                return R.color.home_icon_receive;
            case IconView.BELL:
                return R.color.home_icon_bell;
            case IconView.SHIELD:
                return R.color.home_icon_lsp;
            case IconView.TERMINAL:
                return R.color.home_icon_root;
            case IconView.PHONE:
                return R.color.home_icon_phone;
            case IconView.CARD:
                return R.color.home_icon_build;
            case IconView.KERNEL:
                return R.color.home_icon_kernel;
            case IconView.CHIP:
                return R.color.home_icon_chip;
            case IconView.COLOROS:
                return R.color.home_icon_coloros;
            case IconView.ANDROID:
                return R.color.home_icon_android;
            case IconView.PATCH:
                return R.color.home_icon_patch;
            case IconView.UPDATE:
                return R.color.home_icon_update;
            default:
                return 0;
        }
    }

    public LinearLayout featureRow(int iconType, String title, String subtitle, View right) {
        return featureRow(iconType, title, subtitle, right, null);
    }

    /**
     * 一行：图标砖 + 标题/副标题，右侧挂一个控件。
     *
     * <p>{@code subOut} 把副标题那块文字交回给调用方，好在状态变化时只改那一行——比如「检
     * 测中」变成「已连接」，不必重画整页。
     */
    public LinearLayout featureRow(int iconType, String title, String subtitle, View right,
                            TextView[] subOut) {
        LinearLayout line = row();
        if (iconType != IconView.NO_ICON) {
            View tile = iconTile(iconType);
            tile.setLayoutParams(new LinearLayout.LayoutParams(dp(TILE), dp(TILE)));
            line.addView(tile);
        }

        LinearLayout mid = column();
        // 有图标砖时文字从图标右边 12dp 起笔。没有图标时不能再额外加缩进：调用方把这一行放进
        // rowCard + addRow，行本身已经左右各缩进 18dp，mid 再加一次就会比卡片标题（card 的 18dp
        // padding）右移一截——功能页那两行和内核驱动标题对不齐就是这么来的。
        mid.setPadding(dp(iconType == IconView.NO_ICON ? 0 : GAP), 0, dp(8), 0);
        mid.addView(text(title, 15, true, scheme.text));
        TextView sub = caption(subtitle);
        sub.setPadding(0, dp(2), 0, 0);
        mid.addView(sub);
        if (subOut != null) {
            subOut[0] = sub;
        }
        line.addView(mid, mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (right != null) {
            LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rightLp.gravity = Gravity.CENTER_VERTICAL;
            line.addView(right, rightLp);
        }
        return line;
    }

    /** 一行满幅的行：左右内边距下放到行上，高度固定，按下高亮才能铺满。 */
    public void addRow(LinearLayout card, View row, int heightDp) {
        row.setPadding(dp(ROW_PAD), 0, dp(ROW_PAD), 0);
        card.addView(row, mm(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp), 0f));
    }

    /**
     * 一行满幅的行，高度按内容长：{@link #ROW_HEIGHT} 是下限，不是上限。
     *
     * <p>设备信息卡里有一行的值不是短句——内核 release 串后面挂着厂商的构建标记，五十来个字
     * 符在屏幕宽度里必然折成两行。钉死 66dp 会把第二行裁掉半截，而且裁得很不显眼：行还在、
     * 图标还在、字只是缺了下半，看起来像字体坏了。这种行给最小高度，短的行仍然是 66，长的
     * 自己长高。
     */
    public void addWrappingRow(LinearLayout card, View row) {
        row.setPadding(dp(ROW_PAD), dp(8), dp(ROW_PAD), dp(8));
        row.setMinimumHeight(dp(ROW_HEIGHT));
        card.addView(row, mm(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
    }

    public int rowHeight() {
        return ROW_HEIGHT;
    }

    /** 设备信息行：图标砖 + 标题，值叠在标题下面。 */
    public LinearLayout deviceRow(int iconType, String title, TextView valueView) {
        LinearLayout line = row();
        View tile = iconTile(iconType);
        tile.setLayoutParams(new LinearLayout.LayoutParams(dp(TILE), dp(TILE)));
        line.addView(tile);

        LinearLayout mid = column();
        mid.setPadding(dp(GAP), 0, dp(8), 0);
        mid.addView(text(title, 15, true, scheme.text));
        valueView.setTextSize(13.5f);
        valueView.setTextColor(scheme.textDim);
        valueView.setPadding(0, dp(3), 0, 0);
        mid.addView(valueView);
        line.addView(mid, mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return line;
    }

    public EditText darkInput(String hint) {
        EditText field = new EditText(host);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setTextSize(15);
        field.setTextColor(scheme.text);
        field.setHintTextColor(scheme.light ? 0xFF5A6376 : 0xFF8A8A8A);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(scheme.cardHi);
        bg.setCornerRadius(dp(14));
        field.setBackground(bg);
        field.setPadding(dp(14), dp(12), dp(14), dp(12));
        return field;
    }

    /** 统一带圆角顶点的右向指示箭头（主页与子页行尾共用，行内上下居中）。 */
    public View rightChevron() {
        return new ChevronView(host, scheme.textDim, false);
    }

    /** 统一带圆角顶点的上下双箭头（下拉选择项共用，角度与顶点间距协调，行内上下居中）。 */
    public View doubleChevron() {
        return new ChevronView(host, scheme.textDim, true);
    }

    /**
     * 统一样式的行尾矢量箭头：
     * <ul>
     *   <li>单向右箭头（{@code doubleArrow == false}）：圆角顶点 + 圆形端帽，几何垂直居中；</li>
     *   <li>上下双箭头（{@code doubleArrow == true}）：约 96° 张角、适中顶点间距、圆角顶点。</li>
     * </ul>
     */
    private static final class ChevronView extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();
        private final boolean doubleArrow;
        private final float density;

        ChevronView(android.content.Context context, int color, boolean doubleArrow) {
            super(context);
            this.doubleArrow = doubleArrow;
            this.density = context.getResources().getDisplayMetrics().density;
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            paint.setColor(color);
        }

        private float dpF(float v) {
            return v * density;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = Math.round(dpF(doubleArrow ? 16f : 14f));
            int h = Math.round(dpF(18f));
            setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec));
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            paint.setStrokeWidth(dpF(1.65f));
            path.reset();

            if (doubleArrow) {
                // 张角约 96°，上下两顶点相距 11dp，中间留白约 4.7dp，圆角顶点顺滑过渡
                float halfW = dpF(3.5f);
                float legH = dpF(3.15f);
                float tipOff = dpF(5.5f);
                float r = dpF(0.95f);
                float len = (float) Math.hypot(halfW, legH);
                float rx = halfW * (r / len);
                float ry = legH * (r / len);

                // 上箭头 ∧
                float topTipY = cy - tipOff;
                path.moveTo(cx - halfW, topTipY + legH);
                path.lineTo(cx - rx, topTipY + ry);
                path.quadTo(cx, topTipY, cx + rx, topTipY + ry);
                path.lineTo(cx + halfW, topTipY + legH);

                // 下箭头 ∨
                float botTipY = cy + tipOff;
                path.moveTo(cx - halfW, botTipY - legH);
                path.lineTo(cx - rx, botTipY - ry);
                path.quadTo(cx, botTipY, cx + rx, botTipY - ry);
                path.lineTo(cx + halfW, botTipY - legH);
            } else {
                // 单向右箭头 ›：与双箭头同族圆角顶点与笔触，严格以 cy 为对称中心
                float halfH = dpF(4.4f);
                float depth = dpF(4.0f);
                float leftX = cx - depth * 0.45f;
                float tipX = cx + depth * 0.55f;
                float r = dpF(1.1f);
                float len = (float) Math.hypot(depth, halfH);
                float rx = depth * (r / len);
                float ry = halfH * (r / len);

                path.moveTo(leftX, cy - halfH);
                path.lineTo(tipX - rx, cy - ry);
                path.quadTo(tipX, cy, tipX - rx, cy + ry);
                path.lineTo(leftX, cy + halfH);
            }
            canvas.drawPath(path, paint);
        }
    }
}
