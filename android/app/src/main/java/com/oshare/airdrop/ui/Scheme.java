package com.oshare.airdrop.ui;

import android.content.Context;
import android.graphics.Color;

/**
 * 一套完整的视觉配色与几何参数表（支持「璃光」「COUI」「Material 3」三套风格 × 深浅色，
 * 以及 Material 3 主题色、底栏模式、全局模糊、色彩风格、色彩标准定制）。
 */
public final class Scheme {
    public static final float[] CORNERS_TOP = {22, 22, 0, 0};
    public static final float[] CORNERS_BOTTOM = {0, 0, 22, 22};
    public static final float[] CORNERS_ALL = {22, 22, 22, 22};

    public static final Scheme LIGHT = new Scheme(
            UiStyle.LIQUID, true, 22f, true, false,
            0xFFF0F1F3, 0xFFFFFFFF, 0xFFF1F3F6, 0xFFECECEC, 0xB3F0F1F3,
            0xFF2563EB, 0xFF1D4ED8, 0xFFFFFFFF, 0xFF17181A, 0xFF5F6368,
            0xFF16A34A, 0xFFDC2626, 0xFFD97706, 0xFF9E9E9E,
            0x14000000, 0xFF3B82F6, 0xFF1E40AF, 0x382563EB, 0xDDF0F1F3,
            0x14000000, 0xFFD5D9DF, 0xFFFFFFFF,
            0, 0xFF2563EB, 0xFF9E9E9E, 0xFFF0F1F3, 0xFFF0F1F3, 0xFFFFFFFF);

    public static final Scheme DARK = new Scheme(
            UiStyle.LIQUID, false, 22f, true, false,
            0xFF1F1F1F, 0xFF303030, 0xFF3A3A3A, 0xFF3A3A3A, 0x991F1F1F,
            0xFF398FFE, 0xFF1D4ED8, 0xFFFFFFFF, 0xFFF5F5F5, 0xFF9E9E9E,
            0xFF22C55E, 0xFFEF4444, 0xFFF59E0B, 0xFF8A8A8A,
            0x1FFFFFFF, 0xFF2563EB, 0xFF1D4ED8, 0x403B82F6, 0xD91F1F1F,
            0x1AFFFFFF, 0xFF4A4C50, 0xFFEDEDED,
            0, 0xFF398FFE, 0xFF8A8A8A, 0xFF1F1F1F, 0xFF1F1F1F, 0xFF2C2C2E);

    /** COUI 浅色：ColorOS 柔灰底 #F1F2F3 + 纯白 16dp 卡片 #FFFFFF + 海蓝主色 #0066FF。 */
    public static final Scheme COUI_LIGHT = new Scheme(
            UiStyle.COUI, true, 16f, false, false,
            0xFFF1F2F3, 0xFFFFFFFF, 0xFFF0F2F5, 0xFFEBEEF2, 0xFFFFFFFF,
            0xFF0066FF, 0xFF0052CC, 0xFFFFFFFF, 0xFF1A1A1A, 0xFF7F7F7F,
            0xFF12B76A, 0xFFE53935, 0xFFF59E0B, 0xFFA6A6A6,
            0x0F000000, 0xFF2E86FF, 0xFF0052CC, 0x260066FF, 0xFFF1F2F3,
            0x10000000, 0xFFDCDEE3, 0xFFFFFFFF,
            0, 0xFF0066FF, 0xFFC5C8CE, 0xFFF1F2F3, 0xFFFFFFFF, 0xFFFFFFFF);

