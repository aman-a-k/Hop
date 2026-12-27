package app.hop;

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
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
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

/** Everything that happens without a screen: the link to the Mac or the other phone, sending, receiving and pairing. */
final class Engine {
    interface Watcher {
        void changed();
        void say(String text);
    }

    /** A first connection in progress. Both sides have to agree. */
    static final class Pairing {
        final Mac mac;
        volatile String number = "", error = "";
        volatile boolean allowed, matched, stopped;
        Pairing(Mac m) {
            mac = m;
        }
    }

    /** Files on their way out. */
    static final class Up {
        final List<Item> items = new ArrayList<>();
        String label = "";
        boolean folder;
        long size;
        volatile String id = "", error = "";
        volatile boolean stop, asking; // the other person has not agreed yet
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

    static String device = "Android phone";
    final Context ctx;
    final SharedPreferences prefs;
    final String id, name; // of this phone, for other phones
    final Server server;
    final Saver saver;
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
    private volatile List<Row> theirs = Collections.emptyList(); // as the other side reports them
    volatile List<Row> rows = Collections.emptyList(); // those, and what other phones send here
    volatile Pairing pairing;
    final List<Up> ups = new CopyOnWriteArrayList<>();
    final Map<String, Object> downs = new ConcurrentHashMap<>();
    private final Set<String> seen = new HashSet<>(), tried = new HashSet<>();
    private final AtomicInteger reading = new AtomicInteger();
    private boolean first = true, kicked;
    private int visible;
    private volatile HttpsURLConnection link;
    final Direct direct;
    final Join join;
    final Blue blue;
    final Air air;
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
        device = name = deviceName(c);
        saver = new Saver(c, prefs);
        server = new Server(this);
        id = Mac.id(server.cert.fp);
        direct = new Direct(c, prefs, () -> {
            changed();
            near();
        });
        join = new Join(c);
        blue = new Blue(c, id, () -> server.port, new Blue.Watcher() {
            @Override public void open(Blue.Line l) {
                pool.execute(() -> met(l));
            }
            @Override public void ended(Blue.Line l) {
                lost(l);
            }
        }, this::changed);
        air = new Air(c, blue, id, new Air.Watcher() {
            @Override public void heard(Air.Seen s) {
                met(s.who);
                if (finding != null && !on && s.who.same(mac)) kick();
            }
            @Override public void gone(Air.Seen s) {
                s.who.air = null;
                for (Mac m : nearby) if (m.id.equals(s.who.id) && m.host.isEmpty()) leave(m);
            }
            @Override public Mac known(String start) {
                return friend(start);
            }
        });
        String m = prefs.getString("mac", null);
        if (m != null) use(Mac.read(m));
        if (mac != null) remember(mac);
        pool.execute(saver::tidy);
        Thread t = new Thread(this::follow, "hop-link");
        t.setDaemon(true);
        t.start();
        Thread w = new Thread(this::watchdog, "hop-watch");
        w.setDaemon(true);
        w.start();
        Thread d = new Thread(this::mind, "hop-direct");
        d.setDaemon(true);
        d.start();
        Thread b = new Thread(this::better, "hop-better");
        b.setDaemon(true);
        b.start();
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
        if (v) for (Row r : server.rows()) if (r.state.equals("offered")) server.allow(r.id);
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

    String version() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    /** The Mac carries the matching phone app, so it can offer an update. */
    boolean updateReady() {
        Mac m = mac;
        if (m == null || m.phone) return false;
        try {
            String[] a = macVersion.split("\\."), b = version().split("\\.");
            for (int i = 0; i < Math.max(a.length, b.length); i++) {
                int x = i < a.length ? Integer.parseInt(a[i]) : 0, y = i < b.length ? Integer.parseInt(b[i]) : 0;
                if (x != y) return x > y;
            }
        } catch (RuntimeException e) {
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
            mix();
            for (Watcher w : watchers) w.changed();
            HopService.update(this);
        });
    }

    /** One list, newest first, of what moves over the link and what other phones send here. */
    private void mix() {
        List<Row> in = server.rows();
        if (in.isEmpty()) {
            rows = theirs;
            return;
        }
        List<Row> all = new ArrayList<>(theirs);
        all.addAll(in);
        all.sort((a, b) -> Long.compare(b.at, a.at));
        rows = all;
    }

    /** What to call the other side in a sentence, and at the start of one. */
    String them() {
        Mac m = mac;
        return m == null ? "your Mac" : m.called();
    }

    String Them() {
        String s = them();
        return s.equals("your Mac") ? "Your Mac" : s;
    }

    void say(String s) {
        main.post(() -> {
            for (Watcher w : watchers) w.say(s);
            if (watchers.isEmpty()) HopService.tell(ctx, "Hop", s);
        });
    }

