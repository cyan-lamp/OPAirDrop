package com.oshare.airdrop.ui;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.TimeInterpolator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.OverScroller;
import android.widget.ScrollView;

/**
 * 纵向滚动，越过边缘时带一点刚性橡皮筋。
 *
 * <p># 为什么不用系统的 edge effect
 *
 * <p>系统在边缘画一道光或者一层拉伸，而它的位移预算是 48dp 左右——手甩得快时，那一小段在两
 * 三帧里就走完了，读起来是「页面被砸停」。这里把越界量自己攒起来：位移按被拽住的那条边做轴
 * 心拉伸，松手 180ms 直线回位，不回摆。
 *
 * <p># 为什么要自己管 fling
 *
 * <p>{@link ScrollView} 的 scroller 是私有的，而「甩到底之后橡皮筋要弹回来」需要一个可靠的
 * 结束信号。自己持有一个 {@link OverScroller}，在 {@link #computeScroll} 里就能同时拿到位置
 * 与速度，也就能按速度决定弹回来要多深。
 *
 * <p># 浮窗里换成平移
 *
 * <p>拉伸是给页面的。浮窗里的长列表（目前是「语言」选项）用 {@link #setSlideRubber}：越界时
 * 整块平移、不缩放，选项文字不会被拉高变形；阻尼放到中等，松手按临界阻尼弹簧回位。记账（越界
 * 量怎么攒、甩到边怎么下潜）两种模式共用，只有「越界量画成什么样」和回位曲线不同。
 */
public final class BounceScrollView extends ScrollView {
    private ValueAnimator bounce;
    private boolean dragging;
    /** 自己的 fling 滚动器：需要「甩完了」这个信号，而 ScrollView 不提供。 */
    private final OverScroller flingScroller;
    /**
     * 累积的越界量，单位是滚动像素（顶部为负，底部为正）。
     *
     * <p>{@link ScrollView} 会把自己的 scrollY 夹在边缘，{@code overScrollBy} 每次只带一帧
     * 的增量，所以越界总量必须在这里自己攒。
     */
    private float overscrollAccum;
    /** 接近刚性的橡皮：越过边缘只有一点点让步。 */
    private static final float RUBBER = 0.06f;
    /** 甩出去的冲击深度 = 速度 × 这个秒数。快甩明显扎进去，轻推几乎不动。 */
    private static final float FLING_GAIN = 0.06f;
    /** 甩出冲击的下潜动画。 */
    private ValueAnimator rubberOut;

    /** 越界画成整块平移而不是拉伸，见 {@link #setSlideRubber}。 */
    private boolean slideRubber;
    /** 平移式起步时内容跟手的比例：中等阻尼（拉伸式只让 {@link #RUBBER}）。 */
    private static final float SLIDE_FOLLOW = 0.35f;
    /** 平移式的渐近上限，占视口高度的比例：越拉越紧，最远只到这里。 */
    private static final float SLIDE_LIMIT = 0.5f;
    /** 平移式松手回位的时长。 */
    private static final long SLIDE_SETTLE_MS = 380L;
    /**
     * 临界阻尼弹簧从静止松开的位移曲线 1 - (1 + kt)·e^(-kt)：起步柔、不回摆。k = 7 时到 t = 1
     * 只剩 0.7%，再除以终值归一化，让最后一帧正好落在 0。
     */
    private static final TimeInterpolator SLIDE_SETTLE = t -> {
        float k = 7f;
        float end = 1f - (1f + k) * (float) Math.exp(-k);
        return (1f - (1f + k * t) * (float) Math.exp(-k * t)) / end;
    };
    /** 程序恢复滚动位置期间置 true，避免被外层滚动方向钩子误判为用户手动上滑。 */
    private boolean restoring;

    /** 子页启用：与主页 SnapPager 完全一致的左右边缘橡皮筋回弹畸变。 */
    private boolean horizontalBounceEnabled;
    private final int touchSlop;
    private float hDownX;
    private float hDownY;
    private int hAxis;
    private static final int H_AXIS_NONE = 0;
    private static final int H_AXIS_HORIZONTAL = 1;
    private static final int H_AXIS_VERTICAL = 2;
    private ValueAnimator hBounce;
    /** 内容不足一屏（scrollRange == 0）时，从可点击行发起的纵向橡皮筋拖动状态。 */
    private float vDownX;
    private float vDownY;
    private boolean vRubberDragging;

