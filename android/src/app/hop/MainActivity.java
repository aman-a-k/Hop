package app.hop;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class MainActivity extends Activity implements Engine.Watcher {
    private static final int PHOTOS = 1, FILES = 2;
    private Engine eng;
    private Ui ui;
    private ScrollView scroll;
    private LinearLayout page;
    private TextView toast;
    private HopScene light;
    private String screen = "";
    private boolean bluetooth;
    private final Runnable hideToast = () -> toast.setVisibility(View.GONE);

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        eng = Engine.get(this);
        ui = new Ui(this);
        FrameLayout root = new FrameLayout(this);
        // The light runs behind everything, up under the status bar.
        View deco = getWindow().getDecorView();
        deco.setSystemUiVisibility(deco.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        light = new HopScene(this, ui.dark);
        root.addView(light);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        page = ui.column();
        page.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(32));
        root.setOnApplyWindowInsetsListener((v, in) -> {
            page.setPadding(ui.dp(16), in.getSystemWindowInsetTop() + ui.dp(8), ui.dp(16), ui.dp(32));
            return in;
        });
        scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> place());
        page.addOnLayoutChangeListener((v, l, t, r, b1, ol, ot, or, ob) -> v.post(this::place));
        scroll.addView(page);
        root.addView(scroll);
        toast = ui.text("", 15, ui.paper, false);
        toast.setBackground(ui.round(ui.ink, 24));
        toast.setPadding(ui.dp(18), ui.dp(13), ui.dp(18), ui.dp(13));
        toast.setVisibility(View.GONE);
        toast.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        p.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(22));
        root.addView(toast, p);
        setContentView(root);
        if (b == null) take(getIntent());
        else bluetooth = b.getBoolean("bluetooth");
        changed();
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putBoolean("bluetooth", bluetooth);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        take(i);
    }

    @Override protected void onStart() {
        super.onStart();
        eng.watch(this);
        changed();
    }

    @Override protected void onStop() {
        eng.unwatch(this);
        eng.scan(false);
        super.onStop();
    }

    /** Files, text or an address that came from another app. */
    private void take(Intent i) {
        if (i == null || i.getAction() == null || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        switch (i.getAction()) {
            case Intent.ACTION_SEND:
            case Intent.ACTION_SEND_MULTIPLE:
                List<Uri> us = new ArrayList<>();
                if (i.getAction().equals(Intent.ACTION_SEND)) {
                    Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
                    if (u != null) us.add(u);
                } else {
                    ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                    if (l != null) us.addAll(l);
                }
                us.removeIf(java.util.Objects::isNull);
                CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (!us.isEmpty()) {
                    eng.sendUris(us);
                    if (eng.mac == null) say("Connect to your Mac and these files will be sent.");
                } else if (t != null && eng.mac != null) eng.sendText(t.toString());
                else if (t != null) say("Connect to your Mac first, then share the text again.");
                break;
            case Intent.ACTION_VIEW:
                Uri d = i.getData();
                if (d != null && "hop".equals(d.getScheme()) && eng.mac == null) {
                    String a = d.getQueryParameter("a");
                    if (a != null) eng.pair(a);
                }
                break;
            default:
        }
        setIntent(new Intent());
    }

    @Override public void say(String s) {
        toast.setText(s);
        toast.setVisibility(View.VISIBLE);
        toast.removeCallbacks(hideToast);
        toast.postDelayed(hideToast, 6000);
    }

    private View me, orb;

    /** Tells the light where the two devices are on the screen now. */
    private void place() {
        if (me == null || orb == null || !me.isAttachedToWindow() || !orb.isAttachedToWindow()) return;
        int[] a = new int[2], b = new int[2], o = new int[2];
        me.getLocationInWindow(a);
        orb.getLocationInWindow(b);
        light.getLocationInWindow(o);
        light.place(a[0] - o[0] + me.getWidth() / 2f, a[1] - o[1] + me.getHeight() / 2f, b[0] - o[0] + orb.getWidth() / 2f, b[1] - o[1] + orb.getHeight() / 2f, orb.getWidth() * .4f);
    }

    // ---------- which screen ----------

    @Override public void changed() {
        if (isDestroyed()) return;
        // With the screen off, Android slows the Wi-Fi down and some phones stop apps altogether.
        if (eng.busy()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Engine.Pairing p = eng.pairing;
        String want = eng.mac != null ? "home" : p != null ? "pair" : "find";
        eng.scan(eng.mac == null && p == null && resumed);
        if (!want.equals(screen)) {
            boolean fresh = screen.equals("pair") && want.equals("home");
            screen = want;
            page.removeAllViews();
            scroll.scrollTo(0, 0);
            if (want.equals("home")) buildHome();
            else if (want.equals("pair")) buildPair();
            else buildFind();
            if (fresh) askNotifications();
        }
        if (want.equals("home")) home();
        else if (want.equals("pair")) pair(p);
        else find();
    }

    private boolean resumed;

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        changed();
    }

    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override public void onBackPressed() {
        if (screen.equals("pair")) eng.stopPairing();
        else super.onBackPressed();
    }

    private void askNotifications() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 5);
    }

    // ---------- find ----------

    private LinearLayout macs;
    private String macsShown;
    private TextView looking;

    private void buildFind() {
        title("Hop", null);
        macs = ui.column();
        macs.setGravity(Gravity.CENTER_HORIZONTAL);
        macsShown = null;
        page.addView(macs, ui.wide(18));
        looking = ui.text("", 26, ui.ink, true);
        looking.setGravity(Gravity.CENTER);
        page.addView(looking, ui.wide(14));
        hint = ui.text("", 15, ui.soft, false);
        hint.setGravity(Gravity.CENTER);
        page.addView(hint, inset(5));
        LinearLayout phone = ui.column();
        phone.setGravity(Gravity.CENTER_HORIZONTAL);
        me = ui.icon(R.drawable.ic_phone, ui.ink, 38);
        phone.addView(me);
        TextView t = ui.text("This phone", 13, ui.soft, false);
        phone.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(phone, ui.wide(44));
        page.addView(label("Not showing up?"), ui.wide(36));
        LinearLayout g = ui.group(ui.sheet, 62);
        g.addView(entry(ui.badge(R.drawable.ic_mac, 0xFF5CB4FF, 0xFF0A6CFF, 32), "Type the Mac’s address", "Click the Mac at the bottom of Hop to see it", this::typeAddress));
        g.addView(entry(ui.badge(R.drawable.ic_phone, 0xFF5FD9C2, 0xFF12A08C, 32), "Turn on this phone’s hotspot", "Then join it from your Mac. No internet needed.", this::hotspot));
        g.addView(entry(ui.badge(R.drawable.ic_bluetooth, 0xFF8E8AFF, 0xFF5856D6, 32), "Connect over Bluetooth", "No Wi-Fi needed. Choose Bluetooth on your Mac too.", () -> pick("blue")));
        page.addView(g, ui.wide(8));
        light.show(true, false, false, true);
    }

    private TextView hint;

    private void title(String s, Runnable settings) {
        LinearLayout top = ui.line();
        top.setMinimumHeight(ui.dp(48));
        top.setPadding(ui.dp(6), 0, 0, 0);
        top.addView(ui.text(s, 32, ui.ink, true), ui.share(0));
        if (settings != null) {
            View b = ui.iconButton(R.drawable.ic_settings, "Settings", settings);
            b.setBackground(ui.press(glass(24), 24));
            top.addView(b);
        }
        page.addView(top, ui.wide(0));
    }

    /** A small see-through panel with a bright edge. */
    private android.graphics.drawable.GradientDrawable glass(float r) {
        android.graphics.drawable.GradientDrawable g = ui.round(ui.dark ? 0x24FFFFFF : 0xC7FFFFFF, r);
        g.setStroke(Math.max(1, ui.dp(.7f)), ui.dark ? 0x2EFFFFFF : 0x14000000);
        return g;
    }

    private LinearLayout.LayoutParams inset(float top) {
        LinearLayout.LayoutParams p = ui.wide(top);
        p.leftMargin = p.rightMargin = ui.dp(28);
        return p;
    }

    private TextView label(String s) {
        TextView t = ui.text(s, 13, ui.soft, true);
        t.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        return t;
    }

    private LinearLayout entry(View icon, String title, String sub, Runnable r) {
        LinearLayout l = ui.line();
        l.setMinimumHeight(ui.dp(64));
        l.setPadding(ui.dp(15), ui.dp(10), ui.dp(14), ui.dp(10));
        l.setBackground(ui.press(null, 0));
        l.addView(icon);
        LinearLayout w = ui.column();
        w.addView(ui.text(title, 16, ui.ink, false));
        if (!sub.isEmpty()) w.addView(ui.text(sub, 13, ui.soft, false));
        l.addView(w, ui.share(15));
        Ui.tap(l, r);
        return l;
    }

    private void find() {
        List<Mac> ms = eng.nearby;
        boolean blue = eng.way.equals("blue");
        StringBuilder k = new StringBuilder(blue ? "b" + eng.blue.error : "");
        for (Mac m : ms) k.append(m.id).append(m.name).append(m.address()).append(';');
        if (k.toString().equals(macsShown)) return;
        macsShown = k.toString();
        looking.setText(ms.isEmpty() ? "Looking for your Mac" : ms.size() == 1 ? "Found your Mac" : "Found these Macs");
        hint.setText(ms.isEmpty() && blue ? eng.blue.error.isEmpty() ? "Looking over Bluetooth. Choose Bluetooth in Hop on your Mac too, and keep the two close." : eng.blue.error
                : ms.isEmpty() ? "Open Hop on it. Both need to be on the same Wi-Fi, or your Mac on this phone’s hotspot." : ms.size() == 1 ? "Tap it to connect" : "Tap yours to connect");
        macs.removeAllViews();
        if (ms.isEmpty()) {
            Orb o = new Orb(ui);
            o.show(true, -1, true);
            macs.addView(o, new LinearLayout.LayoutParams(ui.dp(156), ui.dp(156)));
            orb = o;
        }
        LinearLayout line = null;
        for (int i = 0; i < ms.size(); i++) {
            Mac m = ms.get(i);
            if (i % 2 == 0) {
                line = ui.line();
                line.setGravity(Gravity.CENTER);
                macs.addView(line, ui.wide(i == 0 ? 0 : 10));
            }
            LinearLayout e = ui.column();
            e.setGravity(Gravity.CENTER_HORIZONTAL);
            Orb o = new Orb(ui);
            o.show(false, -1, true);
            e.addView(o, new LinearLayout.LayoutParams(ui.dp(140), ui.dp(140)));
            TextView n = ui.text(m.name, 16, ui.ink, true);
            n.setGravity(Gravity.CENTER);
            n.setMaxLines(2);
            e.addView(n);
            TextView a = ui.text(eng.known(m.id) != null ? "Connected before" : m.host.startsWith("127.") ? "Over Bluetooth" : m.address(), 13, ui.soft, false);
            a.setGravity(Gravity.CENTER);
            e.addView(a);
            e.setPadding(ui.dp(6), ui.dp(4), ui.dp(6), ui.dp(10));
            e.setBackground(ui.press(null, 24));
            Ui.tap(e, () -> eng.pair(m));
            line.addView(e, new LinearLayout.LayoutParams(ui.dp(164), ViewGroup.LayoutParams.WRAP_CONTENT));
            if (i == 0) orb = o;
            pop(o);
        }
    }

    /** Things arrive with a small spring. */
    private static void pop(View v) {
        v.setScaleX(.7f);
        v.setScaleY(.7f);
        v.animate().scaleX(1).scaleY(1).setDuration(520).setInterpolator(new android.view.animation.OvershootInterpolator(2.2f));
    }

    private void typeAddress() {
        LinearLayout b = ui.column();
        b.addView(ui.text("Type the Mac’s address", 23, ui.ink, true));
        b.addView(ui.text("Click the Mac at the bottom of the Hop window to see it, for example 192.168.1.20:4747.", 15, ui.soft, false), ui.wide(6));
        EditText e = field("", 1);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        e.setContentDescription("Address");
        b.addView(e, ui.wide(16));
        Dialog d = ui.sheet(b);
        b.addView(ui.button("Connect", true, () -> {
            d.dismiss();
            eng.pair(e.getText().toString());
        }), ui.wide(14));
        showTyping(d, e);
    }

    private EditText field(String text, int lines) {
        EditText e = new EditText(this);
        e.setText(text);
        e.setTextSize(17);
        e.setTextColor(ui.ink);
        e.setMinLines(lines);
        e.setMaxLines(8);
        e.setGravity(Gravity.TOP | Gravity.START);
        e.setPadding(ui.dp(14), ui.dp(13), ui.dp(14), ui.dp(13));
        android.graphics.drawable.GradientDrawable g = ui.round(ui.lift, 16);
        g.setStroke(Math.max(1, ui.dp(.7f)), ui.line);
        e.setBackground(g);
        return e;
    }

    private void showTyping(Dialog d, EditText e) {
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        d.show();
        e.requestFocus();
    }

    private void hotspot() {
        for (Intent i : new Intent[]{new Intent("android.settings.TETHER_SETTINGS"), new Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
                new Intent(Settings.ACTION_WIRELESS_SETTINGS)}) {
            try {
                startActivity(i);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                // named differently on this phone
            }
        }
    }

    // ---------- pair ----------

    private TextView pairTitle, number, pairText, yes;

    private void buildPair() {
        title("Hop", null);
        LinearLayout top = ui.column();
        top.setGravity(Gravity.CENTER_HORIZONTAL);
        Orb o = new Orb(ui);
        o.show(false, -1, true);
        top.addView(o, new LinearLayout.LayoutParams(ui.dp(156), ui.dp(156)));
        orb = o;
        page.addView(top, ui.wide(18));
        pairTitle = ui.text("", 22, ui.ink, true);
        pairTitle.setGravity(Gravity.CENTER);
        page.addView(pairTitle, ui.wide(14));
        number = ui.text("", 84, ui.ink, true);
        number.setGravity(Gravity.CENTER);
        number.setLetterSpacing(.08f);
        number.setFontFeatureSettings("tnum");
        page.addView(number, ui.wide(8));
        pairText = ui.text("", 16, ui.soft, false);
        pairText.setGravity(Gravity.CENTER);
        page.addView(pairText, inset(8));
        yes = ui.button("", true, () -> {
            Engine.Pairing p = eng.pairing;
            if (p == null) return;
            if (!p.error.isEmpty()) eng.pair(p.mac);
            else p.matched = true;
            changed();
        });
        page.addView(yes, inset(30));
        me = ui.quiet("Cancel", ui.link, eng::stopPairing);
        page.addView(me, inset(6));
        light.show(true, true, false, true);
    }

    private void pair(Engine.Pairing p) {
        boolean bad = !p.error.isEmpty(), wait = p.number.isEmpty();
        pairTitle.setText(bad ? "Not connected" : "Connecting to " + p.mac.name);
        number.setVisibility(bad || wait ? View.GONE : View.VISIBLE);
        number.setText(p.number);
        pairText.setText(bad ? p.error : wait ? "Asking your Mac" : !p.matched ? "Your Mac should show this same number. If it does, click Allow there and confirm here."
                : "Now click Allow on your Mac.");
        yes.setVisibility(bad || !wait && !p.matched ? View.VISIBLE : View.GONE);
        yes.setText(bad ? "Try again" : "The numbers match");
    }

    // ---------- home ----------

    private TextView big, sub;
    private View update;
    private LinearLayout offers, list;
    private Ways ways;
    private TextView heading;
    private Orb mac;
    private final Map<String, RowView> rows = new HashMap<>();
    private final Map<String, View> cards = new HashMap<>();
    private final Map<String, String> was = new HashMap<>();
    private Row landed;
    private long landedAt;
    private boolean primed;

    private void buildHome() {
        rows.clear();
        cards.clear();
        was.clear();
        primed = false;
        landed = null;
        title("Hop", this::settings);

        LinearLayout u = ui.group(ui.sheet, 62);
        u.addView(entry(ui.badge(R.drawable.ic_phone, 0xFF5CB4FF, 0xFF0A6CFF, 32), "Update Hop on this phone", "Your Mac has a newer version ready", () ->
                open(new Intent(Intent.ACTION_VIEW, Uri.parse("http://" + eng.mac.address() + "/Hop.apk")))));
        update = u;
        page.addView(update, ui.wide(10));

        offers = ui.column();
        page.addView(offers, ui.wide(0));

        LinearLayout stage = ui.column();
        stage.setGravity(Gravity.CENTER_HORIZONTAL);
        mac = new Orb(ui);
        stage.addView(mac, new LinearLayout.LayoutParams(ui.dp(164), ui.dp(164)));
        page.addView(stage, ui.wide(14));
        orb = mac;
        pop(mac);
        big = ui.text("", 26, ui.ink, true);
        big.setGravity(Gravity.CENTER);
        big.setMinHeight(ui.dp(62)); // the large percentage must not push the buttons down
        big.setIncludeFontPadding(false);
        big.setFontFeatureSettings("tnum");
        page.addView(big, inset(4));
        sub = ui.text("", 15, ui.soft, false);
        sub.setGravity(Gravity.CENTER_HORIZONTAL);
        sub.setMinLines(2);
        sub.setMaxLines(4);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        page.addView(sub, inset(0));

        LinearLayout tiles = ui.line();
        tiles.setGravity(Gravity.CENTER);
        tiles.addView(tile(R.drawable.ic_photos, "Photos", () -> photos(false)));
        View files = tile(R.drawable.ic_files, "Files", () -> files(false));
        tiles.addView(files);
        tiles.addView(tile(R.drawable.ic_text, "Text", this::words));
        me = ((LinearLayout) files).getChildAt(0);
        page.addView(tiles, ui.wide(34));

        ways = new Ways(ui, glass(26), this::pick);
        page.addView(ways, ui.wide(26));

        heading = label("Recents");
        page.addView(heading, ui.wide(26));
        list = ui.group(ui.sheet, 62);
        page.addView(list, ui.wide(8));
    }

    /** A round glass button with its name below. */
    private View tile(int icon, String label, Runnable r) {
        LinearLayout t = ui.column();
        t.setGravity(Gravity.CENTER_HORIZONTAL);
        t.setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(4));
        android.widget.ImageView i = ui.icon(icon, ui.accent, 68);
        i.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(20));
        i.setBackground(ui.press(glass(34), 34));
        i.setDuplicateParentStateEnabled(true);
        t.addView(i);
        TextView l = ui.text(label, 13, ui.ink, false);
        l.setGravity(Gravity.CENTER);
        t.addView(l, ui.wide(7));
        Ui.tap(t, r);
        return t;
    }

    private void home() {
        List<Row> rs = eng.rows;
        for (Row r : rs) {
            if (primed && r.state.equals("done") && !r.text && was.containsKey(r.id) && !"done".equals(was.get(r.id))) {
                landed = r;
                landedAt = System.nanoTime();
                light.land();
                page.performHapticFeedback(Build.VERSION.SDK_INT >= 30 ? android.view.HapticFeedbackConstants.CONFIRM : android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                page.postDelayed(this::changed, 5100);
            }
            was.put(r.id, r.state);
        }
        if (eng.on) primed = true;
        update.setVisibility(eng.on && eng.updateReady() ? View.VISIBLE : View.GONE);
        ways();

        double size = 0, moved = 0, speed = 0;
        int n = 0;
        Row lead = null;
        for (Row r : rs) {
            if (!r.state.equals("moving") || r.size == 0) continue;
            if (lead == null) lead = r;
            if (!r.dir.equals(lead.dir)) continue;
            n++;
            size += r.size;
            moved += r.moved;
            speed += r.speed;
        }
        boolean fresh = landed != null && System.nanoTime() - landedAt < 5_000_000_000L;
        boolean move = lead != null && eng.on;
        if (move) {
            mac.show(false, Math.min(.999, moved / size), lead.toMac());
            big.setText((int) (moved * 100 / size) + "%");
            big.setTextSize(54);
            StringBuilder s = new StringBuilder(n > 1 ? n + " transfers" : lead.title());
            if (speed > 1000) {
                s.append("\n").append(Ui.size((long) speed)).append("/s");
                String l = Ui.left((size - moved) / speed);
                if (!l.isEmpty()) s.append(", ").append(l);
                if (eng.overBlue() && (size - moved) / speed > 180) s.append("\nDirect is much faster");
            }
            sub.setText(s);
        } else if (fresh) {
            mac.show(false, 1, landed.toMac());
            big.setText(landed.toMac() ? "Sent" : "Saved");
            big.setTextSize(26);
            sub.setText(landed.title() + "\n" + Ui.size(landed.size) + " in " + Ui.took(landed.took));
        } else if (!eng.on) {
            mac.show(true, -1, true);
            big.setText("Looking for your Mac");
            big.setTextSize(26);
            sub.setText(about());
        } else {
            mac.show(false, -1, true);
            big.setText(eng.mac.name);
            big.setTextSize(26);
            sub.setText(about());
        }
        light.show(!eng.on, eng.on, move, move ? lead.toMac() : !fresh || landed.toMac());
        offers(rs);
        rows(rs);
    }

    // ---------- the three ways ----------

    private void pick(String way) {
        if (way.equals("direct")) {
            Direct d = eng.direct;
            if (!d.possible()) say("This phone cannot make a direct link. Use Wi-Fi or Bluetooth.");
            else if (!d.allowed()) ask(6, Build.VERSION.SDK_INT >= 33 ? new String[]{Direct.permission()}
                    : new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Direct.permission()});
            else if (!d.radioOn()) open(new Intent(Settings.Panel.ACTION_WIFI));
            else if (!eng.on && !eng.directKnown()) say("Connect once over Wi-Fi or Bluetooth first, so the two can agree on a private link.");
            else eng.choose(way);
        } else if (way.equals("blue")) {
            if (!eng.blue.possible()) say("This phone has no Bluetooth that Hop can use.");
            else if (!eng.blue.allowed()) ask(7, Blue.permissions());
            else if (!eng.blue.radioOn()) open(new Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE));
            else eng.choose(way);
        } else if (eng.on && eng.way.equals("wifi") && eng.slowWifi()) open(new Intent(Settings.Panel.ACTION_WIFI)); // to pick the faster network
        else eng.choose(way);
        changed();
    }

    private final Set<Integer> asked = new HashSet<>();

    /** Android asks only once or twice. After that the only way is its settings. */
    private void ask(int code, String[] what) {
        if (!asked.add(code) && !shouldShowRequestPermissionRationale(what[what.length - 1]))
            open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        else requestPermissions(what, code);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] granted) {
        super.onRequestPermissionsResult(code, names, granted);
        if (code == 6) {
            if (eng.direct.allowed()) {
                new Thread(() -> {
                    eng.tellDirect(false);
                    runOnUiThread(() -> pick("direct"));
                }).start();
            } else say("Without this permission Hop cannot make a direct link.");
        } else if (code == 7) {
            if (eng.blue.allowed()) pick("blue");
            else say("Without this permission Hop cannot use Bluetooth.");
        }
        changed();
    }

    private void ways() {
        String via = eng.via();
        int b = eng.phoneBand();
        ways.show(eng.way, via.equals(eng.way), eng.slowWifi() ? "Slow, 2.4 GHz" : via.equals("wifi") && b > 4 ? "Fast, " + b + " GHz" : "Same network",
                via.equals("direct") ? "Connected" : "Fastest, no network", via.equals("blue") ? "Connected, slow" : "Slow, no network");
    }

    /** What is going on with the chosen way, or what to do. */
    private String about() {
        Direct d = eng.direct;
        String via = eng.via();
        boolean there = via.equals(eng.way);
        switch (eng.way) {
            case "direct":
                if (there) return "Connected directly" + (d.mhz > 4000 ? " at 5 GHz" : "") + ", encrypted. It ends by itself when you are done.";
                if (!d.error.isEmpty()) return d.error;
                if (eng.on) return "Switching to a direct link";
                return d.joined ? "Your Mac has joined. Connecting." : d.state == Direct.UP ? "Ready. Now choose Direct in Hop on your Mac." : "Making a private link for your Mac";
            case "blue":
                if (there) return "Connected over Bluetooth, encrypted. Your Mac stays on its Wi-Fi.";
                if (!eng.blue.error.isEmpty()) return eng.blue.error;
                return eng.on ? "Switching to Bluetooth. Keep the two close." : "Open Hop on your Mac and keep the two close. The first time, choose Bluetooth there too.";
            default:
                if (eng.slowWifi()) return "Connected, but over 2.4 GHz Wi-Fi, which is slow. Use your router’s 5 GHz network on both, or choose Direct.";
                if (eng.on) return "Connected, encrypted";
                return "Open Hop on it. On the same Wi-Fi they connect by themselves. If you share none, choose Direct or Bluetooth.";
        }
    }

    private void offers(List<Row> rs) {
        Set<String> keep = new HashSet<>();
        for (Row r : rs) {
            if (!eng.on || r.toMac() || r.text || !r.state.equals("offered") || eng.auto() || eng.downs.containsKey(r.id)) continue;
            keep.add(r.id);
            if (cards.containsKey(r.id)) continue;
            LinearLayout c = ui.column();
            c.setBackground(ui.round(ui.sheet, 26));
            c.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(16));
            c.addView(ui.text(r.title(), 20, ui.ink, true));
            c.addView(ui.text(Ui.size(r.size) + " from your Mac", 15, ui.soft, false), ui.wide(2));
            LinearLayout l = ui.line();
            l.addView(ui.button("Decline", false, () -> eng.cancel(r.id)), ui.share(0));
            l.addView(ui.button("Save", true, () -> eng.accept(r)), ui.share(10));
            c.addView(l, ui.wide(16));
            cards.put(r.id, c);
            offers.addView(c, ui.wide(10));
        }
        for (String id : new ArrayList<>(cards.keySet())) if (!keep.contains(id)) offers.removeView(cards.remove(id));
    }

    private void rows(List<Row> rs) {
        Set<String> keep = new HashSet<>();
        int at = 0;
        Set<String> known = new HashSet<>();
        for (Row r : rs) known.add(r.id);
        for (Engine.Up u : eng.ups) {
            if (known.contains(u.id)) continue;
            String k = "up" + System.identityHashCode(u);
            keep.add(k);
            row(k, at++).show(true, R.drawable.ic_mac, u.title(), Ui.size(u.size) + (eng.on ? ", getting ready" : ", waiting for your Mac"), true, 0, "Cancel", () -> eng.cancel(u));
        }
        for (Row r : rs) {
            if (cards.containsKey(r.id)) continue;
            keep.add(r.id);
            RowView v = row(r.id, at++);
            String act = null;
            Runnable run = null;
            if (r.text) {
                act = r.link.isEmpty() ? "Copy" : "Open";
                run = () -> eng.text(r.id, t -> {
                    if (r.link.isEmpty()) copy(t);
                    else open(new Intent(Intent.ACTION_VIEW, Uri.parse(r.link)));
                });
            } else if (r.live()) {
                if (!r.toMac() && !r.state.equals("moving") && !eng.downs.containsKey(r.id)) {
                    act = "Save";
                    run = () -> eng.accept(r);
                } else {
                    act = "Cancel";
                    run = () -> eng.cancel(r.id);
                }
            } else if (!r.toMac() && r.state.equals("done") && eng.canOpen(r)) {
                act = "Open";
                run = () -> {
                    Intent i = eng.opener(r);
                    if (i != null) open(i);
                    else if (BrowseActivity.allowed(this)) startActivity(new Intent(this, BrowseActivity.class).putExtra("look", true));
                    else say("They are in Downloads, in the Hop folder.");
                };
            }
            v.show(r.toMac(), r.text ? R.drawable.ic_text : r.zip ? R.drawable.ic_folder : r.toMac() ? R.drawable.ic_mac : R.drawable.ic_phone,
                    r.title(), words(r), r.live() && !r.text, r.size > 0 ? (double) r.moved / r.size : 0, act, run);
            // A long press copies a link instead of opening it.
            v.setOnLongClickListener(r.link.isEmpty() ? null : x -> {
                eng.text(r.id, this::copy);
                return true;
            });
        }
        for (String id : new ArrayList<>(rows.keySet())) if (!keep.contains(id)) list.removeView(rows.remove(id));
        heading.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
        list.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private RowView row(String id, int at) {
        RowView v = rows.get(id);
        if (v == null) {
            v = new RowView(ui);
            rows.put(id, v);
            list.addView(v, Math.min(at, list.getChildCount()), ui.wide(0));
            for (Row r : eng.rows) if (r.id.equals(id) && !r.pic.isEmpty()) eng.bytes(r.pic, v::picture);
        } else if (list.indexOfChild(v) != at) {
            list.removeView(v);
            list.addView(v, Math.min(at, list.getChildCount()));
        }
        return v;
    }

    private String words(Row r) {
        if (r.text) return r.toMac() ? "Text sent to your Mac" : "Text from your Mac";
        if (r.live() && !eng.on) return "At " + Ui.size(r.moved) + " of " + Ui.size(r.size) + ". Continues when your Mac is back.";
        switch (r.state) {
            case "offered":
                return Ui.size(r.size);
            case "moving":
                String l = r.speed > 1000 ? Ui.left((r.size - r.moved) / r.speed) : "";
                return Ui.size(r.moved) + " of " + Ui.size(r.size) + (l.isEmpty() ? "" : ", " + l);
            case "paused":
                return "Paused at " + Ui.size(r.moved) + " of " + Ui.size(r.size);
            case "done":
                return Ui.size(r.size) + (r.toMac() ? " sent in " : " saved in ") + Ui.took(r.took);
            case "cancelled":
                return r.err.isEmpty() ? "Cancelled" : r.err;
            default:
                return r.err.isEmpty() ? "Failed" : r.err;
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (ActivityNotFoundException | SecurityException e) {
            say("No app on this phone opens that. It is in Downloads, in the Hop folder.");
        }
    }

    private void copy(String t) {
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("Hop", t));
        say("Copied");
    }

    // ---------- choosing what to send ----------

    private void photos(boolean overBluetooth) {
        bluetooth = overBluetooth;
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) i = new Intent(MediaStore.ACTION_PICK_IMAGES).putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
        else i = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(i, PHOTOS);
        } catch (ActivityNotFoundException e) {
            files(overBluetooth);
        }
    }

    private void files(boolean overBluetooth) {
        bluetooth = overBluetooth;
        startActivityForResult(new Intent(this, BrowseActivity.class).putExtra("bluetooth", overBluetooth), FILES);
    }

    @Override protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        if (res != RESULT_OK) return;
        if (req == FILES && BrowseActivity.chosen != null) {
            List<Item> it = BrowseActivity.chosen;
            BrowseActivity.chosen = null;
            if (bluetooth) overBluetooth(it);
            else eng.sendItems(it);
            return;
        }
        List<Uri> us = new ArrayList<>();
        if (d != null && d.getClipData() != null) for (int i = 0; i < d.getClipData().getItemCount(); i++) us.add(d.getClipData().getItemAt(i).getUri());
        else if (d != null && d.getData() != null) us.add(d.getData());
        if (us.isEmpty()) return;
        if (!bluetooth) {
            eng.sendUris(us);
            return;
        }
        List<Item> it = new ArrayList<>();
        for (Uri u : us) {
            Item x = new Item();
            x.uri = u;
            String t = getContentResolver().getType(u);
            x.name = t != null && t.startsWith("video/") ? "v.mp4" : "p.jpg";
            it.add(x);
        }
        overBluetooth(it);
    }

    private void overBluetooth(List<Item> it) {
        if (!Bluetooth.send(this, it)) say("This phone did not open its Bluetooth sender. Share the file from your file manager and pick Bluetooth.");
    }

    private void words() {
        LinearLayout b = ui.column();
        b.addView(ui.text("Send text or a link", 23, ui.ink, true));
        EditText e = field("", 4);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        e.setContentDescription("Text to send");
        b.addView(e, ui.wide(14));
        Dialog d = ui.sheet(b);
        LinearLayout l = ui.line();
        l.addView(ui.button("Paste", false, () -> {
            ClipData c = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClip();
            if (c != null && c.getItemCount() > 0) e.getText().insert(Math.max(0, e.getSelectionStart()), c.getItemAt(0).coerceToText(this));
        }), ui.share(0));
        l.addView(ui.button("Send", true, () -> {
            d.dismiss();
            eng.sendText(e.getText().toString());
        }), ui.share(10));
        b.addView(l, ui.wide(14));
        showTyping(d, e);
    }

    private void askBluetooth() {
        LinearLayout b = ui.column();
        b.addView(ui.text("Send with Android’s Bluetooth", 23, ui.ink, true));
        b.addView(ui.text("This is for computers without Hop. For your Mac, choose Bluetooth on the first screen instead.", 15, ui.soft, false), ui.wide(6));
        b.addView(ui.text("First time: pair the two in Bluetooth settings, and turn on Bluetooth Sharing on the computer.", 15, ui.soft, false), ui.wide(10));
        Dialog d = ui.sheet(b);
        LinearLayout l = ui.line();
        l.addView(ui.button("Photos", true, () -> {
            d.dismiss();
            photos(true);
        }), ui.share(0));
        l.addView(ui.button("Files", true, () -> {
            d.dismiss();
            files(true);
        }), ui.share(10));
        b.addView(l, ui.wide(18));
        b.addView(ui.quiet("Open Bluetooth settings", ui.link, () -> open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))), ui.wide(6));
        d.show();
    }

    // ---------- settings ----------

    private void settings() {
        LinearLayout b = ui.column();
        b.addView(ui.text("Settings", 23, ui.ink, true));
        LinearLayout g = ui.group(ui.lift, 16);
        g.addView(toggle("Save files without asking", "They go to Downloads, in the Hop folder", eng.auto(), eng::auto));
        g.addView(toggle("Stay ready in the background", "Your Mac can send while Hop is closed", eng.background(), eng::background));
        b.addView(g, ui.wide(16));
        Dialog d = ui.sheet(b);
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (!power.isIgnoringBatteryOptimizations(getPackageName())) b.addView(ui.quiet("Keep sending with the screen off", ui.link, () -> {
            d.dismiss();
            open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        }), ui.wide(6));
        TextView test = ui.quiet("Check the speed", ui.link, () -> {});
        TextView result = ui.text("", 15, ui.soft, false);
        result.setVisibility(View.GONE);
        Ui.tap(test, () -> {
            result.setVisibility(View.VISIBLE);
            result.setText("Checking for 4 seconds");
            test.setEnabled(false);
            eng.speed(x -> {
                result.setText(x);
                test.setEnabled(true);
            });
        });
        b.addView(test, ui.wide(6));
        b.addView(result, ui.wide(2));
        b.addView(ui.quiet("Send with Android’s Bluetooth", ui.link, () -> {
            d.dismiss();
            askBluetooth();
        }), ui.wide(6));
        b.addView(ui.quiet("Disconnect from " + eng.mac.name, ui.bad, () -> {
            d.dismiss();
            eng.forget();
        }), ui.wide(6));
        TextView v = ui.text("Hop 2.4", 13, ui.soft, false);
        v.setGravity(Gravity.CENTER);
        b.addView(v, ui.wide(4));
        d.show();
    }

    private interface Flip {
        void set(boolean v);
    }

    private View toggle(String title, String sub, boolean on, Flip s) {
        LinearLayout l = ui.line();
        l.setMinimumHeight(ui.dp(64));
        l.setPadding(ui.dp(16), ui.dp(10), ui.dp(12), ui.dp(10));
        LinearLayout w = ui.column();
        w.addView(ui.text(title, 16, ui.ink, false));
        w.addView(ui.text(sub, 13, ui.soft, false));
        l.addView(w, ui.share(0));
        Switch t = new Switch(this);
        t.setChecked(on);
        t.setContentDescription(title);
        android.graphics.drawable.GradientDrawable knob = ui.round(Ui.WHITE, 14), track = ui.round(0, 16);
        knob.setSize(ui.dp(27), ui.dp(27));
        track.setSize(ui.dp(51), ui.dp(31));
        track.setColor(new android.content.res.ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0xFF34C759, ui.dark ? 0xFF55555A : 0xFFD6D6DB}));
        t.setThumbDrawable(new android.graphics.drawable.InsetDrawable(knob, ui.dp(2)));
        t.setTrackDrawable(track);
        t.setShowText(false);
        t.setSwitchMinWidth(ui.dp(51));
        t.setBackground(null);
        t.setOnCheckedChangeListener((x, v) -> s.set(v));
        l.addView(t);
        l.setOnClickListener(x -> t.toggle());
        return l;
    }
}
