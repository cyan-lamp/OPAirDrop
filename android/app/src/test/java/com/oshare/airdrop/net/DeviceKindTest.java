package com.oshare.airdrop.net;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class DeviceKindTest {

    @Test
    public void classifiesAppleModelsDirectly() {
        assertEquals(DeviceKind.IPHONE, DeviceKind.classify("iPhone16,2", "Alice"));
        assertEquals(DeviceKind.IPAD, DeviceKind.classify("iPad14,3", "Alice"));
        assertEquals(DeviceKind.MACBOOK, DeviceKind.classify("MacBookPro18,3", "Workstation"));
        assertEquals(DeviceKind.MACBOOK, DeviceKind.classify("Mac14,2", "Laptop"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("iMac21,1", "Desk"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("Macmini9,1", "Server"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("MacStudio13,1", "Studio"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("MacPro7,1", "Tower"));
    }

    @Test
    public void classifiesNonAppleModelsAsOtherEvenIfNameContainsAppleWord() {
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("PJZ110", "OnePlus 13"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("WindowsDesktop", "My Mac Sync"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("OpenDrop", "iPhone Bridge"));
    }

    @Test
    public void fallsBackToNameKeywordsWhenModelIsEmpty() {
        assertEquals(DeviceKind.IPHONE, DeviceKind.classify("", "张三的 iPhone"));
        assertEquals(DeviceKind.IPAD, DeviceKind.classify(null, "iPad Pro"));
        assertEquals(DeviceKind.MACBOOK, DeviceKind.classify("", "李四的 MacBook Air"));
        assertEquals(DeviceKind.MACBOOK, DeviceKind.classify("", "张三的Mac"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("", "办公室 iMac"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("", "Mac mini"));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("", "Mac Studio"));
    }

    @Test
    public void pureCustomNicknamesAndNonAppleNamesDefaultToOther() {
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("", "小明"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("", "OnePlus 13"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("", "DESKTOP-8F2K1"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("", "Machine"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("", "附近设备"));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify(null, null));
    }

    @Test
    public void appleVerifiedCertClassifiesCustomNicknameAsIphone() {
        assertEquals(DeviceKind.IPHONE, DeviceKind.classify("", "小明", true));
        assertEquals(DeviceKind.IPAD, DeviceKind.classify("", "小明的 iPad", true));
        assertEquals(DeviceKind.MACBOOK, DeviceKind.classify("", "工作 MacBook", true));
        assertEquals(DeviceKind.IMAC, DeviceKind.classify("", "工作室 iMac", true));
        assertEquals(DeviceKind.OTHER, DeviceKind.classify("PJZ110", "小明", true));
    }
}
