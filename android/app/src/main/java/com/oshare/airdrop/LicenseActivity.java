package com.oshare.airdrop;

import com.oshare.airdrop.ui.Chrome;
import com.oshare.airdrop.ui.Scheme;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AlignmentSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 开源许可全文页：整合本项目 GPL-2.0 与随包分发的第三方开源组件许可（单一资源文件
 * {@code res/raw/open_source_licenses.txt}），顶部沿用关于页同款圆形毛玻璃返回按钮与标题栏。
 */
public final class LicenseActivity extends Activity {
    private static final String SECTION_SPLIT = "=== THIRD-PARTY LICENSES ===";

    /** 缩进到此宽度以上的行视为居中的章名而不是正文。 */
    private static final int HEADING_INDENT = 12;
    /** 缩进 3 的「条款正文」章名行。 */
    private static final int TERMS_HEADING_INDENT = 3;
    private static final float BODY_SP = 13f;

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

        int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        boolean lightMode = mode != Configuration.UI_MODE_NIGHT_YES;
        S = Scheme.of(lightMode);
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

        LinearLayout body = chrome.pageBody();
        body.addView(chrome.sectionTitle(L10n.tr(
                "GPL-2.0 许可证", "GPL-2.0 授權條款", "GPL-2.0 License", "GPL-2.0 ライセンス", "GPL-2.0 라이선스")),
                chrome.margins(8, 0));
        body.addView(proseCard(gplPart), chrome.margins(0, 16));
        if (!cratesPart.isEmpty()) {
            body.addView(chrome.sectionTitle(L10n.tr(
                    "第三方开源组件许可", "第三方開源元件授權", "Third-Party Open Source Licenses", "サードパーティオープンソースライセンス", "서드파티 오픈소스 라이선스")));
            body.addView(tableCard(cratesPart), chrome.margins(0, 16));
        }

