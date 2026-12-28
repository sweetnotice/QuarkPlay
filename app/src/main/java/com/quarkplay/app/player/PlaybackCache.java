package com.quarkplay.app.player;

import android.content.Context;
import android.net.Uri;

import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.TransferListener;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;

import java.io.File;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 直链字节级本地磁盘缓存单例（进程内唯一，避免 SimpleCache 同目录重复加锁）。
 * 附带诊断计数：实际上游网络读字节 / HTTP open 次数 / 缓存忽略次数，供诊断页定位缓冲原因。
 */
public final class PlaybackCache {
    private static final long MAX_BYTES = 512L * 1024 * 1024; // LRU 上限 512MB
    private static SimpleCache instance;

    private static final AtomicLong upstreamReadBytes = new AtomicLong();
    private static final AtomicLong upstreamOpenCount = new AtomicLong();
    private static final AtomicLong cacheIgnoredCount = new AtomicLong();

    private PlaybackCache() { }

    public static synchronized SimpleCache get(Context context) {
        if (instance == null) {
            Context app = context.getApplicationContext();
            // v1.0.30 曾把非HLS转码MP4与原画共用 fid 键写入旧目录（跨源字节混串），升级后清掉旧目录并启用隔离目录
            deleteQuietly(new File(app.getCacheDir(), "playback_byte_cache"));
            File dir = new File(app.getCacheDir(), "playback_byte_cache_v2");
            instance = new SimpleCache(dir, new LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                    new StandaloneDatabaseProvider(app));
        }
        return instance;
    }

    private static void deleteQuietly(File f) {
        if (f == null || !f.exists()) return;
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) deleteQuietly(k);
            }
            f.delete();
        } catch (Exception ignored) { }
    }

    public static CacheDataSource.Factory buildDataSourceFactory(Context context, DataSource.Factory upstreamFactory) {
        return new CacheDataSource.Factory()
                .setCache(get(context))
                .setUpstreamDataSourceFactory(new DataSource.Factory() {
                    @Override public DataSource createDataSource() {
                        return new CountingUpstreamSource(upstreamFactory.createDataSource());
                    }
                })
                .setEventListener(new CacheDataSource.EventListener() {
                    @Override public void onCachedBytesRead(long cacheSizeBytes, long cachedBytesRead) { }
                    @Override public void onCacheIgnored(int reason) { cacheIgnoredCount.incrementAndGet(); }
                })
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
    }

    public static String statsSummary() {
        return String.format(java.util.Locale.US, "上游联网读 %.1f MB / HTTP open %d 次 / 缓存忽略 %d 次",
                upstreamReadBytes.get() / 1048576.0, upstreamOpenCount.get(), cacheIgnoredCount.get());
    }

    /** 包装上游 DataSource 统计真实从网络读到的字节数和打开连接次数。 */
    private static final class CountingUpstreamSource implements DataSource {
        private final DataSource inner;
        CountingUpstreamSource(DataSource inner) { this.inner = inner; }

        @Override public long open(androidx.media3.datasource.DataSpec dataSpec) throws java.io.IOException {
            upstreamOpenCount.incrementAndGet();
            return inner.open(dataSpec);
        }
        @Override public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            int n = inner.read(buffer, offset, length);
            if (n > 0) upstreamReadBytes.addAndGet(n);
            return n;
        }
        @Override public void close() throws java.io.IOException { inner.close(); }
        @Override public Uri getUri() { return inner.getUri(); }
        @Override public void addTransferListener(TransferListener transferListener) { inner.addTransferListener(transferListener); }
    }
}
