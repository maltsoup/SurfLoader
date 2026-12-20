package dev.surfloader.bootstrap;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.util.Log;

/**
 * Minimal ContentProvider injected into the patched APK manifest.
 *
 * <p>The Android runtime instantiates all manifest-declared providers while the
 * process starts, before the game's launcher activity runs. Loading
 * libsurfloader.so here gives the native loader a head start so it can wait
 * for libunity.so / libil2cpp.so and initialize mods as soon as they are mapped.
 *
 * <p>This class is deliberately tiny: it is compiled once into bootstrap.dex
 * and never needs to reference the manager app. Renaming the package in the
 * manifest does not affect this class name; the JNI entry point is matched to
 * {@code Java_dev_surfloader_bootstrap_BootstrapProvider_start}.
 */
public final class BootstrapProvider extends ContentProvider {
    private static final String TAG = "SurfLoader";

    static {
        System.loadLibrary("surfloader");
    }

    private static native void start(Context context);

    @Override
    public boolean onCreate() {
        Context context = getContext();
        if (context == null) {
            Log.w(TAG, "BootstrapProvider has no context");
            return true;
        }
        try {
            Context app = context.getApplicationContext();
            start(app != null ? app : context);
        } catch (Throwable t) {
            // Never crash the game process because of the loader.
            Log.e(TAG, "failed to start SurfLoader", t);
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
