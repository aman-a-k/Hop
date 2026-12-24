package app.hop;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/** Lets the phone's Bluetooth app read a file that was chosen in Hop's own browser. Nothing else has access. */
public final class HopFiles extends ContentProvider {
    static Uri uri(File f) {
        return new Uri.Builder().scheme("content").authority("app.hop.files").appendPath(f.getPath()).build();
    }

    private static File file(Uri u) {
        return new File(u.getPathSegments().get(0));
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(file(u), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri u, String[] cols, String s, String[] a, String o) {
        if (cols == null) cols = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] v = new Object[cols.length];
        for (int i = 0; i < v.length; i++) {
            if (cols[i].equals(OpenableColumns.DISPLAY_NAME)) v[i] = file(u).getName();
            else if (cols[i].equals(OpenableColumns.SIZE)) v[i] = file(u).length();
        }
        c.addRow(v);
        return c;
    }

    @Override public String getType(Uri u) {
        return Item.mime(file(u).getName());
    }

    @Override public Uri insert(Uri u, ContentValues v) {
        throw new UnsupportedOperationException();
    }

    @Override public int delete(Uri u, String s, String[] a) {
        throw new UnsupportedOperationException();
    }

    @Override public int update(Uri u, ContentValues v, String s, String[] a) {
        throw new UnsupportedOperationException();
    }
}
