package app.hop;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Bluetooth: the phone announces itself while Hop is open, and Hop on the Mac or on another phone opens a channel to it.
 * How this phone finds another one is in Air. Nothing has to be paired in the system's settings, because what goes
 * through the channel is encrypted by Hop itself.
 */
final class Blue {
    static final UUID HOP = UUID.fromString("7e0a4f50-3d1c-4b8e-9a56-48f0c2d1b747"), DOOR = UUID.fromString("7e0a4f51-3d1c-4b8e-9a56-48f0c2d1b747");

    interface Watcher {
        /** A channel is open. Who is at the other side is not known yet. */
        void open(Line l);
        void ended(Line l);
    }

    /** One open channel. A connection to its port on this phone comes out at the other side. */
    static final class Line {
        private Tunnel t;
        int port;
        final boolean made; // opened by this phone
        volatile String id = ""; // who is at the other side, once that is known
        volatile boolean phone;
        volatile long used = System.nanoTime();
        private volatile boolean over;

        private Line(boolean made) {
            this.made = made;
        }

        void close() {
            t.close();
        }
    }

    private final Context ctx;
    private final Watcher watcher;
    private final Runnable changed;
    private BluetoothServerSocket server;
    private BluetoothGattServer gatt;
    private BluetoothGatt pace;
    private boolean rush = true;
    private AdvertiseCallback voice;
    final List<Line> lines = new CopyOnWriteArrayList<>();
    private final java.util.function.IntSupplier home;
    private final byte[] me;
    private boolean want, ask, calm, looks;
    private byte[] says = {};
    volatile String error = "";

