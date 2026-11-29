package org.connectease.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

/** Owns the existing preferences in the monitor process; SharedPreferences is not multiprocess-safe. */
public final class MonitorStateProvider extends ContentProvider {
    static final String AUTHORITY_SUFFIX = ".monitor-state";
    static final String SEALED_AUTH = "sealed_auth";
    static final String TARGET_SSID = "target_ssid";
    static final String ENABLED = "monitor_enabled";
    static final String STATUS = "status";
    static final String LISTENING = "listening";
    static final String OK = "ok";
    static final String READ_SETTINGS = "read_settings";
    static final String SAVE_SETTINGS = "save_settings";
    static final String READ_MONITOR = "read_monitor";
    static final String SET_ENABLED = "set_enabled";
    static final String SET_STATUS = "set_status";

    private SharedPreferences prefs;

    @Override
    public boolean onCreate() {
        prefs = getContext().getSharedPreferences("connectease_private", Context.MODE_PRIVATE);
        return true;
    }

    @Override
    public synchronized Bundle call(String method, String arg, Bundle extras) {
        if (Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("Monitor state is private to this app");
        }
        Bundle result = new Bundle();
        switch (method) {
            case READ_SETTINGS:
                result.putString(TARGET_SSID, prefs.getString(TARGET_SSID, "AUST_Student"));
                result.putString(SEALED_AUTH, prefs.getString(SEALED_AUTH, null));
                break;
            case SAVE_SETTINGS:
                result.putBoolean(OK, prefs.edit()
                        .putString(TARGET_SSID, extras.getString(TARGET_SSID))
                        .putString(SEALED_AUTH, extras.getString(SEALED_AUTH))
                        .commit());
                break;
            case READ_MONITOR:
                result.putBoolean(ENABLED, prefs.getBoolean(ENABLED, false));
                result.putBoolean(LISTENING, MonitorService.isListening());
                result.putString(STATUS, prefs.getString(STATUS, "尚未开启自动认证"));
                break;
            case SET_ENABLED:
                // Persist the user's choice before the caller starts/stops the service or exits.
                result.putBoolean(OK, prefs.edit()
                        .putBoolean(ENABLED, extras.getBoolean(ENABLED))
                        .putString(STATUS, extras.getString(STATUS))
                        .commit());
                break;
            case SET_STATUS:
                // Don't let an in-flight service event overwrite the user's stop status.
                if (!extras.getBoolean(ENABLED) || prefs.getBoolean(ENABLED, false)) {
                    prefs.edit().putString(STATUS, extras.getString(STATUS)).apply();
                }
                break;
            default:
                throw new UnsupportedOperationException("Unknown monitor state operation");
        }
        return result;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String getType(Uri uri) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
