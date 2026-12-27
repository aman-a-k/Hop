package app.hop;

import static app.hop.AppTest.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.wifi.p2p.*;
import android.os.*;
import android.view.View;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;

/**
 * Two phones, each a process in a network of its own (duo.sh). They have a Wi-Fi in common on eth0 when the test wants
 * one, a stand-in for Bluetooth on dummy9, and one for Wi-Fi Direct on p2p0. The other phone runs "friend".
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w393dp-h873dp-xhdpi", shadows = {AppTest.Env.class, DuoTest.P2p.class})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DuoTest {
    static final File DUO = new File(System.getProperty("duo", "/tmp/duo"));
    static final boolean FIRST = "a".equals(System.getProperty("side"));
    static final String RADIO = FIRST ? "10.99.0.2" : "10.99.0.1";

    static String sh(String c) { return AppTest.P2p.sh(c); }
    static boolean flag(String n) { return new File(DUO, n).exists(); }
    static void flag(String n, String text) throws IOException { Files.write(DUO.toPath().resolve(n + ".tmp"), text.getBytes()); Files.move(DUO.toPath().resolve(n + ".tmp"), DUO.toPath().resolve(n), StandardCopyOption.REPLACE_EXISTING); }
    static String read(String n) { try { return new String(Files.readAllBytes(DUO.toPath().resolve(n))); } catch (IOException e) { return ""; } }

    /** Wi-Fi Direct: one side makes a network on p2p0, the other joins it when name and password are right. */
    @Implements(WifiP2pManager.class) public static class P2p {
        static volatile boolean owner; static volatile String name; static int refuse;
        static void later(int ms, Runnable r) { new Handler(Looper.getMainLooper()).postDelayed(r, ms); }
        @Implementation protected WifiP2pManager.Channel initialize(Context c, Looper l, WifiP2pManager.ChannelListener x) { return org.robolectric.shadow.api.Shadow.newInstanceOf(WifiP2pManager.Channel.class); }
        @Implementation protected void createGroup(WifiP2pManager.Channel c, WifiP2pConfig f, WifiP2pManager.ActionListener l) {
            name = f.getNetworkName(); sh("ip addr add 192.168.49.1/24 brd + dev p2p0"); owner = true;
            try { flag("group", f.getNetworkName() + ":" + f.getPassphrase()); } catch (IOException e) { throw new RuntimeException(e); }
            later(50, l::onSuccess);
        }
        @Implementation protected void connect(WifiP2pManager.Channel c, WifiP2pConfig f, WifiP2pManager.ActionListener l) {
            if (refuse-- > 0) { later(50, () -> l.onFailure(2)); return; }
            boolean right = read("group").equals(f.getNetworkName() + ":" + f.getPassphrase()); later(50, l::onSuccess);
            if (right) new Thread(() -> { try { Thread.sleep(1500); sh("ip addr add 192.168.49.17/24 brd + dev p2p0"); flag("joined", "x"); while (flag("group") && flag("joined")) Thread.sleep(200); sh("ip addr flush dev p2p0"); new File(DUO, "joined").delete(); } catch (Exception e) { e.printStackTrace(); } }).start();
        }
        @Implementation protected void cancelConnect(WifiP2pManager.Channel c, WifiP2pManager.ActionListener l) {}
        @Implementation protected void removeGroup(WifiP2pManager.Channel c, WifiP2pManager.ActionListener l) { if (owner) { owner = false; new File(DUO, "group").delete(); sh("ip addr flush dev p2p0"); } new File(DUO, "joined").delete(); }
        @Implementation protected void requestConnectionInfo(WifiP2pManager.Channel c, WifiP2pManager.ConnectionInfoListener l) {
            WifiP2pInfo i = new WifiP2pInfo(); i.groupFormed = !Join.address().isEmpty(); i.isGroupOwner = owner;
            try { i.groupOwnerAddress = InetAddress.getByName("192.168.49.1"); } catch (IOException e) { throw new RuntimeException(e); }
            later(20, () -> l.onConnectionInfoAvailable(i));
        }
        @Implementation protected void requestGroupInfo(WifiP2pManager.Channel c, WifiP2pManager.GroupInfoListener l) {
            WifiP2pGroup g = null;
            if (owner) try { g = new WifiP2pGroup(); Class<?> k = g.getClass(); java.lang.reflect.Field nf = k.getDeclaredField("mNetworkName"); nf.setAccessible(true); nf.set(g, name);
                k.getMethod("setIsGroupOwner", boolean.class).invoke(g, true); k.getMethod("setFrequency", int.class).invoke(g, flag("otherchannel") ? 5745 : 5180);
                if (flag("joined")) k.getMethod("addClient", String.class).invoke(g, "02:00:00:00:00:17"); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            WifiP2pGroup r = g; later(20, () -> l.onGroupInfoAvailable(r));
        }
    }

    /** Bluetooth: what a phone announces can be read from port 7001 of the other one, and a channel opened on port 7000. */
    static final class Sky implements app.hop.Air.Radio {
        final Blue blue; app.hop.Air air; volatile boolean looking; final List<Socket> open = new java.util.concurrent.CopyOnWriteArrayList<>();
        Sky(Engine e) throws IOException {
            blue = e.blue; air = e.air; ServerSocket door = new ServerSocket(7000), sign = new ServerSocket(7001);
            go(() -> { while (true) { Socket s = door.accept(); if (field("server") == null) { s.close(); continue; } open.add(s); go(() -> blue.carry(new Slow(s.getInputStream()), new SlowOut(s.getOutputStream()), s, false)); } });
            go(() -> { while (true) { Socket s = sign.accept(); if (field("voice") != null) { byte[] b = java.nio.ByteBuffer.allocate(9).putShort((short) 128).put((byte) (((Boolean) field("ask") ? 1 : 0) | ((Boolean) field("looks") ? 2 : 0))).put((byte[]) field("says")).put((byte[]) field("me")).array(); s.getOutputStream().write(b); } s.close(); } });
            go(() -> { while (true) { Thread.sleep(300); if (!looking) continue; try (Socket s = new Socket()) { s.connect(new InetSocketAddress(RADIO, 7001), 1000); byte[] b = s.getInputStream().readAllBytes(); if (b.length > 0) air.heard("far", b); } catch (IOException x) { } } });
        }
        Object field(String n) { try { java.lang.reflect.Field f = Blue.class.getDeclaredField(n); f.setAccessible(true); return f.get(blue); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); } }
        interface Work { void run() throws Exception; }
        static void go(Work w) { Thread t = new Thread(() -> { try { w.run(); } catch (Exception e) { e.printStackTrace(); } }); t.setDaemon(true); t.start(); }
        public void look(boolean yes, boolean fast) { looking = yes; }
        public Blue.Line open(app.hop.Air.Seen s) throws IOException { Socket c = new Socket(); c.connect(new InetSocketAddress(RADIO, 7000), 3000); open.add(c); return blue.carry(new Slow(c.getInputStream()), new SlowOut(c.getOutputStream()), c, true); }
        void cut() throws IOException { for (Socket s : open) s.close(); open.clear(); }
    }
    /** About as fast as Bluetooth. */
    static class Slow extends FilterInputStream { Slow(InputStream i) { super(i); } public int read(byte[] b, int o, int n) throws IOException { int k = super.read(b, o, Math.min(n, 4096)); nap(k); return k; } }
    static class SlowOut extends FilterOutputStream { SlowOut(OutputStream o) { super(o); } public void write(byte[] b, int o, int n) throws IOException { out.write(b, o, n); nap(n); } }
    static void nap(int bytes) { try { Thread.sleep(Math.max(0, bytes / 150)); } catch (InterruptedException e) { } }

    ActivityController<MainActivity> c; MainActivity a; Engine e; View d; Sky sky;

    void phone(String name, boolean radio, boolean welcome) throws Exception {
        System.clearProperty("https.proxyHost"); System.clearProperty("http.proxyHost"); ShadowLog.stream = new PrintStream(new FileOutputStream(new File(W, "android.log")), true); ShadowLog.setTimeSupplier(() -> new java.text.SimpleDateFormat("mm:ss.SSS ").format(new Date()));
        Robolectric.buildContentProvider(Media.class).create("media"); ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        ShadowStatFs.registerStats(Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25); mimes();
        android.app.Application app = RuntimeEnvironment.getApplication();
        for (String f : new String[]{PackageManager.FEATURE_WIFI_DIRECT, PackageManager.FEATURE_BLUETOOTH_LE}) shadowOf(app.getPackageManager()).setSystemFeature(f, true);
        ((android.net.wifi.WifiManager) app.getSystemService(Context.WIFI_SERVICE)).setWifiEnabled(true); shadowOf(android.bluetooth.BluetoothAdapter.getDefaultAdapter()).setEnabled(radio);
        shadowOf((android.net.ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE)).clearAllNetworks(); Engine.PATIENCE = 12;
        android.provider.Settings.Global.putString(app.getContentResolver(), "device_name", name);
        if (!welcome) { shadowOf(app).grantPermissions(Blue.permissions()); shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES, android.Manifest.permission.POST_NOTIFICATIONS); }
        c = Robolectric.buildActivity(MainActivity.class); e = Engine.get(app); sky = new Sky(e); e.air.radio = sky; c.setup(); a = c.get(); d = a.getWindow().getDecorView();
    }

    /** The other phone: says yes to whoever asks, and does what the test tells it through files. */
    @Test public void friend() throws Exception {
        phone("Asha’s Pixel", !flag("noradio"), false); flag("ready", "x");
        boolean shown = false, off = false, sent = false; String had = "";
        while (!flag("stop")) {
            shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20);
            Server.Ask q = e.server.asking();
            if (q != null && !shown && ShadowDialog.getLatestDialog() != null) { shown = true; flag("number", q.number); android.app.Dialog w = ShadowDialog.getLatestDialog(); shot(w.getWindow().getDecorView(), "p-ask", 786, 1000); }
            if (shown && q != null && flag("allow")) { new File(DUO, "allow").delete(); exactly(ShadowDialog.getLatestDialog().getWindow().getDecorView(), "Allow").performClick(); }
            if (flag("askfirst") && !off) { off = true; e.auto(false); }
            if (flag("yes")) { new File(DUO, "yes").delete(); shot(a, "p-offer"); byText(d, "Save").performClick(); }
            if (flag("send") && !sent && e.on) { sent = true; File f = big(new File(Environment.getExternalStorageDirectory(), "answer.pdf"), 900_000); e.sendItems(List.of(Item.of(f, ""))); }
            if (flag("band")) { new File(DUO, "band").delete(); band(a); }
            if (flag("cut")) { new File(DUO, "cut").delete(); sky.cut(); }
            if (flag("snap")) { new File(DUO, "snap").delete(); shot(a, "p-friend"); }
            StringBuilder s = new StringBuilder(); s.append("on=").append(e.on).append(" via=").append(e.via()).append(" peer=").append(e.mac == null ? "" : e.mac.name).append('\n');
            for (Row r : e.rows) s.append(r.label).append(' ').append(r.state).append(' ').append(r.moved).append(' ').append(r.text).append(' ').append(r.from).append('\n');
            for (long id : Media.vals.keySet()) if (Integer.valueOf(0).equals(Media.vals.get(id).getAsInteger("is_pending"))) s.append("file ").append(Media.vals.get(id).getAsString("relative_path")).append('|').append(Media.vals.get(id).getAsString("_display_name")).append('|').append(Media.files.get(id).length()).append('|').append(had.contains("|" + id + ";") ? "" : Net.hex(sha(Media.files.get(id)))).append('\n');
            String now = s.toString(); if (!now.equals(had)) flag("state", had = now);
        }
    }
    static View exactly(View v, String t) {
        if (v instanceof android.widget.TextView) return ((android.widget.TextView) v).getText().toString().equals(t) ? v : null;
        if (v instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) v).getChildCount(); i++) { View x = exactly(((android.view.ViewGroup) v).getChildAt(i), t); if (x != null) return x; }
        return null;
    }
    static String state() { return read("state"); }

    void meet() throws Exception {
        until("seen", 20, () -> e.nearby.stream().anyMatch(m -> m.name.equals("Asha’s Pixel"))); shot(a, "p1-found");
        byText(d, "Asha’s Pixel").performClick(); until("number", 20, () -> e.pairing != null && !e.pairing.number.isEmpty()); until("asked there", 10, () -> !read("number").isEmpty());
        assertEquals("the same number on both", e.pairing.number, read("number")); shot(a, "p2-number"); flag("allow", "x"); byText(d, "The numbers match").performClick();
        until("connected", 20, () -> e.on); until("the other way round too", 15, () -> state().startsWith("on=true") && state().contains("peer=Ravi’s vivo"));
    }
    static String line(File f, String dir) throws Exception { return "file " + dir + "|" + f.getName() + "|" + f.length() + "|" + Net.hex(sha(f)); }

    /** Both on one Wi-Fi: found, let in once, files, folders and texts both ways, and a yes when the other wants to be asked. */
    @Test public void wifi() throws Exception {
        phone("Ravi’s vivo", false, false); until("friend", 60, () -> flag("ready")); shot(a, "p0-alone");
        long t0 = System.nanoTime(); meet(); assertEquals("wifi", e.via()); shot(a, "p3-home");
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 300_000_000); t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, "")));
        until("sent", 60, () -> e.ups.isEmpty()); System.out.printf("300 MB to the other phone at %.0f MB/s%n", 300e9 / (System.nanoTime() - t0));
        String want = line(f, "Download/Hop/"); until("whole", 20, () -> state().contains(want)); shot(a, "p4-sent");
        List<Item> many = new ArrayList<>(); for (int i = 0; i < 300; i++) many.add(Item.of(big(new File(Environment.getExternalStorageDirectory(), "trip/day" + i % 3 + "/p" + i + ".jpg"), 20_000 + i), "trip/day" + i % 3 + "/p" + i + ".jpg"));
        t0 = System.nanoTime(); e.sendItems(many); until("folder", 60, () -> e.ups.isEmpty()); System.out.printf("300 small files in %.1f s%n", (System.nanoTime() - t0) / 1e9);
        String last = line(many.get(299).file, "Download/Hop/trip/day2/"); until("last one", 20, () -> state().contains(last)); until("all of them", 10, () -> state().lines().filter(l -> l.contains("Hop/trip/")).count() == 300);
        e.sendText("https://example.com/hello"); until("text", 10, () -> state().contains("https://example.com/hello done 0 true Ravi’s vivo"));
        flag("send", "x"); until("comes back", 30, () -> e.rows.stream().anyMatch(r -> r.here && r.label.equals("answer.pdf") && r.state.equals("done"))); shot(a, "p5-back");
        assertTrue(e.canOpen(e.rows.stream().filter(r -> r.here).findFirst().get()));
        // The other person wants to be asked first.
        flag("askfirst", "x"); Thread.sleep(1500); File g = big(new File(Environment.getExternalStorageDirectory(), "secret.pdf"), 3_000_000); e.sendItems(List.of(Item.of(g, "")));
        until("waits", 10, () -> !e.ups.isEmpty() && e.ups.get(0).asking); until("shown there", 5, () -> state().contains("secret.pdf offered")); shot(a, "p6-waits"); Thread.sleep(1500); assertFalse(e.ups.isEmpty()); flag("yes", "x");
        until("sent after a yes", 20, () -> e.ups.isEmpty()); String s = line(g, "Download/Hop/"); until("there", 10, () -> state().contains(s));
        // Cancelled in the middle, nothing stays behind.
        sh("tc qdisc add dev eth0 root tbf rate 300mbit burst 256k latency 50ms");
        File h = big(new File(Environment.getExternalStorageDirectory(), "never.mp4"), 200_000_000); e.sendItems(List.of(Item.of(h, ""))); until("offered", 10, () -> state().contains("never.mp4 offered")); flag("yes", "x");
        until("on its way", 20, () -> e.rows.stream().anyMatch(r -> r.label.equals("never.mp4") && r.moved > 5_000_000)); e.cancel(e.ups.get(0)); until("stopped there", 10, () -> state().contains("never.mp4 cancelled")); assertFalse(state().contains("|never.mp4|"));
    }

    /** No network in common: they find each other over Bluetooth, start there, and move to a private Wi-Fi by themselves. */
    @Test public void apart() throws Exception {
        phone("Ravi’s vivo", true, true); until("friend", 60, () -> flag("ready")); shot(a, "q0-welcome"); assertTrue(says(d, "Send to anything nearby"));
        android.app.Application app = RuntimeEnvironment.getApplication(); byText(d, "Continue").performClick(); shadowOf(app).grantPermissions(Blue.permissions()); shadowOf(app).grantPermissions(android.Manifest.permission.NEARBY_WIFI_DEVICES, android.Manifest.permission.POST_NOTIFICATIONS); a.onRequestPermissionsResult(8, new String[0], new int[0]);
        long t0 = System.nanoTime(); until("seen", 20, () -> !e.nearby.isEmpty()); System.out.println("found in " + (System.nanoTime() - t0) / 1_000_000 + " ms"); meet(); assertEquals("blue", e.via()); shot(a, "q1-blue");
        e.sendText("over the air"); until("text", 10, () -> state().contains("over the air done"));
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 400_000_000); t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, ""))); long s0 = t0;
        until("moving over Bluetooth", 15, () -> e.rows.stream().anyMatch(r -> r.label.equals("film.mp4") && r.moved > 100_000)); shot(a, "q2-slow"); System.out.println("first bytes after " + (System.nanoTime() - s0) / 1_000_000 + " ms");
        until("private Wi-Fi", 40, () -> e.via().equals("direct")); System.out.println("on the private Wi-Fi after " + (System.nanoTime() - s0) / 1_000_000 + " ms"); shot(a, "q3-fast"); flag("snap", "x");
        until("sent", 60, () -> e.ups.isEmpty()); System.out.printf("400 MB in %.1f s%n", (System.nanoTime() - t0) / 1e9); String want = line(f, "Download/Hop/"); until("whole", 20, () -> state().contains(want));
        // The other way, over the same network.
        flag("send", "x"); until("comes back", 40, () -> e.rows.stream().anyMatch(r -> r.here && r.label.equals("answer.pdf") && r.state.equals("done"))); shot(a, "q4-both");
        // Nothing moves any more: the private Wi-Fi ends, Bluetooth goes on without a break.
        t0 = System.nanoTime(); until("back on Bluetooth", 100, () -> e.via().equals("blue")); System.out.println("left the private Wi-Fi after " + (System.nanoTime() - t0) / 1_000_000_000 + " s"); until("it is gone there too", 120, () -> !flag("group"));
        // The channel breaks, for example because someone walked away.
