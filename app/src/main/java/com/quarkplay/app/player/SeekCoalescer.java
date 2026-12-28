package com.quarkplay.app.player;

/**
 * 双击快进/快退「首跳即时 + 尾随合并」状态机（纯 Java 无 Android 依赖，便于单测）。
 * 规则：
 *  - 非连点窗口内第一次双击：立即返回目标位置提交 seek（普通单击双击零延迟），并开启合并窗口；
 *  - 窗口内后续双击：只在内部累计目标位置，不返回立即 seek；
 *  - 停手超过 windowMs（由外部 Handler 定时器触发 onFlush）：若累计目标与上次已提交不同，补一次最终 seek；
 *    单点双击则 pending 与已提交一致，onFlush 不会重复 seek。
 */
public final class SeekCoalescer {
    public static final long NONE = Long.MIN_VALUE;

    private final long windowMs;
    private boolean windowActive = false;
    private long pendingTargetMs = -1L;
    private long lastCommittedTargetMs = Long.MIN_VALUE;

    public SeekCoalescer(long windowMs) {
        this.windowMs = Math.max(50L, windowMs);
    }

    public long getWindowMs() { return windowMs; }

    /** 当前累计的目标位置（供 UI 实时预览提示用，无副作用）。 */
    public long peekPendingTargetMs() { return pendingTargetMs; }

    /** 返回本次应立即 seek 的目标（无则返回 NONE）。外部在返回非 NONE 时调 player.seekTo 并定时调用 onFlush。 */
    public long onSeekRequest(long currentPlayerPosMs, long deltaMs, long durationMs) {
        long base = windowActive ? pendingTargetMs : Math.max(0L, currentPlayerPosMs);
        long target = clampTarget(base + deltaMs, durationMs);
        pendingTargetMs = target;
        if (!windowActive) {
            windowActive = true;
            lastCommittedTargetMs = target;
            return target;
        }
        return NONE;
    }

    /** 由停手定时器调用：返回还需要补提交的目标（无则返回 NONE）。 */
    public long onFlush() {
        windowActive = false;
        if (pendingTargetMs < 0 || pendingTargetMs == lastCommittedTargetMs) return NONE;
        lastCommittedTargetMs = pendingTargetMs;
        return pendingTargetMs;
    }

    public void cancel() {
        windowActive = false;
        pendingTargetMs = -1L;
        lastCommittedTargetMs = Long.MIN_VALUE;
    }

    private static long clampTarget(long target, long durationMs) {
        if (target < 0) target = 0;
        if (durationMs > 0 && target > durationMs) target = durationMs;
        return target;
    }
}
