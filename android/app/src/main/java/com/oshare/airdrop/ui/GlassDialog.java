package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowManager;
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
                    if (child instanceof StaticBlurBackdrop || child instanceof RealtimeBlurView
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
                    if ((child instanceof StaticBlurBackdrop || child instanceof RealtimeBlurView)
                            && child.getVisibility() != GONE) {
                        child.measure(exactW, exactH);
                    }
                }
            }
        };
    }

    /**
     * 将 {@code content} 包装进自适应高度的同窗口 GPU 实时高斯模糊 {@link Dialog}（与主界面标题胶囊
     * 同一套 {@link RealtimeBlurView} 引擎，模糊半径 36px，液态毛玻璃染色对齐标题胶囊）。
     */
    public static Dialog create(Activity host, Chrome chrome, View content,
                                boolean cancelableOutside, float widthFraction,
                                int windowHeight) {
        Scheme S = chrome.scheme();
        int radius = chrome.dp(RADIUS_DP);

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(cancelableOutside);

        FrameLayout card = newBlurCard(host);
        card.setBackground(null);
        card.setForeground(borderForeground(chrome, S, radius));
        pinRoundOutline(card, radius);
        card.setAlpha(0f);

        installBlur(host, card, S, radius);

        int contentH = windowHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : ViewGroup.LayoutParams.MATCH_PARENT;
        content.setBackground(null);
        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, contentH));

        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                card.postOnAnimation(() -> card.animate()
                        .alpha(1f)
                        .setDuration(150)
                        .setInterpolator(new DecelerateInterpolator(1.6f))
                        .start());
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });

        dialog.setContentView(card, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, contentH));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setWindowAnimations(0);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(S.light ? 0.20f : 0.42f);
            int width = (int) (host.getResources().getDisplayMetrics().widthPixels * widthFraction);
            window.setLayout(width, windowHeight);
        }

        return dialog;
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
     * 给浮窗卡片装入应用内独立高斯模糊底板（{@link StaticBlurBackdrop}）：
     * 对宿主纯净 {@code blurRoot()} 做 1/4 尺度带边距整块采样并执行单次连续高斯模糊（等效 44px），
     * 叠标题胶囊同款液态饱和度 2.2、浅色提亮 +8 与 30% #F0F1F3/#1F1F1F 中性染色。
     * 不跨窗口共享 RenderNode，彻底消除横向分带不一致、切后台丢模糊与 GPU 句柄泄漏。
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
        StaticBlurBackdrop blur = new StaticBlurBackdrop(host, captureRoot, S);
        pinRoundOutline(blur, radiusPx);
        card.addView(blur, 0, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 浮窗专用独立整块高斯模糊底板：整张浮窗一次连续模糊，全区域完全均匀无分带。 */
    private static final class StaticBlurBackdrop extends View {
        private static final int SCALE = 4;
        private static final int PAD = 16;
        private static final float BLUR_R = 11f; // 11 × 4 = 44px 等效高斯模糊

        private final View captureRoot;
        private final Scheme S;
        private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Paint tintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Rect srcRect = new Rect();
        private final Rect dstRect = new Rect();
        private final int[] myLoc = new int[2];
        private final int[] rootLoc = new int[2];
        private Bitmap blurred;
        private int lastW, lastH, lastOffX = Integer.MIN_VALUE, lastOffY = Integer.MIN_VALUE;

        StaticBlurBackdrop(Activity host, View captureRoot, Scheme S) {
            super(host);
            this.captureRoot = captureRoot;
            this.S = S;
            tintPaint.setColor((S.navTint & 0x00FFFFFF) | (0x4D << 24));
        }

        private void ensureSnapshot(int w, int h) {
            if (w <= 0 || h <= 0 || captureRoot.getWidth() <= 0 || captureRoot.getHeight() <= 0) {
                return;
            }
            getLocationOnScreen(myLoc);
            captureRoot.getLocationOnScreen(rootLoc);
            int offX = myLoc[0] - rootLoc[0];
            int offY = myLoc[1] - rootLoc[1];
            if (blurred != null && !blurred.isRecycled()
                    && w == lastW && h == lastH && offX == lastOffX && offY == lastOffY) {
                return;
            }
            lastW = w;
            lastH = h;
            lastOffX = offX;
            lastOffY = offY;

            int coreW = Math.max(1, (w + SCALE - 1) / SCALE);
            int coreH = Math.max(1, (h + SCALE - 1) / SCALE);
            int bw = coreW + PAD * 2;
            int bh = coreH + PAD * 2;
            if (blurred != null && !blurred.isRecycled()
                    && (blurred.getWidth() != bw || blurred.getHeight() != bh)) {
                blurred.recycle();
                blurred = null;
            }
            if (blurred == null) {
                blurred = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
            }
            Canvas c = new Canvas(blurred);
            c.drawColor(S.bg | 0xFF000000);
            c.save();
            c.translate(PAD, PAD);
            c.scale(1f / SCALE, 1f / SCALE);
            c.translate(-(offX + captureRoot.getScrollX()), -(offY + captureRoot.getScrollY()));
            captureRoot.draw(c);
            c.restore();

            RealtimeBlurView.blurBitmap(blurred, BLUR_R, 2.2f, S.light ? 8 : 0);
            srcRect.set(PAD, PAD, PAD + coreW, PAD + coreH);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            ensureSnapshot(w, h);
            dstRect.set(0, 0, w, h);
            if (blurred != null && !blurred.isRecycled()) {
                canvas.drawBitmap(blurred, srcRect, dstRect, bmpPaint);
            } else {
                canvas.drawColor(S.card);
            }
            canvas.drawRect(dstRect, tintPaint);
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            if (visibility == VISIBLE) {
                lastOffX = Integer.MIN_VALUE;
                invalidate();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (blurred != null && !blurred.isRecycled()) {
                blurred.recycle();
            }
            blurred = null;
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
            // 1. 柔和内缘漫射高光（模拟 COUIShadowEdgeDrawable 内缘光晕）
            float glowW = (light ? 3.2f : 2.6f) * density;
            paint.setStrokeWidth(glowW);
            paint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    light ? new int[]{0x38FFFFFF, 0x10FFFFFF, 0x26FFFFFF}
                          : new int[]{0x18FFFFFF, 0x05FFFFFF, 0x10FFFFFF},
                    new float[]{0f, 0.5f, 1f},
                    Shader.TileMode.CLAMP));
            buildPath(glowW / 2f, w, h);
            canvas.drawPath(path, paint);

            // 2. 光感主描边（顶部亮、两侧柔、底部微亮）
            float rimW = (light ? 1.5f : 1.3f) * density;
            paint.setStrokeWidth(rimW);
            paint.setShader(new LinearGradient(
                    0f, 0f, 0f, h,
                    light ? new int[]{0xE6FFFFFF, 0x59FFFFFF, 0xB3FFFFFF}
                          : new int[]{0x66FFFFFF, 0x18FFFFFF, 0x42FFFFFF},
                    new float[]{0f, 0.48f, 1f},
                    Shader.TileMode.CLAMP));
            buildPath(rimW / 2f, w, h);
            canvas.drawPath(path, paint);

            // 3. 浅色下极细外缘定义线，避免白边融进浅色背景
            if (light) {
                float hair = Math.max(1f, 0.55f * density);
                paint.setShader(null);
                paint.setColor(0x14000000);
                paint.setStrokeWidth(hair);
                buildPath(hair / 2f, w, h);
                canvas.drawPath(path, paint);
            }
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
}