    boolean busy() {
        return !ups.isEmpty() || !downs.isEmpty() || reading.get() > 0 || server.busy();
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
            HopService.want(ctx, b || background() && (mac != null || !server.guests().isEmpty()));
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
    private volatile Mac sure;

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
                    String who = Them();
                    forget();
                    if (since(joinedAt) < 15) { // someone has just tapped it, so ask to be let in again
                        Mac x = new Mac();
                        x.id = m.id;
                        x.name = m.name;
                        x.fp = m.fp;
                        x.phone = m.phone;
                        x.host = m.at();
                        x.port = m.gate();
                        pair(x);
                    }
                    else say(who + " disconnected this phone. Connect again when you need it.");
                }
            } catch (IOException | RuntimeException e) {
                Log.i("Hop", "link: " + e);
            }
            if (on) {
                pause = 500;
                silent = 0;
            } else if (tunnel > 0 && tunnel == m.tunnel && ++silent > 1) blue.hangUp(m.id); // there, but nobody answers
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

    /** The other side may have a new address, so look for the one with the same identity. */
    private boolean find(Mac m) {
        if (m.tunnel > 0 && !onDirect) return true;
        if (sure == m) { // it has just answered there
            sure = null;
            return true;
        }
        if (m.phone && !trying && !join.host.isEmpty() && !join.leadsTo(m.host)) join.stop();
        CountDownLatch got = finding = new CountDownLatch(1);
        if (m.phone && !way.equals("wifi")) pool.execute(() -> reach(m, got));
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
            return got.await(m.phone && blue.allowed() && blue.radioOn() ? 13 : 4, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            return false; // try again later
        } finally {
            f.stop();
        }
    }

    /** Goes to a phone over Bluetooth, unless it turns up on a network first. */
    private void reach(Mac m, CountDownLatch got) {
        try {
            boolean own = m.host.startsWith(Direct.PREFIX) && !Join.address().isEmpty(); // on a private Wi-Fi with it, so give that more time
            if (!Net.local().isEmpty() && got.await(own ? 6000 : 1500, TimeUnit.MILLISECONDS)) return;
            for (int i = 0; i < 40 && mac == m && (!on || switching); i++) { // it may take a moment until it is heard
                Blue.Line l = blue.to(m.id);
                Air.Seen s = air.of(m.id);
                if (l == null && s != null && (i > 14 || !air.theirs(s))) {
                    l = air.open(s);
                    blue.known(l, m.id, true); // the certificate proves it on the first request
                }
                if (l != null && got.getCount() > 0) {
                    m.tunnel = l.port;
                    got.countDown();
                }
                if (got.await(300, TimeUnit.MILLISECONDS)) return;
            }
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
        } catch (InterruptedException e) {
            // shutting down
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
        theirs = rs;
        mix();
        macVersion = o.optString("v");
        macHome = o.optBoolean("home", true);
        if (!on) {
            on = true;
            synchronized (wake) {
                wake.notifyAll();
            }
            near();
            pool.execute(m != null && m.phone ? () -> introduce(m) : () -> tellDirect(false));
        }
        for (Row r : rs) {
            if (seen.add(r.id) && !first && !r.toMac()) {
                if (r.text) HopService.tell(ctx, "Text from " + them(), r.label);
                else if (r.state.equals("offered") && !auto()) HopService.tell(ctx, Them() + " wants to send " + r.title(), "Open Hop to save it");
            }
        }
        first = false;
        band = o.optInt("band");
        theirMhz = o.optInt("mhz");
        String next = hope;
        hope = "";
        way = next.isEmpty() ? o.optString("way", "auto") : next;
        if (!next.isEmpty() && !next.equals(o.optString("way"))) pool.execute(() -> tellWay(next));
        near();
        JSONObject wish = o.optJSONObject("direct");
        if (wish != null && !wish.optString("id").equals(lastWish)) {
            lastWish = wish.optString("id");
            if (!wish.optBoolean("on")) endDirect();
            else if (direct.allowed()) goDirect();
            else say("Your Mac wants a direct link. Open Settings here, How to connect, and tap Direct once to allow it.");
        }
        if (o.optBoolean("brief")) boost = true;
        if (auto()) acceptAll();
        changed();
    }

    // ---------- the ways: on the same Wi-Fi, a direct link, or Bluetooth ----------

    /**
     * Hop picks the way by itself with "auto". It starts with whatever connects first, which is Bluetooth when the two
     * are on no network together, and moves to something faster as soon as there is anything to send. The others
     * are for a person who wants one of them and nothing else.
     */
    volatile String way = "auto"; // what was chosen last, on either side
    private volatile boolean macHome = true; // the Mac is on a Wi-Fi, which it only leaves when someone says so
    private volatile String hope = ""; // chosen here while there was no link, so the Mac has not heard of it
    volatile int band; // what the Mac's Wi-Fi is on, in GHz

    boolean macHome() {
        return macHome;
    }

    /** Someone tapped one of the ways. The Mac does its part as soon as there is any link to it. */
    void choose(String w) {
        way = w;
        able(); // Android may have asked just now
        if (!w.equals("direct")) {
            direct.error = "";
            if (!overDirect()) endDirect();
        }
        if (on) pool.execute(() -> tellWay(w));
        else {
            hope = w.equals("wifi") || w.equals("auto") ? "" : w;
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

    /** Decides who may find this phone now, and whether it looks for others. */
    private void tune() {
        Mac m = mac;
        boolean b = blue.allowed(), use = visible > 0 || wanted(), busy = busy(), seen = visible > 0 || busy;
        boolean toMac = m == null || !m.phone, slow = way.equals("blue") || way.equals("auto") && !on || way.equals("direct") && (overBlue() || !on);
        boolean look = b && (visible > 0 && !server.busy() && (ups.isEmpty() || !on) || !ups.isEmpty() && !on && !toMac);
        server.open(seen || server.used() || background() && !server.guests().isEmpty() || !blue.lines.isEmpty());
        // Announcing takes a little of the radio, so not in the middle of a transfer over Wi-Fi.
        blue.open(b && use && (slow || visible > 0 && (!busy || overBlue())), toMac && !on && seen && !way.equals("wifi") && (!hope.isEmpty() || since(awayAt) > 2),
                !seen, look, m == null || m.phone ? "" : m.id);
        for (Blue.Line l : blue.lines) {
            if (!l.phone) continue;
            boolean mine = m != null && l.id.equals(m.id);
            if (mine ? use && !via().equals("wifi") && !way.equals("wifi") : server.here(l.id)) l.used = System.nanoTime();
            else if (since(l.used) > 20) l.close();
        }
        blue.rush(!on || overBlue());
        air.look(look, !on);
        able();
    }

    private void able() {
        can = "wifi" + (direct.allowed() ? ",direct" : "") + (blue.allowed() && blue.radioOn() ? ",blue" : "");
    }

    /** Bluetooth has opened a channel. Whoever is at the other side has to say so first. */
    private void met(Blue.Line l) {
        try {
            Mac x;
            try {
                x = Finder.who(ctx, "127.0.0.1", l.port);
            } catch (IOException e) { // Hop is just starting there
                if (blue.gone(l)) return;
                Thread.sleep(800);
                x = Finder.who(ctx, "127.0.0.1", l.port);
            }
            Mac m = mac;
            if (!x.genuine()) throw new IOException("not who it says");
            blue.known(l, x.id, x.phone);
            if (x.same(m)) {
                if (onDirect || m.phone && on) return; // there is a better way already
                m.tunnel = l.port;
                CountDownLatch f = finding;
                if (f != null) f.countDown();
                moved();
            } else if (x.phone) {
                Mac k = new Mac();
                k.id = x.id;
                k.name = x.name;
                k.fp = x.fp;
                k.phone = true;
                strangers.put(x.id.substring(0, 8), k);
            } else if (m == null || m.phone) met(x);
            else l.close();
        } catch (IOException e) {
            Log.i("Hop", "bluetooth: " + e);
            l.close();
        } catch (InterruptedException e) {
            l.close();
        }
    }

    /** That channel has ended. */
    private void lost(Blue.Line l) {
        for (Mac x : nearby) if (x.host.startsWith("127.") && x.port == l.port) leave(x);
        Mac m = mac;
        if (m == null || m.tunnel != l.port) return;
        m.tunnel = 0;
        moved();
    }

    private final Map<String, Mac> strangers = new ConcurrentHashMap<>(); // phones that said who they are over Bluetooth

    /** The phone whose id starts like this, when it is known from earlier or has introduced itself. */
    private Mac friend(String start) {
        JSONObject k = known();
        for (Iterator<String> i = k.keys(); i.hasNext(); ) {
            String x = i.next();
            if (!x.startsWith(start)) continue;
            Mac m = Mac.read(k.optString(x));
            if (m == null || !m.phone) continue;
            m.token = m.host = "";
            return m;
        }
        return strangers.get(start);
    }

    /** How the two are connected now, or nothing. */
    String via() {
        if (!on) return "";
        if (switching && !last.isEmpty()) return last; // on its way from one to the other
        return last = overBlue() ? "blue" : overDirect() ? "direct" : "wifi";
    }

    /** What this phone's Wi-Fi is on, in GHz. */
    int phoneBand() {
        int mhz = Net.mhz(ctx);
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
    private volatile String last = "";
    private volatile boolean resting, asking, onDirect, switching, used, chosen;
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
        return on && m != null && m.tunnel == 0 && (direct.leadsTo(m.host) || join.leadsTo(m.host));
    }

    void tellDirect(boolean go) {
        Mac m = mac;
        Net n = net;
        if (m == null || n == null || m.phone || !direct.allowed()) return;
        able();
        try {
            Net.Reply r = n.call("POST", "/api/direct", new JSONObject().put("name", direct.name).put("pass", direct.pass).put("go", go).put("auto", go && !chosen).put("log", direct.story()));
            if (r.code == 409) endDirect(); // the Mac is on a Wi-Fi, which it only leaves when someone says so
            if (r.code != 204) return;
            prefs.edit().putString("directTold", m.id).apply();
            changed();
        } catch (IOException | JSONException e) {
            Log.i("Hop", "direct: " + e);
        }
    }

    /** Someone asked for it, on either side, or it is the fastest way there is and costs nobody anything. */
    void goDirect() {
        goDirect(true);
    }

    private void goDirect(boolean chosen) {
        this.chosen = chosen;
        wantDirect();
        boost = on;
        asking = true;
        lent = false;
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
                boolean idle = visible <= 0 && !busy() && direct.state == Direct.OFF && !onDirect && join.host.isEmpty() && !server.used();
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
        guest();
        if (lent) {
            host();
            return;
        }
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
                && direct.error.isEmpty() && since(awayAt) > (way.equals("auto") && blue.allowed() && blue.radioOn() ? 14 : 6)) { // Bluetooth is there sooner
            boost = false;
            direct.start();
        }
    }

    // ---------- between two phones: the one that sends asks for a network, the other makes it ----------

    static int PATIENCE = 60; // seconds that a network for two phones stays without anything to do
    private boolean had; // the other phone has joined it
    private volatile boolean lent; // this phone's network is there for another phone that sends here
    private volatile long lentAt, joinAt, triedAt = System.nanoTime() - 600_000_000_000L, lookedAt = triedAt;
    volatile String lack = "", need = ""; // what this phone, and the other one, would have to switch on or allow for full speed

    private volatile boolean trying, myTurn; // on the way to the other phone's network; the other one could not, so this one tries

    /** Another phone asks for a fast way here. It hears at once what there is, and asks again while that starts. */
    JSONObject lend(JSONObject q) throws JSONException {
        JSONObject o = new JSONObject().put("port", server.port);
        if (q.optBoolean("failed")) { // it could not join, so let it make the network and join that
            if (lent) {
                lent = false;
                direct.stop();
            }
            triedAt = System.nanoTime() - 36_000_000_000L;
            myTurn = true;
            return o;
        }
        if (q.optBoolean("drop")) { // it was not faster after all
            if (lent) {
                lent = false;
                direct.stop();
            }
            return o;
        }
        if (trying) return o.put("why", "busy");
        String mine = join.host.isEmpty() ? "" : Join.address();
        if (!mine.isEmpty()) return o.put("up", true).put("at", mine); // the two are on one already
        lack = !direct.possible() ? "none" : !direct.allowed() ? "allow" : !direct.radioOn() ? "wifi" : "";
        changed();
        if (!lack.isEmpty()) return o.put("why", lack);
        if (direct.state == Direct.OFF) {
            if (lent && !direct.error.isEmpty()) return o.put("why", "failed");
            lent = true;
            direct.start();
        }
        lentAt = System.nanoTime();
        near();
        return o.put("up", direct.state == Direct.UP).put("name", direct.name).put("pass", direct.pass).put("mhz", direct.mhz);
    }

    /** Ends the network that was made for another phone when it is no longer of use. */
    private void host() {
        if (direct.state == Direct.UP) direct.look();
        boolean there = direct.state == Direct.UP && direct.joined;
        Mac m = mac;
        if (had && !there && m != null && m.phone && m.tunnel == 0 && m.host.startsWith(Direct.PREFIX)) back(m);
        had = there;
        if (direct.joined && (server.busy() || moving())) lentAt = System.nanoTime();
        if (direct.state == Direct.OFF && since(lentAt) > 3) lent = false;
        else if (since(lentAt) > (direct.joined ? PATIENCE + 30 : PATIENCE)) {
            lent = false;
            direct.stop();
        }
    }

    /** Leaves the other phone's network when nothing has moved for a while. Bluetooth is still there to go on with. */
    private void guest() {
        Mac m = mac;
        if (trying || join.host.isEmpty()) return;
        boolean there = !Join.address().isEmpty(), here = m != null && m.tunnel == 0 && join.leadsTo(m.host);
        if (moving()) joinAt = System.nanoTime();
        if (there && here && since(joinAt) < (visible > 0 ? PATIENCE : 20)) return;
        join.stop();
        if (here) back(m);
    }

    /** The network for the two has ended, so go on over Bluetooth. */
    private void back(Mac m) {
        Blue.Line l = blue.to(m.id);
        if (l != null) m.tunnel = l.port;
        moved();
    }

    /** Whether there is enough on its way for a network of its own to pay off. */
    private boolean much() {
        return ahead() > 40_000_000;
    }

    /** Bytes that still have to go out. */
    private long ahead() {
        long n = 0;
        for (Up u : ups) n += u.size;
        for (Row r : rows) if (r.live() && r.toMac()) n -= r.moved;
        return n;
    }

    // Through a router everything goes over the air twice: from one phone to the router, then on to the other. A network
    // of their own on the same channel saves one of the two, so a big transfer takes about half the time.

    private volatile int theirMhz; // the channel of the other phone's Wi-Fi
    private long nearSince, nearFrom, notNear = System.nanoTime() - 3600_000_000_000L;

    /** Whether the two are on the same 5 GHz channel, where leaving the router out costs nothing. */
    private boolean routed(Mac m) {
        return m != null && m.phone && via().equals("wifi") && theirMhz > 0 && Direct.free(theirMhz) && theirMhz == Net.mhz(ctx)
                && direct.allowed() && direct.radioOn() && since(notNear) > 600;
    }

    /** Leaves the router out when what is left takes a while, and goes back to it if that turns out no faster. */
    private void near(Mac m, Net n) throws IOException, JSONException, InterruptedException {
        long now = System.nanoTime();
        if (nearSince == 0 || flows.isEmpty()) {
            nearSince = now;
            nearFrom = total;
            return;
        }
        double took = (now - nearSince) / 1e9;
        if (took < 3) return;
        double before = (total - nearFrom) / took;
        nearSince = 0;
        if (before < 1 || ahead() / before < 12) return;
        notNear = now; // once per transfer is enough, unless it works
        String host = m.host;
        int port = m.port;
        boolean joined = false;
        trying = true;
        try {
            JSONObject q = new JSONObject(), o = n.call("POST", "/api/link", q).json();
            for (int i = 0; i < 24 && !o.optBoolean("up") && o.optString("why").isEmpty(); i++) {
                Thread.sleep(500);
                o = n.call("POST", "/api/link", q).json();
            }
            // On another channel the phones would have to go back and forth between the two networks.
            if (o.optBoolean("up") && o.optInt("mhz") == theirMhz && busy()) joined = join(m, o);
        } finally {
            trying = false;
        }
        if (joined) {
            Thread.sleep(2500); // what waits inside the phone counts as sent, so let that fill up first
            long from = total, at = System.nanoTime();
            for (int i = 0; i < 8 && !flows.isEmpty(); i++) Thread.sleep(500);
            double after = (total - from) * 1e9 / (System.nanoTime() - at);
            Log.i("Hop", "without the router: " + (long) before + " then " + (long) after + " bytes a second");
            if (flows.isEmpty() || after > before * .95 || mac != m || !overDirect()) {
                notNear = now - 3600_000_000_000L;
                return;
            }
            join.stop();
            go(m, host, port);
        }
        Net to = mac == m ? net : null;
        for (int i = 0; to != null && i < 5; i++) {
            try {
                to.call("POST", "/api/link", new JSONObject().put("drop", true));
                return;
            } catch (IOException e) { // just changing over
                Thread.sleep(500);
                to = net;
            }
        }
    }

    /**
     * Looks for something faster while Bluetooth, or a Wi-Fi on the slow band or through a router, is all there is. What
     * is on its way keeps moving meanwhile.
     */
    private void better() {
        while (true) {
            Mac m = mac;
            Net n = net;
            boolean slow = m != null && m.phone && slowWifi() && much();
            boolean routed = !slow && much() && routed(m);
            if (!routed) nearSince = 0;
            boolean use = m != null && n != null && (overBlue() || slow || routed) && !switching && way.equals("auto") && (visible > 0 || busy());
            try {
                synchronized (minder) {
                    minder.wait(use ? 1000 : visible > 0 || busy() ? 1500 : 3600_000);
                }
                if (!use || mac != m || !overBlue() && !slow && !routed) continue;
                if (routed) {
                    if (!lent && !ups.isEmpty() && !(server.busy() && id.compareTo(m.id) > 0)) near(m, n);
                    continue;
                }
                if (!slow && since(lookedAt) > 6 && !Net.local().isEmpty()) {
                    lookedAt = System.nanoTime();
                    if (sameNetwork(m)) continue;
                }
                if (!busy()) continue;
                if (m.phone) {
                    boolean first = !ups.isEmpty() && !(server.busy() && id.compareTo(m.id) > 0); // one at a time
                    if (since(triedAt) > 40 && !lent && (first || myTurn)) toPhone(m, n);
                } else if (!macHome && since(triedAt) > 60 && direct.allowed() && direct.radioOn()) {
                    triedAt = System.nanoTime();
                    goDirect(false); // the Mac is on no Wi-Fi that it would have to leave
                }
            } catch (InterruptedException e) {
                return;
            } catch (IOException | JSONException | RuntimeException e) {
                Log.i("Hop", "faster: " + e);
            }
        }
    }

    private void go(Mac m, String host, int port) {
        m.host = host;
        m.port = port;
        m.tunnel = 0;
        sure = m;
        prefs.edit().putString("mac", m.write()).apply();
        moved();
    }

    private boolean sameNetwork(Mac m) throws InterruptedException {
        CountDownLatch got = new CountDownLatch(1);
        Finder f = new Finder(ctx, x -> {
            if (!x.same(m) || mac != m || got.getCount() == 0 || !overBlue()) return;
            got.countDown();
            go(m, x.host, x.port);
        });
        f.start();
        try {
            return got.await(3, TimeUnit.SECONDS);
        } finally {
            f.stop();
        }
    }

    private void toPhone(Mac m, Net n) throws IOException, JSONException, InterruptedException {
        lack = !direct.possible() ? "none" : !direct.allowed() ? "allow" : !direct.radioOn() ? "wifi" : "";
        triedAt = System.nanoTime();
        myTurn = false;
        if (!lack.isEmpty()) return;
        trying = true;
        try {
            JSONObject o = n.call("POST", "/api/link", new JSONObject()).json();
            for (int i = 0; i < 24 && !o.optBoolean("up") && o.optString("why").isEmpty(); i++) {
                Thread.sleep(500);
                o = n.call("POST", "/api/link", new JSONObject()).json();
            }
            need = o.optString("why");
            changed();
            if (need.equals("busy") || need.equals("wifi") || need.equals("allow")) return;
            if (o.optBoolean("up") && join(m, o)) return;
        } finally {
            trying = false;
        }
        triedAt = System.nanoTime() + 50_000_000_000L;
        if (mac == m) n.call("POST", "/api/link", new JSONObject().put("failed", true));
    }

    private boolean join(Mac m, JSONObject o) throws InterruptedException {
        String[] at = {o.optString("at")};
        if (at[0].isEmpty()) {
            CountDownLatch done = new CountDownLatch(1);
            join.start(o.optString("name"), o.optString("pass"), (h, why) -> {
                at[0] = h == null ? "" : h;
                done.countDown();
            });
            if (!done.await(40, TimeUnit.SECONDS) || at[0].isEmpty()) {
                join.stop();
                return false;
            }
        }
        joinAt = System.nanoTime();
        for (int i = 0; i < 6 && mac == m; i++) {
            try {
                if (!Finder.who(ctx, at[0], o.optInt("port")).same(m)) break;
                go(m, at[0], o.optInt("port"));
                return true;
            } catch (IOException e) {
                Thread.sleep(500);
            }
        }
        join.stop();
        return false;
    }

    /** The other phone now reaches this one over a real network. So look for it there, too. */
    void nearer(String who) {
        Mac m = mac;
        if (m == null || !m.id.equals(who) || !overBlue()) return;
        lookedAt = System.nanoTime() - 60_000_000_000L;
        synchronized (minder) {
            minder.notifyAll();
        }
    }

    // ---------- other phones that send here ----------

    /** Another phone asks to be let in. */
    void asked(Server.Ask a) {
        if (visible <= 0) HopService.tell(ctx, a.name + " wants to connect", "Open Hop to answer");
        changed();
    }

    /** The other phone has told how to send to it as well, so neither has to ask again. */
    void befriended(Mac m) {
        Mac old = known(m.id);
        if (old != null && !old.fp.equals(m.fp)) return;
        if (m.host.startsWith("127.")) {
            Blue.Line l = blue.to(m.id);
            if (l != null) m.port = l.port;
        }
        remember(m);
        if (mac == null && pairing == null && ups.isEmpty()) connect(m);
        changed();
    }

    /** A phone that was let in earlier is here. With nobody else connected, show it. */
    void visited(Server.Guest g) {
        Mac m = known(g.id);
        if (m != null && mac == null && pairing == null && ups.isEmpty() && visible > 0 && !g.id.equals(leftId)) connect(m);
        near();
        changed();
    }

    /** Tells the other phone once how to send to this one. */
    private void introduce(Mac m) {
        if (prefs.getStringSet("told", Collections.emptySet()).contains(m.id)) return;
        try {
            Net n = net;
            if (n == null || n.mac != m) return;
            Net.Reply r = n.call("POST", "/api/friend", new JSONObject().put("id", id).put("name", name).put("fp", server.cert.fp)
                    .put("port", server.port).put("token", server.invite(m.id, m.name)));
            if (r.code != 204) return;
            Set<String> s = new HashSet<>(prefs.getStringSet("told", Collections.emptySet()));
            s.add(m.id);
            prefs.edit().putStringSet("told", s).apply();
        } catch (IOException | JSONException e) {
            Log.i("Hop", "friend: " + e);
        }
    }

    void arriving(Row r) {
        if (r.text) HopService.tell(ctx, "Text from " + r.from, r.label);
        else if (r.state.equals("offered")) HopService.tell(ctx, r.from + " wants to send " + r.title(), "Open Hop to save it");
        near();
        refresh();
    }

    void arrived(Row r, String uri, int files) {
        try {
            saved(r.id, uri, files);
        } catch (JSONException e) {
            Log.w("Hop", e);
        }
        HopService.tell(ctx, r.title() + " saved", "From " + r.from + ", in Downloads, Hop");
        refresh();
    }

    private void acceptAll() {
        for (Row r : theirs)
            if (!r.toMac() && !r.text && (r.state.equals("offered") || r.state.equals("paused"))) {
                synchronized (tried) {
                    if (!tried.add(r.id)) continue;
                }
                accept(r);
            }
    }

    // ---------- devices nearby ----------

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
                    if (m.host.isEmpty()) continue; // heard over Bluetooth, and Air tells when it is gone
                    try {
                        met(Finder.who(ctx, m.host, m.port));
                    } catch (IOException e) {
                        if (++m.missed <= 2) continue;
                        leave(m);
                        Air.Seen a = m.air;
                        if (a != null && a.who != null) met(a.who);
                    }
                }
            }
        });
    }

    private synchronized void met(Mac m) {
        if (m == null || m.id.equals(id) || !m.genuine() || scan == null) return;
        List<Mac> l = new ArrayList<>(nearby);
        for (Mac x : l) if (x.id.equals(m.id)) {
            if (m.air == null) m.air = x.air;
            if (m.host.isEmpty() || m.host.startsWith("127.") && !x.host.startsWith("127.") && !x.host.isEmpty()) {
                x.air = m.air;
                return; // a network is better than Bluetooth
            }
        }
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

    private static final int NOWHERE = 9; // no address yet, so that looking for it starts at once
    private Runnable after;

    /** Connects and then does something, such as sending what was picked before there was anybody to send it to. */
    void pair(Mac m, Runnable then) {
        pair(m);
        Mac now = mac;
        if (now != null && now.id.equals(m.id)) then.run();
        else if (pairing != null) after = then;
    }

    /** Connects to a device that someone tapped. One that was let in earlier needs no more than that. */
    void pair(Mac m) {
        if (!ups.isEmpty() && mac != null || !downs.isEmpty()) {
            say("Something is still on its way to " + them() + ". Cancel it or wait until it is done.");
            return;
        }
        Mac k = m.fp.isEmpty() ? null : known(m.id);
        if (k != null && k.fp.equals(m.fp)) {
            k.host = m.host.isEmpty() ? "127.0.0.1" : m.host;
            k.port = m.host.isEmpty() ? NOWHERE : m.port;
            k.air = m.air;
            hangUp();
            connect(k);
            return;
        }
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
                if (p.error.isEmpty()) p.error = p.mac.phone ? p.mac.name + " stopped answering. Keep the two close, with Hop open on both, and try again."
                        : "Your Mac stopped answering. Check that both are on the same Wi-Fi and try again.";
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
            if (p.mac.host.isEmpty()) { // it is only in reach over Bluetooth
                Air.Seen a = p.mac.air;
                if (a == null) throw new IOException("gone");
                Blue.Line l = air.open(a);
                m = Finder.who(ctx, "127.0.0.1", l.port);
                blue.known(l, m.id, m.phone);
            } else m = Finder.who(ctx, p.mac.host, p.mac.port);
        } catch (IOException e) {
            p.error = p.mac.phone ? "No answer from " + p.mac.name + ". Keep the two close, with Hop open on both."
                    : "No answer from " + p.mac.address() + ". Check that Hop is open on your Mac and both are on the same Wi-Fi.";
            return;
        }
        if (!m.genuine() || p.mac.phone && !m.id.equals(p.mac.id)) throw new IOException("not who it says");
        m.air = p.mac.air;
        p.mac.name = m.name;
        p.mac.phone = m.phone;
        Mac old = known(m.id);
        if (old != null && old.fp.equals(m.fp)) { // approved before, and provably the same device
            m.token = old.token;
            int code = new Net(ctx, m).call("POST", "/api/beat", null).code;
            if (code == 204) {
                if (!p.stopped) connect(m);
                return;
            }
            m.token = "";
            if (code == 403) known(m.id, null); // someone chose Disconnect there
        }
        Net n = new Net(ctx, m); // from here on only the certificate that was just shown is accepted
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        Net.Reply r = n.call("POST", "/api/hello", new JSONObject().put("name", device).put("id", id).put("commit", Net.hex(Net.sha256(nonce))));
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
                    p.error = m.phone ? m.name + " declined." : "The request was declined on your Mac.";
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

    private volatile long joinedAt;
    private volatile String leftId = ""; // someone left this phone on purpose

    private void connect(Mac m) {
        m.invite = false;
        joinedAt = System.nanoTime();
        leftId = "";
        need = "";
        if (mac != null) {
            on = false;
            endDirect();
            join.stop();
        }
        if (m.phone) way = "auto";
        triedAt = System.nanoTime() - 600_000_000_000L;
        if (m.host.startsWith("127.") && m.port != NOWHERE) { // they met over Bluetooth
            m.tunnel = m.port;
            m.port = Finder.PORT;
        }
        remember(m);
        prefs.edit().putString("mac", m.write()).apply();
        first = true;
        theirs = Collections.emptyList();
        use(m);
        pairing = null;
        kick();
        refresh();
        Runnable then = after;
        after = null;
        if (then != null) main.post(then);
    }

    // Devices that approved this phone. They stay here after Disconnect, so connecting again takes one tap.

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

    List<Mac> friends() {
        List<Mac> out = new ArrayList<>();
        JSONObject k = known();
        for (Iterator<String> i = k.keys(); i.hasNext(); ) {
            Mac m = Mac.read(k.optString(i.next()));
            if (m != null) out.add(m);
        }
        out.sort((a, b) -> (a.name + a.id).compareTo(b.name + b.id));
        return out;
    }

    /** From here on that device has to ask again, and so does this phone there. */
    void drop(Mac m) {
        Mac now = mac;
        if (now != null && now.id.equals(m.id)) forget();
        known(m.id, null);
        server.forget(m.id);
        strangers.remove(m.id.substring(0, Math.min(8, m.id.length())));
        Set<String> s = new HashSet<>(prefs.getStringSet("told", Collections.emptySet()));
        s.remove(m.id);
        prefs.edit().putStringSet("told", s).apply();
        changed();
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
        after = null;
        changed();
    }

    void forget() {
        Mac m = mac;
        if (m != null) leftId = m.id;
        use(null);
        on = false;
        endDirect();
        join.stop();
        theirs = Collections.emptyList();
        mix();
        prefs.edit().remove("mac").apply();
        for (Up u : ups) u.stop = true;
        for (Object d : downs.values()) ((Down) d).stop = true;
        hangUp();
        kick();
        refresh();
    }

    // ---------- sending ----------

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
                if (u.asking = r.code == 202) { // the other person has to agree first
                    body.put("id", u.id = r.json().getString("id"));
                    changed();
                    Thread.sleep(700);
                    continue;
                }
                if (r.code != 200) {
                    u.error = r.text.isEmpty() ? Them() + " could not take these files." : r.text;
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
                u.error = Them() + " stopped the transfer of " + u.title() + ".";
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

    private volatile long total; // everything sent so far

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
            String s = v < 1 ? Them() + " did not answer. Open Hop on it and try again."
                    : (overBlue() ? "Bluetooth" : overDirect() ? "The direct link" : "This Wi-Fi") + " carries about " + Ui.size((long) v) + " per second between this phone and " + them() + ". "
                    + (overBlue() ? "Wi-Fi is much faster." : v < 3e6 ? "That is slow. Use a 5 GHz Wi-Fi on both."
                    : v < 15e6 ? "That is fine for photos and documents. For big videos, use a 5 GHz Wi-Fi on both." : "That is fast enough for big videos.");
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
            long some = sent.getAndSet(0);
            total += some;
            double speed = some * 1e9 / (now - then);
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
        if (server.cancel(id)) return;
        for (Up u : ups) if (u.id.equals(id)) u.stop = true;
        Down d = (Down) downs.get(id);
        if (d != null) d.stop = true;
        pool.execute(() -> {
            try {
                Net n = net;
                if (n != null) n.call("POST", "/api/cancel/" + id, null);
            } catch (IOException e) {
                say(Them() + " did not answer.");
            }
        });
    }

    void sendText(String t) {
        String s = t.trim();
        if (s.isEmpty()) return;
        pool.execute(() -> {
            try {
                JSONObject o = new JSONObject().put("text", s).put("id", Net.hex(ByteBuffer.allocate(8).putLong(new SecureRandom().nextLong()).array()));
                for (long end = System.nanoTime() + 15_000_000_000L; ; ) {
                    Net n = net;
                    try {
                        if (n != null && on) {
                            Net.Reply r = n.call("POST", "/api/text", o);
                            say(r.code == 204 ? "Text sent to " + them() : r.text);
                            return;
                        }
                    } catch (IOException e) {
                        // the two are just changing over to another way
                    }
                    if (System.nanoTime() > end) break;
                    Thread.sleep(300);
                }
                say(Them() + " is out of reach. The text was not sent.");
            } catch (JSONException e) {
                Log.w("Hop", e);
            } catch (InterruptedException ignored) {
                // shutting down
            }
        });
    }

    interface Got<T> {
        void got(T t);
    }

    void text(String id, Got<String> g) {
        String here = server.text(id);
        if (!here.isEmpty()) {
            g.got(here);
            return;
        }
        pool.execute(() -> {
            try {
                Net.Reply r = net.call("GET", "/api/text/" + id, null);
                if (r.code == 200) main.post(() -> g.got(r.text));
            } catch (IOException | RuntimeException e) {
                say(Them() + " did not answer.");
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

    // ---------- what the Mac sends ----------

    void accept(Row r) {
        if (r.here) {
            server.allow(r.id);
            return;
        }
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
                if (p.code != 200) return r.title() + " is no longer offered. Send it again.";
                j = p.json();
            } catch (IOException e) {
                if (i > 5) return Them() + " did not answer.";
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
        long small = j.optLong("pack", 0);
        ConcurrentLinkedQueue<List<Integer>> q = new ConcurrentLinkedQueue<>();
        List<Integer> pack = new ArrayList<>();
        Set<String> names = new HashSet<>(); // two with the same name must not be made at the same moment
        long packed = 0;
        for (int i = 0; i < fs.length(); i++) {
            JSONObject f = fs.getJSONObject(i);
            long size = f.getLong("size");
            if (f.optBoolean("done")) continue;
            if (size > small || small == 0) {
                q.add(List.of(i));
                continue;
            }
            boolean twice = !names.add((place(r, f) + clean(f.getString("name"))).toLowerCase(java.util.Locale.ROOT));
            if (!pack.isEmpty() && (twice || packed + size > 4 << 20 || pack.size() >= 200)) {
                q.add(pack);
                pack = new ArrayList<>();
                packed = 0;
            }
            pack.add(i);
            packed += size;
        }
        if (!pack.isEmpty()) q.add(pack);
        // A few at a time, so that a folder full of small files does not wait for each one in turn.
        String[] uris = new String[fs.length()];
        AtomicInteger lost = new AtomicInteger();
        String[] trouble = {""};
        CountDownLatch all = new CountDownLatch(3);
        for (int w = 0; w < 3; w++) pool.execute(() -> {
            try {
                for (List<Integer> t; !d.stop && lost.get() == 0 && (t = q.poll()) != null; ) {
                    if (t.size() > 1) {
                        if (!pullPack(r, fs, t, uris, d)) lost.incrementAndGet();
                        continue;
                    }
                    int i = t.get(0);
                    JSONObject f = fs.getJSONObject(i);
                    Uri u = pull(r.id, f.getString("id"), clean(f.getString("name")), place(r, f), f.getLong("size"), d, fs.length() == 1 ? 4 : 2);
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
        if (lost.get() > 0) return !trouble[0].isEmpty() ? trouble[0] : r.title() + " did not arrive completely. Send it again.";
        String firstUri = null;
        int n = 0;
        for (String x : uris) {
            if (x == null) continue;
            if (firstUri == null) firstUri = x;
            n++;
        }
        if (firstUri != null) saved(r.id, firstUri, r.zip ? 2 : n);
        return "";
    }

    private static String place(Row r, JSONObject f) {
        return folder(r.zip ? f.optString("rel") : "");
    }

    /**
     * Gets many small files with one request, because one each would mostly be waiting for answers. After a break it asks
     * for those that are still missing. False when the Mac no longer offers them.
     */
    private boolean pullPack(Row r, JSONArray fs, List<Integer> which, String[] uris, Down d) throws IOException, JSONException, InterruptedException {
        List<String> names = new ArrayList<>(), dirs = new ArrayList<>();
        for (int i : which) {
            names.add(clean(fs.getJSONObject(i).getString("name")));
            dirs.add(place(r, fs.getJSONObject(i)));
        }
        Map<Integer, Saver.Out> left = new java.util.LinkedHashMap<>();
        List<Saver.Out> outs = saver.create(names, dirs), got = new ArrayList<>();
        for (int k = 0; k < which.size(); k++) left.put(which.get(k), outs.get(k));
        long last = System.nanoTime();
        byte[] b = new byte[0];
        try {
            while (!d.stop && !left.isEmpty()) {
                Net n = net;
                if (n == null) return false;
                StringBuilder ask = new StringBuilder();
                for (int i : left.keySet()) ask.append(ask.length() == 0 ? "" : ",").append(i);
                try {
                    HttpsURLConnection c = n.open("GET", "/get/" + r.id + "/pack?files=" + ask);
                    int code = c.getResponseCode();
                    if (code == 410 || code == 403 || code == 400 || code == 404) return false;
                    if (code != 200) throw new IOException("status " + code);
                    boolean whole = false;
                    try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(c.getInputStream(), 1 << 16))) {
                        while (!left.isEmpty()) {
                            int i = in.readInt(), size = in.readInt();
                            Saver.Out o = left.get(i);
                            if (o == null || size != fs.getJSONObject(i).getLong("size")) throw new IOException("not what was asked for");
                            if (b.length < size) b = new byte[size];
                            for (int at = 0, k; at < size; at += k) {
                                if (d.stop) return true;
                                k = in.read(b, at, size - at);
                                if (k < 0) throw new java.io.EOFException();
                                last = System.nanoTime();
                            }
                            try {
                                o.write(b, size, 0);
                            } catch (IOException e) {
                                throw new IllegalStateException("the phone is out of space", e);
                            }
                            left.remove(i);
                            got.add(o);
                            uris[i] = o.uri.toString();
                        }
                        in.read(); // to the very end, so the connection can be used again
                        whole = true;
                    } finally {
                        if (!whole) c.disconnect();
                    }
                } catch (IOException e) {
                    Log.i("Hop", "get: " + e);
                    if (left.isEmpty()) break;
                    if (System.nanoTime() - last > 600_000_000_000L) return false;
                    Thread.sleep(700);
                }
            }
            return true;
        } finally {
            for (Saver.Out o : left.values()) o.drop();
            saver.finish(got); // those that arrived stay, whatever became of the others
        }
    }

    /** Remembers where a transfer was saved, for Open. */
    private synchronized void saved(String id, String uri, int files) throws JSONException {
        JSONObject s = saved();
        s.put(id, new JSONObject().put("uri", uri).put("n", files));
        for (Iterator<String> it = s.keys(); s.length() > 80 && it.hasNext(); ) {
            it.next();
            it.remove();
        }
        prefs.edit().putString("saved", s.toString()).apply();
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
        Saver.Out out = saver.create(name, dir, size);
        boolean ok = false;
        try {
            String path = "/get/" + batch + "/" + file;
            if (size <= 2 * PIECE) ok = fetch(path, out.to, 0, size, size, d);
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
                                if (!fetch(path, out.to, i * PIECE, Math.min(size, (i + 1) * PIECE), size, d)) lost.incrementAndGet();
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
            if (!ok) out.drop();
        }
        if (!ok) return null;
        out.finish();
        return out.uri;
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
