package com.quarkplay.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 轻量本地配置：Cookie、昵称、主题、字幕样式、播放偏好、预设。仅存于 App 私有目录。 */
public class SettingsStore {
    public static final int THEME_SYSTEM = 0, THEME_LIGHT = 1, THEME_DARK = 2;

    private static final String PREFS = "quarkplay_prefs";
    private static SettingsStore instance;

    private final SharedPreferences sp;

    private SettingsStore(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static synchronized SettingsStore get(Context ctx) {
        if (instance == null) instance = new SettingsStore(ctx);
        return instance;
    }

    /** 最近一次应用过的主题（供 Activity 启动前恢复到 AppCompatDelegate）。 */
    public static int peekThemeMode(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt("theme_mode", THEME_SYSTEM);
    }

    // ---- 账号 ----
    public String getCookie() { return sp.getString("cookie", ""); }
    public void setCookie(String cookie) { sp.edit().putString("cookie", cookie == null ? "" : cookie).apply(); }
    public String getNickname() { return sp.getString("nickname", ""); }
    public void setNickname(String nickname) { sp.edit().putString("nickname", nickname == null ? "" : nickname).apply(); }
    public void logout() {
        sp.edit().remove("cookie").remove("nickname").apply();
        // 同步清 WebView 会话 Cookie，否则进入登录页后 cookiePoller 会抓回旧会话自动重登（退不掉/换不了号）
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.removeAllCookies(null);
            cm.flush();
        } catch (Exception ignored) { }
    }

    // ---- 主题 ----
    public int getThemeMode() { return sp.getInt("theme_mode", THEME_SYSTEM); }
    public void setThemeMode(int mode) { sp.edit().putInt("theme_mode", mode).apply(); }

    // ---- 播放偏好 ----
    public boolean isNormalizeOn() { return sp.getBoolean("normalize_on", true); }
    public void setNormalizeOn(boolean on) { sp.edit().putBoolean("normalize_on", on).apply(); }

    /** 音效预设 id：off / vocal / pop / bass / bright / cinema（见 EqualizerProcessor.PRESET_IDS）；默认原声。 */
    public String getEqPreset() { return sp.getString("eq_preset", "off"); }
    public void setEqPreset(String id) {
        sp.edit().putString("eq_preset", id == null || id.isEmpty() ? "off" : id).apply();
    }

    /** 网课修音（去低频闷轰、突出人声），默认关。 */
    public boolean isVocalRepairOn() { return sp.getBoolean("vocal_repair_on", false); }
    public void setVocalRepairOn(boolean on) { sp.edit().putBoolean("vocal_repair_on", on).apply(); }

    /** 单声道合并（左右平均后输出到两边），默认关。 */
    public boolean isMonoOn() { return sp.getBoolean("mono_on", false); }
    public void setMonoOn(boolean on) { sp.edit().putBoolean("mono_on", on).apply(); }

    /** 声道平衡 -100（只听左）～0（居中）～+100（只听右），默认 0。 */
    public int getChannelBalance() {
        return Math.max(-100, Math.min(100, sp.getInt("channel_balance", 0)));
    }
    public void setChannelBalance(int value) {
        sp.edit().putInt("channel_balance", Math.max(-100, Math.min(100, value))).apply();
    }

    public float getSpeed() { return sp.getFloat("speed", 1.0f); }
    public void setSpeed(float speed) { sp.edit().putFloat("speed", speed).apply(); }

    /** 清晰度档位：auto（默认）/ low / normal / high / super / 2k / 4k */
    public String getQuality() { return sp.getString("quality", "auto"); }
    public void setQuality(String q) {
        sp.edit().putString("quality", q == null || q.isEmpty() ? "auto" : q).apply();
    }

    /** AI 字幕源语言：cn / en / ja / ko / th */
    public String getSubtitleLang() { return sp.getString("subtitle_lang", "cn"); }
    public void setSubtitleLang(String lang) { sp.edit().putString("subtitle_lang", lang).apply(); }

    /** AI 字幕翻译目标语言；空串表示不翻译 */
    public String getSubtitleTranslateLang() { return sp.getString("subtitle_translate_lang", ""); }
    public void setSubtitleTranslateLang(String lang) { sp.edit().putString("subtitle_translate_lang", lang == null ? "" : lang).apply(); }

    public boolean isAutoExternalSubtitle() { return sp.getBoolean("auto_ext_sub", true); }
    public void setAutoExternalSubtitle(boolean on) { sp.edit().putBoolean("auto_ext_sub", on).apply(); }

    /** 当前目录有下一集时，播完自动切下一集（默认开）。 */
    public boolean isAutoNextEnabled() { return sp.getBoolean("auto_next", true); }
    public void setAutoNextEnabled(boolean on) { sp.edit().putBoolean("auto_next", on).apply(); }

