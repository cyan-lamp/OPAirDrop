package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Shader;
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
    public static final float RADIUS_DP = 22f;
    public static final float POPUP_BLUR_DP = 56f;

    private GlassDialog() {}

    public static int titleColor(Scheme S) {
        return S.light ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int subColor(Scheme S) {
        return S.light ? 0xFF475569 : 0xFFCBD5E1;
    }

    /** 浮窗内正文内容区底色：不做描边与高光，统一 75% 浅灰（浅色）或 75% 深灰（深色）。 */
    public static GradientDrawable innerBoxBg(Chrome chrome, Scheme S, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0xBFE8ECF0 : 0xBF242830);
        return bg;
    }

    /**
     * ColorOS 17 设置浮窗同款四周光感边界效果（对应 {@code COUIShadowEdgeDrawable}：
     * 顶部/底部双端亮白光感渐变描边 + 柔和内缘漫射高光，浅色额外加极细外缘轮廓线）。
     */
    public static Drawable borderForeground(Chrome chrome, Scheme S, int radiusPx) {
        float density = chrome.dp(100) / 100f;
        return new GlassEdgeDrawable(radiusPx, radiusPx, density, S.light);
    }

    /** 发送面板同款光感边界（上两角圆、下两角贴底不圆）。 */
    public static Drawable sheetBorderForeground(float density, boolean light, float topRadiusPx) {
        return new GlassEdgeDrawable(topRadiusPx, 0f, density, light);
    }

    /** 浮窗左侧/次级按钮（取消 / 关闭 / 稍后再说 / 后台下载）：浅色近白、深色中灰，与浮窗背景清晰区分。 */
    public static void styleGhost(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0xF2FAFAFC : 0xD94A4F5A);
        button.setBackground(bg);
        button.setTextColor(titleColor(S));
    }

    /** 浮窗内主操作按钮（保存 / 前往开启 / 立即更新 / 前往授权）。 */
    public static void stylePrimary(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor((S.accent & 0x00FFFFFF) | 0xEB << 24);
        button.setBackground(bg);
        button.setTextColor(Color.WHITE);
    }

    /** 绑定标准圆角裁剪轮廓，确保切换为 BackgroundBlurDrawable 后圆角永不丢失或错位。 */
    public static void pinRoundOutline(View view, int radiusPx) {
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    /**
     * 将 {@code content} 包装进自适应高度的毛玻璃 {@link Dialog} 并配置窗口属性（不立即 show，
     * 便于调用方按需附加软键盘模式或自定义高度）。
     */
    public static Dialog create(Activity host, Chrome chrome, View content,
                                boolean cancelableOutside, float widthFraction,
                                int windowHeight) {
        Scheme S = chrome.scheme();
        int radius = chrome.dp(RADIUS_DP);

        Dialog dialog = new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(cancelableOutside);

        FrameLayout card = new FrameLayout(host);
        // 初始保持透明（不先填实色灰底），在 onViewAttachedToWindow 同步挂上实时模糊后再淡入，
        // 彻底消除首帧灰底闪烁；同时不给顶层 Dialog 卡片加会被窗口裁成方角的 elevation 阴影，
        // 改用 0.5dp 柔和细边区分边界。
        card.setBackground(null);
        card.setForeground(borderForeground(chrome, S, radius));
        pinRoundOutline(card, radius);
        card.setAlpha(0f);
        card.setScaleX(0.96f);
        card.setScaleY(0.96f);

        int contentH = windowHeight == ViewGroup.LayoutParams.WRAP_CONTENT
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : ViewGroup.LayoutParams.MATCH_PARENT;
        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, contentH));

        card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                card.removeOnAttachStateChangeListener(this);
                applyGlass(card, content, chrome, S, radius, POPUP_BLUR_DP);
                card.postOnAnimation(() -> card.animate()
                        .alpha(1f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(170)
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

    /** 给浮窗卡片安装 ColorOS 原生实时毛玻璃（标准圆角对齐 + 柔和 0.5dp 细边）。 */
    public static void applyGlass(FrameLayout card, View content, Chrome chrome, Scheme S,
                                  int radiusPx, float blurDp) {
        pinRoundOutline(card, radiusPx);
        PanelGlass glass = PanelGlass.attach(card);
        if (glass == null) {
            Log.i(TAG, "glass dialog: unavailable, solid background");
            GradientDrawable fallback = new GradientDrawable();
            fallback.setCornerRadius(radiusPx);
            fallback.setColor(S.card);
            card.setBackground(fallback);
            return;
        }
        boolean material = glass.applyMaterial(S.light, false);
        glass.corners(radiusPx, radiusPx);
        glass.radius(chrome.dp(material ? blurDp : 24f));
        card.setBackground(glass.drawable());
        card.invalidateOutline();

        if (material) {
            content.setBackground(null);
        } else {
            GradientDrawable fallbackTint = new GradientDrawable();
            fallbackTint.setCornerRadius(radiusPx);
            fallbackTint.setColor(S.light ? 0xE6FFFFFF : 0xD9111827);
            content.setBackground(fallbackTint);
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
