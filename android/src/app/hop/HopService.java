package app.hop;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.IBinder;
import android.util.Log;

import java.util.List;

/** Keeps transfers going with the screen off or another app in front, and shows how far they are. */
public final class HopService extends Service {
    private static final String MOVE = "move", NEWS = "news", OFF = "off";
    private static HopService me;
    private static String shown = "";
    private static int news = 10;

    static void want(Context c, boolean yes) {
        if (yes && me == null) {
            try {
                c.startForegroundService(new Intent(c, HopService.class));
            } catch (RuntimeException e) { // Android does not allow it while Hop is in the background
                Log.i("Hop", "service: " + e);
            }
        } else if (!yes && me != null) {
            me.stopForeground(STOP_FOREGROUND_REMOVE);
            me.stopSelf();
            me = null;
        }
    }

    /** Files shared by another app stay readable for as long as this service runs. */
    static void hold(Context c, List<Uri> uris) {
        if (uris.isEmpty() || uris.size() > 1500) return;
        ClipData d = null;
        for (Uri u : uris) {
            if (!"content".equals(u.getScheme())) continue;
            if (d == null) d = ClipData.newRawUri("", u);
            else d.addItem(new ClipData.Item(u));
        }
        if (d == null) return;
        Intent i = new Intent(c, HopService.class).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(d);
        try {
            c.startForegroundService(i);
        } catch (RuntimeException e) { // some apps share files that cannot be passed on, the screen can still read them
            Log.i("Hop", "hold: " + e);
        }
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        me = this;
        Engine e = Engine.get(this);
        startForeground(1, note(e), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        if (i != null && OFF.equals(i.getAction())) e.background(false);
        else e.refresh();
        return e.background() ? START_STICKY : START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (me == this) me = null;
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    static void update(Engine e) {
        if (me == null) return;
        String s = line(e) + percent(e);
        if (s.equals(shown)) return;
        shown = s;
        manager(me).notify(1, me.note(e));
    }

    private static Row moving(Engine e) {
        for (Row r : e.rows) if (r.state.equals("moving") && r.size > 0) return r;
        return null;
    }

    private static int percent(Engine e) {
        Row r = moving(e);
        return r == null ? -1 : (int) (r.moved * 100 / r.size);
    }

    private static String line(Engine e) {
        Row r = moving(e);
        if (r != null) return (r.toMac() ? "Sending " : "Saving ") + r.title();
        if (e.busy()) return e.on ? "Getting ready" : "Waiting for your Mac";
        Mac m = e.mac;
        return m == null ? "Not connected" : e.on ? "Connected to " + m.name : "Ready when " + m.name + " is near";
    }

    private Notification note(Engine e) {
        channels(this);
        int p = percent(e);
        Notification.Builder b = new Notification.Builder(this, MOVE).setSmallIcon(R.drawable.ic_note).setColor(0xFF13212C)
                .setContentTitle(line(e)).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setContentIntent(open(this));
        if (p >= 0) b.setProgress(100, p, false).setContentText(p + "%");
        else if (!e.busy()) b.addAction(new Notification.Action.Builder((Icon) null, "Turn off",
                PendingIntent.getService(this, 2, new Intent(this, HopService.class).setAction(OFF), PendingIntent.FLAG_IMMUTABLE)).build());
        return b.build();
    }

    static void tell(Context c, String title, String text) {
        channels(c);
        manager(c).notify(news = 10 + (news - 9) % 20, new Notification.Builder(c, NEWS).setSmallIcon(R.drawable.ic_note).setColor(0xFF13212C)
                .setContentTitle(title).setContentText(text).setAutoCancel(true).setContentIntent(open(c)).build());
    }

    private static PendingIntent open(Context c) {
        return PendingIntent.getActivity(c, 1, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
    }

    private static NotificationManager manager(Context c) {
        return (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
    }

    private static void channels(Context c) {
        NotificationChannel m = new NotificationChannel(MOVE, "Transfers in progress", NotificationManager.IMPORTANCE_LOW);
        m.setShowBadge(false);
        manager(c).createNotificationChannel(m);
        manager(c).createNotificationChannel(new NotificationChannel(NEWS, "Files and texts that arrive", NotificationManager.IMPORTANCE_DEFAULT));
    }
}
