package app.hop;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.OperationApplicationException;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
        Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values(name, dir));
        if (u == null) throw new IOException("the phone refused a new file");
        note(u, true);
        return new Out(u);
    }

    /** Many small files at once. Android's own list of files takes longer for each change than a small file needs to arrive. */
    List<Out> create(List<String> names, List<String> dirs) throws IOException {
        List<Out> out = new ArrayList<>();
        ArrayList<ContentProviderOperation> all = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) all.add(ContentProviderOperation.newInsert(MediaStore.Downloads.EXTERNAL_CONTENT_URI).withValues(values(names.get(i), dirs.get(i))).build());
        List<Uri> uris = new ArrayList<>();
        if (all.size() > 1) {
            try {
                for (ContentProviderResult r : ctx.getContentResolver().applyBatch(MediaStore.AUTHORITY, all)) if (r.uri != null) uris.add(r.uri);
            } catch (OperationApplicationException | RemoteException | RuntimeException e) {
                Log.w("Hop", "one at a time", e);
            }
        }
        boolean ok = uris.size() == names.size();
        note(uris, true);
        try {
            if (ok) for (Uri u : uris) out.add(new Out(u));
            else for (int i = 0; i < names.size(); i++) out.add(create(names.get(i), dirs.get(i), 0));
            return out;
        } catch (IOException | RuntimeException e) {
            for (Out o : out) o.close();
            for (Out o : out) if (!ok) uris.add(o.uri);
            throw e;
        } finally {
            if (!ok || out.size() < names.size()) {
                for (Uri u : uris) ctx.getContentResolver().delete(u, null, null);
                note(uris, false);
            }
        }
    }

    /** Shows many at once. */
    void finish(List<Out> all) {
        List<Uri> uris = new ArrayList<>();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        for (Out o : all) {
            o.close();
            uris.add(o.uri);
            ops.add(ContentProviderOperation.newUpdate(o.uri).withValue(MediaStore.MediaColumns.IS_PENDING, 0).build());
        }
        if (ops.isEmpty()) return;
        try {
            ctx.getContentResolver().applyBatch(MediaStore.AUTHORITY, ops);
        } catch (OperationApplicationException | RemoteException | RuntimeException e) {
            Log.w("Hop", "one at a time", e);
            for (Out o : all) o.finish();
        }
        note(uris, false);
    }

    private static ContentValues values(String name, String dir) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, Item.mime(name));
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, dir);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        return v;
    }

    /** Remembers half-saved files, so they can be removed if Android ends Hop in the middle of one. */
    private void note(Uri u, boolean add) {
        note(Collections.singletonList(u), add);
    }

    private synchronized void note(List<Uri> all, boolean add) {
        Set<String> s = new HashSet<>(prefs.getStringSet("half", Collections.emptySet()));
        for (Uri u : all) {
            if (add) s.add(u.toString());
            else s.remove(u.toString());
        }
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
