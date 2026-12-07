package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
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
    public static final float POPUP_BLUR_DP = 40f;

    private GlassDialog() {}

    public static int titleColor(Scheme S) {
        return S.light ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int subColor(Scheme S) {
        return S.light ? 0xFF475569 : 0xFFCBD5E1;
    }

    /** 浮窗内次级容器半透明底色（通知状态列表、保存位置/名字输入框、更新日志框，浅/深色均通透）。 */
    public static GradientDrawable innerBoxBg(Chrome chrome, Scheme S, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0x38FFFFFF : 0x330B1220);
        bg.setStroke(Math.max(1, chrome.dp(0.6f)), S.light ? 0x16000000 : 0x1AFFFFFF);
        return bg;
    }

    /** 浮窗边界细线（0.5dp，浅色微暗 / 深色柔和微亮，对齐 FusionUpdater 边界区分度，不刺眼）。 */
    public static GradientDrawable borderForeground(Chrome chrome, Scheme S, int radiusPx) {
        GradientDrawable border = new GradientDrawable();
        border.setCornerRadius(radiusPx);
        border.setColor(Color.TRANSPARENT);
        int strokePx = Math.max(1, chrome.dp(0.6f));
        border.setStroke(strokePx, S.light ? 0x16000000 : 0x1CFFFFFF);
        return border;
    }

    /** 浮窗内次级按钮（取消 / 关闭 / 稍后再说 / 后台下载）。 */
    public static void styleGhost(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.light ? 0x99E2E8F0 : 0x8F2B3340);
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
}
