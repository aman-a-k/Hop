package app.hop;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One transfer, as the other device reports it, or one that comes in from another phone. */
final class Row {
    String id, dir, label, state, err, pic, link;
    boolean zip, text;
    int count, done;
    String from = ""; // the phone that sent it, when it did not come from the Mac
    boolean here; // it comes in through this phone's own door
    byte[] photo;
    long size, moved, at;
    double speed, took;

    static List<Row> read(JSONArray a) {
        List<Row> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            Row r = new Row();
            r.id = o.optString("id");
            r.dir = o.optString("dir");
            r.label = o.optString("label");
            r.state = o.optString("state");
            r.err = o.optString("err");
            r.pic = o.optString("pic");
            r.link = o.optString("link");
            r.zip = o.optBoolean("zip");
            r.text = o.optBoolean("text");
            r.count = o.optInt("count");
            r.done = o.optInt("done");
            r.size = o.optLong("size");
            r.moved = o.optLong("moved");
            r.speed = o.optDouble("speed", 0);
            r.took = o.optDouble("took", 0);
            r.at = o.optLong("at");
            out.add(r);
        }
        return out;
    }

    boolean live() {
        return state.equals("offered") || state.equals("moving") || state.equals("paused");
    }

    /** Whether this phone is the one that sends. */
    boolean toMac() {
        return dir.equals("mac");
    }

    String title() {
        return zip || count < 2 ? label : label + " and " + (count - 1) + " more";
    }
}
