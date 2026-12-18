package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;
import com.oshare.airdrop.Log;

import android.app.Activity;
import android.app.Dialog;
import android.app.LocaleManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.LocaleList;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.Locale;

/**
 * 个性化（颜色模式、界面风格、桌面图标、Material 3 外观项）与应用语言的持久化与生效入口。
 *
 * <p>独立存放在 {@code opairdrop_ui} 的 {@link SharedPreferences} 中，不写入 {@code settings.conf}。
 */
public final class UiPrefs {
    private static final String TAG = "OPAirDrop";
    private static final String PREFS = "opairdrop_ui";

    private static final String KEY_COLOR_MODE = "ui.color_mode";
    private static final String KEY_STYLE = "ui.style";
    private static final String KEY_M3_SEED = "ui.m3.seed";
    private static final String KEY_M3_NAV = "ui.m3.nav";
    private static final String KEY_M3_BLUR = "ui.m3.blur";
    private static final String KEY_M3_COLOR_STYLE = "ui.m3.color_style";
    private static final String KEY_M3_COLOR_SPEC = "ui.m3.color_spec";
    private static final String KEY_LANG = "ui.lang";

    public static final String LANG_SYSTEM = "system";
    public static final String LANG_ZH_CN = "zh-CN";
    public static final String LANG_ZH_TW = "zh-TW";
    public static final String LANG_EN = "en";
    public static final String LANG_JA = "ja";
    public static final String LANG_KO = "ko";
    public static final String LANG_ES = "es";
    public static final String LANG_AR = "ar";
    public static final String LANG_FR = "fr";
    public static final String LANG_DE = "de";
    public static final String LANG_RU = "ru";
    public static final String LANG_HI = "hi";

    public static final String[] LANG_ORDER = {
            LANG_SYSTEM, LANG_ZH_CN, LANG_ZH_TW, LANG_EN, LANG_JA, LANG_KO,
            LANG_ES, LANG_AR, LANG_FR, LANG_DE, LANG_RU, LANG_HI
    };

    // -------------------------------------------------------------- 枚举定义

    public enum ColorMode {
        SYSTEM("system"),
        LIGHT("light"),
        DARK("dark");

        public final String key;

        ColorMode(String key) {
            this.key = key;
        }

        public static ColorMode fromKey(String key) {
            for (ColorMode m : values()) {
                if (m.key.equals(key)) {
                    return m;
                }
            }
            return SYSTEM;
        }

        public String label() {
            switch (this) {
                case LIGHT:
                    return L10n.tr("浅色模式", "淺色模式", "Light", "ライト", "라이트");
                case DARK:
                    return L10n.tr("深色模式", "深色模式", "Dark", "ダーク", "다크");
                case SYSTEM:
                default:
                    return L10n.tr("跟随系统", "跟隨系統", "Follow System", "システムに従う", "시스템 설정 따르기");
            }
        }

        public String optionLabel() {
            if (this == SYSTEM) {
                return L10n.tr(
                        "跟随系统（默认）",
                        "跟隨系統（預設）",
                        "Follow System (Default)",
                        "システムに従う（デフォルト）",
                        "시스템 설정 따르기(기본값)");
            }
            return label();
        }
    }

    public enum M3Seed {
        DYNAMIC("dynamic", 0),
        BLUE("blue", 0xFF2563EB),
        PURPLE("purple", 0xFF6750A4),
        GREEN("green", 0xFF1E7E45),
        TEAL("teal", 0xFF006A6A),
        AMBER("amber", 0xFFB85D00),
        RED("red", 0xFFC53030),
        PINK("pink", 0xFFC0267D);

        public final String key;
        /** 0 表示动态取色（壁纸 Monet）；其余为固定主题种子色。 */
        public final int seedColor;

        M3Seed(String key, int seedColor) {
            this.key = key;
            this.seedColor = seedColor;
        }

