package com.oshare.airdrop.send;

import com.oshare.airdrop.R;
import com.oshare.airdrop.SendActivity;
import com.oshare.airdrop.net.DeviceKind;
import com.oshare.airdrop.ui.Ui;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.view.View;

/**
 * 发送页的自绘视图（评审拆分路线：SendPanel 的一部分，从 {@code SendActivity} 的
 * 内部类切出来）。
 *
 * <p>它们只读三样东西——明暗、密度、accent 色——全部在构造时给定，不再翻 Activity 的
 * 常量表。Radar 在拖动面板时也照常转（2026-12-08 起）：拖动时内容是一个硬件层，HWUI 只重绘
 * 层里的脏区，雷达那一块 180dp 见方的区域代价很小。
 */
public final class SendViews {

    private SendViews() {
    }

    /** 圆头像：按设备类型绘制矢量图标 + 一圈进度环。 */
    public static final class Nick extends View {
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;
        private DeviceKind kind;
        private Drawable icon;
        private float progress;

        public Nick(Context host, DeviceKind kind, float density, int accent) {
            super(host);
            this.density = density;
            this.kind = kind == null ? DeviceKind.OTHER : kind;
            this.icon = loadIcon(host, this.kind);
            ring.setColor(accent);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(density, 3));
            ring.setStrokeCap(Paint.Cap.ROUND);
        }

        public void kind(DeviceKind next) {
            DeviceKind resolved = next == null ? DeviceKind.OTHER : next;
            if (resolved == kind) {
                return;
            }
            kind = resolved;
            icon = loadIcon(getContext(), kind);
            invalidate();
        }

        public void progress(float value) {
            float next = Math.max(0f, Math.min(1f, value));
            if (next == progress) {
                return;
            }
            progress = next;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float radius = Math.min(w, h) / 2f - Ui.dp(density, 4);
            float cx = w / 2f;
            float cy = h / 2f;

            if (icon != null) {
                icon.setBounds(
                        Math.round(cx - radius),
                        Math.round(cy - radius),
                        Math.round(cx + radius),
                        Math.round(cy + radius));
                icon.draw(canvas);
            }

            if (progress > 0f) {
                box.set(cx - radius, cy - radius, cx + radius, cy + radius);
                canvas.drawArc(box, -90f, 360f * progress, false, ring);
            }
        }

