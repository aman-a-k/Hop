package app.hop;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/** Puts files that arrive into Downloads. Nobody sees one before it is complete. */
final class Saver {
    private final Context ctx;
    private final SharedPreferences prefs;

    Saver(Context c, SharedPreferences p) {
        ctx = c;
        prefs = p;
    }

    /** A file that is being written, from any place in it and by several threads at once. */
    final class Out {
        final Uri uri;
        private final ParcelFileDescriptor p;
        private final FileOutputStream f;
        final FileChannel to;

        private Out(Uri u) throws IOException {
            uri = u;
            p = ctx.getContentResolver().openFileDescriptor(u, "rw");
            if (p == null) throw new IOException("the phone refused a new file");
            f = new FileOutputStream(p.getFileDescriptor());
            to = f.getChannel();
        }

        void write(byte[] b, int n, long at) throws IOException {
            for (ByteBuffer x = ByteBuffer.wrap(b, 0, n); x.hasRemaining(); ) at += to.write(x, at);
        }

        private void close() {
            try {
                f.close();
                p.close();
            } catch (IOException e) {
                // the bytes are written, or the file goes away anyway
            }
        }

        String finish() {
            close();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, v, null, null);
            note(uri, false);
            return uri.toString();
        }

        void drop() {
            close();
            ctx.getContentResolver().delete(uri, null, null);
            note(uri, false);
        }
    }

    Out create(String name, String dir, long size) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, Item.mime(name));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (u == null) throw new IOException("the phone refused a new file");
        note(u, true);
        return new Out(u);
    }

    /** Remembers half-saved files, so they can be removed if Android ends Hop in the middle of one. */
    private synchronized void note(Uri u, boolean add) {
        Set<String> s = new HashSet<>(prefs.getStringSet("half", Collections.emptySet()));
        if (add) s.add(u.toString());
        else s.remove(u.toString());
        prefs.edit().putStringSet("half", s).apply();
    }

    void tidy() {
        for (String s : new ArrayList<>(prefs.getStringSet("half", Collections.emptySet()))) {
            try {
                ctx.getContentResolver().delete(Uri.parse(s), null, null);
            } catch (RuntimeException ignored) {
                // already gone
            }
            note(Uri.parse(s), false);
        }
        File[] old = new File(ctx.getCacheDir(), "send").listFiles();
        if (old != null) for (File f : old) if (System.currentTimeMillis() - f.lastModified() > 86400_000L) f.delete();
    }
}