    public BounceScrollView(Context context) {
        super(context);
        flingScroller = new OverScroller(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOverScrollMode(OVER_SCROLL_NEVER);
    }

    public void setHorizontalBounceEnabled(boolean enabled) {
        this.horizontalBounceEnabled = enabled;
    }

    /**
     * 纵向越界改成中等阻尼、无畸变的平移橡皮筋（默认是贴边拉伸）。挂上窗口之前设好。
     */
    public void setSlideRubber(boolean slide) {
        this.slideRubber = slide;
    }

    public boolean isRestoring() {
        return restoring;
    }

    public void restoreScrollY(int y) {
        restoring = true;
        try {
            scrollTo(0, y);
        } finally {
            restoring = false;
        }
    }

    private void stopRubberAnims() {
        if (bounce != null) {
            bounce.cancel();
        }
        if (rubberOut != null) {
            rubberOut.cancel();
        }
        if (hBounce != null) {
            hBounce.cancel();
        }
    }

    /** 与主页 SnapPager 完全一致的横向越界畸变：沿拖动方向平移并绕对应边拉伸。 */
    private void setRubberX(float shift) {
        View content = getChildAt(0);
        if (content == null) {
            return;
        }
        content.setTranslationX(shift);
        float visible = getWidth();
        float over = Math.abs(shift);
        if (over > 0.5f && visible > 0) {
            content.setPivotX(shift > 0 ? 0f : visible);
            content.setScaleX((visible + over) / visible);
        } else {
            content.setScaleX(1f);
            content.setPivotX(visible / 2f);
        }
    }

    private void bounceBackX() {
        View content = getChildAt(0);
        if (content == null) {
            return;
        }
        float shift = content.getTranslationX();
        if (shift == 0f) {
            return;
        }
        if (hBounce != null) {
            hBounce.cancel();
        }
        hBounce = ValueAnimator.ofFloat(shift, 0f);
        hBounce.setInterpolator(new LinearInterpolator());
        hBounce.setDuration(180);
        hBounce.addUpdateListener(a -> setRubberX((Float) a.getAnimatedValue()));
        hBounce.start();
    }

    private boolean canChildScrollHorizontally(View v, int direction, float x, float y) {
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            int sx = v.getScrollX();
            int sy = v.getScrollY();
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View child = group.getChildAt(i);
                if (child.getVisibility() != VISIBLE) {
                    continue;
                }
                float cx = x + sx - child.getLeft();
                float cy = y + sy - child.getTop();
                if (cx >= 0 && cx < child.getWidth() && cy >= 0 && cy < child.getHeight()) {
                    if (canChildScrollHorizontally(child, direction, cx, cy)) {
                        return true;
                    }
                }
            }
        }
        return v != this && v.canScrollHorizontally(direction);
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            vRubberDragging = false;
            vDownX = event.getX();
            vDownY = event.getY();
        }
        if (horizontalBounceEnabled) {
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    hAxis = H_AXIS_NONE;
                    hDownX = event.getX();
                    hDownY = event.getY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (hAxis == H_AXIS_HORIZONTAL) {
                        return true;
                    }
                    if (hAxis == H_AXIS_NONE) {
                        float dx = event.getX() - hDownX;
                        float dy = event.getY() - hDownY;
                        if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                            int dir = dx > 0 ? -1 : 1;
                            if (!canChildScrollHorizontally(this, dir, event.getX(), event.getY())) {
                                hAxis = H_AXIS_HORIZONTAL;
                                hDownX = event.getX();
                                if (hBounce != null) {
                                    hBounce.cancel();
                                }
                                return true;
                            }
                            hAxis = H_AXIS_VERTICAL;
                        } else if (Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                            hAxis = H_AXIS_VERTICAL;
                        }
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    hAxis = H_AXIS_NONE;
                    break;
                default:
                    break;
            }
        }
        // 内容不足一屏（scrollRange == 0）时，AOSP ScrollView.onInterceptTouchEvent() 会在入口
        // 直接因 !canScrollVertically(1) 返回 false，导致从可点击行（如关于页各行）发起的
        // 上下拖动无法触发橡皮筋回弹。这里在确认纵向拖动超过 touchSlop 后主动接管。
        if (scrollRange() == 0) {
            switch (action) {
                case MotionEvent.ACTION_MOVE:
                    if (vRubberDragging) {
                        return true;
                    }
                    float vdx = event.getX() - vDownX;
                    float vdy = event.getY() - vDownY;
                    if (Math.abs(vdy) > touchSlop && Math.abs(vdy) >= Math.abs(vdx)) {
                        vRubberDragging = true;
                        vDownY = event.getY();
                        dragging = true;
                        stopRubberAnims();
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(true);
                        }
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    vRubberDragging = false;
                    break;
                default:
                    break;
            }
        }
        return super.onInterceptTouchEvent(event);
    }

    /**
     * 甩出冲击：从当前橡皮位置下潜到冲击峰值，结束后接上回弹。
     *
     * <p>这一段替换掉 {@link OverScroller} 自带的边缘弹簧：它只有 48dp 的行程，在甩的速度下
     * 一两帧就到底，视觉上就是「砸停一下」。
     */
    private void startRubberOut(float from, float to) {
        stopRubberAnims();
        rubberOut = ValueAnimator.ofFloat(from, to);
        rubberOut.setInterpolator(new DecelerateInterpolator(2f));
        rubberOut.setDuration(260);
        rubberOut.addUpdateListener(a -> setRubberY((Float) a.getAnimatedValue()));
        rubberOut.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator a) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator a) {
                if (a == rubberOut) {
                    rubberOut = null;
                    if (!cancelled && !dragging) {
                        bounceBack();
                    }
                }
            }
        });
        rubberOut.start();
    }

    private int scrollRange() {
        View content = getChildAt(0);
        if (content == null) {
            return 0;
        }
        return Math.max(0, content.getHeight() - getHeight()
                + getPaddingTop() + getPaddingBottom());
    }

    /**
     * 视口实际可滚动高度（扣除上下内边距）。
     *
     * <p>本容器使用 {@code clipToPadding=false} 配合较大的顶部/底部内边距承托悬浮顶栏与底栏。
     * AOSP {@link ScrollView#computeVerticalScrollRange()} 返回 {@code child.getBottom()} 而忽略
     * {@code paddingBottom}，{@link View#computeVerticalScrollExtent()} 返回整视图高度而忽略上下
     * 内边距；当内容超出可视区但 {@code scrollRange <= paddingBottom} 时，默认
     * {@link #canScrollVertically(int)} 会误判为 {@code false}，导致 {@code ScrollView} 在可点击
     * 卡片行上拒绝拦截纵向拖动手势。按 {@link #scrollRange()} 统一三者口径即可彻底修复。
     */
    @Override
    protected int computeVerticalScrollExtent() {
        return Math.max(0, getHeight() - getPaddingTop() - getPaddingBottom());
    }

    @Override
    protected int computeVerticalScrollRange() {
        int extent = computeVerticalScrollExtent();
        View content = getChildAt(0);
        if (content == null) {
            return extent;
        }
        return Math.max(extent, content.getHeight());
    }

    @Override
    public boolean canScrollVertically(int direction) {
        int range = scrollRange();
        if (range <= 0) {
            return false;
        }
        return direction < 0 ? getScrollY() > 0 : getScrollY() < range;
    }

    @Override
    public void fling(int velocityY) {
        View content = getChildAt(0);
        if (content == null) {
            super.fling(velocityY);
            return;
        }
        // 越界只给固定的一小段：给半个视口时，scroller 自己的弹簧会把整段越界吃掉，硬甩之后
        // 橡皮筋要很久才回来
        flingScroller.fling(getScrollX(), getScrollY(), 0, velocityY,
                0, 0, 0, scrollRange(), 0,
                (int) (48 * getResources().getDisplayMetrics().density + 0.5f));
        postInvalidateOnAnimation();
    }

    /**
     * 橡皮筋位置：以被拽住的那条边为轴，把内容朝拖动方向拉长。
     *
     * <p># 轴心必须落在内容自己的坐标里
     *
     * <p>底部回弹时，屏幕上那条静止的底边在内容坐标里是 {@code content.getHeight()}，不是视口
     * 高度 {@code getHeight()}。设置页比一屏长得多：拿视口高度当轴心，那个点落在屏幕中段，于是
     * 同一次缩放里轴心上方的字往上走、下方的字往下走——屏幕中间凭空出现一条谁也没动的折痕，
     * 读起来就是「轴不在被拉的那条边上」。
     *
     * <p># 为什么不额外平移
     *
     * <p>平移和「以这条边为轴」的缩放叠在一起时，真正不动的那个点被推到屏幕外大约一页高的地方：
     * 被拽的边跟着手指走，对面那条边走两倍，视觉上更像整页被拖走而不是被拽住。只留缩放，被拽
     * 的那条边就真的钉在原处，内容从它开始变长，远端恰好走「越界量 × RUBBER」那么远。
     */
    private void setRubberY(float accum) {
        View content = getChildAt(0);
        if (content == null) {
            return;
        }
        // 硬上限：一直拖、或者甩得很猛，都不能把橡皮拉过一屏
        float height = getHeight();
        float cap = height > 0 ? height : 2400f;
        accum = Math.max(-cap, Math.min(cap, accum));
        overscrollAccum = accum;
        if (slideRubber) {
            content.setTranslationY(slideShift(accum, height));
            return;
        }
        float over = Math.abs(accum) * RUBBER;
        if (over > 0.5f && height > 0) {
            content.setPivotY(accum < 0 ? 0f : content.getHeight());
            content.setScaleY((height + over) / height);
        } else {
            content.setScaleY(1f);
            content.setPivotY(height / 2f);
        }
    }

    /**
     * 平移式：越界 {@code accum} 个滚动像素时内容挪多远。
     *
     * <p>曲线和 iOS 的橡皮筋同形 (1 - 1 / (c·x / d + 1))·d：起步跟手 c = {@link #SLIDE_FOLLOW}，
     * 越拉越紧，渐近 d = 视口高 × {@link #SLIDE_LIMIT}。顶部越界 accum 为负，内容往下挪；底部
     * 相反。
     */
    private static float slideShift(float accum, float height) {
        if (accum == 0f || height <= 0f) {
            return 0f;
        }
        float limit = height * SLIDE_LIMIT;
        float shift = (1f - 1f / (SLIDE_FOLLOW * Math.abs(accum) / limit + 1f)) * limit;
        return accum < 0f ? shift : -shift;
    }

    /** {@link #slideShift} 的反函数：内容挪了 |shift| 时对应的越界量（正数）。 */
    private static float slideAccum(float shift, float height) {
        float limit = height * SLIDE_LIMIT;
        if (limit <= 0f) {
            return 0f;
        }
        float s = Math.min(Math.abs(shift), limit * 0.999f);
        return s / (SLIDE_FOLLOW * (1f - s / limit));
    }

    @Override
    protected boolean overScrollBy(int deltaX, int deltaY, int oldScrollX, int oldScrollY,
            int scrollRangeX, int scrollRangeY, int maxOverScrollX, int maxOverScrollY,
            boolean isTouchEvent) {
        View content = getChildAt(0);
        int effective = deltaY;
        if (content != null && deltaY != 0) {
            if (overscrollAccum != 0f) {
                // 橡皮状态只在「滚动确实被钉在对应边缘」时才可信：其他情况（手势打断回弹、
                // 甩动残留）必须重新对齐，否则吸收掉的量会和真实位置越差越远，页面会滚进一片
                // 永久的空白
                boolean pinned = (overscrollAccum < 0f && oldScrollY <= 0)
                        || (overscrollAccum > 0f && oldScrollY >= scrollRangeY);
                if (pinned) {
                    float accum = overscrollAccum + deltaY;
                    if ((overscrollAccum < 0f && accum >= 0f)
                            || (overscrollAccum > 0f && accum <= 0f)) {
                        // 又拖回边缘内侧了：剩下的交给正常滚动，橡皮归零
                        effective = Math.round(accum);
                        setRubberY(0f);
                    } else {
                        effective = 0;
                        float cap = getHeight() > 0 ? getHeight() : 2400f;
                        setRubberY(Math.max(-cap, Math.min(cap, accum)));
                    }
                    stopRubberAnims();
                    return super.overScrollBy(deltaX, effective, oldScrollX, oldScrollY,
                            scrollRangeX, scrollRangeY, 0, 0, isTouchEvent);
                }
                // 状态过期：按真实位置重新对齐，然后走正常的范围内处理
                setRubberY(0f);
            }
            int desired = oldScrollY + deltaY;
            int clamped = Math.max(0, Math.min(scrollRangeY, desired));
            float over = desired - clamped;
            if (over != 0f) {
                // 越过边缘：吸收进橡皮筋
                effective = 0;
                setRubberY(over);
            } else {
                effective = deltaY;
                setRubberY(0f);
            }
            stopRubberAnims();
        }
        return super.overScrollBy(deltaX, effective, oldScrollX, oldScrollY,
                scrollRangeX, scrollRangeY, 0, 0, isTouchEvent);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (horizontalBounceEnabled) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    hAxis = H_AXIS_NONE;
                    hDownX = event.getX();
                    hDownY = event.getY();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (hAxis == H_AXIS_NONE) {
                        float dx = event.getX() - hDownX;
                        float dy = event.getY() - hDownY;
                        if (Math.abs(dx) > touchSlop && Math.abs(dx) > Math.abs(dy)) {
                            hAxis = H_AXIS_HORIZONTAL;
                            hDownX = event.getX();
                            if (hBounce != null) {
                                hBounce.cancel();
                            }
                        } else if (Math.abs(dy) > touchSlop && Math.abs(dy) >= Math.abs(dx)) {
                            hAxis = H_AXIS_VERTICAL;
                        }
                    }
                    if (hAxis == H_AXIS_HORIZONTAL) {
                        float shift = (event.getX() - hDownX) * RUBBER;
                        setRubberX(shift);
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (hAxis == H_AXIS_HORIZONTAL) {
                        hAxis = H_AXIS_NONE;
                        bounceBackX();
                        return true;
                    }
                    hAxis = H_AXIS_NONE;
                    break;
                default:
                    break;
            }
        }
        if (vRubberDragging) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    setRubberY(vDownY - event.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    vRubberDragging = false;
                    dragging = false;
                    bounceBack();
                    return true;
                default:
                    break;
            }
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                stopRubberAnims();
                dragging = true;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                bounceBack();
                bounceBackX();
                break;
            default:
                break;
        }
        return super.onTouchEvent(event);
    }

    @Override
    public void computeScroll() {
        super.computeScroll();
        if (flingScroller.computeScrollOffset()) {
            int y = flingScroller.getCurrY();
            int range = scrollRange();
            int clamped = Math.max(0, Math.min(range, y));
            if (clamped != y) {
                // 滚动器跑到了边缘外：y - clamped 是「绝对越界量」，不是一个增量。把它喂进
                // overScrollBy 的增量记账里，每帧都会 accum += 整个偏移，几帧之内就会指数级
                // 放大——这就是硬甩时那一下闪光和错位。
                if (getScrollY() != clamped) {
                    scrollTo(getScrollX(), clamped);
                }
                if (rubberOut != null && rubberOut.isRunning()) {
                    // 下潜动画正在跑，别插手
                } else {
                    float density = getResources().getDisplayMetrics().density;
                    float peak = Math.abs(flingScroller.getCurrVelocity()) * FLING_GAIN;
                    if (peak < 48 * density) {
                        // 轻推：滚动器自己那点弹簧够用了
                        if (bounce != null && bounce.isRunning()) {
                            bounce.cancel();
                        }
                        setRubberY(y - clamped);
                    } else {
                        float cap = getHeight() * 0.35f;
                        float from = overscrollAccum;
                        float target = Math.signum(y - clamped)
                                * Math.min(cap, Math.max(Math.abs(from), peak));
                        flingScroller.forceFinished(true);
                        startRubberOut(from, target);
                    }
                }
            } else if (y != getScrollY()) {
                overScrollBy(0, y - getScrollY(), 0, getScrollY(), 0, range, 0, 0, true);
            } else if (overscrollAccum != 0f) {
                // 滚动器回到了被钉住的边缘，橡皮还有剩余：弹回去
                boolean atEdge = (overscrollAccum < 0f && getScrollY() <= 0)
                        || (overscrollAccum > 0f && getScrollY() >= range);
                if (atEdge) {
                    if (!dragging) {
                        bounceBack();
                    }
                } else {
                    setRubberY(0f);
                }
            }
            postInvalidateOnAnimation();
        } else if (!dragging && overscrollAccum != 0f) {
            // 甩动结束时橡皮还有剩余，说明是卡在边缘了：弹回去
            bounceBack();
        }
    }

    private void bounceBack() {
        View content = getChildAt(0);
        if (content == null) {
            return;
        }
        float accum = overscrollAccum;
        if (accum == 0f) {
            return;
        }
        if (bounce != null && bounce.isRunning()) {
            return;
        }
        // 下潜动画结束时会接上这里；它跑着的时候 computeScroll 每帧都在调，会重复进来
        if (rubberOut != null && rubberOut.isRunning()) {
            return;
        }
        if (slideRubber) {
            // 弹簧曲线插在「看得见的位移」上：越界量经过曲线压缩，直接插它会起步更慢、
            // 收尾更急，回位就不是弹簧的形状了
            float height = getHeight();
            float sign = Math.signum(accum);
            float from = Math.abs(slideShift(accum, height));
            bounce = ValueAnimator.ofFloat(from, 0f);
            bounce.setInterpolator(SLIDE_SETTLE);
            bounce.setDuration(SLIDE_SETTLE_MS);
            bounce.addUpdateListener(a -> {
                float shift = (Float) a.getAnimatedValue();
                setRubberY(shift <= 0f ? 0f : sign * slideAccum(shift, height));
            });
            bounce.start();
            return;
        }
        bounce = ValueAnimator.ofFloat(accum, 0f);
        bounce.setInterpolator(new LinearInterpolator());
        bounce.setDuration(180);
        bounce.addUpdateListener(a -> setRubberY((Float) a.getAnimatedValue()));
        bounce.start();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRubberAnims();
        bounce = null;
        rubberOut = null;
        hBounce = null;
        flingScroller.abortAnimation();
        super.onDetachedFromWindow();
    }
}
