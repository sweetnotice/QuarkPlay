package com.quarkplay.app.net;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 清晰度目录（PlaySource.Catalog）测试：
 * 解析 video_list、按档位选择、自动取最高/最低、未知档位回退。
 */
public class PlayPickTest {
    public static void main(String[] a) {
        JSONArray list = new JSONArray();
        add(list, "super", "success", "https://x/super-cdn", "fmp4");
        add(list, "high", "transcoding", "https://x/high.m3u8", "m3u8");
        add(list, "normal", "success", "https://x/normal.m3u8", "m3u8");
        add(list, "low", "success", "https://x/abc123?token=1", "m3u8"); // 无 .m3u8 后缀
        add(list, "fail-res", "fail", "https://x/fail.m3u8", "m3u8");

        PlaySource.Catalog c = PlaySource.parseCatalog(list);
        // 可用流：super / normal / low（high 在转码、fail 失败，跳过）
        if (c.available.size() != 3) throw new RuntimeException("available=" + c.available.size());

        // 指定档位
        if (!"https://x/normal.m3u8".equals(c.pick("normal").url)) throw new RuntimeException("pick normal");
        if (!c.pick("normal").hls) throw new RuntimeException("normal hls");
        if (!"https://x/super-cdn".equals(c.pick("super").url)) throw new RuntimeException("pick super");
        if (c.pick("super").hls) throw new RuntimeException("super mp4");
        // 无后缀但 file_format=m3u8 → hls
        PlaySource low = c.pick("low");
        if (low == null || !low.hls) throw new RuntimeException("no-ext hls");

        // 不可用档位（转码中）→ null，由调用方回退
        if (c.pick("high") != null) throw new RuntimeException("high should be unavailable");

        // auto → 最高可用（super）
        if (!"super".equals(c.pick("auto").resolution)) throw new RuntimeException("auto highest");
        if (!"super".equals(c.pick("").resolution)) throw new RuntimeException("empty = auto");

        // 最低可用（自动降档用）→ low
        if (!"low".equals(c.lowest().resolution)) throw new RuntimeException("lowest");

        // 档位排序（高→低）
        java.util.List<String> sorted = PlaySource.sortedAvailable(c);
        if (!sorted.equals(java.util.Arrays.asList("super", "normal", "low"))) {
            throw new RuntimeException("sorted=" + sorted);
        }

        // 中文标签
        if (!"流畅".equals(PlaySource.label("low")) || !"超清".equals(PlaySource.label("super"))
                || !"自动".equals(PlaySource.label("auto"))) {
            throw new RuntimeException("labels");
        }

        // 空清单
        if (!PlaySource.parseCatalog(new JSONArray()).isEmpty()) throw new RuntimeException("empty catalog");
        System.out.println("PlayPickTest OK");
    }

    private static void add(JSONArray list, String res, String status, String url, String fmt) {
        JSONObject v = new JSONObject();
        try {
            v.put("resolution", res);
            v.put("trans_status", status);
            JSONObject info = new JSONObject();
            info.put("url", url);
            info.put("file_format", fmt);
            v.put("video_info", info);
            list.put(v);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