    /** COUI 深色：ColorOS OLED 纯黑底 #000000 + 深灰 16dp 卡片 #1A1A1A + 亮海蓝 #3A8BFF。 */
    public static final Scheme COUI_DARK = new Scheme(
            UiStyle.COUI, false, 16f, false, false,
            0xFF000000, 0xFF1A1A1A, 0xFF2C2C2E, 0xFF2C2C2E, 0xFF121214,
            0xFF3A8BFF, 0xFF2563EB, 0xFFFFFFFF, 0xFFF2F2F7, 0xFF8E8E93,
            0xFF22C55E, 0xFFFF453A, 0xFFFF9F0A, 0xFF7C7C80,
            0x1AFFFFFF, 0xFF3A8BFF, 0xFF1D4ED8, 0x333A8BFF, 0xFF000000,
            0x1AFFFFFF, 0xFF3A3A3C, 0xFFFFFFFF,
            0, 0xFF3A8BFF, 0xFF5A5A5E, 0xFF000000, 0xFF121214, 0xFF242426);

    public static Scheme of(boolean light) {
        return light ? LIGHT : DARK;
    }

    public static Scheme of(Context context) {
        return of(context, UiPrefs.isLightMode(context));
    }

    public static Scheme of(Context context, boolean light) {
        return of(context, UiPrefs.style(context), light);
    }

    public static Scheme of(Context context, UiStyle style, boolean light) {
        UiStyle s = style != null ? style : UiStyle.LIQUID;
        boolean blur = UiPrefs.globalBlur(context, s);
        boolean floatingNav = UiPrefs.navMode(context, s) == UiPrefs.M3NavMode.FLOATING;
        switch (s) {
            case COUI:
                return coui(light, blur, floatingNav);
            case MATERIAL3:
                return material3(context, light, blur, floatingNav);
            case LIQUID:
            default:
                return liquid(light, blur, floatingNav);
        }
    }

    private static Scheme liquid(boolean light, boolean blur, boolean floatingNav) {
        if (light) {
            return new Scheme(
                    UiStyle.LIQUID, true, 22f, blur, floatingNav,
                    0xFFF0F1F3, 0xFFFFFFFF, 0xFFF1F3F6, 0xFFECECEC,
                    blur ? 0xB3F0F1F3 : 0xFFFFFFFF,
                    0xFF2563EB, 0xFF1D4ED8, 0xFFFFFFFF, 0xFF17181A, 0xFF5F6368,
                    0xFF16A34A, 0xFFDC2626, 0xFFD97706, 0xFF9E9E9E,
                    0x14000000, 0xFF3B82F6, 0xFF1E40AF, 0x382563EB, 0xDDF0F1F3,
                    0x14000000, 0xFFD5D9DF, 0xFFFFFFFF,
                    0, 0xFF2563EB, 0xFF9E9E9E,
                    0xFFF0F1F3, blur ? 0xFFF0F1F3 : 0xFFFFFFFF, 0xFFFFFFFF);
        }
        return new Scheme(
                UiStyle.LIQUID, false, 22f, blur, floatingNav,
                0xFF1F1F1F, 0xFF303030, 0xFF3A3A3A, 0xFF3A3A3A,
                blur ? 0x991F1F1F : 0xFF2A2A2D,
                0xFF398FFE, 0xFF1D4ED8, 0xFFFFFFFF, 0xFFF5F5F5, 0xFF9E9E9E,
                0xFF22C55E, 0xFFEF4444, 0xFFF59E0B, 0xFF8A8A8A,
                0x1FFFFFFF, 0xFF2563EB, 0xFF1D4ED8, 0x403B82F6, 0xD91F1F1F,
                0x1AFFFFFF, 0xFF4A4C50, 0xFFEDEDED,
                0, 0xFF398FFE, 0xFF8A8A8A,
                0xFF1F1F1F, blur ? 0xFF1F1F1F : 0xFF2A2A2D, 0xFF2C2C2E);
    }

