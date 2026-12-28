package com.quarkplay.app.subtitle;

import android.content.Context;

import com.quarkplay.app.net.QuarkClient;

import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * 夸克网盘 AI 字幕客户端（云端异步转写任务）。
 *
 * 接口来自夸克 PC 客户端 Flutter 播放器（win_flutter_module.dll）的调用：
 *   GET  /video/subtitle/check?fid=...           （查询权限 / 支持语言）
 *   POST /video/subtitle/submit                  （创建转写任务，返回 task_id）
 *   GET  /video/subtitle/result?task_id=...      （轮询进度；status=2 时 subtitle_content 为 base64 SRT）
 *
 * 主机是 quick-note.quark.cn（不是 drive-pc.quark.cn），路径不带 /1/clouddrive 前缀。
 * 传入 translate_lang 时任务只返回译文；要双语则同时提交原文任务与译文任务，按时间轴合并。
 */
public class QuarkAiSubtitleClient {
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String SUB_BASE = "https://quick-note.quark.cn/video/subtitle";
    /** 公共参数（PC 客户端 UC_PARAM_STR 的常见值）。 */
    private static final String UC_PARAM_STR = "dsdnfrpfbivesscpgimibtbmnijblauputogpintnwktprchmt";
    /** 轮询最短间隔，避免 tq_gap=0 时空转。 */
    private static final long MIN_POLL_MS = 2000L;
    /** 轮询最长间隔，避免服务端给很大的 tq_gap 时等待过久。 */
    private static final long MAX_POLL_MS = 8000L;

    public interface Listener {
        void onStatus(String text);
        void onLog(String line);
        void onCue(SubtitleCue cue);
        void onPartial(String text, String translation);
        void onError(String message);
        void onFinished();
    }

    public interface PositionProvider { long positionMs(); }

    private final Context ctx;
    private final String fid;
    private final String sourceLang;
    private final String translateLang;
    private final Listener listener;
    private final OkHttpClient http;

    private final AtomicBoolean stop = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final List<String> logs = new ArrayList<>();

    private volatile String taskId = "";
    private volatile String translateTaskId = "";
    private volatile String taskState = "";

    public QuarkAiSubtitleClient(Context ctx, String fid, String sourceLang, String translateLang,
                                 Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.fid = fid;
        this.sourceLang = sourceLang == null || sourceLang.isEmpty() ? "cn" : sourceLang;
        this.translateLang = translateLang == null ? "" : translateLang;
        this.listener = listener;
        this.http = QuarkClient.get(ctx).http();
    }

    public List<String> logsCopy() {
        synchronized (logs) { return new ArrayList<>(logs); }
    }

    /** 诊断页展示用：当前任务 ID / 状态。 */
    public String taskSummary() {
        if (taskState.isEmpty()) return "-";
        return "task=" + taskId + (translateTaskId.isEmpty() ? "" : " / tr=" + translateTaskId) + " " + taskState;
    }

    // ---------------------------------------------------------------- 生命周期

    public void start() {
        Thread t = new Thread(this::run, "ai-subtitle-task");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        if (!stop.compareAndSet(false, true)) return;
        status("AI字幕已停止");
        finishOnce();
    }

    private void finishOnce() {
        if (finished.compareAndSet(false, true)) {
            listener.onFinished();
        }
    }

    // ---------------------------------------------------------------- 主流程