        public static M3Seed fromKey(String key) {
            for (M3Seed s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
            return DYNAMIC;
        }

        public String label() {
            switch (this) {
                case BLUE:
                    return L10n.tr("湛蓝", "湛藍", "Blue", "ブルー", "블루");
                case PURPLE:
                    return L10n.tr("靛紫", "靛紫", "Purple", "パープル", "퍼플");
                case GREEN:
                    return L10n.tr("翠绿", "翠綠", "Green", "グリーン", "그린");
                case TEAL:
                    return L10n.tr("碧青", "碧青", "Teal", "ティール", "틸");
                case AMBER:
                    return L10n.tr("琥珀", "琥珀", "Amber", "アンバー", "앰버");
                case RED:
                    return L10n.tr("珊瑚红", "珊瑚紅", "Coral Red", "コーラルレッド", "코랄 레드");
                case PINK:
                    return L10n.tr("樱花粉", "櫻花粉", "Sakura Pink", "サクラピンク", "사쿠라 핑크");
                case DYNAMIC:
                default:
                    return L10n.tr("动态取色", "動態取色", "Dynamic", "ダイナミック", "다이나믹");
            }
        }
    }

    public enum M3NavMode {
        FLOATING("floating"),
        DOCKED("docked");

        public final String key;

        M3NavMode(String key) {
            this.key = key;
        }

        public static M3NavMode fromKey(String key) {
            for (M3NavMode m : values()) {
                if (m.key.equals(key)) {
                    return m;
                }
            }
            return FLOATING;
        }

        public String label() {
            switch (this) {
                case DOCKED:
                    return L10n.tr("固定", "固定", "Docked", "固定", "고정");
                case FLOATING:
                default:
                    return L10n.tr("悬浮", "懸浮", "Floating", "フローティング", "플로팅");
            }
        }

        public String optionLabel() {
            if (this == FLOATING) {
                return L10n.tr(
                        "悬浮（默认）",
                        "懸浮（預設）",
                        "Floating (Default)",
                        "フローティング（デフォルト）",
                        "플로팅(기본값)");
            }
            return label();
        }
    }

    public enum M3ColorStyle {
        TONAL_SPOT("tonal_spot"),
        VIBRANT("vibrant"),
        NEUTRAL("neutral"),
        EXPRESSIVE("expressive"),
        MONOCHROME("monochrome");

        public final String key;

        M3ColorStyle(String key) {
            this.key = key;
        }

        public static M3ColorStyle fromKey(String key) {
            for (M3ColorStyle s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
            return TONAL_SPOT;
        }

        public String label() {
            switch (this) {
                case VIBRANT:
                    return L10n.tr("鲜明活力", "鮮明活力", "Vibrant", "ビビッド", "생동감");
                case NEUTRAL:
                    return L10n.tr("中性克制", "中性克制", "Neutral", "ニュートラル", "뉴트럴");
                case EXPRESSIVE:
                    return L10n.tr("表现力", "表現力", "Expressive", "エクスプレッシブ", "표현력");
                case MONOCHROME:
                    return L10n.tr("单色极简", "單色極簡", "Monochrome", "モノクロ", "모노크롬");
                case TONAL_SPOT:
                default:
                    return L10n.tr("色调点缀", "色調點綴", "Tonal Spot", "トーナルスポット", "토널 스팟");
            }
        }
    }

    public enum M3ColorSpec {
        SPEC_2025("2025"),
        SPEC_2021("2021"),
        HIGH_CONTRAST("high_contrast");

        public final String key;

        M3ColorSpec(String key) {
            this.key = key;
        }

        public static M3ColorSpec fromKey(String key) {
            for (M3ColorSpec s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
            return SPEC_2025;
        }

        public String label() {
            switch (this) {
                case SPEC_2021:
                    return L10n.tr("2021 标准", "2021 標準", "2021 Standard", "2021 標準", "2021 표준");
                case HIGH_CONTRAST:
                    return L10n.tr("高对比度", "高對比度", "High Contrast", "ハイコントラスト", "고대비");
                case SPEC_2025:
                default:
                    return L10n.tr("2025 表现力", "2025 表現力", "2025 Expressive", "2025 エクスプレッシブ", "2025 익스프레시브");
            }
        }
    }

    private UiPrefs() {}

