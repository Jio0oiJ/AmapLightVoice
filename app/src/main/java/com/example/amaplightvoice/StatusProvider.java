package com.example.amaplightvoice;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriMatcher;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;

/**
 * 双向状态通道：
 *  - /status   : HookMain(高德进程) 写入状态，UI 轮询读取。
 *  - /config   : UI 写入用户勾选配置 / 车机互联开关，HookMain 轮询读取。
 *  - /streams  : HookMain 写入"所有数据流"聚合表，UI 数据流管理页读取。
 */
public final class StatusProvider extends ContentProvider {
    public static final String AUTHORITY = "com.example.amaplightvoice.status";
    public static final Uri STATUS_URI = Uri.parse("content://" + AUTHORITY + "/status");
    public static final Uri CONFIG_URI = Uri.parse("content://" + AUTHORITY + "/config");
    public static final Uri STREAMS_URI = Uri.parse("content://" + AUTHORITY + "/streams");

    private static final String PREFS = "module_status";
    private static final String PREFS_CONFIG = "module_config";
    private static final UriMatcher MATCHER = new UriMatcher(UriMatcher.NO_MATCH);
    private static final int M_STATUS = 1;
    private static final int M_CONFIG = 2;
    private static final int M_STREAMS = 3;

    private static final String[] STATUS_COLS = new String[]{
            "install", "event", "speak", "detail", "events", "lightRaw", "tick"
    };
    private static final String[] CONFIG_COLS = new String[]{
            "selected", "carMode", "speakEnabled", "voiceMode", "allStreams",
            "clockOffsetMode", "clockOffsetSec", "gpsSpeedGate", "gpsSpeedLimitKmh"
    };
    private static final String[] STREAMS_COLS = new String[]{
            "catalog", "tick"
    };

    static {
        MATCHER.addURI(AUTHORITY, "status", M_STATUS);
        MATCHER.addURI(AUTHORITY, "config", M_CONFIG);
        MATCHER.addURI(AUTHORITY, "streams", M_STREAMS);
    }

    private SharedPreferences prefs;
    private SharedPreferences cfgPrefs;

    @Override
    public boolean onCreate() {
        prefs = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        cfgPrefs = getContext().getSharedPreferences(PREFS_CONFIG, Context.MODE_PRIVATE);
        return true;
    }

    private SharedPreferences storeFor(Uri uri) {
        return MATCHER.match(uri) == M_CONFIG ? cfgPrefs : prefs;
    }

    @Override
    public Cursor query(Uri uri, String[] projection,
                        String selection, String[] selectionArgs,
                        String sortOrder) {
        switch (MATCHER.match(uri)) {
            case M_STATUS:
                return row(uri, STATUS_COLS, 0);
            case M_CONFIG:
                return row(uri, CONFIG_COLS, -1);
            case M_STREAMS:
                return row(uri, STREAMS_COLS, -1);
            default:
                return null;
        }
    }

    private Cursor row(Uri uri, String[] cols, int firstIndexDefault) {
        SharedPreferences store = storeFor(uri);
        MatrixCursor c = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            String def = (i == firstIndexDefault) ? "未收到模块上报" : "";
            row[i] = store.getString(cols[i], def);
        }
        c.addRow(row);
        return c;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        if (MATCHER.match(uri) == UriMatcher.NO_MATCH) return null;
        SharedPreferences.Editor e = storeFor(uri).edit();
        for (String key : values.keySet()) {
            String v = values.getAsString(key);
            if (v != null) e.putString(key, v);
        }
        e.apply();
        // UI 用每秒轮询，无 ContentObserver 注册，notifyChange 是无效开销
        return uri;
    }

    @Override
    public int update(Uri uri, ContentValues values,
                      String selection, String[] selectionArgs) {
        insert(uri, values);
        return 1;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        if (MATCHER.match(uri) == UriMatcher.NO_MATCH) return 0;
        // install 只在 Application.onCreate 上报一次，全清后首页会永久显示
        // “未收到模块上报”，直到高德重启。清除统计时保留这一项。
        SharedPreferences store = storeFor(uri);
        String install = store.getString("install", null);
        SharedPreferences.Editor e = store.edit().clear();
        if (install != null) e.putString("install", install);
        e.apply();
        return 1;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/com.example.amaplightvoice.status";
    }
}
