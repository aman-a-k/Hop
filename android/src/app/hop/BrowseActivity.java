package app.hop;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Hop's own file browser. It does not depend on the system's file picker, which some phones leave out. */
public final class BrowseActivity extends Activity {
    /** Handed to the main screen directly: a long list of files does not fit in an Intent. */
    static List<Item> chosen;
    private static final int SYSTEM = 7;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService disk = Executors.newSingleThreadExecutor(), art = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> pics = new LruCache<>(120);
    private final Map<String, File> picked = new LinkedHashMap<>();
    private Ui ui;
    private LinearLayout page, chips, gate;
    private TextView title, empty, send;
    private EditText search;
    private ListView list;
    private List<File> files = new ArrayList<>();
    private File dir, root; // dir is null in the list of recent files
    private int load;
    private boolean look;

    static boolean allowed(Activity a) {
        return Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
                : a.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ui = new Ui(this);
        look = getIntent().getBooleanExtra("look", false);
        page = ui.column();
        setContentView(page);
        page.setFocusableInTouchMode(true); // so the keyboard stays away until the search field is tapped
        LinearLayout top = ui.line();
        top.setPadding(ui.dp(4), ui.dp(6), ui.dp(12), 0);
        top.addView(ui.iconButton(R.drawable.ic_back, "Back", this::up));
        title = ui.text("", 24, ui.ink, true);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.START);
        top.addView(title, ui.share(4));
        page.addView(top);

