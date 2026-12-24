package app.hop;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.HttpsURLConnection;

/** Everything that happens without a screen: the link to the Mac, sending, receiving and pairing. */
final class Engine {
    interface Watcher {
        void changed();
        void say(String text);
    }

    /** A first connection in progress. Both the Mac and the person holding the phone have to agree. */
    static final class Pairing {
        final Mac mac;
        volatile String number = "", error = "";
        volatile boolean allowed, matched, stopped;
        Pairing(Mac m) {
            mac = m;
        }
    }

    /** Files on their way to the Mac. */
    static final class Up {
        final List<Item> items = new ArrayList<>();
        String label = "";
        boolean folder;
        long size;
        volatile String id = "", error = "";
        volatile boolean stop;
        String title() {
            return folder || items.size() < 2 ? label : label + " and " + (items.size() - 1) + " more";
        }
    }

    private static final class Down {
        volatile boolean stop;
    }

    private static final class Refused extends IOException {}

    private static final class Unreadable extends IOException {
        Unreadable(String name) {
            super(name);
        }
    }

    private static Engine me;

    static synchronized Engine get(Context c) {
        if (me == null) me = new Engine(c.getApplicationContext());
        return me;
    }

    private static String device = "Android phone";
    final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Watcher> watchers = new CopyOnWriteArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool(), sending = Executors.newSingleThreadExecutor(), saving = Executors.newSingleThreadExecutor();
    private final Object wake = new Object();
    private final Set<Flow> flows = ConcurrentHashMap.newKeySet();

    volatile Mac mac;
    private volatile Net net;
    volatile boolean on;
    private volatile long sentAt = System.nanoTime() - 60_000_000_000L; // when bytes of a file last went out
    volatile String macVersion = "";
    volatile List<Row> rows = Collections.emptyList();
    volatile Pairing pairing;
    final List<Up> ups = new CopyOnWriteArrayList<>();
    final Map<String, Object> downs = new ConcurrentHashMap<>();
    private final Set<String> seen = new HashSet<>(), tried = new HashSet<>();
    private final AtomicInteger reading = new AtomicInteger();
    private boolean first = true, kicked;
    private int visible;
    private volatile HttpsURLConnection link;
    final Direct direct;
    final Blue blue;
    static volatile String can = ""; // which ways this phone is allowed to use, for the Mac
    private volatile boolean queued;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock radio, quick;

    private static final class Flow {
        final HttpsURLConnection c;
        final Net n;
        volatile long last = System.nanoTime();
        Flow(HttpsURLConnection c, Net n) {
            this.c = c;
            this.n = n;
        }
    }

