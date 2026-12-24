package app.hop;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ThumbnailUtils;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Base64;
import android.util.Size;
import android.webkit.MimeTypeMap;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/** One file to send: either a path from Hop's own browser or an address that another app shared. */
final class Item {
    File file;
    Uri uri;
    String name = "file", rel = "";
    long size, time;
    boolean copy; // file is a temporary copy made by Hop

    static Item of(File f, String rel) {
        Item i = new Item();
        i.file = f;
        i.name = f.getName();
        i.rel = rel;
        i.size = f.length();
        i.time = f.lastModified();
        return i;
    }

    /** Reads name and size. A source that cannot be read from the middle, such as a cloud file, is copied first. */
    static Item of(Context ctx, Uri u) throws IOException {
        Item i = new Item();
        i.uri = u;
        ContentResolver cr = ctx.getContentResolver();
        if ("file".equals(u.getScheme()) && u.getPath() != null) {
            File f = new File(u.getPath()).getCanonicalFile();
            // Another app must not be able to make Hop send its own private files.
            if (f.getPath().startsWith(new File(ctx.getApplicationInfo().dataDir).getCanonicalPath())) throw new IOException("private");
            return of(f, "");
        }
        if ("app.hop.files".equals(u.getAuthority())) throw new IOException("private");
        try (Cursor c = cr.query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = text(c, OpenableColumns.DISPLAY_NAME);
                if (n != null && !n.isEmpty()) i.name = n;
                String t = text(c, "last_modified"), s = text(c, "date_modified");
                if (t != null) i.time = number(t);
                else if (s != null) i.time = number(s) * 1000;
            }
        } catch (RuntimeException ignored) {
            // no details, the bytes are enough
        }
        if (i.name.equals("file")) {
            String e = MimeTypeMap.getSingleton().getExtensionFromMimeType(cr.getType(u));
            if (e != null) i.name = "file." + e;
        }
        i.size = -1;
        try (ParcelFileDescriptor p = cr.openFileDescriptor(u, "r")) {
            if (p == null) throw new IOException("cannot open");
            try {
                Os.lseek(p.getFileDescriptor(), 0, OsConstants.SEEK_CUR);
                i.size = p.getStatSize();
            } catch (ErrnoException ignored) {
                // a pipe
            }
        }
        if (i.size < 0) {
            File dir = new File(ctx.getCacheDir(), "send");
            dir.mkdirs();
            File f = File.createTempFile("s", null, dir);
            try (InputStream in = cr.openInputStream(u); FileOutputStream out = new FileOutputStream(f)) {
                byte[] b = new byte[1 << 16];
                for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            }
            i.file = f;
            i.size = f.length();
            i.copy = true;
        }
        return i;
    }

    private static String text(Cursor c, String col) {
        int n = c.getColumnIndex(col);
        return n < 0 ? null : c.getString(n);
    }

    private static long number(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    FileInputStream open(Context ctx) throws IOException {
        if (file != null) return new FileInputStream(file);
        ParcelFileDescriptor p = ctx.getContentResolver().openFileDescriptor(uri, "r");
        if (p == null) throw new IOException("cannot open");
        return new ParcelFileDescriptor.AutoCloseInputStream(p);
    }

    static String mime(String name) {
        int d = name.lastIndexOf('.');
        String m = d < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(d + 1).toLowerCase(Locale.ROOT));
        return m == null ? "application/octet-stream" : m;
    }

    boolean isMedia() {
        String m = mime(name);
        return m.startsWith("image/") || m.startsWith("video/");
    }

    Bitmap picture(Context ctx, int px) {
        try {
            Size s = new Size(px, px);
            if (uri != null) return ctx.getContentResolver().loadThumbnail(uri, s, null);
            return mime(name).startsWith("video/") ? ThumbnailUtils.createVideoThumbnail(file, s, null) : ThumbnailUtils.createImageThumbnail(file, s, null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A small square JPEG that the Mac shows next to the transfer. */
    String thumb(Context ctx) {
        Bitmap b = picture(ctx, 320);
        if (b == null) return "";
        int n = 240;
        Bitmap sq = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888);
        float k = Math.max((float) n / b.getWidth(), (float) n / b.getHeight());
        Matrix m = new Matrix();
        m.setScale(k, k);
        m.postTranslate((n - b.getWidth() * k) / 2, (n - b.getHeight() * k) / 2);
        Canvas cv = new Canvas(sq);
        cv.drawColor(0xFFFFFFFF);
        cv.drawBitmap(b.getConfig() == Bitmap.Config.HARDWARE ? b.copy(Bitmap.Config.ARGB_8888, false) : b, m, new Paint(Paint.FILTER_BITMAP_FLAG));
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        sq.compress(Bitmap.CompressFormat.JPEG, 72, o);
        return "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP);
    }
}
