package app.hop;

import android.content.Context;
import android.net.Network;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Looks for Macs and phones that run Hop: Bonjour, plus a short question to every device nearby for networks that drop Bonjour. */
final class Finder {
    interface Seen {
        void found(Mac m);
    }

    static final int PORT = 4747;
    private final Context ctx;
    private final Seen seen;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Set<String> tried = new HashSet<>();
    private final List<DatagramSocket> sockets = new ArrayList<>();
    private final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
    private boolean resolving;
    private volatile boolean stopped;
    private NsdManager nsd;
    private NsdManager.DiscoveryListener listener;

    Finder(Context c, Seen s) {
        ctx = c;
        seen = s;
    }

    void start() {
        bonjour();
        pool.execute(this::ask);
    }

    void stop() {
        stopped = true;
        try {
            if (listener != null) nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // it never started
        }
        synchronized (sockets) {
            for (DatagramSocket s : sockets) s.close();
        }
        pool.shutdownNow();
    }

    /** Asks the address who it is, which also proves that this phone can reach it. */
    private void check(String host, int port) {
        synchronized (tried) {
            if (stopped || !tried.add(host + ":" + port)) return;
        }
        try {
            pool.execute(() -> {
                try {
                    Mac m = who(ctx, host, port);
                    if (!stopped) seen.found(m);
                } catch (IOException e) {
                    synchronized (tried) {
                        tried.remove(host + ":" + port);
                    }
                }
            });
        } catch (RuntimeException ignored) {
            // stopped just now
        }
    }

    static Mac who(Context ctx, String host, int port) throws IOException {
        Mac m = new Mac();
        m.host = host;
        m.port = port;
        Net n = new Net(ctx, m);
        Net.Reply r = n.call("GET", "/api/who", null);
        if (r.code != 200) throw new IOException("not Hop");
        JSONObject o = r.json();
        m.id = o.optString("id");
        m.name = o.optString("name");
        m.fp = n.seen();
        m.invite = o.optBoolean("invite");
        m.phone = "phone".equals(o.optString("kind"));
        if (m.id.isEmpty()) throw new IOException("not Hop");
        return m;
    }

    private void ask() {
        byte[] q = "HOP?".getBytes(StandardCharsets.US_ASCII);
        listen(null);
        for (Network n : safeWifi()) listen(n);
        for (int round = 0; !stopped; round++) {
            List<InetAddress> to = new ArrayList<>();
            for (InterfaceAddress a : Net.local()) {
                if (a.getBroadcast() != null) to.add(a.getBroadcast());
                // On the phone's own hotspot, where broadcasts often go nowhere, ask each possible guest.
                if (round % 3 == 0 && a.getNetworkPrefixLength() >= 24 && ownHotspot(a)) to.addAll(neighbours(a));
            }
            synchronized (sockets) {
                for (DatagramSocket s : sockets)
                    for (InetAddress a : to) {
                        try {
                            s.send(new DatagramPacket(q, q.length, a, PORT));
                        } catch (IOException | RuntimeException ignored) {
                            // that route is closed, others may work
                        }
                    }
            }
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private List<Network> safeWifi() {
        try {
            return Net.wifi(ctx);
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
    }

    private boolean ownHotspot(InterfaceAddress a) {
        try {
            for (Network n : Net.wifi(ctx)) {
                android.net.LinkProperties p = Net.manager(ctx).getLinkProperties(n);
                if (p == null) continue;
                for (android.net.LinkAddress l : p.getLinkAddresses())
                    if (l.getAddress().equals(a.getAddress())) return false; // a Wi-Fi somebody else runs
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static List<InetAddress> neighbours(InterfaceAddress a) {
        List<InetAddress> out = new ArrayList<>();
        byte[] ip = a.getAddress().getAddress();
        int me = ip[3] & 255, size = 1 << (32 - a.getNetworkPrefixLength()), base = me & -size;
        for (int i = base + 1; i < base + size - 1; i++) {
            if (i == me) continue;
            ip[3] = (byte) i;
            try {
                out.add(InetAddress.getByAddress(ip));
            } catch (IOException ignored) {
                // four bytes always work
            }
        }
        return out;
    }

    private void listen(Network n) {
        try {
            DatagramSocket s = new DatagramSocket();
            s.setBroadcast(true);
            if (n != null) n.bindSocket(s);
            synchronized (sockets) {
                if (stopped) {
                    s.close();
                    return;
                }
                sockets.add(s);
            }
            pool.execute(() -> {
                byte[] b = new byte[1024];
                while (!stopped) {
                    try {
                        DatagramPacket p = new DatagramPacket(b, b.length);
                        s.receive(p);
                        int port = new JSONObject(new String(b, 0, p.getLength(), StandardCharsets.UTF_8)).optInt("port", PORT);
                        check(p.getAddress().getHostAddress(), port);
                    } catch (JSONException ignored) {
                        // something else answered
                    } catch (IOException e) {
                        if (s.isClosed()) return;
                    }
                }
            });
        } catch (IOException | RuntimeException ignored) {
            // no such route
        }
    }

    private void bonjour() {
        nsd = (NsdManager) ctx.getSystemService(Context.NSD_SERVICE);
        if (nsd == null) return;
        listener = new NsdManager.DiscoveryListener() {
            @Override public void onServiceFound(NsdServiceInfo i) {
                synchronized (queue) {
                    queue.add(i);
                }
                next();
            }
            @Override public void onServiceLost(NsdServiceInfo i) {}
            @Override public void onDiscoveryStarted(String t) {}
            @Override public void onDiscoveryStopped(String t) {}
            @Override public void onStartDiscoveryFailed(String t, int e) {}
            @Override public void onStopDiscoveryFailed(String t, int e) {}
        };
        try {
            nsd.discoverServices("_hop._tcp", NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            listener = null;
        }
    }

    /** Older Android versions can look up one service at a time only. */
    private void next() {
        NsdServiceInfo i;
        synchronized (queue) {
            if (resolving || stopped || (i = queue.poll()) == null) return;
            resolving = true;
        }
        NsdManager.ResolveListener l = new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo s, int e) {
                done();
            }
            @Override public void onServiceResolved(NsdServiceInfo s) {
                InetAddress a = s.getHost();
                if (a instanceof java.net.Inet4Address) check(a.getHostAddress(), s.getPort());
                done();
            }
            void done() {
                synchronized (queue) {
                    resolving = false;
                }
                next();
            }
        };
        try {
            nsd.resolveService(i, l);
        } catch (RuntimeException e) {
            synchronized (queue) {
                resolving = false;
            }
        }
    }
}