    // ---- 文件列表排序 ----
    /** 网盘文件排序（取值 QuarkClient.SORT_*）；默认按更新时间倒序。 */
    public String getSort() { return sp.getString("file_sort", "file_type:asc,updated_at:desc"); }
    public void setSort(String sort) { sp.edit().putString("file_sort", sort == null ? "" : sort).apply(); }

    // ---- 字幕叠加层样式 ----
    /** 字号：0 小 1 中（默认） 2 大 3 超大 */
    public int getSubtitleSizeLevel() { return sp.getInt("sub_size", 1); }
    public void setSubtitleSizeLevel(int level) { sp.edit().putInt("sub_size", Math.max(0, Math.min(3, level))).apply(); }

    /** 位置：0 低（默认） 1 中 2 高 */
    public int getSubtitlePositionLevel() { return sp.getInt("sub_pos", 0); }
    public void setSubtitlePositionLevel(int level) { sp.edit().putInt("sub_pos", Math.max(0, Math.min(2, level))).apply(); }

    public boolean isShowSubtitleOriginal() { return sp.getBoolean("sub_show_orig", true); }
    public void setShowSubtitleOriginal(boolean on) { sp.edit().putBoolean("sub_show_orig", on).apply(); }

    public boolean isShowSubtitleTranslation() { return sp.getBoolean("sub_show_trans", true); }
    public void setShowSubtitleTranslation(boolean on) { sp.edit().putBoolean("sub_show_trans", on).apply(); }

    /** 字幕背景不透明度 0..100（默认 70）。 */
    public int getSubtitleBgAlpha() { return sp.getInt("sub_bg_alpha", 70); }
    public void setSubtitleBgAlpha(int alpha) { sp.edit().putInt("sub_bg_alpha", Math.max(0, Math.min(100, alpha))).apply(); }

    // ---- 预设模式（学习 / 助眠…）：每个预设 = 名称 + 夸克网盘文件夹 fid + 路径名 ----
    public static class Preset {
        public String name;
        public String fid;
        public String pathName;

        public Preset(String name, String fid, String pathName) {
            this.name = name == null ? "" : name;
            this.fid = fid == null ? "0" : fid;
            this.pathName = pathName == null ? "" : pathName;
        }
    }

    public List<Preset> getPresets() {
        List<Preset> out = new ArrayList<>();
        String raw = sp.getString("presets", "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String n = o.optString("name", "");
                if (n.isEmpty()) continue;
                out.add(new Preset(n, o.optString("fid", "0"), o.optString("path", "")));
            }
        } catch (Exception ignored) { }
        return out;
    }

    public void setPresets(List<Preset> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Preset p : list) {
                JSONObject o = new JSONObject();
                o.put("name", p.name);
                o.put("fid", p.fid);
                o.put("path", p.pathName);
                arr.put(o);
            }
        } catch (Exception ignored) { }
        sp.edit().putString("presets", arr.toString()).apply();
    }

    /** 当前选中的预设名；空串表示未选（普通「我的网盘」模式）。 */
    public String getActivePreset() { return sp.getString("active_preset", ""); }
    public void setActivePreset(String name) { sp.edit().putString("active_preset", name == null ? "" : name).apply(); }

    /** 预设模式是否启用（与普通网盘模式互斥切换，顶部胶囊可切换）。 */
    public boolean isPresetMode() { return sp.getBoolean("preset_mode", false); }
    public void setPresetMode(boolean on) { sp.edit().putBoolean("preset_mode", on).apply(); }

    // ---- 播放历史分区 ----
    /** 预设对应历史分区 key（与默认分区空串区分）。 */
    public static String presetPartition(String presetName) {
        return "preset:" + (presetName == null ? "" : presetName);
    }

    /** 当前模式对应的历史分区 key：我的网盘 = 空串；预设 = preset:名称。 */
    public String currentPartition() {
        if (!isPresetMode()) return HistoryStore.PARTITION_DEFAULT;
        String active = getActivePreset();
        if (active.isEmpty()) return HistoryStore.PARTITION_DEFAULT;
        for (Preset p : getPresets()) {
            if (p.name.equals(active)) return presetPartition(active);
        }
        return HistoryStore.PARTITION_DEFAULT;
    }

    /** 分区可读名称（我的网盘 / 预设 · 名称）。 */
    public String partitionLabel(String partition) {
        if (partition == null || partition.isEmpty()) return "我的网盘";
        if (partition.startsWith("preset:")) return "预设 · " + partition.substring("preset:".length());
        return partition;
    }
}
