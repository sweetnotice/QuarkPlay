package com.quarkplay.app.net;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.quarkplay.app.SettingsStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 夸克网盘客户端（账号校验 / 文件列表 / 视频下载直链）。
 * 接口路径与请求头参考夸克网页版与开源项目 YunX 的公开实现。
 */
public class QuarkClient {
    public static final String UA_WEB =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36";
    /** 夸克 PC 客户端 UA，业务接口必须携带 */
    public static final String UA_API =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 Safari/537.36 Channel/pckk_other_ch";

    public static final String API_BASE = "https://drive-pc.quark.cn";
    public static final String LOGIN_URL = "https://pan.quark.cn/?fr=pc&platform=pc";
    public static final String COOKIE_URL = "https://pan.quark.cn";
    public static final String ACCOUNT_INFO_URL = "https://pan.quark.cn/account/info";
    public static final String REFERER = "https://pan.quark.cn/";

    private static final String FILE_SORT_URL = API_BASE + "/1/clouddrive/file/sort?pr=ucpro&fr=pc";
    private static final String DOWNLOAD_URL = API_BASE + "/1/clouddrive/file/download?pr=ucpro&fr=pc&sys=win32&ve=3.23.2";

    private static final Set<String> VIDEO_EXT = Set.of(
            "mp4", "mkv", "mov", "avi", "flv", "wmv", "ts", "m2ts", "rmvb", "rm", "webm",
            "m4v", "3gp", "mpg", "mpeg", "vob", "f4v", "asf", "mts", "divx", "ogv");

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    public interface Cb<T> {
        void onOk(T value);
        void onErr(String message);
    }

    private static QuarkClient instance;
    private final OkHttpClient http;
    private final SettingsStore settings;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicLong lastCookieSync = new AtomicLong(0);

    private QuarkClient(Context ctx) {
        settings = SettingsStore.get(ctx);
        http = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build();
    }

    public static synchronized QuarkClient get(Context ctx) {
        if (instance == null) instance = new QuarkClient(ctx);
        return instance;
    }

    public OkHttpClient http() { return http; }
    public SettingsStore settings() { return settings; }

    public static boolean looksLikeCookie(String cookie) {
        return cookie != null && cookie.contains("__pus=") && cookie.contains("__puus=");
    }

