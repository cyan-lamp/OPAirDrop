package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.Scheme;
import com.oshare.airdrop.ui.UiPrefs;

import android.app.Activity;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 开源许可页：结构化呈现项目许可概览、第三方 Rust 依赖清单，以及可展开阅读的完整协议全文
 * （GNU GPL-2.0 与 MIT / Apache-2.0 / 0BSD / Zlib / Unicode-3.0）。
 */
public final class LicenseActivity extends Activity {
    private static final String SECTION_SPLIT = "=== THIRD-PARTY LICENSES ===";
    private static final int HEADING_INDENT = 12;
    private static final int TERMS_HEADING_INDENT = 3;
    private static final float BODY_SP = 13f;

    private static final Pattern CRATE_ROW = Pattern.compile("^([a-zA-Z0-9_-]+)\\s+(\\d+\\.\\d+[^\\s]*)\\s+(.+)$");
    private static final Pattern CLAUSE_HEAD = Pattern.compile("^(\\d+\\.)\\s+");
    private static final Pattern SUB_CLAUSE = Pattern.compile("^[a-z]\\)\\s+");

    private Chrome chrome;
    private Scheme S;
    private ScrollView pageScroll;

    public View blurRoot() {
        return pageScroll;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        App.syncLocale(this);

        boolean lightMode = UiPrefs.isLightMode(this);
        S = Scheme.of(this, lightMode);
        UiPrefs.applySystemBars(this, S);
        chrome = new Chrome(this, S);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(S.bg);
        root.setClipChildren(false);

        String merged = readMerged();
        String gplPart = merged;
        String cratesPart = "";
        int splitIdx = merged.indexOf(SECTION_SPLIT);
        if (splitIdx >= 0) {
            gplPart = merged.substring(0, splitIdx).trim();
            cratesPart = merged.substring(splitIdx + SECTION_SPLIT.length()).trim();
        }

        List<CrateEntry> crates = parseCrates(cratesPart);
        List<LicenseDoc> thirdPartyDocs = parseThirdPartyDocs(cratesPart);

        LinearLayout body = chrome.pageBody();

        body.addView(chrome.sectionTitle(L10n.tr(
                "许可概览", "授權概覽", "License Overview", "ライセンス概要", "라이선스 개요")),
                chrome.margins(8, 0));
        body.addView(overviewCard(crates.size()), chrome.margins(0, 16));

        if (!crates.isEmpty()) {
            body.addView(chrome.sectionTitle(L10n.fmt(
                    "第三方开源组件（%d）",
                    "第三方開源元件（%d）",
                    "Third-Party Components (%d)",
                    "サードパーティコンポーネント（%d）",
                    "서드파티 오픈소스 컴포넌트(%d)",
                    crates.size())));
            body.addView(cratesCard(crates), chrome.margins(0, 16));
        }

        body.addView(chrome.sectionTitle(L10n.tr(
                "许可协议全文", "授權協議全文", "Full License Texts", "ライセンス全文", "라이선스 전문")));
        body.addView(fullTextsCard(gplPart, thirdPartyDocs), chrome.margins(0, 16));

        com.oshare.airdrop.ui.BounceScrollView scroll = chrome.scroller(body);
        scroll.setHorizontalBounceEnabled(true);
        pageScroll = scroll;
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = AboutActivity.measureTopCapsuleHeight(chrome, S);
        com.oshare.airdrop.ui.RealtimeBlurView frostVeil = S.useBlur
                ? AboutActivity.createTopFrostVeil(this, chrome, lightMode, scroll) : null;
        if (frostVeil != null) {
            root.addView(frostVeil, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));
        }