    /** Me is this phone's own id, and home where it answers other phones. */
    Blue(Context c, String me, java.util.function.IntSupplier home, Watcher w, Runnable changed) {
        ctx = c;
        this.me = Net.unhex(me.substring(0, 8));
        this.home = home;
        watcher = w;
        this.changed = changed;
        c.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
                if (s == BluetoothAdapter.STATE_ON || s == BluetoothAdapter.STATE_TURNING_OFF) again();
            }
        }, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
    }

    static String[] permissions() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_SCAN} : new String[0];
    }

    BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    boolean possible() {
        return ctx.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && adapter() != null;
    }

    boolean allowed() {
        for (String p : permissions()) if (ctx.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return possible();
    }

    boolean radioOn() {
        BluetoothAdapter a = adapter();
        return a != null && a.isEnabled();
    }

    /**
     * Whether others may find this phone now. With "asks" the Mac should come without a click there, because Hop is
     * open here and there is no other way to it. The first part of the Mac's id keeps other Macs with Hop away. Calm
     * saves power, for when Hop is only waiting in the background. "looks" tells other phones that this one is looking
     * for them too, so that only one of the two opens a channel.
     */
    synchronized void open(boolean yes, boolean asks, boolean calm, boolean looks, String mac) {
        byte[] s = mac.length() < 4 ? new byte[2] : Net.unhex(mac.substring(0, 4));
        boolean started = server != null || !error.isEmpty(), same = want == yes && (started || !yes);
        if (same && ask == asks && this.calm == calm && this.looks == looks && Arrays.equals(s, says)) return;
        want = yes;
        ask = asks;
        this.calm = calm;
        this.looks = looks;
        says = s;
        if (!yes) {
            error = "";
            shut(false); // another phone's channel stays, to go on with when the faster way ends
        } else if (server == null) begin();
        else if (!macHere()) announce();
    }

    private boolean macHere() {
        for (Line l : lines) if (!l.phone && !l.id.isEmpty()) return true;
        return false;
    }

    private synchronized void again() {
        if (!want) return;
        shut(true);
        begin();
    }

    private void begin() {
        error = "";
        if (!allowed()) return;
        if (!radioOn()) {
            error = "Turn on Bluetooth on this phone.";
            changed.run();
            return;
        }
        try {
            BluetoothServerSocket s = server = adapter().listenUsingInsecureL2capChannel();
            note(s.getPsm());
            announce();
            Thread t = new Thread(() -> accept(s), "hop-blue");
            t.setDaemon(true);
            t.start();
        } catch (IOException | RuntimeException e) {
            fail(e);
        }
    }

    private void fail(Exception e) {
        Log.w("Hop", "bluetooth", e);
        shut(true);
        error = "Bluetooth did not start. Turn it off and on, then try again.";
        changed.run();
    }

    /** The number of the channel, for a Mac that did not catch it in the announcement. */
    private void note(int psm) {
        BluetoothManager m = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        gatt = m.openGattServer(ctx, new BluetoothGattServerCallback() {
            @Override public void onCharacteristicReadRequest(BluetoothDevice d, int id, int from, BluetoothGattCharacteristic c) {
                byte[] b = {(byte) (psm >> 8), (byte) psm};
                BluetoothGattServer g = gatt;
                try {
                    if (g != null) g.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, from, from >= b.length ? new byte[0] : Arrays.copyOfRange(b, from, b.length));
                } catch (SecurityException e) {
                    Log.i("Hop", "bluetooth: " + e);
                }
            }
        });
        if (gatt == null) return;
        BluetoothGattService s = new BluetoothGattService(HOP, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        s.addCharacteristic(new BluetoothGattCharacteristic(DOOR, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ));
        gatt.addService(s);
    }

    private void announce() {
        quiet();
        BluetoothAdapter a = adapter();
        BluetoothLeAdvertiser v = a == null ? null : a.getBluetoothLeAdvertiser();
        if (v == null || server == null) {
            error = "This phone cannot announce itself over Bluetooth.";
            changed.run();
            return;
        }
        int psm = server.getPsm();
        // 13 bytes are all that fits: where the channel is, whether this phone asks for its Mac and looks for phones, which Mac that is, and who this is.
        byte[] b = java.nio.ByteBuffer.allocate(9).putShort((short) psm).put((byte) ((ask ? 1 : 0) | (looks ? 2 : 0))).put(says).put(me).array();
        ParcelUuid id = new ParcelUuid(HOP);
        AdvertiseSettings set = new AdvertiseSettings.Builder().setConnectable(true).setTimeout(0).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setAdvertiseMode(calm ? AdvertiseSettings.ADVERTISE_MODE_LOW_POWER : ask ? AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY : AdvertiseSettings.ADVERTISE_MODE_BALANCED).build();
        voice = new AdvertiseCallback() {
            @Override public void onStartFailure(int why) {
                Log.i("Hop", "bluetooth: announcing failed, " + why);
                if (why == ADVERTISE_FAILED_ALREADY_STARTED) return;
                error = "This phone could not announce itself over Bluetooth. Turn Bluetooth off and on.";
                changed.run();
            }
        };
        v.startAdvertising(set, new AdvertiseData.Builder().addServiceUuid(id).build(), new AdvertiseData.Builder().addServiceData(id, b).build(), voice);
    }

    private void quiet() {
        AdvertiseCallback v = voice;
        voice = null;
        try {
            BluetoothAdapter a = adapter();
            if (v != null && a != null && a.getBluetoothLeAdvertiser() != null) a.getBluetoothLeAdvertiser().stopAdvertising(v);
        } catch (RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
        }
    }

    private void accept(BluetoothServerSocket s) {
        try {
            while (true) {
                BluetoothSocket b = s.accept();
                carry(b.getInputStream(), b.getOutputStream(), b, false);
                hurry(b.getRemoteDevice());
            }
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
            synchronized (this) {
                if (server == s) { // nobody closed it on purpose
                    shut(true);
                    if (want && radioOn()) error = "Bluetooth stopped on this phone. Turn it off and on.";
                    changed.run();
                }
            }
        }
    }

    /** Asks for short pauses between packets, which is what makes Bluetooth faster. */
    synchronized void hurry(BluetoothDevice d) {
        try {
            if (pace != null) pace.close();
            pace = d.connectGatt(ctx, false, new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                    try {
                        if (state == BluetoothProfile.STATE_CONNECTED) {
                            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                            g.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED);
                        }
                    } catch (RuntimeException e) {
                        Log.i("Hop", "bluetooth: " + e);
                    }
                }
            }, BluetoothDevice.TRANSPORT_LE);
        } catch (RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
        }
    }

    /** While something faster is in use, the channel only has to stay open, and leaves the air to the other one. */
    synchronized void rush(boolean yes) {
        if (yes == rush) return;
        rush = yes;
        try {
            if (pace != null) pace.requestConnectionPriority(yes ? BluetoothGatt.CONNECTION_PRIORITY_HIGH : BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER);
        } catch (RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
        }
    }

    /** Runs a tunnel over an open channel. */
    Line carry(InputStream in, OutputStream out, Closeable line, boolean made) throws IOException {
        Line l = new Line(made);
        synchronized (this) {
            l.t = new Tunnel(in, out, line, made, home, () -> over(l));
            l.port = l.t.port();
            lines.add(l);
        }
        Log.i("Hop", "bluetooth: a channel is open");
        watcher.open(l);
        if (l.t.closed()) over(l); // it broke before anyone listened
        return l;
    }

    /** Someone is known to be at the other side now. One Mac is enough, but other phones may still come. */
    synchronized void known(Line l, String id, boolean phone) {
        l.phone = phone;
        l.id = id;
        if (phone) return;
        for (Line x : lines) if (x != l && !x.phone && !x.id.isEmpty()) x.close();
        quiet();
    }

    boolean gone(Line l) {
        return l.over;
    }

    Line to(String id) {
        for (Line l : lines) if (l.id.equals(id) && !l.over) return l;
        return null;
    }

    private void over(Line l) {
        synchronized (this) {
            if (l.over || !lines.remove(l)) return;
            l.over = true;
            if (lines.isEmpty() && pace != null) {
                pace.close();
                pace = null;
            }
            if (want && server != null && !macHere()) {
                try {
                    announce();
                } catch (RuntimeException e) {
                    Log.i("Hop", "bluetooth: " + e);
                }
            }
        }
        Log.i("Hop", "bluetooth: a channel ended");
        watcher.ended(l);
    }

    /** Ends the channel to someone, because it went silent. */
    void hangUp(String id) {
        for (Line l : lines) if (l.id.equals(id)) l.close();
    }

    private void shut(boolean all) {
        quiet();
        BluetoothServerSocket s = server;
        server = null;
        try {
            if (s != null) s.close();
            if (gatt != null) gatt.close();
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
        }
        gatt = null;
        for (Line l : lines) if (all || !l.phone) new Thread(l::close).start(); // it reports back, which must not happen in here
    }
}
