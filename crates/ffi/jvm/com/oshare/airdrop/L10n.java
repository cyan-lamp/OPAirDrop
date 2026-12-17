package com.oshare.airdrop;

import java.util.Locale;

/**
 * Pure-Java 11-language localization helper shared across Android UI, Xposed hooks
 * ({@code com.android.systemui}), and desktop JVM checks ({@code crates/ffi/jvm}).
 *
 * <p>Supported languages:
 * <ul>
 *   <li>{@link Lang#ZH_CN}: Simplified Chinese ({@code zh-CN}, {@code zh-SG}, {@code zh-Hans}, and
 *       default fallback for any other unsupported locale)</li>
 *   <li>{@link Lang#ZH_HANT}: Traditional Chinese ({@code zh-TW}, {@code zh-HK}, {@code zh-MO},
 *       {@code zh-Hant})</li>
 *   <li>{@link Lang#EN}: English ({@code en})</li>
 *   <li>{@link Lang#JA}: Japanese ({@code ja})</li>
 *   <li>{@link Lang#KO}: Korean ({@code ko})</li>
 *   <li>{@link Lang#ES}: Spanish ({@code es})</li>
 *   <li>{@link Lang#AR}: Arabic ({@code ar})</li>
 *   <li>{@link Lang#FR}: French ({@code fr})</li>
 *   <li>{@link Lang#DE}: German ({@code de})</li>
 *   <li>{@link Lang#RU}: Russian ({@code ru})</li>
 *   <li>{@link Lang#HI}: Hindi ({@code hi})</li>
 * </ul>
 *
 * <p>Zero Android dependencies so desktop {@code StackCheck}/{@code RadioCheck}/{@code SettingsCheck}
 * and pure-JVM JUnit tests compile and run without stubs.
 */
public final class L10n {

    public enum Lang {
        EN,
        ZH_CN,
        ZH_HANT,
        JA,
        KO,
        ES,
        AR,
        FR,
        DE,
        RU,
        HI
    }

    private static volatile Lang overrideLang;
    private static volatile Locale syncedLocale;

    private L10n() {}

    /** Explicitly overrides the active language (primarily for deterministic JVM/unit tests). */
    public static void setOverride(Lang lang) {
        overrideLang = lang;
    }

    /** Clears any test override and returns to locale-driven detection. */
    public static void clearOverride() {
        overrideLang = null;
    }

    /** Records the latest Android Configuration locale (including Android 13+ per-app locales). */
    public static void syncLocale(Locale locale) {
        if (locale != null) {
            syncedLocale = locale;
        }
    }

    /** Resolves a {@link Locale} into one of the five supported {@link Lang} buckets (ZH_CN fallback). */
    public static Lang of(Locale locale) {
        if (locale == null) {
            return Lang.ZH_CN;
        }
        String language = locale.getLanguage();
        if (language == null) {
            return Lang.ZH_CN;
        }
        String lower = language.toLowerCase(Locale.ROOT);
        if ("zh".equals(lower)) {
            String script = locale.getScript();
            if ("Hant".equalsIgnoreCase(script)) {
                return Lang.ZH_HANT;
            }
            if ("Hans".equalsIgnoreCase(script)) {
                return Lang.ZH_CN;
            }
            String country = locale.getCountry();
            if ("TW".equalsIgnoreCase(country)
                    || "HK".equalsIgnoreCase(country)
                    || "MO".equalsIgnoreCase(country)) {
                return Lang.ZH_HANT;
            }
            return Lang.ZH_CN;
        }
        if ("en".equals(lower)) {
            return Lang.EN;
        }
        if ("ja".equals(lower)) {
            return Lang.JA;
        }
        if ("ko".equals(lower)) {
            return Lang.KO;
        }
        if ("es".equals(lower)) {
            return Lang.ES;
        }
        if ("ar".equals(lower)) {
            return Lang.AR;
        }
        if ("fr".equals(lower)) {
            return Lang.FR;
        }
        if ("de".equals(lower)) {
            return Lang.DE;
        }
        if ("ru".equals(lower)) {
            return Lang.RU;
        }
        if ("hi".equals(lower)) {
            return Lang.HI;
        }
        return Lang.ZH_CN;
    }

    /** Returns the currently active language. */
    public static Lang current() {
        Lang forced = overrideLang;
        if (forced != null) {
            return forced;
        }
        Locale synced = syncedLocale;
        if (synced != null) {
            return of(synced);
        }
        return of(Locale.getDefault());
    }

    /** Returns the localized string for the active language. */
    public static String tr(String zhCn, String zhHant, String en, String ja, String ko) {
        return pick(current(), zhCn, zhHant, en, ja, ko);
    }

    /** Returns the localized string for an explicit {@link Locale} (useful inside SystemUI hooks). */
    public static String tr(Locale locale, String zhCn, String zhHant, String en, String ja, String ko) {
        Lang forced = overrideLang;
        return pick(forced != null ? forced : of(locale), zhCn, zhHant, en, ja, ko);
    }

    /** Formats a localized template string using the active language's {@link Locale}. */
    public static String fmt(
            String zhCn, String zhHant, String en, String ja, String ko, Object... args) {
        Lang forced = overrideLang;
        Locale loc = forced != null
                ? localeFor(forced)
                : (syncedLocale != null ? syncedLocale : Locale.getDefault());
        return String.format(loc, tr(zhCn, zhHant, en, ja, ko), args);
    }

    /** Formats a localized template string for an explicit {@link Locale}. */
    public static String fmt(
            Locale locale,
            String zhCn,
            String zhHant,
            String en,
            String ja,
            String ko,
            Object... args) {
        Lang forced = overrideLang;
        Locale loc = forced != null
                ? localeFor(forced)
                : (locale != null ? locale : Locale.getDefault());
        return String.format(loc, tr(locale, zhCn, zhHant, en, ja, ko), args);
    }

    private static Locale localeFor(Lang lang) {
        switch (lang) {
            case ZH_CN:
                return Locale.SIMPLIFIED_CHINESE;
            case ZH_HANT:
                return Locale.TRADITIONAL_CHINESE;
            case JA:
                return Locale.JAPANESE;
            case KO:
                return Locale.KOREAN;
            case ES:
                return Locale.forLanguageTag("es");
            case AR:
                return Locale.forLanguageTag("ar");
            case FR:
                return Locale.FRENCH;
            case DE:
                return Locale.GERMAN;
            case RU:
                return Locale.forLanguageTag("ru");
            case HI:
                return Locale.forLanguageTag("hi");
            case EN:
            default:
                return Locale.ENGLISH;
        }
    }

    private static String pick(
            Lang lang, String zhCn, String zhHant, String en, String ja, String ko) {
        switch (lang) {
            case ZH_CN:
                return zhCn;
            case ZH_HANT:
                return zhHant;
            case JA:
                return ja;
            case KO:
                return ko;
            case ES:
            case AR:
            case FR:
            case DE:
            case RU:
            case HI:
                return L10nExtra.lookup(lang, zhCn, en);
            case EN:
            default:
                return en;
        }
    }
}