        search = new EditText(this);
        search.setHint("Search all files");
        search.setHintTextColor(ui.soft);
        search.setTextColor(ui.ink);
        search.setTextSize(16);
        search.setSingleLine();
        search.setBackground(ui.round(ui.sheet, 23));
        search.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        android.graphics.drawable.Drawable glass = getDrawable(R.drawable.ic_search);
        glass.setTint(ui.soft);
        glass.setBounds(0, 0, ui.dp(20), ui.dp(20));
        search.setCompoundDrawablesRelative(glass, null, null, null);
        search.setCompoundDrawablePadding(ui.dp(10));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                main.removeCallbacksAndMessages("search");
                main.postAtTime(BrowseActivity.this::reload, "search", android.os.SystemClock.uptimeMillis() + 250);
            }
        });
        LinearLayout.LayoutParams sp = ui.wide(6);
        sp.leftMargin = sp.rightMargin = ui.dp(16);
        page.addView(search, sp);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipToPadding(false);
        hs.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        chips = ui.line();
        hs.addView(chips);
        page.addView(hs, ui.wide(10));

        empty = ui.text("", 16, ui.soft, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(ui.dp(32), ui.dp(48), ui.dp(32), 0);
        page.addView(empty, ui.wide(0));
        list = new ListView(this);
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setPadding(ui.dp(8), ui.dp(6), ui.dp(8), ui.dp(12));
        list.setAdapter(adapter);
        page.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        gate = ui.column();
        page.addView(gate, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        send = ui.button("", true, this::finishPicking);
        LinearLayout.LayoutParams bp = ui.wide(6);
        bp.setMargins(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(14));
        page.addView(send, bp);
        if (b != null) {
            for (String p : b.getStringArrayList("picked")) picked.put(p, new File(p));
            if (b.getString("dir") != null) dir = new File(b.getString("dir"));
        }
        if (look) dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Hop");
        root = dir;
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putStringArrayList("picked", new ArrayList<>(new ArrayList<>(picked.keySet()).subList(0, Math.min(500, picked.size()))));
        if (dir != null) b.putString("dir", dir.getPath());
    }

    @Override protected void onResume() {
        super.onResume();
        boolean ok = allowed(this);
        for (int i = 1; i < page.getChildCount(); i++) page.getChildAt(i).setVisibility(ok ? View.VISIBLE : View.GONE);
        gate.setVisibility(ok ? View.GONE : View.VISIBLE);
        if (ok) {
            places();
            reload();
        } else gate();
    }

    @Override protected void onDestroy() {
        disk.shutdownNow();
        art.shutdownNow();
        super.onDestroy();
    }

    // ---------- permission ----------

    private void gate() {
        title.setText("Files");
        gate.removeAllViews();
        gate.setPadding(ui.dp(24), ui.dp(36), ui.dp(24), 0);
        gate.addView(ui.text("Let Hop show your files", 28, ui.ink, true));
        gate.addView(ui.text("Android asks for this once. On the next screen, turn on access for Hop, then come back here.", 16, ui.soft, false), ui.wide(10));
        gate.addView(ui.text("Hop only sends the files that you pick, and only to your Mac.", 16, ui.soft, false), ui.wide(8));
        gate.addView(ui.button("Allow access", true, this::ask), ui.wide(24));
        Intent i = system();
        if (i.resolveActivity(getPackageManager()) != null)
            gate.addView(ui.quiet("Use Android’s file picker instead", ui.link, () -> startActivityForResult(i, SYSTEM)), ui.wide(6));
    }

    private static Intent system() {
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    }

    private void ask() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 1);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent d) {
        super.onActivityResult(req, res, d);
        if (req != SYSTEM || res != RESULT_OK || d == null) return;
        // The main screen reads these like any other shared file.
        Intent r = new Intent().setData(d.getData()).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        r.setClipData(d.getClipData());
        setResult(RESULT_OK, r);
        chosen = null;
        finish();
    }

    // ---------- places ----------

    private void places() {
        chips.removeAllViews();
        chip("Recent", null);
        chip("Downloads", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS));
        chip("Documents", Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS));
        File st = Environment.getExternalStorageDirectory();
        chip("WhatsApp", new File(st, "Android/media/com.whatsapp/WhatsApp/Media"));
        chip("Camera", new File(st, "DCIM"));
        chip("Phone storage", st);
        if (Build.VERSION.SDK_INT >= 30) {
            for (StorageVolume v : ((StorageManager) getSystemService(STORAGE_SERVICE)).getStorageVolumes())
                if (!v.isPrimary() && v.getDirectory() != null) chip(v.getDescription(this), v.getDirectory());
        }
    }

    private void chip(String name, File to) {
        if (to != null && !to.isDirectory()) return;
        boolean here = search.length() == 0 && (to == null ? root == null : to.equals(root));
        TextView t = ui.text(name, 15, here ? Ui.WHITE : ui.ink, true);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(ui.dp(44));
        t.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        GradientDrawable g = ui.round(here ? ui.accent : ui.sheet, 22);
        t.setBackground(ui.press(g, 22));
        t.setSelected(here);
        Ui.tap(t, () -> {
            root = dir = to;
            if (search.length() > 0) search.setText("");
            places();
            reload();
        });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.rightMargin = ui.dp(8);
        chips.addView(t, p);
    }

    private void up() {
        if (search.length() > 0) {
            search.setText("");
            return;
        }
        if (dir != null && root != null && !dir.equals(root) && dir.getParentFile() != null) {
            dir = dir.getParentFile();
            reload();
        } else finish();
    }

    @Override public void onBackPressed() {
        up();
    }

    // ---------- the list ----------

    private void reload() {
        if (!allowed(this)) return;
        int mine = ++load;
        String q = search.getText().toString().trim();
        File d = dir;
        title.setText(look ? "From your Mac" : !q.isEmpty() ? "Search" : d == null ? "Choose files" : d.equals(Environment.getExternalStorageDirectory()) ? "Phone storage"
                : d.equals(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)) ? "Downloads" : d.getName());
        disk.execute(() -> {
            List<File> f = !q.isEmpty() ? media(q) : d == null ? media(null) : folder(d);
            main.post(() -> {
                if (mine != load) return;
                files = f;
                adapter.notifyDataSetChanged();
                list.setSelection(0);
                empty.setVisibility(f.isEmpty() ? View.VISIBLE : View.GONE);
                empty.setText(!q.isEmpty() ? "No file has “" + q + "” in its name." : d == null ? "No documents yet. Pick a place above." : "This folder is empty.");
            });
        });
        count();
    }

    private static List<File> folder(File d) {
        File[] f = d.listFiles((x, n) -> !n.startsWith("."));
        if (f == null) return new ArrayList<>();
        Map<File, Long> t = new java.util.HashMap<>();
        Map<File, Boolean> isDir = new java.util.HashMap<>();
        for (File x : f) {
            t.put(x, x.lastModified());
            isDir.put(x, x.isDirectory());
        }
        // Folders by name, then files with the newest first.
        Arrays.sort(f, (a, b) -> {
            boolean p = isDir.get(a), q = isDir.get(b);
            return p != q ? (p ? -1 : 1) : p ? a.getName().compareToIgnoreCase(b.getName()) : Long.compare(t.get(b), t.get(a));
        });
        return new ArrayList<>(Arrays.asList(f));
    }

    /** Newest documents, or every file whose name has the given words in it. */
    private List<File> media(String q) {
        List<File> out = new ArrayList<>();
        String sel = MediaStore.MediaColumns.SIZE + ">0 AND " + MediaStore.MediaColumns.MIME_TYPE + " IS NOT NULL", arg[] = null;
        if (q != null) {
            sel = MediaStore.MediaColumns.SIZE + ">0 AND " + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ? ESCAPE '\\'";
            arg = new String[]{"%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"};
        } else sel += " AND " + MediaStore.MediaColumns.MIME_TYPE + " NOT LIKE 'image/%' AND " + MediaStore.MediaColumns.MIME_TYPE + " NOT LIKE 'video/%'";
        try (Cursor c = getContentResolver().query(MediaStore.Files.getContentUri("external"), new String[]{MediaStore.MediaColumns.DATA}, sel, arg,
                MediaStore.MediaColumns.DATE_MODIFIED + " DESC")) {
            while (c != null && c.moveToNext() && out.size() < 300) {
                File f = new File(c.getString(0));
                if (!f.getPath().contains("/.") && f.isFile()) out.add(f);
            }
        } catch (RuntimeException e) {
            android.util.Log.w("Hop", "list", e);
        }
        return out;
    }

    private static int icon(File f, boolean isDir) {
        if (isDir) return R.drawable.ic_folder;
        String m = Item.mime(f.getName());
        return m.startsWith("image/") ? R.drawable.ic_photos : m.startsWith("video/") ? R.drawable.ic_video : m.startsWith("audio/") ? R.drawable.ic_music
                : m.startsWith("text/") ? R.drawable.ic_text : R.drawable.ic_files;
    }

    private final class Line extends LinearLayout {
        final ImageView mark, box;
        final TextView name, info;
        File file;

        Line() {
            super(BrowseActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(ui.dp(66));
            setPadding(ui.dp(8), ui.dp(8), 0, ui.dp(8));
            mark = new ImageView(getContext());
            mark.setBackground(ui.round(ui.sheet, 11));
            mark.setClipToOutline(true);
            addView(mark, new LayoutParams(ui.dp(46), ui.dp(46)));
            LinearLayout w = ui.column();
            name = ui.text("", 16, ui.ink, true);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            info = ui.text("", 14, ui.soft, false);
            info.setSingleLine();
            w.addView(name);
            w.addView(info);
            addView(w, ui.share(12));
            box = new ImageView(getContext());
            box.setImageResource(R.drawable.ic_check);
            LinearLayout hit = ui.line();
            hit.setGravity(Gravity.CENTER);
            hit.addView(box, new LayoutParams(ui.dp(28), ui.dp(28)));
            box.setPadding(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5));
            addView(hit, new LayoutParams(ui.dp(52), ui.dp(52)));
            hit.setVisibility(look ? GONE : VISIBLE);
            hit.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            hit.setOnClickListener(v -> toggle(file));
        }

        void show(File f) {
            file = f;
            boolean isDir = f.isDirectory(), in = picked.containsKey(f.getPath());
            name.setText(f.getName());
            CharSequence when = DateUtils.getRelativeTimeSpanString(f.lastModified(), System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS);
            info.setText(isDir ? "Folder" : Ui.size(f.length()) + ", " + when);
            mark.setScaleType(ImageView.ScaleType.CENTER);
            mark.setImageTintList(android.content.res.ColorStateList.valueOf(isDir ? ui.accent : ui.soft));
            mark.setImageResource(icon(f, isDir));
            GradientDrawable g = ui.round(in ? ui.accent : 0, 14);
            if (!in) g.setStroke(ui.dp(2), ui.soft);
            box.setBackground(g);
            box.setImageTintList(android.content.res.ColorStateList.valueOf(in ? Ui.WHITE : 0));
            setBackground(ui.press(in ? ui.round(ui.sheet, 14) : null, 14));
            setContentDescription(f.getName() + ", " + info.getText() + (in ? ", selected" : ""));
            if (!isDir) art(f);
        }

        void art(File f) {
            Item it = Item.of(f, "");
            if (!it.isMedia()) return;
            String k = f.getPath() + f.lastModified();
            Bitmap b = pics.get(k);
            if (b != null) {
                paint(b);
                return;
            }
            art.execute(() -> {
                if (file != f) return;
                Bitmap x = it.picture(BrowseActivity.this, ui.dp(46));
                if (x == null) return;
                pics.put(k, x);
                main.post(() -> {
                    if (file == f) paint(x);
                });
            });
        }

        void paint(Bitmap b) {
            mark.setImageTintList(null);
            mark.setScaleType(ImageView.ScaleType.CENTER_CROP);
            mark.setImageBitmap(b);
        }
    }

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() {
            return files.size();
        }
        @Override public Object getItem(int i) {
            return files.get(i);
        }
        @Override public long getItemId(int i) {
            return i;
        }
        @Override public View getView(int i, View v, ViewGroup p) {
            Line l = v == null ? new Line() : (Line) v;
            File f = files.get(i);
            l.show(f);
            Ui.tap(l, () -> open(f));
            l.setOnLongClickListener(look ? null : x -> {
                toggle(f);
                return true;
            });
            return l;
        }
    };

    private void open(File f) {
        if (f.isDirectory()) {
            if (search.length() > 0) search.setText("");
            if (root == null) root = f.getParentFile();
            dir = f;
            reload();
        } else if (!look) toggle(f);
        else {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(HopFiles.uri(f), Item.mime(f.getName())).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (ActivityNotFoundException e) {
                android.widget.Toast.makeText(this, "No app on this phone opens that.", android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    private void toggle(File f) {
        if (picked.remove(f.getPath()) == null) picked.put(f.getPath(), f);
        adapter.notifyDataSetChanged();
        count();
    }

    private void count() {
        send.setVisibility(picked.isEmpty() ? View.GONE : View.VISIBLE);
        long s = 0;
        int dirs = 0;
        for (File f : picked.values()) {
            if (f.isDirectory()) dirs++;
            else s += f.length();
        }
        int n = picked.size() - dirs;
        String w = (n > 0 ? n + (n == 1 ? " file" : " files") : "") + (n > 0 && dirs > 0 ? " and " : "") + (dirs > 0 ? dirs + (dirs == 1 ? " folder" : " folders") : "");
        send.setText("Send " + w + (n > 0 && dirs == 0 ? ", " + Ui.size(s) : ""));
    }

    private void finishPicking() {
        send.setEnabled(false);
        List<File> ps = new ArrayList<>(picked.values());
        boolean flat = getIntent().getBooleanExtra("bluetooth", false);
        disk.execute(() -> {
            List<Item> out = new ArrayList<>();
            for (File f : ps) {
                if (f.isDirectory()) walk(f, f.getName() + "/", out);
                else if (f.isFile()) out.add(Item.of(f, ""));
            }
            if (flat) for (Item i : out) i.rel = "";
            main.post(() -> {
                send.setEnabled(true);
                if (out.isEmpty() || out.size() > 20000) {
                    empty.setText(out.isEmpty() ? "There are no files in what you picked." : "That is more than 20,000 files. Pick fewer at once.");
                    empty.setVisibility(View.VISIBLE);
                    return;
                }
                chosen = out;
                setResult(RESULT_OK);
                finish();
            });
        });
    }

    private static void walk(File d, String rel, List<Item> out) {
        File[] fs = d.listFiles();
        if (fs == null || out.size() > 20000) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) walk(f, rel + f.getName() + "/", out);
            else out.add(Item.of(f, rel + f.getName()));
        }
    }
}
