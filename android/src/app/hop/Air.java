package app.hop;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Finds other phones with Hop over Bluetooth, for when the two are on no network together. Each phone announces only a
 * short piece of its id, so its name comes over a channel the first time.
 */
final class Air {
    /** A phone that announces itself. */
    static final class Seen {
        final String start; // the first half of its id
        volatile Object device;
        volatile int door;
        volatile long at = System.nanoTime();
        volatile boolean looks; // it looks for other phones as well
        private final long first = at;
        private volatile long tried, told = System.nanoTime() - 60_000_000_000L;
        volatile Mac who;
        Seen(String start) {
            this.start = start;
        }
    }

    interface Watcher {
        void heard(Seen s);
        void gone(Seen s);
        Mac known(String start);
    }

    /** The part that needs a real radio. */
    interface Radio {
        void look(boolean yes, boolean fast) throws IOException;
        Blue.Line open(Seen s) throws IOException;
    }

    private final Blue blue;
    private final String me;
    private final Watcher watcher;
    private final Map<String, Seen> seen = new ConcurrentHashMap<>();
    private final ExecutorService asking = Executors.newSingleThreadExecutor();
    private final android.content.Context ctx;
    private boolean looking, fast;
    private long since;
    Radio radio = new Real();

    Air(android.content.Context c, Blue b, String me, Watcher w) {
        ctx = c;
        blue = b;
        this.me = me.substring(0, 8);
        watcher = w;
    }

    /** Fast finds a phone sooner and takes more power. */
    synchronized void look(boolean yes, boolean fast) {
        yes &= blue.allowed() && blue.radioOn();
        if (yes) sweep();
        if (yes == looking && (!yes || fast == this.fast)) return;
        // Android ignores an app that starts looking more than five times in half a minute.
        if (yes && System.nanoTime() - since < 7_000_000_000L) return;
        try {
            if (looking) radio.look(false, false);
            looking = false;
            if (yes) {
                radio.look(true, fast);
                since = System.nanoTime();
            }
            looking = yes;
            this.fast = fast;
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "air: " + e);
        }
        if (!yes) for (Seen s : seen.values()) lose(s);
    }

    private void sweep() {
        for (Seen s : seen.values()) if (System.nanoTime() - s.at > 15_000_000_000L && (s.who == null || blue.to(s.who.id) == null)) lose(s);
    }

    private void lose(Seen s) {
        if (seen.remove(s.start) != null && s.who != null) watcher.gone(s);
    }

    /** An announcement came in: where the channel is, a note, the Mac it belongs to, and who it is. */
    void heard(Object device, byte[] b) {
        if (b == null || b.length < 9) return;
        String start = Net.hex(java.util.Arrays.copyOfRange(b, 5, 9));
        if (start.equals(me)) return;
        Seen s = seen.computeIfAbsent(start, Seen::new);
        s.device = device; // it changes its address now and then
        s.door = (b[0] & 255) << 8 | b[1] & 255;
        s.at = System.nanoTime();
        s.looks = (b[2] & 2) != 0;
        if (System.nanoTime() - s.told < 2_000_000_000L) return; // it says the same many times a second
        s.told = System.nanoTime();
        if (s.who == null) s.who = watcher.known(start);
        if (s.who != null) {
            s.who.air = s;
            watcher.heard(s);
        } else if (theirs(s) && s.at - s.first < 5_000_000_000L) {
            // it comes here by itself in a moment
        } else if (s.tried == 0 || System.nanoTime() - s.tried > 20_000_000_000L) {
            s.tried = System.nanoTime();
            asking.execute(() -> ask(s));
        }
    }

    /** When both look for each other, only one of them opens a channel. */
    boolean theirs(Seen s) {
        return s.looks && me.compareTo(s.start) > 0;
    }

    private void ask(Seen s) {
        try {
            Blue.Line l = open(s);
            Mac m = Finder.who(ctx, "127.0.0.1", l.port);
            if (!m.phone || !m.genuine() || !m.id.startsWith(s.start)) {
                l.close();
                return;
            }
            m.air = s;
            m.host = "";
            m.port = Finder.PORT;
            s.who = m;
            watcher.heard(s);
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "air: " + e);
        }
    }

    /** A channel to that phone, the one that is there already or a new one. */
    Blue.Line open(Seen s) throws IOException {
        synchronized (s) { // two at once would only be in each other's way
            for (Blue.Line l : blue.lines) if (l.id.startsWith(s.start)) return l;
            return radio.open(s);
        }
    }

    /** A phone that is in reach now, by its whole id. */
    Seen of(String id) {
        return seen.get(id.substring(0, 8));
    }

    private final class Real implements Radio {
        private ScanCallback ear;

        private BluetoothLeScanner scanner() {
            BluetoothAdapter a = blue.adapter();
            return a == null ? null : a.getBluetoothLeScanner();
        }

        @Override public void look(boolean yes, boolean fast) {
            BluetoothLeScanner s = scanner();
            ScanCallback old = ear;
            ear = null;
            if (s == null) return;
            if (old != null) s.stopScan(old);
            if (!yes) return;
            ParcelUuid id = new ParcelUuid(Blue.HOP);
            ear = new ScanCallback() {
                @Override public void onScanResult(int why, ScanResult r) {
                    ScanRecord x = r.getScanRecord();
                    if (x != null) heard(r.getDevice(), x.getServiceData(id));
                }
                @Override public void onScanFailed(int why) {
                    Log.i("Hop", "air: looking failed, " + why);
                }
            };
            s.startScan(List.of(new ScanFilter.Builder().setServiceUuid(id).build()),
                    new ScanSettings.Builder().setScanMode(fast ? ScanSettings.SCAN_MODE_LOW_LATENCY : ScanSettings.SCAN_MODE_BALANCED).build(), ear);
        }

        @Override public Blue.Line open(Seen s) throws IOException {
            BluetoothSocket b = ((BluetoothDevice) s.device).createInsecureL2capChannel(s.door);
            Thread late = new Thread(() -> { // connecting has no time limit of its own
                try {
                    Thread.sleep(12000);
                    if (!b.isConnected()) b.close();
                } catch (InterruptedException | IOException e) {
                    // it is open, or gone
                }
            });
            late.setDaemon(true);
            late.start();
            try {
                b.connect();
            } catch (IOException e) {
                b.close();
                throw e;
            } finally {
                if (b.isConnected()) late.interrupt();
            }
            Blue.Line l = blue.carry(b.getInputStream(), b.getOutputStream(), b, true);
            blue.hurry(b.getRemoteDevice());
            return l;
        }
    }
}
