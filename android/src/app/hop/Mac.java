package app.hop;

import org.json.JSONException;
import org.json.JSONObject;

/** A Mac or another phone with Hop, found nearby or let in earlier. */
final class Mac {
    String id = "", name = "", host = "", fp = "", token = "";
    int port = 4747;
    boolean phone; // another Android phone
    boolean invite; // someone clicked Connect on that Mac
    int missed;
    volatile int tunnel; // over Bluetooth: the port on this phone that leads to it
    volatile Air.Seen air; // a phone that was heard over Bluetooth, and is on no network with this one

    static Mac read(String json) {
        try {
            JSONObject o = new JSONObject(json);
            Mac m = new Mac();
            m.id = o.getString("id");
            m.name = o.getString("name");
            m.host = o.getString("host");
            m.fp = o.getString("fp");
            m.token = o.getString("token");
            m.port = o.getInt("port");
            m.phone = o.optBoolean("phone");
            return m;
        } catch (JSONException e) {
            return null;
        }
    }

    String write() {
        try {
            return new JSONObject().put("id", id).put("name", name).put("host", host).put("fp", fp).put("token", token).put("port", port).put("phone", phone).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A phone's id is the start of its certificate's fingerprint, so none can pass for another one. */
    static String id(String fp) {
        return fp.substring(0, 16);
    }

    boolean genuine() {
        return !phone || fp.length() == 64 && id.equals(id(fp));
    }

    boolean same(Mac m) {
        return m != null && id.equals(m.id) && fp.equals(m.fp);
    }

    /** What to call it in a sentence. */
    String called() {
        return phone ? name : "your Mac";
    }

    String address() {
        return at() + ":" + gate();
    }

    /** Where to connect now. The host stays the one on the network, for when Bluetooth ends. */
    String at() {
        return tunnel > 0 ? "127.0.0.1" : host;
    }

    int gate() {
        return tunnel > 0 ? tunnel : port;
    }
}
