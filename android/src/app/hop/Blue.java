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
import java.util.UUID;

/**
 * The phone's side of Bluetooth: it announces itself while Hop is open, and Hop on the Mac opens a channel to it.
 * Nothing has to be paired in the system's settings, because what goes through the channel is encrypted by Hop itself.
 */
final class Blue {
    static final UUID HOP = UUID.fromString("7e0a4f50-3d1c-4b8e-9a56-48f0c2d1b747"), DOOR = UUID.fromString("7e0a4f51-3d1c-4b8e-9a56-48f0c2d1b747");

    interface Watcher {
        /** A way to the Mac is there, at this port on the phone. Zero means that it ended. */
        void tunnel(int port);
    }

    private final Context ctx;
    private final Watcher watcher;
    private final Runnable changed;
    private BluetoothServerSocket server;
    private BluetoothGattServer gatt;
    private BluetoothGatt pace;
    private AdvertiseCallback voice;
    private Tunnel tunnel;
    private boolean want, ask;
    private byte[] says = {};
    volatile int port;
    volatile String error = "";

    Blue(Context c, Watcher w, Runnable changed) {
        ctx = c;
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
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE} : new String[0];
    }

    private BluetoothAdapter adapter() {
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
     * Whether the Mac may find this phone now. With "asks" the person chose Bluetooth here, so the Mac should come
     * without a click there. The first part of the Mac's id keeps other Macs with Hop away.
     */
    synchronized void open(boolean yes, boolean asks, String mac) {
        byte[] s = mac.length() < 4 ? new byte[0] : Net.unhex(mac.substring(0, 4));
        boolean started = server != null || !error.isEmpty(), same = want == yes && (started || !yes);
        if (same && ask == asks && Arrays.equals(s, says)) return;
        want = yes;
        ask = asks;
        says = s;
        if (!yes) {
            error = "";
            shut();
        } else if (server == null) begin();
        else if (tunnel == null) announce();
    }

    private synchronized void again() {
        if (!want) return;
        shut();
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
        shut();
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
        byte[] b = new byte[3 + says.length];
        b[0] = (byte) (psm >> 8);
        b[1] = (byte) psm;
        b[2] = (byte) (ask ? 1 : 0);
        System.arraycopy(says, 0, b, 3, says.length);
        ParcelUuid id = new ParcelUuid(HOP);
        AdvertiseSettings set = new AdvertiseSettings.Builder().setConnectable(true).setTimeout(0).setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setAdvertiseMode(ask ? AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY : AdvertiseSettings.ADVERTISE_MODE_BALANCED).build();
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
                carry(b.getInputStream(), b.getOutputStream(), b);
                hurry(b.getRemoteDevice());
            }
        } catch (IOException | RuntimeException e) {
            Log.i("Hop", "bluetooth: " + e);
            synchronized (this) {
                if (server == s) { // nobody closed it on purpose
                    shut();
                    if (want && radioOn()) error = "Bluetooth stopped on this phone. Turn it off and on.";
                    changed.run();
                }
            }
        }
    }

    /** Asks for short pauses between packets, which is what makes Bluetooth faster. */
    private synchronized void hurry(BluetoothDevice d) {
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

    /** Runs a tunnel over a channel to the Mac. A new one takes the place of an older one. */
    void carry(InputStream in, OutputStream out, Closeable line) throws IOException {
        Tunnel old, t;
        synchronized (this) {
            old = tunnel;
            tunnel = null;
        }
        if (old != null) old.close();
        Tunnel[] me = {null};
        t = me[0] = new Tunnel(in, out, line, () -> over(me));
        synchronized (this) {
            tunnel = t;
            port = t.port();
            quiet();
        }
        Log.i("Hop", "bluetooth: the Mac is here");
        watcher.tunnel(t.port());
        if (t.closed()) over(me); // it broke before anyone listened
    }

    private void over(Tunnel[] t) {
        synchronized (this) {
            if (t[0] == null || tunnel != t[0]) return;
            tunnel = null;
            port = 0;
            if (pace != null) pace.close();
            pace = null;
            if (want && server != null) {
                try {
                    announce();
                } catch (RuntimeException e) {
                    Log.i("Hop", "bluetooth: " + e);
                }
            }
        }
        Log.i("Hop", "bluetooth: the channel ended");
        watcher.tunnel(0);
    }

    /** Ends the channel, because another Mac is at the other side or it went silent. */
    void hangUp() {
        Tunnel t;
        synchronized (this) {
            t = tunnel;
        }
        if (t != null) t.close();
    }

    private void shut() {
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
        Tunnel t = tunnel;
        if (t != null) new Thread(t::close).start(); // it reports back, which must not happen in here
    }
}