        ScrollView scroll = chrome.scroller(body);
        pageScroll = scroll;
        scroll.setClipToPadding(false);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int diameter = AboutActivity.measureTopCapsuleHeight(chrome, S);
        com.oshare.airdrop.ui.RealtimeBlurView frostVeil =
                AboutActivity.createTopFrostVeil(this, chrome, lightMode, scroll);
        root.addView(frostVeil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.TOP));

        LinearLayout header = AboutActivity.buildGlassHeader(this, chrome, lightMode, scroll,
                L10n.tr("开源许可", "開源授權", "Open Source Licenses", "オープンソースライセンス", "오픈소스 라이선스"), diameter);
        FrameLayout.LayoutParams headerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        headerLp.leftMargin = chrome.dp(18);
        root.addView(header, headerLp);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars =
                    insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
            int topMargin = Math.max(chrome.dp(8), bars.top);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) header.getLayoutParams();
            if (lp.topMargin != topMargin) {
                lp.topMargin = topMargin;
                header.setLayoutParams(lp);
            }
            AboutActivity.syncTopFrostVeil(frostVeil, topMargin, diameter);
            scroll.setPadding(0, topMargin + diameter + chrome.dp(14), 0, bars.bottom + chrome.dp(24));
            return insets;
        });
        setContentView(root);
    }

    private View proseCard(String raw) {
        LinearLayout card = chrome.card();
        TextView text = chrome.text("", BODY_SP, false, S.text);
        text.setText(paragraphs(raw));
        text.setLineSpacing(chrome.dp(4), 1f);
        text.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        text.setTextIsSelectable(true);
        card.addView(text);
        return card;
    }

    private View tableCard(String raw) {
        LinearLayout card = chrome.card();
        TextView text = chrome.text(raw, BODY_SP, false, S.text);
        text.setTypeface(Typeface.MONOSPACE);
        text.setLineSpacing(chrome.dp(3), 1f);
        text.setTextIsSelectable(true);
        HorizontalScrollView pan = new HorizontalScrollView(this);
        pan.setHorizontalScrollBarEnabled(false);
        pan.addView(text);
        card.addView(pan);
        return card;
    }

    /**
     * 把按列硬折过的纯文本还原成段落，交给 TextView 按屏宽自己折。
     *
     * <p>分两步：先按空行切块，再决定这一块怎么合。规则全部来自对 {@code LICENSE} 的统计，
     * 不是想象：
     *
     * <ol>
     *   <li><b>空行断块。</b>原文就是用它分段的。而且这份文件里段首缩进 2、续行顶格，段落
     *       内部不会出现「缩进又变大」的行——所以按空行切就够，不需要再猜哪一行是续行。</li>
     *   <li><b>标题行</b>（缩进 3 或 ≥12）单独成段、居中加粗。它们被制表符顶到中间，原文
     *       就是这个意思，照做。</li>
     *   <li><b>块内换行折成空格</b>，包括缩进 4 的 {@code a) b) c)} 列表项和示例通知文本——
     *       为什么示例也不保留行断，见 {@link #write}。</li>
     * </ol>
     *
     * <p>段内的单个空格不碰：原文有 {@code "program.  It is"} 这种双空格，{@link
     * String#trim()} 只砍首尾，行内原样保留，只在行与行之间补一个。
     */
    private CharSequence paragraphs(String raw) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        List<String> block = new ArrayList<>();

        for (String line : raw.split("\n", -1)) {
            if (line.trim().isEmpty()) {
                // 空行：块到此为止。连续两个空行只切一次，因为 block 空了就没什么可写的。
                write(out, block);
                continue;
            }
            int indent = indentOf(line);
            if (indent == TERMS_HEADING_INDENT || indent >= HEADING_INDENT) {
                // 标题自己一格：前面那一段先落地，标题单独一行，后面的正文另起一段。
                write(out, block);
                block.add(line);
                writeHeading(out, block);
                continue;
            }
            block.add(line);
        }
        write(out, block);
        return out;
    }

    /**
     * 把攒好的一块合并成一段接进输出，然后清空。{@code block} 为空时什么都不做。
     *
     * <p>块内一律折成一个空格，包括「How to Apply」里那几段示例通知文本。本来想给示例
     * 保留原换行（版权头、启动画面各占一行，那是样板的一部分），装到机器上一看反而更糟：
     * 示例单行 68 列，屏幕一行只放 44 个字符，于是「保留的换行」和「TextView 自己的折行」
     * 混在一起，屏幕上出现 {@code author}、{@code redistribute it} 这种半行——比合并还难
     * 读。样板感丢一点，换一屏干净的字，值。块与块之间本来就有空行，示例仍是独立段落。
     */
    private void write(SpannableStringBuilder out, List<String> block) {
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
        append(out, para, false);
    }

    /** 标题行（块里可能有两行，例如 {@code GNU GENERAL PUBLIC LICENSE} 与版本号）。 */
    private void writeHeading(SpannableStringBuilder out, List<String> block) {
        for (String line : block) {
            append(out, new StringBuilder(line.trim()), true);
        }
        block.clear();
    }

    /**
     * 接一段到输出，居中标题顺手打上两个 span。
     *
     * <p>段间用空行（{@code "\n\n"}）而不是靠 {@code setLineSpacing} 拉开——行距是一行之内
     * 的呼吸，段距是段落之间的距离，两件事挤在一个参数里，下次调其中一个必然弄坏另一个。
     */
    private void append(SpannableStringBuilder out, CharSequence para, boolean heading) {
        int start = out.length();
        out.append(para);
        int end = out.length();
        if (heading) {
            out.setSpan(new AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new StyleSpan(Typeface.BOLD),
                    start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        out.append("\n\n");
    }

    /**
     * 行首缩进量，制表符按 8 列展开。
     *
     * <p>GPL 原文用制表符把标题顶到中间（{@code "\t\t    GNU GENERAL PUBLIC LICENSE"}），
     * 按 8 展开之后就是 20 列。不展开的话一个 {@code \t} 只算 1 列，标题会被当成正文并进上
     * 一段。
     */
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
}
