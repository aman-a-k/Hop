package app.hop;

import org.json.JSONException;
import org.json.JSONObject;

/** A Mac that Hop has found or is paired with. */
final class Mac {
    String id = "", name = "", host = "", fp = "", token = "";
    int port = 4747;
    boolean invite; // someone clicked Connect on that Mac
    int missed;
    volatile int tunnel; // over Bluetooth: the port on this phone that leads to it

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
            return m;
        } catch (JSONException e) {
            return null;
        }
    }

    String write() {
        try {
            return new JSONObject().put("id", id).put("name", name).put("host", host).put("fp", fp).put("token", token).put("port", port).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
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
