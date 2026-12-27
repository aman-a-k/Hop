package app.hop;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.*;
import android.database.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.TextView;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w393dp-h873dp-xhdpi", shadows = AppTest.Env.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class AppTest {
    static final File W = new File(System.getProperty("work"));
    static final String IP = System.getProperty("ip");
    static java.lang.Process hop;
    static String admin;
    static int port;

    /** Stands in for Android's media store: real files in a folder. */
    public static class Media extends ContentProvider {
        static final Map<Long, File> files = new ConcurrentHashMap<>();
        static final Map<Long, ContentValues> vals = new ConcurrentHashMap<>();
        static long n = 1; static volatile int slow; // ms that the phone's own list of files takes for a change
        static void nap() { if (!quick.get()) try { Thread.sleep(slow); } catch (InterruptedException e) { } }
        public boolean onCreate() { return true; }
        public synchronized Uri insert(Uri u, ContentValues v) {
            nap();
            long id = n++;
            files.put(id, new File(W, "media" + id)); vals.put(id, new ContentValues(v));
            return ContentUris.withAppendedId(u, id);
        }
        /** Android makes all of these in one go, which takes about as long as one. */
        public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> all) throws OperationApplicationException {
            nap(); batches++; ContentProviderResult[] out = new ContentProviderResult[all.size()]; quick.set(true);
            try { for (int i = 0; i < out.length; i++) out[i] = all.get(i).apply(this, out, i); } finally { quick.set(false); } return out;
        }
        static volatile int batches; static final ThreadLocal<Boolean> quick = ThreadLocal.withInitial(() -> false);
        public int update(Uri u, ContentValues v, String s, String[] a) { nap(); vals.get(ContentUris.parseId(u)).putAll(v); return 1; }
        public int delete(Uri u, String s, String[] a) { long i = ContentUris.parseId(u); vals.remove(i); File f = files.remove(i); if (f != null) f.delete(); return 1; }
        public String getType(Uri u) { return vals.get(ContentUris.parseId(u)).getAsString("mime_type"); }
        public Cursor query(Uri u, String[] c, String s, String[] a, String o) {
            if (!u.getLastPathSegment().equals("file") && !u.getLastPathSegment().equals("external")) {
                MatrixCursor m = new MatrixCursor(new String[]{"_display_name"}); m.addRow(new Object[]{vals.get(ContentUris.parseId(u)).getAsString("_display_name")}); return m; }
            MatrixCursor m = new MatrixCursor(new String[]{"_data"});
            File d = Environment.getExternalStoragePublicDirectory("Download");
            if (d.listFiles() != null) for (File f : d.listFiles()) if (f.isFile()) if (a == null || f.getName().toLowerCase().contains(a[0].replace("%", ""))) m.addRow(new Object[]{f.getPath()});
            return m;
        }
        public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(files.get(ContentUris.parseId(u)), ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
        }
    }

    static void startMac() throws Exception {
        hop = new ProcessBuilder(System.getProperty("hop"), "-serve", "-data", W + "/cfg", "-save", W + "/in").redirectErrorStream(true).redirectOutput(new File(W, "hop.log")).start();
        for (int i = 0; i < 100; i++) {
            Thread.sleep(50);
            try { JSONObject c = new JSONObject(new String(Files.readAllBytes(W.toPath().resolve("cfg/config.json")))); admin = c.getString("admin"); port = c.getInt("port"); if (http("GET", "/api/ping", null).startsWith("hop")) return; } catch (Exception e) { }
        }
        throw new IllegalStateException();
    }

    static String http(String m, String path, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection(Proxy.NO_PROXY);
        c.setRequestMethod(m); c.setRequestProperty("X-Hop", "1"); c.setRequestProperty("Cookie", "hop_mac=" + admin);
        if (body != null || m.equals("POST")) { c.setDoOutput(true); c.getOutputStream().write((body == null ? "" : body).getBytes("UTF-8")); }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        if (path.startsWith("/api/events")) { BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8")); r.readLine(); String l = r.readLine().substring(6); c.disconnect(); return l; }
        return new String(Net.drain(in), "UTF-8");
    }
    static JSONObject mac() throws Exception { return new JSONObject(http("GET", "/api/events?cid=test", null)); }

    static void until(String what, int secs, BooleanSupplier b) throws Exception {
        long end = System.nanoTime() + secs * 1_000_000_000L;
        while (System.nanoTime() < end) { shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS); if (b.getAsBoolean()) return; Thread.sleep(20); }
        fail("timed out: " + what);
    }
    static void shot(android.app.Activity a, String name) throws Exception { shot(a.getWindow().getDecorView(), name, 786, 1746); }
    static void shot(View v, String name, int w, int h) throws Exception {
        for (int i = 0; i < 60; i++) shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS);
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        for (int i = 0; i < 50; i++) { v.draw(new Canvas(b)); }
        try (FileOutputStream o = new FileOutputStream(new File(System.getProperty("shots"), name + ".png"))) { b.compress(Bitmap.CompressFormat.PNG, 100, o); }
    }
    static View byText(View v, String t) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && ((TextView) v).getText().toString().startsWith(t)) { while (v != null && !v.isClickable()) v = (View) v.getParent(); return v; }
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { View x = byText(((ViewGroup) v).getChildAt(i), t); if (x != null) return x; }
        return null;
    }
    static boolean says(View v, String t) {
        if (v instanceof TextView && ((TextView) v).getText().toString().startsWith(t)) return true;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) if (says(((ViewGroup) v).getChildAt(i), t)) return true;
        return false;
    }
    static View findIcon(View v, String t) {
        if (t.contentEquals(v.getContentDescription() == null ? "" : v.getContentDescription())) return v;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) { View x = findIcon(((ViewGroup) v).getChildAt(i), t); if (x != null) return x; }
        return null;
    }
    static String all(View v) {
        if (v.getVisibility() != View.VISIBLE) return "";
        if (v instanceof TextView) return ((TextView) v).getText() + "|";
        StringBuilder s = new StringBuilder();
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) s.append(all(((ViewGroup) v).getChildAt(i)));
        return s.toString();
    }
    static byte[] sha(File f) throws Exception { java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-256"); try (InputStream in = new FileInputStream(f)) { byte[] b = new byte[1 << 20]; for (int n; (n = in.read(b)) > 0; ) d.update(b, 0, n); } return d.digest(); }
    static File big(File f, long n) throws Exception { f.getParentFile().mkdirs(); Random r = new Random(n); byte[] b = new byte[1 << 20]; try (FileOutputStream o = new FileOutputStream(f)) { for (long i = n; i > 0; i -= b.length) { r.nextBytes(b); o.write(b, 0, (int) Math.min(b.length, i)); } } return f; }

    /** As after the first start, where Hop has explained itself. */
    static void welcomed() { RuntimeEnvironment.getApplication().getSharedPreferences("hop", 0).edit().putBoolean("welcomed", true).commit(); }
    /** Picks a way in Settings, How to connect. */
    static void way(MainActivity a, String label) throws Exception {
        java.lang.reflect.Method m = MainActivity.class.getDeclaredMethod("connection"); m.setAccessible(true); m.invoke(a);
        android.app.Dialog w = ShadowDialog.getLatestDialog(); byText(w.getWindow().getDecorView(), label).performClick(); w.dismiss();
    }

    @After public void stop() { if (hop != null) hop.destroyForcibly(); }

    @Test public void everything() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost");
        ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")));
        Robolectric.buildContentProvider(Media.class).create("media");
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        ShadowStatFs.registerStats(Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25);
        Application2.name(); welcomed();
        mimes();
        startMac();
        ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ac.get();
        View d = a.getWindow().getDecorView();
        Engine e = Engine.get(a);

        shot(a, "1-looking");
        until("the phone sees the Mac", 15, () -> !e.nearby.isEmpty());
        shot(a, "2-found");
        until("the Mac sees the phone", 8, () -> { try { return mac().getJSONArray("near").length() == 1; } catch (Exception x) { return false; } });
        System.out.println("near: " + mac().getJSONArray("near"));
        // someone clicks Connect on the Mac
        String ip = mac().getJSONArray("near").getJSONObject(0).getString("ip");
        http("POST", "/api/invite/" + ip, null);
        until("a number to compare", 10, () -> e.pairing != null && !e.pairing.number.isEmpty());
        shot(a, "3-compare");
        JSONObject ask = mac().getJSONArray("asks").getJSONObject(0);
        System.out.println("asks: " + ask + " phone shows " + e.pairing.number);
        assertEquals("same number on both", e.pairing.number, ask.getString("num"));
        http("POST", "/api/ask/" + ask.getString("rid") + "/allow", "");
        Thread.sleep(1200);
        assertNull("the phone must also agree", e.mac);
        byText(d, "The numbers match").performClick();
        until("connected", 10, () -> e.on);
        shot(a, "4-home");
        // disconnect on the phone, then connect again: nobody may be asked
        e.forget();
        until("list again", 10, () -> !e.nearby.isEmpty());
        shot(a, "4b-known");
        e.pair(e.nearby.get(0));
        until("back without asking", 10, () -> e.on);
        assertEquals(0, mac().getJSONArray("asks").length());
        // the Mac program restarts: the phone comes back by itself
        hop.destroyForcibly().waitFor(); until("gone", 20, () -> !e.on); startMac();
        until("reconnected", 20, () -> e.on);
        assertEquals(0, mac().getJSONArray("asks").length());

        // phone to Mac: a big file and a folder
        File st = Environment.getExternalStorageDirectory();
        File f = big(new File(st, "Download/lecture recording.mp4"), 700_000_123L);
        e.sendItems(Collections.singletonList(Item.of(f, "")));
        until("moving", 10, () -> all(d).contains("%"));
        shot(a, "5-sending");
        until("sent", 60, () -> e.ups.isEmpty());
        assertArrayEquals(sha(f), sha(new File(W, "in/lecture recording.mp4")));
        shot(a, "6-landed");

        // a folder with many small files
        File many = new File(st, "nov 7 2026"); List<Item> ms = new ArrayList<>(); Random rnd = new Random(7);
        for (int i = 0; i < 269; i++) { File x = big(new File(many, "sub " + i % 5 + "/p" + i + ".jpg"), i == 3 ? 0 : 1000 + rnd.nextInt(700_000)); ms.add(Item.of(x, "nov 7 2026/sub " + i % 5 + "/p" + i + ".jpg")); }
        long t0 = System.nanoTime(); e.sendItems(ms);
        until("folder sent", 90, () -> e.ups.isEmpty());
        System.out.println("269 files took " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        for (Item i : ms) assertArrayEquals(sha(i.file), sha(new File(W, "in/" + i.rel)));
        assertTrue(e.rows.stream().anyMatch(r -> r.title().equals("nov 7 2026") && r.count == 269 && r.state.equals("done")));
        String[] sp = {""}; e.speed(x -> sp[0] = x); until("speed", 12, () -> !sp[0].isEmpty()); System.out.println(sp[0]); assertTrue(sp[0].contains("per second"));

        // connection lost in the middle: the Mac's Hop is stopped and started again
        File g = big(new File(st, "Download/holiday.zip"), 900_000_000L);
        e.sendItems(Collections.singletonList(Item.of(g, "")));
        until("moving again", 10, () -> !e.ups.isEmpty() && e.rows.stream().anyMatch(r -> r.label.equals("holiday.zip") && r.moved > 100_000_000));
        hop.destroyForcibly().waitFor();
        until("away", 20, () -> !e.on);
        shot(a, "7-away");
        startMac();
        until("sent after a restart of the Mac app", 90, () -> e.ups.isEmpty());
        assertArrayEquals(sha(g), sha(new File(W, "in/holiday.zip")));

        // Mac to phone, a folder with subfolders and a loose file
        File out = new File(W, "out/Trip"); big(new File(out, "a.txt"), 10); big(new File(out, "day 1/b.pdf"), 40_000_000); new File(out, "empty.txt").createNewFile();
        http("POST", "/api/paths", new JSONObject().put("Paths", new JSONArray().put(out.getPath()).put(big(new File(W, "out/film.mkv"), 300_000_000L).getPath())).toString());
        until("both saved", 60, () -> { try { JSONArray i = mac().getJSONArray("items"); return i.getJSONObject(0).getString("state").equals("done") && i.getJSONObject(1).getString("state").equals("done") && e.downs.isEmpty(); } catch (Exception x) { return false; } });
        for (long id : Media.vals.keySet()) System.out.println("saved: " + Media.vals.get(id) + " " + Media.files.get(id).length());
        assertEquals(4, Media.vals.size());
        for (long id : Media.vals.keySet()) if (Media.vals.get(id).getAsString("_display_name").equals("film.mkv")) assertArrayEquals(sha(new File(W, "out/film.mkv")), sha(Media.files.get(id)));

        // text both ways, shared from another app
        ac.newIntent(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "Meet at 6? \u0928\u092e\u0938\u094d\u0924\u0947"));
        http("POST", "/api/text", "{\"text\":\"https://example.com/notes\"}");
        until("texts", 10, () -> e.rows.stream().filter(r -> r.text).count() == 2);
        // a file shared from another app
        ContentValues v = new ContentValues(); v.put("_display_name", "report.pdf"); v.put("mime_type", "application/pdf");
        Uri u = a.getContentResolver().insert(Uri.parse("content://media/external/file"), v);
        big(Media.files.get(ContentUris.parseId(u)), 5_000_000);
        ac.newIntent(new Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, u));
        until("shared file", 20, () -> e.ups.isEmpty() && new File(W, "in").list((x, n) -> !n.startsWith(".")).length >= 3);
        shot(a, "8-list");
        System.out.println("in: " + Arrays.toString(new File(W, "in").list()));

        findIcon(d, "Settings").performClick(); shot(ShadowDialog.getLatestDialog().getWindow().getDecorView(), "s1-settings", 786, 900);
        byText(ShadowDialog.getLatestDialog().getWindow().getDecorView(), "Send with Android").performClick();
        View bt = ShadowDialog.getLatestDialog().getWindow().getDecorView(); shot(bt, "s2-bluetooth", 786, 900);
        byText(bt, "Files").performClick();
        android.content.pm.ResolveInfo ri = new android.content.pm.ResolveInfo(); ri.activityInfo = new android.content.pm.ActivityInfo(); ri.activityInfo.packageName = "com.android.bluetooth"; ri.activityInfo.name = "com.android.bluetooth.opp.BluetoothOppLauncherActivity"; ri.activityInfo.applicationInfo = new android.content.pm.ApplicationInfo();
        Item one = Item.of(f, ""); Intent probe = new Intent(Intent.ACTION_SEND).setType("video/mp4").addFlags(1);
        shadowOf(a.getPackageManager()).addResolveInfoForIntent(probe, ri);
        assertTrue(Bluetooth.send(a, Collections.singletonList(one)));
        Intent sent = shadowOf(a).getNextStartedActivity(); while (sent != null && !Intent.ACTION_SEND.equals(sent.getAction()) && !Intent.ACTION_CHOOSER.equals(sent.getAction())) sent = shadowOf(a).getNextStartedActivity();
        System.out.println("bluetooth intent: " + sent + " " + sent.getParcelableExtra(Intent.EXTRA_STREAM));

        // the phone's own private files must not leave through a share
        ac.newIntent(new Intent(Intent.ACTION_SEND).setType("*/*").putExtra(Intent.EXTRA_STREAM, Uri.fromFile(new File(a.getApplicationInfo().dataDir, "shared_prefs/hop.xml"))));
        until("refused", 5, () -> all(d).contains("could not be read"));
        assertTrue(new File(W, "in/report.pdf").isFile());

        // the Mac disconnects phones
        http("POST", "/api/reset", null);
        until("unpaired", 15, () -> e.mac == null);
        assertNull("a Mac that disconnected phones must ask again", e.known(mac().getString("id")));
        shot(a, "9-disconnected");
        ac.pause().stop().destroy();
    }

    /** A bad link: slow, late, and silent for a while in the middle. Counts the bytes, so sending things twice shows. */
    static class Slow extends Thread {
        final ServerSocket ss; final int to; final java.util.concurrent.atomic.AtomicLong up = new java.util.concurrent.atomic.AtomicLong(); final java.util.concurrent.atomic.AtomicInteger conns = new java.util.concurrent.atomic.AtomicInteger();
        final double rate; final long delay, from, till; double free = 0;
        Slow(int to, double rate, long delay, long quietAt, long quietFor) throws Exception { this.to = to; this.rate = rate; this.delay = delay; ss = new ServerSocket(0); from = System.currentTimeMillis() + quietAt; till = from + quietFor; setDaemon(true); start(); }
        synchronized long slot(int n) { double now = System.currentTimeMillis(); if (now > from && now < till) now = till; free = Math.max(free, now) + n / rate * 1000; return (long) free; }
        public void run() { try { while (true) { Socket a = ss.accept(); a.setReceiveBufferSize(65536); conns.incrementAndGet(); Socket b = new Socket("127.0.0.1", to); pipe(a, b, true); pipe(b, a, false); } } catch (Exception e) { } }
        void pipe(Socket a, Socket b, boolean count) {
            java.util.concurrent.BlockingQueue<Object[]> q = new java.util.concurrent.ArrayBlockingQueue<>(8);
            Thread r = new Thread(() -> { try { InputStream in = a.getInputStream(); byte[] x = new byte[4096]; for (int n; (n = in.read(x)) > 0; ) { if (count) up.addAndGet(n); q.put(new Object[]{(count ? slot(n) : System.currentTimeMillis()) + delay, Arrays.copyOf(x, n)}); } } catch (Exception e) { } finally { try { q.put(new Object[]{0L, null}); } catch (InterruptedException e) { } } });
            Thread w = new Thread(() -> { try { OutputStream o = b.getOutputStream(); while (true) { Object[] m = q.take(); if (m[1] == null) break; long t = (Long) m[0] - System.currentTimeMillis(); if (t > 0) Thread.sleep(t); o.write((byte[]) m[1]); } } catch (Exception e) { } finally { try { a.close(); b.close(); } catch (IOException e) { } } });
            r.setDaemon(true); w.setDaemon(true); r.start(); w.start();
        }
    }

    static String far(String m, String path, String body) throws Exception {
        java.lang.Process p = new ProcessBuilder("nsenter", "--net=/run/netns/home", "curl", "-s", "--noproxy", "*", "-m", "3", "-X", m, "-H", "X-Hop: 1", "-H", "Cookie: hop_mac=" + admin, "-d", body == null ? "" : body, "http://127.0.0.1:" + port + path).start();
        return new String(p.getInputStream().readAllBytes(), "UTF-8");
    }
    static JSONObject farMac() throws Exception { String s = far("GET", "/api/events?cid=test", null); s = s.substring(s.indexOf("data: ") + 6); return new JSONObject(s.substring(0, s.indexOf('\n'))); }

    /** The app connected to a Mac on another network, behind a link with a delay. */
    Engine linked() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost"); ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")));
        Robolectric.buildContentProvider(Media.class).create("media"); ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED); ShadowStatFs.registerStats(Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25);
        Application2.name(); welcomed(); mimes();
        hop = new ProcessBuilder("nsenter", "--net=/run/netns/home", System.getProperty("hop"), "-serve", "-data", W + "/cfg", "-save", W + "/in").redirectErrorStream(true).redirectOutput(new File(W, "hop.log")).start();
        Thread.sleep(1500); JSONObject c = new JSONObject(new String(Files.readAllBytes(W.toPath().resolve("cfg/config.json")))); admin = c.getString("admin"); port = c.getInt("port");
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get(); Engine e = Engine.get(a);
        shadowOf((android.net.ConnectivityManager) a.getSystemService(Context.CONNECTIVITY_SERVICE)).clearAllNetworks(); e.pair("10.9.0.1:" + port); until("number", 10, () -> e.pairing != null && !e.pairing.number.isEmpty());
        until("asked", 5, () -> { try { return farMac().getJSONArray("asks").length() > 0; } catch (Exception x) { return false; } });
        far("POST", "/api/ask/" + farMac().getJSONArray("asks").getJSONObject(0).getString("rid") + "/allow", ""); Thread.sleep(1200);
        byText(a.getWindow().getDecorView(), "The numbers match").performClick(); until("connected", 10, () -> e.on);
        return e;
    }

    /** How much of a fast link Hop uses. The Mac is on another network, behind a link with a delay. */
    @Test public void fast() throws Exception {
        Engine e = linked();
        long n = Long.getLong("bytes", 400_000_000L);
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), n); long t0 = System.nanoTime();
        e.sendItems(List.of(Item.of(f, ""))); until("sent", 200, () -> e.ups.isEmpty());
        System.out.printf("up %.1f MB/s%n", n * 1000. / (System.nanoTime() - t0)); assertArrayEquals(sha(f), sha(new File(W, "in/film.mp4")));
        File g = big(new File(W, "out/back.mkv"), n); t0 = System.nanoTime(); far("POST", "/api/paths", new JSONObject().put("Paths", new JSONArray().put(g.getPath())).toString());
        until("coming", 10, () -> !e.downs.isEmpty()); until("saved", 200, () -> e.downs.isEmpty());
        System.out.printf("down %.1f MB/s%n", n * 1000. / (System.nanoTime() - t0));
        for (long id : Media.vals.keySet()) assertArrayEquals(sha(g), sha(Media.files.get(id)));
    }

    /** A folder with many small files, both ways, over the same link. Saving a file takes a moment on a real phone, so also here. */
    @Test public void many() throws Exception {
        Engine e = linked(); Media.slow = 5; int n = Integer.getInteger("files", 1500), each = 60_000;
        File up = new File(Environment.getExternalStorageDirectory(), "Trip"), down = new File(W, "out/Back"); List<Item> it = new ArrayList<>(); Random r = new Random(5); down.mkdirs(); up.mkdirs();
        for (int i = 0; i < n; i++) { byte[] b = new byte[each / 2 + r.nextInt(each)]; r.nextBytes(b); String s = String.format("%04d.jpg", i); Files.write(new File(up, s).toPath(), b); Files.write(new File(down, s).toPath(), b); it.add(Item.of(new File(up, s), "Trip/" + s)); }
        Files.write(new File(down, "empty.txt").toPath(), new byte[0]); big(new File(down, "clip.mp4"), 30_000_000);
        long size = 0; for (Item i : it) size += i.size;
        long t0 = System.nanoTime(); e.sendItems(it); until("sent", 200, () -> e.ups.isEmpty());
        System.out.printf("%d files up %.1f MB/s%n", n, size * 1000. / (System.nanoTime() - t0)); assertEquals(n, new File(W, "in/Trip").list().length);
        t0 = System.nanoTime(); far("POST", "/api/paths", new JSONObject().put("Paths", new JSONArray().put(down.getPath())).toString());
        until("coming", 10, () -> !e.downs.isEmpty()); if (Boolean.getBoolean("cuts")) for (int i = 0; i < 4 && !e.downs.isEmpty(); i++) { Thread.sleep(500); ((Net) DuoTest.get(e, "net")).cut(); } until("saved", 300, () -> e.downs.isEmpty()); // -Dcuts=true breaks every connection a few times
        System.out.printf("%d files down %.1f MB/s%n", n, (size + 30e6) * 1000. / (System.nanoTime() - t0));
        assertEquals(n + 2, Media.vals.size());
        for (long id : Media.vals.keySet()) { assertEquals("Download/Hop/Back/", Media.vals.get(id).getAsString("relative_path")); assertArrayEquals(sha(new File(down, Media.vals.get(id).getAsString("_display_name"))), sha(Media.files.get(id))); }
        until("the Mac knows", 5, () -> { try { return farMac().getJSONArray("items").getJSONObject(0).getString("state").equals("done"); } catch (Exception x) { return false; } });
    }

    /** The radio: whoever connects to this port is the Mac's Bluetooth, and gets through while Hop announces itself. */
    static class Air extends Thread {
        final ServerSocket ss; final Blue blue; volatile Socket now; volatile boolean off; int n;
        Air(Blue b) throws Exception { blue = b; ss = new ServerSocket(0); setDaemon(true); start(); }
        Object field(String n) { try { java.lang.reflect.Field f = Blue.class.getDeclaredField(n); f.setAccessible(true); return f.get(blue); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); } }
        public void run() { try { while (true) { Socket s = ss.accept(); Object server = field("server");
            if (off || server == null || field("voice") == null) { s.getOutputStream().write(255); s.close(); continue; }
            s.getOutputStream().write((Boolean) field("ask") ? 1 : 0); now = s; s.setTcpNoDelay(true); s.setReceiveBufferSize(16384);
            // The simulated radio passes bytes on in small bits with long pauses, so it is only used once.
            if (n++ > 0) { new Thread(() -> { try { blue.carry(s.getInputStream(), s.getOutputStream(), s, false); } catch (IOException e) { e.printStackTrace(); } }).start(); continue; }
            android.bluetooth.BluetoothSocket b = ((ShadowBluetoothServerSocket) org.robolectric.shadow.api.Shadow.extract(server)).deviceConnected(android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice("AA:BB:CC:DD:EE:FF"));
            ShadowBluetoothSocket x = org.robolectric.shadow.api.Shadow.extract(b); pump(s.getInputStream(), x.getInputStreamFeeder(), s, b); pump(x.getOutputStreamSink(), s.getOutputStream(), s, b); } } catch (Exception e) { e.printStackTrace(); } }
        static void pump(InputStream in, OutputStream out, Closeable a, Closeable b) { Thread t = new Thread(() -> { try { byte[] x = new byte[4096]; for (int n; (n = in.read(x)) > 0; ) { out.write(x, 0, n); out.flush(); } } catch (IOException e) { } finally { try { a.close(); out.close(); b.close(); } catch (IOException e) { } } }); t.setDaemon(true); t.start(); }
        void cut() throws IOException { now.close(); }
    }

    static String mac(String k) { try { return mac().optString(k); } catch (Exception e) { throw new RuntimeException(e); } }

    @Test @Config(shadows = {Env.class, P2p.class}) public void blue() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost"); ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")));
        P2p.sh("ip addr flush dev ifb0; sh /tmp/join-wifi; ip link set ifb0 up");
        Robolectric.buildContentProvider(Media.class).create("media"); ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED); ShadowStatFs.registerStats(Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25); mimes();
        android.app.Application app = RuntimeEnvironment.getApplication(); shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT, true); shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE, true);
        ((android.net.wifi.WifiManager) app.getSystemService(Context.WIFI_SERVICE)).setWifiEnabled(true); shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true);
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES);
        Application2.name(); welcomed(); startMac(); assertEquals(4747, port);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get(); Engine e = Engine.get(a); View d = a.getWindow().getDecorView();
        Air air = new Air(e.blue);
        ProcessBuilder pb = new ProcessBuilder("/tmp/bluewin", "-test.run", "TestBlueWindow", "-test.timeout", "10m").redirectErrorStream(true).redirectOutput(new File(W, "window.log")); pb.environment().put("HOP_BLUE", "127.0.0.1:" + air.ss.getLocalPort() + "," + W + "/cfg"); java.lang.Process win = pb.start();
        try {
        until("found", 15, () -> !e.nearby.isEmpty()); e.pair(e.nearby.get(0));
        until("number", 10, () -> e.pairing != null && !e.pairing.number.isEmpty());
        http("POST", "/api/ask/" + mac().getJSONArray("asks").getJSONObject(0).getString("rid") + "/allow", ""); Thread.sleep(1200);
        byText(d, "The numbers match").performClick(); until("connected", 10, () -> e.on);
        assertEquals("wifi", e.via()); String wifi = e.mac.host; shot(a, "w1-wifi");

        // Chosen on the phone, which first has to be allowed to. The Mac follows.
        way(a, "Bluetooth"); assertEquals("nothing before the permission", "auto", e.way);
        shadowOf(app).grantPermissions(Blue.permissions()); a.onRequestPermissionsResult(7, new String[0], new int[0]);
        long t0 = System.nanoTime(); until("Bluetooth", 20, () -> e.via().equals("blue")); System.out.println("on Bluetooth in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        until("the Mac says so", 5, () -> mac("via").equals("blue") && mac("way").equals("blue")); until("text on the phone", 5, () -> says(d, "Ready, encrypted. Your Mac stays")); shot(a, "w2-blue");
        assertEquals("the address on Wi-Fi is kept", wifi, e.mac.host);

        // Files both ways, with the channel breaking in the middle, and a text that does not wait for the file.
        File f = big(new File(Environment.getExternalStorageDirectory(), "photo.jpg"), 1_400_000); t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, "")));
        until("moving", 15, () -> !e.rows.isEmpty() && e.rows.get(0).moved > 300_000); shot(a, "w3-moving");
        long t1 = System.nanoTime(); e.sendText("quick note"); until("text", 6, () -> e.rows.stream().anyMatch(r -> r.text)); System.out.println("a text in between took " + (System.nanoTime() - t1) / 1_000_000 + " ms");
        Blue.Line old = e.blue.lines.get(0); air.cut(); until("back", 20, () -> !e.blue.lines.isEmpty() && e.blue.lines.get(0) != old && e.via().equals("blue")); System.out.println("back after a break, at " + e.rows.get(0).moved);
        until("sent", 60, () -> e.ups.isEmpty()); System.out.println("1.4 MB took " + (System.nanoTime() - t0) / 1_000_000_000. + " s"); assertArrayEquals(sha(f), sha(new File(W, "in/photo.jpg")));
        File g = big(new File(W, "out/back.pdf"), 700_000); http("POST", "/api/paths", new JSONObject().put("Paths", new JSONArray().put(g.getPath())).toString());
        t0 = System.nanoTime(); until("coming", 10, () -> !e.downs.isEmpty()); until("saved", 60, () -> e.downs.isEmpty()); System.out.println("0.7 MB from the Mac took " + (System.nanoTime() - t0) / 1_000_000_000. + " s"); for (long id : Media.vals.keySet()) assertArrayEquals(sha(g), sha(Media.files.get(id)));

        // Back to Wi-Fi from the Mac, in the middle of a file.
        File h2 = big(new File(Environment.getExternalStorageDirectory(), "clip.mp4"), 30_000_000); e.sendItems(List.of(Item.of(h2, ""))); until("clip moving", 15, () -> e.rows.get(0).label.equals("clip.mp4") && e.rows.get(0).moved > 100_000);
        t0 = System.nanoTime(); http("POST", "/api/way", "{\"way\":\"wifi\"}"); until("on Wi-Fi", 20, () -> e.via().equals("wifi")); System.out.println("on Wi-Fi in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        until("sent", 20, () -> e.ups.isEmpty()); assertArrayEquals(sha(h2), sha(new File(W, "in/clip.mp4"))); until("the phone knows", 10, () -> e.way.equals("wifi") && e.on); System.out.println("the phone knows after " + (System.nanoTime() - t0) / 1_000_000 + " ms");

        // No network in common. A tap on the phone is enough, as the Mac already knows it over Bluetooth.
        air.off = true; P2p.sh("sh /tmp/leave-wifi"); java.lang.reflect.Field lf = Engine.class.getDeclaredField("link"); lf.setAccessible(true); ((javax.net.ssl.HttpsURLConnection) lf.get(e)).disconnect();
        until("away", 60, () -> !e.on); shot(a, "w4-away"); Thread.sleep(14000); air.off = false; Thread.sleep(1500); assertFalse("not without being asked", e.on);
        t0 = System.nanoTime(); way(a, "Bluetooth"); shot(a, "w5-looking"); until("found over Bluetooth", 30, () -> e.via().equals("blue")); System.out.println("no shared Wi-Fi: on Bluetooth in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        until("the Mac agrees", 5, () -> mac("way").equals("blue"));

        // From there to a direct link: Bluetooth is how the two agree on it.
        t0 = System.nanoTime(); way(a, "Direct"); try { until("direct", 25, () -> e.via().equals("direct")); } catch (AssertionError x) { fail("via " + e.via() + " way " + e.way + " host " + e.mac.host + " tunnel " + e.mac.tunnel + " direct " + e.direct.state + " " + e.direct.joined + " " + e.direct.error + " on " + e.on + " mac " + mac("via") + mac("way") + P2p.sh("ip addr show; iptables -S INPUT")); } System.out.println("direct in " + (System.nanoTime() - t0) / 1_000_000 + " ms"); shot(a, "w6-direct");
        until("the Mac says direct", 5, () -> mac("via").equals("direct") && mac("way").equals("direct")); until("Bluetooth is off again", 10, () -> e.blue.lines.isEmpty());
        } finally { win.destroyForcibly(); P2p.sh("sh /tmp/join-wifi; ip addr flush dev ifb0"); }
    }

    /** The very first connection, without any network in common. */
    @Test @Config(shadows = {Env.class, P2p.class}) public void blueFirst() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost"); ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")));
        P2p.sh("ip addr flush dev ifb0; sh /tmp/leave-wifi; ip link set ifb0 up");
        Robolectric.buildContentProvider(Media.class).create("media"); ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED); ShadowStatFs.registerStats(Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25); mimes();
        android.app.Application app = RuntimeEnvironment.getApplication(); shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT, true); shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH_LE, true);
        ((android.net.wifi.WifiManager) app.getSystemService(Context.WIFI_SERVICE)).setWifiEnabled(true); shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(true);
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES);
        Application2.name(); welcomed(); startMac(); assertEquals(4747, port);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get(); Engine e = Engine.get(a); View d = a.getWindow().getDecorView();
        Air air = new Air(e.blue); air.n = 1;
        ProcessBuilder pb = new ProcessBuilder("/tmp/bluewin", "-test.run", "TestBlueWindow", "-test.timeout", "10m").redirectErrorStream(true).redirectOutput(new File(W, "window.log")); pb.environment().put("HOP_BLUE", "127.0.0.1:" + air.ss.getLocalPort() + "," + W + "/cfg"); java.lang.Process win = pb.start();
        try {
        until("find screen", 5, () -> says(d, "Looking for devices")); shot(a, "v1-find");
        byText(d, "Allow").performClick(); shadowOf(app).grantPermissions(Blue.permissions()); a.onRequestPermissionsResult(8, new String[0], new int[0]); shot(a, "v2-asked");
        http("POST", "/api/set/blue", "{\"on\":true}"); long t0 = System.nanoTime(); until("found", 20, () -> !e.nearby.isEmpty()); System.out.println("found over Bluetooth in " + (System.nanoTime() - t0) / 1_000_000 + " ms"); shot(a, "v3-found");
        e.pair(e.nearby.get(0)); until("number", 10, () -> e.pairing != null && !e.pairing.number.isEmpty()); assertEquals("the same number", e.pairing.number, mac().getJSONArray("asks").getJSONObject(0).getString("num"));
        http("POST", "/api/ask/" + mac().getJSONArray("asks").getJSONObject(0).getString("rid") + "/allow", ""); Thread.sleep(1500);
        byText(d, "The numbers match").performClick(); until("connected", 15, () -> e.via().equals("blue")); until("the Mac says so", 5, () -> mac("via").equals("blue")); shot(a, "v4-on");
        File f = big(new File(Environment.getExternalStorageDirectory(), "note.pdf"), 300_000); e.sendItems(List.of(Item.of(f, ""))); until("sent", 30, () -> !e.rows.isEmpty() && e.ups.isEmpty()); assertArrayEquals(sha(f), sha(new File(W, "in/note.pdf")));
        // Later the two are on the same Wi-Fi, where they have never met.
        P2p.sh("sh /tmp/join-wifi"); t0 = System.nanoTime(); until("on Wi-Fi by itself", 30, () -> e.via().equals("wifi") && mac("via").equals("wifi")); System.out.println("on Wi-Fi in " + (System.nanoTime() - t0) / 1_000_000 + " ms"); assertFalse(e.mac.host.startsWith("127."));
        File g = big(new File(Environment.getExternalStorageDirectory(), "later.pdf"), 3_000_000); e.sendItems(List.of(Item.of(g, ""))); until("sent", 30, () -> e.ups.isEmpty()); assertArrayEquals(sha(g), sha(new File(W, "in/later.pdf"))); shot(a, "v5-wifi");
        } finally { win.destroyForcibly(); P2p.sh("sh /tmp/join-wifi; ip addr flush dev ifb0"); }
    }

    @Test public void slow() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost");
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        Application2.name(); welcomed(); startMac();
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get(); Engine e = Engine.get(a);
        until("found", 15, () -> !e.nearby.isEmpty()); e.pair(e.nearby.get(0));
        until("number", 10, () -> e.pairing != null && !e.pairing.number.isEmpty());
        http("POST", "/api/ask/" + mac().getJSONArray("asks").getJSONObject(0).getString("rid") + "/allow", ""); Thread.sleep(1200);
        byText(a.getWindow().getDecorView(), "The numbers match").performClick(); until("connected", 10, () -> e.on);
        Slow link = new Slow(port, 90_000, 60, 9_000, 9_000); e.mac.port = link.ss.getLocalPort();
        File many = new File(Environment.getExternalStorageDirectory(), "docs"); List<Item> ms = new ArrayList<>(); long size = 0; Random rnd = new Random(3);
        for (int i = 0; i < 40; i++) { File x = big(new File(many, "d" + i + ".pdf"), i == 7 ? 1_500_000 : 5000 + rnd.nextInt(60_000)); size += x.length(); ms.add(Item.of(x, "docs/d" + i + ".pdf")); }
        long t0 = System.nanoTime(); e.sendItems(ms);
        until("sending", 10, () -> !e.ups.isEmpty()); assertTrue("the screen stays on", (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0);
        Thread.sleep(3000); java.lang.reflect.Field lf = Engine.class.getDeclaredField("link"); lf.setAccessible(true); javax.net.ssl.HttpsURLConnection side = (javax.net.ssl.HttpsURLConnection) lf.get(e);
        new Thread(side::disconnect).start(); // the side channel breaks while files go out
        long w0 = System.currentTimeMillis(); while (System.currentTimeMillis() - w0 < 3000) { shadowOf(Looper.getMainLooper()).idle(); assertTrue("still connected on the phone", e.on); assertTrue("still connected on the Mac", mac().getBoolean("phone")); Thread.sleep(100); }
        assertNotSame("the side channel came back", side, lf.get(e)); System.out.println("stayed connected");
        until("sent", 100, () -> e.ups.isEmpty());
        System.out.println(size + " bytes took " + (System.nanoTime() - t0) / 1_000_000_000 + " s, " + link.up + " bytes went out on " + link.conns + " connections");
        for (Item i : ms) assertArrayEquals(sha(i.file), sha(new File(W, "in/" + i.rel)));
        assertTrue("nothing is sent twice", link.up.get() < size * 1.1 + 60_000);
        until("awake no more", 5, () -> (a.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) == 0);
        System.out.println(new String(Files.readAllBytes(new File(W, "hop.log").toPath())).replaceAll("(?s).*(received[^\n]*).*", "$1"));
    }

    /** The phone's side of Wi-Fi Direct: making the network gives this computer the phone's address on it. */
    @Implements(android.net.wifi.p2p.WifiP2pManager.class) public static class P2p {
        static volatile boolean up; static volatile int fails; static volatile String name;
        static String sh(String c) { try { java.lang.Process p = new ProcessBuilder("sh", "-c", c).redirectErrorStream(true).start(); String o = new String(p.getInputStream().readAllBytes()); p.waitFor(); return o; } catch (Exception e) { return e.toString(); } }
        static void later(Runnable r) { new Handler(Looper.getMainLooper()).postDelayed(r, 50); }
        @Implementation protected android.net.wifi.p2p.WifiP2pManager.Channel initialize(Context c, Looper l, android.net.wifi.p2p.WifiP2pManager.ChannelListener x) { return org.robolectric.shadow.api.Shadow.newInstanceOf(android.net.wifi.p2p.WifiP2pManager.Channel.class); }
        @Implementation protected void createGroup(android.net.wifi.p2p.WifiP2pManager.Channel c, android.net.wifi.p2p.WifiP2pConfig f, android.net.wifi.p2p.WifiP2pManager.ActionListener l) {
            if (fails-- > 0) { later(() -> l.onFailure(0)); return; }
            name = f.getNetworkName(); assertTrue(f.getPassphrase().length() >= 12); sh("ip addr add 192.168.49.1/24 dev ifb0"); up = true; later(l::onSuccess);
        }
        @Implementation protected void removeGroup(android.net.wifi.p2p.WifiP2pManager.Channel c, android.net.wifi.p2p.WifiP2pManager.ActionListener l) { up = false; sh("ip addr flush dev ifb0; sleep 1; sh /tmp/join-wifi"); }
        @Implementation protected void requestGroupInfo(android.net.wifi.p2p.WifiP2pManager.Channel c, android.net.wifi.p2p.WifiP2pManager.GroupInfoListener l) {
            android.net.wifi.p2p.WifiP2pGroup g = null;
            if (up) try { g = new android.net.wifi.p2p.WifiP2pGroup(); Class<?> k = g.getClass();
                java.lang.reflect.Field nf = k.getDeclaredField("mNetworkName"); nf.setAccessible(true); nf.set(g, name); k.getMethod("setIsGroupOwner", boolean.class).invoke(g, true); k.getMethod("setFrequency", int.class).invoke(g, 5180);
                if (sh("ip addr show ifb0").contains("192.168.49.17")) k.getMethod("addClient", String.class).invoke(g, "02:00:00:00:00:17"); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            android.net.wifi.p2p.WifiP2pGroup r = g; later(() -> l.onGroupInfoAvailable(r));
        }
    }

    @Test @Config(qualifiers = "+night", shadows = {Env.class, P2p.class}) public void direct() throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost"); ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")));
        P2p.sh("ip addr flush dev ifb0; sh /tmp/join-wifi; tc qdisc del dev lo root");
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        android.app.Application app = RuntimeEnvironment.getApplication(); shadowOf(app.getPackageManager()).setSystemFeature(android.content.pm.PackageManager.FEATURE_WIFI_DIRECT, true);
        ((android.net.wifi.WifiManager) app.getSystemService(Context.WIFI_SERVICE)).setWifiEnabled(true);
        Application2.name(); welcomed(); startMac(); assertEquals(4747, port);
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get(); Engine e = Engine.get(a); View d = a.getWindow().getDecorView();
        until("found", 15, () -> !e.nearby.isEmpty()); e.pair(e.nearby.get(0));
        until("number", 10, () -> e.pairing != null && !e.pairing.number.isEmpty());
        http("POST", "/api/ask/" + mac().getJSONArray("asks").getJSONObject(0).getString("rid") + "/allow", ""); Thread.sleep(1200);
        byText(d, "The numbers match").performClick(); until("connected", 10, () -> e.on);
        shot(a, "d1-offer"); assertFalse(mac().getJSONObject("direct").getBoolean("known"));
        http("POST", "/api/way", "{\"way\":\"direct\"}"); assertTrue("the Mac says what to do", mac().getJSONObject("direct").optString("err").contains("Tap Direct"));
        shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES); e.tellDirect(false);
        until("the Mac knows", 5, () -> e.directKnown()); assertTrue(mac().getJSONObject("direct").getBoolean("known"));

        // Switching while a file is on its way. 5 GHz is refused at first, as on some phones.
        String wifi = e.mac.host; P2p.sh("tc qdisc add dev lo root tbf rate 100mbit burst 256k latency 50ms"); P2p.fails = 1;
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 60_000_000); e.sendItems(List.of(Item.of(f, "")));
        until("moving", 15, () -> !e.rows.isEmpty() && e.rows.get(0).moved > 8_000_000);
        long t0 = System.nanoTime(); way(a, "Direct");
        try { until("direct", 25, e::overDirect); } catch (AssertionError x) { fail("radio " + e.direct.radioOn() + " state " + e.direct.state + " error " + e.direct.error + " joined " + e.direct.joined + " host " + e.mac.host + " on " + e.on + " fails " + P2p.fails + " next " + shadowOf(app).getNextStartedActivity()); } System.out.println("switched in " + (System.nanoTime() - t0) / 1_000_000 + " ms, at " + e.rows.get(0).moved + ", from " + wifi + " to " + e.mac.host);
        until("shown", 5, () -> e.way.equals("direct")); shot(a, "d3-direct"); assertTrue(mac().getJSONObject("direct").getBoolean("on"));
        until("sent", 60, () -> e.ups.isEmpty()); until("landed", 10, () -> new File(W, "in/film.mp4").exists()); assertArrayEquals(sha(f), sha(new File(W, "in/film.mp4")));

        // Back to Wi-Fi, asked for on the Mac.
        t0 = System.nanoTime(); http("POST", "/api/way", "{\"way\":\"wifi\"}"); until("ended", 10, () -> e.direct.state == Direct.OFF); until("back on Wi-Fi", 40, () -> e.on && e.mac.host.equals(wifi));
        System.out.println("back in " + (System.nanoTime() - t0) / 1_000_000 + " ms");

        // No network in common: nobody taps anything, the Mac's window only looks.
        P2p.sh("sh /tmp/leave-wifi"); e.changed(); java.lang.reflect.Field lf = Engine.class.getDeclaredField("link"); lf.setAccessible(true); ((javax.net.ssl.HttpsURLConnection) lf.get(e)).disconnect();
        until("away", 60, () -> !e.on); t0 = System.nanoTime(); until("the phone makes its network", 40, () -> e.direct.state == Direct.UP); shot(a, "d4-waiting");
        long[] n = {0, 0}; until("found without Wi-Fi", 25, () -> { try { if (System.nanoTime() > n[0]) { n[0] = System.nanoTime() + 3_000_000_000L; http("POST", "/api/direct/look", ""); } } catch (Exception x) { throw new RuntimeException(x); } if (System.nanoTime() > n[1]) { n[1] = System.nanoTime() + 5_000_000_000L; System.err.println("on " + e.on + " host " + e.mac.host + " way " + e.way + " via " + e.via() + " state " + e.direct.state + " joined " + e.direct.joined + " mac " + mac("way") + "/" + mac("via") + " " + mac("direct")); } return e.overDirect(); });
        System.out.println("no shared Wi-Fi: connected " + (System.nanoTime() - t0) / 1_000_000 + " ms after losing it");
        File g = big(new File(Environment.getExternalStorageDirectory(), "second.zip"), 30_000_000); e.sendItems(List.of(Item.of(g, ""))); until("sent", 30, () -> e.ups.isEmpty());
        until("landed", 10, () -> new File(W, "in/second.zip").exists()); assertArrayEquals(sha(g), sha(new File(W, "in/second.zip")));

        // Nothing moves any more, so the phone lets the Mac go, and does not start again by itself.
        java.lang.reflect.Field u = Engine.class.getDeclaredField("usedAt"); u.setAccessible(true); Thread.sleep(1500); u.setLong(e, System.nanoTime() - 200_000_000_000L);
        until("ended by itself", 10, () -> e.direct.state == Direct.OFF); until("on Wi-Fi", 40, () -> e.on && e.mac.host.equals(wifi)); assertEquals(Direct.OFF, e.direct.state);
        P2p.sh("tc qdisc del dev lo root");
    }

    @Test public void browser() throws Exception { browse("light"); }
    @Test @Config(qualifiers = "+night") public void browserDark() throws Exception { browse("dark"); }

    void browse(String mode) throws Exception {
        Robolectric.buildContentProvider(Media.class).create("media");
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        Env.all = false;
        ActivityController<BrowseActivity> g = Robolectric.buildActivity(BrowseActivity.class).setup();
        shot(g.get(), "b1-gate-" + mode); g.pause().stop().destroy();
        Env.all = true;
        File dl = Environment.getExternalStoragePublicDirectory("Download"); mimes();
        String[] ns = {"Semester 7 syllabus.pdf", "Hall ticket.pdf", "budget 2026.xlsx", "Lab record final version with corrections and signatures.docx", "song.mp3", "app-release.apk", "notes.txt"};
        for (String n : ns) big(new File(dl, n), 1000 + Math.abs(n.hashCode()) % 30_000_000);
        big(new File(dl, "Project/src/main.c"), 2000); big(new File(dl, "Project/readme.md"), 500); Environment.getExternalStoragePublicDirectory("Documents").mkdirs();
        ActivityController<BrowseActivity> c = Robolectric.buildActivity(BrowseActivity.class).setup();
        BrowseActivity a = c.get(); View d = a.getWindow().getDecorView();
        until("list", 5, () -> all(d).contains("Hall ticket"));
        byText(d, "Hall ticket").performClick(); byText(d, "budget").performClick();
        shot(a, "b2-recent-" + mode);
        byText(d, "Downloads").performClick();
        until("folder", 5, () -> all(d).contains("Project"));
        View row = byText(d, "Project");
        row.performLongClick();
        shot(a, "b3-folder-" + mode);
        byText(d, "Send ").performClick();
        until("done", 5, () -> a.isFinishing());
        List<String> got = new ArrayList<>(); for (Item i : BrowseActivity.chosen) got.add(i.rel + ":" + i.name);
        System.out.println(got);
        assertEquals(4, got.size());
    }

    @Implements(Environment.class) public static class Env extends ShadowEnvironment {
        static boolean all;
        @Implementation protected static boolean isExternalStorageManager() { return all; }
    }

    static void mimes() {
        String[][] m = {{"pdf", "application/pdf"}, {"mp4", "video/mp4"}, {"mkv", "video/x-matroska"}, {"txt", "text/plain"}, {"mp3", "audio/mpeg"}, {"jpg", "image/jpeg"}};
        for (String[] x : m) shadowOf(android.webkit.MimeTypeMap.getSingleton()).addExtensionMimeTypeMapping(x[0], x[1]);
    }

    static class Application2 { static void name() { android.provider.Settings.Global.putString(RuntimeEnvironment.getApplication().getContentResolver(), "device_name", "vivo V2193"); } }
}
