package com.oshare.airdrop.live;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Map;

import org.junit.Test;

/**
 * 实况配对判据（{@link MotionPhoto#pairs}），2026-12-02。
 *
 * <p>判据是三条同时成立：同目录、同 stem、目录里有 {@code metadata.plist}。
 * 这三条缺任何一条都不该配成对——错配的代价是把一条无关视频嵌进照片，文件白白膨胀。
 *
 * <p>样本取自 2026-12-02 01:13 / 01:30 的真实投递（日志原文里的 names）。
 */
public class MotionPhotoPairTest {

    private static final String PKG = "NSIRD_隔空投送_ppXhah/IMG_1793.pvt";

    @Test
    public void aWholeApplePackagePairsUp() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                PKG + "/IMG_8755.JPG",
                PKG + "/IMG_8755.MOV",
                PKG + "/metadata.plist"));
        assertEquals(1, pairs.size());
        assertEquals(PKG + "/IMG_8755.JPG", pairs.get(PKG + "/IMG_8755.MOV"));
    }

    /**
     * 这是加 plist 判据的直接理由：同名但无关的图 + 视频（用户同时选中一张照片
     * 和一条长视频）在没有 plist 的普通目录里不该被当成实况。
     */
    @Test
    public void sameStemWithoutPlistIsNotALivePhoto() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                "Download/IMG_1234.JPG",
                "Download/IMG_1234.MOV"));
        assertTrue("没有 metadata.plist 就不该配成对", pairs.isEmpty());
    }

    /**
     * 一次投递里两个批次各有一份同名实况：原来用 stem 做全局 key，只有一对能配上，
     * 另一对会退化成「照片 + 一个 mov」。按目录分组后两对都要配上。
     */
    @Test
    public void sameStemInTwoPackagesBothPair() {
        String a = "NSIRD_隔空投送_aaa/IMG_1.pvt";
        String b = "NSIRD_隔空投送_bbb/IMG_1.pvt";
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                a + "/IMG_1.JPG", a + "/IMG_1.MOV", a + "/metadata.plist",
                b + "/IMG_1.JPG", b + "/IMG_1.MOV", b + "/metadata.plist"));
        assertEquals(2, pairs.size());
        assertEquals(a + "/IMG_1.JPG", pairs.get(a + "/IMG_1.MOV"));
        assertEquals(b + "/IMG_1.JPG", pairs.get(b + "/IMG_1.MOV"));
    }

    /**
     * AppleDouble 是扩展属性载体，不是内容。日志里它们曾经被拉进配对表
     * （{@code ._IMG_8757.MOV=._IMG_8757.JPG}），虽然没有副作用，但那是巧合。
     */
    @Test
    public void appleDoubleMembersNeverPair() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                PKG + "/._IMG_8755.JPG",
                PKG + "/._IMG_8755.MOV",
                PKG + "/metadata.plist"));
        assertTrue(pairs.isEmpty());
    }

    /**
     * plist 在包里、视频也在包里，但两者不同 stem（实况包被塞进了别的视频）：
     * 不该配，长度与内容都对不上。
     */
    @Test
    public void differentStemsInOnePackageDoNotPair() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                PKG + "/IMG_8755.JPG",
                PKG + "/IMG_9999.MOV",
                PKG + "/metadata.plist"));
        assertTrue(pairs.isEmpty());
    }

    /** 只有 plist 出现、没有任何图或视频时，不产出配对，也不该抛。 */
    @Test
    public void plistAloneIsHarmless() {
        assertTrue(MotionPhoto.pairs(Arrays.asList(PKG + "/metadata.plist")).isEmpty());
        assertTrue(MotionPhoto.pairs(Arrays.asList("metadata.plist")).isEmpty());
    }

    /** 扩展名大小写不敏感（iPhone 给的是 .MOV，但归档层可能已转小写）。 */
    @Test
    public void extensionsAreCaseInsensitive() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                PKG + "/img_8755.jPg",
                PKG + "/IMG_8755.mOv",
                PKG + "/metadata.plist"));
        assertEquals(1, pairs.size());
        assertTrue(pairs.containsKey(PKG + "/IMG_8755.mOv"));
        assertEquals(PKG + "/img_8755.jPg", pairs.get(PKG + "/IMG_8755.mOv"));
    }

    /** 图中的 HEIC 也算图（实况是 HEIC 封装的场景）。 */
    @Test
    public void heicCountsAsAnImage() {
        Map<String, String> pairs = MotionPhoto.pairs(Arrays.asList(
                PKG + "/IMG_8755.HEIC",
                PKG + "/IMG_8755.MOV",
                PKG + "/metadata.plist"));
        assertEquals(PKG + "/IMG_8755.HEIC", pairs.get(PKG + "/IMG_8755.MOV"));
    }
}
