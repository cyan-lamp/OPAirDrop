package com.oshare.airdrop.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * 应用里全部手绘图标。
 *
 * <p># 为什么是画的，不是矢量资源
 *
 * <p>每个图标都是一组直线和圆，坐标全部按边长取比例。画成 {@code VectorDrawable} 要有十几份
 * XML、十几套 path 数据，还要在改动比例时同时改十几处；这里每个图标十行，改一个数字就整体
 * 缩放。线宽也是按边长算的（{@code 0.08w}），所以同一个图标放在 22dp 的底栏槽里和 44dp 的
 * 图标砖里看起来是同一支笔画的。
 *
 * <p># 类型编号就是原版的编号
 *
 * <p>底栏按 {@code 0..2} 取，页面里的行按 {@code 3..10} 取。编号与图形的一一对应关系写在这里
 * 一次，页面只引用常量名——把 {@code 5} 写进页面，就再也没人知道 5 是手机还是证件。
 */
public final class IconView extends View {
    /** 首页：屋脊加两面墙。 */
    public static final int HOME = 0;
    /** 功能 / 状态：两圈雷达加中心点。 */
    public static final int RADAR = 1;
    /** 设置：托盘上一个向上的箭头。 */
    public static final int SEND = 2;
    /** 盾牌：框架服务（LSPosed）。 */
    public static final int SHIELD = 3;
    /** 终端提示符：超级用户权限。 */
    public static final int TERMINAL = 4;
    /** 手机：设备型号。 */
    public static final int PHONE = 5;
    /** 证件：版本号。 */
    public static final int CARD = 6;
    /** 芯片：处理器（SoC）。 */
    public static final int CHIP = 7;
    /** 安卓机器人：Android 版本。 */
    public static final int ANDROID = 8;
    /** 带勾的盾牌：安全补丁。 */
    public static final int PATCH = 9;
    /** 齿轮：内核版本。 */
    public static final int KERNEL = 10;
    /** 三条带旋钮的滑杆：一般设置。 */
    public static final int SLIDERS = 11;
    /** 首页「接收文件」：同一只托盘，箭头尖端朝下落进托盘（见 {@link #receive}）。 */
    public static final int RECEIVE = 15;
    /** 首页「通知与流体云」：圆润铃铛加顶部提示点。 */
    public static final int BELL = 16;
    /** 首页「检测到新版内核驱动」：环形更新箭头与星芒。 */
    public static final int UPDATE = 17;
    /** 设置「个性化」：调色盘。 */
    public static final int PERSONALIZE = 18;
    /** 设置「语言」：地球经纬线。 */
    public static final int LANGUAGE = 19;
    /** 个性化「颜色模式」：半盈对比圆。 */
    public static final int COLOR_MODE = 20;
    /** 个性化「界面风格」：叠层界面卡。 */
    public static final int UI_STYLE = 21;
    /** 个性化「底栏模式」：带底部悬浮胶囊的屏幕框。 */
    public static final int NAV_BAR = 22;
    /** 个性化「全局模糊」：柔焦水滴与光斑。 */
    public static final int BLUR = 23;
    /** 个性化「色彩风格」：三色叠加圆环。 */
    public static final int COLOR_STYLE = 24;
    /** 个性化「色彩标准」：色阶与对比度标尺。 */
    public static final int COLOR_SPEC = 25;
    /** 设置「日志级别」：分级过滤条。 */
    public static final int LOG_LEVEL = 26;
    /** 设置「查看日志」：带文字行的文档。 */
    public static final int VIEW_LOG = 27;
    /** 设置「导出日志」：带导出箭头的文档。 */
    public static final int EXPORT_LOG = 28;
    /** 设置「加入群聊」：对话气泡。 */
    public static final int GROUP_CHAT = 29;
    /** 设置「关于 OPAirDrop」：信息圆圈 i。 */
    public static final int ABOUT = 30;
    /** 关于「源代码仓库」：代码尖括号与斜杠 </>。 */
    public static final int REPO = 31;
    /** 关于「开源许可」：带印章的许可证书文档。 */
    public static final int LICENSE = 32;
    /** 首页「ColorOS 版本」：三层悬浮琉璃叠片（OS 系统层）。 */
    public static final int COLOROS = 33;
    /** 哨兵：这一行不要图标砖，文字从卡片左缘起笔（见 Chrome.featureRow）。 */
    public static final int NO_ICON = -1;

    /**
     * 底栏三格专用的三个图标。
     *
     * <p>和上面那批分开编号，是因为它们在 22dp 的槽里要读得出来：底栏一格里只有 22dp 见方，
     * 图形占不满就显轻，线条多一根就糊成一团。所以这三个是按「22dp 下只剩轮廓」重画的，不是把
     * 页内图标缩小——页内那些是 44dp 图标砖里的 22dp 图形，四周有底色托着，可以细。
     *
     * <p>语义也对齐了页名：首页是房子、功能是三条滑杆（这一页全是开关）、设置是齿轮。原来是
     * 房子 / 雷达 / 上传托盘——雷达是「在收」的意思，却被贴在「功能」上；上传托盘贴在「设置」
     * 上更是没道理。
     */
    public static final int NAV_HOME = 12;
    public static final int NAV_FEATURE = 13;
    public static final int NAV_SETTINGS = 14;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int type;
    private int color = 0xFF8A93A6;

    public IconView(Context context, int type) {
        super(context);
        this.type = type;
    }