    public static boolean isVideoName(String name) {
        if (name == null) return false;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return false;
        return VIDEO_EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ---------------------------------------------------------------- 账号

    /** 校验 Cookie 并返回昵称。 */
    public void fetchAccount(Cb<String> cb) { fetchAccount(settings.getCookie(), cb); }

    /** 校验指定候选 Cookie 并返回昵称（校验通过前无需先写入 SharedPreferences）。 */
    public void fetchAccount(final String cookie, Cb<String> cb) {
        if (!looksLikeCookie(cookie)) { postErr(cb, "尚未登录夸克账号"); return; }
        io.execute(() -> {
            try {
                Request req = new Request.Builder()
                        .url(ACCOUNT_INFO_URL)
                        .header("Cookie", cookie)
                        .header("User-Agent", UA_WEB)
                        .header("Referer", REFERER)
                        .get().build();
                try (Response resp = http.newCall(req).execute()) {
                    String body = resp.body() == null ? "" : resp.body().string();
                    JSONObject j = new JSONObject(body);
                    boolean ok = j.optBoolean("success", false) || j.optInt("status", 0) == 200;
                    if (ok) {
                        JSONObject data = j.optJSONObject("data");
                        String nick = data == null ? "" : data.optString("nickname", "");
                        if (nick.isEmpty()) nick = "夸克用户";
                        postOk(cb, nick);
                    } else {
                        postErr(cb, "登录状态已失效：" + j.optString("message", "请重新登录"));
                    }
                }
            } catch (Exception e) {
                postErr(cb, "网络错误：" + e.getMessage());
            }
        });
    }

    // ---------------------------------------------------------------- 文件列表

    /** 文件排序方式（网盘页排序菜单）。 */
    public static final String SORT_NAME_ASC = "file_type:asc,file_name:asc";
    public static final String SORT_NAME_DESC = "file_type:asc,file_name:desc";
    public static final String SORT_UPDATED_DESC = "file_type:asc,updated_at:desc";
    public static final String SORT_UPDATED_ASC = "file_type:asc,updated_at:asc";
    public static final String SORT_SIZE_DESC = "file_type:asc,size:desc";
    public static final String SORT_SIZE_ASC = "file_type:asc,size:asc";

    public void listDir(final String pdirFid, final Cb<List<QuarkFile>> cb) {
        listDir(pdirFid, SORT_UPDATED_DESC, cb);
    }

    /** 按指定排序拉取目录（排序值必须是 {@code SORT_*} 常量之一）。 */
    public void listDir(final String pdirFid, final String sort, final Cb<List<QuarkFile>> cb) {
        final String cookie = settings.getCookie();
        if (!looksLikeCookie(cookie)) { postErr(cb, "尚未登录夸克账号"); return; }
        final String sortParam = (sort == null || sort.isEmpty()) ? SORT_UPDATED_DESC : sort;
        io.execute(() -> {
            try {
                List<QuarkFile> all = new ArrayList<>();
                int page = 1;
                final int size = 100;
                while (true) {
                    String url = FILE_SORT_URL
                            + "&uc_param_str=&pdir_fid=" + pdirFid
                            + "&_page=" + page + "&_size=" + size
                            + "&_fetch_total=1&_fetch_sub_dirs=0"
                            + "&_sort=" + android.net.Uri.encode(sortParam)
                            + "&fetch_all_file=1&fetch_risk_file_name=1";
                    Request req = new Request.Builder()
                            .url(url)
                            .header("Cookie", settings.getCookie())
                            .header("User-Agent", UA_API)
                            .header("Origin", "https://pan.quark.cn")
                            .header("Referer", REFERER)
                            .get().build();
                    JSONObject json;
                    try (Response resp = http.newCall(req).execute()) {
                        syncCookie(resp);
                        String body = resp.body() == null ? "" : resp.body().string();
                        json = new JSONObject(body);
                    }
                    if (json.optInt("status", 0) != 200 && json.optInt("code", 0) != 0) {
                        postErr(cb, "读取目录失败：" + json.optString("message", "code=" + json.optInt("code")));
                        return;
                    }
                    JSONObject data = json.optJSONObject("data");
                    JSONArray list = data == null ? null : data.optJSONArray("list");
                    int got = 0;
                    if (list != null) {
                        got = list.length();
                        for (int i = 0; i < got; i++) {
                            QuarkFile f = parseFile(list.optJSONObject(i));
                            if (f != null) all.add(f);
                        }
                    }
                    if (got < size || page >= 30) break;
                    page++;
                }
                postOk(cb, all);
            } catch (Exception e) {
                postErr(cb, "读取目录失败：" + e.getMessage());
            }
        });
    }

    private static QuarkFile parseFile(JSONObject item) {
        if (item == null) return null;
        QuarkFile f = new QuarkFile();
        f.fid = item.optString("fid");
        f.name = item.optString("file_name", item.optString("fname"));
        f.size = item.optLong("size", item.optLong("fsize", 0));
        f.dir = item.optBoolean("dir", false);
        f.pdirFid = item.optString("pdir_fid");
        f.updatedAt = parseTime(item.optString("updated_at", item.optString("modify_time")));
        f.isVideo = !f.dir && isVideoName(f.name);
        f.thumbnail = normalizeThumbnail(item.optString("thumbnail", item.optString("big_thumbnail")));
        if (f.name.startsWith(".")) return null;
        return f;
    }

    /** 缩略图地址规范化为 https；相对地址/非 https 一律丢弃（全局禁明文，加载也只会失败）。 */
    static String normalizeThumbnail(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        if (u.startsWith("//")) u = "https:" + u;
        if (!u.startsWith("https://")) return "";
        return u;
    }

    private static long parseTime(String s) {
        if (s == null || s.isEmpty()) return 0;
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
            return fmt.parse(s).getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 下载直链

    public static class Link {
        public String url;
        public String fileName;
    }

    public void getDownloadUrl(final String fid, final Cb<Link> cb) {
        final String cookie = settings.getCookie();
        if (!looksLikeCookie(cookie)) { postErr(cb, "尚未登录夸克账号"); return; }
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("fids", new JSONArray().put(fid));
                Request req = new Request.Builder()
                        .url(DOWNLOAD_URL)
                        .header("Cookie", settings.getCookie())
                        .header("User-Agent", UA_API)
                        .header("Origin", "https://pan.quark.cn")
                        .header("Referer", REFERER)
                        .header("Content-Type", "application/json")
                        .post(RequestBody.create(body.toString(), JSON))
                        .build();
                JSONObject json;
                try (Response resp = http.newCall(req).execute()) {
                    syncCookie(resp);
                    String b = resp.body() == null ? "" : resp.body().string();
                    json = new JSONObject(b);
                }
                if (json.optInt("status", 0) != 200 && json.optInt("code", 0) != 0) {
                    postErr(cb, "获取播放地址失败：" + json.optString("message", "code=" + json.optInt("code")));
                    return;
                }
                JSONArray arr = json.optJSONArray("data");
                if (arr == null || arr.length() == 0) { postErr(cb, "获取播放地址失败：响应为空"); return; }
                JSONObject item = arr.optJSONObject(0);
                Link link = new Link();
                link.url = item.optString("download_url");
                link.fileName = item.optString("file_name");
                if (link.url == null || link.url.isEmpty()) { postErr(cb, "获取播放地址失败：直链为空"); return; }
                postOk(cb, link);
            } catch (Exception e) {
                postErr(cb, "获取播放地址失败：" + e.getMessage());
            }
        });
    }

    /**
     * 转码播放流清单（/1/clouddrive/file/v2/play）。
     * POST body 与网页端一致：fid + resolutions（全套清晰度）+ supports（fmp4,m3u8）+ support_archive=1。
     * 响应 data.video_list[] 每项含 resolution / trans_status / video_info{url,file_format}；
     * 解析结果见 {@link PlaySource.Catalog}。
     */
    public void getPlayCatalog(final String fid, final Cb<PlaySource.Catalog> cb) {
        final String cookie = settings.getCookie();
        if (!looksLikeCookie(cookie)) { postErr(cb, "尚未登录夸克账号"); return; }
        io.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("fid", fid);
                body.put("resolutions", "normal,low,high,super,2k,4k");
                body.put("supports", "fmp4,m3u8");
                body.put("support_archive", 1);
                Request req = new Request.Builder()
                        .url(API_BASE + "/1/clouddrive/file/v2/play?pr=ucpro&fr=pc")
                        .header("Cookie", settings.getCookie())
                        .header("User-Agent", UA_API)
                        .header("Origin", "https://pan.quark.cn")
                        .header("Referer", REFERER)
                        .header("Content-Type", "application/json")
                        .post(RequestBody.create(body.toString(), JSON))
                        .build();
                JSONObject json;
                try (Response resp = http.newCall(req).execute()) {
                    syncCookie(resp);
                    String b = resp.body() == null ? "" : resp.body().string();
                    json = new JSONObject(b);
                }
                if (json.optInt("status", 0) != 200 && json.optInt("code", 0) != 0) {
                    postErr(cb, "转码接口失败：" + json.optString("message", "code=" + json.optInt("code")));
                    return;
                }
                JSONObject data = json.optJSONObject("data");
                JSONArray list = data == null ? null : data.optJSONArray("video_list");
                if (list == null || list.length() == 0) { postErr(cb, "转码接口未返回 video_list"); return; }
                PlaySource.Catalog catalog = PlaySource.parseCatalog(list);
                if (catalog.isEmpty()) { postErr(cb, "暂无可用的转码流（可能仍在转码中）"); return; }
                postOk(cb, catalog);
            } catch (Exception e) {
                postErr(cb, "转码接口异常：" + e.getMessage());
            }
        });
    }

    /** 下载任意直链文本（外挂字幕等小文件，限制大小）。 */
    public void fetchText(final String url, final int maxBytes, final Cb<String> cb) {
        io.execute(() -> {
            try {
                Request req = new Request.Builder()
                        .url(url)
                        .header("Cookie", settings.getCookie())
                        .header("User-Agent", UA_API)
                        .header("Referer", REFERER)
                        .get().build();
                try (Response resp = http.newCall(req).execute()) {
                    if (!resp.isSuccessful()) { postErr(cb, "HTTP " + resp.code()); return; }
                    if (resp.body() == null) { postErr(cb, "响应为空"); return; }
                    byte[] data = resp.body().bytes();
                    int n = Math.min(data.length, maxBytes);
                    postOk(cb, new String(data, 0, n, java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                postErr(cb, "读取失败：" + e.getMessage());
            }
        });
    }

    // ---------------------------------------------------------------- Cookie 刷新

    /** 合并响应 Set-Cookie 里最新的 __puus / __pus，延长登录态（参考 YunX 实现）。 */
    private void syncCookie(Response resp) {
        List<String> setCookies = resp.headers("Set-Cookie");
        if (setCookies == null || setCookies.isEmpty()) return;
        String merged = settings.getCookie();
        boolean changed = false;
        for (String sc : setCookies) {
            String kv = sc.split(";", 2)[0].trim();
            int eq = kv.indexOf('=');
            if (eq <= 0) continue;
            String name = kv.substring(0, eq);
            if (!name.equals("__puus") && !name.equals("__pus")) continue;
            String val = kv.substring(eq + 1);
            merged = setOrReplace(merged, name, val);
            changed = true;
        }
        if (changed) {
            long now = System.currentTimeMillis();
            if (now - lastCookieSync.get() > 2000) {
                lastCookieSync.set(now);
                settings.setCookie(merged);
            }
        }
    }

    private static String setOrReplace(String cookie, String name, String value) {
        String[] parts = cookie.split(";");
        List<String> out = new ArrayList<>();
        boolean replaced = false;
        for (String p : parts) {
            String t = p.trim();
            if (t.isEmpty()) continue;
            if (t.startsWith(name + "=")) {
                if (!replaced) { out.add(name + "=" + value); replaced = true; }
            } else {
                out.add(t);
            }
        }
        if (!replaced) out.add(name + "=" + value);
        return android.text.TextUtils.join("; ", out);
    }

    // ---------------------------------------------------------------- 线程切换

    private <T> void postOk(Cb<T> cb, T v) { main.post(() -> cb.onOk(v)); }
    private <T> void postErr(Cb<T> cb, String m) { main.post(() -> cb.onErr(m)); }

    public void background(Runnable r) { io.execute(r); }
    public void onMain(Runnable r) { main.post(r); }
}