    /** 截取当前根视图的快照，用于切换语言/主题时的平滑淡出过渡，避免 recreate 黑闪。 */
    public static Bitmap captureSnapshot(View root) {
        if (root == null || root.getWidth() <= 0 || root.getHeight() <= 0) {
            return null;
        }
        try {
            Bitmap bmp = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            root.draw(canvas);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 在新构建的根容器顶部叠放旧画面快照并平滑淡出（220ms），零黑闪切换。 */
    public static void playCrossFade(FrameLayout newRoot, Bitmap snapshot) {
        if (newRoot == null) {
            if (snapshot != null && !snapshot.isRecycled()) {
                snapshot.recycle();
            }
            return;
        }
        if (snapshot == null || snapshot.isRecycled()) {
            newRoot.setAlpha(0.82f);
            newRoot.animate()
                    .alpha(1f)
                    .setDuration(180)
                    .setInterpolator(new DecelerateInterpolator(1.5f))
                    .start();
            return;
        }
        ImageView overlay = new ImageView(newRoot.getContext());
        overlay.setImageBitmap(snapshot);
        overlay.setScaleType(ImageView.ScaleType.FIT_XY);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        overlay.setElevation(1000f);
        newRoot.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        overlay.post(() -> overlay.animate()
                .alpha(0f)
                .setDuration(220)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .withEndAction(() -> {
                    newRoot.removeView(overlay);
                    overlay.setImageDrawable(null);
                    if (!snapshot.isRecycled()) {
                        snapshot.recycle();
                    }
                })
                .start());
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // -------------------------------------------------------------- 视觉状态快照（用于返回主界面自动同步重建）

    public static String visualSignature(Context context) {
        return colorMode(context).key + "|"
                + style(context).key + "|"
                + m3Seed(context).key + "|"
                + navMode(context).key + "|"
                + globalBlur(context) + "|"
                + m3ColorStyle(context).key + "|"
                + m3ColorSpec(context).key + "|"
                + languageTag(context) + "|"
                + isForceRtlEnabled(context);
    }

    /** 读取系统开发者选项「强制使用从右到左的布局方向」（Settings.Global.DEVELOPMENT_FORCE_RTL）。 */
    public static boolean isForceRtlEnabled(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return Settings.Global.getInt(
                    context.getContentResolver(),
                    "force_rtl_layout_all_locales",
                    0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 布局方向仅跟随系统「强制使用从右到左的布局方向」，不随单个语言（如阿拉伯语）自动镜像。
     */
    public static void applyLayoutDirection(Activity activity) {
        if (activity == null || activity.getWindow() == null) {
            return;
        }
        int dir = isForceRtlEnabled(activity)
                ? View.LAYOUT_DIRECTION_RTL
                : View.LAYOUT_DIRECTION_LTR;
        activity.getWindow().getDecorView().setLayoutDirection(dir);
    }

    public static void applyLayoutDirection(Dialog dialog, Context context) {
        if (dialog == null || dialog.getWindow() == null) {
            return;
        }
        int dir = isForceRtlEnabled(context)
                ? View.LAYOUT_DIRECTION_RTL
                : View.LAYOUT_DIRECTION_LTR;
        dialog.getWindow().getDecorView().setLayoutDirection(dir);
    }

    // -------------------------------------------------------------- 颜色模式

    public static ColorMode colorMode(Context context) {
        if (context == null) {
            return ColorMode.SYSTEM;
        }
        return ColorMode.fromKey(prefs(context).getString(KEY_COLOR_MODE, ColorMode.SYSTEM.key));
    }

    public static void setColorMode(Context context, ColorMode mode) {
        ColorMode target = mode != null ? mode : ColorMode.SYSTEM;
        prefs(context).edit().putString(KEY_COLOR_MODE, target.key).apply();
    }

    /** 结合「颜色模式」设置与系统当前夜间模式，解析页面是否应以浅色呈现。 */
    public static boolean isLightMode(Context context) {
        ColorMode mode = colorMode(context);
        if (mode == ColorMode.LIGHT) {
            return true;
        }
        if (mode == ColorMode.DARK) {
            return false;
        }
        int uiMode = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return uiMode != Configuration.UI_MODE_NIGHT_YES;
    }

    /** 同步窗口底色与状态栏/导航栏前景深浅色，避免手动覆盖颜色模式后系统栏图标看不清。 */
    public static void applySystemBars(Activity activity, Scheme scheme) {
        if (activity == null || scheme == null) {
            return;
        }
        Window window = activity.getWindow();
        if (window == null) {
            return;
        }
        window.getDecorView().setBackgroundColor(scheme.bg);
        WindowInsetsController controller = window.getInsetsController();
        if (controller != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(scheme.light ? mask : 0, mask);
        }
    }

    // -------------------------------------------------------------- 界面风格

    public static UiStyle style(Context context) {
        if (context == null) {
            return UiStyle.LIQUID;
        }
        return UiStyle.fromKey(prefs(context).getString(KEY_STYLE, UiStyle.LIQUID.key));
    }

    public static void setStyle(Context context, UiStyle style) {
        UiStyle target = style != null ? style : UiStyle.LIQUID;
        prefs(context).edit().putString(KEY_STYLE, target.key).apply();
    }

    // -------------------------------------------------------------- Material 3 专属定制项

    public static M3Seed m3Seed(Context context) {
        if (context == null) {
            return M3Seed.DYNAMIC;
        }
        return M3Seed.fromKey(prefs(context).getString(KEY_M3_SEED, M3Seed.DYNAMIC.key));
    }

    public static void setM3Seed(Context context, M3Seed seed) {
        M3Seed target = seed != null ? seed : M3Seed.DYNAMIC;
        prefs(context).edit().putString(KEY_M3_SEED, target.key).apply();
    }

    public static M3NavMode navMode(Context context, UiStyle style) {
        if (context == null) {
            return M3NavMode.FLOATING;
        }
        SharedPreferences p = prefs(context);
        if (p.contains(KEY_M3_NAV)) {
            return M3NavMode.fromKey(p.getString(KEY_M3_NAV, M3NavMode.FLOATING.key));
        }
        return M3NavMode.FLOATING;
    }

    public static M3NavMode navMode(Context context) {
        return navMode(context, style(context));
    }

    public static M3NavMode m3NavMode(Context context) {
        return navMode(context);
    }

    public static void setM3NavMode(Context context, M3NavMode mode) {
        M3NavMode target = mode != null ? mode : M3NavMode.FLOATING;
        prefs(context).edit().putString(KEY_M3_NAV, target.key).apply();
    }

    public static boolean globalBlur(Context context, UiStyle style) {
        if (context == null) {
            return true;
        }
        SharedPreferences p = prefs(context);
        if (p.contains(KEY_M3_BLUR)) {
            return p.getBoolean(KEY_M3_BLUR, true);
        }
        return true;
    }

    public static boolean globalBlur(Context context) {
        return globalBlur(context, style(context));
    }

    public static boolean m3GlobalBlur(Context context) {
        return globalBlur(context);
    }

    public static void setM3GlobalBlur(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_M3_BLUR, enabled).apply();
    }

    public static M3ColorStyle m3ColorStyle(Context context) {
        if (context == null) {
            return M3ColorStyle.TONAL_SPOT;
        }
        return M3ColorStyle.fromKey(prefs(context).getString(KEY_M3_COLOR_STYLE, M3ColorStyle.TONAL_SPOT.key));
    }

    public static void setM3ColorStyle(Context context, M3ColorStyle style) {
        M3ColorStyle target = style != null ? style : M3ColorStyle.TONAL_SPOT;
        prefs(context).edit().putString(KEY_M3_COLOR_STYLE, target.key).apply();
    }

    public static M3ColorSpec m3ColorSpec(Context context) {
        if (context == null) {
            return M3ColorSpec.SPEC_2025;
        }
        return M3ColorSpec.fromKey(prefs(context).getString(KEY_M3_COLOR_SPEC, M3ColorSpec.SPEC_2025.key));
    }

    public static void setM3ColorSpec(Context context, M3ColorSpec spec) {
        M3ColorSpec target = spec != null ? spec : M3ColorSpec.SPEC_2025;
        prefs(context).edit().putString(KEY_M3_COLOR_SPEC, target.key).apply();
    }

    // -------------------------------------------------------------- 语言（默认跟随系统，中文兜底）

    public static String languageTag(Context context) {
        if (context == null) {
            return LANG_SYSTEM;
        }
        try {
            LocaleManager lm = context.getSystemService(LocaleManager.class);
            if (lm != null) {
                LocaleList list = lm.getApplicationLocales();
                if (list == null || list.isEmpty()) {
                    return LANG_SYSTEM;
                }
                return normalizeLangTag(list.get(0));
            }
        } catch (Throwable ignored) {
        }
        return prefs(context).getString(KEY_LANG, LANG_SYSTEM);
    }

    public static void setLanguage(Context context, String langTag) {
        String normalized = normalizeOption(langTag);
        prefs(context).edit().putString(KEY_LANG, normalized).apply();
        try {
            LocaleManager lm = context.getSystemService(LocaleManager.class);
            if (lm != null) {
                if (LANG_SYSTEM.equals(normalized)) {
                    lm.setApplicationLocales(LocaleList.getEmptyLocaleList());
                } else {
                    lm.setApplicationLocales(LocaleList.forLanguageTags(normalized));
                }
            }
        } catch (Throwable err) {
            Log.w(TAG, "setApplicationLocales failed: " + err);
        }
        if (LANG_SYSTEM.equals(normalized)) {
            syncSystemLocale(context);
        } else {
            L10n.syncLocale(Locale.forLanguageTag(normalized));
        }
    }

    public static void syncSystemLocale(Context context) {
        if (context == null) {
            return;
        }
        try {
            LocaleManager lm = context.getSystemService(LocaleManager.class);
            if (lm != null) {
                LocaleList appLocales = lm.getApplicationLocales();
                if (appLocales != null && !appLocales.isEmpty()) {
                    L10n.syncLocale(appLocales.get(0));
                    return;
                }
                LocaleList sysLocales = lm.getSystemLocales();
                if (sysLocales != null && !sysLocales.isEmpty()) {
                    L10n.syncLocale(sysLocales.get(0));
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
        Configuration cfg = context.getResources() != null
                ? context.getResources().getConfiguration() : null;
        if (cfg != null) {
            LocaleList locales = cfg.getLocales();
            if (locales != null && !locales.isEmpty()) {
                L10n.syncLocale(locales.get(0));
                return;
            }
        }
        L10n.syncLocale(Locale.getDefault());
    }

    public static String languageLabel(String langTag) {
        switch (normalizeOption(langTag)) {
            case LANG_ZH_CN:
                return "简体中文";
            case LANG_ZH_TW:
                return "繁體中文";
            case LANG_EN:
                return "English";
            case LANG_JA:
                return "日本語";
            case LANG_KO:
                return "한국어";
            case LANG_ES:
                return "Español";
            case LANG_AR:
                return "العربية";
            case LANG_FR:
                return "Français";
            case LANG_DE:
                return "Deutsch";
            case LANG_RU:
                return "Русский";
            case LANG_HI:
                return "हिन्दी";
            case LANG_SYSTEM:
            default:
                return L10n.tr("跟随系统", "跟隨系統", "Follow System", "システムに従う", "시스템 설정 따르기");
        }
    }

    private static String normalizeOption(String tag) {
        if (tag == null || tag.isEmpty() || LANG_SYSTEM.equals(tag)) {
            return LANG_SYSTEM;
        }
        for (String opt : LANG_ORDER) {
            if (opt.equalsIgnoreCase(tag)) {
                return opt;
            }
        }
        return normalizeLangTag(Locale.forLanguageTag(tag));
    }

    private static String normalizeLangTag(Locale locale) {
        switch (L10n.of(locale)) {
            case ZH_HANT:
                return LANG_ZH_TW;
            case EN:
                return LANG_EN;
            case JA:
                return LANG_JA;
            case KO:
                return LANG_KO;
            case ES:
                return LANG_ES;
            case AR:
                return LANG_AR;
            case FR:
                return LANG_FR;
            case DE:
                return LANG_DE;
            case RU:
                return LANG_RU;
            case HI:
                return LANG_HI;
            case ZH_CN:
            default:
                return LANG_ZH_CN;
        }
    }
}
