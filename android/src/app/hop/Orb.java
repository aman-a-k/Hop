package app.hop;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;
import android.view.ViewGroup;

/** The other device as a glass ball, as AirDrop shows a device, with the progress as a ring around it. */
final class Orb extends View {
    private final Ui ui;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private Shader ball, shine, floor, send, get;
    private boolean away, done, toMac = true, phone;
    private float part, pos, ringed, tick;

    Orb(Ui u) {
        super(u.c);
        ui = u;
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeCap(Paint.Cap.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** The glow is a little larger than the view. */
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (getParent() instanceof ViewGroup) ((ViewGroup) getParent()).setClipChildren(false);
    }

    Orb phone(boolean yes) {
        phone = yes;
        invalidate();
        return this;
    }

    /** part is how much has arrived, or less than 0 when nothing moves. */
    void show(boolean away, double part, boolean toMac) {
        boolean done = part >= 1;
        if (part >= 0 && (this.part < 0 || part < pos - .05)) pos = 0;
        this.away = away && part < 0;
        this.part = (float) Math.min(1, part);
        this.done = done;
        this.toMac = toMac;
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        float r = r(), x = w / 2f, y = h / 2f;
        ball = new LinearGradient(0, y - r, 0, y + r, new int[]{0xFF5CBAFF, 0xFF0A6CFF, 0xFF0A58E0}, new float[]{0, .74f, 1}, Shader.TileMode.CLAMP);
        shine = new RadialGradient(x, y - r * 1.25f, r * 1.15f, 0xD9FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        floor = new RadialGradient(x, y + r * 1.35f, r, 0xE696EBFF, 0x0096EBFF, Shader.TileMode.CLAMP);
        send = new SweepGradient(x, y, new int[]{0xFF64D2FF, 0xFF0A84FF, 0xFF64D2FF}, null);
        get = new SweepGradient(x, y, new int[]{0xFF7CE8C6, 0xFF00A88F, 0xFF7CE8C6}, null);
    }

    private float r() {
        return getWidth() / 2f * .80f;
    }

    private static float ease(float v, float to, float k) {
        return Math.abs(to - v) < .003f ? to : v + (to - v) * k;
    }

    @Override protected void onDraw(Canvas c) {
        float x = getWidth() / 2f, y = getHeight() / 2f, r = r(), wantRing = part >= 0 ? 1 : 0, wantTick = done ? 1 : 0, wantPos = Math.max(0, part);
        float k = ValueAnimator.areAnimatorsEnabled() ? .16f : 1;
        ringed = ease(ringed, wantRing, k);
        tick = ease(tick, wantTick, k);
        if (part >= 0) pos = ease(pos, wantPos, k);

        p.setStyle(Paint.Style.FILL);
        p.setAlpha(255);
        if (away) {
            // While the Mac is away it is only an outline of itself.
            p.setShader(null);
            p.setColor(ui.sheet);
            p.setShadowLayer(ui.dp(12), 0, ui.dp(5), 0x22002050);
            c.drawCircle(x, y, r, p);
            p.clearShadowLayer();
            ring.setShader(null);
            ring.setColor(ui.line);
            ring.setStrokeWidth(ui.dp(1));
            c.drawCircle(x, y, r, ring);
            device(c, x, y, r / 32f, true);
        } else {
            p.setShader(ball);
            p.setShadowLayer(ui.dp(14), 0, ui.dp(7), 0x590050DC);
            c.drawCircle(x, y, r, p);
            p.clearShadowLayer();
            p.setShader(floor);
            c.drawCircle(x, y, r, p);
            p.setShader(shine);
            c.drawCircle(x, y, r, p);
            p.setShader(null);
            ring.setShader(null);
            ring.setColor(0x59FFFFFF);
            ring.setStrokeWidth(ui.dp(1));
            c.drawCircle(x, y, r - ui.dp(.5f), ring);
            if (tick < .5f) device(c, x, y, r / 32f * (1 - tick), false);
            else {
                float s = r / 32f * (tick * 2 - 1);
                ring.setColor(0xFFFFFFFF);
                ring.setStrokeWidth(5 * s);
                ring.setStrokeJoin(Paint.Join.ROUND);
                c.drawLines(new float[]{x - 13 * s, y + 1 * s, x - 4 * s, y + 10 * s, x - 4 * s, y + 10 * s, x + 14 * s, y - 10 * s}, ring);
            }
        }
        if (ringed > 0) {
            float w = ui.dp(6), at = r + (getWidth() / 2f - r) * .5f * (.6f + .4f * ringed);
            box.set(x - at, y - at, x + at, y + at);
            ring.setStrokeWidth(w);
            ring.setShader(null);
            ring.setColor(ui.ink);
            ring.setAlpha(Math.round(28 * ringed));
            c.drawOval(box, ring);
            ring.setAlpha(Math.round(255 * ringed));
            ring.setShader(toMac ? send : get);
            c.save();
            c.rotate(-90, x, y);
            c.drawArc(box, 0, 360 * pos, false, ring);
            c.restore();
            ring.setAlpha(255);
            ring.setShader(null);
        }
        if (ringed != wantRing || tick != wantTick || part >= 0 && pos != wantPos) postInvalidateOnAnimation();
    }

    /** A MacBook or a phone, drawn in a box 64 wide around the middle. */
    private void device(Canvas c, float x, float y, float s, boolean outline) {
        if (s <= 0) return;
        s *= .92f;
        ring.setColor(outline ? ui.soft : 0xFFFFFFFF);
        ring.setStrokeWidth(2.6f * s);
        if (phone) {
            box.set(x - 9.5f * s, y - 17 * s, x + 9.5f * s, y + 17 * s);
            p.setShader(null);
            p.setColor(0x2EFFFFFF);
            if (!outline) c.drawRoundRect(box, 4 * s, 4 * s, p);
            c.drawRoundRect(box, 4 * s, 4 * s, ring);
            c.drawLine(x - 3 * s, y - 12.5f * s, x + 3 * s, y - 12.5f * s, ring);
            return;
        }
        box.set(x - 15 * s, y - 13 * s, x + 15 * s, y + 7 * s);
        p.setShader(null);
        p.setColor(0x2EFFFFFF);
        if (!outline) c.drawRoundRect(box, 3 * s, 3 * s, p);
        c.drawRoundRect(box, 3 * s, 3 * s, ring);
        ring.setStrokeWidth(3.2f * s);
        c.drawLine(x - 20 * s, y + 13 * s, x + 20 * s, y + 13 * s, ring);
    }
}
