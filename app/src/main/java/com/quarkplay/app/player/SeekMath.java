package com.quarkplay.app.player;

/**
 * 进度拖动换算（纯函数，便于单测）：
 * 画面横滑调进度手势使用「减速 + 有界」尺度（底部进度条为全片标准刻度，不走本类）——
 * 滑满整段宽度的最大跳转量取片长的 1/12，并夹在 [120s, 300s]（短视频不超过片长本身）。
 * 因此 22 分钟网课滑满一屏约 ±120s，轻划 1cm（约 100px）只动约 5～6 秒，而不是旧版的一分多钟。
 */
public final class SeekMath {
    public static final long MIN_FULL_SPAN_MS = 120_000L;
    public static final long MAX_FULL_SPAN_MS = 300_000L;

    private SeekMath() { }

    /** 滑满给定宽度对应的跳转时间跨度（ms）。 */
    public static long fullSpanMs(long durationMs) {
        if (durationMs <= 0) return MIN_FULL_SPAN_MS;
        long span = durationMs / 12L;
        if (span < MIN_FULL_SPAN_MS) span = MIN_FULL_SPAN_MS;
        if (span > MAX_FULL_SPAN_MS) span = MAX_FULL_SPAN_MS;
        return Math.min(span, durationMs);
    }

    /** 位移 dxPx 对应的跳转增量（带正负号，ms）。 */
    public static long deltaMs(float dxPx, float widthPx, long durationMs) {
        float w = Math.max(1f, widthPx);
        return Math.round(dxPx / w * fullSpanMs(durationMs));
    }

    /** 从基准位置 baseMs 相对拖动 dxPx 后的目标位置（夹在 [0, durationMs]）。 */
    public static long targetMs(long baseMs, float dxPx, float widthPx, long durationMs) {
        long target = baseMs + deltaMs(dxPx, widthPx, durationMs);
        if (target < 0) target = 0;
        if (durationMs > 0 && target > durationMs) target = durationMs;
        return target;
    }
}
