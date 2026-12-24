package app.hop;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** One transfer, as the Mac reports it. */
final class Row {
    String id, dir, label, state, err, pic, link;
    boolean zip, text;
    int count, done;
    long size, moved;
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
            out.add(r);
        }
        return out;
    }

    boolean live() {
        return state.equals("offered") || state.equals("moving") || state.equals("paused");
    }

    boolean toMac() {
        return dir.equals("mac");
    }

    String title() {
        return zip || count < 2 ? label : label + " and " + (count - 1) + " more";
    }
}
