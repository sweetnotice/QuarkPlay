import com.quarkplay.app.player.SleepTimer;

/** SleepTimer 纯逻辑单测（注入假时钟：倒计时 / 暂停恢复 / 延长 / 播完关闭 / 预警窗口）。 */
public class SleepTimerTest {
    static long now = 1000L;
    public static void main(String[] a) {
        SleepTimer.Clock clock = new SleepTimer.Clock() { public long nowMs() { return now; } };
        SleepTimer t = new SleepTimer(clock);
        if (t.getMode() != SleepTimer.Mode.OFF || t.isRunning()) throw new RuntimeException("initial state");

        // 固定倒计时
        t.startCountdown(60_000);
        if (t.getMode() != SleepTimer.Mode.COUNTDOWN) throw new RuntimeException("countdown mode");
        if (t.remainingMs() != 60_000) throw new RuntimeException("remaining@start=" + t.remainingMs());
        if (t.inWarnWindow()) throw new RuntimeException("warn too early");

        // 走表 20s
        now += 20_000;
        if (t.remainingMs() != 40_000) throw new RuntimeException("remaining@20s=" + t.remainingMs());

        // pause 后剩余冻结
        t.pause();
        if (t.hasRunningClock()) throw new RuntimeException("pause should clear clock");
        now += 5_000;
        if (t.remainingMs() != 40_000) throw new RuntimeException("pause not frozen: " + t.remainingMs());

        // resume 继续走表
        t.resume();
        now += 10_000;
        if (t.remainingMs() != 30_000) throw new RuntimeException("resume tick: " + t.remainingMs());

        // 预警窗口（30s）
        t.dismissWarn();
        t.startCountdown(29_000);
        if (!t.inWarnWindow() || t.isWarnDismissed()) throw new RuntimeException("warn window@29s");

        // 延长 10 分钟，离开预警窗口
        long before = t.remainingMs();
        t.extend(SleepTimer.EXTEND_MS);
        if (t.remainingMs() != before + SleepTimer.EXTEND_MS) throw new RuntimeException("extend: " + t.remainingMs());
        if (t.inWarnWindow()) throw new RuntimeException("should leave warn window after extend");

        // 到点
        t.startCountdown(1_000);
        now += 1_001;
        if (!t.isDue()) throw new RuntimeException("should be due");
        if (t.inWarnWindow()) throw new RuntimeException("due should not be warn window");

        // 播完当前关闭
        t.startEndOfVideo();
        if (t.getMode() != SleepTimer.Mode.END_OF_VIDEO) throw new RuntimeException("end-of-video mode");
        if (t.remainingMs() != 0 || t.isDue()) throw new RuntimeException("end-of-video semantics");

        // 预警窗口精确边界：正好剩余 30s 立即进入窗口，走表 1ms 后仍在窗口；dismissWarn 状态在重设时清零——补变异盲区 M16
        t.startCountdown(30_000L);
        if (!t.inWarnWindow()) throw new RuntimeException("warn window must include exact 30000ms remaining");
        now += 1L;
        if (!t.inWarnWindow()) throw new RuntimeException("warn window after +1ms still active");
        now += 29_999L; // 剩余 0
        if (t.remainingMs() != 0 || t.inWarnWindow()) throw new RuntimeException("at 0 remaining should not be in warn window");

        // 取消
        t.cancel();
        if (t.getMode() != SleepTimer.Mode.OFF || t.isRunning()) throw new RuntimeException("cancel");

        // 非法时长
        t.startCountdown(0);
        if (t.isRunning()) throw new RuntimeException("zero duration should cancel");

                // 暂停态设定倒计时：立即挂起不走表，resume 后从原剩余继续
        now = 500_000L;
        t.cancel();
        t.startCountdown(60_000L, false);
        if (t.hasRunningClock()) throw new RuntimeException("paused start should not run clock");
        now += 30_000L;
        if (t.remainingMs() != 60_000L) throw new RuntimeException("paused start leaked time: " + t.remainingMs());
        t.resume();
        now += 10_000L;
        if (t.remainingMs() != 50_000L) throw new RuntimeException("resume after paused start: " + t.remainingMs());

        // 暂停态延长仍保持暂停；播放态延长继续走表
        t.pause();
        long remBeforeExt = t.remainingMs();
        now += 5_000L;
        t.extend(10 * 60_000L, false);
        if (t.hasRunningClock()) throw new RuntimeException("paused extend should not run clock");
        now += 20_000L;
        if (t.remainingMs() != remBeforeExt + 10 * 60_000L) throw new RuntimeException("paused extend ran clock");
        t.extend(60_000L, true);
        now += 5_000L;
        if (t.remainingMs() != remBeforeExt + 11 * 60_000L - 5_000L) throw new RuntimeException("running extend failed: " + t.remainingMs());
        t.cancel();

System.out.println("SleepTimer tests OK");
    }
}
