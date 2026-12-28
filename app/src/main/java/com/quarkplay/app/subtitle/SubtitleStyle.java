package com.quarkplay.app.subtitle;

/**
 * 字幕叠加层样式换算（纯逻辑，无 Android 依赖，便于单测）。
 * 把设置里的字号档位 / 位置档位 / 背景不透明度换算成播放页要用的像素值。
 */
public final class SubtitleStyle {
    /** 原文字号 sp，按 0 小 / 1 中 / 2 大 / 3 超大。 */
    public static final float[] ORIG_SP = {15f, 19f, 23f, 27f};
    /** 译文字号 sp（约原文字号的 0.8）。 */
    public static final float[] TRANS_SP = {12.5f, 15f, 18f, 21f};
    /** 字幕底边距（dp），按 0 低 / 1 中 / 2 高。低档靠近底边，控制层显示时由 PlayerActivity 再上移。 */
    public static final int[] MARGIN_DP = {36, 150, 230};

    private SubtitleStyle() { }

    public static int clampSize(int level) { return Math.max(0, Math.min(ORIG_SP.length - 1, level)); }
    public static int clampPos(int level) { return Math.max(0, Math.min(MARGIN_DP.length - 1, level)); }
    public static int clampAlpha(int alpha) { return Math.max(0, Math.min(100, alpha)); }

    public static float origSp(int level) { return ORIG_SP[clampSize(level)]; }
    public static float transSp(int level) { return TRANS_SP[clampSize(level)]; }
    public static int marginBottomDp(int posLevel) { return MARGIN_DP[clampPos(posLevel)]; }

    /** 背景不透明度 0..100 → 颜色 alpha 0..255。 */
    public static int bgAlpha(int percent) {
        return Math.round(clampAlpha(percent) * 255f / 100f);
    }

    /** 叠加背景透明度后的颜色值（保留 RGB）。 */
    public static int withAlpha(int color, int percent) {
        return (color & 0x00FFFFFF) | (bgAlpha(percent) << 24);
    }
}