    /**
     * COUI：正文底浅色 #F1F2F3 / 深色 #000000，卡片（每一行的底）浅色 #FFFFFF / 深色 #1A1A1A。
     * 顶栏静止时与正文底同色（滚动后再过渡到 {@code barScrolledBg}），遮罩色也跟着正文底走。
     */
    private static Scheme coui(boolean light, boolean blur, boolean floatingNav) {
        if (light) {
            return new Scheme(
                    UiStyle.COUI, true, 16f, blur, floatingNav,
                    0xFFF1F2F3, 0xFFFFFFFF, 0xFFF0F2F5, 0xFFEBEEF2,
                    blur ? 0xB8FFFFFF : 0xFFFFFFFF,
                    0xFF0066FF, 0xFF0052CC, 0xFFFFFFFF, 0xFF1A1A1A, 0xFF7F7F7F,
                    0xFF12B76A, 0xFFE53935, 0xFFF59E0B, 0xFFA6A6A6,
                    0x0F000000, 0xFF2E86FF, 0xFF0052CC, 0x260066FF, 0xFFF1F2F3,
                    0x10000000, 0xFFDCDEE3, 0xFFFFFFFF,
                    0, 0xFF0066FF, 0xFFC5C8CE,
                    blur ? 0xB8F1F2F3 : 0xFFF1F2F3,
                    blur ? 0xCCFFFFFF : 0xFFFFFFFF,
                    0xFFFFFFFF);
        }
        return new Scheme(
                UiStyle.COUI, false, 16f, blur, floatingNav,
                0xFF000000, 0xFF1A1A1A, 0xFF2C2C2E, 0xFF2C2C2E,
                blur ? 0xB8121214 : 0xFF121214,
                0xFF3A8BFF, 0xFF2563EB, 0xFFFFFFFF, 0xFFF2F2F7, 0xFF8E8E93,
                0xFF22C55E, 0xFFFF453A, 0xFFFF9F0A, 0xFF7C7C80,
                0x1AFFFFFF, 0xFF3A8BFF, 0xFF1D4ED8, 0x333A8BFF, 0xFF000000,
                0x1AFFFFFF, 0xFF3A3A3C, 0xFFFFFFFF,
                0, 0xFF3A8BFF, 0xFF5A5A5E,
                blur ? 0xB8000000 : 0xFF000000,
                blur ? 0xCC121214 : 0xFF121214,
                0xFF242426);
    }

