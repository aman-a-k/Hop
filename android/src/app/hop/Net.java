package app.hop;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** TLS to one Mac. The Mac's certificate is its identity: any other certificate is refused. */
final class Net {
    static final class Reply {
        int code;
        String text = "";
        JSONObject json() throws IOException {
            try {
                return new JSONObject(text);
            } catch (JSONException e) {
                throw new IOException("unexpected answer");
            }
        }
    }

    private static final HostnameVerifier ANY = (h, s) -> true; // one object, or connections could not be shared

    final Mac mac;
    private final Context ctx;
    private volatile Lean tls;
    private final SSLSocketFactory trust;
    private volatile String seen = "";

    Net(Context c, Mac m) {
        ctx = c;
        mac = m;
        try {
            SSLContext s = SSLContext.getInstance("TLS");
            s.init(null, new TrustManager[]{new Pin()}, new SecureRandom());
            tls = new Lean(trust = s.getSocketFactory());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Keeps little data waiting inside the phone. On a slow Wi-Fi, Android would otherwise queue many seconds' worth,
     * and everything else, such as "still here", would have to wait behind it.
     */
    static final int LEAST = 256 << 10;

    private static final class Lean extends SSLSocketFactory {
        private final SSLSocketFactory to;
        private volatile int room = LEAST;
        private final Set<Socket> under = Collections.newSetFromMap(new java.util.WeakHashMap<>());
        Lean(SSLSocketFactory to) {
            this.to = to;
        }
        @Override public Socket createSocket(Socket s, String host, int port, boolean close) throws IOException {
            s.setSendBufferSize(host.startsWith("127.") ? 32 << 10 : room); // over Bluetooth even less
            synchronized (under) {
                under.removeIf(Socket::isClosed);
                under.add(s);
            }
            return to.createSocket(s, host, port, close);
        }
        /** The faster it goes, the more may wait inside the phone, or it would run dry between two answers of the Mac. */
        void room(int bytes) {
            if (bytes == room) return;
            room = bytes;
            synchronized (under) {
                for (Socket s : under) {
                    try {
                        if (!s.isClosed() && !s.getInetAddress().isLoopbackAddress()) s.setSendBufferSize(bytes);
                    } catch (IOException ignored) {
                        // it has just closed
                    }
                }
            }
        }

        /** Closing the encrypted side politely can hang as long as the network does. Closing what is under it cannot. */
        void cut() {
            synchronized (under) {
                for (Socket s : under) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                        // it is gone either way
                    }
                }
                under.clear();
            }
        }
        @Override public Socket createSocket(String h, int p) throws IOException {
            return to.createSocket(h, p);
        }
        @Override public Socket createSocket(String h, int p, InetAddress l, int lp) throws IOException {
            return to.createSocket(h, p, l, lp);
        }
        @Override public Socket createSocket(InetAddress h, int p) throws IOException {
            return to.createSocket(h, p);
        }
        @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) throws IOException {
            return to.createSocket(h, p, l, lp);
        }
        @Override public String[] getDefaultCipherSuites() {
            return to.getDefaultCipherSuites();
        }
        @Override public String[] getSupportedCipherSuites() {
            return to.getSupportedCipherSuites();
        }
    }

    /** Trusts the certificate that was seen when pairing. Before pairing it notes the one it is shown. */
    private final class Pin implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException {
            throw new CertificateException();
        }
        @Override public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException {
            String fp = hex(sha256(c[0].getEncoded()));
            if (mac.fp.isEmpty()) seen = fp;
            else if (!mac.fp.equals(fp)) throw new CertificateException("This is a different Mac");
        }
        @Override public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }

    /** Sets how much each connection may keep waiting, for the speed that the link has now. */
    void room(int bytes) {
        tls.room(bytes);
    }

    /** Drops every connection to the Mac at once. Open ones are kept per factory, so a new factory also leaves idle ones behind. */
    void cut() {
        Lean old = tls;
        tls = new Lean(trust);
        old.cut();
    }

    String seen() {
        return seen;
    }

    HttpsURLConnection open(String method, String path) throws IOException {
        URL u = new URL("https", mac.at(), mac.gate(), path);
        Network n = networkFor(ctx, mac.at());
        HttpsURLConnection c = (HttpsURLConnection) (n == null ? u.openConnection() : n.openConnection(u));
        c.setSSLSocketFactory(tls);
        c.setHostnameVerifier(ANY); // the certificate itself is checked, a home address has no name to check
        c.setConnectTimeout(5000);
        c.setReadTimeout(20000);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setRequestProperty("X-Hop", "1");
        c.setRequestProperty("X-Hop-Phone", Engine.phoneName());
        c.setRequestProperty("X-Hop-Name", android.net.Uri.encode(Engine.device)); // the same with every letter it has
        c.setRequestProperty("X-Hop-Can", Engine.can);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (!mac.token.isEmpty()) c.setRequestProperty("Cookie", "hop_phone=" + mac.token);
        return c;
    }

    Reply call(String method, String path, JSONObject body) throws IOException {
        return call(method, path, body, null);
    }

    Reply call(String method, String path, JSONObject body, String wifi) throws IOException {
        HttpsURLConnection c = open(method, path);
        if (body != null) {
            byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(b.length);
            c.getOutputStream().write(b);
        } else if (method.equals("POST")) {
            if (path.equals("/api/beat")) c.setRequestProperty("X-Hop-Wifi", wifi == null ? radio(ctx) : wifi);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(0);
            c.getOutputStream().close();
        }
        return reply(c);
    }

    static Reply reply(HttpsURLConnection c) throws IOException {
        Reply r = new Reply();
        r.code = c.getResponseCode();
        r.text = new String(drain(r.code < 400 ? c.getInputStream() : c.getErrorStream()), StandardCharsets.UTF_8).trim();
        return r;
    }

    static byte[] drain(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = i.read(b)) > 0; ) o.write(b, 0, n);
            return o.toByteArray();
        }
    }

    // ---------- which network leads to the Mac ----------

    private static final Map<Long, Network> held = new HashMap<>();

    /**
     * Android hands out a new Network object on every call, and each one keeps its own open connections. Using
     * the same object again is what lets the next request use the same connection instead of starting a new one.
     */
    private static Network same(Network n) {
        synchronized (held) {
            if (held.size() > 20) held.clear();
            Network old = held.putIfAbsent(n.getNetworkHandle(), n);
            return old == null ? n : old;
        }
    }

    /** Band, signal and link speed, for the Mac's connection check. */
    static String radio(Context ctx) {
        try {
            WifiInfo i = ((WifiManager) ctx.getSystemService(Context.WIFI_SERVICE)).getConnectionInfo();
            return i == null || i.getFrequency() <= 0 ? "" : i.getFrequency() + "," + i.getRssi() + "," + i.getLinkSpeed();
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** The channel that this phone's Wi-Fi is on, or 0. */
    static int mhz(Context ctx) {
        String s = radio(ctx);
        return s.isEmpty() ? 0 : Integer.parseInt(s.substring(0, s.indexOf(',')));
    }

    /**
     * Android sends traffic over mobile data when a Wi-Fi has no internet, and then a Mac on that Wi-Fi is
     * out of reach. So pick the Wi-Fi by hand. Null means the normal route, which also covers the phone's own hotspot.
     */
    static Network networkFor(Context ctx, String host) {
        if (host.startsWith("127.")) return null; // the phone itself, where the Bluetooth tunnel starts
        try {
            byte[] ip = InetAddress.getByName(host).getAddress();
            for (Network n : wifi(ctx)) {
                LinkProperties p = manager(ctx).getLinkProperties(n);
                if (p == null) continue;
                for (LinkAddress a : p.getLinkAddresses()) if (inside(ip, a.getAddress(), a.getPrefixLength())) return same(n);
            }
            for (InterfaceAddress a : local()) if (inside(ip, a.getAddress(), a.getNetworkPrefixLength())) return null;
            List<Network> w = wifi(ctx);
            return w.isEmpty() ? null : same(w.get(0));
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static ConnectivityManager manager(Context c) {
        return (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    static List<Network> wifi(Context ctx) {
        List<Network> out = new ArrayList<>();
        ConnectivityManager m = manager(ctx);
        for (Network n : m.getAllNetworks()) {
            NetworkCapabilities c = m.getNetworkCapabilities(n);
            if (c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) out.add(n);
        }
        return out;
    }

    /** Every IPv4 address of this phone on a Wi-Fi, cable or its own hotspot. Mobile data is left out. */
    static List<InterfaceAddress> local() {
        List<InterfaceAddress> out = new ArrayList<>();
        try {
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!i.isUp() || i.isLoopback() || i.isPointToPoint() || i.getName().matches("(rmnet|r_rmnet|ccmni|pdp|dummy|tun|ppp|v4-|clat).*")) continue;
                for (InterfaceAddress a : i.getInterfaceAddresses())
                    if (a.getAddress() instanceof Inet4Address && a.getNetworkPrefixLength() < 31) out.add(a);
            }
        } catch (IOException | RuntimeException ignored) {
            // no network at all
        }
        return out;
    }

    static boolean inside(byte[] ip, InetAddress net, int bits) {
        byte[] n = net.getAddress();
        if (n.length != ip.length) return false;
        for (int i = 0; i < bits; i++) {
            int m = 0x80 >> (i & 7);
            if ((ip[i >> 3] & m) != (n[i >> 3] & m)) return false;
        }
        return true;
    }

    // ---------- small helpers ----------

    static byte[] sha256(byte[]... parts) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) d.update(p);
            return d.digest();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    static byte[] unhex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }
}
