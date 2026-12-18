package com.arvex.samdrop.store;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import com.arvex.samdrop.util.Logs;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Where received files end up.
 *
 * <p>A transfer is first written into the app's private incoming directory (no permission needed,
 * works while the screen is off), then copied into the public {@code Download/SamDrop} collection
 * through MediaStore so that Gallery/Files can see it. The public copy is what the UI opens.
 */
public final class TransferStore {

    private static final String PREFS = "samdrop.transfers";
    private static final String KEY = "items";
    private static final AtomicInteger SEQ = new AtomicInteger();

    public static final class Transfer {
        public String name;
        public long size;
        public long time;
        public String localPath;
        public String uri;
        public String source;

        JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("name", name);
            o.put("size", size);
            o.put("time", time);
            o.put("path", localPath);
            o.put("uri", uri);
            o.put("source", source);
            return o;
        }

        static Transfer fromJson(JSONObject o) {
            Transfer t = new Transfer();
            t.name = o.optString("name", "file");
            t.size = o.optLong("size", 0);
            t.time = o.optLong("time", 0);
            t.localPath = o.optString("path", "");
            t.uri = o.optString("uri", "");
            t.source = o.optString("source", "");
            return t;
        }
    }

    private final Context context;
    private final SharedPreferences prefs;

    public TransferStore(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public File incomingDir() {
        File dir = new File(context.getExternalFilesDir(null), "incoming");
        if (!dir.exists() && !dir.mkdirs()) {
            dir = new File(context.getFilesDir(), "incoming");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    /** Allocates a collision-free file inside the incoming directory. */
    public File newIncomingFile(String suggestedName) {
        String name = sanitizeName(suggestedName);
        File dir = incomingDir();
        File candidate = new File(dir, name);
        if (candidate.exists()) {
            String base = name;
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0) {
                base = name.substring(0, dot);
                ext = name.substring(dot);
            }
            candidate = new File(dir, base + "-" + SEQ.incrementAndGet() + ext);
        }
        return candidate;
    }

    public static String sanitizeName(String raw) {
        String name = raw == null ? "file" : raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\p{Cntrl}]", "").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "file";
        if (name.length() > 120) {
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0 && name.length() - dot < 12) ext = name.substring(dot);
            name = name.substring(0, Math.min(100, name.length())) + ext;
        }
        return name;
    }

    public static String guessMime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            String ext = name.substring(dot + 1).toLowerCase(Locale.US);
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    /** Records a file that was just written by the receiver. */
    public Transfer register(File file, String source) {
        Transfer t = new Transfer();
        t.name = file.getName();
        t.size = file.length();
        t.time = System.currentTimeMillis();
        t.localPath = file.getAbsolutePath();
        t.source = source;
        t.uri = publishToDownloads(file);
        List<Transfer> all = all();
        all.add(0, t);
        save(all);
        return t;
    }

    public List<Transfer> all() {
        String raw = prefs.getString(KEY, "[]");
        List<Transfer> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(Transfer.fromJson(arr.getJSONObject(i)));
            }
        } catch (JSONException e) {
            Logs.i("store", "could not read transfer index: " + e.getMessage());
        }
        return out;
    }

    public void clear() {
        prefs.edit().putString(KEY, "[]").apply();
    }

    private void save(List<Transfer> transfers) {
        JSONArray arr = new JSONArray();
        for (Transfer t : transfers) {
            try {
                arr.put(t.toJson());
            } catch (JSONException ignored) {
            }
        }
        prefs.edit().putString(KEY, arr.toString()).apply();
    }

    /** Copies a received file into Download/SamDrop. Returns a content:// or file:// URI string. */
    private String publishToDownloads(File file) {
        String mime = guessMime(file.getName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentResolver resolver = context.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, file.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SamDrop");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = null;
            try {
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return "file://" + file.getAbsolutePath();
                try (InputStream in = new FileInputStream(file);
                     OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) throw new IOException("no output stream");
                    copy(in, out);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                resolver.update(uri, done, null, null);
                Logs.i("store", "published " + file.getName() + " to " + uri);
                return uri.toString();
            } catch (Exception e) {
                Logs.i("store", "could not publish " + file.getName() + ": " + e.getMessage());
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                }
                return "file://" + file.getAbsolutePath();
            }
        }
        File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File target = new File(new File(downloads, "SamDrop"), file.getName());
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                return "file://" + file.getAbsolutePath();
            }
            try (InputStream in = new FileInputStream(file);
                 OutputStream out = new FileOutputStream(target)) {
                copy(in, out);
            }
            return "file://" + target.getAbsolutePath();
        } catch (IOException e) {
            Logs.i("store", "could not copy to Downloads: " + e.getMessage());
            return "file://" + file.getAbsolutePath();
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }
}
