package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 统一的毛玻璃浮窗容器与配色工具。
 *
 * <p>通知与流体云引导、功能页输入浮窗（保存位置 / 对端看到的名字）、设置页下拉与日志查看、
 * 以及更新弹窗共用同一套 ColorOS 原生 {@link PanelGlass} 材质配方与浅/深色高对比度字色：
 * <ul>
 *   <li>显式绑定 {@link ViewOutlineProvider#getOutline} 裁剪标准圆角，并配合
 *       {@code PanelGlass.applyMaterial(light, false)}（标准圆角模式）使卡片轮廓与模糊区域圆角逐像素一致；</li>
 *   <li>不加刺眼亮白描边，依靠通透磨砂与自然投影区分边界；</li>
 *   <li>卡片高度严格 {@code WRAP_CONTENT}，不插入 {@code MATCH_PARENT} 染色子 View。</li>
 * </ul>
 */
public final class GlassDialog {
    private static final String TAG = "OPAirDrop";
    public static final float RADIUS_DP = 28f;
    /** 与主界面标题胶囊一致的高斯模糊半径（标题胶囊 GPU 高斯 sigma=36px，跨窗 PanelGlass 对应 36dp）。 */
    public static final float POPUP_BLUR_DP = 36f;

    private GlassDialog() {}

    public static int titleColor(Scheme S) {
        return S.light ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int subColor(Scheme S) {
        return S.light ? 0xFF475569 : 0xFFCBD5E1;
    }

    /** 浮窗内正文内容区底色：无描边与高光，浅色 15% 透明 #EEEEEE（85% 不透明），深色 15% 透明 #5A5A5A（85% 不透明）。 */
    public static GradientDrawable innerBoxBg(Chrome chrome, Scheme S, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0xD9EEEEEE : 0xD95A5A5A);
        return bg;
    }

    /** 悬浮窗边界不再做描边、流光与高光。 */
    public static Drawable borderForeground(Chrome chrome, Scheme S, int radiusPx) {
        return null;
    }

    /** 发送面板同款光感边界（上两角圆、下两角贴底不圆）。 */
    public static Drawable sheetBorderForeground(float density, boolean light, float topRadiusPx) {
        return new GlassEdgeDrawable(topRadiusPx, 0f, density, light);
    }

    /** 浮窗左侧/次级按钮（取消 / 关闭 / 稍后再说 / 后台下载）与内核驱动/日志文件左键：全圆角，浅色 #EEEEEE、深色 #5A5A5A，文字加粗。 */
    public static void styleGhost(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor(S.light ? 0xFFEEEEEE : 0xFF5A5A5A);
        button.setBackground(bg);
        button.setTextColor(titleColor(S));
        button.setTypeface(Typeface.DEFAULT_BOLD);
    }

    /** 浮窗内主操作按钮（保存 / 前往开启 / 立即更新 / 前往授权）与内核驱动/日志文件右键：全圆角，文字加粗。 */
    public static void stylePrimary(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor((S.accent & 0x00FFFFFF) | 0xEB << 24);
        button.setBackground(bg);
        button.setTextColor(Color.WHITE);
        button.setTypeface(Typeface.DEFAULT_BOLD);
    }

    /** 绑定标准圆角裁剪轮廓，确保模糊层与内容圆角永不丢失或错位。 */
    public static void pinRoundOutline(View view, int radiusPx) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    /** 自适应高度的毛玻璃卡片容器：测量高度只统计内容子视图，再将底层模糊视图同步到最终宽高。 */
    public static FrameLayout newBlurCard(Activity host) {
        return new FrameLayout(host) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int maxW = 0;
                int maxH = 0;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child instanceof DynamicBlurBackdrop || child instanceof RealtimeBlurView
                            || child.getVisibility() == GONE) {
                        continue;
                    }
                    measureChildWithMargins(child, widthSpec, 0, heightSpec, 0);
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) child.getLayoutParams();
                    maxW = Math.max(maxW, child.getMeasuredWidth() + lp.leftMargin + lp.rightMargin);
                    maxH = Math.max(maxH, child.getMeasuredHeight() + lp.topMargin + lp.bottomMargin);
                }
                int w = resolveSize(maxW + getPaddingLeft() + getPaddingRight(), widthSpec);
                int h = resolveSize(maxH + getPaddingTop() + getPaddingBottom(), heightSpec);
                setMeasuredDimension(w, h);
                int exactW = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY);
                int exactH = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if ((child instanceof DynamicBlurBackdrop || child instanceof RealtimeBlurView)
                            && child.getVisibility() != GONE) {
                        child.measure(exactW, exactH);
                    }
                }
            }
        };
    }

    /** 浮窗内正文内容区底色（10% 透明版，用于「通知与流体云」与版本更新浮窗）：浅色 10% 透明 #FFFFFF，深色 10% 透明 #5A5A5A。 */
    public static GradientDrawable innerBoxBgWhite(Chrome chrome, Scheme S, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0xE6FFFFFF : 0xE65A5A5A);
        return bg;
    }

    /** 浮窗左侧次级按钮（纯白版，用于「通知与流体云」与版本更新浮窗）：全圆角，浅色不透明 #FFFFFF、深色不透明 #5A5A5A，文字加粗。 */
    public static void styleGhostWhite(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor(S.light ? 0xFFFFFFFF : 0xFF5A5A5A);
        button.setBackground(bg);
        button.setTextColor(titleColor(S));
        button.setTypeface(Typeface.DEFAULT_BOLD);
    }

    /** 绑定触发行的按压高亮：浮窗打开期间保持整行高亮，随浮窗关闭动画同步淡出。 */
    public static void bindRowHighlight(Dialog dialog, View rowView, Chrome chrome, Scheme S, float[] cornerDp) {
        if (dialog == null || rowView == null) {
            return;
        }
        GradientDrawable highlight = new GradientDrawable();
        if (cornerDp != null) {
            highlight.setCornerRadii(new float[]{
                    chrome.dp(cornerDp[0]), chrome.dp(cornerDp[0]),
                    chrome.dp(cornerDp[1]), chrome.dp(cornerDp[1]),
                    chrome.dp(cornerDp[2]), chrome.dp(cornerDp[2]),
                    chrome.dp(cornerDp[3]), chrome.dp(cornerDp[3])});
        }
        highlight.setColor(S.ripple);
        highlight.setAlpha(255);
        rowView.setForeground(highlight);
        if (dialog instanceof AnimatedGlassDialog) {
            ((AnimatedGlassDialog) dialog).setCloseProgressListener(fraction -> {
                highlight.setAlpha(Math.round(255f * (1f - fraction)));
                rowView.invalidateDrawable(highlight);
            }, () -> rowView.setForeground(null));
        } else {
            dialog.setOnDismissListener(d -> rowView.setForeground(null));
        }
    }

    /** 支持统一展开/关闭缩放淡入淡出动画的浮窗 Dialog。 */
    private static final class AnimatedGlassDialog extends Dialog {
        interface ProgressCallback {
            void onProgress(float fraction);
        }

        private View animTarget;
        private boolean dismissing;
        private ProgressCallback progressCb;
        private Runnable doneCb;

        AnimatedGlassDialog(Activity host) {
            super(host);
        }

        void setAnimTarget(View target) {
            this.animTarget = target;
        }

        void setCloseProgressListener(ProgressCallback progressCb, Runnable doneCb) {
            this.progressCb = progressCb;
            this.doneCb = doneCb;
        }

        private void animateClose(Runnable after) {
            if (dismissing) {
                return;
            }
            if (animTarget == null || !isShowing()) {
                if (doneCb != null) doneCb.run();
                after.run();
                return;
            }
            dismissing = true;
            animTarget.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(140)
                    .setInterpolator(new AccelerateInterpolator(1.3f))
                    .setUpdateListener(anim -> {
                        if (progressCb != null) {
                            progressCb.onProgress(anim.getAnimatedFraction());
                        }
                    })
                    .withEndAction(() -> {
                        if (doneCb != null) doneCb.run();
                        after.run();
                    })
                    .start();
        }

        @Override
        public void cancel() {
            animateClose(super::cancel);
        }

        @Override
        public void dismiss() {
            if (dismissing) {
                super.dismiss();
                return;
            }
            animateClose(super::dismiss);
        }
    }

    /**
     * 将 {@code content} 包装进自适应高度的独立实时动态 GPU 高斯模糊 {@link Dialog}：
     * 复用与「日志级别」浮窗一致的上下细高光 + 左右单层细淡柔边外阴影边界效果，并自带展开/关闭动画。
     */
    public static Dialog create(Activity host, Chrome chrome, View content,
                                boolean cancelableOutside, float widthFraction,
                                int windowHeight) {
        Scheme S = chrome.scheme();
        int radius = chrome.dp(RADIUS_DP);
        int shadowPadX = chrome.dp(12);
        int shadowPadY = chrome.dp(6);
        int cardWidth = (int) (host.getResources().getDisplayMetrics().widthPixels * widthFraction);
        float density = host.getResources().getDisplayMetrics().density;

        AnimatedGlassDialog dialog = new AnimatedGlassDialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(cancelableOutside);

        FrameLayout card = newBlurCard(host);
        card.setBackground(null);
        card.setForeground(popupEdgeForeground(radius, density, S.light));
        pinRoundOutline(card, radius);

        installBlur(host, card, S, radius);

        int contentH = windowHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : ViewGroup.LayoutParams.MATCH_PARENT;
        content.setBackground(null);
        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, contentH));

        View outerShadow = newPopupOuterShadow(host, radius, shadowPadX, shadowPadY, S.light);
        FrameLayout shadowHost = new FrameLayout(host) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int cardWSpec = MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY);
                int cardHSpec = windowHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                        ? heightSpec
                        : MeasureSpec.makeMeasureSpec(windowHeight, MeasureSpec.EXACTLY);
                card.measure(cardWSpec, cardHSpec);
                int totalW = cardWidth + shadowPadX * 2;
                int totalH = card.getMeasuredHeight() + shadowPadY * 2;
                setMeasuredDimension(totalW, totalH);
                outerShadow.measure(
                        MeasureSpec.makeMeasureSpec(totalW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(totalH, MeasureSpec.EXACTLY));
            }

            @Override
            protected void onLayout(boolean changed, int l, int t, int r, int b) {
                outerShadow.layout(0, 0, getMeasuredWidth(), getMeasuredHeight());
                card.layout(shadowPadX, shadowPadY,
                        shadowPadX + card.getMeasuredWidth(),
                        shadowPadY + card.getMeasuredHeight());
            }
        };
        shadowHost.setClipChildren(false);
        shadowHost.setClipToPadding(false);
        shadowHost.setAlpha(0f);
        shadowHost.setScaleX(0.92f);
        shadowHost.setScaleY(0.92f);
        shadowHost.addView(outerShadow);
        shadowHost.addView(card);
        dialog.setAnimTarget(shadowHost);

        shadowHost.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                shadowHost.removeOnAttachStateChangeListener(this);
                shadowHost.postOnAnimation(() -> shadowHost.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(170)
                        .setInterpolator(new DecelerateInterpolator(1.8f))
                        .start());
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        int hostH = windowHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : windowHeight + shadowPadY * 2;
        dialog.setContentView(shadowHost, new ViewGroup.LayoutParams(
                cardWidth + shadowPadX * 2, hostH));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(S.light ? 0.20f : 0.42f);
            window.setLayout(cardWidth + shadowPadX * 2, hostH);
        }

        return dialog;
    }

    /** 浮窗统一前景边：上下 0.85dp 细腻高光 + 左右轻微暗边立体过渡，适配浅色/深色。 */
    public static Drawable popupEdgeForeground(float radiusPx, float density, boolean light) {
        return new PopupEdgeDrawable(radiusPx, density, light);
    }

    /** 浮窗统一单层细淡柔边外阴影视图，无重影且适配浅色/深色。 */
    public static View newPopupOuterShadow(Activity host, float radiusPx,
                                           int padX, int padY, boolean light) {
        return new PopupOuterShadowView(host, radiusPx, padX, padY, light);
    }

    private static View resolveCaptureRoot(Activity host) {
        if (host instanceof com.oshare.airdrop.MainActivity) {
            return ((com.oshare.airdrop.MainActivity) host).blurRoot();
        }
        if (host instanceof com.oshare.airdrop.AboutActivity) {
            return ((com.oshare.airdrop.AboutActivity) host).blurRoot();
        }
        if (host instanceof com.oshare.airdrop.LicenseActivity) {
            return ((com.oshare.airdrop.LicenseActivity) host).blurRoot();
        }
        return host.getWindow() != null
                ? host.getWindow().getDecorView().findViewById(android.R.id.content)
                : null;
    }

    /**
     * 给浮窗卡片装入应用内独立实时动态 GPU 高斯模糊底板（{@link DynamicBlurBackdrop}）：
     * <ul>
     *   <li>每个浮窗独占自己的私有 {@link RenderNode}，绝不与主界面 {@code Hub(pager)} 跨窗共用，
     *       彻底杜绝横向分带不一致；</li>
     *   <li>仅录制浮窗自身裁剪区域（含模糊边距），避免全屏离屏模糊导致 GPU 过载；</li>
     *   <li>监听宿主 {@code blurRoot()} 的 {@code OnPreDrawListener} 实时跟随底层内容动态更新，
     *       切后台恢复自动重建 display list，退场自动释放监听与 GPU 节点。</li>
     * </ul>
     */
    public static void installBlur(Activity host, FrameLayout card, Scheme S, int radiusPx) {
        pinRoundOutline(card, radiusPx);
        View captureRoot = resolveCaptureRoot(host);
        if (captureRoot == null) {
            GradientDrawable fallback = new GradientDrawable();
            fallback.setCornerRadius(radiusPx);
            fallback.setColor(S.card);
            card.setBackground(fallback);
            return;
        }
        DynamicBlurBackdrop blur = new DynamicBlurBackdrop(host, captureRoot, S);
        pinRoundOutline(blur, radiusPx);
        card.addView(blur, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 浮窗专用独立实时动态 GPU 高斯模糊底板（96px 高斯半径 [再+20%] + 液态饱和度 2.2 + 浅色提亮 +8 + 30% 中性染色）。 */
    private static final class DynamicBlurBackdrop extends View {
        private static final float BLUR_PX = 96f;
        private static final int PAD = 128;

        private final View captureRoot;
        private final Scheme S;
        private final RenderNode node = new RenderNode("dialog-glass-blur");
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] myLoc = new int[2];
        private final int[] rootLoc = new int[2];
        private boolean recording;
        private boolean dirty = true;
        private int lastW, lastH, lastOffX = Integer.MIN_VALUE, lastOffY = Integer.MIN_VALUE;

        private final ViewTreeObserver.OnPreDrawListener rootPreDraw = () -> {
            if (!isAttachedToWindow() || getVisibility() != VISIBLE) {
                return true;
            }
            recordNow();
            invalidate();
            return true;
        };

        DynamicBlurBackdrop(Activity host, View captureRoot, Scheme S) {
            super(host);
            this.captureRoot = captureRoot;
            this.S = S;
            tintPaint.setColor((S.navTint & 0x00FFFFFF) | (0x4D << 24));
            applyEffect();
        }

        private void applyEffect() {
            RenderEffect blur = RenderEffect.createBlurEffect(BLUR_PX, BLUR_PX, Shader.TileMode.CLAMP);
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(2.2f);
            float lift = S.light ? (8f / 255f) : 0f;
            ColorMatrix lm = new ColorMatrix(new float[]{
                    1, 0, 0, 0, lift,
                    0, 1, 0, 0, lift,
                    0, 0, 1, 0, lift,
                    0, 0, 0, 1, 0});
            ColorMatrix both = new ColorMatrix();
            both.setConcat(lm, cm);
            node.setRenderEffect(RenderEffect.createChainEffect(
                    RenderEffect.createColorFilterEffect(new ColorMatrixColorFilter(both)),
                    blur));
        }

        private void recordNow() {
            if (recording) return;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0 || captureRoot.getWidth() <= 0 || captureRoot.getHeight() <= 0) {
                return;
            }
            getLocationOnScreen(myLoc);
            captureRoot.getLocationOnScreen(rootLoc);
            int offX = myLoc[0] - rootLoc[0];
            int offY = myLoc[1] - rootLoc[1];
            int nw = w + PAD * 2;
            int nh = h + PAD * 2;
            lastW = w;
            lastH = h;
            lastOffX = offX;
            lastOffY = offY;
            node.setPosition(0, 0, nw, nh);
            recording = true;
            try {
                Canvas rc = node.beginRecording(nw, nh);
                try {
                    rc.drawColor(S.bg | 0xFF000000);
                    rc.translate(PAD - (offX + captureRoot.getScrollX()),
                            PAD - (offY + captureRoot.getScrollY()));
                    captureRoot.draw(rc);
                } finally {
                    node.endRecording();
                }
            } finally {
                recording = false;
            }
            dirty = false;
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            captureRoot.getViewTreeObserver().addOnPreDrawListener(rootPreDraw);
            dirty = true;
            post(() -> {
                if (isAttachedToWindow()) {
                    recordNow();
                    invalidate();
                }
            });
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            ViewTreeObserver vto = captureRoot.getViewTreeObserver();
            if (vto.isAlive()) {
                vto.removeOnPreDrawListener(rootPreDraw);
            }
            node.discardDisplayList();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) {
                dirty = true;
                post(() -> {
                    if (isAttachedToWindow()) {
                        recordNow();
                        invalidate();
                    }
                });
            }
        }

        @Override
        public void onWindowFocusChanged(boolean hasWindowFocus) {
            super.onWindowFocusChanged(hasWindowFocus);
            if (hasWindowFocus) {
                dirty = true;
                post(() -> {
                    if (isAttachedToWindow()) {
                        recordNow();
                        invalidate();
                    }
                });
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            getLocationOnScreen(myLoc);
            captureRoot.getLocationOnScreen(rootLoc);
            int offX = myLoc[0] - rootLoc[0];
            int offY = myLoc[1] - rootLoc[1];
            boolean moved = w != lastW || h != lastH || offX != lastOffX || offY != lastOffY;
            if (dirty || moved || !node.hasDisplayList()) {
                post(() -> {
                    if (isAttachedToWindow()) {
                        recordNow();
                        invalidate();
                    }
                });
            }
            if (canvas.isHardwareAccelerated() && node.hasDisplayList()) {
                canvas.save();
                canvas.translate(-PAD, -PAD);
                canvas.drawRenderNode(node);
                canvas.restore();
            } else {
                canvas.drawColor(S.card);
            }
            canvas.drawRect(0, 0, w, h, tintPaint);
        }
    }

    /**
     * ColorOS 17 {@code COUIShadowEdgeDrawable} 风格的四周光感边界：
     * <ul>
     *   <li>外圈柔和漫射内缘光晕（对应 {@code SHADOW_STYLE_2}）；</li>
     *   <li>上下亮、两侧柔和过渡的光感白边（对应 {@code EDGE_STYLE_2}，深色 40% 白 / 浅色 90% 白）；</li>
     *   <li>浅色下叠加一条极细暗边（0.6dp，8% 黑）确保在浅底上轮廓清晰。</li>
     * </ul>
     */
    private static final class GlassEdgeDrawable extends Drawable {
        private final float topR;
        private final float botR;
        private final float density;
        private final boolean light;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        GlassEdgeDrawable(float topR, float botR, float density, boolean light) {
            this.topR = topR;
            this.botR = botR;
            this.density = density;
            this.light = light;
            paint.setStyle(Paint.Style.STROKE);
        }

        private void buildPath(float inset, float w, float h) {
            path.reset();
            float rTop = Math.max(0f, topR - inset);
            float rBot = Math.max(0f, botR - inset);
            // 当底部贴边（botR == 0）时，把下边延伸到视图外，避免底边出现多余横线。
            float bottom = botR > 0f ? h - inset : h + inset + 8f * density;
            rect.set(inset, inset, w - inset, bottom);
            path.addRoundRect(rect, new float[]{
                    rTop, rTop, rTop, rTop, rBot, rBot, rBot, rBot
            }, Path.Direction.CW);
        }

        @Override
        public void draw(Canvas canvas) {
            int w = getBounds().width();
            int h = getBounds().height();
            if (w <= 0 || h <= 0) {
                return;
            }
            float cornerStop = Math.min(0.45f, topR / Math.max(1f, w));
            float midStop = cornerStop * 0.45f;
            paint.setStyle(Paint.Style.STROKE);
            canvas.save();
            canvas.clipRect(0f, 0f, w, topR + 3f * density);
            if (light) {
                // 浅色模式双层玻璃倒角描边：
                // 1) 最外缘 0.75dp 冷灰暗线（16% 黑）先把面板轮廓从浅色底上切出来；
                float outerStroke = 0.75f * density;
                paint.setStrokeWidth(outerStroke);
                paint.setShader(new LinearGradient(
                        0f, 0f, w, 0f,
                        new int[]{0x00000000, 0x12000000, 0x29000000, 0x29000000, 0x12000000, 0x00000000},
                        new float[]{0f, midStop, cornerStop, 1f - cornerStop, 1f - midStop, 1f},
                        Shader.TileMode.CLAMP));
                buildPath(outerStroke / 2f, w, h);
                canvas.drawPath(path, paint);

                // 2) 紧贴暗线内侧 1.0dp 纯白折射高光（95% 白），有外侧暗线托底后通透清晰。
                float hiStroke = 1.0f * density;
                paint.setStrokeWidth(hiStroke);
                paint.setShader(new LinearGradient(
                        0f, 0f, w, 0f,
                        new int[]{0x00FFFFFF, 0x73FFFFFF, 0xF2FFFFFF, 0xF2FFFFFF, 0x73FFFFFF, 0x00FFFFFF},
                        new float[]{0f, midStop, cornerStop, 1f - cornerStop, 1f - midStop, 1f},
                        Shader.TileMode.CLAMP));
                buildPath(outerStroke + hiStroke / 2f, w, h);
                canvas.drawPath(path, paint);
            } else {
                // 深色模式保留单层极细顶部高光描边（0.75dp）。
                float topStroke = 0.75f * density;
                paint.setStrokeWidth(topStroke);
                paint.setShader(new LinearGradient(
                        0f, 0f, w, 0f,
                        new int[]{0x00FFFFFF, 0x2BFFFFFF, 0x6BFFFFFF, 0x6BFFFFFF, 0x2BFFFFFF, 0x00FFFFFF},
                        new float[]{0f, midStop, cornerStop, 1f - cornerStop, 1f - midStop, 1f},
                        Shader.TileMode.CLAMP));
                buildPath(topStroke / 2f, w, h);
                canvas.drawPath(path, paint);
            }
            canvas.restore();
            paint.setShader(null);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** 所有浮窗统一前景边：上下 0.85dp 细腻高光 + 左右轻微暗边立体过渡，适配浅色/深色。 */
    private static final class PopupEdgeDrawable extends Drawable {
        private final float radiusPx;
        private final float density;
        private final boolean light;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        PopupEdgeDrawable(float radiusPx, float density, boolean light) {
            this.radiusPx = radiusPx;
            this.density = density;
            this.light = light;
            paint.setStyle(Paint.Style.STROKE);
        }

        @Override
        public void draw(Canvas canvas) {
            int w = getBounds().width();
            int h = getBounds().height();
            if (w <= 0 || h <= 0) {
                return;
            }
            float stroke = 0.85f * density;
            float half = stroke / 2f;
            float r = Math.max(0f, radiusPx - half);
            rect.set(half, half, w - half, h - half);
            paint.setStrokeWidth(stroke);

            int hiTop = light ? 0xD9FFFFFF : 0x73FFFFFF;
            int hiBot = light ? 0xB8FFFFFF : 0x52FFFFFF;
            paint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    new int[]{hiTop, 0x00FFFFFF, 0x00FFFFFF, hiBot},
                    new float[]{0f, 0.24f, 0.76f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(rect, r, r, paint);

            int sideDark = light ? 0x1F000000 : 0x4D000000;
            paint.setShader(new LinearGradient(
                    0f, 0f, w, 0f,
                    new int[]{sideDark, 0x00000000, 0x00000000, sideDark},
                    new float[]{0f, 0.14f, 0.86f, 1f},
                    Shader.TileMode.CLAMP));
            canvas.drawRoundRect(rect, r, r, paint);
            paint.setShader(null);
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            paint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** 所有浮窗统一单层细淡柔边外阴影：仅在卡片外缘画一层自然羽化阴影，无重影。 */
    private static final class PopupOuterShadowView extends View {
        private final float radiusPx;
        private final int padX;
        private final int padY;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        PopupOuterShadowView(Activity host, float radiusPx, int padX, int padY, boolean light) {
            super(host);
            this.radiusPx = radiusPx;
            this.padX = padX;
            this.padY = padY;
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            float blur = Math.max(4f, padX * 0.72f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(light ? 0x1A000000 : 0x42000000);
            paint.setMaskFilter(new android.graphics.BlurMaskFilter(
                    blur, android.graphics.BlurMaskFilter.Blur.OUTER));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= padX * 2 || h <= padY * 2) {
                return;
            }
            rect.set(padX, padY, w - padX, h - padY);
            canvas.drawRoundRect(rect, radiusPx, radiusPx, paint);
        }
    }
}
