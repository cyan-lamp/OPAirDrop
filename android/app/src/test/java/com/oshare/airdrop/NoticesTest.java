package com.oshare.airdrop;

import com.oshare.airdrop.receive.Notices;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class NoticesTest {

    @Test
    public void parseShowBannerReadsColorOsChannelDump() {
        String on = "NotificationChannel{mId='live_card_2', mImportance=4, mShowBanner=true, mFold=false}";
        String off = "NotificationChannel{mId='live_card_alert_1', mImportance=4, mShowBanner=false, mFold=false}";
        String aosp = "NotificationChannel{mId='live_card_2', mImportance=4, mShowBadge=false}";

        assertEquals(Boolean.TRUE, Notices.parseShowBanner(on));
        assertEquals(Boolean.FALSE, Notices.parseShowBanner(off));
        assertNull(Notices.parseShowBanner(aosp));
        assertNull(Notices.parseShowBanner(null));
        assertNull(Notices.parseShowBanner(""));
    }

    @Test
    public void formatVisualGapCoversAllCombinations() {
        assertNull(Notices.formatVisualGap(true, true));
        assertEquals("流体云显示实时活动与横幅通知未开启", Notices.formatVisualGap(false, false));
        assertEquals("流体云显示实时活动未开启", Notices.formatVisualGap(false, true));
        assertEquals("横幅通知未开启", Notices.formatVisualGap(true, false));
    }
}
