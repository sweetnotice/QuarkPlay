package com.quarkplay.app.player;

/**
 * 播放定时关闭（睡眠定时）的计时逻辑：纯逻辑，便于单测。
 * 支持：固定倒计时（可延长）、播完当前视频关闭；暂停时停止走表，恢复后从剩余时间继续。
 */
public class SleepTimer {
    public enum Mode { OFF, COUNTDOWN, END_OF_VIDEO }

    /** 到点前多少毫秒显示「即将暂停」横幅。 */
    public static final long WARN_LEAD_MS = 30_000L;
    /** 点「延长 10 分钟」增加的时间。 */
    public static final long EXTEND_MS = 10 * 60_000L;

    /** 单调时钟（生产环境为 SystemClock.elapsedRealtime，包含 CPU 深度休眠时间；测试可注入假时钟）。 */
    public interface Clock { long nowMs(); }

    private final Clock clock;
    private Mode mode = Mode.OFF;
    private long remainingMs = 0;      // 当前这一段剩余时间（暂停时保留）
    private long runningSince = 0;     // 最近一次恢复计时的时刻，0 表示未走表
    private boolean warnDismissed = false;

    public SleepTimer() { this(null); }

    public SleepTimer(Clock clock) {
        this.clock = clock != null ? clock : new Clock() {
            @Override public long nowMs() { return android.os.SystemClock.elapsedRealtime(); }
        };
    }

    private long now() { return clock.nowMs(); }

    public Mode getMode() { return mode; }
    public boolean isRunning() { return mode != Mode.OFF; }

    /** 设置固定倒计时（毫秒，>0），立即开始走表。 */
    public void startCountdown(long durationMs) { startCountdown(durationMs, true); }

    /** 设置固定倒计时：running=false 时先挂起不走表（如播放器已暂停），恢复播放后再 resume。 */
    public void startCountdown(long durationMs, boolean running) {
        if (durationMs <= 0) { cancel(); return; }
        mode = Mode.COUNTDOWN;
        remainingMs = durationMs;
        runningSince = running ? now() : 0L;
        warnDismissed = false;
    }

    /** 播完当前视频后关闭。 */
    public void startEndOfVideo() {
        mode = Mode.END_OF_VIDEO;
        remainingMs = 0;
        runningSince = 0;
        warnDismissed = false;
    }

    /** 取消定时。 */
    public void cancel() {
        mode = Mode.OFF;
        remainingMs = 0;
        runningSince = 0;
        warnDismissed = false;
    }

    /** 暂停走表（用户/通知栏暂停播放；切后台播放继续时照常走表）。 */
    public void pause() {
        if (mode != Mode.COUNTDOWN || runningSince == 0) return;
        remainingMs = Math.max(0, remainingMs - (now() - runningSince));
        runningSince = 0;
    }

    /** 恢复走表（回到前台 / 继续播放）。 */
    public void resume() {
        if (mode != Mode.COUNTDOWN || runningSince != 0) return;
        runningSince = now();
    }

    /** 延长指定毫秒（如 10 分钟），默认恢复走表。 */
    public void extend(long extraMs) { extend(extraMs, true); }

    /** 延长指定毫秒并指定延长后是否走表：播放器暂停中延长时不应让时钟继续走。 */
    public void extend(long extraMs, boolean running) {
        if (mode != Mode.COUNTDOWN) return;
        long current = remainingMs();
        remainingMs = Math.max(0, current + Math.max(0, extraMs));
        runningSince = running ? now() : 0L;
        warnDismissed = false;
    }

    /** 当前剩余毫秒（走表中会扣减流逝时间）。 */
    public long remainingMs() {
        if (mode != Mode.COUNTDOWN) return 0L;
        if (runningSince == 0) return Math.max(0, remainingMs);
        return Math.max(0, remainingMs - (now() - runningSince));
    }

    /** 倒计时是否到点。 */
    public boolean isDue() {
        return mode == Mode.COUNTDOWN && remainingMs() <= 0;
    }

    /** 是否处于「即将到点」预警区间（≤30s 且未进入已到点）。 */
    public boolean inWarnWindow() {
        long r = remainingMs();
        return mode == Mode.COUNTDOWN && r > 0 && r <= WARN_LEAD_MS;
    }

    /** 用户点了「取消」关掉横幅后，本轮不再提示（直到延时/到点）。 */
    public void dismissWarn() { warnDismissed = true; }
    public boolean isWarnDismissed() { return warnDismissed; }

    /** 剩余时间是否正在走表（仅用于测试/调试展示）。 */
    public boolean hasRunningClock() { return runningSince != 0; }
}