    private Engine(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("hop", Context.MODE_PRIVATE);
        device = deviceName(c);
        direct = new Direct(c, prefs, () -> {
            changed();
            near();
        });
        blue = new Blue(c, this::tunnel, this::changed);
        String m = prefs.getString("mac", null);
        if (m != null) use(Mac.read(m));
        if (mac != null) remember(mac);
        pool.execute(this::tidy);
        Thread t = new Thread(this::follow, "hop-link");
        t.setDaemon(true);
        t.start();
        Thread w = new Thread(this::watchdog, "hop-watch");
        w.setDaemon(true);
        w.start();
        Thread d = new Thread(this::mind, "hop-direct");
        d.setDaemon(true);
        d.start();
        try {
            Net.manager(c).registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) {
                    kick();
                }
            });
        } catch (RuntimeException e) {
            Log.w("Hop", e);
        }
    }

    private static String deviceName(Context c) {
        String n = Settings.Global.getString(c.getContentResolver(), "device_name");
        if (n == null || n.trim().isEmpty()) n = Build.MANUFACTURER + " " + Build.MODEL;
        return n.trim();
    }

    /** The name in a form that fits a request header. */
    static String phoneName() {
        String s = device.replaceAll("[^\\x20-\\x7E]", "").trim();
        return s.isEmpty() ? "Android phone" : s;
    }

    private void use(Mac m) {
        mac = m;
        net = m == null ? null : new Net(ctx, m);
    }

    // ---------- settings ----------

    boolean auto() {
        return prefs.getBoolean("auto", true);
    }

    void auto(boolean v) {
        prefs.edit().putBoolean("auto", v).apply();
        if (v) pool.execute(this::acceptAll);
        changed();
    }

    boolean background() {
        return prefs.getBoolean("background", true);
    }

    void background(boolean v) {
        prefs.edit().putBoolean("background", v).apply();
        kick();
        refresh();
    }

    /** The Mac carries the matching phone app, so it can offer an update. */
    boolean updateReady() {
        try {
            String[] a = macVersion.split("\\."), b = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName.split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int x = i < a.length ? Integer.parseInt(a[i]) : 0, y = i < b.length ? Integer.parseInt(b[i]) : 0;
                if (x != y) return x > y;
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
            // no version to compare
        }
        return false;
    }

    // ---------- telling the screen ----------

    void watch(Watcher w) {
        watchers.add(w);
        if (visible++ == 0) wantDirect();
        kick();
        refresh();
    }

    void unwatch(Watcher w) {
        watchers.remove(w);
        visible--;
        // Leave a moment for the next screen of Hop to open before dropping the link.
        main.postDelayed(() -> {
            if (!wanted()) hangUp();
            near();
        }, 3000);
    }

    void changed() {
        if (queued) return;
        queued = true;
        main.post(() -> {
            queued = false;
            for (Watcher w : watchers) w.changed();
            HopService.update(this);
        });
    }

    void say(String s) {
        main.post(() -> {
            for (Watcher w : watchers) w.say(s);
            if (watchers.isEmpty()) HopService.tell(ctx, "Hop", s);
        });
    }

    boolean busy() {
        return !ups.isEmpty() || !downs.isEmpty() || reading.get() > 0;
    }

    private boolean wanted() {
        return mac != null && (visible > 0 || busy() || background());
    }

    /** Starts or stops what keeps Hop alive with the screen off. */
    void refresh() {
        main.post(() -> {
            boolean b = busy();
            if (cpu == null) {
                cpu = ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hop:move");
                cpu.setReferenceCounted(false);
                WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    radio = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "hop:move");
                    radio.setReferenceCounted(false);
                    quick = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "hop:quick"); // works while Hop is on screen
                    quick.setReferenceCounted(false);
                }
            }
            if (b) {
                cpu.acquire(6 * 3600_000L);
                if (radio != null) {
                    radio.acquire();
                    quick.acquire();
                }
            } else {
                if (cpu.isHeld()) cpu.release();
                if (radio != null && radio.isHeld()) radio.release();
                if (quick != null && quick.isHeld()) quick.release();
            }
            HopService.want(ctx, b || mac != null && background());
            changed();
        });
    }

    // ---------- the link to the Mac ----------

    private void kick() {
        synchronized (wake) {
            kicked = true;
            wake.notifyAll();
        }
    }

    private void hangUp() {
        HttpsURLConnection c = link;
        if (c != null) pool.execute(c::disconnect);
    }

    private void rest(long ms) {
        synchronized (wake) {
            long end = System.nanoTime() + ms * 1_000_000;
            while (!kicked) {
                long left = (end - System.nanoTime()) / 1_000_000;
                if (left <= 0) break;
                try {
                    wake.wait(left);
                } catch (InterruptedException e) {
                    return;
                }
            }
            kicked = false;
        }
    }

    private volatile CountDownLatch finding;

    private void follow() {
        long pause = 500;
        int silent = 0;
        while (true) {
            Mac m = mac;
            Net n = net;
            if (m == null || n == null || !wanted()) {
                rest(3600_000);
                continue;
            }
            for (int i = 0; switching && i < 6 && mac == m; i++) if (find(m)) break;
            switching = false;
            int tunnel = m.tunnel;
            try {
                listen(n);
                pause = 500;
            } catch (Refused e) {
                known(m.id, null);
                if (mac == m) {
                    forget();
                    say("Your Mac disconnected this phone. Connect again when you need it.");
                }
            } catch (IOException | RuntimeException e) {
                Log.i("Hop", "link: " + e);
            }
            if (on) {
                pause = 500;
                silent = 0;
            } else if (tunnel > 0 && tunnel == m.tunnel && ++silent > 1) blue.hangUp(); // there, but nobody answers
            link = null;
            // Files still going out prove that the Mac is there, even if this small side channel broke on a full link.
            if (switching && mac == m) continue;
            if (on && mac == m && System.nanoTime() - sentAt < 10_000_000_000L) {
                rest(500);
                continue;
            }
            on = false;
            changed();
            if (mac != m || !wanted()) continue;
            find(m);
            rest(pause);
            pause = Math.min(pause * 2, visible > 0 || busy() ? 3000 : 60000);
        }
    }

    /** The Mac may have a new address, so look for the one with the same identity. */
    private boolean find(Mac m) {
        if (m.tunnel > 0 && !onDirect) return true;
        CountDownLatch got = finding = new CountDownLatch(1);
        Finder f = new Finder(ctx, x -> {
            if (switching && onDirect && !direct.leadsTo(x.host)) return; // a late answer from the network that it left
            if (x.id.equals(m.id) && x.fp.equals(m.fp) && mac == m) {
                if (!x.host.equals(m.host) || x.port != m.port) {
                    m.host = x.host;
                    m.port = x.port;
                    prefs.edit().putString("mac", m.write()).apply();
                }
                m.tunnel = 0;
                got.countDown();
            }
        });
        f.start();
        try {
            return got.await(4, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            return false; // try again later
        } finally {
            f.stop();
        }
    }

    private void listen(Net n) throws IOException {
        HttpsURLConnection c = n.open("GET", "/api/events");
        c.setReadTimeout(25000); // the Mac says something every 5 seconds
        link = c;
        try {
            int code = c.getResponseCode();
            if (code == 403) throw new Refused();
            if (code != 200) throw new IOException("status " + code);
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String ev = "";
            for (String l; (l = r.readLine()) != null; ) {
                if (l.startsWith("event: ")) ev = l.substring(7);
                else if (l.startsWith("data: ")) {
                    if (ev.equals("state")) state(new JSONObject(l.substring(6)));
                    else if (ev.equals("tick")) pool.execute(this::beat);
                }
                if (!wanted()) return;
            }
        } catch (JSONException e) {
            throw new IOException(e);
        } finally {
            c.disconnect();
        }
    }

    private void beat() {
        try {
            Net n = net;
            if (n != null) n.call("POST", "/api/beat", null, overDirect() ? direct.mhz + ",0,0" : null);
        } catch (IOException ignored) {
            // the link itself notices
        }
    }

    private void state(JSONObject o) {
        List<Row> rs = Row.read(o.optJSONArray("items"));
        Mac m = mac;
        String name = o.optString("mac");
        if (m != null && !name.isEmpty() && !name.equals(m.name)) {
            m.name = name;
            prefs.edit().putString("mac", m.write()).apply();
        }
        rows = rs;
        macVersion = o.optString("v");
        if (!on) {
            on = true;
            synchronized (wake) {
                wake.notifyAll();
            }
            near();
            pool.execute(() -> tellDirect(false));
        }
        for (Row r : rs) {
            if (seen.add(r.id) && !first && !r.toMac()) {
                if (r.text) HopService.tell(ctx, "Text from your Mac", r.label);
                else if (r.state.equals("offered") && !auto()) HopService.tell(ctx, "Your Mac wants to send " + r.title(), "Open Hop to save it");
            }
        }
        first = false;
        band = o.optInt("band");
        String next = hope;
        hope = "";
        way = next.isEmpty() ? o.optString("way", "wifi") : next;
        if (!next.isEmpty() && !next.equals(o.optString("way"))) pool.execute(() -> tellWay(next));
        near();
        JSONObject wish = o.optJSONObject("direct");
        if (wish != null && !wish.optString("id").equals(lastWish)) {
            lastWish = wish.optString("id");
            if (!wish.optBoolean("on")) endDirect();
            else if (direct.allowed()) goDirect();
            else say("Your Mac wants a direct link. Tap Direct here once to allow it.");
        }
        if (o.optBoolean("brief")) boost = true;
        if (auto()) acceptAll();
        changed();
    }

    // ---------- the three ways: on the same Wi-Fi, a direct link, or Bluetooth ----------

    volatile String way = "wifi"; // what was chosen last, on either side
    private volatile String hope = ""; // chosen here while there was no link, so the Mac has not heard of it
    volatile int band; // what the Mac's Wi-Fi is on, in GHz

    /** Someone tapped one of the three. The Mac does its part as soon as there is any link to it. */
    void choose(String w) {
        way = w;
        able(); // Android may have asked just now
        if (!w.equals("direct")) {
            direct.error = "";
            if (!overDirect()) endDirect();
        }
        if (on) pool.execute(() -> tellWay(w));
        else {
            hope = w.equals("wifi") ? "" : w;
            if (w.equals("direct")) goDirect();
            awayAt = System.nanoTime();
            kick();
        }
        near();
        changed();
    }

    private void tellWay(String w) {
        for (int i = 0; i < 4 && way.equals(w); i++) {
            try {
                Net n = net;
                Net.Reply r = n == null ? null : n.call("POST", "/api/way", new JSONObject().put("way", w));
                if (r != null && r.code != 204) say(r.code == 404 ? "Open the newer Hop on your Mac first." : r.text);
                return;
            } catch (IOException | JSONException e) {
                // The answer gets lost when the two change over at once, which is what was asked for.
                try {
                    Thread.sleep(700);
                } catch (InterruptedException x) {
                    return;
                }
                if (via().equals(w)) return;
            }
        }
        if (way.equals(w)) say("Your Mac did not answer. Try again.");
    }

    /** Whether the Mac may find this phone over Bluetooth now, which is only while it could be of use. */
    private void tune() {
        Mac m = mac;
        boolean b = blue.allowed(), use = visible > 0 || wanted();
        blue.open(b && (use && (way.equals("blue") || way.equals("direct") && overBlue()) || m != null && !on && (visible > 0 || busy())), !on && !hope.isEmpty(), m == null ? "" : m.id);
        able();
    }

    private void able() {
        can = "wifi" + (direct.allowed() ? ",direct" : "") + (blue.allowed() && blue.radioOn() ? ",blue" : "");
    }

    /** Bluetooth has brought a way to a Mac, or that way has ended. */
    private void tunnel(int port) {
        Mac m = mac;
        if (port == 0) {
            for (Mac x : nearby) if (x.host.startsWith("127.")) leave(x);
            if (m == null || m.tunnel == 0) return;
            m.tunnel = 0;
            moved();
            return;
        }
        pool.execute(() -> {
            try {
                Mac x = Finder.who(ctx, "127.0.0.1", port);
                if (m == null) met(x);
                else if (m != mac || !x.id.equals(m.id) || !x.fp.equals(m.fp)) blue.hangUp();
                else if (!onDirect) {
                    m.tunnel = port;
                    CountDownLatch f = finding;
                    if (f != null) f.countDown();
                    moved();
                }
            } catch (IOException e) {
                Log.i("Hop", "bluetooth: " + e);
                blue.hangUp();
            }
        });
    }

    /** How the Mac is connected now, or nothing. */
    String via() {
        return !on ? "" : overBlue() ? "blue" : overDirect() ? "direct" : "wifi";
    }

    /** What this phone's Wi-Fi is on, in GHz. */
    int phoneBand() {
        String s = Net.radio(ctx);
        int mhz = s.isEmpty() ? 0 : Integer.parseInt(s.substring(0, s.indexOf(',')));
        return mhz > 5900 ? 6 : mhz > 4000 ? 5 : mhz > 0 ? 2 : 0;
    }

    /** The two are on the same Wi-Fi, but one of them on its slow band. */
    boolean slowWifi() {
        return via().equals("wifi") && (band == 2 || phoneBand() == 2);
    }

    boolean overBlue() {
        Mac m = mac;
        return on && m != null && m.tunnel > 0;
    }

    // ---------- the direct link ----------

    private final Object minder = new Object();
    private String lastWish = "";
    private volatile boolean resting, asking, onDirect, switching, used;
    private boolean wasUp;
    private volatile boolean boost; // the Mac left its Wi-Fi for this, so end it soon after
    private volatile long awayAt = System.nanoTime(), usedAt;

    private static long since(long t) {
        return (System.nanoTime() - t) / 1_000_000_000L;
    }

    /** The person did something that needs the Mac, so the phone may look for it on its own network again. */
    private void wantDirect() {
        resting = false;
        direct.error = "";
        awayAt = usedAt = System.nanoTime();
        near();
    }

    private void near() {
        synchronized (minder) {
            minder.notifyAll();
        }
    }

    /** Whether this Mac knows how to join. It was told over the encrypted link, so nothing has to be typed. */
    boolean directKnown() {
        Mac m = mac;
        return m != null && direct.allowed() && prefs.getString("directTold", "").equals(m.id);
    }

    boolean overDirect() {
        Mac m = mac;
        return on && m != null && m.tunnel == 0 && direct.leadsTo(m.host);
    }

    void tellDirect(boolean go) {
        Mac m = mac;
        Net n = net;
        if (m == null || n == null || !direct.allowed()) return;
        able();
        try {
            Net.Reply r = n.call("POST", "/api/direct", new JSONObject().put("name", direct.name).put("pass", direct.pass).put("go", go).put("log", direct.story()));
            if (r.code != 204) return;
            prefs.edit().putString("directTold", m.id).apply();
            changed();
        } catch (IOException | JSONException e) {
            Log.i("Hop", "direct: " + e);
        }
    }

    /** Someone asked for it, on either side. */
    void goDirect() {
        wantDirect();
        boost = on;
        asking = true;
        direct.start();
    }

    void endDirect() {
        resting = true;
        asking = false;
        direct.stop();
    }

    /** The Mac has just moved to another network. Do not wait for the old connections to notice. */
    private void moved() {
        if (!on) {
            kick();
            return;
        }
        switching = true;
        Net n = net;
        if (n != null) n.cut();
        kick();
    }

    private boolean moving() {
        if (busy()) return true;
        for (Row r : rows) if (r.live() && r.state.equals("moving")) return true;
        return false;
    }

    /** Starts the phone's own network when the Mac is nowhere to be found, and ends it when it is no longer of use. */
    private void mind() {
        while (true) {
            try {
                boolean idle = visible <= 0 && !busy() && direct.state == Direct.OFF && !onDirect;
                synchronized (minder) {
                    minder.wait(idle ? 3600_000 : 1000);
                }
            } catch (InterruptedException e) {
                return;
            }
            try {
                minding();
            } catch (RuntimeException e) {
                Log.w("Hop", e);
            }
        }
    }

    private void minding() {
        tune();
        if (on) awayAt = System.nanoTime();
        if (on && direct.state == Direct.OFF) resting = false; // a shared network is back
        boolean j = direct.state == Direct.UP && direct.joined, up = direct.state == Direct.UP;
        if (wasUp && !up && on && !onDirect) pool.execute(() -> tellDirect(false)); // how it went, for the check on the Mac
        wasUp = up;
        if (j != onDirect) {
            onDirect = j;
            if (j) usedAt = System.nanoTime();
            used = false;
            moved();
        }
        if (direct.state == Direct.UP && !j && overBlue() && !asking && !way.equals("direct")) endDirect(); // no longer needed
        if (direct.state == Direct.UP) {
            direct.look();
            if (asking) {
                asking = false;
                if (on && !j) pool.execute(() -> tellDirect(true));
            }
            if (j && moving()) {
                usedAt = System.nanoTime();
                used = true;
            }
            // Nothing to do: give the Mac its Wi-Fi back, and save this phone's battery.
            // A Mac needs a while to find it, though, so someone who asked for it can put the phone down.
            if (since(usedAt) > (!j && !used && way.equals("direct") ? 120 : visible <= 0 && !busy() ? 25 : j && boost ? used ? 20 : 60 : j ? 180 : 600)) endDirect();
        } else if (direct.state == Direct.OFF && !resting && !on && !way.equals("blue") && directKnown() && (visible > 0 || !ups.isEmpty())
                && direct.error.isEmpty() && since(awayAt) > 6) {
            boost = false;
            direct.start();
        }
    }

    private void acceptAll() {
        for (Row r : rows)
            if (!r.toMac() && !r.text && (r.state.equals("offered") || r.state.equals("paused"))) {
                synchronized (tried) {
                    if (!tried.add(r.id)) continue;
                }
                accept(r);
            }
    }

    // ---------- Macs nearby ----------

    volatile List<Mac> nearby = Collections.emptyList();
    private volatile Finder scan;

    void scan(boolean yes) {
        if (yes == (scan != null)) return;
        if (!yes) {
            scan.stop();
            scan = null;
            nearby = Collections.emptyList();
            return;
        }
        Finder f = scan = new Finder(ctx, this::met);
        f.start();
        pool.execute(() -> {
            while (scan == f) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    return;
                }
                // Asking again keeps the list true, and lets the Mac show this phone as nearby.
                for (Mac m : nearby) {
                    try {
                        met(Finder.who(ctx, m.host, m.port));
                    } catch (IOException e) {
                        if (++m.missed > 2) leave(m);
                    }
                }
            }
        });
    }

    private synchronized void met(Mac m) {
        List<Mac> l = new ArrayList<>(nearby);
        l.removeIf(x -> x.id.equals(m.id));
        l.add(m);
        l.sort((a, b) -> (a.name + a.id).compareTo(b.name + b.id));
        nearby = l;
        if (m.invite && pairing == null && mac == null) pair(m);
        changed();
    }

    private synchronized void leave(Mac m) {
        List<Mac> l = new ArrayList<>(nearby);
        l.remove(m);
        nearby = l;
        changed();
    }

    // ---------- pairing ----------

    void pair(Mac m) {
        Pairing old = pairing;
        if (old != null) old.stopped = true;
        Pairing p = new Pairing(m);
        pairing = p;
        changed();
        pool.execute(() -> {
            try {
                pair(p);
            } catch (IOException | JSONException | RuntimeException e) {
                Log.i("Hop", "pair: " + e);
                if (p.error.isEmpty()) p.error = "Your Mac stopped answering. Check that both are on the same Wi-Fi and try again.";
            }
            changed();
        });
    }

    /** For an address typed in by hand, or one that a link carried. */
    void pair(String address) {
        String a = address.trim().replaceFirst("^https?://", "").replaceAll("/.*$", "");
        int c = a.lastIndexOf(':');
        String host = c > 0 ? a.substring(0, c) : a;
        int port = Finder.PORT;
        try {
            if (c > 0) port = Integer.parseInt(a.substring(c + 1));
        } catch (NumberFormatException e) {
            port = -1;
        }
        Mac m = new Mac();
        m.host = host;
        m.port = port;
        m.name = "your Mac";
        if (!host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || port < 1 || port > 65535) {
            say("That does not look like the address from your Mac. It has numbers like 192.168.1.20:4747.");
            return;
        }
        pair(m);
    }

    private void pair(Pairing p) throws IOException, JSONException {
        Mac m;
        try {
            m = Finder.who(ctx, p.mac.host, p.mac.port);
        } catch (IOException e) {
            p.error = "No answer from " + p.mac.address() + ". Check that Hop is open on your Mac and both are on the same Wi-Fi.";
            return;
        }
        p.mac.name = m.name;
        Mac old = known(m.id);
        if (old != null && old.fp.equals(m.fp)) { // approved before, and provably the same Mac
            m.token = old.token;
            int code = new Net(ctx, m).call("POST", "/api/beat", null).code;
            if (code == 204) {
                if (!p.stopped) connect(m);
                return;
            }
            m.token = "";
            if (code == 403) known(m.id, null); // someone chose Disconnect on the Mac
        }
        Net n = new Net(ctx, m); // from here on only the certificate that was just shown is accepted
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        Net.Reply r = n.call("POST", "/api/hello", new JSONObject().put("name", device).put("commit", Net.hex(Net.sha256(nonce))));
        if (r.code != 200) {
            p.error = r.text;
            return;
        }
        String rid = r.json().getString("rid");
        byte[] theirs = Net.unhex(r.json().getString("nonce"));
        r = n.call("POST", "/api/hello/" + rid, new JSONObject().put("nonce", Net.hex(nonce)));
        if (r.code != 204) {
            p.error = r.text;
            return;
        }
        p.number = matchNumber(m.fp, nonce, theirs);
        changed();
        String token = null;
        for (long end = System.nanoTime() + 90_000_000_000L; !p.stopped && System.nanoTime() < end && !(token != null && p.matched); ) {
            if (token == null) {
                r = n.call("GET", "/api/hello/" + rid, null);
                if (r.code != 200) break;
                String s = r.json().optString("state");
                if (s.equals("declined")) {
                    p.error = "The request was declined on your Mac.";
                    return;
                }
                if (s.equals("allowed")) {
                    token = r.json().getString("token");
                    p.allowed = true;
                    changed();
                }
            }
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                return;
            }
        }
        if (p.stopped) return;
        if (token == null || !p.matched) {
            p.error = "That took too long. Try again.";
            return;
        }
        m.token = token;
        connect(m);
    }

    private void connect(Mac m) {
        m.invite = false;
        if (m.host.startsWith("127.")) { // they met over Bluetooth
            m.tunnel = m.port;
            m.port = Finder.PORT;
        }
        remember(m);
        prefs.edit().putString("mac", m.write()).apply();
        first = true;
        rows = Collections.emptyList();
        use(m);
        pairing = null;
        kick();
        refresh();
    }

    // Macs that approved this phone. They stay here after Disconnect, so connecting again takes one tap.

    private JSONObject known() {
        try {
            return new JSONObject(prefs.getString("known", "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    Mac known(String id) {
        String s = known().optString(id);
        return s.isEmpty() ? null : Mac.read(s);
    }

    private void known(String id, String value) {
        try {
            prefs.edit().putString("known", known().put(id, value).toString()).apply();
        } catch (JSONException e) {
            Log.w("Hop", e);
        }
    }

    private void remember(Mac m) {
        known(m.id, m.write());
    }

    static String matchNumber(String fp, byte[] phone, byte[] mac) {
        byte[] s = Net.sha256(Net.unhex(fp), phone, mac);
        long v = (s[0] & 255L) << 24 | (s[1] & 255L) << 16 | (s[2] & 255L) << 8 | s[3] & 255L;
        return String.format(java.util.Locale.ROOT, "%04d", v % 10000);
    }

    void stopPairing() {
        Pairing p = pairing;
        if (p != null) p.stopped = true;
        pairing = null;
        changed();
    }

    void forget() {
        use(null);
        on = false;
        endDirect();
        rows = Collections.emptyList();
        prefs.edit().remove("mac").apply();
        for (Up u : ups) u.stop = true;
        for (Object d : downs.values()) ((Down) d).stop = true;
        hangUp();
        kick();
        refresh();
    }

    // ---------- phone to Mac ----------

    void sendUris(List<Uri> uris) {
        reading.incrementAndGet();
        HopService.hold(ctx, uris);
        pool.execute(() -> {
            List<Item> it = new ArrayList<>();
            int bad = 0;
            for (Uri u : uris) {
                try {
                    it.add(Item.of(ctx, u));
                } catch (IOException | RuntimeException e) {
                    Log.w("Hop", "cannot read " + u, e);
                    bad++;
                }
            }
            if (bad > 0) say(bad == 1 ? "One file could not be read." : bad + " files could not be read.");
            sendItems(it);
            reading.decrementAndGet();
            refresh();
        });
    }

    void sendItems(List<Item> items) {
        if (items.isEmpty()) return;
        Up u = new Up();
        u.items.addAll(items);
        u.label = items.get(0).name;
        int cut = items.get(0).rel.indexOf('/');
        if (cut > 0) {
            String top = items.get(0).rel.substring(0, cut + 1);
            u.label = top.substring(0, cut);
            u.folder = items.stream().allMatch(i -> i.rel.startsWith(top));
        }
        for (Item i : items) u.size += i.size;
        ups.add(u);
        wantDirect();
        refresh();
        kick();
        sending.execute(() -> {
            try {
                send(u);
            } catch (JSONException | InterruptedException | RuntimeException e) {
                Log.e("Hop", "send", e);
                say("Sending stopped: " + e.getMessage());
            }
            for (Item i : u.items) if (i.copy) i.file.delete();
            ups.remove(u);
            if (!u.error.isEmpty()) say(u.error);
            refresh();
        });
    }

    private void awaitLink(Up u) throws InterruptedException {
        while (!on && !u.stop) {
            synchronized (wake) {
                wake.wait(1000);
            }
        }
    }

    private void send(Up u) throws JSONException, InterruptedException {
        JSONArray files = new JSONArray();
        String thumb = null;
        for (Item i : u.items) {
            JSONObject o = new JSONObject().put("name", i.name).put("size", i.size).put("mtime", i.time);
            if (!i.rel.isEmpty()) o.put("rel", i.rel);
            files.put(o);
            if (thumb == null && i.isMedia()) thumb = i.thumb(ctx);
        }
        JSONObject body = new JSONObject().put("files", files).put("thumb", thumb == null ? "" : thumb);
        for (int again = 0; !u.stop; ) {
            awaitLink(u);
            Net n = net;
            if (u.stop || n == null) return;
            JSONObject j;
            try {
                Net.Reply r = n.call("POST", "/api/up", body);
                if (r.code != 200) {
                    u.error = r.text.isEmpty() ? "Your Mac could not take these files." : r.text;
                    return;
                }
                j = r.json();
            } catch (IOException e) {
                Thread.sleep(700);
                continue;
            }
            u.id = j.getString("id");
            changed();
            if (pieces(u, n, j)) return;
            // The Mac no longer knows this transfer. Either it was cancelled there, or Hop restarted.
            Thread.sleep(600);
            for (Row r : rows) if (r.id.equals(u.id) && !r.live()) return;
            if (++again > 3) {
                u.error = "Your Mac stopped the transfer of " + u.title() + ".";
                return;
            }
        }
    }

    private static final int SENDERS = 4;
    private final java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();

    /** Sends everything the Mac does not have yet, a few pieces at a time. False when the Mac dropped the transfer. */
    private boolean pieces(Up u, Net n, JSONObject j) throws JSONException, InterruptedException {
        long chunk = j.getLong("chunk");
        long small = j.optLong("pack", 0);
        ConcurrentLinkedQueue<long[]> q = new ConcurrentLinkedQueue<>(); // {file, piece}, or {-1, files...} for a pack of small files
        List<Integer> pack = new ArrayList<>();
        long packed = 0;
        JSONArray fs = j.getJSONArray("files");
        String[] ids = new String[fs.length()];
        for (int k = 0; k < ids.length; k++) {
            JSONObject f = fs.getJSONObject(k);
            ids[k] = f.getString("id");
            if (f.optBoolean("done")) continue;
            Set<Integer> have = new HashSet<>();
            JSONArray h = f.optJSONArray("have");
            for (int x = 0; h != null && x < h.length(); x++) have.add(h.getInt(x));
            long size = u.items.get(k).size;
            if (size > 0 && size <= small) {
                if (packed + size > 2 << 20 && !pack.isEmpty() || pack.size() >= 200) {
                    q.add(pack(pack));
                    packed = 0;
                }
                pack.add(k);
                packed += size;
                continue;
            }
            for (int c = 0; c * chunk < size; c++) if (!have.contains(c)) q.add(new long[]{k, c});
        }
        if (!pack.isEmpty()) q.add(pack(pack));
        AtomicInteger gone = new AtomicInteger();
        CountDownLatch all = new CountDownLatch(SENDERS);
        for (int w = 0; w < SENDERS; w++) {
            boolean extra = w > 0;
            pool.execute(() -> {
                try {
                    while (!u.stop && gone.get() == 0) {
                        if (extra && overBlue() && !q.isEmpty()) { // one at a time there, so that a break costs little
                            Thread.sleep(300);
                            continue;
                        }
                        long[] t = q.poll();
                        if (t == null) break;
                        Item it = t[0] < 0 ? null : u.items.get((int) t[0]);
                        long off = it == null ? 0 : t[1] * chunk, len = it == null ? 0 : Math.min(chunk, it.size - off);
                        long wait = 300;
                        while (!u.stop && gone.get() == 0) {
                            while (switching && !u.stop) Thread.sleep(50);
                            int s = 0;
                            try {
                                s = it == null ? putPack(u, n, t) : put(u, n, "/api/up/" + u.id + "/" + ids[(int) t[0]] + "/" + t[1], it, off, len);
                            } catch (Unreadable e) {
                                u.error = e.getMessage() + " could not be read, so it was not sent.";
                                cancel(u);
                            } catch (IOException e) {
                                Log.i("Hop", "piece: " + e);
                                if (switching) continue;
                                // A refusal can get lost when the Mac closes the connection early, so ask.
                                if (!u.stop && forgotten(n, u.id)) s = 410;
                            }
                            if (s == 204) break;
                            if (it == null && !u.stop) {
                                t = missing(n, u, t);
                                if (t.length == 1) break;
                            }
                            if (s == 410 || s == 403) gone.set(1);
                            else if (!u.stop) {
                                Thread.sleep(wait);
                                wait = Math.min(wait * 2, 4000);
                            }
                        }
                    }
                } catch (InterruptedException ignored) {
                    // shutting down
                } finally {
                    all.countDown();
                }
            });
        }
        all.await();
        return gone.get() == 0;
    }

    /** What is left of a pack after a break. Files that arrived whole are not sent twice. */
    private static long[] missing(Net n, Up u, long[] t) {
        try {
            Net.Reply r = n.call("GET", "/api/batch/" + u.id, null);
            if (r.code != 200) return t;
            JSONArray fs = r.json().getJSONArray("files");
            List<Integer> left = new ArrayList<>();
            for (int i = 1; i < t.length; i++) if (!fs.getJSONObject((int) t[i]).optBoolean("done")) left.add((int) t[i]);
            return pack(left);
        } catch (IOException | JSONException e) {
            return t;
        }
    }

    private boolean forgotten(Net n, String id) {
        for (Row r : rows) if (r.id.equals(id) && !r.live()) return true;
        try {
            return n.call("GET", "/api/batch/" + id, null).code == 410;
        } catch (IOException e) {
            return false;
        }
    }

    private int put(Up u, Net n, String path, Item it, long off, long len) throws IOException {
        return stream(n, path, len, (out, f) -> copy(u, it, off, len, out, f));
    }

    private static long[] pack(List<Integer> files) {
        long[] t = new long[files.size() + 1];
        t[0] = -1;
        for (int i = 0; i < files.size(); i++) t[i + 1] = files.get(i);
        files.clear();
        return t;
    }

    /** Small files go together, because one request each would mostly be waiting for answers. */
    private int putPack(Up u, Net n, long[] t) throws IOException {
        long len = 0;
        for (int i = 1; i < t.length; i++) len += 8 + u.items.get((int) t[i]).size;
        return stream(n, "/api/pack/" + u.id, len, (out, f) -> {
            for (int i = 1; i < t.length; i++) {
                Item it = u.items.get((int) t[i]);
                out.write(java.nio.ByteBuffer.allocate(8).putInt((int) t[i]).putInt((int) it.size).array());
                copy(u, it, 0, it.size, out, f);
            }
        });
    }

    private interface Body {
        void write(OutputStream out, Flow f) throws IOException;
    }

    private void copy(Up u, Item it, long off, long len, OutputStream out, Flow f) throws IOException {
        FileInputStream in;
        try {
            in = it.open(ctx);
            if (off > 0) in.getChannel().position(off);
        } catch (IOException | RuntimeException e) {
            throw new Unreadable(it.name);
        }
        try (FileInputStream src = in) {
            byte[] b = new byte[(int) Math.min(1 << 18, len)];
            for (long left = len; left > 0; ) {
                if (u.stop) throw new IOException("stopped");
                int k;
                try {
                    k = src.read(b, 0, (int) Math.min(b.length, left));
                } catch (IOException e) {
                    throw new Unreadable(it.name);
                }
                if (k <= 0) throw new Unreadable(it.name);
                // Small writes, so that a slow link still shows progress and is not mistaken for a dead one.
                for (int at = 0; at < k; at += 1 << 14) {
                    int now = Math.min(1 << 14, k - at);
                    out.write(b, at, now);
                    sent.addAndGet(now);
                    f.last = sentAt = System.nanoTime();
                }
                left -= k;
            }
        }
    }

    private int stream(Net n, String path, long len, Body body) throws IOException {
        HttpsURLConnection c = n.open("PUT", path);
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(len);
        c.setReadTimeout(90000);
        Flow f = new Flow(c, n);
        flows.add(f);
        try {
            OutputStream out = new java.io.BufferedOutputStream(c.getOutputStream(), 1 << 16);
            body.write(out, f);
            out.close();
            f.last = System.nanoTime() + 60_000_000_000L; // what is still on its way has to arrive first
            return Net.reply(c).code;
        } catch (IOException e) {
            c.disconnect();
            throw e;
        } finally {
            flows.remove(f);
        }
    }

    /** Sends throw-away bytes for a few seconds and tells how much this Wi-Fi can carry. */
    void speed(Got<String> g) {
        pool.execute(() -> {
            Net n = net;
            java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
            CountDownLatch all = new CountDownLatch(3);
            long start = System.nanoTime(), end = start + 4_000_000_000L;
            for (int w = 0; w < 3; w++) pool.execute(() -> {
                byte[] junk = new byte[1 << 18];
                new java.util.Random().nextBytes(junk);
                try {
                    while (n != null && System.nanoTime() < end) {
                        int code = stream(n, "/api/speed", junk.length, (out, f) -> out.write(junk));
                        if (code != 204) break;
                        sent.addAndGet(junk.length);
                    }
                } catch (IOException e) {
                    Log.i("Hop", "speed: " + e);
                } finally {
                    all.countDown();
                }
            });
            try {
                all.await();
            } catch (InterruptedException e) {
                return;
            }
            double v = sent.get() * 1e9 / (System.nanoTime() - start);
            String s = v < 1 ? "Your Mac did not answer. Open Hop on it and try again."
                    : (overBlue() ? "Bluetooth" : overDirect() ? "The direct link" : "This Wi-Fi") + " carries about " + Ui.size((long) v) + " per second between your phone and Mac. "
                    + (overBlue() ? "Wi-Fi and Direct are much faster." : v < 3e6 ? "That is slow. Try Direct, it is often much faster."
                    : v < 15e6 ? "That is fine for photos and documents. For big videos, try Direct." : "That is fast enough for big videos.");
            main.post(() -> g.got(s));
        });
    }

    /** Java has no limit on how long a write may hang, so cut a connection that has gone silent. */
    private void watchdog() {
        long then = System.nanoTime();
        double before = 0;
        while (true) {
            try {
                Thread.sleep(flows.isEmpty() ? 1500 : 500);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            double speed = sent.getAndSet(0) * 1e9 / (now - then);
            then = now;
            Net to = net;
            // About a third of a second's worth may wait inside the phone. Less would leave a fast Wi-Fi idle between two
            // answers of the Mac, more would make everything else on a slow one wait.
            if (to != null && !flows.isEmpty()) to.room(Math.max(Net.LEAST, Math.min(3 << 20, (int) (Math.max(speed, before) * .35 / SENDERS) >> 16 << 16)));
            before = speed;
            for (Flow f : flows) {
                long quiet = now - f.last;
                if (quiet > 22_000_000_000L) f.n.cut(); // it did not let go
                else if (quiet > 15_000_000_000L) pool.execute(f.c::disconnect);
            }
        }
    }

    void cancel(Up u) {
        u.stop = true;
        if (!u.id.isEmpty()) cancel(u.id);
        changed();
    }

    void cancel(String id) {
        for (Up u : ups) if (u.id.equals(id)) u.stop = true;
        Down d = (Down) downs.get(id);
        if (d != null) d.stop = true;
        pool.execute(() -> {
            try {
                Net n = net;
                if (n != null) n.call("POST", "/api/cancel/" + id, null);
            } catch (IOException e) {
                say("Your Mac did not answer.");
            }
        });
    }

    void sendText(String t) {
        String s = t.trim();
        if (s.isEmpty()) return;
        pool.execute(() -> {
            try {
                for (int i = 0; i < 100 && !on; i++) Thread.sleep(100);
                Net n = net;
                if (n == null || !on) {
                    say("Your Mac is out of reach. The text was not sent.");
                    return;
                }
                Net.Reply r = n.call("POST", "/api/text", new JSONObject().put("text", s));
                say(r.code == 204 ? "Text sent to your Mac" : r.text);
            } catch (IOException | JSONException e) {
                say("Your Mac did not answer. The text was not sent.");
            } catch (InterruptedException ignored) {
                // shutting down
            }
        });
    }

    interface Got<T> {
        void got(T t);
    }

    void text(String id, Got<String> g) {
        pool.execute(() -> {
            try {
                Net.Reply r = net.call("GET", "/api/text/" + id, null);
                if (r.code == 200) main.post(() -> g.got(r.text));
            } catch (IOException | RuntimeException e) {
                say("Your Mac did not answer.");
            }
        });
    }

    void bytes(String path, Got<byte[]> g) {
        pool.execute(() -> {
            try {
                HttpsURLConnection c = net.open("GET", path);
                if (c.getResponseCode() != 200) return;
                byte[] b = Net.drain(c.getInputStream());
                main.post(() -> g.got(b));
            } catch (IOException | RuntimeException ignored) {
                // no picture, the icon stays
            }
        });
    }

    // ---------- Mac to phone ----------

    void accept(Row r) {
        Down d = new Down();
        if (((ConcurrentHashMap<String, Object>) downs).putIfAbsent(r.id, d) != null) return;
        refresh();
        saving.execute(() -> {
            String bad = "";
            try {
                bad = save(r, d);
            } catch (IOException | JSONException | RuntimeException e) {
                Log.e("Hop", "save", e);
                bad = r.title() + " could not be saved: " + e.getMessage();
            } catch (InterruptedException ignored) {
                // shutting down
            }
            downs.remove(r.id);
            if (!d.stop) {
                if (!bad.isEmpty()) say(bad);
                else HopService.tell(ctx, r.title() + " saved", "In Downloads, Hop");
            }
            refresh();
        });
    }

    private String save(Row r, Down d) throws IOException, JSONException, InterruptedException {
        JSONObject j = null;
        for (int i = 0; j == null && !d.stop; i++) {
            try {
                Net.Reply p = net.call("GET", "/api/batch/" + r.id, null);
                if (p.code != 200) return r.title() + " is no longer offered. Send it again from your Mac.";
                j = p.json();
            } catch (IOException e) {
                if (i > 5) return "Your Mac did not answer.";
                Thread.sleep(1000);
            }
        }
        if (d.stop || j == null) return "";
        long free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        if (r.size - r.moved > free - (200L << 20)) {
            cancel(r.id);
            return "Your phone needs " + Ui.size(r.size) + " but has only " + Ui.size(free) + " free.";
        }
        JSONArray fs = j.getJSONArray("files");
        // Three at a time, so that a folder full of small files does not wait for each one in turn.
        String[] uris = new String[fs.length()];
        AtomicInteger next = new AtomicInteger(), lost = new AtomicInteger();
        String[] trouble = {""};
        CountDownLatch all = new CountDownLatch(3);
        for (int w = 0; w < 3; w++) pool.execute(() -> {
            try {
                for (int i; !d.stop && lost.get() == 0 && (i = next.getAndIncrement()) < fs.length(); ) {
                    JSONObject f = fs.getJSONObject(i);
                    if (f.optBoolean("done")) continue;
                    Uri u = pull(r.id, f.getString("id"), clean(f.getString("name")), folder(r.zip ? f.optString("rel") : ""), f.getLong("size"), d, fs.length() == 1 ? 4 : 2);
                    if (u == null) lost.incrementAndGet();
                    else uris[i] = u.toString();
                }
            } catch (IOException | JSONException | RuntimeException e) {
                Log.e("Hop", "save", e);
                trouble[0] = r.title() + " could not be saved: " + e.getMessage();
                lost.incrementAndGet();
            } catch (InterruptedException ignored) {
                // shutting down
            } finally {
                all.countDown();
            }
        });
        all.await();
        if (d.stop) return "";
        if (lost.get() > 0) return !trouble[0].isEmpty() ? trouble[0] : r.title() + " did not arrive completely. Send it again from your Mac.";
        String firstUri = null;
        int n = 0;
        for (String x : uris) {
            if (x == null) continue;
            if (firstUri == null) firstUri = x;
            n++;
        }
        if (firstUri != null) {
            JSONObject s = saved();
            s.put(r.id, new JSONObject().put("uri", firstUri).put("n", r.zip ? 2 : n));
            for (Iterator<String> it = s.keys(); s.length() > 80 && it.hasNext(); ) {
                it.next();
                it.remove();
            }
            prefs.edit().putString("saved", s.toString()).apply();
        }
        return "";
    }

    static String clean(String n) {
        String s = n.replaceAll("[\\x00-\\x1f/\\\\:*?\"<>|]", "_").trim();
        while (s.startsWith(".")) s = s.substring(1);
        return s.isEmpty() ? "file" : s;
    }

    static String folder(String rel) {
        StringBuilder s = new StringBuilder(Environment.DIRECTORY_DOWNLOADS + "/Hop/");
        String[] p = rel.split("/");
        for (int i = 0; i < p.length - 1; i++) if (!p[i].isEmpty()) s.append(clean(p[i])).append('/');
        return s.toString();
    }

    private static final long PIECE = 8 << 20;

    private Uri pull(String batch, String file, String name, String dir, long size, Down d, int wide) throws IOException, InterruptedException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, Item.mime(name));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("the phone refused a new file");
        note(u, true);
        boolean ok = false;
        try (ParcelFileDescriptor p = cr.openFileDescriptor(u, "rw"); FileOutputStream out = new FileOutputStream(p.getFileDescriptor())) {
            String path = "/get/" + batch + "/" + file;
            if (size <= 2 * PIECE) ok = fetch(path, out.getChannel(), 0, size, size, d);
            else {
                // A big file comes in pieces on several connections, so that one lost packet does not slow all of it down.
                AtomicInteger next = new AtomicInteger(), lost = new AtomicInteger();
                int n = (int) ((size + PIECE - 1) / PIECE);
                RuntimeException[] trouble = {null};
                CountDownLatch all = new CountDownLatch(wide);
                for (int w = 0; w < wide; w++) {
                    boolean extra = w > 0;
                    pool.execute(() -> {
                        try {
                            while (!d.stop && lost.get() == 0) {
                                if (extra && overBlue() && next.get() < n) {
                                    Thread.sleep(300);
                                    continue;
                                }
                                long i = next.getAndIncrement();
                                if (i >= n) break;
                                if (!fetch(path, out.getChannel(), i * PIECE, Math.min(size, (i + 1) * PIECE), size, d)) lost.incrementAndGet();
                            }
                        } catch (InterruptedException e) {
                            lost.incrementAndGet();
                        } catch (RuntimeException e) {
                            trouble[0] = e;
                            lost.incrementAndGet();
                        } finally {
                            all.countDown();
                        }
                    });
                }
                all.await();
                if (trouble[0] != null) throw trouble[0];
                ok = !d.stop && lost.get() == 0;
            }
        } finally {
            if (!ok) cr.delete(u, null, null);
        }
        if (ok) {
            v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(u, v, null, null);
        }
        note(u, false);
        return ok ? u : null;
    }

    /** Gets part of a file, and goes on where it stopped after a break. False when the Mac no longer offers it. */
    private boolean fetch(String path, java.nio.channels.FileChannel out, long at, long to, long size, Down d) throws InterruptedException {
        long last = System.nanoTime();
        byte[] b = new byte[1 << 18];
        while (!d.stop) {
            Net n = net;
            if (n == null) return false;
            try {
                HttpsURLConnection c = n.open("GET", path);
                boolean part = at > 0 || to < size;
                if (part) c.setRequestProperty("Range", "bytes=" + at + "-" + (to - 1));
                int code = c.getResponseCode();
                if (code == 410 || code == 403 || code == 416) return false;
                if (code != (part ? 206 : 200)) throw new IOException("status " + code);
                try (InputStream in = c.getInputStream()) {
                    for (int k; at < to && (k = in.read(b, 0, (int) Math.min(b.length, to - at))) > 0; ) {
                        if (d.stop) break;
                        try {
                            for (java.nio.ByteBuffer x = java.nio.ByteBuffer.wrap(b, 0, k); x.hasRemaining(); ) at += out.write(x, at);
                        } catch (IOException e) {
                            throw new IllegalStateException("the phone is out of space", e);
                        }
                        last = System.nanoTime();
                    }
                    if (at == to) in.read(); // to the very end, so the connection can be used again
                } finally {
                    if (at < to) c.disconnect();
                }
                if (at == to) return true;
            } catch (IOException e) {
                Log.i("Hop", "get: " + e);
                if (at == to) return true;
            }
            if (System.nanoTime() - last > 600_000_000_000L) return false;
            Thread.sleep(700);
        }
        return false;
    }

    /** Remembers half-saved files, so they can be removed if Android ends Hop in the middle of one. */
    private void note(Uri u, boolean add) {
        synchronized (tried) {
            Set<String> s = new HashSet<>(prefs.getStringSet("half", Collections.emptySet()));
            if (add) s.add(u.toString());
            else s.remove(u.toString());
            prefs.edit().putStringSet("half", s).apply();
        }
    }

    private void tidy() {
        for (String s : new ArrayList<>(prefs.getStringSet("half", Collections.emptySet()))) {
            try {
                ctx.getContentResolver().delete(Uri.parse(s), null, null);
            } catch (RuntimeException ignored) {
                // already gone
            }
            note(Uri.parse(s), false);
        }
        File[] old = new File(ctx.getCacheDir(), "send").listFiles();
        if (old != null) for (File f : old) if (System.currentTimeMillis() - f.lastModified() > 86400_000L) f.delete();
    }

    private JSONObject saved() {
        try {
            return new JSONObject(prefs.getString("saved", "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    boolean canOpen(Row r) {
        return saved().has(r.id);
    }

    /** What to show when the person taps Open: the file itself, or null for a set of files. */
    Intent opener(Row r) {
        JSONObject o = saved().optJSONObject(r.id);
        if (o == null || o.optInt("n") != 1) return null;
        Uri u = Uri.parse(o.optString("uri"));
        String type = ctx.getContentResolver().getType(u);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(u, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
    }
}