    private void run() {
        try {
            status("查询字幕权限…");
            if (!checkSupport()) return;
            if (stop.get()) return;

            status("创建字幕任务…");
            taskId = submitTask(sourceLang, "");
            if (taskId.isEmpty()) return;
            if (!translateLang.isEmpty()) {
                translateTaskId = submitTask(sourceLang, translateLang);
                if (translateTaskId.isEmpty()) return;
            }
            if (stop.get()) return;

            // 轮询直到完成（双语时等两个任务都完成）
            List<SubtitleCue> raw = null;
            List<SubtitleCue> translated = null;
            long gapMs = 3000L;
            while (!stop.get()) {
                if (raw == null) {
                    Poll p = poll(taskId);
                    if (p == null) return;
                    gapMs = p.gapMs;
                    if (p.done) raw = SubtitleParser.parse(p.content);
                }
                if (!translateLang.isEmpty() && translated == null) {
                    Poll p = poll(translateTaskId);
                    if (p == null) return;
                    gapMs = p.gapMs;
                    if (p.done) translated = SubtitleParser.parse(p.content);
                }
                if (raw != null && (translateLang.isEmpty() || translated != null)) break;
                sleep(pollInterval(gapMs));
            }
            if (stop.get()) return;
            if (raw == null || raw.isEmpty()) {
                fail("字幕任务完成，但没有返回字幕内容");
                return;
            }

            List<SubtitleCue> merged = translateLang.isEmpty() ? raw
                    : mergeBilingual(raw, translated == null ? new ArrayList<>() : translated);
            log("字幕解析完成：共 " + merged.size() + " 条"
                    + (translateLang.isEmpty() ? "" : "（原文 " + raw.size() + " + 译文 "
                    + (translated == null ? 0 : translated.size()) + " 合并）"));
            for (SubtitleCue c : merged) {
                if (stop.get()) return;
                listener.onCue(c);
            }
            status("AI字幕已就绪");
            finishOnce();
        } catch (Exception e) {
            fail("AI 字幕任务异常：" + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 1. check

    private boolean checkSupport() throws IOException {
        JSONObject resp = getJson("/check", "&fid=" + enc(fid));
        int code = resp.optInt("code", -1);
        if (code != 0) {
            fail("查询字幕权限失败：" + msgOf(resp));
            return false;
        }
        JSONObject data = resp.optJSONObject("data");
        if (data == null) {
            fail("查询字幕权限响应缺少 data");
            return false;
        }
        log("check: " + abbreviate(data.toString(), 600));
        if (!data.optBoolean("support_subtitle", true)) {
            fail("当前账号或该视频不支持 AI 字幕");
            return false;
        }
        String rights = data.optString("user_right", "") + " / " + data.optString("user_right_v2", "");
        log("字幕权限：" + rights + "，支持语言：" + data.optString("support_langs", ""));
        return true;
    }

    // ---------------------------------------------------------------- 2. submit

    private String submitTask(String source, String translate) throws IOException {
        JSONObject body = new JSONObject();
        try {
            body.put("fid", fid);
            if (source != null && !source.isEmpty()) body.put("source_lang", source);
            if (translate != null && !translate.isEmpty()) body.put("translate_lang", translate);
        } catch (org.json.JSONException e) {
            throw new IOException("构造请求失败：" + e.getMessage());
        }
        JSONObject resp = postJson("/submit", body);
        int code = resp.optInt("code", -1);
        if (code != 0) {
            fail("创建字幕任务失败：" + msgOf(resp));
            return "";
        }
        JSONObject data = resp.optJSONObject("data");
        if (data == null) {
            fail("创建字幕任务响应缺少 data");
            return "";
        }
        String id = data.optString("task_id", "");
        log("submit(source=" + source + (translate.isEmpty() ? "" : ", translate=" + translate) + "): "
                + abbreviate(data.toString(), 400));
        if (id.isEmpty()) {
            fail("创建字幕任务响应缺少 task_id");
            return "";
        }
        return id;
    }

    // ---------------------------------------------------------------- 3. result 轮询

    private static class Poll {
        boolean done;
        String content = "";
        long progress;
        long gapMs = 5000L;
    }

    private Poll poll(String id) throws IOException {
        JSONObject resp = getJson("/result", "&task_id=" + enc(id));
        int code = resp.optInt("code", -1);
        if (code != 0) {
            fail("查询字幕任务失败：" + msgOf(resp));
            return null;
        }
        JSONObject data = resp.optJSONObject("data");
        if (data == null) {
            fail("查询字幕任务响应缺少 data");
            return null;
        }
        Poll p = new Poll();
        int st = data.optInt("status", 0);
        p.progress = data.optLong("progress", 0);
        p.gapMs = data.optLong("tq_gap", 5000);
        taskState = "status=" + st + " progress=" + p.progress + "%";
        if (st == 2 || data.has("subtitle_content")) {
            String c = data.optString("subtitle_content", "");
            if (!c.isEmpty()) {
                p.done = true;
                p.content = decodeBase64(c);
                log("result(" + id + "): 完成，内容 " + abbreviate(p.content, 300));
            } else if (st == 2) {
                fail("字幕任务已完成但没有 subtitle_content");
                return null;
            }
        }
        if (st < 0 || st == 3 || st == 4) {
            fail("字幕任务失败：status=" + st + " " + data.optString("error_info", ""));
            return null;
        }
        status("AI字幕生成中… " + p.progress + "%");
        return p;
    }

    private long pollInterval(long gap) {
        if (gap <= 0) gap = 3000L;
        return Math.max(MIN_POLL_MS, Math.min(MAX_POLL_MS, gap));
    }

    // ---------------------------------------------------------------- HTTP 工具

    private JSONObject getJson(String path, String extra) throws IOException {
        String url = SUB_BASE + path + "?pr=ucpro&fr=pc&req_id=" + uuid() + "&uc_param_str=" + UC_PARAM_STR + extra;
        log("GET " + url);
        Request req = new Request.Builder()
                .url(url)
                .header("Cookie", QuarkClient.get(ctx).settings().getCookie())
                .header("User-Agent", QuarkClient.UA_API)
                .header("Origin", "https://pan.quark.cn")
                .header("Referer", QuarkClient.REFERER)
                .get().build();
        return exec(req, "GET");
    }

    private JSONObject postJson(String path, JSONObject body) throws IOException {
        String url = SUB_BASE + path + "?pr=ucpro&fr=pc&req_id=" + uuid() + "&uc_param_str=" + UC_PARAM_STR;
        log("POST " + url + " BODY " + body);
        Request req = new Request.Builder()
                .url(url)
                .header("Cookie", QuarkClient.get(ctx).settings().getCookie())
                .header("User-Agent", QuarkClient.UA_API)
                .header("Origin", "https://pan.quark.cn")
                .header("Referer", QuarkClient.REFERER)
                .header("Content-Type", "application/json")
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        return exec(req, "POST");
    }

    private JSONObject exec(Request req, String tag) throws IOException {
        try (Response resp = http.newCall(req).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            log(tag + " HTTP " + resp.code() + " " + abbreviate(text, 1200));
            if (text.isEmpty()) throw new IOException("空响应（HTTP " + resp.code() + "）");
            return new JSONObject(text);
        } catch (org.json.JSONException e) {
            throw new IOException("响应不是 JSON：" + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 合并与解析

    /** 原文 + 译文按时间对齐合并（同一时间段的译文挂到原文下）。 */
    public static List<SubtitleCue> mergeBilingual(List<SubtitleCue> raw, List<SubtitleCue> trans) {
        if (trans == null || trans.isEmpty()) return raw;
        for (SubtitleCue r : raw) {
            SubtitleCue best = null;
            long bestDiff = Long.MAX_VALUE;
            for (SubtitleCue t : trans) {
                long diff = Math.abs(t.startMs - r.startMs);
                if (diff < bestDiff) { bestDiff = diff; best = t; }
            }
            if (best != null && bestDiff <= 1200L) {
                r.translation = best.text;
            }
        }
        return raw;
    }

    private static String decodeBase64(String s) {
        try {
            byte[] buf = android.util.Base64.decode(s, android.util.Base64.DEFAULT);
            return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------------------------------------------------------- 工具

    private static String msgOf(JSONObject resp) {
        String m = resp.optString("msg", "");
        if (m.isEmpty()) m = resp.optString("message", "code=" + resp.optInt("code", -1));
        int code = resp.optInt("code", -1);
        return m + "（code=" + code + "）";
    }

    private static String uuid() {
        return UUID.randomUUID().toString().replace("-", "").toLowerCase(Locale.ROOT);
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { /* stopped */ }
    }

    private void status(String s) { listener.onStatus(s); }

    private void log(String line) {
        String stamped = "[" + new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + "] " + line;
        synchronized (logs) {
            logs.add(stamped);
            if (logs.size() > 300) logs.remove(0);
        }
        listener.onLog(stamped);
    }

    private void fail(String msg) {
        log("ERROR " + msg);
        listener.onError(msg);
        stop.set(true);
        finishOnce();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…(" + s.length() + " chars)";
    }
}
