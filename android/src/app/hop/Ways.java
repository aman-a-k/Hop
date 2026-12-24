package app.hop;

import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The three ways to the Mac. A pill slides to the chosen one, and turns blue once the Mac is there on it. */
final class Ways extends FrameLayout {
    interface Pick {
        void pick(String way);
    }

    private static final String[] WAYS = {"wifi", "direct", "blue"}, NAMES = {"Wi-Fi", "Direct", "Bluetooth"};
    private static final int[] ICONS = {R.drawable.ic_wifi, R.drawable.ic_direct, R.drawable.ic_bluetooth};

    private final Ui ui;
    private final View pill, row;
    private final ImageView[] icons = new ImageView[3];
    private final TextView[] names = new TextView[3], notes = new TextView[3];
    private final View[] cells = new View[3];
    private int at = -1;
    private boolean live, first = true;

    Ways(Ui ui, android.graphics.drawable.Drawable glass, Pick p) {
        super(ui.c);
        this.ui = ui;
        int gap = ui.dp(4);
        setBackground(glass);
        setPadding(gap, gap, gap, gap);
        pill = new View(ui.c);
        addView(pill, new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout row = ui.line();
        row.setTranslationZ(ui.dp(3)); // above the pill, which has a shadow
        this.row = row;
        for (int i = 0; i < 3; i++) {
            String way = WAYS[i];
            LinearLayout c = ui.column();
            c.setGravity(Gravity.CENTER);
            c.setMinimumHeight(ui.dp(62));
            LinearLayout top = ui.line();
            top.setGravity(Gravity.CENTER);
            icons[i] = ui.icon(ICONS[i], ui.soft, 18);
            top.addView(icons[i]);
            names[i] = ui.text(NAMES[i], 15, ui.ink, true);
            names[i].setPadding(ui.dp(5), 0, 0, 0);
            names[i].setSingleLine();
            top.addView(names[i]);
            c.addView(top);
            notes[i] = ui.text("", 11, ui.soft, false);
            notes[i].setGravity(Gravity.CENTER);
            notes[i].setSingleLine();
            notes[i].setEllipsize(TextUtils.TruncateAt.END);
            c.addView(notes[i], ui.wide(1));
            c.setBackground(ui.press(null, 22));
            Ui.tap(c, () -> p.pick(way));
            cells[i] = c;
            row.addView(c, ui.share(0));
        }
        addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentDescription("How to connect");
    }

    /** Which one is chosen, and whether the Mac is connected that way. */
    void show(String way, boolean on, String... note) {
        int i = way.equals("direct") ? 1 : way.equals("blue") ? 2 : 0;
        for (int k = 0; k < 3; k++) {
            if (!note[k].contentEquals(notes[k].getText())) notes[k].setText(note[k]);
            cells[k].setSelected(k == i);
        }
        if (i == at && on == live && !first) return;
        boolean slide = !first && i != at;
        at = i;
        live = on;
        first = false;
        for (int k = 0; k < 3; k++) {
            boolean lit = k == at && live;
            icons[k].setImageTintList(ColorStateList.valueOf(lit ? Ui.WHITE : k == at ? ui.accent : ui.soft));
            names[k].setTextColor(lit ? Ui.WHITE : ui.ink);
            notes[k].setTextColor(lit ? 0xEBFFFFFF : ui.soft);
        }
        GradientDrawable g = live ? new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF3D9DFF, 0xFF0A6CFF}) : new GradientDrawable();
        if (!live) g.setColor(ui.dark ? 0x33FFFFFF : 0xF2FFFFFF);
        g.setCornerRadius(ui.dp(22));
        pill.setBackground(g);
        pill.setElevation(ui.dark ? 0 : ui.dp(2));
        pill.setOutlineSpotShadowColor(live ? 0xFF0A6CFF : 0x66000000);
        pill.animate().cancel();
        pill.setAlpha(1);
        int w = cell();
        if (slide && w > 0) pill.animate().translationX(at * w).setDuration(480).setInterpolator(new OvershootInterpolator(1.3f));
        else pill.setTranslationX(at * w);
    }

    private int cell() {
        return (getWidth() - getPaddingLeft() - getPaddingRight()) / 3;
    }

    /** As high as the texts need, and the pill as high as that. */
    @Override protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w), side = getPaddingLeft() + getPaddingRight(), edge = getPaddingTop() + getPaddingBottom();
        row.measure(MeasureSpec.makeMeasureSpec(width - side, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int high = row.getMeasuredHeight();
        pill.measure(MeasureSpec.makeMeasureSpec((width - side) / 3, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(high, MeasureSpec.EXACTLY));
        setMeasuredDimension(width, high + edge);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (changed) pill.setTranslationX(at * cell());
    }
}
