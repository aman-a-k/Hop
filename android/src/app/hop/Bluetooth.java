package app.hop;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;

import java.util.ArrayList;
import java.util.List;

/** Hands files to the phone's own Bluetooth sender, which needs no Wi-Fi and no pairing inside Hop. */
final class Bluetooth {
    static boolean send(Context c, List<Item> items) {
        ArrayList<Uri> us = new ArrayList<>();
        for (Item i : items) us.add(i.uri != null ? i.uri : HopFiles.uri(i.file));
        if (us.isEmpty()) return true;
        Intent i = new Intent(us.size() == 1 ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE);
        i.setType(us.size() == 1 ? Item.mime(items.get(0).name) : "*/*");
        if (us.size() == 1) i.putExtra(Intent.EXTRA_STREAM, us.get(0));
        else i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, us);
        ClipData d = ClipData.newRawUri("", us.get(0));
        for (Uri u : us.subList(1, us.size())) d.addItem(new ClipData.Item(u));
        i.setClipData(d);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        for (ResolveInfo r : c.getPackageManager().queryIntentActivities(i, 0)) {
            if (r.activityInfo.packageName.contains("bluetooth")) {
                i.setComponent(new ComponentName(r.activityInfo.packageName, r.activityInfo.name));
                break;
            }
        }
        try {
            // If this phone hides its Bluetooth sender, the share menu still lists it.
            c.startActivity(i.getComponent() == null ? Intent.createChooser(i, "Choose Bluetooth") : i);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