    public void setColor(int value) {
        color = value;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(w * 0.08f);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(color);

        switch (type) {
            case HOME:
                // 墙在 ±0.35w，屋脊在 −0.30h，地面在 +0.28h：整个图形占 0.70w 宽、0.58h 高，
                // 和另外两个图标的视觉重量对齐。
                house(c, cx, cy, w, h);
                break;
            case RADAR:
                radar(c, cx, cy, w);
                break;
            case SEND:
                send(c, cx, cy, w, h);
                break;
            case RECEIVE:
                receive(c, cx, cy, w, h);
                break;
            case BELL:
                bell(c, cx, cy, w, h);
                break;
            case SHIELD:
                shield(c, cx, cy, w, h, false);
                break;
            case TERMINAL:
                terminal(c, cx, cy, w, h);
                break;
            case PHONE:
                phone(c, cx, w, h);
                break;
            case CARD:
                card(c, w, h);
                break;
            case CHIP:
                chip(c, cx, cy, w, h);
                break;
            case COLOROS:
                coloros(c, w, h);
                break;
            case ANDROID:
                android(c, cx, cy, w, h);
                break;
            case PATCH:
                shield(c, cx, cy, w, h, true);
                break;
            case KERNEL:
                gear(c, cx, cy, w);
                break;
            case NAV_HOME:
                navHome(c, w, h);
                break;
            case NAV_FEATURE:
                navSwitches(c, w, h);
                break;
            case NAV_SETTINGS:
                navGear(c, cx, cy, w);
                break;
            case PERSONALIZE:
                personalize(c, cx, cy, w, h);
                break;
            case LANGUAGE:
                language(c, cx, cy, w, h);
                break;
            case COLOR_MODE:
                colorMode(c, cx, cy, w);
                break;
            case UI_STYLE:
                uiStyle(c, w, h);
                break;
            case NAV_BAR:
                navBar(c, w, h);
                break;
            case BLUR:
                blur(c, cx, cy, w, h);
                break;
            case COLOR_STYLE:
                colorStyle(c, cx, cy, w);
                break;
            case COLOR_SPEC:
                colorSpec(c, w, h);
                break;
            case LOG_LEVEL:
                logLevel(c, w, h);
                break;
            case VIEW_LOG:
                viewLog(c, w, h);
                break;
            case EXPORT_LOG:
                exportLog(c, w, h);
                break;
            case GROUP_CHAT:
                groupChat(c, cx, cy, w, h);
                break;
            case ABOUT:
                aboutInfo(c, cx, cy, w);
                break;
            case REPO:
                sourceRepo(c, w, h);
                break;
            case LICENSE:
                openLicense(c, w, h);
                break;
            default:
                sliders(c, w, h);
                break;
        }
    }

    private void house(Canvas c, float cx, float cy, float w, float h) {
        float s = w * 0.35f;
        float eave = cy - h * 0.02f;
        float apex = cy - h * 0.30f;
        float floor = cy + h * 0.28f;
        c.drawLine(cx - s, eave, cx, apex, paint);
        c.drawLine(cx + s, eave, cx, apex, paint);
        c.drawLine(cx - s, eave, cx - s, floor, paint);
        c.drawLine(cx + s, eave, cx + s, floor, paint);
        c.drawLine(cx - s, floor, cx + s, floor, paint);
    }

