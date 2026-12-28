package com.quarkplay.app.net;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 转码流清单与清晰度选择。
 * /1/clouddrive/file/v2/play 返回 data.video_list[]，每项：
 *   resolution  low/normal/high/super/2k/4k
 *   trans_status success / transcoding / archive / fail
 *   video_info  { url, file_format (m3u8/mp4) }
 * 直链取不到时由这里按档位挑流。
 */
public class PlaySource {
    public String url;
    public boolean hls;
    /** 档位：low/normal/high/super/2k/4k；空串表示未知（直链/自动） */
    public String resolution = "";
    /** 是否 HLS（m3u8）。 */
    public boolean isHls() { return hls; }

    public PlaySource(String url, boolean hls) {
        this.url = url;
        this.hls = hls;
    }

    public static PlaySource of(String url, boolean hls, String resolution) {
        PlaySource s = new PlaySource(url, hls);
        s.resolution = resolution == null ? "" : resolution;
        return s;
    }

    /** 一份 video_list 解析结果：可用流 + 各档位状态。 */
    public static class Catalog {
        public final List<PlaySource> available = new ArrayList<>();
        /** 所有出现过的档位（含不可用的），用于界面展示。 */
        public final List<String> seen = new ArrayList<>();

        /** 按档位取可用流；档位为空或 auto 时返回最高可用。 */
        public PlaySource pick(String resolution) {
            if (available.isEmpty()) return null;
            if (resolution == null || resolution.isEmpty() || "auto".equals(resolution)) {
                PlaySource best = null;
                for (PlaySource s : available) {
                    if (best == null || PlaySource.rank(s.resolution) > PlaySource.rank(best.resolution)) best = s;
                }
                return best;
            }
            for (PlaySource s : available) {
                if (resolution.equals(s.resolution)) return s;
            }
            return null;
        }

        public PlaySource lowest() {
            PlaySource low = null;
            for (PlaySource s : available) {
                if (low == null || PlaySource.rank(s.resolution) < PlaySource.rank(low.resolution)) low = s;
            }
            return low;
        }

        public boolean has(String resolution) {
            for (PlaySource s : available) if (s.resolution.equals(resolution)) return true;
            return false;
        }

        public boolean isEmpty() { return available.isEmpty(); }
    }

    /** 档位数值：越高画质越好。未知 0。 */
    public static int rank(String resolution) {
        if (resolution == null) return 0;
        switch (resolution) {
            case "low": return 1;
            case "normal": return 2;
            case "high": return 3;
            case "super": return 4;
            case "2k": return 5;
            case "4k": return 6;
            default: return 0;
        }
    }

    /** 档位中文名。 */
    public static String label(String resolution) {
        if (resolution == null) return "自动";
        switch (resolution) {
            case "low": return "流畅";
            case "normal": return "标清";
            case "high": return "高清";
            case "super": return "超清";
            case "2k": return "2K";
            case "4k": return "4K";
            case "auto": return "自动";
            default: return resolution;
        }
    }

    /** 可用的档位（按画质从高到低）。 */
    public static List<String> sortedAvailable(Catalog c) {
        List<String> out = new ArrayList<>();
        if (c == null) return out;
        for (PlaySource s : c.available) {
            if (!out.contains(s.resolution)) out.add(s.resolution);
        }
        out.sort((a, b) -> Integer.compare(rank(b), rank(a)));
        return out;
    }

    private static final java.util.regex.Pattern AUTH_KEY_EXP = java.util.regex.Pattern
            .compile("[?&]auth_key=(\\d{10})-");

    /**
     * 解析夸克 CDN 链接过期时刻（毫秒）：优先 auth_key 首段秒时间戳，无 auth_key 时兼容 OSS Expires=<秒时间戳>。
     * 形如 auth_key=1798176642-920322-10800-... 或 Expires=1798212416。
     * 解析不到返回 0。
     */
    private static final java.util.regex.Pattern EXPIRES_EXP = java.util.regex.Pattern
            .compile("(?i)[?&]expires=([0-9]{10})(?:&|$)");
    public static long parseAuthKeyExpiryMs(String url) {
        if (url == null) return 0;
        try {
            java.util.regex.Matcher m = AUTH_KEY_EXP.matcher(url);
            if (m.find()) {
                return Long.parseLong(m.group(1)) * 1000L;
            }
            java.util.regex.Matcher m2 = EXPIRES_EXP.matcher(url);
            if (m2.find()) {
                return Long.parseLong(m2.group(1)) * 1000L;
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 解析 video_list：跳过 transcoding/archive/fail 与无地址项。 */
    public static Catalog parseCatalog(JSONArray list) {
        Catalog c = new Catalog();
        if (list == null) return c;
        for (int i = 0; i < list.length(); i++) {
            JSONObject v = list.optJSONObject(i);
            if (v == null) continue;
            String res = v.optString("resolution", "");
            if (!res.isEmpty() && !c.seen.contains(res)) c.seen.add(res);
            String status = v.optString("trans_status", "");
            if ("transcoding".equals(status) || "archive".equals(status)
                    || "fail".equals(status) || "failed".equals(status)) continue;
            JSONObject info = v.optJSONObject("video_info");
            if (info == null) continue;
            String u = info.optString("url", "");
            if (u.isEmpty()) continue;
            String fmt = info.optString("file_format", info.optString("format", ""));
            boolean hls = fmt.contains("m3u8") || u.contains(".m3u8");
            c.available.add(PlaySource.of(u, hls, res));
        }
        return c;
    }
}
