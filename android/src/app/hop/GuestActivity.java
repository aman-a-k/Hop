package app.hop;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A code for people without Hop. They scan it, and send from their browser.
 * What this shows is the page from Hop's website, out of the app itself, so both sides speak the same way. Only finding
 * each other goes over the internet. What arrives is saved here, in Downloads, like everything else.
 */
public final class GuestActivity extends Activity {
    static final String HOST = "hop-mac-android.vercel.app";
    private static final int PHOTOS = 1, FILES = 2;
    private WebView web;
    private Ui ui;
    private ValueCallback<Uri[]> choosing;
    private volatile boolean busy;

    @SuppressLint("SetJavaScriptEnabled")
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // the code is no use on a dark screen
        getWindow().setStatusBarColor(ui.dark ? 0xFF082A63 : 0xFF0F62DC);
        getWindow().setNavigationBarColor(ui.dark ? 0xFF06224F : 0xFF0A55E2);
        getWindow().getDecorView().setSystemUiVisibility(0); // light symbols on the blue
        web = new WebView(this);
        web.setBackgroundColor(ui.dark ? 0xFF06224F : 0xFF0A55E2);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.addJavascriptInterface(new Phone(), "HopPhone");
        web.setWebViewClient(new Pages());
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> to, FileChooserParams p) {
                if (choosing != null) choosing.onReceiveValue(null);
                choosing = to;
                String[] t = p.getAcceptTypes();
                choose(t != null && t.length > 0 && t[0].startsWith("image/"));
                return true;
            }
        });
        setContentView(web);
        web.loadUrl("https://" + HOST + "/send");
    }

    /** Everything but the notes that the two devices leave each other comes out of the app. Nothing else opens in here. */
    private final class Pages extends WebViewClient {
        @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            Uri u = r.getUrl();
            String p = u.getPath() == null ? "" : u.getPath();
            if (HOST.equals(u.getHost()) && p.startsWith("/api/")) return null;
            if (HOST.equals(u.getHost())) try {
                String f = p.equals("/send") ? "/send.html" : p;
                String type = f.endsWith(".html") ? "text/html" : f.endsWith(".js") ? "text/javascript" : f.endsWith(".css") ? "text/css" : "image/png";
                return new WebResourceResponse(type, type.startsWith("text/") ? "utf-8" : null, getAssets().open("guest" + f));
            } catch (IOException e) {
                // not in the app
            }
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", null, new java.io.ByteArrayInputStream(new byte[0]));
        }

        @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            return true;
        }

        @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
            finish();
            return true;
        }
    }

    // ---------- choosing files ----------

    private void choose(boolean photos) {
        if (!photos) {
            startActivityForResult(new Intent(this, BrowseActivity.class), FILES);
            return;
        }
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) i = new Intent(MediaStore.ACTION_PICK_IMAGES).putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
        else i = new Intent(Intent.ACTION_GET_CONTENT).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true).addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(i, PHOTOS);
        } catch (ActivityNotFoundException e) {
            choose(false);
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        List<Uri> us = new ArrayList<>();
        if (req == FILES && BrowseActivity.chosen != null) {
            if (res == RESULT_OK) for (Item i : BrowseActivity.chosen) us.add(i.uri != null ? i.uri : HopFiles.uri(i.file));
            BrowseActivity.chosen = null;
        } else if (res == RESULT_OK && d != null) {
            ClipData c = d.getClipData();
            if (c != null) for (int i = 0; i < c.getItemCount(); i++) us.add(c.getItemAt(i).getUri());
            else if (d.getData() != null) us.add(d.getData());
        }
        ValueCallback<Uri[]> to = choosing;
        choosing = null;
        if (to != null) to.onReceiveValue(us.isEmpty() ? null : us.toArray(new Uri[0]));
    }

    // ---------- leaving ----------

    @Override public void onBackPressed() {
        if (!busy) {
            finish();
            return;
        }
        LinearLayout b = ui.column();
        b.addView(ui.text("Files are still moving", 23, ui.ink, true));
        b.addView(ui.text("If you leave now, they stop.", 15, ui.soft, false), ui.wide(6));
        Dialog d = ui.sheet(b);
        LinearLayout l = ui.line();
        l.addView(ui.button("Leave", false, () -> {
            d.dismiss();
            finish();
        }), ui.share(0));
        l.addView(ui.button("Keep going", true, d::dismiss), ui.share(10));
        b.addView(l, ui.wide(20));
        d.show();
    }

    @Override protected void onDestroy() {
        WebView v = web;
        // The goodbye needs a moment to get through.
        v.evaluateJavascript("window.hopLeave&&hopLeave()", null);
        v.postDelayed(() -> {
            v.destroy();
            phone.dropAll();
        }, 400);
        super.onDestroy();
    }

    // ---------- what the page can ask of the phone ----------

    private final Files phone = new Files();

    /** Files that are arriving. The page hands over one piece after the other. */
    private final class Files {
        private final Map<String, Saver.Out> open = new HashMap<>();
        private final Map<String, Long> at = new HashMap<>();
        private int last;
        private String why = "";

        private synchronized String open(String name, String rel, long size) {
            try {
                String n = Engine.clean(name), id = "f" + ++last;
                open.put(id, Engine.get(GuestActivity.this).saver.create(n, Engine.folder(rel.indexOf('/') > 0 ? rel : ""), size));
                at.put(id, 0L);
                return id;
            } catch (IOException | RuntimeException e) {
                why = "" + e.getMessage();
                return "";
            }
        }

        private synchronized boolean write(String id, String data) {
            Saver.Out o = open.get(id);
            if (o == null) {
                why = "it was closed";
                return false;
            }
            try {
                byte[] b = Base64.decode(data, Base64.DEFAULT);
                long n = at.get(id);
                o.write(b, b.length, n);
                at.put(id, n + b.length);
                return true;
            } catch (IOException | RuntimeException e) {
                why = "" + e.getMessage();
                return false;
            }
        }

        private synchronized boolean close(String id) {
            Saver.Out o = open.remove(id);
            if (o == null) return false;
            try {
                o.finish();
                return true;
            } catch (RuntimeException e) {
                why = "" + e.getMessage();
                return false;
            }
        }

        private synchronized void drop(String id) {
            Saver.Out o = open.remove(id);
            if (o != null) o.drop();
        }

        private synchronized void dropAll() {
            for (String id : new ArrayList<>(open.keySet())) drop(id);
        }
    }

    final class Phone {
        @JavascriptInterface public String name() {
            return Engine.phoneName();
        }

        @JavascriptInterface public String open(String name, String rel, double size) {
            return phone.open(name, rel, (long) size);
        }

        @JavascriptInterface public boolean write(String id, String data) {
            return phone.write(id, data);
        }

        @JavascriptInterface public boolean close(String id) {
            return phone.close(id);
        }

        @JavascriptInterface public void drop(String id) {
            phone.drop(id);
        }

        @JavascriptInterface public String why() {
            return phone.why;
        }

        @JavascriptInterface public void busy(boolean y) {
            busy = y;
        }

        @JavascriptInterface public void share(String link) {
            runOnUiThread(() -> {
                try {
                    startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), "Send this link"));
                } catch (ActivityNotFoundException ignored) {
                    // nothing on this phone takes text
                }
            });
        }
    }
}
