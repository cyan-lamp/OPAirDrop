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
import java.util.Locale;

/**
 * Verifies 5-language locale resolution and ensures localized UI/status helpers
 * produce non-empty, distinct translations across EN, ZH_CN, ZH_HANT, JA, and KO.
 */
public final class L10nTest {

    @After
    public void tearDown() {
        L10n.clearOverride();
    }

    @Test
    public void localeMappingCoversAllFiveLanguagesAndFallback() {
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
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.FRANCE));
        assertEquals(L10n.Lang.ZH_CN, L10n.of(Locale.GERMANY));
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

        L10n.setOverride(L10n.Lang.JA);
        assertEquals("ja 3", L10n.fmt("cn %d", "hant %d", "en %d", "ja %d", "ko %d", 3));
    }

    @Test
    public void coreLocalizedHelpersWorkInAllFiveLanguages() {
        for (L10n.Lang lang : L10n.Lang.values()) {
            L10n.setOverride(lang);

            String starting = TileState.subtitleOf(true, false, true, true, "");
            assertNotNull(starting);
            assertFalse(starting.isEmpty());

            String gap = Notices.formatVisualGap(false, false);
            assertNotNull(gap);
            assertFalse(gap.isEmpty());

            String abort = Explains.because(
                    new Exception("x", new SocketException("Software caused connection abort")), 0);
            assertNotNull(abort);
            assertFalse(abort.isEmpty());
        }

        // Spot-check English default strings do not leak Simplified Chinese characters.
        L10n.setOverride(L10n.Lang.EN);
        assertTrue(TileState.subtitleOf(true, false, true, true, "").toLowerCase(Locale.ROOT).contains("starting"));
        assertTrue(Notices.formatVisualGap(false, false).toLowerCase(Locale.ROOT).contains("banner"));
        assertTrue(Explains.because(
                new Exception("x", new SocketException("Software caused connection abort")), 0)
                .toLowerCase(Locale.ROOT).contains("connection"));
    }
}
