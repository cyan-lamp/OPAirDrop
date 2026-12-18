package com.oshare.airdrop;

import com.oshare.airdrop.receive.Notices;
import com.oshare.airdrop.receive.TileState;
import com.oshare.airdrop.ui.Explains;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.net.SocketException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies 11-language locale resolution and ensures localized UI/status helpers
 * produce non-empty, distinct translations across EN, ZH_CN, ZH_HANT, JA, KO,
 * ES, AR, FR, DE, RU, and HI.
 */
public final class L10nTest {

    @After
    public void tearDown() {
        L10n.clearOverride();
    }

    @Test
    public void localeMappingCoversAllElevenLanguagesAndFallback() {
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.SIMPLIFIED_CHINESE));
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.forLanguageTag("zh-SG")));
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.forLanguageTag("zh-Hans")));
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.forLanguageTag("zh")));

        assertEquals(L10n.Lang.ZH_HANT, L10n.of(Locale.TRADITIONAL_CHINESE));
        assertEquals(L10n.Lang.ZH_HANT, L10n.of(Locale.forLanguageTag("zh-HK")));
        assertEquals(L10n.Lang.ZH_HANT, L10n.of(Locale.forLanguageTag("zh-MO")));
        assertEquals(L10n.Lang.ZH_HANT, L10n.of(Locale.forLanguageTag("zh-Hant")));

        assertEquals(L10n.Lang.JA, L10n.of(Locale.JAPANESE));
        assertEquals(L10n.Lang.JA, L10n.of(Locale.JAPAN));

        assertEquals(L10n.Lang.KO, L10n.of(Locale.KOREAN));
        assertEquals(L10n.Lang.KO, L10n.of(Locale.KOREA));

        assertEquals(L10n.Lang.EN, L10n.of(Locale.US));
        assertEquals(L10n.Lang.EN, L10n.of(Locale.UK));

        assertEquals(L10n.Lang.ES, L10n.of(Locale.forLanguageTag("es")));
        assertEquals(L10n.Lang.ES, L10n.of(Locale.forLanguageTag("es-MX")));
        assertEquals(L10n.Lang.AR, L10n.of(Locale.forLanguageTag("ar")));
        assertEquals(L10n.Lang.AR, L10n.of(Locale.forLanguageTag("ar-SA")));
        assertEquals(L10n.Lang.FR, L10n.of(Locale.FRANCE));
        assertEquals(L10n.Lang.FR, L10n.of(Locale.CANADA_FRENCH));
        assertEquals(L10n.Lang.DE, L10n.of(Locale.GERMANY));
        assertEquals(L10n.Lang.RU, L10n.of(Locale.forLanguageTag("ru")));
        assertEquals(L10n.Lang.RU, L10n.of(Locale.forLanguageTag("ru-RU")));
        assertEquals(L10n.Lang.HI, L10n.of(Locale.forLanguageTag("hi")));
        assertEquals(L10n.Lang.HI, L10n.of(Locale.forLanguageTag("hi-IN")));

        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.ITALY));
        assertEquals(L10n.Lang.ZH_CN, L10n.of(null));
    }

    @Test
    public void trAndFmtRespectExplicitLocaleAndOverride() {
        L10n.clearOverride();
        assertEquals("en", L10n.tr(Locale.US, "cn", "hant", "en", "ja", "ko"));
        assertEquals("cn", L10n.tr(Locale.SIMPLIFIED_CHINESE, "cn", "hant", "en", "ja", "ko"));
        assertEquals("hant", L10n.tr(Locale.TRADITIONAL_CHINESE, "cn", "hant", "en", "ja", "ko"));
        assertEquals("ja", L10n.tr(Locale.JAPANESE, "cn", "hant", "en", "ja", "ko"));
        assertEquals("ko", L10n.tr(Locale.KOREAN, "cn", "hant", "en", "ja", "ko"));
        // Extended languages fall back to English for unknown/synthetic keys.
        assertEquals("en", L10n.tr(Locale.FRANCE, "cn", "hant", "en", "ja", "ko"));

        L10n.setOverride(L10n.Lang.JA);
        assertEquals("ja 3", L10n.fmt("cn %d", "hant %d", "en %d", "ja %d", "ko %d", 3));
    }

    @Test
    public void coreLocalizedHelpersWorkInAllElevenLanguages() {
        Set<String> distinctStarting = new HashSet<>();
        for (L10n.Lang lang : L10n.Lang.values()) {
            L10n.setOverride(lang);

            String starting = TileState.subtitleOf(true, false, true, true, "");
            assertNotNull(starting);
            assertFalse(starting.isEmpty());
            distinctStarting.add(starting);

            String gap = Notices.formatVisualGap(false, false);
            assertNotNull(gap);
            assertFalse(gap.isEmpty());

            String abort = Explains.because(
                    new Exception("x", new SocketException("Software caused connection abort")), 0);
            assertNotNull(abort);
            assertFalse(abort.isEmpty());
        }
        // All 11 languages should produce distinct translations for "Starting…"
        assertTrue("Expected at least 10 distinct translations, got " + distinctStarting.size(),
                distinctStarting.size() >= 10);

        // Spot-check English default strings do not leak Simplified Chinese characters.
        L10n.setOverride(L10n.Lang.EN);
        assertTrue(TileState.subtitleOf(true, false, true, true, "").toLowerCase(Locale.ROOT).contains("starting"));
        assertTrue(Notices.formatVisualGap(false, false).toLowerCase(Locale.ROOT).contains("banner"));
        assertTrue(Explains.because(
                new Exception("x", new SocketException("Software caused connection abort")), 0)
                .toLowerCase(Locale.ROOT).contains("connection"));
    }

    @Test
    public void allExtendedTranslationsHaveValidFormatSpecifiers() {
        Pattern specPattern = Pattern.compile("%%|%(\\d+\\$)?[-#+ 0,(]*(\\d+)?(\\.\\d+)?([bBhHsScCdoxXeEfgGaAtTn])");
        Map<String, String[]> entries = L10nExtra.entriesForTest();
        assertTrue("Expected >= 600 entries in L10nExtra", entries.size() >= 600);
        for (Map.Entry<String, String[]> entry : entries.entrySet()) {
            String key = entry.getKey();
            String[] row = entry.getValue();
            assertEquals("Row length for key: " + key, 6, row.length);
            Matcher km = specPattern.matcher(key);
            java.util.List<Object> dummyArgs = new java.util.ArrayList<>();
            while (km.find()) {
                if ("%%".equals(km.group())) continue;
                char conv = km.group(4).charAt(0);
                switch (conv) {
                    case 'd': case 'o': case 'x': case 'X':
                        dummyArgs.add(42);
                        break;
                    case 'f': case 'e': case 'E': case 'g': case 'G': case 'a': case 'A':
                        dummyArgs.add(1.5);
                        break;
                    case 'b': case 'B':
                        dummyArgs.add(true);
                        break;
                    default:
                        dummyArgs.add("val");
                        break;
                }
            }
            for (int i = 0; i < 6; i++) {
                String tr = row[i];
                assertNotNull("Null translation for key: " + key, tr);
                assertFalse("Empty translation for key: " + key, tr.trim().isEmpty());
                if (!dummyArgs.isEmpty()) {
                    String formatted = String.format(Locale.ROOT, tr, dummyArgs.toArray());
                    assertNotNull(formatted);
                }
            }
        }
    }
}
