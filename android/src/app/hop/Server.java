package app.hop;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Environment;
import android.os.StatFs;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Lets other phones send to this one. It answers the same requests as Hop on a Mac, so to the phone that sends it makes
 * no difference where the files go: the encryption, the pieces, the progress and going on after a break are the same.
 */
final class Server {
    /** Another phone that this one has let in. */
    static final class Guest {
        String id = "", name = "", token = "";
        volatile String at = "";
        volatile long seen;
        volatile int links; // how many of its screens are open here, 0 when it is away
    }

    /** A phone that asks to be let in. Both screens show the same number. */
    static final class Ask {
        String rid, id, name, number = "", state = "hello"; // hello, waiting, allowed, declined
        byte[] commit, nonce = new byte[16];
        final long at = System.nanoTime();
    }

    private static final int CHUNK = 4 << 20, PACK = 4 << 20, BIG_BODY = 32 << 20;
    private final Engine eng;
    private final Context ctx;
    final Cert cert;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicInteger open = new AtomicInteger();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Map<String, Guest> guests = new ConcurrentHashMap<>(); // by token
    private final Map<String, Ask> asks = new ConcurrentHashMap<>();
    private final Map<String, Long> refused = new ConcurrentHashMap<>();
    private final List<Got> gots = new ArrayList<>(); // newest first
    private final Object news = new Object();
    private long version;
    private ServerSocket door;
    private DatagramSocket ear;
    private WifiManager.MulticastLock hear;
    volatile int port;

    Server(Engine e) {
        eng = e;
        ctx = e.ctx;
        cert = Cert.of(e.prefs);
        try {
            JSONArray a = new JSONArray(e.prefs.getString("guests", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Guest g = new Guest();
                g.id = o.getString("id");
                g.name = o.getString("name");
                g.token = o.getString("token");
                guests.put(g.token, g);
            }
        } catch (JSONException x) {
            Log.w("Hop", x);
        }
        Thread t = new Thread(this::pace, "hop-pace");
        t.setDaemon(true);
        t.start();
    }

    // ---------- being there ----------

    synchronized void open(boolean yes) {
        if (yes == (door != null)) return;
        if (!yes) {
            close();
            return;
        }
        try {
            SSLSocketFactory tls = cert.factory();
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            try {
                s.bind(new InetSocketAddress(Finder.PORT), 64);
            } catch (IOException e) { // something else has it
                s = new ServerSocket(0, 64);
            }
            door = s;
            port = s.getLocalPort();
            ServerSocket d = s;
            pool.execute(() -> accept(d, tls));
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            Log.w("Hop", "server", e);
            return;
        }
        try {
            DatagramSocket u = new DatagramSocket(null);
            u.setReuseAddress(true);
            u.bind(new InetSocketAddress(Finder.PORT));
            ear = u;
            pool.execute(() -> answer(u));
            // Without this, Android may throw questions to everybody away to save power.
            if (hear == null) hear = ((WifiManager) ctx.getSystemService(Context.WIFI_SERVICE)).createMulticastLock("hop:hear");
            hear.setReferenceCounted(false);
            hear.acquire();
        } catch (IOException | RuntimeException e) {
            Log.w("Hop", "server: cannot be found by name", e);
        }
    }

    private void close() {
        try {
            door.close();
        } catch (IOException e) {
            // it is gone either way
        }
        door = null;
        port = 0;
        if (ear != null) ear.close();
        ear = null;
        if (hear != null && hear.isHeld()) hear.release();
        for (Socket s : sockets) shut(s);
    }

    private static void shut(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // it is gone either way
        }
    }

    /** Whether anything here still needs the server. */
    boolean used() {
        if (!asks.isEmpty()) return true;
        for (Guest g : guests.values()) if (g.links > 0) return true;
        return busy();
    }

    boolean here(String id) {
        for (Guest g : guests.values()) if (g.id.equals(id) && g.links > 0) return true;
        return false;
    }

    boolean busy() {
        synchronized (gots) {
            for (Got g : gots) if (g.state.equals("moving")) return true;
        }
        return false;
    }

    private JSONObject about() throws JSONException {
        return new JSONObject().put("hop", eng.version()).put("id", eng.id).put("name", eng.name).put("port", port).put("kind", "phone");
    }

