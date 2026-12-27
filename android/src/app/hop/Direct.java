package app.hop;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;

/**
 * A private 5 GHz Wi-Fi that this phone makes for the other device alone, so the two need no network in common.
 * The phone stays on its own Wi-Fi or mobile data meanwhile. To a Mac it looks like any other Wi-Fi. Another phone
 * joins with Join, and keeps its own Wi-Fi too.
 */
final class Direct {
    static final int OFF = 0, STARTING = 1, UP = 2;
    static final String PREFIX = "192.168.49."; // what Android uses for such a network, unless that range is taken

    private final Context ctx;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    final String name, pass;
    volatile int state, mhz;
    volatile boolean joined;
    volatile String error = "";
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel ch;
    private int turn; // tells answers to an earlier start from the current one
    private volatile String port = "", story = "", refused = "";
    private long upAt;
    private boolean met;

    Direct(Context c, SharedPreferences prefs, Runnable changed) {
        ctx = c;
        this.changed = changed;
        if (!prefs.contains("directPass")) {
            String model = Build.MODEL.replaceAll("[^A-Za-z0-9]", "");
            prefs.edit().putString("directName", "DIRECT-Hp-" + model.substring(0, Math.min(12, model.length())) + "-" + random(4))
                    .putString("directPass", random(20)).apply();
        }
        name = prefs.getString("directName", "");
        pass = prefs.getString("directPass", "");
    }

    private static String random(int n) {
        String from = "abcdefghjkmnpqrstuvwxyz23456789"; // nothing that looks like something else
        SecureRandom r = new SecureRandom();
        StringBuilder s = new StringBuilder();
        while (s.length() < n) s.append(from.charAt(r.nextInt(from.length())));
        return s.toString();
    }