    /**
     * Material 3 调色板生成器：结合主题种子色（动态壁纸 Monet 或手动色板）、色彩风格
     * （色调点缀 / 鲜明活力 / 中性克制 / 表现力 / 单色极简）、色彩标准（2025 表现力 / 2021 标准 / 高对比度）
     * 与全局模糊开关实时生成整套色调表面。
     */
    private static Scheme material3(Context context, boolean light, boolean blur, boolean floatingNav) {
        UiPrefs.M3Seed seedChoice = UiPrefs.m3Seed(context);
        UiPrefs.M3ColorStyle colorStyle = UiPrefs.m3ColorStyle(context);
        UiPrefs.M3ColorSpec colorSpec = UiPrefs.m3ColorSpec(context);

        int seedRgb = seedChoice == UiPrefs.M3Seed.DYNAMIC
                ? sysColor(context, android.R.color.system_accent1_500, 0xFF3959B5)
                : seedChoice.seedColor;

        float[] hsv = new float[3];
        Color.colorToHSV(seedRgb, hsv);
        float baseHue = hsv[0];
        float baseSat = Math.max(0.28f, hsv[1]);

        // 按色彩风格调整主色/次色饱和度、色相偏移与表面染色浓度
        float priSatMult = 1.0f;
        float secHueShift = 0f;
        float secSatMult = 0.45f;
        float surfaceTintStrength = 0.08f;

        switch (colorStyle) {
            case VIBRANT:
                priSatMult = 1.25f;
                secHueShift = 18f;
                secSatMult = 0.65f;
                surfaceTintStrength = 0.12f;
                break;
            case NEUTRAL:
                priSatMult = 0.42f;
                secHueShift = 0f;
                secSatMult = 0.25f;
                surfaceTintStrength = 0.04f;
                break;
            case EXPRESSIVE:
                priSatMult = 1.15f;
                secHueShift = 60f;
                secSatMult = 0.72f;
                surfaceTintStrength = 0.14f;
                break;
            case MONOCHROME:
                priSatMult = 0f;
                secHueShift = 0f;
                secSatMult = 0f;
                surfaceTintStrength = 0f;
                break;
            case TONAL_SPOT:
            default:
                break;
        }

        // 按色彩标准（2025 表现力 / 2021 标准 / 高对比度）调整层次与对比度
        float specSatBoost = 1.0f;
        float surfaceStep = 1.0f;
        boolean highContrast = colorSpec == UiPrefs.M3ColorSpec.HIGH_CONTRAST;
        if (colorSpec == UiPrefs.M3ColorSpec.SPEC_2025) {
            specSatBoost = 1.10f;
            surfaceStep = 1.20f;
        } else if (colorSpec == UiPrefs.M3ColorSpec.SPEC_2021) {
            specSatBoost = 0.92f;
            surfaceStep = 0.85f;
        } else if (highContrast) {
            specSatBoost = 1.18f;
            surfaceStep = 1.35f;
        }

        float pSat = clamp01(baseSat * priSatMult * specSatBoost);
        float sHue = (baseHue + secHueShift + 360f) % 360f;
        float sSat = clamp01(baseSat * secSatMult * specSatBoost);
        float nSat = clamp01(surfaceTintStrength * (colorStyle == UiPrefs.M3ColorStyle.MONOCHROME ? 0f : 1f));

        if (light) {
            int surface = toneColor(baseHue, nSat * 0.55f, highContrast ? 0.99f : 0.975f);
            int surfaceContainer = toneColor(baseHue, nSat * 1.15f, clamp(0.945f - 0.014f * surfaceStep, 0.89f, 0.96f));
            int surfaceContainerHigh = toneColor(baseHue, nSat * 1.35f, clamp(0.915f - 0.018f * surfaceStep, 0.85f, 0.94f));
            int primary = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? (highContrast ? 0xFF000000 : 0xFF1F1F1F)
                    : toneColor(baseHue, pSat, highContrast ? 0.34f : 0.48f);
            int primaryDark = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFF000000
                    : toneColor(baseHue, pSat, 0.36f);
            int secondaryContainer = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFFE2E2E2
                    : toneColor(sHue, clamp01(sSat * 0.55f + 0.14f), highContrast ? 0.84f : 0.90f);
            int onSecondaryContainer = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFF111111
                    : toneColor(sHue, clamp01(sSat * 0.85f), highContrast ? 0.12f : 0.22f);
            int onSurface = highContrast ? 0xFF000000 : toneColor(baseHue, nSat * 0.4f, 0.11f);
            int onSurfaceVar = highContrast ? 0xFF2B2D33 : toneColor(baseHue, nSat * 0.6f, 0.34f);
            int outline = highContrast ? 0xFF45474F : toneColor(baseHue, nSat * 0.7f, 0.49f);
            int divider = (outline & 0x00FFFFFF) | (highContrast ? 0x52000000 : 0x2E000000);
            int ripple = (primary & 0x00FFFFFF) | 0x1A000000;
            int navSurface = blur ? ((surfaceContainer & 0x00FFFFFF) | 0xA8000000) : surfaceContainer;
            int barBg = blur ? ((surface & 0x00FFFFFF) | 0xB8000000) : surface;
            int barScrolled = blur ? ((surfaceContainer & 0x00FFFFFF) | 0xCC000000) : surfaceContainer;

            return new Scheme(
                    UiStyle.MATERIAL3, true, 20f, blur, floatingNav,
                    surface, surfaceContainer, secondaryContainer, surfaceContainerHigh, navSurface,
                    primary, primaryDark, 0xFFFFFFFF, onSurface, onSurfaceVar,
                    0xFF146C2E, 0xFFB3261E, 0xFFC26401, outline,
                    divider, primary, primaryDark, (primary & 0x00FFFFFF) | 0x28000000, surface,
                    ripple, surfaceContainerHigh, outline,
                    secondaryContainer, onSecondaryContainer, outline, barBg, barScrolled, surfaceContainerHigh);
        } else {
            int surface = toneColor(baseHue, nSat * 0.55f, highContrast ? 0.05f : 0.085f);
            int surfaceContainer = toneColor(baseHue, nSat * 1.10f, clamp(0.135f + 0.015f * surfaceStep, 0.11f, 0.19f));
            int surfaceContainerHigh = toneColor(baseHue, nSat * 1.30f, clamp(0.18f + 0.02f * surfaceStep, 0.15f, 0.25f));
            int primary = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? (highContrast ? 0xFFFFFFFF : 0xFFE5E5E5)
                    : toneColor(baseHue, clamp01(pSat * 0.72f + 0.10f), highContrast ? 0.90f : 0.80f);
            int primaryDark = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFFC8C8C8
                    : toneColor(baseHue, clamp01(pSat * 0.80f), 0.68f);
            int onPrimary = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFF111111
                    : toneColor(baseHue, clamp01(pSat * 0.90f), 0.18f);
            int secondaryContainer = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFF3B3B3D
                    : toneColor(sHue, clamp01(sSat * 0.65f + 0.14f), highContrast ? 0.34f : 0.28f);
            int onSecondaryContainer = colorStyle == UiPrefs.M3ColorStyle.MONOCHROME
                    ? 0xFFF5F5F5
                    : toneColor(sHue, clamp01(sSat * 0.55f + 0.10f), 0.90f);
            int onSurface = highContrast ? 0xFFFFFFFF : toneColor(baseHue, nSat * 0.3f, 0.92f);
            int onSurfaceVar = highContrast ? 0xFFDCDDE4 : toneColor(baseHue, nSat * 0.5f, 0.76f);
            int outline = highContrast ? 0xFFB8BAC4 : toneColor(baseHue, nSat * 0.6f, 0.58f);
            int divider = (outline & 0x00FFFFFF) | (highContrast ? 0x59000000 : 0x33000000);
            int ripple = (primary & 0x00FFFFFF) | 0x24000000;
            int navSurface = blur ? ((surfaceContainer & 0x00FFFFFF) | 0x9E000000) : surfaceContainer;
            int barBg = blur ? ((surface & 0x00FFFFFF) | 0xA6000000) : surface;
            int barScrolled = blur ? ((surfaceContainer & 0x00FFFFFF) | 0xC4000000) : surfaceContainer;

            return new Scheme(
                    UiStyle.MATERIAL3, false, 20f, blur, floatingNav,
                    surface, surfaceContainer, secondaryContainer, surfaceContainerHigh, navSurface,
                    primary, primaryDark, onPrimary, onSurface, onSurfaceVar,
                    0xFF6DD58C, 0xFFF2B8B5, 0xFFF6BD60, outline,
                    divider, primary, primaryDark, (primary & 0x00FFFFFF) | 0x33000000, surface,
                    ripple, toneColor(baseHue, nSat, 0.26f), outline,
                    secondaryContainer, onSecondaryContainer, outline, barBg, barScrolled, surfaceContainerHigh);
        }
    }

