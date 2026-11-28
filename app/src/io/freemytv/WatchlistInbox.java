package io.freemytv;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Map;

/**
 * Where tools/suggest.py writes watchlist.json when the TV doesn't let adb into the app's external folder
 * (Android 11, and Fire OS 8 on it): `adb exec-in content write --uri
 * content://io.freemytv.watchlist/watchlist.json?size=<bytes>`. `content query --uri
 * content://io.freemytv.watchlist/status` lists what's on the row and what's held out (tools/suggest.py status),
 * so the assistant's file can be synced. Only adb's shell (or root) may write or read; the JSON is imported
 * (and deleted) the next time the home screen opens.
 */
public class WatchlistInbox extends ContentProvider {
    /** adb's shell (Process.SHELL_UID, which the SDK only names from Android 10). */
    private static final int SHELL_UID = 2000;

    private static final String NAME = "watchlist.json";

    @Override public boolean onCreate() {
        return true;
    }

    private static void allow() {
        int caller = Binder.getCallingUid();
        if (caller != SHELL_UID && caller != 0) throw new SecurityException("only adb reads the watchlist");
    }

    /** What tools/suggest.py says it sends (?size=), or -1 (then any clean close keeps it). */
    private static long size(Uri uri) {
        try {
            return Long.parseLong(uri.getQueryParameter("size"));
        } catch (NumberFormatException e) {   // also when there's none
            return -1;
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        allow();
        String name = uri.getLastPathSegment();
        if (!NAME.equals(name) || !mode.contains("w")) {
            throw new FileNotFoundException("watchlist only: content://io.freemytv.watchlist/watchlist.json");
        }
        File in = Watchlist.privateInbox(getContext());
        if (!in.isDirectory() && !in.mkdirs()) throw new FileNotFoundException("can't create " + in);
        long expected = size(uri);
        // Written under a hidden name (an import meanwhile leaves it alone) and named only once all of it came: a send
        // cut short (Ctrl-C, Wi-Fi) also closes cleanly.
        File part = new File(in, "." + NAME), done = new File(in, NAME);
        try {
            return ParcelFileDescriptor.open(part, ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE
                    | ParcelFileDescriptor.MODE_TRUNCATE, new Handler(Looper.getMainLooper()), e -> {
                        boolean whole = e == null && (expected < 0 || part.length() == expected);
                        if (!whole || !part.renameTo(done)) part.delete();
                    });
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        allow();
        if (!"status".equals(uri.getLastPathSegment())) return null;
        MatrixCursor out = new MatrixCursor(new String[] {"key", "state"});
        for (Map.Entry<String, String> e : Watchlist.status(getContext()).entrySet()) {
            out.addRow(new Object[] {e.getKey(), e.getValue()});
        }
        return out;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