    private void answer(DatagramSocket u) {
        byte[] b = new byte[64];
        while (!u.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(b, b.length);
                u.receive(p);
                if (!new String(b, 0, p.getLength(), StandardCharsets.US_ASCII).equals("HOP?")) continue;
                byte[] r = about().toString().getBytes(StandardCharsets.UTF_8);
                u.send(new DatagramPacket(r, r.length, p.getSocketAddress()));
            } catch (IOException | JSONException e) {
                if (!u.isClosed()) Log.i("Hop", "server: " + e);
            }
        }
    }

    private void accept(ServerSocket d, SSLSocketFactory tls) {
        while (!d.isClosed()) {
            Socket s;
            try {
                s = d.accept();
            } catch (IOException e) {
                continue;
            }
            if (open.get() >= 48) {
                shut(s);
                continue;
            }
            open.incrementAndGet();
            sockets.add(s);
            pool.execute(() -> {
                try {
                    s.setTcpNoDelay(true);
                    s.setSoTimeout(20_000);
                    SSLSocket t = (SSLSocket) tls.createSocket(s, null, s.getPort(), true);
                    t.setUseClientMode(false);
                    t.startHandshake();
                    serve(s, t);
                } catch (IOException e) {
                    // the other side left, or it is not Hop
                } catch (RuntimeException e) {
                    android.util.Log.w("Hop", "a request failed", e);
                } finally {
                    sockets.remove(s);
                    shut(s);
                    open.decrementAndGet();
                }
            });
        }
    }

    // ---------- requests ----------

    /** One request, and what goes back. */
    private static final class Call {
        String method, path, from;
        final Map<String, String> head = new HashMap<>();
        long size, left;
        InputStream in;
        OutputStream out;
        Socket raw;
        boolean keep = true;

        /** Reads the body and nothing after it. */
        int read(byte[] b, int at, int most) throws IOException {
            if (left == 0) return -1;
            int n = in.read(b, at, (int) Math.min(most, left));
            if (n < 0) throw new EOFException();
            left -= n;
            return n;
        }

        boolean fill(byte[] b, int n) throws IOException {
            for (int at = 0, k; at < n; at += k) if ((k = read(b, at, n - at)) < 0) return false;
            return true;
        }

        JSONObject json() throws IOException, Bad {
            if (size > BIG_BODY) throw new Bad(400, "bad request");
            byte[] b = new byte[(int) size];
            fill(b, b.length);
            try {
                return new JSONObject(new String(b, StandardCharsets.UTF_8));
            } catch (JSONException e) {
                throw new Bad(400, "bad request");
            }
        }

        void reply(int code, String type, byte[] body) throws IOException {
            // What is left of the request has to go first. A lot of it is not worth waiting for.
            if (left > 256 << 10) keep = false;
            else for (byte[] b = new byte[8 << 10]; left > 0; ) read(b, 0, b.length);
            String s = "HTTP/1.1 " + code + " Hop\r\n" + (body == null ? "" : "Content-Type: " + type + "\r\n")
                    + (code == 204 ? "" : "Content-Length: " + (body == null ? 0 : body.length) + "\r\n") + (keep ? "" : "Connection: close\r\n") + "\r\n";
            out.write(s.getBytes(StandardCharsets.US_ASCII));
            if (body != null) out.write(body);
            out.flush();
        }

        void ok() throws IOException {
            reply(204, null, null);
        }

        void json(JSONObject o) throws IOException {
            reply(200, "application/json", o.toString().getBytes(StandardCharsets.UTF_8));
        }

        void json(int code, JSONObject o) throws IOException {
            reply(code, "application/json", o.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** An answer that ends a request early. */
    private static final class Bad extends Exception {
        final int code;
        Bad(int code, String text) {
            super(text);
            this.code = code;
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new EOFException();
            if (s.length() > 8000) throw new IOException("too long");
            if (c != '\r') s.append((char) c);
        }
        return s.toString();
    }

    private void serve(Socket raw, SSLSocket t) throws IOException {
        InputStream in = new BufferedInputStream(t.getInputStream(), 64 << 10);
        OutputStream out = new BufferedOutputStream(t.getOutputStream(), 16 << 10);
        for (boolean keep = true; keep; ) {
            raw.setSoTimeout(330_000); // the other side keeps connections for its next request
            Call c = new Call();
            c.in = in;
            c.out = out;
            c.raw = raw;
            c.from = raw.getInetAddress().getHostAddress();
            String[] first = line(in).split(" ");
            if (first.length != 3) return;
            c.method = first[0];
            int q = first[1].indexOf('?');
            c.path = q < 0 ? first[1] : first[1].substring(0, q);
            raw.setSoTimeout(30_000);
            for (String l; !(l = line(in)).isEmpty(); ) {
                int k = l.indexOf(':');
                if (k > 0 && c.head.size() < 60) c.head.put(l.substring(0, k).trim().toLowerCase(Locale.ROOT), l.substring(k + 1).trim());
            }
            try {
                c.size = c.left = Long.parseLong(c.head.getOrDefault("content-length", "0"));
            } catch (NumberFormatException e) {
                return;
            }
            if (c.size < 0 || c.head.containsKey("transfer-encoding")) return;
            try {
                if (!c.method.equals("GET") && !"1".equals(c.head.get("x-hop"))) throw new Bad(403, "missing header");
                handle(c);
            } catch (Bad e) {
                c.reply(e.code, "text/plain; charset=utf-8", e.getMessage().getBytes(StandardCharsets.UTF_8));
            } catch (JSONException e) {
                c.reply(400, "text/plain; charset=utf-8", "bad request".getBytes(StandardCharsets.UTF_8));
            }
            keep = c.keep;
        }
    }

    private Guest guest(Call c) throws Bad {
        String k = c.head.getOrDefault("cookie", "");
        for (String p : k.split(";")) {
            if (!p.trim().startsWith("hop_phone=")) continue;
            byte[] t = p.trim().substring(10).getBytes(StandardCharsets.UTF_8);
            for (Guest g : guests.values()) if (MessageDigest.isEqual(t, g.token.getBytes(StandardCharsets.UTF_8))) {
                g.seen = System.nanoTime();
                if (!c.from.equals(g.at)) {
                    g.at = c.from;
                    if (!c.from.startsWith("127.")) eng.nearer(g.id);
                }
                String n = android.net.Uri.decode(c.head.get("x-hop-name"));
                if (n != null && !n.isEmpty() && !oneLine(n).equals(g.name)) rename(g, n);
                return g;
            }
        }
        throw new Bad(403, "This phone does not know yours. Connect them again.");
    }

    private void rename(Guest g, String n) {
        g.name = oneLine(n);
        save();
    }

    private void handle(Call c) throws IOException, Bad, JSONException {
        String[] p = c.path.split("/");
        String what = c.method + " " + (p.length > 2 ? p[2] : "");
        if (p.length < 3 || !p[1].equals("api")) throw new Bad(404, "not here");
        if (what.equals("GET who")) {
            c.json(about());
            return;
        }
        if (p[2].equals("hello")) {
            hello(c, p.length > 3 ? p[3] : "");
            return;
        }
        Guest g = guest(c);
        switch (what) {
            case "GET events":
                events(c, g);
                break;
            case "POST friend":
                friend(c, g);
                break;
            case "POST link":
                c.json(eng.lend(c.json()));
                break;
            case "POST beat":
            case "POST way":
            case "POST direct":
                c.ok();
                break;
            case "POST up":
                start(c, g);
                break;
            case "PUT up":
                if (p.length != 6) throw new Bad(400, "bad request");
                chunk(c, find(g, p[3]), p[4], p[5]);
                break;
            case "PUT pack":
                pack(c, find(g, p[3]));
                break;
            case "GET batch":
                c.json(new JSONObject().put("files", find(g, p[3]).list()));
                break;
            case "POST cancel":
                cancel(p[3]);
                c.ok();
                break;
            case "POST text":
                text(c, g);
                break;
            case "GET text":
                c.reply(200, "text/plain; charset=utf-8", find(g, p[3]).text.getBytes(StandardCharsets.UTF_8));
                break;
            case "GET thumb":
                byte[] b = find(g, p[3]).pic;
                if (b == null) throw new Bad(404, "no picture");
                c.reply(200, "image/jpeg", b);
                break;
            case "PUT speed":
                byte[] junk = new byte[64 << 10];
                while (c.read(junk, 0, junk.length) >= 0) ; // only the time it takes matters
                c.ok();
                break;
            default:
                throw new Bad(404, "Open the newer Hop on the other phone first.");
        }
    }

    static String oneLine(String s) {
        String x = s.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        return x.isEmpty() ? "Android phone" : x.length() > 40 ? x.substring(0, 40) : x;
    }

    private static String random(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        return Net.hex(b);
    }

    // ---------- letting a phone in ----------

    /** The same steps as on a Mac: a promise first, then the number behind it, then the person decides. */
    private void hello(Call c, String rid) throws IOException, Bad, JSONException {
        for (Iterator<Ask> i = asks.values().iterator(); i.hasNext(); ) if (old(i.next().at, 90)) i.remove();
        if (rid.isEmpty()) {
            JSONObject q = c.json();
            Ask a = new Ask();
            a.id = q.optString("id");
            a.name = oneLine(q.optString("name"));
            a.commit = q.optString("commit").matches("[0-9a-f]{64}") ? Net.unhex(q.getString("commit")) : null;
            if (a.commit == null || !a.id.matches("[0-9a-f]{8,64}")) throw new Bad(400, "bad request");
            Long no = refused.get(a.id);
            if (no != null && !old(no, 120)) throw new Bad(403, eng.name + " declined. Try again in a few minutes.");
            asks.values().removeIf(x -> x.id.equals(a.id)); // a fresh try replaces the last one
            if (asks.size() >= 3) throw new Bad(429, "Other phones are asking to connect. Try again in a minute.");
            new SecureRandom().nextBytes(a.nonce);
            a.rid = random(16);
            asks.put(a.rid, a);
            c.json(new JSONObject().put("rid", a.rid).put("nonce", Net.hex(a.nonce)));
            return;
        }
        Ask a = asks.get(rid);
        if (c.method.equals("POST")) {
            String n = c.json().optString("nonce");
            if (a == null || !a.state.equals("hello") || !n.matches("[0-9a-f]{32}") || !MessageDigest.isEqual(Net.sha256(Net.unhex(n)), a.commit))
                throw new Bad(410, "Try connecting again.");
            a.number = Engine.matchNumber(cert.fp, Net.unhex(n), a.nonce);
            a.state = "waiting";
            c.ok();
            eng.asked(a);
            return;
        }
        if (a == null) throw new Bad(410, "gone");
        JSONObject o = new JSONObject().put("state", a.state);
        if (a.state.equals("allowed")) {
            Guest g = new Guest();
            g.id = a.id;
            g.name = a.name;
            g.token = random(24);
            g.seen = System.nanoTime();
            guests.values().removeIf(x -> x.id.equals(a.id));
            guests.put(g.token, g);
            save();
            o.put("token", g.token);
        }
        if (a.state.equals("allowed") || a.state.equals("declined")) {
            asks.remove(rid);
            eng.changed();
        }
        c.json(o);
    }

    private static boolean old(long at, int seconds) {
        return System.nanoTime() - at > seconds * 1_000_000_000L;
    }

    /** The phone that waits for an answer from the person now. */
    Ask asking() {
        for (Ask a : asks.values()) if (a.state.equals("waiting") && !old(a.at, 90)) return a;
        return null;
    }

    void decide(Ask a, boolean yes) {
        a.state = yes ? "allowed" : "declined";
        if (!yes) refused.put(a.id, System.nanoTime());
        eng.changed();
    }

    /** The other phone hands over how to send to it, so that nobody has to be asked again the other way round. */
    private void friend(Call c, Guest g) throws IOException, Bad {
        JSONObject q = c.json();
        Mac m = new Mac();
        m.phone = true;
        m.id = q.optString("id");
        m.name = oneLine(q.optString("name"));
        m.fp = q.optString("fp");
        m.token = q.optString("token");
        m.port = q.optInt("port", Finder.PORT);
        m.host = c.from;
        if (!m.id.equals(g.id) || !m.genuine() || !m.fp.matches("[0-9a-f]{64}") || !m.token.matches("[0-9a-f]{20,}") || m.port < 1 || m.port > 65535) throw new Bad(400, "bad request");
        c.ok();
        eng.befriended(m);
    }

    /** What another phone needs to send here without asking. */
    String invite(String id, String name) {
        Guest g = null;
        for (Guest x : guests.values()) if (x.id.equals(id)) g = x;
        if (g == null) {
            g = new Guest();
            g.id = id;
            g.name = name;
            g.token = random(24);
            guests.put(g.token, g);
            save();
        }
        return g.token;
    }

    void forget(String id) {
        if (guests.values().removeIf(g -> g.id.equals(id))) save();
        synchronized (news) {
            news.notifyAll();
        }
    }

    private synchronized void save() {
        try {
            JSONArray a = new JSONArray();
            for (Guest g : guests.values()) a.put(new JSONObject().put("id", g.id).put("name", g.name).put("token", g.token));
            eng.prefs.edit().putString("guests", a.toString()).apply();
        } catch (JSONException e) {
            Log.w("Hop", e);
        }
    }

    // ---------- what the other phone sees ----------

    private void touch() {
        synchronized (news) {
            version++;
            news.notifyAll();
        }
        eng.changed();
    }

    private void events(Call c, Guest g) throws IOException, JSONException {
        c.keep = false;
        c.out.write("HTTP/1.1 200 Hop\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        g.links++;
        eng.visited(g);
        try {
            long shown = -1, said = System.nanoTime();
            while (guests.containsKey(g.token) && !c.raw.isClosed()) {
                String s;
                synchronized (news) {
                    long left = 5000 - (System.nanoTime() - said) / 1_000_000;
                    if (shown == version && left > 0) news.wait(left);
                    s = shown == version ? "event: tick\ndata: {}\n\n" : null;
                    shown = version;
                }
                if (s != null && !old(said, 4)) continue;
                if (s == null) s = "event: state\ndata: " + state(g) + "\n\n";
                c.out.write(s.getBytes(StandardCharsets.UTF_8));
                c.out.flush();
                said = System.nanoTime();
                Thread.sleep(200); // a few times a second is enough
            }
        } catch (InterruptedException e) {
            // shutting down
        } finally {
            g.links--;
            eng.changed();
        }
    }

    private JSONObject state(Guest g) throws JSONException {
        JSONArray a = new JSONArray();
        for (Got x : all()) if (x.guest == g && a.length() < 40) a.put(x.json());
        return new JSONObject().put("items", a).put("id", eng.id).put("mac", eng.name).put("v", eng.version()).put("way", "auto").put("band", eng.phoneBand()).put("mhz", Net.mhz(ctx));
    }

    /** The same transfers for this phone's own screen. */
    List<Row> rows() {
        List<Row> out = new ArrayList<>();
        for (Got g : all()) if (!g.gone) out.add(g.row());
        return out;
    }

    private List<Got> all() {
        synchronized (gots) {
            return new ArrayList<>(gots);
        }
    }

    // ---------- files that arrive ----------

    /** One file of a transfer. */
    private static final class Part {
        String id = random(6), name, rel;
        long size;
        boolean[] have;
        final Map<Integer, Long> turns = new HashMap<>(); // the newest try of a piece counts
        Saver.Out out;
        String uri;
        boolean done;
    }

    /** One transfer from another phone. */
    private final class Got {
        String id = random(8);
        final Guest guest;
        final List<Part> parts = new ArrayList<>();
        String label = "", state = "moving", err = "", text = "";
        boolean folder, gone;
        byte[] pic;
        long size, begun, took, last = System.nanoTime();
        volatile long moved, before;
        double speed;

        Got(Guest g) {
            guest = g;
        }

        synchronized boolean live() {
            return state.equals("moving") || state.equals("paused") || state.equals("offered");
        }

        synchronized int done() {
            int n = 0;
            for (Part p : parts) if (p.done) n++;
            return n;
        }

        synchronized JSONArray list() throws JSONException {
            JSONArray a = new JSONArray();
            for (Part p : parts) {
                JSONArray h = new JSONArray();
                if (!p.done) for (int i = 0; i < p.have.length; i++) if (p.have[i]) h.put(i);
                a.put(new JSONObject().put("id", p.id).put("name", p.name).put("rel", p.rel).put("size", p.size).put("done", p.done).put("have", h));
            }
            return a;
        }

        synchronized Row row() {
            Row r = new Row();
            r.id = id;
            r.dir = "phone";
            r.from = guest.name;
            r.here = true;
            r.label = label;
            r.state = state;
            r.err = err;
            r.pic = "";
            r.photo = pic;
            r.link = text.matches("https?://\\S+") ? text : "";
            r.zip = folder;
            r.text = !text.isEmpty();
            r.count = Math.max(1, parts.size());
            r.done = done();
            r.size = size;
            r.moved = moved;
            r.speed = speed;
            r.took = took / 1e9;
            r.at = at;
            return r;
        }

        final long at = System.currentTimeMillis();

        synchronized JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("dir", "mac").put("label", label).put("zip", folder).put("text", !text.isEmpty()).put("count", Math.max(1, parts.size()))
                    .put("done", done()).put("size", size).put("moved", moved).put("speed", speed).put("state", state).put("err", err).put("took", took / 1e9).put("at", at)
                    .put("pic", pic == null ? "" : "/api/thumb/" + id).put("link", text.matches("https?://\\S+") ? text : "");
        }

        synchronized void arrived(long n) {
            long now = System.nanoTime();
            if (begun == 0) begun = now;
            moved += n;
            last = now;
            if (!state.equals("paused")) return;
            state = "moving";
            touch();
        }

        /** Ends it without the files, and leaves nothing half-saved behind. */
        synchronized void end(String how, String why) {
            if (!live()) return;
            state = how;
            err = why;
            speed = 0;
            for (Part p : parts) {
                if (p.out != null) p.out.drop();
                p.out = null;
            }
        }
    }

    private Got find(Guest g, String id) throws Bad {
        for (Got x : all()) if (x.id.equals(id) && (g == null || x.guest == g)) return x;
        throw new Bad(410, "gone");
    }

    private void keep(Got x) {
        synchronized (gots) {
            gots.add(0, x);
            for (int i = gots.size() - 1; i > 60; i--) if (!gots.get(i).live()) gots.remove(i);
        }
        touch();
    }

    private void start(Call c, Guest g) throws IOException, Bad, JSONException {
        JSONObject q = c.json();
        Got x = null;
        if (!q.optString("id").isEmpty()) { // it was told to wait until the person here has agreed
            x = find(g, q.getString("id"));
            if (x.state.equals("cancelled")) throw new Bad(403, eng.name + " declined " + x.label + ".");
        }
        if (x == null) {
            JSONArray fs = q.getJSONArray("files");
            if (fs.length() == 0 || fs.length() > 20000) throw new Bad(400, "Pick between 1 and 20,000 files.");
            Got n = new Got(g);
            for (int i = 0; i < fs.length(); i++) {
                JSONObject f = fs.getJSONObject(i);
                Part p = new Part();
                p.name = Engine.clean(f.getString("name"));
                p.rel = f.optString("rel");
                p.size = f.getLong("size");
                if (p.size < 0 || p.size > 1L << 46) throw new Bad(507, "One of those files has a size Hop cannot handle.");
                p.have = new boolean[(int) ((p.size + CHUNK - 1) / CHUNK)];
                n.size += p.size;
                n.parts.add(p);
            }
            x = again(n);
            if (x == null) {
                x = n;
                long free = new StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes(), other = 0;
                for (Got o : all()) if (o.live()) other += o.size - o.moved;
                if (n.size > free - other - (200L << 20)) throw new Bad(507, eng.name + " needs " + Ui.size(n.size) + " but has only " + Ui.size(free) + " free.");
                n.label = n.parts.get(0).name;
                int cut = n.parts.get(0).rel.indexOf('/');
                if (cut > 0) {
                    String top = n.parts.get(0).rel.substring(0, cut + 1);
                    n.label = Engine.clean(top.substring(0, cut));
                    n.folder = n.parts.stream().allMatch(p -> p.rel.startsWith(top));
                }
                String t = q.optString("thumb");
                if (!t.isEmpty() && t.length() < 200_000) {
                    try {
                        n.pic = Base64.decode(t.substring(t.indexOf(',') + 1), 0);
                    } catch (IllegalArgumentException e) {
                        // no picture
                    }
                }
                if (!eng.auto()) n.state = "offered";
                keep(n);
                eng.arriving(n.row());
            }
        }
        synchronized (x) {
            if (x.state.equals("offered")) {
                c.json(202, new JSONObject().put("id", x.id));
                return;
            }
            if (x.live()) x.state = "moving";
            x.last = System.nanoTime();
        }
        for (Part p : x.parts) if (p.size == 0 && !p.done) finish(x, p);
        touch();
        c.json(new JSONObject().put("id", x.id).put("chunk", CHUNK).put("pack", PACK).put("files", x.list()));
    }

    /** Sending the same files again goes on where it stopped. */
    private Got again(Got n) {
        next:
        for (Got o : all()) {
            if (o.guest != n.guest || !o.state.equals("paused") || o.parts.size() != n.parts.size()) continue;
            for (int i = 0; i < o.parts.size(); i++) {
                Part a = o.parts.get(i), b = n.parts.get(i);
                if (!a.name.equals(b.name) || !a.rel.equals(b.rel) || a.size != b.size) continue next;
            }
            return o;
        }
        return null;
    }

    private static String where(Got x, Part p) {
        return Engine.folder(x.folder || p.rel.indexOf('/') > 0 ? p.rel : "");
    }

    private Saver.Out place(Got x, Part p) throws IOException, Bad {
        synchronized (x) {
            if (!x.live()) throw new Bad(410, "This transfer was cancelled.");
            if (p.out == null) p.out = eng.saver.create(p.name, where(x, p), p.size);
            return p.out;
        }
    }

    private void chunk(Call c, Got x, String file, String piece) throws IOException, Bad {
        Part p = null;
        for (Part f : x.parts) if (f.id.equals(file)) p = f;
        int i = piece.matches("\\d{1,8}") ? Integer.parseInt(piece) : -1;
        if (p == null || i < 0 || i >= p.have.length || !x.live()) throw new Bad(410, "This transfer was cancelled.");
        long off = (long) i * CHUNK, want = Math.min(CHUNK, p.size - off), turn, got = 0;
        if (c.size != want) throw new Bad(400, "wrong piece size");
        synchronized (x) {
            if (p.done || p.have[i]) want = 0;
            turn = System.nanoTime();
            p.turns.put(i, turn); // the phone sends a piece again after a break, while the first try may still trickle in
        }
        if (want == 0) {
            byte[] b = new byte[64 << 10];
            while (c.read(b, 0, b.length) >= 0) ; // it is here already
            c.ok();
            return;
        }
        Saver.Out o = place(x, p);
        byte[] b = new byte[128 << 10];
        try {
            while (got < want) {
                int n = 0;
                for (int k; n < b.length && got + n < want; n += k) { // whole blocks, as each write to storage takes a while
                    k = c.read(b, n, b.length - n);
                    if (k < 0) break;
                }
                synchronized (x) {
                    if (!x.live()) throw new Bad(410, "This transfer was cancelled.");
                    if (p.done || p.have[i] || p.turns.get(i) != turn) throw new Bad(409, "this piece came another way");
                }
                write(x, p, o, b, n, off + got);
                got += n;
                x.arrived(n);
            }
        } catch (IOException | Bad e) {
            x.arrived(-got); // it will come again
            throw e;
        }
        boolean all = true;
        synchronized (x) {
            if (p.have[i]) { // both tries made it at the same moment
                all = false;
                x.moved -= got;
            }
            p.have[i] = true;
            for (boolean h : p.have) all &= h;
        }
        if (all) finish(x, p);
        c.ok();
    }

    private void write(Got x, Part p, Saver.Out o, byte[] b, int n, long at) throws Bad {
        try {
            o.write(b, n, at);
        } catch (IOException e) {
            synchronized (x) {
                if (p.done) throw new Bad(409, "this piece came another way");
            }
            if (x.live()) {
                Log.w("Hop", "server", e);
                x.end("failed", "Could not be saved. Is this phone full?");
                touch();
            }
            throw new Bad(410, "This transfer was cancelled.");
        }
    }

    /** Many small files in one request: each comes as its place in the list, its size, then its bytes. */
    private void pack(Call c, Got x) throws IOException, Bad {
        DataInputStream head = new DataInputStream(new InputStream() {
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return c.read(one, 0, 1) < 0 ? -1 : one[0] & 255;
            }
        });
        // Saved a few at a time, as making and showing a file takes this phone longer than getting a small one.
        List<Part> some = new ArrayList<>();
        List<byte[]> bytes = new ArrayList<>();
        long held = 0;
        try {
            while (c.left > 0) {
                int i = head.readInt(), n = head.readInt();
                if (!x.live()) throw new Bad(410, "This transfer was cancelled.");
                if (i < 0 || i >= x.parts.size() || n <= 0 || n > PACK || x.parts.get(i).size != n) throw new Bad(400, "wrong size");
                byte[] b = new byte[n];
                for (int at = 0, k; at < n; at += k) {
                    k = c.read(b, at, Math.min(n - at, 64 << 10));
                    if (k < 0) throw new EOFException();
                    held += k;
                    x.arrived(k);
                }
                some.add(x.parts.get(i));
                bytes.add(b);
                if (held >= 1 << 20 || some.size() >= 100) {
                    long h = held;
                    held = 0;
                    keep(x, some, bytes, h);
                }
            }
            long h = held;
            held = 0;
            keep(x, some, bytes, h);
        } catch (IOException | Bad e) {
            x.arrived(-held); // it will come again
            throw e;
        }
        c.ok();
    }

    /** Saves these files, unless they came another way meanwhile. */
    private void keep(Got x, List<Part> some, List<byte[]> bytes, long held) throws IOException, Bad {
        try {
            List<Part> mine = new ArrayList<>();
            synchronized (x) {
                if (!x.live()) throw new Bad(410, "This transfer was cancelled.");
                List<String> names = new ArrayList<>(), dirs = new ArrayList<>();
                Set<String> twice = new java.util.HashSet<>();
                for (Part p : some) {
                    String dir = where(x, p);
                    if (p.done || p.out != null || !twice.add((dir + p.name).toLowerCase(Locale.ROOT))) continue;
                    mine.add(p);
                    names.add(p.name);
                    dirs.add(dir);
                }
                List<Saver.Out> outs = eng.saver.create(names, dirs);
                for (int i = 0; i < outs.size(); i++) mine.get(i).out = outs.get(i);
            }
            List<Part> ready = new ArrayList<>();
            for (int i = 0; i < some.size(); i++) {
                Part p = some.get(i);
                Saver.Out o;
                synchronized (x) {
                    held -= p.size;
                    if (p.done) { // both tries made it at the same moment
                        x.arrived(-p.size);
                        continue;
                    }
                    o = place(x, p);
                }
                write(x, p, o, bytes.get(i), bytes.get(i).length, 0);
                ready.add(p);
            }
            finish(x, ready);
        } catch (IOException | Bad e) {
            x.arrived(-held);
            throw e;
        } finally {
            some.clear();
            bytes.clear();
        }
    }

    private void finish(Got x, Part p) throws IOException, Bad {
        place(x, p);
        finish(x, List.of(p));
    }

    private void finish(Got x, List<Part> some) {
        synchronized (x) {
            List<Saver.Out> outs = new ArrayList<>();
            for (Part p : some) {
                if (p.done || p.out == null) continue;
                outs.add(p.out);
                p.uri = p.out.uri.toString();
                p.out = null;
                p.done = true;
            }
            if (outs.isEmpty()) return;
            eng.saver.finish(outs);
            if (x.done() < x.parts.size()) return;
            x.state = "done";
            x.speed = 0;
            x.took = x.begun == 0 ? 0 : System.nanoTime() - x.begun;
        }
        eng.arrived(x.row(), x.parts.get(0).uri, x.folder ? 2 : x.parts.size());
        touch();
    }

    void allow(String id) {
        for (Got x : all()) if (x.id.equals(id)) synchronized (x) {
            if (x.state.equals("offered")) x.state = "moving";
            x.last = System.nanoTime();
        }
        touch();
    }

    /** Stops one that is on its way. True when it was one of these. */
    boolean cancel(String id) {
        for (Got x : all()) {
            if (!x.id.equals(id)) continue;
            x.end("cancelled", "");
            touch();
            return true;
        }
        return false;
    }

    private void text(Call c, Guest g) throws IOException, Bad {
        Got x = new Got(g);
        JSONObject q = c.json();
        x.text = q.optString("text").trim();
        String id = q.optString("id"); // the same when it is sent again because the answer got lost
        if (id.matches("[0-9a-f]{16}")) x.id = id;
        for (Got o : all()) if (o.id.equals(x.id)) {
            c.ok();
            return;
        }
        if (x.text.isEmpty() || x.text.length() > 1 << 20) throw new Bad(400, "Text can be up to 1 MB. Send longer text as a file.");
        String s = x.text.replaceAll("\\s+", " ");
        x.label = s.length() > 160 ? s.substring(0, 160) : s;
        x.size = x.text.length();
        x.state = "done";
        keep(x);
        eng.arriving(x.row());
        c.ok();
    }

    String text(String id) {
        for (Got x : all()) if (x.id.equals(id)) return x.text;
        return "";
    }

    /** Keeps the speed of each transfer, and notices when one has stopped. */
    private void pace() {
        while (true) {
            boolean live = false;
            for (Got x : all()) synchronized (x) {
                if (!x.state.equals("moving")) continue;
                live = true;
                double now = Math.max(0, x.moved - x.before) / .3;
                x.speed = x.speed == 0 ? now : x.speed * .85 + now * .15;
                x.before = x.moved;
                if (old(x.last, 8)) {
                    x.state = "paused";
                    x.speed = 0;
                }
            }
            try {
                if (live) {
                    Thread.sleep(300);
                    touch();
                } else synchronized (news) {
                    news.wait(5000);
                }
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    List<Guest> guests() {
        return Collections.unmodifiableList(new ArrayList<>(guests.values()));
    }
}
