package com.quarkplay.app.net;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.widget.ImageView;

import com.quarkplay.app.SettingsStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 夸克网盘列表缩略图加载器。
 * 列表项 thumbnail 指向 drive-pc.quark.cn 自家接口，必须带账号 Cookie + API UA + Referer；
 * 仅对夸克域名携带 Cookie（响应里的地址是外部数据，不把登录态发给其他域名）。
 * 内存 LruCache + 磁盘缓存（cacheDir/thumbs）避免列表滚动反复拉图。
 */
public class ThumbnailLoader {
    private static final String AUTH_HOST = "drive-pc.quark.cn";
    private static final String REFERER = "https://pan.quark.cn/";
    private static final long DISK_MAX_BYTES = 64L * 1024 * 1024;
    private static final int MAX_EDGE_PX = 360;
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private static ThumbnailLoader instance;

    private final OkHttpClient http;
    private final SettingsStore settings;
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> mem;
    private final File diskDir;
    private final File tmpDir;

    private ThumbnailLoader(Context ctx) {
        settings = SettingsStore.get(ctx);
        http = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build();
        File cache = new File(ctx.getApplicationContext().getCacheDir(), "thumbs");
        diskDir = new File(cache, "img");
        tmpDir = new File(cache, "tmp");
        diskDir.mkdirs();
        tmpDir.mkdirs();
        int memBytes = (int) Math.min(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8);
        mem = new LruCache<String, Bitmap>(Math.max(4 * 1024 * 1024, memBytes)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getAllocationByteCount();
            }
        };
    }

    public static synchronized ThumbnailLoader get(Context ctx) {
        if (instance == null) instance = new ThumbnailLoader(ctx);
        return instance;
    }

    /**
     * 按 fid 拼夸克视频缩略图地址（最近播放历史里没有存到 thumbnail 时的兜底）。
     * 实测接口：GET /1/clouddrive/file/video/thumbnail?fid=… 返回 webp（带 Cookie + UA + Referer）。
     * 注意不是 /1/clouddrive/file/thumbnail（那个会 412）。
     */
    public static String urlForFid(String fid) {
        if (fid == null || fid.isEmpty()) return "";
        return QuarkClient.API_BASE + "/1/clouddrive/file/video/thumbnail?fid="
                + android.net.Uri.encode(fid);
    }

    /**
     * 绑定到 ImageView：有缓存立即显示，否则异步加载成功后显示；
     * 失败/无图时不显示（ImageView 保持 GONE，由底层文件图标兜底）。
     * view 的 tag 用于在复用时丢弃过期回调。
     */
    public void bind(final ImageView iv, final String url) {
        bind(iv, url, true);
    }

    /**
     * 绑定到 ImageView。
     * collapseWhileLoading=true（列表行）：加载前 GONE，底层图标始终可见，成功后覆盖；
     * collapseWhileLoading=false（起播封面）：加载前保持可见但透明，失败时移除遮罩。
     */
    public void bind(final ImageView iv, final String url, final boolean collapseWhileLoading) {
        final String u = QuarkClient.normalizeThumbnail(url);
        if (u.isEmpty()) {
            iv.setTag(null);
            iv.setVisibility(View.GONE);
            return;
        }
        final String tag = "thumb:" + u;
        iv.setTag(tag);
        Bitmap cached = mem.get(u);
        if (cached != null) {
            iv.setImageBitmap(cached);
            iv.setAlpha(1f);
            iv.setVisibility(View.VISIBLE);
            return;
        }
        if (collapseWhileLoading) {
            iv.setVisibility(View.GONE);
        } else {
            iv.setVisibility(View.VISIBLE);
            iv.setAlpha(0f);
        }
        io.execute(() -> {
            final Bitmap b = loadSync(u);
            main.post(() -> {
                if (!tag.equals(iv.getTag())) return;
                if (b != null) {
                    iv.setImageBitmap(b);
                    iv.setAlpha(1f);
                    iv.setVisibility(View.VISIBLE);
                } else if (!collapseWhileLoading) {
                    // 封面加载失败：移除透明遮罩，避免一直盖在播放画面上
                    iv.setVisibility(View.GONE);
                }
            });
        });
    }

    /** 同步读取（子线程）：内存 → 磁盘 → 网络；失败返回 null。 */
    private Bitmap loadSync(String u) {
        Bitmap cached = mem.get(u);
        if (cached != null) return cached;
        File f = diskFile(u);
        if (f.exists() && f.length() > 0) {
            Bitmap b = decodeFile(f);
            if (b != null) { mem.put(u, b); return b; }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        byte[] data = fetch(u);
        if (data == null) return null;
        Bitmap b = decode(data);
        if (b == null) return null;
        mem.put(u, b);
        writeDisk(f, data);
        return b;
    }

    private byte[] fetch(String url) {
        try {
            String cookie = settings.getCookie();
            boolean authHost = hostOf(url).equalsIgnoreCase(AUTH_HOST);
            Request.Builder rb = new Request.Builder()
                    .url(url)
                    .header("User-Agent", QuarkClient.UA_API)
                    .header("Referer", REFERER)
                    .header("Origin", "https://pan.quark.cn");
            if (authHost && QuarkClient.looksLikeCookie(cookie)) rb.header("Cookie", cookie);
            try (Response resp = http.newCall(rb.get().build()).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                byte[] bytes = resp.body().bytes();
                if (bytes.length == 0 || bytes.length > MAX_BYTES) return null;
                return bytes;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static String hostOf(String url) {
        try {
            String h = new URI(url).getHost();
            return h == null ? "" : h;
        } catch (Exception e) {
            return "";
        }
    }

    private static Bitmap decode(byte[] data) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= MAX_EDGE_PX
                    || bounds.outHeight / (sample * 2) >= MAX_EDGE_PX) sample *= 2;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            opt.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opt);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    private static Bitmap decodeFile(File f) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= MAX_EDGE_PX
                    || bounds.outHeight / (sample * 2) >= MAX_EDGE_PX) sample *= 2;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            opt.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opt);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    private File diskFile(String url) {
        long h = 1125899906842597L;
        for (int i = 0; i < url.length(); i++) h = 31 * h + url.charAt(i);
        return new File(diskDir, Long.toHexString(h) + ".img");
    }

    private void writeDisk(File dst, byte[] data) {
        File tmp = new File(tmpDir, dst.getName() + "." + System.nanoTime());
        try {
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
            }
            if (tmp.renameTo(dst)) trimDisk();
            else tmp.delete();
        } catch (Exception ignored) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private void trimDisk() {
        try {
            File[] all = diskDir.listFiles();
            if (all == null || all.length < 64) return;
            long total = 0;
            for (File f : all) total += f.length();
            if (total <= DISK_MAX_BYTES) return;
            Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : all) {
                if (total <= DISK_MAX_BYTES / 2) break;
                long len = f.length();
                if (f.delete()) total -= len;
            }
        } catch (Exception ignored) { }
    }
}
