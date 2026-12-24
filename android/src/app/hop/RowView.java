package app.hop;

import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** One line in the list of transfers, with a thin bar under the words while it moves. */
final class RowView extends LinearLayout {
    private final Ui ui;
    private final ImageView mark;
    private final TextView name, info, act;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final GradientDrawable back;
    private final LinearLayout who;
    private boolean live, pictured, toMac;
    private float part;

    RowView(Ui u) {
        super(u.c);
        ui = u;
        setWillNotDraw(false);
        setGravity(Gravity.CENTER_VERTICAL);
        setMinimumHeight(u.dp(68));
        setPadding(u.dp(12), u.dp(11), u.dp(4), u.dp(11));
        mark = new ImageView(u.c);
        mark.setScaleType(ImageView.ScaleType.CENTER);
        mark.setClipToOutline(true);
        mark.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), u.dp(9));
            }
        });
        back = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0});
        back.setCornerRadius(u.dp(9));
        mark.setBackground(back);
        addView(mark, new LayoutParams(u.dp(38), u.dp(38)));
        who = u.column();
        name = u.text("", 16, u.ink, false);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        info = u.text("", 13, u.soft, false);
        info.setMaxLines(2);
        who.addView(name);
        who.addView(info);
        addView(who, u.share(12));
        act = u.quiet("", u.link, () -> {});
        addView(act);
    }

    void show(boolean toMac, int icon, String title, String words, boolean live, double part, String action, Runnable r) {
        this.toMac = toMac;
        this.live = live;
        this.part = (float) Math.max(0, Math.min(1, part));
        if (!pictured) {
            mark.setImageResource(icon);
            mark.setImageTintList(android.content.res.ColorStateList.valueOf(Ui.WHITE));
            mark.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
            mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
            back.setColors(toMac ? new int[]{0xFF5CB4FF, 0xFF0A6CFF} : new int[]{0xFF5FD9C2, 0xFF12A08C});
        }
        if (!title.contentEquals(name.getText())) name.setText(title);
        if (!words.contentEquals(info.getText())) info.setText(words);
        act.setVisibility(action == null ? GONE : VISIBLE);
        if (action != null) {
            act.setText(action);
            act.setContentDescription(action + " " + title);
            act.setOnClickListener(v -> r.run());
        }
        invalidate();
    }

    void picture(byte[] b) {
        android.graphics.Bitmap m = BitmapFactory.decodeByteArray(b, 0, b.length);
        if (m == null) return;
        pictured = true;
        mark.setImageTintList(null);
        mark.setPadding(0, 0, 0, 0);
        mark.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mark.setImageBitmap(m);
    }

    @Override protected void onDraw(Canvas c) {
        if (!live) return;
        float x = who.getLeft(), w = getWidth() - ui.dp(14) - x, y = getHeight() - ui.dp(6), h = ui.dp(3);
        paint.setColor(ui.line);
        c.drawRoundRect(x, y, x + w, y + h, h / 2, h / 2, paint);
        paint.setColor(toMac ? ui.accent : 0xFF12A08C);
        c.drawRoundRect(x, y, x + Math.max(h, w * part), y + h, h / 2, h / 2, paint);
    }
}
