package app.hop;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import android.webkit.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.*;

/** The phone's side of the guest screen: the page comes out of the app, files land in the media store, files can be chosen. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w393dp-h873dp-xhdpi", shadows = AppTest.Env.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class GuestTest {
    static WebResourceRequest ask(String u) {
        return new WebResourceRequest() {
            public Uri getUrl() { return Uri.parse(u); }
            public boolean isForMainFrame() { return false; }
            public boolean isRedirect() { return false; }
            public boolean hasGesture() { return false; }
            public String getMethod() { return "GET"; }
            public Map<String, String> getRequestHeaders() { return Map.of(); }
        };
    }

    @Test public void guest() throws Exception {
        Robolectric.buildContentProvider(AppTest.Media.class).create("media");
        org.robolectric.shadows.ShadowEnvironment.setExternalStorageState(android.os.Environment.MEDIA_MOUNTED);
        org.robolectric.shadows.ShadowStatFs.registerStats(android.os.Environment.getExternalStorageDirectory().getPath(), 1 << 26, 1 << 25, 1 << 25);
        ActivityController<GuestActivity> c = Robolectric.buildActivity(GuestActivity.class).setup();
        GuestActivity a = c.get();
        WebView w = (WebView) ((android.view.ViewGroup) a.findViewById(android.R.id.content)).getChildAt(0);
        assertEquals("https://hop-mac-android.vercel.app/send", shadowOf(w).getLastLoadedUrl());
        WebViewClient p = shadowOf(w).getWebViewClient();
        String page = new String(p.shouldInterceptRequest(w, ask("https://" + GuestActivity.HOST + "/send")).getData().readAllBytes());
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:src|href)=\"(/(?:app|img)/[^\"]+)\"").matcher(page);
        int n = 0;
        while (m.find()) { n++; assertTrue(m.group(1), p.shouldInterceptRequest(w, ask("https://" + GuestActivity.HOST + m.group(1))).getData().read() >= 0); }
        assertTrue(n >= 4);
        assertNull("notes go to the network", p.shouldInterceptRequest(w, ask("https://" + GuestActivity.HOST + "/api/box?id=1")));
        assertEquals("nothing else does", 404, p.shouldInterceptRequest(w, ask("https://example.com/x.js")).getStatusCode());
        assertTrue(p.shouldOverrideUrlLoading(w, ask("https://example.com/")));

        GuestActivity.Phone h = (GuestActivity.Phone) shadowOf(w).getJavascriptInterface("HopPhone");
        for (String f : new String[]{"name", "busy", "why", "share", "open", "write", "close", "drop"})
            assertTrue(f, Arrays.stream(GuestActivity.Phone.class.getMethods()).anyMatch(x -> x.getName().equals(f) && x.isAnnotationPresent(JavascriptInterface.class)));
        byte[] one = new byte[60000], two = new byte[1234];
        new Random(1).nextBytes(one); new Random(2).nextBytes(two);
        String id = h.open("../bad/na:me.bin", "", 61234);
        assertFalse(h.why(), id.isEmpty());
        assertTrue(h.why(), h.write(id, Base64.encodeToString(one, Base64.NO_WRAP)));
        assertTrue(h.write(id, Base64.encodeToString(two, Base64.NO_WRAP)));
        assertTrue(h.close(id));
        assertFalse(h.close(id));
        assertEquals(1, AppTest.Media.files.size());
        byte[] got = Files.readAllBytes(AppTest.Media.files.values().iterator().next().toPath());
        assertEquals(61234, got.length);
        assertArrayEquals(one, Arrays.copyOf(got, 60000));
        assertArrayEquals(two, Arrays.copyOfRange(got, 60000, 61234));
        String name = AppTest.Media.vals.values().iterator().next().getAsString("_display_name");
        assertFalse(name, name.contains("/") || name.contains(".."));
        String gone = h.open("x.txt", "trip/day 1/x.txt", 10);
        assertTrue(AppTest.Media.vals.values().stream().anyMatch(v -> ("" + v.getAsString("relative_path")).contains("trip/day 1")));
        h.drop(gone);
        assertEquals("a dropped file is gone", 1, AppTest.Media.files.size());
        assertFalse(h.write(gone, "AAAA"));

        // Choosing files goes through Hop's own file browser, photos through Android's picker.
        List<Uri[]> chosen = new ArrayList<>();
        WebChromeClient ch = shadowOf(w).getWebChromeClient();
        ch.onShowFileChooser(w, chosen::add, params(""));
        Intent i = shadowOf(a).getNextStartedActivity();
        assertEquals(BrowseActivity.class.getName(), i.getComponent().getClassName());
        ch.onShowFileChooser(w, chosen::add, params("image/*"));
        assertEquals("an unfinished choice is answered", 1, chosen.size());
        assertEquals(android.provider.MediaStore.ACTION_PICK_IMAGES, shadowOf(a).getNextStartedActivity().getAction());

        h.busy(true);
        a.onBackPressed();
        assertFalse("asks before stopping files", a.isFinishing());
        h.busy(false);
        a.onBackPressed();
        assertTrue(a.isFinishing());
    }

    static WebChromeClient.FileChooserParams params(String type) {
        return new WebChromeClient.FileChooserParams() {
            public int getMode() { return 1; }
            public String[] getAcceptTypes() { return new String[]{type}; }
            public boolean isCaptureEnabled() { return false; }
            public CharSequence getTitle() { return null; }
            public String getFilenameHint() { return null; }
            public Intent createIntent() { return null; }
        };
    }
}