    /** 将 HSL (hue 0..360, sat 0..1, lightness 0..1) 转为 ARGB 颜色。 */
    private static int toneColor(float hue, float sat, float lightness) {
        float c = (1f - Math.abs(2f * lightness - 1f)) * sat;
        float x = c * (1f - Math.abs((hue / 60f) % 2f - 1f));
        float m = lightness - c / 2f;
        float r = 0, g = 0, b = 0;
        if (hue < 60f) {
            r = c; g = x; b = 0;
        } else if (hue < 120f) {
            r = x; g = c; b = 0;
        } else if (hue < 180f) {
            r = 0; g = c; b = x;
        } else if (hue < 240f) {
            r = 0; g = x; b = c;
        } else if (hue < 300f) {
            r = x; g = 0; b = c;
        } else {
            r = c; g = 0; b = x;
        }
        int ri = Math.round(clamp01(r + m) * 255f);
        int gi = Math.round(clamp01(g + m) * 255f);
        int bi = Math.round(clamp01(b + m) * 255f);
        return (0xFF << 24) | (ri << 16) | (gi << 8) | bi;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int sysColor(Context context, int resId, int fallback) {
        if (context == null) {
            return fallback;
        }
        try {
            return context.getColor(resId);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** 当前风格。 */
    public final UiStyle style;
    /** 当前是不是浅色。 */
    public final boolean light;
    /** 卡片圆角（dp）：璃光 22、COUI 16、Material 3 20。 */
    public final float cardRadiusDp;
    /** 是否启用全局毛玻璃模糊（璃光恒开；COUI 恒关；Material 3 由「全局模糊」开关控制）。 */
    public final boolean useBlur;
    /** Material 3 悬浮底栏模式（true = 悬浮胶囊底栏，false = 固定底栏）。 */
    public final boolean floatingNav;

    public final int bg;
    public final int card;
    public final int cardHi;
    public final int rowPress;
    public final int navTint;
    public final int accent;
    public final int accentD;
    public final int onAccent;
    public final int text;
    public final int textDim;
    public final int green;
    public final int red;
    public final int orange;
    public final int gray;
    public final int divider;
    public final int heroStart;
    public final int heroEnd;
    public final int glow;
    public final int veil;
    public final int ripple;
    public final int trackOff;
    public final int thumb;
    public final int navIndicator;
    public final int navIndicatorFg;
    public final int outline;
    public final int barBg;
    public final int barScrolledBg;
    public final int dialogBg;

    private Scheme(UiStyle style, boolean light, float cardRadiusDp, boolean useBlur, boolean floatingNav,
                   int bg, int card, int cardHi, int rowPress, int navTint,
                   int accent, int accentD, int onAccent, int text, int textDim,
                   int green, int red, int orange, int gray,
                   int divider, int heroStart, int heroEnd, int glow,
                   int veil, int ripple, int trackOff, int thumb,
                   int navIndicator, int navIndicatorFg, int outline,
                   int barBg, int barScrolledBg, int dialogBg) {
        this.style = style;
        this.light = light;
        this.cardRadiusDp = cardRadiusDp;
        this.useBlur = useBlur;
        this.floatingNav = floatingNav;
        this.bg = bg;
        this.card = card;
        this.cardHi = cardHi;
        this.rowPress = rowPress;
        this.navTint = navTint;
        this.accent = accent;
        this.accentD = accentD;
        this.onAccent = onAccent;
        this.text = text;
        this.textDim = textDim;
        this.green = green;
        this.red = red;
        this.orange = orange;
        this.gray = gray;
        this.divider = divider;
        this.heroStart = heroStart;
        this.heroEnd = heroEnd;
        this.glow = glow;
        this.veil = veil;
        this.ripple = ripple;
        this.trackOff = trackOff;
        this.thumb = thumb;
        this.navIndicator = navIndicator;
        this.navIndicatorFg = navIndicatorFg;
        this.outline = outline;
        this.barBg = barBg;
        this.barScrolledBg = barScrolledBg;
        this.dialogBg = dialogBg;
    }

    public boolean isLiquid() {
        return style == UiStyle.LIQUID;
    }

    public boolean isCoui() {
        return style == UiStyle.COUI;
    }

    public boolean isMaterial3() {
        return style == UiStyle.MATERIAL3;
    }

    public float[] cornersTop() {
        return new float[] {cardRadiusDp, cardRadiusDp, 0f, 0f};
    }

    public float[] cornersBottom() {
        return new float[] {0f, 0f, cardRadiusDp, cardRadiusDp};
    }

    public float[] cornersAll() {
        return new float[] {cardRadiusDp, cardRadiusDp, cardRadiusDp, cardRadiusDp};
    }

    public int forState(boolean fine, boolean unknown) {
        return unknown ? gray : fine ? green : red;
    }
}
