package app.hop;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Locale;

/** Hop's look, after Apple's: grouped cards, round glass buttons, blue for what this phone sends and mint for what it gets. */
final class Ui {
    final Context c;
    static final int WHITE = 0xFFFFFFFF;
    final int paper, sheet, lift, ink, soft, line, bad, accent, link;
    final boolean dark;

    Ui(Context c) {
        this.c = c;
        paper = c.getColor(R.color.paper);
        sheet = c.getColor(R.color.sheet);
        ink = c.getColor(R.color.ink);
        soft = c.getColor(R.color.soft);
        line = c.getColor(R.color.line);
        bad = c.getColor(R.color.bad);
        accent = c.getColor(R.color.accent);
        link = c.getColor(R.color.link);
        lift = c.getColor(R.color.lift);
        dark = !c.getResources().getBoolean(R.bool.light);
    }

    int dp(float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    Drawable press(Drawable under, float r) {
        return new RippleDrawable(ColorStateList.valueOf(0x33808C96), under, round(Color.WHITE, r));
    }

    static Typeface bold() {
        return Typeface.create(Typeface.SANS_SERIF, 600, false);
    }

    TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.08f);
        if (bold) t.setTypeface(bold());
        return t;
    }

    /** A capsule: blue for the one thing to do, grey for the others. */
    TextView button(String s, boolean main, Runnable r) {
        TextView t = text(s, 17, main ? WHITE : ink, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(52));
        t.setPadding(dp(20), dp(10), dp(20), dp(10));
        t.setBackground(press(round(main ? accent : dark ? 0x2EFFFFFF : 0x14000000, 26), 26));
        tap(t, r);
        return t;
    }

    TextView quiet(String s, int color, Runnable r) {
        TextView t = text(s, 16, color, false);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(48));
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        t.setBackground(press(null, 24));
        tap(t, r);
        return t;
    }

    /** Rows on one rounded card, with a hairline between them. */
    LinearLayout group(int color, float inset) {
        LinearLayout l = column();
        l.setBackground(round(color, 22));
        l.setClipToOutline(true);
        GradientDrawable g = new GradientDrawable();
        g.setColor(line);
        g.setSize(1, Math.max(1, dp(.5f)));
        l.setDividerDrawable(new android.graphics.drawable.InsetDrawable(g, dp(inset), 0, 0, 0));
        l.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        return l;
    }

    /** A white symbol on a small coloured square, like the ones in Apple's Settings. */
    ImageView badge(int res, int top, int bottom, float size) {
        ImageView i = icon(res, WHITE, size);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{top, bottom});
        g.setCornerRadius(dp(size * .25f));
        i.setBackground(g);
        int p = dp(size * .19f);
        i.setPadding(p, p, p, p);
        return i;
    }

    ImageView icon(int res, int color, float size) {
        ImageView i = new ImageView(c);
        i.setImageResource(res);
        i.setImageTintList(ColorStateList.valueOf(color));
        i.setLayoutParams(new LinearLayout.LayoutParams(dp(size), dp(size)));
        return i;
    }

    ImageView iconButton(int res, String label, Runnable r) {
        ImageView i = icon(res, ink, 48);
        i.setPadding(dp(12), dp(12), dp(12), dp(12));
        i.setContentDescription(label);
        i.setBackground(press(null, 24));
        tap(i, r);
        return i;
    }

    static void tap(View v, Runnable r) {
        v.setClickable(true);
        v.setFocusable(true);
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View h, android.view.accessibility.AccessibilityNodeInfo i) {
                super.onInitializeAccessibilityNodeInfo(h, i);
                i.setClassName("android.widget.Button");
            }
        });
        v.setOnClickListener(x -> r.run());
    }

    LinearLayout column() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout line() {
        LinearLayout l = new LinearLayout(c);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    LinearLayout.LayoutParams wide(float top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    LinearLayout.LayoutParams share(float left) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        p.leftMargin = dp(left);
        return p;
    }

    /** A panel that slides up from the bottom of the screen. */
    Dialog sheet(LinearLayout body) {
        Dialog d = new Dialog(c, R.style.Sheet);
        ScrollView s = new ScrollView(c);
        body.setPadding(dp(20), dp(26), dp(20), dp(20));
        GradientDrawable g = new GradientDrawable();
        float r = dp(30);
        int color = dark ? sheet : paper;
        g.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        g.setColor(color);
        s.setBackground(g);
        s.addView(body);
        d.setContentView(s);
        Window w = d.getWindow();
        w.setGravity(Gravity.BOTTOM);
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        w.setWindowAnimations(android.R.style.Animation_InputMethod);
        w.setNavigationBarColor(color);
        return d;
    }

    // ---------- words ----------

    static String size(long n) {
        double x = n;
        int u = 0;
        while (x >= 1000 && u < 4) {
            x /= 1000;
            u++;
        }
        return String.format(Locale.getDefault(), u < 2 || x >= 100 ? "%.0f %s" : "%.1f %s", x, new String[]{"B", "KB", "MB", "GB", "TB"}[u]);
    }

    static String left(double s) {
        if (Double.isNaN(s) || s > 86400) return "";
        long n = (long) Math.ceil(s);
        if (n < 60) return n + " s left";
        long m = (n + 59) / 60;
        return m < 60 ? m + " min left" : m / 60 + " h " + m % 60 + " min left";
    }

    static String took(double s) {
        return s < 1 ? "under a second" : s < 60 ? Math.round(s) + " s" : (long) s / 60 + " min " + Math.round(s % 60) + " s";
    }
}