        private static Drawable loadIcon(Context context, DeviceKind kind) {
            int resId;
            switch (kind) {
                case IPHONE:
                    resId = R.drawable.ic_peer_iphone;
                    break;
                case IPAD:
                    resId = R.drawable.ic_peer_ipad;
                    break;
                case MACBOOK:
                    resId = R.drawable.ic_peer_macbook;
                    break;
                case IMAC:
                    resId = R.drawable.ic_peer_imac;
                    break;
                case OTHER:
                default:
                    resId = R.drawable.ic_peer_other;
                    break;
            }
            return context.getDrawable(resId);
        }
    }

    /**
     * 搜索态的雷达。由外到内五层：
     *
     * <ol>
     *   <li>三圈发丝细的刻度环（静止，只给出「这是雷达」的骨架）；</li>
     *   <li>几个光点：按顺时针依次点亮、再慢慢暗下去，像「零星收到了什么」；</li>
     *   <li>两圈从圆盘边缘向外扩散、逐渐变淡变细的涟漪，相位差半圈；</li>
     *   <li>中心圆盘：左上亮、右下深的径向渐变 + 外圈柔光 + 顶部极细高光，里面是手机线稿。</li>
     * </ol>
     *
     * <p>不画旋转扫描扇（用户 2026-12-08 要求去掉）。动画按真实时间（{@link SystemClock#uptimeMillis()}）
     * 计算，掉帧时不会变慢，只会少画几帧。
     */
    public static final class Radar extends View {
        /** 光点依次点亮一轮的周期。 */
        private static final long BLIP_MS = 3600L;
        private static final long RIPPLE_MS = 2400L;
        /** 光点：角度（度，0 = 三点钟方向，顺时针）与半径（占刻度区的比例）。 */
        private static final float[][] BLIPS = {{38f, 0.62f}, {152f, 0.90f}, {246f, 0.44f}, {318f, 0.80f}};

        private final Paint guide = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint blip = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ripple = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint island = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;
        private final int accent;
        private final boolean light;
        private final long start = SystemClock.uptimeMillis();
        private float cx;
        private float cy;
        private float core;
        private float far;
        private boolean attached;
        /** 只保留一条心跳。多条并行就是「点一下之后越转越快」。 */
        private boolean scheduled;
        private final Runnable tick;

        public Radar(Context host, int accent, boolean light, float density) {
            super(host);
            this.density = density;
            this.accent = accent;
            this.light = light;
            this.tick = () -> {
                scheduled = false;
                if (attached) {
                    invalidate();
                }
            };
            guide.setStyle(Paint.Style.STROKE);
            guide.setStrokeWidth(Ui.dp(density, 0.8f));
            guide.setColor(withAlpha(accent, light ? 0.16f : 0.20f));
            ripple.setStyle(Paint.Style.STROKE);
            ripple.setStrokeWidth(Ui.dp(density, 1.2f));
            ripple.setColor(accent);
            blip.setColor(accent);
            rim.setStyle(Paint.Style.STROKE);
            rim.setStrokeWidth(Ui.dp(density, 1f));
            glyph.setColor(Color.WHITE);
            glyph.setStyle(Paint.Style.STROKE);
            glyph.setStrokeWidth(Ui.dp(density, 2.2f));
            glyph.setStrokeCap(Paint.Cap.ROUND);
            glyph.setStrokeJoin(Paint.Join.ROUND);
            island.setColor(Color.WHITE);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            cx = w / 2f;
            cy = h / 2f;
            core = Math.min(w, h) * 0.24f;
            far = Math.min(w, h) * 0.48f;
            if (far <= 0f) {
                return;
            }
            // 圆盘外的柔光：只在圆盘边缘外一小圈，由 accent 淡到透明。
            float glowR = core * 1.32f;
            glow.setShader(new RadialGradient(cx, cy, glowR,
                    new int[]{withAlpha(accent, light ? 0.30f : 0.42f), withAlpha(accent, 0f)},
                    new float[]{core / glowR, 1f}, Shader.TileMode.CLAMP));
            // 圆盘本体：光从左上来，左上偏亮、右下偏深，读起来是一颗微微鼓起的珠子。
            disc.setShader(new RadialGradient(cx - core * 0.35f, cy - core * 0.45f, core * 1.75f,
                    new int[]{mix(accent, Color.WHITE, 0.30f), accent, mix(accent, Color.BLACK, 0.22f)},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            // 圆盘描边：顶部一线白色高光，到中部消失，底部一线很淡的暗边。
            rim.setShader(new LinearGradient(cx, cy - core, cx, cy + core,
                    new int[]{0x80FFFFFF, 0x00FFFFFF, 0x00000000, 0x2E000000},
                    new float[]{0f, 0.42f, 0.70f, 1f}, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached = true;
            // 雷达一挂上窗口就自己起第一帧：呼吸环靠 onDraw 末尾自我续命，谁要是把那一次
            // invalidate 吞了（层切换、布局重排），从这一帧就能重新接上，不必等外部 wake。
            wake();
        }

        @Override
        protected void onDetachedFromWindow() {
            // 关掉自己的帧循环。这个 View 在每次发现设备、每次换主题时都会被丢掉，留下一个
            // 还在排队的 tick，等于每次换主题都多一条永不停止的心跳。
            attached = false;
            scheduled = false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }

        /**
         * 把心跳重新挂上，且**保证全机只有一条**。
         *
         * <p>呼吸环靠 {@link #onDraw} 末尾排下一帧自我续命。原来那里和这里都用
         * {@code postInvalidateDelayed(32)}：那是个每次调用都排一条独立 Runnable 的方法，
         * 谁都可以再排一条而彼此不知情。于是一次点击走 layer(false) 叫两遍、attach 再叫一遍，
         * 就有三条心跳同时跑，onDraw 各自续命——用户看到的就是「点过之后越转越快」。
         * 2026-11-25 改成统一走 {@link #schedule()}：一个 {@link #scheduled} 标志去重，
         * 谁叫都只在没有心跳时才排。
         *
         * <p>没有独立定时器，所以「暂停一次」就是把这条链剪断，而不是踩一脚刹车。剪断之后
         * 没有人再排，手指一抬环就停在那一圈——所以暂停的人必须负责叫醒，见
         * {@code SendPanel.layer(boolean)}。
         */
        public void wake() {
            schedule();
        }

        /** 排下一帧；已有心跳或未 attach 时不排。 */
        private void schedule() {
            if (scheduled || !attached) {
                return;
            }
            scheduled = true;
            postDelayed(tick, 32);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (far <= 0f) {
                return;
            }
            long now = SystemClock.uptimeMillis() - start;
            // 一个看不见的指针顺时针转：它经过某个光点的角度时，那个光点亮起。
            float angle = (now % BLIP_MS) * 360f / BLIP_MS;

            // 1. 刻度环：圆盘外两圈 + 最外一圈。
            float span = far - core;
            canvas.drawCircle(cx, cy, core + span * 0.40f, guide);
            canvas.drawCircle(cx, cy, core + span * 0.75f, guide);
            canvas.drawCircle(cx, cy, far, guide);

            // 2. 光点：指针经过后 0°→200° 之间由亮到灭。
            float dotR = Ui.dp(density, 2.6f);
            for (float[] spot : BLIPS) {
                float behind = ((angle - spot[0]) % 360f + 360f) % 360f;
                float life = 1f - behind / 200f;
                if (life <= 0f) {
                    continue;
                }
                double rad = Math.toRadians(spot[0]);
                float r = core + span * spot[1];
                float x = cx + (float) Math.cos(rad) * r;
                float y = cy + (float) Math.sin(rad) * r;
                float eased = life * life;
                blip.setAlpha((int) (60 * eased));
                canvas.drawCircle(x, y, dotR * 2.6f, blip);
                blip.setAlpha((int) (235 * eased));
                canvas.drawCircle(x, y, dotR, blip);
            }

            // 3. 两圈涟漪，相位差半圈：从圆盘边缘向外，越远越淡、越细。
            for (int index = 0; index < 2; index++) {
                float grown = ((now + index * RIPPLE_MS / 2) % RIPPLE_MS) / (float) RIPPLE_MS;
                float fade = 1f - grown;
                ripple.setAlpha((int) ((light ? 90 : 110) * fade * fade));
                ripple.setStrokeWidth(Ui.dp(density, 0.6f + 1.4f * fade));
                canvas.drawCircle(cx, cy, core + span * grown, ripple);
            }

            // 4. 中心圆盘：柔光 → 本体 → 描边高光 → 手机线稿。
            canvas.drawCircle(cx, cy, core * 1.32f, glow);
            canvas.drawCircle(cx, cy, core, disc);
            canvas.drawCircle(cx, cy, core - rim.getStrokeWidth() / 2f, rim);

            float phoneW = core * 0.50f;
            float phoneH = core * 0.86f;
            box.set(cx - phoneW / 2f, cy - phoneH / 2f, cx + phoneW / 2f, cy + phoneH / 2f);
            float corner = phoneW * 0.26f;
            canvas.drawRoundRect(box, corner, corner, glyph);
            // 灵动岛：一颗实心小胶囊，比一根横线更像手机。
            float pillW = phoneW * 0.30f;
            float pillH = Ui.dp(density, 2.6f);
            float pillTop = box.top + phoneH * 0.11f;
            box.set(cx - pillW / 2f, pillTop, cx + pillW / 2f, pillTop + pillH);
            canvas.drawRoundRect(box, pillH / 2f, pillH / 2f, island);

            // 拖动期间也照常转（用户 2026-12-08 要求）。统一走 schedule() 去重，绝不能在这里
            // 直接 postInvalidateDelayed——那会让每一次 wake 都多长出一条心跳。
            schedule();
        }

        private static int withAlpha(int color, float alpha) {
            int a = Math.max(0, Math.min(255, Math.round(alpha * 255f)));
            return (a << 24) | (color & 0x00FFFFFF);
        }

        /** 把 {@code color} 向 {@code toward} 混 {@code amount}（0..1），保持不透明。 */
        private static int mix(int color, int toward, float amount) {
            int r = Math.round(Color.red(color) + (Color.red(toward) - Color.red(color)) * amount);
            int g = Math.round(Color.green(color) + (Color.green(toward) - Color.green(color)) * amount);
            int b = Math.round(Color.blue(color) + (Color.blue(toward) - Color.blue(color)) * amount);
            return Color.rgb(r, g, b);
        }
    }

    /**
     * 圆形按钮的立体底：半透明圆底 + 上下两道极细高光（左右淡出）+ 极轻的上亮下暗。
     *
     * <p>高光用 SweepGradient 沿圆周铺：正上方最亮，正下方次之，左右两侧（0°、180°）完全透明，
     * 于是看到的是「顶部一弯亮边、底部一弯反光」，两侧自然消失，没有一整圈描边的生硬感。
     */
    public static final class BevelCircle extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int base;
        private final boolean light;
        private final float stroke;

        public BevelCircle(int base, boolean light, float density) {
            this.base = base;
            this.light = light;
            this.stroke = Ui.dp(density, 0.8f);
            fill.setColor(base);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(stroke);
        }

        @Override
        protected void onBoundsChange(android.graphics.Rect bounds) {
            float cx = bounds.exactCenterX();
            float cy = bounds.exactCenterY();
            float r = Math.min(bounds.width(), bounds.height()) / 2f;
            // 体积感：上半略提亮，下半略压暗，幅度很小，只是让圆底不再像一张平贴纸。
            shade.setShader(new LinearGradient(cx, cy - r, cx, cy + r,
                    new int[]{light ? 0x33FFFFFF : 0x1AFFFFFF, 0x00FFFFFF, 0x00000000,
                            light ? 0x0F000000 : 0x24000000},
                    new float[]{0f, 0.45f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            // 0° = 三点钟，顺时针：90° 正下，270° 正上。
            int top = light ? 0xF2FFFFFF : 0x8CFFFFFF;
            int bottom = light ? 0x66FFFFFF : 0x38FFFFFF;
            line.setShader(new SweepGradient(cx, cy,
                    new int[]{0x00FFFFFF, bottom, 0x00FFFFFF, top, 0x00FFFFFF},
                    new float[]{0.04f, 0.25f, 0.46f, 0.75f, 0.96f}));
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect b = getBounds();
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float r = Math.min(b.width(), b.height()) / 2f;
            canvas.drawCircle(cx, cy, r, fill);
            canvas.drawCircle(cx, cy, r, shade);
            canvas.drawCircle(cx, cy, r - stroke / 2f, line);
        }

        @Override
        public void setAlpha(int alpha) {
            fill.setAlpha(Color.alpha(base) * alpha / 255);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter filter) {
            fill.setColorFilter(filter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }

        @Override
        public void getOutline(android.graphics.Outline outline) {
            outline.setOval(getBounds());
        }
    }

    /**
     * 浅色模式下返回键外圈的单层柔护阴影：沿 {@link BevelCircle} 的上下高光淡化分布
     * （顶部最实、底部次之、左右自然淡出），仅做一次高斯柔化并用 {@code clipOutPath}
     * 挖空圆内区域，避免多层叠影或把 75% 半透圆底压暗。
     */
    public static final class BevelHalo extends View {
        private static final float PAD_DP = 12f;
        private final int padPx;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path innerPath = new Path();

        public BevelHalo(Context host, float density) {
            super(host);
            this.padPx = padPx(density);
            paint.setStyle(Paint.Style.FILL);
            paint.setMaskFilter(new BlurMaskFilter(
                    Ui.dp(density, 6f), BlurMaskFilter.Blur.NORMAL));
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        public static int padPx(float density) {
            return Math.round(Ui.dp(density, PAD_DP));
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            float cx = w / 2f;
            float cy = h / 2f;
            float r = Math.min(w, h) / 2f - padPx;
            innerPath.reset();
            if (r <= 0f) {
                return;
            }
            innerPath.addCircle(cx, cy, r, Path.Direction.CW);
            // 与 BevelCircle 的 SweepGradient 光效角度完全对齐：
            // 270°（0.75）正上最强、90°（0.25）正下次之，左右两侧（0°/180°）自然淡出到透明。
            paint.setShader(new SweepGradient(cx, cy,
                    new int[]{0x00000000, 0x1F000000, 0x00000000, 0x2E000000, 0x00000000},
                    new float[]{0.04f, 0.25f, 0.46f, 0.75f, 0.96f}));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = Math.min(w, h) / 2f - padPx;
            if (r <= 0f) {
                return;
            }
            canvas.save();
            canvas.clipOutPath(innerPath);
            canvas.drawCircle(w / 2f, h / 2f, r, paint);
            canvas.restore();
        }
    }
}
