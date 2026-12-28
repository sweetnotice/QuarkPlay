package com.quarkplay.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/** 本地历史播放记录（SQLite，仅本机）；按分区（我的网盘 / 各预设）隔离保存。 */
public class HistoryStore extends SQLiteOpenHelper {
    private static final String DB = "quarkplay_history.db";
    private static final int VERSION = 3;
    private static HistoryStore instance;

    /** 「我的网盘」默认分区 key。 */
    public static final String PARTITION_DEFAULT = "";

    public static class Record {
        public String partition;
        public String fid;
        public String name;
        public String pdirFid;
        public long size;
        public String thumbnail;
        public long durationMs;
        public long positionMs;
        public long updatedAt;
    }

    private HistoryStore(Context ctx) {
        super(ctx.getApplicationContext(), DB, null, VERSION);
    }

    public static synchronized HistoryStore get(Context ctx) {
        if (instance == null) instance = new HistoryStore(ctx);
        return instance;
    }

    @Override public void onCreate(SQLiteDatabase db) {
        createTable(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 3) {
            // v3 起按分区隔离：旧库没有分区字段，直接重建（旧历史丢弃，各分区从空开始）
            db.execSQL("DROP TABLE IF EXISTS history");
            createTable(db);
        }
    }

    private static void createTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE history (" +
                "partition TEXT NOT NULL DEFAULT ''," +
                "fid TEXT NOT NULL," +
                "name TEXT NOT NULL," +
                "pdir_fid TEXT," +
                "size INTEGER DEFAULT 0," +
                "thumbnail TEXT DEFAULT ''," +
                "duration_ms INTEGER DEFAULT 0," +
                "position_ms INTEGER DEFAULT 0," +
                "updated_at INTEGER DEFAULT 0," +
                "PRIMARY KEY (partition, fid))");
    }

    private static String norm(String partition) {
        return partition == null ? PARTITION_DEFAULT : partition;
    }

    /** 插入或更新一条播放进度（同一视频在不同分区互不影响）。 */
    public void upsert(String partition, String fid, String name, String pdirFid, long size, String thumbnail,
                       long durationMs, long positionMs) {
        if (fid == null || fid.isEmpty()) return;
        String part = norm(partition);
        SQLiteDatabase db = getWritableDatabase();
        ContentValues v = new ContentValues();
        v.put("partition", part);
        v.put("fid", fid);
        v.put("name", name);
        v.put("pdir_fid", pdirFid == null ? "" : pdirFid);
        v.put("size", size);
        String thumb = thumbnail == null ? "" : thumbnail;
        if (thumb.isEmpty()) {
            // 进入播放页时可能没有列表缩略图：保留该分区已有封面，不要清空
            Record old = find(part, fid);
            if (old != null && old.thumbnail != null) thumb = old.thumbnail;
        }
        v.put("thumbnail", thumb);
        v.put("duration_ms", Math.max(0, durationMs));
        v.put("position_ms", Math.max(0, positionMs));
        v.put("updated_at", System.currentTimeMillis());
        db.insertWithOnConflict("history", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    /** 仅更新缩略图（该分区已有历史记录时补全，不改变播放时间/进度）。 */
    public void updateThumbnail(String partition, String fid, String thumbnail) {
        if (fid == null || fid.isEmpty()) return;
        ContentValues v = new ContentValues();
        v.put("thumbnail", thumbnail == null ? "" : thumbnail);
        getWritableDatabase().update("history", v, "partition=? AND fid=?",
                new String[]{norm(partition), fid});
    }

    /** 指定分区的最近播放（按时间倒序）。 */
    public List<Record> recent(String partition, int limit) {
        List<Record> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("history", null, "partition=?", new String[]{norm(partition)},
                null, null, "updated_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }

    /** 指定分区的全部最近播放（按时间倒序，不截断）。 */
    public List<Record> recentAll(String partition) {
        List<Record> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("history", null, "partition=?", new String[]{norm(partition)},
                null, null, "updated_at DESC")) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }

    public Record find(String partition, String fid) {
        if (fid == null) return null;
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("history", null, "partition=? AND fid=?",
                new String[]{norm(partition), fid}, null, null, null, "1")) {
            if (c.moveToFirst()) return read(c);
        }
        return null;
    }

    /** 指定分区内已看进度 0..1（无记录返回 -1）。 */
    public float progressOf(String partition, String fid) {
        Record r = find(partition, fid);
        if (r == null || r.durationMs <= 0) return -1f;
        return Math.min(1f, (float) r.positionMs / (float) r.durationMs);
    }

    public void remove(String partition, String fid) {
        getWritableDatabase().delete("history", "partition=? AND fid=?",
                new String[]{norm(partition), fid});
    }

    /** 清空指定分区的播放历史。 */
    public void clearPartition(String partition) {
        getWritableDatabase().delete("history", "partition=?", new String[]{norm(partition)});
    }

    /** 清空全部分区的播放历史。 */
    public void clearAll() {
        getWritableDatabase().delete("history", null, null);
    }

    private static Record read(Cursor c) {
        Record r = new Record();
        int pi = c.getColumnIndex("partition");
        r.partition = pi >= 0 ? c.getString(pi) : PARTITION_DEFAULT;
        if (r.partition == null) r.partition = PARTITION_DEFAULT;
        r.fid = c.getString(c.getColumnIndexOrThrow("fid"));
        r.name = c.getString(c.getColumnIndexOrThrow("name"));
        r.pdirFid = c.getString(c.getColumnIndexOrThrow("pdir_fid"));
        r.size = c.getLong(c.getColumnIndexOrThrow("size"));
        int ti = c.getColumnIndex("thumbnail");
        r.thumbnail = ti >= 0 ? c.getString(ti) : "";
        if (r.thumbnail == null) r.thumbnail = "";
        r.durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms"));
        r.positionMs = c.getLong(c.getColumnIndexOrThrow("position_ms"));
        r.updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"));
        return r;
    }
}
