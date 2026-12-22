package org.haipro.liveos.floatqa;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import java.util.Arrays;
import org.json.JSONException;
import org.json.JSONObject;

/** One setting, one source of truth for the activity, the QA driver and the shell. */
public final class GenerationSettings extends ContentProvider {
    static final Uri URI = Uri.parse("content://org.haipro.liveos.floatqa.settings/generation");
    static final String MODE = "mode", ON_DEMAND = "on_demand", PARALLEL = "parallel";
    private static final String[] COLUMNS = {MODE};

    @Override public boolean onCreate() { return true; }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("generation", Context.MODE_PRIVATE);
    }

    static String read(Context c) {
        return PARALLEL.equals(prefs(c).getString(MODE, ON_DEMAND)) ? PARALLEL : ON_DEMAND;
    }

    private static synchronized void write(Context c, String mode) {
        if (!ON_DEMAND.equals(mode) && !PARALLEL.equals(mode))
            throw new IllegalArgumentException("Expected mode=on_demand or mode=parallel");
        String old = read(c);
        if (mode.equals(old)) return;
        if (!prefs(c).edit().putString(MODE, mode).commit()) {
            prefs(c).edit().putString(MODE, old).apply();
            throw new IllegalStateException("Could not persist generation mode");
        }
        c.getContentResolver().notifyChange(URI, null);
    }

    private boolean allowed(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID || uid == Process.myUid()) return true;
        Context c = requireContext();
        if (c.getPackageManager().checkSignatures(Process.SYSTEM_UID, uid) == PackageManager.SIGNATURE_MATCH)
            return true;
        if (uid < Process.FIRST_APPLICATION_UID) return false;
        long token = Binder.clearCallingIdentity();
        try {
            String arg = new JSONObject().put("uid", uid).put("scope", "taku.control").toString();
            Bundle reply = c.getContentResolver().call(Uri.parse("content://org.agentos.assistant.permissions"),
                    "check", arg, null);
            if (reply == null) return false;
            JSONObject result = new JSONObject(reply.getString("result", "{}"));
            return result.optBoolean("ok") && result.optBoolean("allowed");
        } catch (RuntimeException | JSONException unavailable) {
            return false;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void check(Uri uri, String where, String[] args) {
        if (!allowed(Binder.getCallingUid())) throw new SecurityException("Generation setting access denied");
        if (!URI.equals(uri) || where != null || args != null)
            throw new IllegalArgumentException("Only " + URI + " without filters is supported");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        check(uri, selection, args);
        if (sort != null || (projection != null && !Arrays.equals(COLUMNS, projection)))
            throw new IllegalArgumentException("Only the mode column is supported");
        MatrixCursor result = new MatrixCursor(COLUMNS, 1);
        result.addRow(new Object[]{read(requireContext())});
        result.setNotificationUri(requireContext().getContentResolver(), URI);
        return result;
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        check(uri, selection, args);
        if (values == null || values.size() != 1 || !(values.get(MODE) instanceof String mode))
            throw new IllegalArgumentException("Supply only the mode string");
        write(requireContext(), mode);
        return 1;
    }

    @Override public String getType(Uri uri) {
        return URI.equals(uri) ? "vnd.android.cursor.item/vnd.org.haipro.liveos.floatqa.generation" : null;
    }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
}
