package com.oshare.airdrop.net;

import java.util.Locale;

/**
 * 发送面板对端设备的形态分类。
 *
 * <p>判定顺序：
 * <ol>
 *   <li>若 mDNS TXT / 协议带回非空 {@code model}：按 Apple 机型前缀识别为
 *       {@link #IMAC}、{@link #MACBOOK}、{@link #IPAD}、{@link #IPHONE}；
 *       其余非空型号（Android / Windows / OpenDrop 等）明确归为 {@link #OTHER}。</li>
 *   <li>若 {@code model} 为空（现代 iOS 17/18 隐藏机型）：从设备昵称中匹配 Apple 关键词；
 *       未命中（含纯自定义昵称及非苹果设备）一律归为 {@link #OTHER}（默认联系人头像）。</li>
 * </ol>
 */
public enum DeviceKind {
    IPHONE,
    IPAD,
    MACBOOK,
    IMAC,
    OTHER;

    public static DeviceKind classify(String model, String name) {
        return classify(model, name, false);
    }

    /**
     * 综合机型、昵称与 TLS 证书颁发方判定对端形态。
     *
     * <p>iOS 17/18 在 mDNS TXT 与 {@code /Discover} 中都隐藏了机型，改过自定义昵称的 iPhone
     * 既没有 {@code model} 也没有「iPhone」字样；但真机的 8770 HTTPS 证书由 Apple CA 签发
     * （{@code appleCert == true}），据此可准确把改名 iPhone 与非苹果自签实现区分开。
     */
    public static DeviceKind classify(String model, String name, boolean appleCert) {
        String m = model == null ? "" : model.trim().toLowerCase(Locale.ROOT);
        if (!m.isEmpty()) {
            if (m.startsWith("imac")
                    || m.startsWith("macpro")
                    || m.startsWith("macmini")
                    || m.startsWith("macstudio")) {
                return IMAC;
            }
            if (m.startsWith("mac")) {
                return MACBOOK;
            }
            if (m.startsWith("ipad")) {
                return IPAD;
            }
            if (m.startsWith("iphone") || m.startsWith("ipod")) {
                return IPHONE;
            }
            return OTHER;
        }

        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        if (!n.isEmpty()) {
            if (n.contains("imac")
                    || n.contains("mac pro")
                    || n.contains("macpro")
                    || n.contains("mac mini")
                    || n.contains("macmini")
                    || n.contains("mac studio")
                    || n.contains("macstudio")) {
                return IMAC;
            }
            if (n.contains("macbook") || containsStandaloneWord(n, "mac")) {
                return MACBOOK;
            }
            if (n.contains("ipad")) {
                return IPAD;
            }
            if (n.contains("iphone")) {
                return IPHONE;
            }
        }
        return appleCert ? IPHONE : OTHER;
    }

    /** 匹配独立英文词（前后不是 ASCII 字母，兼容中文紧邻如「张三的Mac」）。 */
    private static boolean containsStandaloneWord(String text, String word) {
        int from = 0;
        int len = word.length();
        while (true) {
            int idx = text.indexOf(word, from);
            if (idx < 0) {
                return false;
            }
            boolean leftOk = idx == 0 || !isAsciiLetter(text.charAt(idx - 1));
            int end = idx + len;
            boolean rightOk = end == text.length() || !isAsciiLetter(text.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = idx + 1;
        }
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }
}
