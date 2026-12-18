package com.oshare.airdrop.ui;

import com.oshare.airdrop.Log;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.BlendMode;
import android.graphics.BlendModeColorFilter;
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
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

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
        if (!S.isLiquid()) {
            return S.text;
        }
        return S.light ? 0xFF0F172A : 0xFFF8FAFC;
    }

    public static int subColor(Scheme S) {
        if (!S.isLiquid()) {
            return S.textDim;
        }
        return S.light ? 0xFF475569 : 0xFFCBD5E1;
    }

    /** 浮窗内正文内容区底色：璃光为 85% 半透明底；COUI / M3 为实心次级面。 */
    public static GradientDrawable innerBoxBg(Chrome chrome, Scheme S, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(radiusDp));
        bg.setColor(S.isLiquid() ? (S.light ? 0xD9EEEEEE : 0xD95A5A5A) : S.card);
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

    /** 浮窗左侧/次级按钮（取消 / 关闭 / 稍后再说 / 后台下载）与内核驱动/日志文件左键：全圆角，文字加粗。 */
    public static void styleGhost(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor(S.isLiquid() ? (S.light ? 0xFFEEEEEE : 0xFF5A5A5A) : S.cardHi);
        button.setBackground(bg);
        button.setTextColor(titleColor(S));
        button.setTypeface(Typeface.DEFAULT_BOLD);
    }

    /** 浮窗内主操作按钮（保存 / 前往开启 / 立即更新 / 前往授权）与内核驱动/日志文件右键：全圆角，文字加粗。 */
    public static void stylePrimary(Chrome chrome, Scheme S, TextView button, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor(S.isLiquid() ? ((S.accent & 0x00FFFFFF) | 0xEB << 24) : S.accent);
        button.setBackground(bg);
        button.setTextColor(S.onAccent);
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

    /** 浮窗按钮标准高度（对齐 ColorOS 17 系统弹窗与仲裁弹窗 coui_alert_dialog_button_height = 44dp）。 */
    public static final int DIALOG_BUTTON_HEIGHT_DP = 44;
    /** 浮窗双按钮水平间距（对齐 ColorOS 17 COUIButtonBarLayout = 8dp）。 */
    public static final int DIALOG_BUTTON_GAP_DP = 8;
    private static final float CAPSULE_CORNER_WEIGHT = 1.0f;

    /**
     * 缓存 ColorOS 私有材质/轮廓/阴影反射句柄：缺失类或方法只在类初始化时失败一次，
     * 避免在 {@code getOutline()} 等每帧热路径上重复 {@code Class.forName} 抛异常。
     */
    private static final class OplusReflect {
        static final Method BG_EFFECT_SET;
        static final Constructor<?> OUTLINE_CTOR;
        static final Method OUTLINE_SMOOTH_ROUND_RECT;
        static final Constructor<?> EDGE_CTOR;
        static final Constructor<?> SHADOW_CTOR;
        static final Constructor<?> CORNER_CTOR;
        static final Method MATERIAL_SET_EDGE;
        static final Method MATERIAL_SET_SHADOW;
        static final Method MATERIAL_SET_CORNER;
        static final Method MATERIAL_SET_CAUSTIC_COLOR;
        static final Method MATERIAL_SET_CAUSTIC_LAYOUT;
        static final Method MATERIAL_SET_CAUSTIC_PARAMS;
        static final Constructor<?> OPLUS_VIEW_CTOR;
        static final Method OPLUS_VIEW_SET_LIGHT_FLOAT;
        static final Method OPLUS_VIEW_SET_LIGHT_INT;

        static {
            Method bgEffectSet = null;
            try {
                Class<?> cls = Class.forName("com.oplus.view.OplusViewBackgroundRenderEffect");
                bgEffectSet = cls.getMethod("setBackgroundRenderEffect", RenderEffect.class, View.class);
            } catch (Throwable ignored) {
            }
            BG_EFFECT_SET = bgEffectSet;

            Constructor<?> outlineCtor = null;
            Method outlineSmooth = null;
            try {
                Class<?> cls = Class.forName("com.oplus.graphics.OplusOutline");
                outlineCtor = cls.getConstructor(Outline.class);
                outlineSmooth = cls.getMethod("setSmoothRoundRect",
                        int.class, int.class, int.class, int.class, float.class, float.class);
            } catch (Throwable ignored) {
            }
            OUTLINE_CTOR = outlineCtor;
            OUTLINE_SMOOTH_ROUND_RECT = outlineSmooth;

            Constructor<?> edgeCtor = null;
            Constructor<?> shadowCtor = null;
            Constructor<?> cornerCtor = null;
            Method setEdge = null;
            Method setShadow = null;
            Method setCorner = null;
            Method setCausticColor = null;
            Method setCausticLayout = null;
            Method setCausticParams = null;
            try {
                Class<?> utilCls = Class.forName("com.oplus.view.material.OplusMaterialUtil");
                try {
                    Class<?> edgeCls = Class.forName("com.oplus.view.material.OplusMaterialEdgeParams");
                    edgeCtor = edgeCls.getConstructor(int.class, float.class, float.class, float.class);
                    setEdge = utilCls.getMethod("setEdgeParams", View.class, edgeCls);
                } catch (Throwable ignored) {
                }
                try {
                    Class<?> shadowCls = Class.forName("com.oplus.view.material.OplusMaterialShadowParams");
                    shadowCtor = shadowCls.getConstructor(int.class, float.class, float.class, float.class);
                    setShadow = utilCls.getMethod("setShadowParams", View.class, shadowCls);
                } catch (Throwable ignored) {
                }
                try {
                    Class<?> cornerCls = Class.forName("com.oplus.view.material.OplusMaterialCornerParams");
                    cornerCtor = cornerCls.getConstructor(float.class, float.class);
                    setCorner = utilCls.getMethod("setCornerParams", View.class, cornerCls);
                } catch (Throwable ignored) {
                }
                try {
                    setCausticColor = utilCls.getMethod("setOutlineCausticShadowColor", View.class, int.class);
                    setCausticLayout = utilCls.getMethod("setOutlineCausticShadowLayout",
                            View.class, int.class, int.class, int.class, int.class);
                    setCausticParams = utilCls.getMethod("setOutlineCausticShadowParams",
                            View.class, float.class, float.class, float.class,
                            float.class, float.class, float.class);
                } catch (Throwable ignored) {
                }
            } catch (Throwable ignored) {
            }
            EDGE_CTOR = edgeCtor;
            SHADOW_CTOR = shadowCtor;
            CORNER_CTOR = cornerCtor;
            MATERIAL_SET_EDGE = setEdge;
            MATERIAL_SET_SHADOW = setShadow;
            MATERIAL_SET_CORNER = setCorner;
            MATERIAL_SET_CAUSTIC_COLOR = setCausticColor;
            MATERIAL_SET_CAUSTIC_LAYOUT = setCausticLayout;
            MATERIAL_SET_CAUSTIC_PARAMS = setCausticParams;

            Constructor<?> oplusViewCtor = null;
            Method setLightFloat = null;
            Method setLightInt = null;
            try {
                Class<?> oplusViewCls = Class.forName("com.oplus.view.OplusView");
                oplusViewCtor = oplusViewCls.getConstructor(View.class);
                try {
                    setLightFloat = oplusViewCls.getMethod("setOverrideLightSourceGeometry",
                            float.class, float.class, float.class, float.class, float.class);
                } catch (NoSuchMethodException e) {
                    setLightInt = oplusViewCls.getMethod("setOverrideLightSourceGeometry",
                            float.class, int.class, int.class, int.class, int.class);
                }
            } catch (Throwable ignored) {
            }
            OPLUS_VIEW_CTOR = oplusViewCtor;
            OPLUS_VIEW_SET_LIGHT_FLOAT = setLightFloat;
            OPLUS_VIEW_SET_LIGHT_INT = setLightInt;
        }
    }

    /**
     * 复刻仲裁弹窗（ColorOS 17 {@code COUIButton.SECONDARY}）左侧/次级全胶囊按钮的完整参数：
     * 实时背景模糊（{@code blur=25, #CCFFFFFF/#33FFFFFF SRC_OVER}）、全胶囊超椭圆轮廓与
     * {@code OplusMaterialCornerParams(r, 1.0f)}、{@code TYPE_CONTENT_CAPSULE_2} 边光内阴影、
     * {@code #E6000000/#E6FFFFFF} 文字色，以及 {@code COUITouchMotionAnimator} 按压/拖动/形变弹簧动效。
     */
    public static void styleDialogSecondary(Chrome chrome, Scheme S, TextView button) {
        applyDialogCapsuleButton(button, S.light, false, 0xCCFFFFFF, false);
    }

    /**
     * 浅色运行日志浮窗专用次级全胶囊按钮：
     * 浅色模式下背景加灰（{@code #E6E6E9EF}），深色模式保持 {@code #33FFFFFF}，
     * 直接复用原生 {@code OplusMaterialUtil} 边光与内阴影，与所有悬浮窗按钮完全一致。
     */
    public static void styleDialogSecondaryGray(Chrome chrome, Scheme S, TextView button) {
        applyDialogCapsuleButton(button, S.light, false, 0xE6E6E9EF, false);
    }

    /**
     * 纯白卡片专用次级全胶囊按钮（如功能页「卸载」、设置页「查看日志」）：
     * 浅色模式下背景加灰（{@code #E6E6E9EF}）以与纯白卡片拉开层次，深色模式保持 {@code #33FFFFFF}，
     * 边界效果与悬浮窗「关闭」按钮（{@code TYPE_CONTENT_CAPSULE_2} 原生边光/内阴影）完全一致。
     */
    public static void styleCardSecondary(Chrome chrome, Scheme S, TextView button) {
        applyDialogCapsuleButton(button, S.light, false, 0xE6E6E9EF, false);
    }

    /**
     * 卡片主操作全胶囊按钮（如功能页「安装」、设置页「导出日志」）：
     * 蓝底玻璃材质、平滑胶囊圆角、拖动形变动效与边界效果（{@code TYPE_CONTENT_CAPSULE_1} 原生边光/内阴影）
     * 与悬浮窗「前往设置」按钮完全一致。
     */
    public static void styleCardPrimary(Chrome chrome, Scheme S, TextView button) {
        applyDialogCapsuleButton(button, S.light, true, 0xCCFFFFFF, false);
    }

    /**
     * 复刻仲裁弹窗（ColorOS 17 {@code COUIButton.PRIMARY}）右侧/主操作全胶囊按钮的完整参数：
     * 实时背景模糊（{@code blur=10, #E50080FF/#E61A8CFF SRC_OVER + #00FFFFFF/#19FFFFFF OVERLAY}）、
     * 全胶囊超椭圆轮廓与 {@code OplusMaterialCornerParams(r, 1.0f)}、{@code TYPE_CONTENT_CAPSULE_1} 边光内阴影、
     * 白色文字 {@code #FFFFFFFF}，以及 {@code COUITouchMotionAnimator} 按压/拖动/形变弹簧动效。
     */
    public static void styleDialogPrimary(Chrome chrome, Scheme S, TextView button) {
        applyDialogCapsuleButton(button, S.light, true, 0xCCFFFFFF, false);
    }

    /** 为任意按钮（如关于页/开源许可页圆形返回按钮）挂接同款 {@code COUITouchMotionAnimator} 按压+拖动+形变弹簧动效。 */
    public static void attachTouchMotion(View view) {
        float density = view.getResources().getDisplayMetrics().density;
        ButtonTouchMotion.attach(view, density);
    }

    /** 为圆形玻璃按钮（如关于页/开源许可页返回键）补齐 ColorOS 17 原生边光/内阴影与全圆平滑圆角材质。 */
    public static void applyCircleButtonMaterial(View view, float radiusPx, boolean light) {
        applyGalleryBackButton(view, radiusPx, light);
    }

    /**
     * 完整复刻 ColorOS 17 相册（{@code com.coloros.gallery3d} / {@code COUIToolbar} →
     * {@code ToolbarMaterialEffectDelegate}）圆形返回按钮的全部原生材质、光效、描边与焦散阴影参数：
     * <ul>
     *   <li>背景实时模糊与双层混合（{@code TYPE_FRAMEWORK_TOP_BAR_BLUR}）：
     *       {@code blurRadius=20}；浅色 {@code #66333333 (COLOR_DODGE)} + {@code #99F5F5F5 (LUMINOSITY)}；
     *       深色 {@code #CC262626 (SRC_OVER)} + {@code #B37F7F7F (OVERLAY)}。</li>
     *   <li>圆形轮廓与原生圆角权重：{@code OplusMaterialCornerParams(radiusPx, 2.0f)} + {@code setClipToOutline(true)}。</li>
     *   <li>原生边光与内阴影（{@code TYPE_FRAMEWORK_CIRCLE_1}, {@code strokeType=2}）：
     *       浅色 {@code edgeAlpha=0.20, edgeWidth=1.9dp, fadeIn=0.15, fadeOut=1.0, scale=1.0}；
     *       深色 {@code edgeAlpha=0.60, edgeWidth=1.9dp, fadeIn=0.10, fadeOut=1.0, scale=1.0}。</li>
     *   <li>原生焦散外阴影与上方光源几何（{@code SHADOW_CAUSTIC_UPPER} + {@code COUICausticShadowEffect} level2）：
     *       {@code elevation=16dp, shadowAlpha=30/255, lightY=-160dp, lightZ=0, lightR=800dp, blurR=0}；
     *       {@code causticColor=#2EFFFFFF/#33FFFFFF, layout=(0,0,0,4.9dp), sdf=9.23dp, (0.6,0.6,18.0,0.45,0.6)}。</li>
     * </ul>
     * 在非 ColorOS 或低版本系统上自动回退为半透明圆形底色 + 细边光描边 + 轻度 elevation 阴影。
     */
    public static void applyGalleryBackButton(View view, float radiusPx, boolean light) {
        applyGalleryGlass(view, radiusPx, light, true);
    }

    /**
     * 把 {@link #applyGalleryBackButton} 的整套材质铺到一颗胶囊上（璃光主界面的标题胶囊）：背景模糊
     * 与双层混合、原生边光与内阴影、圆角权重、焦散外阴影逐项相同，只有形状从正圆换成高度一半的
     * 全圆角。从主页进子页，左上角那块玻璃的材质不变。
     */
    public static void applyGalleryCapsule(View view, boolean light) {
        applyGalleryGlass(view, 0f, light, false);
    }

    /**
     * 已套上 {@link #applyGalleryCapsule} 的那块玻璃随滚动长出 / 退掉的强度 {@code [0..1]}。
     *
     * <p>0 是页顶：玻璃整块隐藏（{@code INVISIBLE}，仍占位），胶囊里只剩字；1 与子页返回键逐项
     * 相同。中间态不用 view alpha——满强度的模糊半透明地叠在清晰的正文上，会成一块灰浆——而是
     * 同一块玻璃按比例变浅：模糊半径、两层混合色的不透明度、边光与内阴影、焦散外阴影和投影一起
     * 从零长出来。回退材质（非 ColorOS）没有背景采样，按透明度淡入即可。
     *
     * <p>每次都要重建几个 {@link RenderEffect}、走几次反射，调用方只在强度变化时调用。
     */
    public static void setGalleryGlassStrength(View view, boolean light, float strength) {
        if (view == null) {
            return;
        }
        float s = Math.max(0f, Math.min(1f, strength));
        if (s <= 0f) {
            view.setVisibility(View.INVISIBLE);
            return;
        }
        view.setVisibility(View.VISIBLE);
        float density = view.getResources().getDisplayMetrics().density;
        if (!applyGalleryBackdropBlur(view, light, s)) {
            view.setAlpha(s);
        }
        applyGalleryEdge(view, density, light, s);
        applyGalleryShadowStrength(view, density, light, s);
    }

    private static void applyGalleryGlass(View view, float radiusPx, boolean light, boolean circle) {
        if (view == null) {
            return;
        }
        float density = view.getResources().getDisplayMetrics().density;
        float defaultRadius = radiusPx > 0f ? radiusPx : 20.0f * density;
        int rippleColor = light ? 0x14000000 : 0x22FFFFFF;

        boolean bgBlurApplied = applyGalleryBackdropBlur(view, light, 1f);
        GradientDrawable maskOrFill = new GradientDrawable();
        if (circle) {
            maskOrFill.setShape(GradientDrawable.OVAL);
        } else {
            // GradientDrawable 会把圆角夹到短边的一半，给一个足够大的数就是任意宽度下的真胶囊
            maskOrFill.setShape(GradientDrawable.RECTANGLE);
            maskOrFill.setCornerRadius(999f * density);
        }
        if (bgBlurApplied) {
            maskOrFill.setColor(Color.WHITE);
            view.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, maskOrFill));
            view.setForeground(null);
        } else {
            maskOrFill.setColor(light ? 0xD9F5F5F5 : 0xCC2E2E2E);
            view.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), maskOrFill, null));
            view.setForeground(circleButtonEdgeForeground(
                    circle ? defaultRadius : 999f * density, density, light));
        }

        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                int w = v.getWidth();
                int h = v.getHeight();
                outline.setRoundRect(0, 0, w, h, Math.min(w, h) * 0.5f);
            }
        });
        view.setClipToOutline(true);

        applyGalleryCircleStroke(view, density, light, defaultRadius);
        applyGalleryCausticShadow(view, density, light);

        view.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            int w = right - left;
            int h = bottom - top;
            if (w > 0 && h > 0 && (w != (or - ol) || h != (ob - ot))) {
                applyNativeCornerParams(v, Math.min(w, h) * 0.5f, 2.0f);
            }
        });
    }

    /**
     * 背景模糊与两层混合，{@code s} 是强度：模糊半径与两层混合色的不透明度按它缩放，1 即
     * 相册工具栏原值。
     */
    private static boolean applyGalleryBackdropBlur(View view, boolean light, float s) {
        if (Build.VERSION.SDK_INT < 31 || OplusReflect.BG_EFFECT_SET == null) {
            return false;
        }
        try {
            // 半径 0 时 Skia 会直接交回一个空滤镜，最弱也留 0.5
            float radius = Math.max(0.5f, 20.0f * s);
            RenderEffect blur = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.MIRROR);
            RenderEffect c1;
            RenderEffect c2;
            if (light) {
                c1 = RenderEffect.createColorFilterEffect(
                        new BlendModeColorFilter(scaleAlpha(0x66333333, s), BlendMode.COLOR_DODGE), blur);
                c2 = RenderEffect.createColorFilterEffect(
                        new BlendModeColorFilter(scaleAlpha(0x99F5F5F5, s), BlendMode.LUMINOSITY), c1);
            } else {
                c1 = RenderEffect.createColorFilterEffect(
                        new BlendModeColorFilter(scaleAlpha(0xCC262626, s), BlendMode.SRC_OVER), blur);
                c2 = RenderEffect.createColorFilterEffect(
                        new BlendModeColorFilter(scaleAlpha(0xB37F7F7F, s), BlendMode.OVERLAY), c1);
            }
            OplusReflect.BG_EFFECT_SET.invoke(null, c2, view);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 颜色的不透明度乘上 {@code s}，RGB 不变。 */
    private static int scaleAlpha(int color, float s) {
        int a = Math.round(((color >>> 24) & 0xFF) * s);
        return (a << 24) | (color & 0x00FFFFFF);
    }

    private static void applyGalleryCircleStroke(View view, float density, boolean light, float radiusPx) {
        if (applyGalleryEdge(view, density, light, 1f)) {
            applyNativeCornerParams(view, radiusPx, 2.0f);
        }
    }

    /**
     * 原生边光与内阴影（{@code TYPE_FRAMEWORK_CIRCLE_1}），{@code s} 是强度：边光不透明度与
     * 内阴影的 scale 按它缩放。圆角参数不在这里动——它跟着尺寸走，由布局监听去设。
     */
    private static boolean applyGalleryEdge(View view, float density, boolean light, float s) {
        if (OplusReflect.EDGE_CTOR == null || OplusReflect.SHADOW_CTOR == null
                || OplusReflect.MATERIAL_SET_EDGE == null || OplusReflect.MATERIAL_SET_SHADOW == null) {
            return false;
        }
        try {
            float edgeAlpha = (light ? 0.20f : 0.60f) * s;
            float shadowFadeIn = light ? 0.15f : 0.10f;
            // TYPE_FRAMEWORK_CIRCLE_1: strokeType=2 (circle), edgeWidth=1.9dp, edgeAngle=0.0f
            Object edge = OplusReflect.EDGE_CTOR.newInstance(2, 1.9f * density, edgeAlpha, 0.0f);
            Object shadow = OplusReflect.SHADOW_CTOR.newInstance(2, 1.0f * s, shadowFadeIn, 1.0f);
            OplusReflect.MATERIAL_SET_EDGE.invoke(null, view, edge);
            OplusReflect.MATERIAL_SET_SHADOW.invoke(null, view, shadow);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 投影与焦散的强度：elevation（16dp）、投影色不透明度（30/255）与焦散色不透明度按 {@code s}
     * 缩放。光源几何与焦散的版式参数不随强度变，只在 {@link #applyGalleryCausticShadow} 设一次。
     */
    private static void applyGalleryShadowStrength(View view, float density, boolean light, float s) {
        // SHADOW_CAUSTIC_UPPER (6): elevation=16dp, shadowAlpha=30/255 (#1E000000)
        int shadowColor = Color.argb(Math.round(30 * s), 0, 0, 0);
        if (Build.VERSION.SDK_INT >= 28) {
            view.setOutlineAmbientShadowColor(shadowColor);
            view.setOutlineSpotShadowColor(shadowColor);
        }
        view.setElevation(16.0f * density * s);
        if (OplusReflect.MATERIAL_SET_CAUSTIC_COLOR != null
                && OplusReflect.MATERIAL_SET_CAUSTIC_LAYOUT != null
                && OplusReflect.MATERIAL_SET_CAUSTIC_PARAMS != null) {
            try {
                OplusReflect.MATERIAL_SET_CAUSTIC_COLOR.invoke(
                        null, view, scaleAlpha(light ? 0x2EFFFFFF : 0x33FFFFFF, s));
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyGalleryCausticShadow(View view, float density, boolean light) {
        applyGalleryShadowStrength(view, density, light, 1f);

        if (OplusReflect.OPLUS_VIEW_CTOR != null) {
            try {
                Object oplusView = OplusReflect.OPLUS_VIEW_CTOR.newInstance(view);
                float lightY = -160.0f * density;
                float lightZ = 0.0f;
                float lightR = 800.0f * density;
                float blurR = 0.0f;
                if (OplusReflect.OPLUS_VIEW_SET_LIGHT_FLOAT != null) {
                    OplusReflect.OPLUS_VIEW_SET_LIGHT_FLOAT.invoke(oplusView, -1.0f, lightY, lightZ, lightR, blurR);
                } else if (OplusReflect.OPLUS_VIEW_SET_LIGHT_INT != null) {
                    OplusReflect.OPLUS_VIEW_SET_LIGHT_INT.invoke(oplusView, -1.0f, Math.round(lightY),
                            Math.round(lightZ), Math.round(lightR), Math.round(blurR));
                }
            } catch (Throwable ignored) {
            }
        }

        if (OplusReflect.MATERIAL_SET_CAUSTIC_COLOR != null
                && OplusReflect.MATERIAL_SET_CAUSTIC_LAYOUT != null
                && OplusReflect.MATERIAL_SET_CAUSTIC_PARAMS != null) {
            try {
                // 焦散色（#2EFFFFFF / #33FFFFFF）已由 applyGalleryShadowStrength 设好
                OplusReflect.MATERIAL_SET_CAUSTIC_LAYOUT.invoke(null, view, 0, 0, 0, Math.round(4.9f * density));
                OplusReflect.MATERIAL_SET_CAUSTIC_PARAMS.invoke(
                        null, view, 9.23f * density, 0.6f, 0.6f, 18.0f, 0.45f, 0.6f);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyDialogCapsuleButton(TextView button, boolean light,
                                                 boolean primary, int lightSecondaryFill,
                                                 boolean scrollSafeEdge) {
        float density = button.getResources().getDisplayMetrics().density;
        float defaultRadius = (DIALOG_BUTTON_HEIGHT_DP * 0.5f) * density;
        int textColor = primary ? Color.WHITE : (light ? 0xE6000000 : 0xE6FFFFFF);
        int rippleColor = primary ? 0x2EFFFFFF : (light ? 0x14000000 : 0x22FFFFFF);

        button.setTextColor(textColor);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        button.setClickable(true);
        button.setFocusable(true);

        boolean bgBlurApplied = applyNativeButtonBackdropBlur(button, light, primary, lightSecondaryFill);
        GradientDrawable maskOrFill = new GradientDrawable();
        maskOrFill.setCornerRadius(999f * density);
        if (bgBlurApplied) {
            maskOrFill.setColor(Color.WHITE);
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), null, maskOrFill));
        } else {
            int fallbackFill = primary
                    ? (light ? 0xE50080FF : 0xE61A8CFF)
                    : (light ? lightSecondaryFill : 0x33FFFFFF);
            maskOrFill.setColor(fallbackFill);
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), maskOrFill, null));
        }

        button.setClipToOutline(true);
        button.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() * 0.5f;
                setSmoothCapsuleOutline(outline, view.getWidth(), view.getHeight(),
                        r > 0f ? r : defaultRadius);
            }
        });
        if (scrollSafeEdge) {
            applyNativeCornerParams(button, defaultRadius);
            button.setForeground(new CapsuleMaterialEdgeDrawable(density, light, primary));
        } else {
            applyNativeCapsuleMaterial(button, density, light, primary, defaultRadius);
        }
        button.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            int h = bottom - top;
            if (h > 0 && h != (ob - ot)) {
                applyNativeCornerParams(v, h * 0.5f);
            }
        });
        ButtonTouchMotion.attach(button, density);
    }

    /**
     * 滚动安全的单层胶囊按钮边光前景（对齐悬浮窗原生 {@code OplusMaterialUtil} 上下柔光强度）：
     * 仅绘制单层柔和渐变描边（无叠加硬边线与深色细框），在 {@code ScrollView} 上滑时稳定不消失。
     */
    private static final class CapsuleMaterialEdgeDrawable extends Drawable {
        private final boolean light;
        private final boolean primary;
        private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF edgeRect = new RectF();
        private int lastH = -1;

        CapsuleMaterialEdgeDrawable(float density, boolean light, boolean primary) {
            this.light = light;
            this.primary = primary;
            edgePaint.setStyle(Paint.Style.STROKE);
            edgePaint.setStrokeWidth(1.6f * density);
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int w = b.width();
            int h = b.height();
            if (w <= 0 || h <= 0) {
                return;
            }
            if (h != lastH) {
                lastH = h;
                int topEdge;
                int botEdge;
                if (primary) {
                    topEdge = light ? 0x3AFFFFFF : 0x32FFFFFF;
                    botEdge = light ? 0x2EFFFFFF : 0x28FFFFFF;
                } else {
                    topEdge = light ? 0x56FFFFFF : 0x38FFFFFF;
                    botEdge = light ? 0x42FFFFFF : 0x2CFFFFFF;
                }
                float[] stops = new float[]{0f, 0.22f, 0.50f, 0.78f, 1f};
                edgePaint.setShader(new LinearGradient(
                        0f, 0f, 0f, h,
                        new int[]{topEdge, 0x00FFFFFF, 0x00FFFFFF, 0x00FFFFFF, botEdge},
                        stops, Shader.TileMode.CLAMP));
            }
            float r = h * 0.5f;
            float inset = edgePaint.getStrokeWidth() * 0.5f;
            edgeRect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
            canvas.drawRoundRect(edgeRect, Math.max(0f, r - inset), Math.max(0f, r - inset), edgePaint);
        }

        @Override
        public void setAlpha(int alpha) {
            edgePaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
            edgePaint.setColorFilter(colorFilter);
        }

        @Override
        @SuppressWarnings("deprecation")
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * 复刻 ColorOS 17 应用商店（{@code COUIBottomFloatingNavigationBar / BaseBottomFloatingMenuView}）
     * 悬浮导航栏的原生边界材质参数（{@code TYPE_FRAMEWORK_CAPSULE_3} + 平滑全胶囊圆角）：
     * - 浅色：{@code edgeWidth=2.5dp, edgeAlpha=0.25, shadowFadeIn=0.10, shadowFadeOut=1.0, shadowFadeScale=1.0}
     * - 深色：{@code edgeWidth=2.5dp, edgeAlpha=0.80, shadowFadeIn=0.03, shadowFadeOut=1.0, shadowFadeScale=1.0}
     *
     * <p>ColorOS 17 HWUI 仅在视图挂载了 {@code OplusViewBackgroundRenderEffect} 且透明背景未被不透明子视图遮挡时
     * 才会执行 {@code OplusMaterialUtil} 的原生边光与内阴影着色器；因此需挂载在 {@code navBlur} 之上、
     * {@code tabsRow} 之下的独立透明覆盖层上，并绑定极小半径背景渲染效果以激活原生描边通道。
     */
    public static boolean applyNavBarMaterial(View navEdgeOverlay, boolean light) {
        if (navEdgeOverlay == null) {
            return false;
        }
        float density = navEdgeOverlay.getResources().getDisplayMetrics().density;
        float defaultRadius = 28.0f * density;
        navEdgeOverlay.setBackground(new ColorDrawable(Color.TRANSPARENT));
        navEdgeOverlay.setClipToOutline(false);
        navEdgeOverlay.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                float r = view.getHeight() > 0 ? view.getHeight() * 0.5f : defaultRadius;
                setSmoothCapsuleOutline(outline, view.getWidth(), view.getHeight(), r);
            }
        });
        boolean bgApplied = Build.VERSION.SDK_INT < 31;
        if (Build.VERSION.SDK_INT >= 31 && OplusReflect.BG_EFFECT_SET != null) {
            try {
                RenderEffect passthroughBlur = RenderEffect.createBlurEffect(
                        0.5f, 0.5f, Shader.TileMode.MIRROR);
                OplusReflect.BG_EFFECT_SET.invoke(null, passthroughBlur, navEdgeOverlay);
                bgApplied = true;
            } catch (Throwable ignored) {
            }
        }
        boolean materialApplied = false;
        if (OplusReflect.EDGE_CTOR != null && OplusReflect.SHADOW_CTOR != null
                && OplusReflect.MATERIAL_SET_EDGE != null && OplusReflect.MATERIAL_SET_SHADOW != null) {
            try {
                float edgeAlpha = light ? 0.25f : 0.80f;
                float shadowFadeIn = light ? 0.10f : 0.03f;
                Object edge = OplusReflect.EDGE_CTOR.newInstance(1, 2.5f * density, edgeAlpha, 0.0f);
                Object shadow = OplusReflect.SHADOW_CTOR.newInstance(1, 1.0f, shadowFadeIn, 1.0f);
                OplusReflect.MATERIAL_SET_EDGE.invoke(null, navEdgeOverlay, edge);
                OplusReflect.MATERIAL_SET_SHADOW.invoke(null, navEdgeOverlay, shadow);
                applyNativeCornerParams(navEdgeOverlay, defaultRadius);
                materialApplied = true;
            } catch (Throwable ignored) {
            }
        }
        navEdgeOverlay.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            int h = bottom - top;
            if (h > 0 && h != (ob - ot)) {
                applyNativeCornerParams(v, h * 0.5f);
            }
        });
        return bgApplied && materialApplied;
    }

    public static void setSmoothCapsuleOutline(Outline outline, int w, int h, float radiusPx) {
        if (OplusReflect.OUTLINE_CTOR != null && OplusReflect.OUTLINE_SMOOTH_ROUND_RECT != null) {
            try {
                Object oplusOutline = OplusReflect.OUTLINE_CTOR.newInstance(outline);
                OplusReflect.OUTLINE_SMOOTH_ROUND_RECT.invoke(
                        oplusOutline, 0, 0, w, h, radiusPx, CAPSULE_CORNER_WEIGHT);
                return;
            } catch (Throwable ignored) {
            }
        }
        outline.setRoundRect(0, 0, w, h, radiusPx);
    }

    private static boolean applyNativeButtonBackdropBlur(View view, boolean light,
                                                         boolean primary, int lightSecondaryFill) {
        if (Build.VERSION.SDK_INT < 31 || OplusReflect.BG_EFFECT_SET == null) {
            return false;
        }
        try {
            float blurRadius = primary ? 10.0f : 25.0f;
            int layer1Color;
            int layer2Color;
            BlendMode layer2Mode;
            if (primary) {
                layer1Color = light ? 0xE50080FF : 0xE61A8CFF;
                layer2Color = light ? 0x00FFFFFF : 0x19FFFFFF;
                layer2Mode = BlendMode.OVERLAY;
            } else {
                layer1Color = light ? lightSecondaryFill : 0x33FFFFFF;
                layer2Color = 0x00FFFFFF;
                layer2Mode = BlendMode.SRC_OVER;
            }
            RenderEffect blur = RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.MIRROR);
            RenderEffect c1 = RenderEffect.createColorFilterEffect(
                    new BlendModeColorFilter(layer1Color, BlendMode.SRC_OVER), blur);
            RenderEffect c2 = RenderEffect.createColorFilterEffect(
                    new BlendModeColorFilter(layer2Color, layer2Mode), c1);
            OplusReflect.BG_EFFECT_SET.invoke(null, c2, view);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void applyNativeCornerParams(View view, float radiusPx) {
        applyNativeCornerParams(view, radiusPx, CAPSULE_CORNER_WEIGHT);
    }

    private static void applyNativeCornerParams(View view, float radiusPx, float weight) {
        if (OplusReflect.CORNER_CTOR == null || OplusReflect.MATERIAL_SET_CORNER == null) {
            return;
        }
        try {
            Object corner = OplusReflect.CORNER_CTOR.newInstance(radiusPx, weight);
            OplusReflect.MATERIAL_SET_CORNER.invoke(null, view, corner);
        } catch (Throwable ignored) {
        }
    }

    private static void applyNativeCapsuleMaterial(View view, float density, boolean light,
                                                   boolean primary, float radiusPx) {
        if (OplusReflect.EDGE_CTOR == null || OplusReflect.SHADOW_CTOR == null
                || OplusReflect.MATERIAL_SET_EDGE == null || OplusReflect.MATERIAL_SET_SHADOW == null) {
            return;
        }
        try {
            float edgeAlpha = primary ? (light ? 0.30f : 0.26f) : 0.50f;
            float shadowFadeIn = primary ? (light ? 0.10f : 0.08f) : (light ? 0.10f : 0.05f);
            float shadowScale = primary ? (light ? 1.0f : 0.8f) : 1.0f;
            Object edge = OplusReflect.EDGE_CTOR.newInstance(1, 2.8f * density, edgeAlpha, 0.0f);
            Object shadow = OplusReflect.SHADOW_CTOR.newInstance(1, shadowScale, shadowFadeIn, 1.0f);
            OplusReflect.MATERIAL_SET_EDGE.invoke(null, view, edge);
            OplusReflect.MATERIAL_SET_SHADOW.invoke(null, view, shadow);
            applyNativeCornerParams(view, radiusPx);
        } catch (Throwable ignored) {
        }
    }

    private static void unclipViewTree(View root) {
        if (!(root instanceof ViewGroup)) {
            return;
        }
        ViewGroup vg = (ViewGroup) root;
        vg.setClipChildren(false);
        vg.setClipToPadding(false);
        for (int i = 0; i < vg.getChildCount(); i++) {
            View child = vg.getChildAt(i);
            if (child instanceof android.widget.LinearLayout) {
                unclipViewTree(child);
            }
        }
    }

    /** 复刻 ColorOS 17 {@code COUITouchMotionAnimator}（按压缩放 + 橡皮筋跟手位移 + 面积守恒拉伸形变回弹）。 */
    private static final class ButtonTouchMotion implements View.OnTouchListener,
            Choreographer.FrameCallback, View.OnAttachStateChangeListener {
        private static final float PRESS_TARGET_SCALE = 0.94f;
        private static final float PRESS_DOWN_RESPONSE = 0.30f;
        private static final float PRESS_DOWN_BOUNCE = 0.0f;
        private static final float PRESS_UP_RESPONSE = 0.50f;
        private static final float PRESS_UP_BOUNCE = 0.50f;

        private static final float RUBBER_MAX_DP = 28.0f;
        private static final float RUBBER_FACTOR = 0.05f;
        private static final float DEFORM_MAX_DP = 150.0f;
        private static final float DEFORM_FACTOR = 0.55f;
        private static final float DEFORM_MAX_SCALE = 1.06f;

        private static final float DRAG_RESPONSE = 0.15f;
        private static final float DRAG_BOUNCE = 0.15f;
        private static final float RELEASE_RESPONSE = 0.42f;
        private static final float RELEASE_BOUNCE = 0.65f;

        private final View target;
        private final float rubberMaxPx;
        private final float deformMaxPx;

        private final Spring1D pressScale = new Spring1D(1.0f, PRESS_DOWN_RESPONSE, PRESS_DOWN_BOUNCE);
        private final Spring1D transX = new Spring1D(0.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D transY = new Spring1D(0.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D deformX = new Spring1D(1.0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final Spring1D deformY = new Spring1D(1.0f, DRAG_RESPONSE, DRAG_BOUNCE);

        private float downRawX;
        private float downRawY;
        private boolean tracking;
        private boolean running;
        private long lastFrameNs;

        static void attach(View view, float density) {
            ButtonTouchMotion motion = new ButtonTouchMotion(view, density);
            view.setOnTouchListener(motion);
            view.addOnAttachStateChangeListener(motion);
        }

        private ButtonTouchMotion(View target, float density) {
            this.target = target;
            this.rubberMaxPx = RUBBER_MAX_DP * density;
            this.deformMaxPx = DEFORM_MAX_DP * density;
        }

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            if (!v.isEnabled()) {
                return false;
            }
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                ViewParent parent = v.getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(true);
                }
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                tracking = true;
                pressScale.setParams(PRESS_DOWN_RESPONSE, PRESS_DOWN_BOUNCE);
                pressScale.target = PRESS_TARGET_SCALE;
                transX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                transY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                startLoop();
            } else if (action == MotionEvent.ACTION_MOVE && tracking) {
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                transX.target = rubberBand(dx, RUBBER_FACTOR, rubberMaxPx);
                transY.target = rubberBand(dy, RUBBER_FACTOR, rubberMaxPx);
                updateDeformTargets(dx, dy);
                startLoop();
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && tracking) {
                tracking = false;
                ViewParent parent = v.getParent();
                if (parent != null) {
                    parent.requestDisallowInterceptTouchEvent(false);
                }
                pressScale.setParams(PRESS_UP_RESPONSE, PRESS_UP_BOUNCE);
                pressScale.target = 1.0f;
                transX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transX.target = 0.0f;
                transY.target = 0.0f;
                deformX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformX.target = 1.0f;
                deformY.target = 1.0f;
                startLoop();
            }
            return false;
        }

        private static float rubberBand(float delta, float factor, float maxDist) {
            if (maxDist <= 0f || delta == 0f) {
                return 0f;
            }
            float abs = Math.abs(delta);
            return (1.0f - (1.0f / (((factor * abs) / maxDist) + 1.0f))) * maxDist * Math.signum(delta);
        }

        private void updateDeformTargets(float dx, float dy) {
            float ax = Math.abs(dx);
            float ay = Math.abs(dy);
            float sum = ax + ay;
            if (sum <= 0.5f || deformMaxPx <= 0f) {
                deformX.target = 1.0f;
                deformY.target = 1.0f;
                return;
            }
            float sxAlong = 1.0f + (Math.abs(rubberBand(ax, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float syAlong = 1.0f + (Math.abs(rubberBand(ay, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float wx = ax / sum;
            float wy = ay / sum;
            double logX = wx * Math.log(sxAlong) + wy * Math.log(1.0 / syAlong);
            double logY = wx * Math.log(1.0 / sxAlong) + wy * Math.log(syAlong);
            deformX.target = (float) Math.exp(logX);
            deformY.target = (float) Math.exp(logY);
        }

        private void startLoop() {
            if (!running) {
                running = true;
                lastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            float dt = lastFrameNs == 0L ? (1.0f / 60.0f) : (frameTimeNanos - lastFrameNs) * 1e-9f;
            lastFrameNs = frameTimeNanos;
            if (dt > 0.05f) {
                dt = 0.05f;
            }
            boolean active = false;
            active |= pressScale.step(dt, 0.0005f);
            active |= transX.step(dt, 0.05f);
            active |= transY.step(dt, 0.05f);
            active |= deformX.step(dt, 0.0005f);
            active |= deformY.step(dt, 0.0005f);

            target.setTranslationX(transX.value);
            target.setTranslationY(transY.value);
            target.setScaleX(pressScale.value * deformX.value);
            target.setScaleY(pressScale.value * deformY.value);

            if (active || tracking) {
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                running = false;
            }
        }

        @Override public void onViewAttachedToWindow(View v) {}

        @Override
        public void onViewDetachedFromWindow(View v) {
            running = false;
            tracking = false;
            Choreographer.getInstance().removeFrameCallback(this);
        }

        static final class Spring1D {
            float value;
            float target;
            float velocity;
            private float omega;
            private float damping;

            Spring1D(float initial, float response, float bounce) {
                this.value = initial;
                this.target = initial;
                setParams(response, bounce);
            }

            void setParams(float response, float bounce) {
                float r = Math.max(0.05f, response);
                this.omega = (float) (2.0 * Math.PI / r);
                this.damping = Math.max(0.15f, 1.0f - bounce);
            }

            boolean step(float dt, float eps) {
                int sub = 2;
                float h = dt / sub;
                for (int i = 0; i < sub; i++) {
                    float disp = value - target;
                    float acc = -(omega * omega) * disp - (2.0f * damping * omega) * velocity;
                    velocity += acc * h;
                    value += velocity * h;
                }
                if (Math.abs(value - target) < eps && Math.abs(velocity) < eps * 10.0f) {
                    value = target;
                    velocity = 0.0f;
                    return false;
                }
                return true;
            }
        }
    }

    /**
     * 外层透明防裁切容器：为选项浮窗的拖动回弹与微形变预留安全边界，
     * 同时把落在透明留白上的点击转发为关闭浮窗。
     */
    public static FrameLayout wrapPopupForDrag(
            Activity host, View shadowHost, int padX, int padY, Runnable onOutsideTap) {
        FrameLayout dragHost = new FrameLayout(host);
        dragHost.setClipChildren(false);
        dragHost.setClipToPadding(false);
        dragHost.setPadding(padX, padY, padX, padY);
        dragHost.addView(shadowHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dragHost.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                float x = ev.getX();
                float y = ev.getY();
                boolean inside = x >= shadowHost.getLeft() && x <= shadowHost.getRight()
                        && y >= shadowHost.getTop() && y <= shadowHost.getBottom();
                if (!inside && onOutsideTap != null) {
                    onOutsideTap.run();
                    return true;
                }
            }
            return false;
        });
        return dragHost;
    }

    /** 创建复刻 ColorOS 17 系统设置选项浮窗动效（拖动微形变 + 胶囊跟手滑动 + 跨项微震动）的列表容器。 */
    public static OptionPopupList newOptionList(
            Activity host, Scheme S, View dragTarget, boolean singleLineItems) {
        return new OptionPopupList(host, S, dragTarget, singleLineItems);
    }

    /**
     * 复刻 ColorOS 17 系统设置选项浮窗（COUITouchRecyclerView + COUIMaskEffectDrawable +
     * COUIPopupTouchMotionAnimator）的交互容器：
     * - 浮窗拖动阻尼与面积守恒微形变（setPressScaleEnable(false), AnimationParamsType.MAX）
     * - 选项胶囊高亮背景（浅色 #14000000 / 深色 #26FFFFFF，左右 8dp 缩进，单行全胶囊/多行 28dp 圆角）
     * - 胶囊跟手平滑追踪弹簧（response=0.15, bounce=0）与淡入淡出弹簧（response=0.30, bounce=0）
     * - 滑动切换不同选项时触发系统微震动（performHapticFeedback(302)，回退 CLOCK_TICK）
     */
    public static final class OptionPopupList extends LinearLayout
            implements Choreographer.FrameCallback {
        private static final int HAPTIC_POPUP_SLIDE = 302;
        private static final float MASK_MOVE_RESPONSE = 0.15f;
        private static final float MASK_MOVE_BOUNCE = 0.0f;
        private static final float MASK_ALPHA_RESPONSE = 0.30f;
        private static final float MASK_ALPHA_BOUNCE = 0.0f;

        private static final float DRAG_RESPONSE = 0.16f;
        private static final float DRAG_BOUNCE = 0.12f;
        private static final float RELEASE_RESPONSE = 0.44f;
        private static final float RELEASE_BOUNCE = 0.58f;
        private static final float RUBBER_MAX_DP = 18.0f;
        private static final float RUBBER_FACTOR = 0.04f;
        private static final float DEFORM_MAX_DP = 180.0f;
        private static final float DEFORM_FACTOR = 0.45f;
        private static final float DEFORM_MAX_SCALE = 1.035f;

        private final View dragTarget;
        private final boolean singleLineItems;
        private final float density;
        private final float maskMarginH;
        private final float maskInsetV;
        private final float multiLineRadiusPx;
        private final float rubberMaxPx;
        private final float deformMaxPx;

        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF maskRect = new RectF();
        private final int maskBaseAlpha;

        private final List<View> optionViews = new ArrayList<>();
        private final List<Runnable> optionActions = new ArrayList<>();

        private final ButtonTouchMotion.Spring1D maskTop =
                new ButtonTouchMotion.Spring1D(0f, MASK_MOVE_RESPONSE, MASK_MOVE_BOUNCE);
        private final ButtonTouchMotion.Spring1D maskBottom =
                new ButtonTouchMotion.Spring1D(0f, MASK_MOVE_RESPONSE, MASK_MOVE_BOUNCE);
        private final ButtonTouchMotion.Spring1D maskRadius =
                new ButtonTouchMotion.Spring1D(0f, MASK_MOVE_RESPONSE, MASK_MOVE_BOUNCE);
        private final ButtonTouchMotion.Spring1D maskAlpha =
                new ButtonTouchMotion.Spring1D(0f, MASK_ALPHA_RESPONSE, MASK_ALPHA_BOUNCE);

        private final ButtonTouchMotion.Spring1D transX =
                new ButtonTouchMotion.Spring1D(0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final ButtonTouchMotion.Spring1D transY =
                new ButtonTouchMotion.Spring1D(0f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final ButtonTouchMotion.Spring1D deformX =
                new ButtonTouchMotion.Spring1D(1f, DRAG_RESPONSE, DRAG_BOUNCE);
        private final ButtonTouchMotion.Spring1D deformY =
                new ButtonTouchMotion.Spring1D(1f, DRAG_RESPONSE, DRAG_BOUNCE);

        private boolean tracking;
        private boolean running;
        private boolean maskPositioned;
        private boolean pivotCaptured;
        private float savedPivotX;
        private float savedPivotY;
        private long lastFrameNs;
        private float downRawX;
        private float downRawY;
        private int hoveredIndex = -1;

        OptionPopupList(Activity host, Scheme S, View dragTarget, boolean singleLineItems) {
            super(host);
            setOrientation(VERTICAL);
            setWillNotDraw(false);
            this.dragTarget = dragTarget;
            this.singleLineItems = singleLineItems;
            this.density = host.getResources().getDisplayMetrics().density;
            this.maskMarginH = 8.0f * density;
            this.maskInsetV = 1.5f * density;
            this.multiLineRadiusPx = 28.0f * density;
            this.rubberMaxPx = RUBBER_MAX_DP * density;
            this.deformMaxPx = DEFORM_MAX_DP * density;
            int hoverColor = S.light ? 0x14000000 : 0x26FFFFFF;
            this.maskBaseAlpha = Color.alpha(hoverColor);
            this.maskPaint.setStyle(Paint.Style.FILL);
            this.maskPaint.setColor(hoverColor & 0x00FFFFFF);
        }

        public void addOption(View itemView, Runnable onSelect) {
            optionViews.add(itemView);
            optionActions.add(onSelect);
            addView(itemView);
        }

        public void stopMotion() {
            running = false;
            tracking = false;
            Choreographer.getInstance().removeFrameCallback(this);
            if (dragTarget != null && pivotCaptured) {
                dragTarget.setPivotX(savedPivotX);
                dragTarget.setPivotY(savedPivotY);
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downRawX = ev.getRawX();
                downRawY = ev.getRawY();
                tracking = true;
                if (dragTarget != null && dragTarget.getWidth() > 0 && dragTarget.getHeight() > 0) {
                    if (!pivotCaptured) {
                        savedPivotX = dragTarget.getPivotX();
                        savedPivotY = dragTarget.getPivotY();
                        pivotCaptured = true;
                    }
                    dragTarget.setPivotX(dragTarget.getWidth() * 0.5f);
                    dragTarget.setPivotY(dragTarget.getHeight() * 0.5f);
                }
                transX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                transY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformX.setParams(DRAG_RESPONSE, DRAG_BOUNCE);
                deformY.setParams(DRAG_RESPONSE, DRAG_BOUNCE);

                int idx = findOptionAt(ev.getX(), ev.getY());
                hoveredIndex = idx;
                if (idx >= 0) {
                    applyMaskTarget(idx, maskAlpha.value < 0.02f || !maskPositioned);
                    maskAlpha.target = 1f;
                } else {
                    maskAlpha.target = 0f;
                }
                startLoop();
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && tracking) {
                float dx = ev.getRawX() - downRawX;
                float dy = ev.getRawY() - downRawY;
                transX.target = rubberBand(dx, RUBBER_FACTOR, rubberMaxPx);
                transY.target = rubberBand(dy, RUBBER_FACTOR, rubberMaxPx);
                updateDeformTargets(dx, dy);

                int idx = findOptionAt(ev.getX(), ev.getY());
                if (idx != hoveredIndex) {
                    if (idx >= 0 && hoveredIndex >= 0) {
                        fireSlideHaptic();
                    }
                    hoveredIndex = idx;
                    if (idx >= 0) {
                        applyMaskTarget(idx, maskAlpha.value < 0.02f || !maskPositioned);
                        maskAlpha.target = 1f;
                    } else {
                        maskAlpha.target = 0f;
                    }
                }
                startLoop();
                return true;
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && tracking) {
                tracking = false;
                int finalIdx = (action == MotionEvent.ACTION_UP)
                        ? findOptionAt(ev.getX(), ev.getY())
                        : -1;
                hoveredIndex = -1;
                if (finalIdx >= 0 && finalIdx < optionActions.size()) {
                    Runnable act = optionActions.get(finalIdx);
                    stopMotion();
                    if (act != null) {
                        act.run();
                    }
                    return true;
                }
                maskAlpha.target = 0f;
                transX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                transX.target = 0f;
                transY.target = 0f;
                deformX.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformY.setParams(RELEASE_RESPONSE, RELEASE_BOUNCE);
                deformX.target = 1f;
                deformY.target = 1f;
                startLoop();
                return true;
            }
            return super.onTouchEvent(ev);
        }

        private int findOptionAt(float x, float y) {
            if (x < 0f || x > getWidth() || y < 0f || y > getHeight()) {
                return -1;
            }
            for (int i = 0; i < optionViews.size(); i++) {
                View child = optionViews.get(i);
                if (y >= child.getTop() && y <= child.getBottom()) {
                    return i;
                }
            }
            return -1;
        }

        private void applyMaskTarget(int index, boolean snap) {
            View child = optionViews.get(index);
            float t = child.getTop() + maskInsetV;
            float b = child.getBottom() - maskInsetV;
            if (b <= t) {
                t = child.getTop();
                b = child.getBottom();
            }
            float halfH = (b - t) * 0.5f;
            float r = singleLineItems ? halfH : Math.min(multiLineRadiusPx, halfH);
            maskTop.target = t;
            maskBottom.target = b;
            maskRadius.target = r;
            if (snap) {
                maskTop.value = t;
                maskTop.velocity = 0f;
                maskBottom.value = b;
                maskBottom.velocity = 0f;
                maskRadius.value = r;
                maskRadius.velocity = 0f;
            }
            maskPositioned = true;
        }

        private void fireSlideHaptic() {
            if (!performHapticFeedback(HAPTIC_POPUP_SLIDE)) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        }

        private static float rubberBand(float delta, float factor, float maxDist) {
            if (maxDist <= 0f || delta == 0f) {
                return 0f;
            }
            float abs = Math.abs(delta);
            return (1.0f - (1.0f / (((factor * abs) / maxDist) + 1.0f))) * maxDist * Math.signum(delta);
        }

        private void updateDeformTargets(float dx, float dy) {
            float ax = Math.abs(dx);
            float ay = Math.abs(dy);
            float sum = ax + ay;
            if (sum <= 0.5f || deformMaxPx <= 0f) {
                deformX.target = 1.0f;
                deformY.target = 1.0f;
                return;
            }
            float sxAlong = 1.0f + (Math.abs(rubberBand(ax, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float syAlong = 1.0f + (Math.abs(rubberBand(ay, DEFORM_FACTOR, deformMaxPx)) / deformMaxPx)
                    * (DEFORM_MAX_SCALE - 1.0f);
            float wx = ax / sum;
            float wy = ay / sum;
            double logX = wx * Math.log(sxAlong) + wy * Math.log(1.0 / syAlong);
            double logY = wx * Math.log(1.0 / sxAlong) + wy * Math.log(syAlong);
            deformX.target = (float) Math.exp(logX);
            deformY.target = (float) Math.exp(logY);
        }

        private void startLoop() {
            if (!running) {
                running = true;
                lastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (!running) {
                return;
            }
            float dt = lastFrameNs == 0L ? (1.0f / 60.0f) : (frameTimeNanos - lastFrameNs) * 1e-9f;
            lastFrameNs = frameTimeNanos;
            if (dt > 0.05f) {
                dt = 0.05f;
            }
            boolean active = false;
            active |= maskTop.step(dt, 0.25f);
            active |= maskBottom.step(dt, 0.25f);
            active |= maskRadius.step(dt, 0.25f);
            active |= maskAlpha.step(dt, 0.004f);
            active |= transX.step(dt, 0.05f);
            active |= transY.step(dt, 0.05f);
            active |= deformX.step(dt, 0.0005f);
            active |= deformY.step(dt, 0.0005f);

            if (dragTarget != null) {
                dragTarget.setTranslationX(transX.value);
                dragTarget.setTranslationY(transY.value);
                dragTarget.setScaleX(deformX.value);
                dragTarget.setScaleY(deformY.value);
            }
            invalidate();

            if (active || tracking) {
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                running = false;
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (maskPositioned && maskAlpha.value > 0.005f && getWidth() > maskMarginH * 2f) {
                float a = Math.max(0f, Math.min(1f, maskAlpha.value));
                maskPaint.setAlpha(Math.round(maskBaseAlpha * a));
                maskRect.set(maskMarginH, maskTop.value, getWidth() - maskMarginH, maskBottom.value);
                float r = Math.max(0f, Math.min(maskRadius.value, maskRect.height() * 0.5f));
                canvas.drawRoundRect(maskRect, r, r, maskPaint);
            }
            super.onDraw(canvas);
        }

        @Override
        protected void onDetachedFromWindow() {
            stopMotion();
            super.onDetachedFromWindow();
        }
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

    /** 同步关闭任意弹窗（若为 {@link AnimatedGlassDialog} 则跳过退出动画直接卸载窗口）。 */
    public static void dismissImmediately(Dialog dialog) {
        if (dialog == null) {
            return;
        }
        if (dialog instanceof AnimatedGlassDialog) {
            ((AnimatedGlassDialog) dialog).dismissImmediately();
            return;
        }
        if (dialog.isShowing()) {
            try {
                dialog.dismiss();
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    /** 支持统一展开/关闭缩放淡入淡出动画的浮窗 Dialog。 */
    private static final class AnimatedGlassDialog extends Dialog {
        interface ProgressCallback {
            void onProgress(float fraction);
        }

        private final Activity host;
        private View animTarget;
        private boolean dismissing;
        private ProgressCallback progressCb;
        private Runnable doneCb;

        AnimatedGlassDialog(Activity host) {
            super(host);
            this.host = host;
        }

        void setAnimTarget(View target) {
            this.animTarget = target;
        }

        void setCloseProgressListener(ProgressCallback progressCb, Runnable doneCb) {
            this.progressCb = progressCb;
            this.doneCb = doneCb;
        }

        public void dismissImmediately() {
            dismissing = true;
            if (animTarget != null) {
                animTarget.animate().cancel();
            }
            if (doneCb != null) {
                Runnable cb = doneCb;
                doneCb = null;
                cb.run();
            }
            if (isShowing()) {
                try {
                    super.dismiss();
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        private void animateClose(Runnable after) {
            if (dismissing) {
                return;
            }
            if (animTarget == null || !isShowing() || host == null || host.isFinishing() || host.isDestroyed()) {
                if (doneCb != null) {
                    Runnable cb = doneCb;
                    doneCb = null;
                    cb.run();
                }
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
                        if (doneCb != null) {
                            Runnable cb = doneCb;
                            doneCb = null;
                            cb.run();
                        }
                        after.run();
                    })
                    .start();
        }

        @Override
        public void cancel() {
            if (host == null || host.isFinishing() || host.isDestroyed()) {
                dismissImmediately();
                return;
            }
            animateClose(super::cancel);
        }

        @Override
        public void dismiss() {
            if (dismissing || host == null || host.isFinishing() || host.isDestroyed()) {
                dismissImmediately();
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
        unclipViewTree(content);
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
        return new PopupEdgeDrawable(radiusPx, density, light, false);
    }

    /** 圆形玻璃返回按钮前景边：四周 360° 均匀 0.85dp 细腻高光描边（左右与上下一致），适配浅色/深色。 */
    public static Drawable circleButtonEdgeForeground(float radiusPx, float density, boolean light) {
        return new PopupEdgeDrawable(radiusPx, density, light, true);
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
        if (host instanceof com.oshare.airdrop.PersonalizationActivity) {
            return ((com.oshare.airdrop.PersonalizationActivity) host).blurRoot();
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
        if (!S.useBlur) {
            GradientDrawable solid = new GradientDrawable();
            solid.setCornerRadius(radiusPx);
            solid.setColor(S.dialogBg);
            solid.setStroke(Math.max(1, Math.round(host.getResources().getDisplayMetrics().density)), S.divider);
            card.setBackground(solid);
            return;
        }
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

    /** 浮窗/圆形按钮前景边：默认上下 0.85dp 高光 + 左右轻微暗边；{@code fullRingHighlight=true} 时四周（含左右）均匀高光描边。 */
    private static final class PopupEdgeDrawable extends Drawable {
        private final float radiusPx;
        private final float density;
        private final boolean light;
        private final boolean fullRingHighlight;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        PopupEdgeDrawable(float radiusPx, float density, boolean light, boolean fullRingHighlight) {
            this.radiusPx = radiusPx;
            this.density = density;
            this.light = light;
            this.fullRingHighlight = fullRingHighlight;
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
            if (fullRingHighlight) {
                int hiMid = light ? 0xCCFFFFFF : 0x66FFFFFF;
                paint.setShader(new LinearGradient(
                        0f, 0f, 0f, h,
                        new int[]{hiTop, hiMid, hiBot},
                        new float[]{0f, 0.5f, 1f},
                        Shader.TileMode.CLAMP));
                canvas.drawRoundRect(rect, r, r, paint);
                paint.setShader(null);
                return;
            }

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

    /**
     * 选项悬浮窗展开动效（全颜色模式统一抛物线轨迹）：
     * 从锚点右缘沿柔和抛物线弧线舒展滑入，同时完成缩放与淡入。
     */
    public static void animateOptionPopupOpen(View target, boolean openUp, float density) {
        if (target == null) {
            return;
        }
        target.animate().cancel();
        final float startX = 14f * density;
        final float startY = (openUp ? 18f : -18f) * density;
        final float arcX = -11f * density;
        final float arcY = (openUp ? -9f : 9f) * density;
        target.setTranslationX(startX);
        target.setTranslationY(startY);
        target.setScaleX(0.84f);
        target.setScaleY(0.84f);
        target.setAlpha(0f);

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(240);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator(1.75f));
        anim.addUpdateListener(a -> {
            float p = (Float) a.getAnimatedValue();
            float f = a.getAnimatedFraction();
            float arc = 4f * f * (1f - f);
            target.setTranslationX(startX * (1f - p) + arcX * arc);
            target.setTranslationY(startY * (1f - p) + arcY * arc);
            float s = 0.84f + 0.16f * p;
            target.setScaleX(s);
            target.setScaleY(s);
            target.setAlpha(Math.min(1f, f / 0.55f));
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                target.setTranslationX(0f);
                target.setTranslationY(0f);
                target.setScaleX(1f);
                target.setScaleY(1f);
                target.setAlpha(1f);
            }
        });
        anim.start();
    }

    /**
     * 选项悬浮窗关闭动效（全颜色模式统一抛物线轨迹）：
     * 沿反向抛物线弧线收拢回锚点，同时缩放并平滑淡出。
     */
    public static void animateOptionPopupClose(
            View target, boolean openUp, float density,
            ValueAnimator.AnimatorUpdateListener extraUpdate, Runnable onEnd) {
        if (target == null) {
            if (onEnd != null) {
                onEnd.run();
            }
            return;
        }
        target.animate().cancel();
        final float startTx = target.getTranslationX();
        final float startTy = target.getTranslationY();
        final float startScale = target.getScaleX();
        final float startAlpha = target.getAlpha();
        final float endX = 14f * density;
        final float endY = (openUp ? 18f : -18f) * density;
        final float arcX = -10f * density;
        final float arcY = (openUp ? -8f : 8f) * density;

        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(190);
        anim.setInterpolator(new android.view.animation.AccelerateInterpolator(1.35f));
        anim.addUpdateListener(a -> {
            float p = (Float) a.getAnimatedValue();
            float f = a.getAnimatedFraction();
            float arc = 4f * f * (1f - f);
            target.setTranslationX(startTx + (endX - startTx) * p + arcX * arc);
            target.setTranslationY(startTy + (endY - startTy) * p + arcY * arc);
            float s = startScale + (0.84f - startScale) * p;
            target.setScaleX(s);
            target.setScaleY(s);
            target.setAlpha(startAlpha * (1f - f));
            if (extraUpdate != null) {
                extraUpdate.onAnimationUpdate(a);
            }
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (onEnd != null) {
                    onEnd.run();
                }
            }
        });
        anim.start();
    }
}