    static String permission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    boolean possible() {
        return ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT);
    }

    boolean allowed() {
        return possible() && ctx.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED;
    }

    boolean radioOn() {
        WifiManager w = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
        return w != null && w.isWifiEnabled();
    }

    void start() {
        main.post(() -> {
            if (state != OFF) return;
            if (!radioOn()) {
                fail("Turn on Wi-Fi. You don’t need to join a network.");
                return;
            }
            state = STARTING;
            error = refused = "";
            int t = ++turn;
            changed.run();
            try {
                if (p2p == null) p2p = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
                if (ch == null) ch = p2p.initialize(ctx, Looper.getMainLooper(), () -> {
                    ch = null;
                    lost();
                });
                p2p.requestGroupInfo(ch, g -> {
                    if (t != turn) return;
                    if (ours(g)) up(g); // still there from before Hop was restarted
                    else make(t, beside(), 0);
                });
            } catch (RuntimeException e) {
                Log.w("Hop", e);
                fail("This phone could not start a direct link.");
            }
        });
    }

    /**
     * The channel of the Wi-Fi this phone is on, if that is 5 GHz. On two channels at once the phone would be away from
     * each half of the time, and the Mac then hardly sees this network. Otherwise any 5 GHz channel. Leaves out channels
     * that are shared with radar, as phones may not start a network there.
     */
    private int beside() {
        int mhz = Net.mhz(ctx);
        return free(mhz) ? mhz : WifiP2pConfig.GROUP_OWNER_BAND_5GHZ;
    }

    /** A 5 GHz channel on which a phone may start a network. */
    static boolean free(int mhz) {
        return mhz >= 5180 && mhz <= 5240 || mhz >= 5745 && mhz <= 5825;
    }

    /** Where is a band, or a channel in MHz. */
    private void make(int t, int where, int again) {
        if (t != turn || ch == null) return;
        WifiP2pConfig.Builder c = new WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(pass);
        if (where > 1000) c.setGroupOperatingFrequency(where);
        else c.setGroupOperatingBand(where);
        try {
            p2p.createGroup(ch, c.build(), new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    await(t, where, 0);
                }
                @Override public void onFailure(int why) {
                    Log.i("Hop", "direct: " + where + " refused, " + why);
                    refused += (where > 1000 ? where + " MHz" : "band " + where) + " refused with " + why + ", ";
                    if (why == WifiP2pManager.BUSY && again < 3) main.postDelayed(() -> make(t, where, again + 1), 1200);
                    else next(t, where);
                }
            });
        } catch (RuntimeException e) { // the permission was taken away, or the phone lacks this
            Log.w("Hop", e);
            fail("This phone did not allow a direct link.");
        }
    }

    /** Some phones cannot use 5 GHz for this, for example while they are on a 2.4 GHz Wi-Fi. */
    private void next(int t, int band) {
        if (t != turn) return;
        if (band == WifiP2pConfig.GROUP_OWNER_BAND_AUTO) fail("This phone could not start a direct link. Turn Wi-Fi off and on, then try again.");
        else make(t, band > 1000 ? WifiP2pConfig.GROUP_OWNER_BAND_5GHZ : WifiP2pConfig.GROUP_OWNER_BAND_AUTO, 0);
    }

    private void await(int t, int band, int n) {
        if (t != turn || ch == null) return;
        p2p.requestGroupInfo(ch, g -> {
            if (t != turn) return;
            if (ours(g)) up(g);
            else if (n < 12) main.postDelayed(() -> await(t, band, n + 1), 500);
            else next(t, band);
        });
    }

    private boolean ours(WifiP2pGroup g) {
        return g != null && g.isGroupOwner() && name.equals(g.getNetworkName());
    }

    private void up(WifiP2pGroup g) {
        state = UP;
        mhz = g.getFrequency();
        joined = met = !g.getClientList().isEmpty();
        port = g.getInterface() == null ? "" : g.getInterface();
        upAt = System.nanoTime();
        Log.i("Hop", "direct: up on " + mhz + " MHz");
        changed.run();
    }

    /** Sees whether the Mac has joined, and whether the network is still there. */
    void look() {
        main.post(() -> {
            if (state != UP || ch == null) return;
            int t = turn;
            try {
                p2p.requestGroupInfo(ch, g -> {
                    if (t != turn || state != UP) return;
                    if (!ours(g)) {
                        lost();
                        return;
                    }
                    boolean j = !g.getClientList().isEmpty();
                    mhz = g.getFrequency();
                    if (j != joined) {
                        joined = j;
                        met |= j;
                        changed.run();
                    }
                });
            } catch (RuntimeException e) {
                lost();
            }
        });
    }

    void stop() {
        main.post(() -> {
            error = "";
            if (state == OFF) return;
            if (ch != null) p2p.removeGroup(ch, null);
            lost();
        });
    }

    /** What happened last, for the connection check on the Mac. */
    String story() {
        return state == UP ? told() : story;
    }

    private String told() {
        return refused + "up on " + mhz + " MHz for " + (System.nanoTime() - upAt) / 1_000_000_000L + " s, " + (met ? "the Mac joined" : "nobody joined");
    }

    /** Whether that address is on this phone's own network. */
    boolean leadsTo(String host) {
        if (state != UP) return false;
        if (host.startsWith(PREFIX)) return true;
        try {
            NetworkInterface i = port.isEmpty() ? null : NetworkInterface.getByName(port);
            if (i == null) return false;
            byte[] ip = InetAddress.getByName(host).getAddress(); // always numbers, so nothing is looked up
            for (InterfaceAddress a : i.getInterfaceAddresses()) if (Net.inside(ip, a.getAddress(), a.getNetworkPrefixLength())) return true;
        } catch (IOException e) {
            // it has just gone
        }
        return false;
    }

    private void lost() {
        if (state == UP) story = told();
        turn++;
        state = OFF;
        joined = false;
        changed.run();
    }

    private void fail(String why) {
        error = why;
        story = refused + why;
        lost();
    }
}