    private void radar(Canvas c, float cx, float cy, float w) {
        c.drawCircle(cx, cy, w * 0.20f, paint);
        c.drawCircle(cx, cy, w * 0.35f, paint);
        // 中心点实心：两圈都是描边，中间再空着就看不出圆心在哪。
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, w * 0.07f, paint);
    }

    /** 首页双色浅填充辅助：在轮廓下方铺一层 14% 不透明度的同色柔光底，提升图标层次感。 */
    private void fillSoftPath(Canvas c, Path path) {
        int savedColor = paint.getColor();
        Paint.Style savedStyle = paint.getStyle();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x24000000);
        c.drawPath(path, paint);
        paint.setColor(savedColor);
        paint.setStyle(savedStyle);
    }

    private void fillSoftRoundRect(Canvas c, float l, float t, float r, float b, float rx, float ry) {
        int savedColor = paint.getColor();
        Paint.Style savedStyle = paint.getStyle();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x24000000);
        c.drawRoundRect(l, t, r, b, rx, ry, paint);
        paint.setColor(savedColor);
        paint.setStyle(savedStyle);
    }

    private void fillSoftCircle(Canvas c, float cx, float cy, float r) {
        int savedColor = paint.getColor();
        Paint.Style savedStyle = paint.getStyle();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x24000000);
        c.drawCircle(cx, cy, r, paint);
        paint.setColor(savedColor);
        paint.setStyle(savedStyle);
    }

    /** 个性化：圆润调色盘与四颗色点。 */
    private void personalize(Canvas c, float cx, float cy, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.36f;
        fillSoftCircle(c, cx, cy, r);
        Path outline = new Path();
        RectF oval = new RectF(cx - r, cy - r, cx + r, cy + r);
        outline.arcTo(oval, 55f, 295f, true);
        outline.quadTo(cx + r * 0.92f, cy + r * 0.25f, cx + r * 0.42f, cy + r * 0.30f);
        outline.quadTo(cx + r * 0.12f, cy + r * 0.32f, cx + r * 0.22f, cy + r * 0.62f);
        outline.quadTo(cx + r * 0.32f, cy + r * 0.90f, cx + r * 0.56f, cy + r * 0.82f);
        c.drawPath(outline, paint);

        paint.setStyle(Paint.Style.FILL);
        float dr = w * 0.055f;
        c.drawCircle(cx - w * 0.16f, cy - h * 0.06f, dr, paint);
        c.drawCircle(cx - w * 0.04f, cy - h * 0.18f, dr, paint);
        c.drawCircle(cx + w * 0.13f, cy - h * 0.14f, dr, paint);
        c.drawCircle(cx - w * 0.13f, cy + h * 0.12f, dr, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** 语言：地球仪轮廓 + 经纬弧线。 */
    private void language(Canvas c, float cx, float cy, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.36f;
        fillSoftCircle(c, cx, cy, r);
        c.drawCircle(cx, cy, r, paint);
        c.drawLine(cx - r, cy, cx + r, cy, paint);
        c.drawOval(new RectF(cx - r * 0.48f, cy - r, cx + r * 0.48f, cy + r), paint);
        c.drawLine(cx - r * 0.84f, cy - r * 0.44f, cx + r * 0.84f, cy - r * 0.44f, paint);
        c.drawLine(cx - r * 0.84f, cy + r * 0.44f, cx + r * 0.84f, cy + r * 0.44f, paint);
    }

    /** 颜色模式：对比半圆（浅色/深色）。 */
    private void colorMode(Canvas c, float cx, float cy, float w) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.35f;
        fillSoftCircle(c, cx, cy, r);
        c.drawCircle(cx, cy, r, paint);
        RectF inner = new RectF(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f);
        paint.setStyle(Paint.Style.FILL);
        c.drawArc(inner, -90f, 180f, true, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** 界面风格：双层圆角窗口卡片。 */
    private void uiStyle(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.11f;
        fillSoftRoundRect(c, w * 0.16f, h * 0.24f, w * 0.70f, h * 0.80f, r, r);
        c.drawRoundRect(w * 0.16f, h * 0.24f, w * 0.70f, h * 0.80f, r, r, paint);
        Path back = new Path();
        back.moveTo(w * 0.32f, h * 0.24f);
        back.lineTo(w * 0.32f, h * 0.18f);
        back.quadTo(w * 0.32f, h * 0.14f, w * 0.38f, h * 0.14f);
        back.lineTo(w * 0.78f, h * 0.14f);
        back.quadTo(w * 0.84f, h * 0.14f, w * 0.84f, h * 0.20f);
        back.lineTo(w * 0.84f, h * 0.62f);
        back.quadTo(w * 0.84f, h * 0.68f, w * 0.78f, h * 0.68f);
        back.lineTo(w * 0.70f, h * 0.68f);
        c.drawPath(back, paint);
        c.drawLine(w * 0.28f, h * 0.42f, w * 0.58f, h * 0.42f, paint);
        c.drawLine(w * 0.28f, h * 0.58f, w * 0.48f, h * 0.58f, paint);
    }

    /** 底栏模式：圆角屏框 + 底部悬浮胶囊条。 */
    private void navBar(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.13f;
        fillSoftRoundRect(c, w * 0.15f, h * 0.18f, w * 0.85f, h * 0.82f, r, r);
        c.drawRoundRect(w * 0.15f, h * 0.18f, w * 0.85f, h * 0.82f, r, r, paint);
        float pillH = h * 0.14f;
        c.drawRoundRect(w * 0.27f, h * 0.58f, w * 0.73f, h * 0.58f + pillH,
                pillH / 2f, pillH / 2f, paint);
    }

    /** 全局模糊：晶莹水滴轮廓 + 内部折射高光。 */
    private void blur(Canvas c, float cx, float cy, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        Path drop = new Path();
        drop.moveTo(cx, h * 0.14f);
        drop.cubicTo(cx + w * 0.30f, h * 0.44f, cx + w * 0.34f, h * 0.66f, cx + w * 0.24f, h * 0.76f);
        drop.cubicTo(cx + w * 0.12f, h * 0.88f, cx - w * 0.12f, h * 0.88f, cx - w * 0.24f, h * 0.76f);
        drop.cubicTo(cx - w * 0.34f, h * 0.66f, cx - w * 0.30f, h * 0.44f, cx, h * 0.14f);
        drop.close();
        fillSoftPath(c, drop);
        c.drawPath(drop, paint);
        Path shine = new Path();
        shine.moveTo(cx - w * 0.13f, h * 0.62f);
        shine.quadTo(cx - w * 0.12f, h * 0.72f, cx - w * 0.02f, h * 0.74f);
        c.drawPath(shine, paint);
    }

    /** 色彩风格：三枚交叠色环。 */
    private void colorStyle(Canvas c, float cx, float cy, float w) {
        paint.setStrokeWidth(w * 0.08f);
        float r = w * 0.20f;
        float topY = cy - w * 0.14f;
        float botY = cy + w * 0.13f;
        float dx = w * 0.16f;
        fillSoftCircle(c, cx, topY, r);
        fillSoftCircle(c, cx - dx, botY, r);
        fillSoftCircle(c, cx + dx, botY, r);
        c.drawCircle(cx, topY, r, paint);
        c.drawCircle(cx - dx, botY, r, paint);
        c.drawCircle(cx + dx, botY, r, paint);
    }

    /** 色彩标准：圆角方框内的色阶条与校准刻度。 */
    private void colorSpec(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.12f;
        fillSoftRoundRect(c, w * 0.16f, h * 0.16f, w * 0.84f, h * 0.84f, r, r);
        c.drawRoundRect(w * 0.16f, h * 0.16f, w * 0.84f, h * 0.84f, r, r, paint);
        c.drawLine(w * 0.31f, h * 0.66f, w * 0.31f, h * 0.50f, paint);
        c.drawLine(w * 0.50f, h * 0.66f, w * 0.50f, h * 0.34f, paint);
        c.drawLine(w * 0.69f, h * 0.66f, w * 0.69f, h * 0.42f, paint);
    }

    /** 日志级别：三条递减过滤横线。 */
    private void logLevel(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.085f);
        fillSoftRoundRect(c, w * 0.14f, h * 0.20f, w * 0.86f, h * 0.80f, w * 0.14f, w * 0.14f);
        c.drawLine(w * 0.18f, h * 0.30f, w * 0.82f, h * 0.30f, paint);
        c.drawLine(w * 0.28f, h * 0.50f, w * 0.72f, h * 0.50f, paint);
        c.drawLine(w * 0.39f, h * 0.70f, w * 0.61f, h * 0.70f, paint);
    }

    /** 查看日志：圆角文档页 + 三行日志条纹。 */
    private void viewLog(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.11f;
        fillSoftRoundRect(c, w * 0.21f, h * 0.14f, w * 0.79f, h * 0.86f, r, r);
        c.drawRoundRect(w * 0.21f, h * 0.14f, w * 0.79f, h * 0.86f, r, r, paint);
        c.drawLine(w * 0.34f, h * 0.36f, w * 0.66f, h * 0.36f, paint);
        c.drawLine(w * 0.34f, h * 0.52f, w * 0.66f, h * 0.52f, paint);
        c.drawLine(w * 0.34f, h * 0.68f, w * 0.54f, h * 0.68f, paint);
    }

    /** 导出日志：圆角托盘 + 右上导出箭头。 */
    private void exportLog(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.11f;
        fillSoftRoundRect(c, w * 0.18f, h * 0.26f, w * 0.74f, h * 0.84f, r, r);
        Path box = new Path();
        box.moveTo(w * 0.52f, h * 0.26f);
        box.lineTo(w * 0.27f, h * 0.26f);
        box.quadTo(w * 0.18f, h * 0.26f, w * 0.18f, h * 0.35f);
        box.lineTo(w * 0.18f, h * 0.75f);
        box.quadTo(w * 0.18f, h * 0.84f, w * 0.27f, h * 0.84f);
        box.lineTo(w * 0.65f, h * 0.84f);
        box.quadTo(w * 0.74f, h * 0.84f, w * 0.74f, h * 0.75f);
        box.lineTo(w * 0.74f, h * 0.48f);
        c.drawPath(box, paint);

        c.drawLine(w * 0.48f, h * 0.52f, w * 0.82f, h * 0.18f, paint);
        Path head = new Path();
        head.moveTo(w * 0.60f, h * 0.18f);
        head.lineTo(w * 0.82f, h * 0.18f);
        head.lineTo(w * 0.82f, h * 0.40f);
        c.drawPath(head, paint);
    }

    /** 加入群聊：圆润对话气泡与三颗消息点。 */
    private void groupChat(Canvas c, float cx, float cy, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        Path bubble = new Path();
        float l = w * 0.15f, t = h * 0.18f, r = w * 0.85f, b = h * 0.72f;
        float cr = w * 0.16f;
        bubble.moveTo(l + cr, t);
        bubble.lineTo(r - cr, t);
        bubble.quadTo(r, t, r, t + cr);
        bubble.lineTo(r, b - cr);
        bubble.quadTo(r, b, r - cr, b);
        bubble.lineTo(w * 0.42f, b);
        bubble.lineTo(w * 0.24f, h * 0.85f);
        bubble.lineTo(w * 0.28f, b);
        bubble.lineTo(l + cr, b);
        bubble.quadTo(l, b, l, b - cr);
        bubble.lineTo(l, t + cr);
        bubble.quadTo(l, t, l + cr, t);
        bubble.close();
        fillSoftPath(c, bubble);
        c.drawPath(bubble, paint);

        paint.setStyle(Paint.Style.FILL);
        float dr = w * 0.048f;
        float dotY = (t + b) * 0.5f;
        c.drawCircle(cx - w * 0.15f, dotY, dr, paint);
        c.drawCircle(cx, dotY, dr, paint);
        c.drawCircle(cx + w * 0.15f, dotY, dr, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** 关于：圆圈信息标志 i。 */
    private void aboutInfo(Canvas c, float cx, float cy, float w) {
        paint.setStrokeWidth(w * 0.082f);
        float r = w * 0.36f;
        fillSoftCircle(c, cx, cy, r);
        c.drawCircle(cx, cy, r, paint);
        c.drawLine(cx, cy - r * 0.05f, cx, cy + r * 0.46f, paint);
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy - r * 0.38f, w * 0.055f, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** 发送文件：圆角浅底托盘 + 轻盈向上箭头。 */
    private void send(Canvas c, float cx, float cy, float w, float h) {
        tray(c, cx, cy, w, h);
        arrowUp(c, cx, cy, w, h);
    }

    /** 接收文件：同尺寸圆角浅底托盘 + 镜像向下箭头落入托盘。 */
    private void receive(Canvas c, float cx, float cy, float w, float h) {
        tray(c, cx, cy, w, h);
        paint.setStrokeWidth(w * 0.082f);
        c.drawLine(cx, cy - h * 0.36f, cx, cy + h * 0.14f, paint);
        Path head = new Path();
        head.moveTo(cx - w * 0.18f, cy - h * 0.04f);
        head.lineTo(cx, cy + h * 0.15f);
        head.lineTo(cx + w * 0.18f, cy - h * 0.04f);
        c.drawPath(head, paint);
    }

    /** 通知与流体云：舒展曲线铃铛 + 柔光内填 + 顶部圆环 + 底部铃舌。 */
    private void bell(Canvas c, float cx, float cy, float w, float h) {
        float topY = cy - h * 0.28f;
        float bodyY = cy + h * 0.04f;
        float rimY = cy + h * 0.22f;
        Path body = new Path();
        body.moveTo(cx - w * 0.25f, bodyY);
        body.cubicTo(cx - w * 0.25f, topY - h * 0.04f, cx + w * 0.25f, topY - h * 0.04f,
                cx + w * 0.25f, bodyY);
        body.quadTo(cx + w * 0.27f, cy + h * 0.16f, cx + w * 0.34f, rimY);
        body.lineTo(cx - w * 0.34f, rimY);
        body.quadTo(cx - w * 0.27f, cy + h * 0.16f, cx - w * 0.25f, bodyY);
        body.close();
        fillSoftPath(c, body);
        paint.setStrokeWidth(w * 0.082f);
        c.drawPath(body, paint);
        // 顶部小挂耳
        c.drawLine(cx, topY - h * 0.09f, cx, topY - h * 0.02f, paint);
        // 底部圆润铃舌
        RectF clapper = new RectF(cx - w * 0.11f, rimY - h * 0.02f, cx + w * 0.11f, rimY + h * 0.16f);
        c.drawArc(clapper, 20f, 140f, false, paint);
    }

    /** 收发共用：底部圆润的 U 型托盘，内铺柔光底色。 */
    private void tray(Canvas c, float cx, float cy, float w, float h) {
        float left = cx - w * 0.31f;
        float right = cx + w * 0.31f;
        float top = cy + h * 0.06f;
        float bottom = cy + h * 0.35f;
        float r = w * 0.12f;

        Path fill = new Path();
        fill.moveTo(left, top);
        fill.lineTo(left, bottom - r);
        fill.quadTo(left, bottom, left + r, bottom);
        fill.lineTo(right - r, bottom);
        fill.quadTo(right, bottom, right, bottom - r);
        fill.lineTo(right, top);
        fill.close();
        fillSoftPath(c, fill);

        Path stroke = new Path();
        stroke.moveTo(left, top);
        stroke.lineTo(left, bottom - r);
        stroke.quadTo(left, bottom, left + r, bottom);
        stroke.lineTo(right - r, bottom);
        stroke.quadTo(right, bottom, right, bottom - r);
        stroke.lineTo(right, top);
        paint.setStrokeWidth(w * 0.082f);
        c.drawPath(stroke, paint);
    }

    /** 发送箭头：与接收箭头严格等高对称。 */
    private void arrowUp(Canvas c, float cx, float cy, float w, float h) {
        paint.setStrokeWidth(w * 0.082f);
        c.drawLine(cx, cy + h * 0.15f, cx, cy - h * 0.35f, paint);
        Path head = new Path();
        head.moveTo(cx - w * 0.18f, cy - h * 0.16f);
        head.lineTo(cx, cy - h * 0.35f);
        head.lineTo(cx + w * 0.18f, cy - h * 0.16f);
        c.drawPath(head, paint);
    }

    /** 盾牌（LSPosed 框架 / 安全补丁）：平滑双肩徽章盾 + 柔光底色；check 为真画勾，否则画四角菱形核心。 */
    private void shield(Canvas c, float cx, float cy, float w, float h, boolean check) {
        Path path = new Path();
        path.moveTo(cx, cy - h * 0.40f);
        path.cubicTo(cx + w * 0.16f, cy - h * 0.38f, cx + w * 0.28f, cy - h * 0.30f,
                cx + w * 0.35f, cy - h * 0.23f);
        path.lineTo(cx + w * 0.35f, cy + h * 0.04f);
        path.cubicTo(cx + w * 0.35f, cy + h * 0.26f, cx + w * 0.16f, cy + h * 0.37f,
                cx, cy + h * 0.42f);
        path.cubicTo(cx - w * 0.16f, cy + h * 0.37f, cx - w * 0.35f, cy + h * 0.26f,
                cx - w * 0.35f, cy + h * 0.04f);
        path.lineTo(cx - w * 0.35f, cy - h * 0.23f);
        path.cubicTo(cx - w * 0.28f, cy - h * 0.30f, cx - w * 0.16f, cy - h * 0.38f,
                cx, cy - h * 0.40f);
        path.close();

        fillSoftPath(c, path);
        paint.setStrokeWidth(w * 0.082f);
        c.drawPath(path, paint);

        if (check) {
            Path tick = new Path();
            tick.moveTo(cx - w * 0.15f, cy + h * 0.01f);
            tick.lineTo(cx - w * 0.04f, cy + h * 0.12f);
            tick.lineTo(cx + w * 0.17f, cy - h * 0.11f);
            paint.setStrokeWidth(w * 0.082f);
            c.drawPath(tick, paint);
            return;
        }
        // 精致菱形星芒核心
        Path diamond = new Path();
        float dr = w * 0.14f;
        diamond.moveTo(cx, cy - dr);
        diamond.quadTo(cx + dr * 0.18f, cy - dr * 0.18f, cx + dr, cy);
        diamond.quadTo(cx + dr * 0.18f, cy + dr * 0.18f, cx, cy + dr);
        diamond.quadTo(cx - dr * 0.18f, cy + dr * 0.18f, cx - dr, cy);
        diamond.quadTo(cx - dr * 0.18f, cy - dr * 0.18f, cx, cy - dr);
        diamond.close();
        paint.setStyle(Paint.Style.FILL);
        c.drawPath(diamond, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** root 权限：圆润终端窗口 + 柔光屏底 + 居中 >_ 命令提示符。 */
    private void terminal(Canvas c, float cx, float cy, float w, float h) {
        float l = w * 0.11f, t = h * 0.16f, r = w * 0.89f, b = h * 0.84f;
        float rad = w * 0.18f;
        fillSoftRoundRect(c, l, t, r, b, rad, rad);
        paint.setStrokeWidth(w * 0.082f);
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
        Path chevron = new Path();
        chevron.moveTo(cx - w * 0.21f, cy - h * 0.10f);
        chevron.lineTo(cx - w * 0.08f, cy + h * 0.01f);
        chevron.lineTo(cx - w * 0.21f, cy + h * 0.12f);
        paint.setStrokeWidth(w * 0.078f);
        c.drawPath(chevron, paint);
        c.drawLine(cx + w * 0.02f, cy + h * 0.12f, cx + w * 0.23f, cy + h * 0.12f, paint);
    }

    /** 设备型号：纤细全面屏手机 + 柔光屏幕 + 顶部听筒点 + 底部手势条。 */
    private void phone(Canvas c, float cx, float w, float h) {
        float l = w * 0.22f, t = h * 0.08f, r = w * 0.78f, b = h * 0.92f;
        float rad = w * 0.15f;
        fillSoftRoundRect(c, l, t, r, b, rad, rad);
        paint.setStrokeWidth(w * 0.082f);
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
        paint.setStrokeWidth(w * 0.072f);
        c.drawLine(cx - w * 0.06f, h * 0.21f, cx + w * 0.06f, h * 0.21f, paint);
        c.drawLine(cx - w * 0.11f, h * 0.79f, cx + w * 0.11f, h * 0.79f, paint);
    }

    /** 版本号：圆角信息铭牌 + 柔光底 + 左侧小标识方块 + 右侧两条信息横线。 */
    private void card(Canvas c, float w, float h) {
        float l = w * 0.10f, t = h * 0.20f, r = w * 0.90f, b = h * 0.80f;
        float rad = w * 0.16f;
        fillSoftRoundRect(c, l, t, r, b, rad, rad);
        paint.setStrokeWidth(w * 0.082f);
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
        // 左侧徽标小方格
        paint.setStyle(Paint.Style.FILL);
        c.drawRoundRect(w * 0.22f, h * 0.36f, w * 0.38f, h * 0.64f,
                w * 0.05f, w * 0.05f, paint);
        paint.setStyle(Paint.Style.STROKE);
        // 右侧双横线
        paint.setStrokeWidth(w * 0.075f);
        c.drawLine(w * 0.48f, h * 0.42f, w * 0.77f, h * 0.42f, paint);
        c.drawLine(w * 0.48f, h * 0.59f, w * 0.68f, h * 0.59f, paint);
    }

    /** 处理器：精致 SoC 芯片（8 针均衡分布 + 柔光封装 + 内核方芯）。 */
    private void chip(Canvas c, float cx, float cy, float w, float h) {
        float l = w * 0.25f, t = h * 0.25f, r = w * 0.75f, b = h * 0.75f;
        float rad = w * 0.11f;
        fillSoftRoundRect(c, l, t, r, b, rad, rad);
        paint.setStrokeWidth(w * 0.08f);
        c.drawRoundRect(l, t, r, b, rad, rad, paint);
        // 每边 2 根对称针脚，22dp 下清晰舒朗不粘连
        paint.setStrokeWidth(w * 0.075f);
        float[] pins = {0.39f, 0.61f};
        for (float p : pins) {
            c.drawLine(w * p, h * 0.11f, w * p, t, paint);
            c.drawLine(w * p, b, w * p, h * 0.89f, paint);
            c.drawLine(w * 0.11f, h * p, l, h * p, paint);
            c.drawLine(r, h * p, w * 0.89f, h * p, paint);
        }
        // 中央核心晶粒
        paint.setStyle(Paint.Style.FILL);
        c.drawRoundRect(cx - w * 0.10f, cy - h * 0.10f, cx + w * 0.10f, cy + h * 0.10f,
                w * 0.04f, w * 0.04f, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** ColorOS 版本：三层悬浮琉璃叠片（圆角等距顶面 + 两层系统托层）。 */
    private void coloros(Canvas c, float w, float h) {
        float sx = w / 24f;
        float sy = h / 24f;
        Path top = new Path();
        top.moveTo(10.8f * sx, 4.2f * sy);
        top.quadTo(12.0f * sx, 3.6f * sy, 13.2f * sx, 4.2f * sy);
        top.lineTo(19.4f * sx, 7.3f * sy);
        top.quadTo(20.6f * sx, 7.9f * sy, 19.4f * sx, 8.5f * sy);
        top.lineTo(13.2f * sx, 11.6f * sy);
        top.quadTo(12.0f * sx, 12.2f * sy, 10.8f * sx, 11.6f * sy);
        top.lineTo(4.6f * sx, 8.5f * sy);
        top.quadTo(3.4f * sx, 7.9f * sy, 4.6f * sx, 7.3f * sy);
        top.close();
        fillSoftPath(c, top);

        paint.setStrokeWidth(w * 0.078f);
        c.drawPath(top, paint);

        Path mid = new Path();
        mid.moveTo(4.4f * sx, 12.5f * sy);
        mid.lineTo(10.8f * sx, 15.7f * sy);
        mid.quadTo(12.0f * sx, 16.3f * sy, 13.2f * sx, 15.7f * sy);
        mid.lineTo(19.6f * sx, 12.5f * sy);
        c.drawPath(mid, paint);

        Path bot = new Path();
        bot.moveTo(4.4f * sx, 16.6f * sy);
        bot.lineTo(10.8f * sx, 19.8f * sy);
        bot.quadTo(12.0f * sx, 20.4f * sy, 13.2f * sx, 19.8f * sy);
        bot.lineTo(19.6f * sx, 16.6f * sy);
        c.drawPath(bot, paint);
    }

    /** Android 版本：柔和半圆机器人头 + 柔光填充 + 对称触角与双眸。 */
    private void android(Canvas c, float cx, float cy, float w, float h) {
        float r = w * 0.35f;
        float baseY = cy + h * 0.22f;
        RectF dome = new RectF(cx - r, baseY - r, cx + r, baseY + r);
        Path head = new Path();
        head.arcTo(dome, 180f, 180f, true);
        head.close();
        fillSoftPath(c, head);

        paint.setStrokeWidth(w * 0.082f);
        c.drawPath(head, paint);
        paint.setStrokeWidth(w * 0.075f);
        c.drawLine(cx - w * 0.18f, baseY - r * 0.86f, cx - w * 0.30f, baseY - r * 1.24f, paint);
        c.drawLine(cx + w * 0.18f, baseY - r * 0.86f, cx + w * 0.30f, baseY - r * 1.24f, paint);
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(cx - w * 0.13f, baseY - r * 0.36f, w * 0.048f, paint);
        c.drawCircle(cx + w * 0.13f, baseY - r * 0.36f, w * 0.048f, paint);
        paint.setStyle(Paint.Style.STROKE);
    }

    /** 内核版本：六齿精密齿轮 + 柔光环体 + 中心轴孔。 */
    private void gear(Canvas c, float cx, float cy, float w) {
        float outerR = w * 0.26f;
        int savedColor = paint.getColor();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x24000000);
        c.drawCircle(cx, cy, outerR, paint);
        paint.setColor(savedColor);
        paint.setStyle(Paint.Style.STROKE);

        paint.setStrokeWidth(w * 0.082f);
        c.drawCircle(cx, cy, outerR, paint);
        paint.setStrokeWidth(w * 0.095f);
        for (int i = 0; i < 6; i++) {
            double a = Math.toRadians(i * 60 - 90);
            float dx = (float) Math.cos(a), dy = (float) Math.sin(a);
            c.drawLine(cx + dx * w * 0.27f, cy + dy * w * 0.27f,
                    cx + dx * w * 0.39f, cy + dy * w * 0.39f, paint);
        }
        paint.setStrokeWidth(w * 0.075f);
        c.drawCircle(cx, cy, w * 0.10f, paint);
    }

    private void sliders(Canvas c, float w, float h) {
        float[] knob = {0.28f, 0.62f, 0.40f};
        for (int i = 0; i < 3; i++) {
            float y = h * (0.25f + 0.25f * i);
            c.drawLine(w * 0.15f, y, w * 0.85f, y, paint);
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(w * knob[i], y, w * 0.10f, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
    }

    /** 关于「源代码仓库」：柔光背景框 + 清晰 </> 代码符号。 */
    private void sourceRepo(Canvas c, float w, float h) {
        int savedColor = paint.getColor();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x1E000000);
        c.drawRoundRect(w * 0.12f, h * 0.18f, w * 0.88f, h * 0.82f, w * 0.18f, w * 0.18f, paint);
        paint.setColor(savedColor);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(w * 0.085f);

        Path left = new Path();
        left.moveTo(w * 0.34f, h * 0.36f);
        left.lineTo(w * 0.19f, h * 0.50f);
        left.lineTo(w * 0.34f, h * 0.64f);
        c.drawPath(left, paint);

        Path right = new Path();
        right.moveTo(w * 0.66f, h * 0.36f);
        right.lineTo(w * 0.81f, h * 0.50f);
        right.lineTo(w * 0.66f, h * 0.64f);
        c.drawPath(right, paint);

        c.drawLine(w * 0.56f, h * 0.30f, w * 0.44f, h * 0.70f, paint);
        paint.setStrokeWidth(w * 0.08f);
    }

    /** 关于「开源许可」：圆角许可证书文档 + 条文线 + 右下角徽章印记。 */
    private void openLicense(Canvas c, float w, float h) {
        int savedColor = paint.getColor();
        paint.setStyle(Paint.Style.FILL);
        paint.setColor((savedColor & 0x00FFFFFF) | 0x1E000000);
        c.drawRoundRect(w * 0.20f, h * 0.14f, w * 0.80f, h * 0.86f, w * 0.12f, w * 0.12f, paint);
        paint.setColor(savedColor);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(w * 0.08f);
        c.drawRoundRect(w * 0.20f, h * 0.14f, w * 0.80f, h * 0.86f, w * 0.12f, w * 0.12f, paint);

        paint.setStrokeWidth(w * 0.072f);
        c.drawLine(w * 0.33f, h * 0.33f, w * 0.67f, h * 0.33f, paint);
        c.drawLine(w * 0.33f, h * 0.47f, w * 0.56f, h * 0.47f, paint);

        c.drawCircle(w * 0.60f, h * 0.66f, w * 0.095f, paint);
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(w * 0.60f, h * 0.66f, w * 0.036f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(w * 0.08f);
    }

    // ------------------------------------------------- 底栏三个（22dp 专用）

    /**
     * 房子：带着圆角五边形轮廓和一道门。
     *
     * <p>不用直角折线拼五条边，是因为 22dp 下一个尖角只有不到 1dp 的余地，抗锯齿会把它磨圆成
     * 一颗糊掉的点；每只角用一段二次曲线收圆之后，轮廓在小尺寸下仍然是「一眼看出是屋顶」的
     * 形状。门是最后加的：没有门，这个轮廓在 22dp 下也像一支向上的箭头。
     */
    private void navHome(Canvas c, float w, float h) {
        float[] xs = {0.15f * w, 0.15f * w, 0.50f * w, 0.85f * w, 0.85f * w};
        float[] ys = {0.885f * h, 0.44f * h, 0.135f * h, 0.44f * h, 0.885f * h};
        roundedPolygon(c, xs, ys, w * 0.09f);

        paint.setStrokeWidth(w * 0.075f);
        c.drawRoundRect(0.395f * w, 0.635f * h, 0.605f * w, 0.885f * h,
                w * 0.03f, w * 0.03f, paint);
        paint.setStrokeWidth(w * 0.08f);
    }

    /**
     * 三条滑杆：功能页全是开关。
     *
     * <p>滑杆比「一堆方格子」好在不用解释：一条线加一颗拨到不同位置的圆点，本身就是这一页
     * 在做的事。三颗圆点刻意错开，读起来是「可以调」，而不是一条被切了三段的横线。
     */
    private void navSwitches(Canvas c, float w, float h) {
        paint.setStrokeWidth(w * 0.075f);
        float[] rows = {0.25f, 0.50f, 0.75f};
        float[] knobs = {0.665f, 0.355f, 0.575f};
        for (int i = 0; i < rows.length; i++) {
            float y = h * rows[i];
            c.drawLine(w * 0.13f, y, w * 0.87f, y, paint);
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(w * knobs[i], y, w * 0.105f, paint);
            paint.setStyle(Paint.Style.STROKE);
        }
        paint.setStrokeWidth(w * 0.08f);
    }

    /**
     * 齿轮：一圈轮缘、八颗齿、中间一个轴孔。
     *
     * <p>齿比轮缘粗（0.11w 对 0.085w）：一样粗的话，八条短线加一个圆在 22dp 下读起来是太阳，
     * 粗一档才会先看到「凸出来的齿」，再看到那个圆。
     */
    private void navGear(Canvas c, float cx, float cy, float w) {
        paint.setStrokeWidth(w * 0.085f);
        c.drawCircle(cx, cy, w * 0.20f, paint);
        paint.setStrokeWidth(w * 0.11f);
        for (int i = 0; i < 8; i++) {
            double a = Math.toRadians(i * 45 + 22.5);
            float dx = (float) Math.cos(a), dy = (float) Math.sin(a);
            c.drawLine(cx + dx * w * 0.225f, cy + dy * w * 0.225f,
                    cx + dx * w * 0.365f, cy + dy * w * 0.365f, paint);
        }
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, w * 0.065f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(w * 0.08f);
    }

    /**
     * 把一串顶点连成圆角多边形：每只角用一段二次曲线收圆，半径向内退的距离不超过邻边的一半。
     *
     * <p>顶点按顺序给（顺逆都行），内部自动闭合。
     */
    private void roundedPolygon(Canvas c, float[] xs, float[] ys, float radius) {
        int n = xs.length;
        Path path = new Path();
        for (int i = 0; i < n; i++) {
            int prev = (i + n - 1) % n;
            int next = (i + 1) % n;
            float bx = xs[i], by = ys[i];
            float ax = xs[prev], ay = ys[prev];
            float dx = xs[next], dy = ys[next];
            float l1 = (float) Math.hypot(ax - bx, ay - by);
            float l2 = (float) Math.hypot(dx - bx, dy - by);
            if (l1 < 0.001f || l2 < 0.001f) {
                continue;
            }
            float r = Math.min(radius, Math.min(l1, l2) / 2f);
            float inX = bx + (ax - bx) / l1 * r;
            float inY = by + (ay - by) / l1 * r;
            float outX = bx + (dx - bx) / l2 * r;
            float outY = by + (dy - by) / l2 * r;
            if (path.isEmpty()) {
                path.moveTo(inX, inY);
            } else {
                path.lineTo(inX, inY);
            }
            path.quadTo(bx, by, outX, outY);
        }
        path.close();
        c.drawPath(path, paint);
    }
}
