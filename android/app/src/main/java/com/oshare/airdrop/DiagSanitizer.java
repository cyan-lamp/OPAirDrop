package com.oshare.airdrop;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 诊断文本与配置脱敏工具（纯 Java，无 Android 依赖，便于单元测试直接覆盖）。
 *
 * <p>目标：去除个人标识（设备 MAC、IPv4/IPv6、Wi-Fi SSID/BSSID、邮箱、序列号、自定义设备名/路径），
 * 同时保留排错必需的协议常量（AWDL BSSID {@code 00:25:00:ff:94:73}、mDNS 组播 {@code ff02::fb}、
 * 网卡 OUI 前 3 字节、接口作用域 {@code %awdltun0}、时间戳与版本号）。
 */
public final class DiagSanitizer {

    private static final Pattern MAC_PATTERN = Pattern.compile(
            "(?<![0-9A-Fa-f:])([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}):"
                    + "([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2})(?![0-9A-Fa-f:])");

    /** 仅匹配含 {@code ::} 的压缩 IPv6 或 >=4 段的完整 IPv6，避免误伤 {@code HH:MM:SS} 时间戳。 */
    private static final Pattern IPV6_PATTERN = Pattern.compile(
            "(?<![0-9A-Fa-f:])("
                    + "(?:[0-9A-Fa-f]{1,4}:){1,7}:[0-9A-Fa-f:]*"
                    + "|::(?:[0-9A-Fa-f]{1,4}:){0,6}[0-9A-Fa-f]{1,4}"
                    + "|(?:[0-9A-Fa-f]{1,4}:){4,7}[0-9A-Fa-f]{1,4}"
                    + ")(%[A-Za-z0-9_.-]+)?(?![0-9A-Fa-f:])");

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_.-])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![A-Za-z0-9_.-])");

    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)\\b(ssid|bssid|serialno|ro\\.serialno|androidboot\\.serialno|imei|imsi|iccid)"
                    + "(\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;\\]\\)]+)");

    /**
     * {@code cmd wifi status} 首行的写法 {@code Wifi is connected to "<SSID>"} 没有 ssid 键名，
     * {@link #KV_SECRET_PATTERN} 抓不到；旧版脚本的 DIAG_STA 把这一行原样写进过日志。
     * 只认带引号的值，免得把「connected to awdltun0」这类普通日志也抹掉。
     */
    private static final Pattern CONNECTED_TO_PATTERN = Pattern.compile(
            "(?i)(\\bconnected to\\s+)(\"[^\"]*\")");

    /**
     * 一行里的引号串，按出现顺序成对取。用来认网络的 config key：带引号的 SSID 后面直接接安全
     * 类型，没有任何分隔，例如 WifiInfo 末尾的 {@code Requesting package name: <none>"<SSID>"wpa2-psk}
     * （OnePlus 13 实测）。引号串紧跟字母在普通日志里几乎不会出现，所以按这个形状打码，不去枚举
     * 安全类型的写法。
     *
     * <p>必须成对地顺序匹配，不能用「引号串 + 后面是字母」的前瞻：那样会从上一个引号串的右引号
     * 匹配到 SSID 的左引号，把中间一段当成引号串抹掉，反而把 SSID 本身露出来。
     */
    private static final Pattern QUOTED_PATTERN = Pattern.compile("\"[^\"\\r\\n]*\"");

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}(?![A-Za-z0-9.-])");

    private DiagSanitizer() {}

    /** 对任意日志、dmesg 或快照文本执行脱敏。 */
    public static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = maskKeyValues(raw);
        s = maskEmails(s);
        s = maskMacs(s);
        s = maskIpv6(s);
        s = maskIpv4(s);
        return s;
    }

    /**
     * 对 {@code settings.conf} 执行脱敏：隐藏个人设备名与自定义存储目录，
     * 保留日志级别、省电策略、共存策略与调试参数以便定位问题。
     */
    public static String sanitizeSettingsConf(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String[] lines = raw.split("\\r?\\n", -1);
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                out.append(sanitizeText(line));
            } else {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    String key = line.substring(0, eq).trim();
                    String val = line.substring(eq + 1).trim();
                    if (isSensitiveSettingKey(key)) {
                        out.append(key).append('=').append(val.isEmpty() ? "" : "<REDACTED>");
                    } else {
                        out.append(sanitizeText(line));
                    }
                } else {
                    out.append(sanitizeText(line));
                }
            }
            if (i + 1 < lines.length) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    /** 规范化单日志文件名为纯 {@code .log} 后缀，杜绝 {@code .log.txt} 双重后缀。 */
    public static String normalizeLogFileName(String name) {
        if (name == null || name.isEmpty()) {
            return "airdrop.log";
        }
        String base = name;
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        String lower = base.toLowerCase(Locale.US);
        if (lower.endsWith(".log.txt")) {
            base = base.substring(0, base.length() - 4);
        } else if (!lower.endsWith(".log")) {
            base = base + ".log";
        }
        return base;
    }

    private static boolean isSensitiveSettingKey(String key) {
        String k = key.toLowerCase(Locale.US);
        return "device.name".equals(k)
                || "peer.name".equals(k)
                || "save.dir".equals(k)
                || "receive.dir".equals(k)
                || k.contains("apple.id")
                || k.contains("account")
                || k.contains("token")
                || k.contains("cert");
    }

    private static String maskKeyValues(String input) {
        Matcher m = KV_SECRET_PATTERN.matcher(input);
        String out = input;
        if (m.find()) {
            StringBuffer sb = new StringBuffer(input.length());
            do {
                m.appendReplacement(sb,
                        Matcher.quoteReplacement(m.group(1) + m.group(2) + "<REDACTED>"));
            } while (m.find());
            m.appendTail(sb);
            out = sb.toString();
        }
        Matcher c = CONNECTED_TO_PATTERN.matcher(out);
        if (c.find()) {
            out = c.replaceAll("$1\"<REDACTED>\"");
        }
        return maskConfigKeys(out);
    }

    /** 把紧跟字母的引号串（config key 里的 SSID）换成 {@code "<REDACTED>"}，见 {@link #QUOTED_PATTERN}。 */
    private static String maskConfigKeys(String input) {
        Matcher q = QUOTED_PATTERN.matcher(input);
        StringBuffer sb = null;
        while (q.find()) {
            int end = q.end();
            if (end < input.length() && isAsciiLetter(input.charAt(end))) {
                if (sb == null) {
                    sb = new StringBuffer(input.length());
                }
                q.appendReplacement(sb, Matcher.quoteReplacement("\"<REDACTED>\""));
            }
        }
        if (sb == null) {
            return input;
        }
        q.appendTail(sb);
        return sb.toString();
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }

    private static String maskEmails(String input) {
        Matcher m = EMAIL_PATTERN.matcher(input);
        return m.find() ? m.replaceAll("<EMAIL>") : input;
    }

    private static String maskMacs(String input) {
        Matcher m = MAC_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuffer sb = new StringBuffer(input.length());
        do {
            String full = m.group(0);
            String lower = full.toLowerCase(Locale.US);
            if ("00:25:00:ff:94:73".equals(lower)
                    || "00:00:00:00:00:00".equals(lower)
                    || "ff:ff:ff:ff:ff:ff".equals(lower)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(full));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + ":**:**:**"));
            }
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static final Pattern MAC_EXACT_PATTERN = Pattern.compile(
            "^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$");

    private static String maskIpv6(String input) {
        Matcher m = IPV6_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuffer sb = new StringBuffer(input.length());
        do {
            String addr = m.group(1);
            String zone = m.group(2) != null ? m.group(2) : "";
            String lower = addr.toLowerCase(Locale.US);
            if (MAC_EXACT_PATTERN.matcher(addr).matches()
                    || "ff02::fb".equals(lower)
                    || "::1".equals(lower)
                    || "::".equals(lower)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(addr + zone));
            } else if (lower.startsWith("fe80:")) {
                m.appendReplacement(sb, Matcher.quoteReplacement("fe80::****" + zone));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement("<IPv6>" + zone));
            }
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static String maskIpv4(String input) {
        Matcher m = IPV4_PATTERN.matcher(input);
        if (!m.find()) {
            return input;
        }
        StringBuffer sb = new StringBuffer(input.length());
        do {
            int a = parseOctet(m.group(1));
            int b = parseOctet(m.group(2));
            int c = parseOctet(m.group(3));
            int d = parseOctet(m.group(4));
            if (a < 0 || b < 0 || c < 0 || d < 0) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                continue;
            }
            if ((a == 127 && b == 0 && c == 0 && d == 1)
                    || (a == 0 && b == 0 && c == 0 && d == 0)
                    || (a == 224 && b == 0 && c == 0 && d == 251)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else if (a == 192 && b == 168) {
                m.appendReplacement(sb, "192.168.*.*");
            } else if (a == 10) {
                m.appendReplacement(sb, "10.*.*.*");
            } else if (a == 172 && b >= 16 && b <= 31) {
                m.appendReplacement(sb, "172." + b + ".*.*");
            } else {
                m.appendReplacement(sb, "<IPv4>");
            }
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static int parseOctet(String s) {
        if (s.length() > 3) {
            return -1;
        }
        try {
            int v = Integer.parseInt(s);
            return (v >= 0 && v <= 255) ? v : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }
}
