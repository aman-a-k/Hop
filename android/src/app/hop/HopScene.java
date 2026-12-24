package app.hop;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * The light behind the main screen, the same as in Hop's Mac window: rings that spread from this phone, beads of
 * light while files move, and a ripple when they land. It draws only while something is changing.
 */
final class HopScene extends View {
    private static final int SEND = 0xFF0A84FF, SEND2 = 0xFF64D2FF, GET = 0xFF00B39A, GET2 = 0xFF7CE8C6;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix m = new Matrix();
    private final Path strand = new Path();
    private final float dp;
    private final boolean dark;
    private Shader glowSend, glowGet;
    private float meX, meY, youX, youY, r = 1;
    // How strongly each effect shows, and where that is heading.
    private float look, near, flow, hue, toLook, toNear, toFlow, toHue;
    private double t, sent;
    private long last, landed;

    HopScene(Context c, boolean dark) {
        super(c);
        this.dark = dark;
        dp = c.getResources().getDisplayMetrics().density;
        pen.setStyle(Paint.Style.STROKE);
        pen.setStrokeCap(Paint.Cap.ROUND);
        glowSend = light(SEND);
        glowGet = light(GET);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private static Shader light(int color) {
        int[] c = new int[9];
        float[] at = new float[9];
        for (int i = 0; i < 9; i++) {
            at[i] = i / 8f;
            c[i] = color & 0xFFFFFF | Math.round(255 * (float) Math.exp(-at[i] * at[i] * 4.6f) * (1 - at[i] * at[i])) << 24;
        }
        return new RadialGradient(0, 0, 1, c, at, Shader.TileMode.CLAMP);
    }

    /** Where this phone and the Mac are, and how large the Mac is drawn. */
    void place(float meX, float meY, float youX, float youY, float r) {
        if (this.meX == meX && this.meY == meY && this.youX == youX && this.youY == youY && this.r == r) return;
        this.meX = meX;
        this.meY = meY;
        this.youX = youX;
        this.youY = youY;
        this.r = r;
        invalidate();
    }

    void show(boolean looking, boolean near, boolean moving, boolean toMac) {
        float l = looking ? 1 : 0, n = near ? 1 : 0, f = moving ? 1 : 0, h = toMac ? 0 : 1;
        if (l == toLook && n == toNear && f == toFlow && h == toHue) return;
        toLook = l;
        toNear = n;
        toFlow = f;
        toHue = h;
        invalidate();
    }

    void land() {
        landed = System.nanoTime();
        invalidate();
    }

    private static float ease(float v, float to, float k) {
        return Math.abs(to - v) < .004f ? to : v + (to - v) * k;
    }

    private static int mix(int a, int b, float k) {
        return Color.rgb(Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * k), Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * k),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k));
    }

    private void ink(int color, float alpha, float width) {
        pen.setColor(color);
        pen.setAlpha(Math.round(255 * Math.max(0, Math.min(1, alpha))));
        pen.setStrokeWidth(width);
    }

    private void glow(Canvas c, float x, float y, float size, float a) {
        for (int i = 0; i < 2; i++) {
            float k = a * (i == 0 ? 1 - hue : hue);
            if (k < .004f) continue;
            Shader s = i == 0 ? glowSend : glowGet;
            m.setScale(size, size);
            m.postTranslate(x, y);
            s.setLocalMatrix(m);
            glow.setShader(s);
            glow.setAlpha(Math.round(255 * Math.min(1, k)));
            c.drawCircle(x, y, size, glow);
        }
    }

    @Override protected void onDraw(Canvas c) {
        long now = System.nanoTime();
        float dt = Math.min(.05f, (now - last) / 1e9f);
        last = now;
        boolean still = !ValueAnimator.areAnimatorsEnabled();
        float k = still ? 1 : Math.min(1, dt * 6);
        look = ease(look, toLook, k);
        near = ease(near, toNear, k);
        flow = ease(flow, toFlow, k);
        hue = ease(hue, toHue, k);
        if (!still) {
            t += dt;
            sent += dt * (.5 + .5 * flow);
        }
        int sky = mix(SEND, GET, hue), ice = mix(SEND2, GET2, hue);
        float loud = dark ? 1 : .8f, gap = 78 * dp, reach = Math.max(1, meY + 40 * dp);
        glow(c, meX, meY, 260 * dp, (.20f + .08f * flow) * loud);
        glow(c, youX, youY, r * 3.4f, (.26f * near + .22f * flow) * loud);

        for (float d = gap; d < reach * 1.15f; d += gap) {
            float fade = 1 - Math.max(0, Math.min(1, (d - .2f * reach) / (.95f * reach)));
            ink(mix(sky, ice, Math.min(1, d / reach)), (.24f + .12f * near) * fade * loud, 1.1f * dp);
            c.drawCircle(meX, meY, d, pen);
        }
        // Soft pulses while it looks for the Mac.
        if (look > 0) for (int i = 0; i < 3; i++) {
            float a = (float) ((t * .16 + i / 3.0) % 1), d = a * reach * 1.1f, p = (1 - a) * Math.min(1, a / .08f) * look * loud;
            for (int j = 0; j < 5; j++) {
                ink(mix(sky, ice, a), .055f * p, (10 + j * 15) * dp);
                c.drawCircle(meX, meY, d, pen);
            }
        }
        if (flow > 0) strands(c, sky, ice, still);

        float b = (now - landed) / 1e9f;
        boolean ripple = landed != 0 && b < 1.8f && !still;
        if (ripple) {
            int[] rim = {0xFFFF5E8A, ice, 0xFF8A7CFF};
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
                ink(rim[i], (float) Math.exp(-b * 2.2) * .20f * loud, (3 + j * 9) * dp);
                c.drawCircle(youX, youY, r + b * 430 * dp + (i - 1) * 9 * dp, pen);
            }
        }
        if (!still && (look > 0 || flow > 0 || ripple) || look != toLook || near != toNear || flow != toFlow || hue != toHue) postInvalidateOnAnimation();
    }

    /** Four strands from one device to the other. They part around the words between the two. */
    private void strands(Canvas c, int sky, int ice, boolean still) {
        float vx = youX - meX, vy = youY - meY, len = Math.max(1, (float) Math.hypot(vx, vy)), px = -vy / len, py = vx / len;
        float from = 34 * dp / len, to = 1 - (r + 7 * dp) / len, wide = Math.min(getWidth() * .40f, 210 * dp);
        for (int i = 0; i < 4; i++) {
            float side = (i < 2 ? -1 : 1) * (i % 2 == 0 ? wide : wide * .80f) + (float) Math.sin(t * .9 + i * 2) * 6 * dp;
            float ox = 0, oy = 0;
            strand.rewind();
            double head = (sent * (.62 + i * .07) + i * .27) % 1;
            for (int n = 0; n <= 56; n++) {
                float u = from + (to - from) * n / 56f, s = side * (float) Math.sin(u * Math.PI);
                float x = meX + vx * u + px * s, y = meY + vy * u + py * s;
                if (n == 0) strand.moveTo(x, y);
                else {
                    strand.lineTo(x, y);
                    // Files go up to the Mac or come down from it. The light behind each bead thins out.
                    double way = hue < .5f ? n / 56.0 : 1 - n / 56.0, ph = ((way * 1.5 - head) % 1 + 1) % 1;
                    float ends = Math.min(1, Math.min(n, 57 - n) / 6f), tail = still ? 0 : (float) Math.pow(ph, 7);
                    if (tail > .02f) {
                        ink(dark && ph > .95 ? 0xFFFFFFFF : ice, tail * flow * ends, (1 + 3.2f * tail) * dp);
                        c.drawLine(ox, oy, x, y, pen);
                    }
                }
                ox = x;
                oy = y;
            }
            ink(sky, .28f * flow, 1.3f * dp);
            c.drawPath(strand, pen);
        }
    }
}
