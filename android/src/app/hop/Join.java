package app.hop;

import android.content.Context;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;

/**
 * Joins the private Wi-Fi that another phone has made. Name and password came over the encrypted link, so Android has
 * nothing to ask, and this phone stays on its own Wi-Fi or mobile data as well.
 */
final class Join {
    interface Done {
        /** The address of the other phone, or null with a reason. */
        void done(String host, String why);
    }

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiP2pManager p2p;
    private WifiP2pManager.Channel ch;
    private int turn;
    volatile String host = "", story = "";
    private String net = "";

    Join(Context c) {
        ctx = c;
    }

    void start(String name, String pass, Done d) {
        main.post(() -> {
            int t = ++turn;
            host = "";
            try {
                if (p2p == null) p2p = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
                if (ch == null) ch = p2p.initialize(ctx, Looper.getMainLooper(), () -> {
                    ch = null;
                    host = "";
                });
                net = name;
                attempt(t, new WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(pass).build(), 0, System.nanoTime(), d);
            } catch (RuntimeException e) {
                Log.w("Hop", e);
                end(t, d, "This phone did not allow a direct link.");
            }
        });
    }

    private void end(int t, Done d, String why) {
        if (t != turn) return;
        turn++;
        story = why;
        Log.i("Hop", "join: " + why);
        d.done(null, why);
    }

    private void attempt(int t, WifiP2pConfig c, int again, long begun, Done d) {
        if (t != turn || ch == null) return;
        try {
            p2p.connect(ch, c, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() {
                    await(t, c, again, 0, begun, d);
                }
                @Override public void onFailure(int why) {
                    String w = "connecting was refused with " + why;
                    if (again < 5) retry(t, c, again, begun, d, w);
                    else end(t, d, w); // the other phone can try it the other way round
                }
            });
        } catch (RuntimeException e) {
            Log.w("Hop", e);
            end(t, d, "This phone did not allow a direct link.");
        }
    }

    private void retry(int t, WifiP2pConfig c, int again, long begun, Done d, String why) {
        if (t != turn || ch == null) return;
        if (System.nanoTime() - begun > 25_000_000_000L) {
            end(t, d, why);
            return;
        }
        Log.i("Hop", "join: " + why + ", trying again");
        p2p.cancelConnect(ch, null);
        main.postDelayed(() -> attempt(t, c, again + 1, begun, d), 1200);
    }

    private void await(int t, WifiP2pConfig c, int again, int n, long begun, Done d) {
        if (t != turn || ch == null) return;
        p2p.requestConnectionInfo(ch, i -> {
            if (t != turn) return;
            if (i != null && i.groupFormed && !i.isGroupOwner && i.groupOwnerAddress != null && !address().isEmpty()) {
                host = i.groupOwnerAddress.getHostAddress();
                story = "joined after " + (System.nanoTime() - begun) / 1_000_000_000L + " s";
                d.done(host, "");
            } else if (n < 24) main.postDelayed(() -> await(t, c, again, n + 1, begun, d), 400);
            else retry(t, c, again, begun, d, "the other phone did not let this one in");
        });
    }

    /** This phone's own address there, which comes a moment after it is let in. */
    static String address() {
        for (java.net.InterfaceAddress a : Net.local()) if (a.getAddress().getHostAddress().startsWith(Direct.PREFIX)) return a.getAddress().getHostAddress();
        return "";
    }

    boolean leadsTo(String to) {
        String h = host;
        if (h.isEmpty()) return false;
        if (to.equals(h)) return true;
        try {
            return Net.inside(InetAddress.getByName(to).getAddress(), InetAddress.getByName(h), 24);
        } catch (IOException e) {
            return false;
        }
    }

    void stop() {
        main.post(() -> {
            turn++;
            boolean was = !host.isEmpty() || !net.isEmpty();
            host = net = "";
            if (was && ch != null) {
                try {
                    p2p.cancelConnect(ch, null);
                    p2p.removeGroup(ch, null);
                } catch (RuntimeException e) {
                    Log.i("Hop", "join: " + e);
                }
            }
        });
    }
}
