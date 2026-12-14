package com.oshare.airdrop.ui;

import com.oshare.airdrop.L10n;

/**
 * 应用界面与桌面图标风格。
 *
 * <ul>
 *   <li>{@link #LIQUID}：「璃光」（默认）—— 原版轻毛玻璃、悬浮胶囊与 22dp 大圆角卡片；</li>
 *   <li>{@link #COUI}：「COUI」—— ColorOS 原生极简平面卡片、固定底栏与深海蓝点缀；</li>
 *   <li>{@link #MATERIAL3}：「Material 3」—— 动态取色（Monet）、M3 胶囊指示底栏与带勾开关。</li>
 * </ul>
 *
 * <p>仅作用于应用主界面、关于/许可页与桌面图标，不影响发送面板。
 */
public enum UiStyle {
    LIQUID("liquid", "com.oshare.airdrop.LauncherLiquid"),
    COUI("coui", "com.oshare.airdrop.LauncherCoui"),
    MATERIAL3("material3", "com.oshare.airdrop.LauncherMaterial3");

    public final String key;
    public final String launcherAlias;

    UiStyle(String key, String launcherAlias) {
        this.key = key;
        this.launcherAlias = launcherAlias;
    }

    public static UiStyle fromKey(String key) {
        if (key != null) {
            for (UiStyle s : values()) {
                if (s.key.equals(key)) {
                    return s;
                }
            }
        }
        return LIQUID;
    }

    /** 简短风格名（显示在设置行右侧）。 */
    public String label() {
        switch (this) {
            case COUI:
                return "COUI";
            case MATERIAL3:
                return "Material 3";
            case LIQUID:
            default:
                return L10n.tr("璃光", "璃光", "Liquid Glass", "リキッドグラス", "리퀴드 글래스");
        }
    }

    /** 浮窗选项里的名称（默认项带标注）。 */
    public String optionLabel() {
        if (this == LIQUID) {
            return L10n.tr(
                    "璃光（默认）",
                    "璃光（預設）",
                    "Liquid Glass (Default)",
                    "リキッドグラス（デフォルト）",
                    "리퀴드 글래스(기본값)");
        }
        return label();
    }
}