Blue.Line old = e.blue.lines.get(0); flag("cut", "x"); t0 = System.nanoTime(); until("connected again", 40, () -> e.on && !e.blue.lines.isEmpty() && e.blue.lines.get(0) != old && e.via().equals("blue")); System.out.println("back after " + (System.nanoTime() - t0) / 1_000_000 + " ms"); assertEquals("blue", e.via());
        e.sendText("still here"); until("text", 10, () -> state().contains("still here done"));
    }

    /** This phone cannot join the other one's network, so the two change roles. */
    @Test public void turns() throws Exception {
        phone("Ravi’s vivo", true, false); until("friend", 60, () -> flag("ready")); meet(); P2p.refuse = 99;
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 200_000_000); long t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, "")));
        until("private Wi-Fi", 80, () -> e.via().equals("direct")); System.out.println("on the private Wi-Fi after " + (System.nanoTime() - t0) / 1_000_000 + " ms"); String want = line(f, "Download/Hop/"); until("whole", 40, () -> state().contains(want)); assertTrue(P2p.owner);
    }

    /** They share a Wi-Fi, but it is a slow one. */
    @Test public void wifiSlow() throws Exception {
        phone("Ravi’s vivo", false, false); until("friend", 60, () -> flag("ready")); meet(); assertEquals("wifi", e.via()); String wifi = e.mac.host;
        shadowOf(((android.net.wifi.WifiManager) a.getSystemService(Context.WIFI_SERVICE)).getConnectionInfo()).setFrequency(2437); assertTrue(e.slowWifi()); e.changed(); shot(a, "r1-slow"); sh("tc qdisc add dev eth0 root tbf rate 40mbit burst 64k latency 50ms");
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 200_000_000); long t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, "")));
        until("private Wi-Fi", 30, () -> e.via().equals("direct")); System.out.println("on the private Wi-Fi after " + (System.nanoTime() - t0) / 1_000_000 + " ms"); String want = line(f, "Download/Hop/"); until("whole", 40, () -> state().contains(want)); System.out.printf("200 MB in %.1f s%n", (System.nanoTime() - t0) / 1e9);
        until("back on the Wi-Fi", 60, () -> e.on && e.via().equals("wifi") && e.mac.host.equals(wifi)); e.sendText("hello again"); until("text", 10, () -> state().contains("hello again done"));
    }

    void routed(String p2p, String... flags) throws Exception {
        for (String x : flags) flag(x, "x");
        phone("Ravi’s vivo", false, false); until("friend", 60, () -> flag("ready")); band(a); flag("band", "x"); until("band", 10, () -> !flag("band")); meet(); assertEquals("wifi", e.via()); String wifi = e.mac.host;
        sh("tc qdisc add dev eth0 root tbf rate 240mbit burst 256k latency 30ms; tc qdisc add dev p2p0 root tbf rate " + p2p + " burst 256k latency 30ms"); until("told", 10, () -> { try { return ((Integer) get(e, "theirMhz")) == 5180; } catch (Exception x) { return false; } });
        File f = big(new File(Environment.getExternalStorageDirectory(), "film.mp4"), 700_000_000); String want = line(f, "Download/Hop/"); long t0 = System.nanoTime(); e.sendItems(List.of(Item.of(f, "")));
        boolean direct = false; while (!e.ups.isEmpty()) { shadowOf(Looper.getMainLooper()).idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS); Thread.sleep(20); if (!direct && e.via().equals("direct")) { direct = true; System.out.println("without the router after " + (System.nanoTime() - t0) / 1_000_000 + " ms"); } }
        double s = (System.nanoTime() - t0) / 1e9; System.out.printf("700 MB in %.1f s, %.0f MB/s, ends over %s%n", s, 700 / s, e.via()); until("whole", 20, () -> state().contains(want)); used = direct; seconds = s;
        until("back on the Wi-Fi", 60, () -> e.on && e.via().equals("wifi") && e.mac.host.equals(wifi)); e.sendText("hello again"); until("text", 10, () -> state().contains("hello again done"));
    }
    boolean used; double seconds;
    static Object get(Object o, String n) throws Exception { java.lang.reflect.Field f = o.getClass().getDeclaredField(n); f.setAccessible(true); return f.get(o); }
    static void band(Context c) { shadowOf(((android.net.wifi.WifiManager) c.getSystemService(Context.WIFI_SERVICE)).getConnectionInfo()).setFrequency(5180); }

    /** On one fast Wi-Fi: a network of their own spares the air one of the two trips, so a big film goes that way. */
    @Test public void wifiRouted() throws Exception { routed("480mbit"); assertTrue(used); assertTrue(seconds < 21); }
    /** That network turns out slower, so it goes back to the Wi-Fi. */
    @Test public void wifiWorse() throws Exception { routed("120mbit"); assertTrue(used); assertTrue(seconds < 40); }
    /** The other phone can only make it on another channel, so nothing changes. */
    @Test public void wifiChannel() throws Exception { routed("480mbit", "otherchannel"); assertFalse(used); }

    /** Bluetooth breaks again and again. */
    @Test public void breaks() throws Exception {
        phone("Ravi’s vivo", true, false); until("friend", 60, () -> flag("ready")); meet(); StringBuilder took = new StringBuilder(); long worst = 0;
        for (int i = 0; i < 12; i++) {
            Thread.sleep(300 * i); Blue.Line old = e.blue.lines.get(0); long t0 = System.nanoTime(); flag("cut", "x"); String t = "note " + i;
            until("a new channel", 60, () -> !e.blue.lines.isEmpty() && e.blue.lines.get(0) != old); e.sendText(t); until("text", 60, () -> state().contains(t + " done")); long ms = (System.nanoTime() - t0) / 1_000_000; worst = Math.max(worst, ms); took.append(ms).append(' ');
        }
        System.out.println("a text arrived after a break in ms: " + took); assertTrue(worst < 12000);
    }
}