        LinearLayout header = AboutActivity.buildGlassHeader(this, chrome, lightMode, scroll,
                L10n.tr("开源许可", "開源授權", "Open Source Licenses", "オープンソースライセンス", "오픈소스 라이선스"), diameter);
        if (S.isLiquid()) {
            FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | Gravity.START);
            headerLp.leftMargin = chrome.dp(18);
            root.addView(header, headerLp);
        } else {
            root.addView(header, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP));
        }

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars =
                    insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
            if (S.isLiquid()) {
                int topMargin = Math.max(chrome.dp(8), bars.top);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) header.getLayoutParams();
                if (lp.topMargin != topMargin) {
                    lp.topMargin = topMargin;
                    header.setLayoutParams(lp);
                }
                AboutActivity.syncTopFrostVeil(frostVeil, topMargin, diameter);
                scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
            } else {
                header.setPadding(0, bars.top, 0, 0);
                int barH = chrome.dp(S.isMaterial3() ? 64 : 56);
                if (frostVeil != null) {
                    AboutActivity.syncTopFrostVeil(frostVeil, bars.top, barH);
                }
                scroll.setPadding(0, bars.top + barH + chrome.dp(8), 0, bars.bottom + chrome.dp(24));
            }
            return insets;
        });
        setContentView(root);
    }

    /** 许可概览卡：项目主体协议徽章 + 架构与无专有依赖说明。 */
    private View overviewCard(int crateCount) {
        LinearLayout card = chrome.card();

        LinearLayout titleRow = chrome.row();
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView appName = chrome.text("OPAirDrop", 16.5f, true, S.text);
        titleRow.addView(appName, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titleRow.addView(pillBadge("GNU GPL-2.0", S.accent));
        card.addView(titleRow);

        TextView desc = chrome.text(
                L10n.fmt(
                        "本应用采用 Rust 核心与 Android 原生外壳构建，依据 GNU GPL-2.0 协议开源分发。应用不包含任何 Google Play 服务或 QuickShare 专有组件，Java 侧零第三方库依赖，随包仅集成下方 %d 个开源 Rust 组件。",
                        "本應用採用 Rust 核心與 Android 原生外殼建構，依據 GNU GPL-2.0 協議開源分發。應用不包含任何 Google Play 服務或 QuickShare 專有元件，Java 側零第三方庫依賴，隨包僅整合下方 %d 個開源 Rust 元件。",
                        "Built with a Rust core and native Android shell under GNU GPL-2.0. Contains no Google Play Services or QuickShare binaries, zero third-party Java dependencies, and bundles only the %d open-source Rust crates listed below.",
                        "Rust コアと Android ネイティブシェルで構成され、GNU GPL-2.0 に基づき公開されています。Google Play 開発者サービスや QuickShare の専有コンポーネントを含まず、Java 側の外部依存はゼロで、下記の %d 個のオープンソース Rust クレートのみを同梱しています。",
                        "Rust 코어와 네이티브 Android 셸로 제작되어 GNU GPL-2.0 라이선스로 배포됩니다. Google Play 서비스나 QuickShare 독점 바이너리를 포함하지 않으며, Java 서드파티 의존성 없이 아래 %d개의 오픈소스 Rust 크레이트만 포함합니다.",
                        crateCount),
                13.5f, false, S.textDim);
        desc.setLineSpacing(chrome.dp(4), 1f);
        desc.setPadding(0, chrome.dp(10), 0, 0);
        card.addView(desc);

        return card;
    }

    /** 第三方 Rust 组件清单卡：原生分行排版，免横向滚动。 */
    private View cratesCard(List<CrateEntry> crates) {
        LinearLayout card = chrome.rowCard();
        for (int i = 0; i < crates.size(); i++) {
            if (i > 0) {
                card.addView(chrome.divider(), chrome.textDivider());
            }
            CrateEntry entry = crates.get(i);
            LinearLayout row = chrome.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(chrome.dp(18), chrome.dp(12), chrome.dp(18), chrome.dp(12));

            LinearLayout left = chrome.column();
            LinearLayout nameLine = chrome.row();
            nameLine.setGravity(Gravity.CENTER_VERTICAL);
            TextView nameView = chrome.text(entry.name, 14.5f, true, S.text);
            nameLine.addView(nameView);
            TextView verView = chrome.text("v" + entry.version, 12f, false, S.textDim);
            verView.setTypeface(Typeface.MONOSPACE);
            verView.setPadding(chrome.dp(8), 0, 0, 0);
            nameLine.addView(verView);
            left.addView(nameLine);

            TextView licView = chrome.text(entry.license, 12.5f, false, S.textDim);
            licView.setPadding(0, chrome.dp(3), 0, 0);
            left.addView(licView);

            row.addView(left, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(row, chrome.mm(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
        }
        return card;
    }

    /** 完整协议正文卡：GPL-2.0 与各第三方许可按条折叠/展开，展开后按屏宽自动精排折行。 */
    private View fullTextsCard(String gplPart, List<LicenseDoc> thirdPartyDocs) {
        LinearLayout card = chrome.rowCard();
        List<LicenseDoc> allDocs = new ArrayList<>();
        allDocs.add(new LicenseDoc(
                "GNU GPL-2.0",
                L10n.tr("OPAirDrop 本项目主协议", "OPAirDrop 本專案主協議",
                        "Primary license of OPAirDrop",
                        "OPAirDrop 本体ライセンス",
                        "OPAirDrop 기본 라이선스"),
                formatGpl(gplPart)));
        allDocs.addAll(thirdPartyDocs);

        for (int i = 0; i < allDocs.size(); i++) {
            if (i > 0) {
                card.addView(chrome.divider(), chrome.textDivider());
            }
            LicenseDoc doc = allDocs.get(i);
            boolean isFirst = i == 0;
            boolean isLast = i == allDocs.size() - 1;
            float[] corners = (isFirst && isLast) ? Scheme.CORNERS_ALL
                    : (isFirst ? Scheme.CORNERS_TOP : (isLast ? Scheme.CORNERS_BOTTOM : null));

            LinearLayout headerRow = chrome.row();
            headerRow.setGravity(Gravity.CENTER_VERTICAL);
            headerRow.setPadding(chrome.dp(18), chrome.dp(14), chrome.dp(18), chrome.dp(14));

            LinearLayout titleCol = chrome.column();
            titleCol.addView(chrome.text(doc.title, 15f, true, S.text));
            if (doc.subtitle != null && !doc.subtitle.isEmpty()) {
                TextView sub = chrome.caption(doc.subtitle);
                sub.setPadding(0, chrome.dp(2), 0, 0);
                titleCol.addView(sub);
            }
            headerRow.addView(titleCol, chrome.mm(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            View arrow = chrome.rightChevron();
            LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            arrowLp.leftMargin = chrome.dp(8);
            arrowLp.gravity = Gravity.CENTER_VERTICAL;
            headerRow.addView(arrow, arrowLp);

            TextView contentView = chrome.text("", BODY_SP, false, S.text);
            contentView.setText(doc.formattedBody);
            contentView.setLineSpacing(chrome.dp(4), 1.06f);
            contentView.setTextIsSelectable(true);
            contentView.setPadding(chrome.dp(18), chrome.dp(4), chrome.dp(18), chrome.dp(16));
            contentView.setVisibility(View.GONE);

            final boolean[] expanded = {false};
            chrome.setRowAction(headerRow, true, corners, () -> {
                expanded[0] = !expanded[0];
                contentView.setVisibility(expanded[0] ? View.VISIBLE : View.GONE);
                arrow.animate()
                        .rotation(expanded[0] ? 90f : 0f)
                        .setDuration(180)
                        .start();
            });

            card.addView(headerRow, chrome.mm(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
            card.addView(contentView, chrome.mm(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 0f));
        }
        return card;
    }

    private TextView pillBadge(String label, int tintColor) {
        TextView badge = chrome.text(label, 12f, true, tintColor);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(chrome.dp(999));
        bg.setColor((tintColor & 0x00FFFFFF) | (S.light ? 0x1A000000 : 0x26000000));
        badge.setBackground(bg);
        badge.setPadding(chrome.dp(10), chrome.dp(4), chrome.dp(10), chrome.dp(4));
        return badge;
    }

    /** 解析二、随包分发的 Rust crate 表格。 */
    private static List<CrateEntry> parseCrates(String cratesPart) {
        List<CrateEntry> list = new ArrayList<>();
        if (cratesPart == null || cratesPart.isEmpty()) {
            return list;
        }
        boolean inTable = false;
        for (String line : cratesPart.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("二、")) {
                inTable = true;
                continue;
            }
            if (trimmed.startsWith("三、") || trimmed.startsWith("以下 crate")) {
                if (inTable && !list.isEmpty()) {
                    break;
                }
            }
            if (!inTable || trimmed.isEmpty() || trimmed.startsWith("===") || trimmed.startsWith("---")
                    || trimmed.startsWith("名称")) {
                continue;
            }
            Matcher m = CRATE_ROW.matcher(trimmed);
            if (m.matches()) {
                list.add(new CrateEntry(m.group(1), m.group(2), m.group(3).trim()));
            }
        }
        return list;
    }

    /** 解析三、许可原文中的各份独立协议（MIT / Apache-2.0 / 0BSD / Zlib / Unicode-3.0）。 */
    private List<LicenseDoc> parseThirdPartyDocs(String cratesPart) {
        List<LicenseDoc> docs = new ArrayList<>();
        if (cratesPart == null || cratesPart.isEmpty()) {
            return docs;
        }
        int start = cratesPart.indexOf("三、许可原文");
        if (start < 0) {
            return docs;
        }
        String section = cratesPart.substring(start);
        String[] lines = section.split("\n", -1);

        String currentTitle = null;
        List<String> currentLines = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("许可：")) {
                if (currentTitle != null) {
                    docs.add(buildThirdPartyDoc(currentTitle, currentLines));
                }
                currentTitle = trimmed.substring("许可：".length()).trim();
                currentLines = new ArrayList<>();
                continue;
            }
            if (currentTitle == null) {
                continue;
            }
            if (trimmed.startsWith("====") || trimmed.startsWith("----")) {
                continue;
            }
            currentLines.add(line);
        }
        if (currentTitle != null) {
            docs.add(buildThirdPartyDoc(currentTitle, currentLines));
        }
        return docs;
    }

    private LicenseDoc buildThirdPartyDoc(String title, List<String> lines) {
        List<String> cratesUsed = new ArrayList<>();
        List<String> bodyLines = new ArrayList<>();
        boolean inNoticeList = true;
        for (String line : lines) {
            String trimmed = line.trim();
            if (inNoticeList) {
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (line.startsWith("  ") && !line.startsWith("    ")) {
                    int sp = trimmed.indexOf(' ');
                    if (sp > 0) {
                        cratesUsed.add(trimmed.substring(0, sp));
                    }
                    bodyLines.add(trimmed);
                    continue;
                }
                if (line.startsWith("      ")) {
                    bodyLines.add("  " + trimmed);
                    continue;
                }
                inNoticeList = false;
                if (!bodyLines.isEmpty()) {
                    bodyLines.add("");
                }
            }
            bodyLines.add(line);
        }

        String subtitle = cratesUsed.isEmpty()
                ? L10n.tr("第三方组件许可原文", "第三方元件授權原文", "Third-party license text", "サードパーティライセンス原文", "서드파티 라이선스 원문")
                : L10n.fmt("适用于 %d 个组件", "適用於 %d 個元件", "Applies to %d crates", "%d 個のクレートに適用", "%d개 컴포넌트에 적용", cratesUsed.size());

        return new LicenseDoc(title, subtitle, formatReflowedProse(bodyLines));
    }

    /** 精排 GNU GPL-2.0：突出章节标题、加粗条款编号、缩进子条款。 */
    private CharSequence formatGpl(String raw) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        List<String> block = new ArrayList<>();

        for (String line : raw.split("\n", -1)) {
            if (line.trim().isEmpty()) {
                flushGplBlock(out, block);
                continue;
            }
            int indent = indentOf(line);
            if (indent == TERMS_HEADING_INDENT || indent >= HEADING_INDENT) {
                flushGplBlock(out, block);
                appendHeading(out, line.trim());
                continue;
            }
            block.add(line);
        }
        flushGplBlock(out, block);
        trimTrailingNewlines(out);
        return out;
    }

    private void flushGplBlock(SpannableStringBuilder out, List<String> block) {
        if (block.isEmpty()) {
            return;
        }
        StringBuilder para = new StringBuilder();
        for (String line : block) {
            if (para.length() > 0) {
                para.append(' ');
            }
            para.append(line.trim());
        }
        block.clear();

        String text = para.toString();
        int start = out.length();
        out.append(text);
        int end = out.length();

        Matcher clause = CLAUSE_HEAD.matcher(text);
        if (clause.find()) {
            out.setSpan(new StyleSpan(Typeface.BOLD), start, start + clause.group(1).length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new ForegroundColorSpan(S.accent), start, start + clause.group(1).length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else if (SUB_CLAUSE.matcher(text).find()) {
            out.setSpan(new LeadingMarginSpan.Standard(chrome.dp(14)), start, end,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new StyleSpan(Typeface.BOLD), start, start + 2,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        out.append("\n\n");
    }

    /** 精排第三方许可原文：保留版权声明行断，其余硬折行合并为自然段落。 */
    private CharSequence formatReflowedProse(List<String> lines) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        List<String> block = new ArrayList<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                flushProseBlock(out, block);
                continue;
            }
            if (trimmed.startsWith("Copyright ") || trimmed.startsWith("©")
                    || trimmed.startsWith("原文没有著作权行") || line.startsWith("  ")) {
                flushProseBlock(out, block);
                int start = out.length();
                out.append(trimmed);
                out.setSpan(new ForegroundColorSpan(S.textDim), start, out.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.append("\n");
                continue;
            }
            block.add(trimmed);
        }
        flushProseBlock(out, block);
        trimTrailingNewlines(out);
        return out;
    }

    private void flushProseBlock(SpannableStringBuilder out, List<String> block) {
        if (block.isEmpty()) {
            return;
        }
        if (out.length() > 0 && out.charAt(out.length() - 1) == '\n'
                && (out.length() < 2 || out.charAt(out.length() - 2) != '\n')) {
            out.append("\n");
        }
        StringBuilder para = new StringBuilder();
        for (String line : block) {
            if (para.length() > 0) {
                para.append(' ');
            }
            para.append(line);
        }
        block.clear();
        String text = para.toString();
        int start = out.length();
        out.append(text);
        if (text.equals(text.toUpperCase()) && text.length() <= 64 && text.matches(".*[A-Z].*")) {
            out.setSpan(new StyleSpan(Typeface.BOLD), start, out.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        out.append("\n\n");
    }

    private void appendHeading(SpannableStringBuilder out, String title) {
        int start = out.length();
        out.append(title);
        int end = out.length();
        out.setSpan(new StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new RelativeSizeSpan(1.06f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.setSpan(new ForegroundColorSpan(S.text), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        out.append("\n\n");
    }

    private static void trimTrailingNewlines(SpannableStringBuilder out) {
        while (out.length() > 0 && out.charAt(out.length() - 1) == '\n') {
            out.delete(out.length() - 1, out.length());
        }
    }

    private static int indentOf(String line) {
        int width = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') {
                width++;
            } else if (c == '\t') {
                width += 8 - (width % 8);
            } else {
                break;
            }
        }
        return width;
    }

    private String readMerged() {
        try (InputStream in = getResources().openRawResource(R.raw.open_source_licenses)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception failed) {
            return L10n.fmt(
                    "读不出来：%s",
                    "無法讀取：%s",
                    "Unable to read: %s",
                    "読み込めません：%s",
                    "읽을 수 없음: %s",
                    failed);
        }
    }

    private static final class CrateEntry {
        final String name;
        final String version;
        final String license;

        CrateEntry(String name, String version, String license) {
            this.name = name;
            this.version = version;
            this.license = license;
        }
    }

    private static final class LicenseDoc {
        final String title;
        final String subtitle;
        final CharSequence formattedBody;

        LicenseDoc(String title, String subtitle, CharSequence formattedBody) {
            this.title = title;
            this.subtitle = subtitle;
            this.formattedBody = formattedBody;
        }
    }
}
