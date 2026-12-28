import com.quarkplay.app.player.SeekMath;

/** 进度减速映射单测：验证小位移不再跳几十秒、对称性、夹紧边界和不同片长的自适应跨度。 */
public class SeekMathTest {
    public static void main(String[] a) {
        // 22分44秒（1364s）网课，横屏可滑宽 2064px：满宽 ±120s，100px(约1cm) 仅动 ~5.8s（旧版为 ~66s）
        long lectureMs = 1_364_000L;
        float w = 2064f;
        if (SeekMath.fullSpanMs(lectureMs) != 120_000L) throw new RuntimeException("lecture fullSpan");
        long d100 = SeekMath.deltaMs(100f, w, lectureMs);
        if (d100 < 4_000L || d100 > 7_000L) throw new RuntimeException("100px delta unexpected: " + d100);
        long dLeft = SeekMath.deltaMs(-100f, w, lectureMs);
        if (dLeft != -d100) throw new RuntimeException("not symmetric");

        // 目标位置夹在 [0, dur]
        if (SeekMath.targetMs(1000L, -w * 3f, w, lectureMs) != 0L) throw new RuntimeException("underflow clamp");
        if (SeekMath.targetMs(lectureMs - 1000L, w * 3f, w, lectureMs) != lectureMs) throw new RuntimeException("overflow clamp");

        // 长片 2h：满宽上限 300s；1h 恰好 300s；10s 短视频不超过片长
        if (SeekMath.fullSpanMs(7_200_000L) != 300_000L) throw new RuntimeException("2h cap");
        if (SeekMath.fullSpanMs(3_600_000L) != 300_000L) throw new RuntimeException("1h span");
        if (SeekMath.fullSpanMs(10_000L) != 10_000L) throw new RuntimeException("short clip span");

        // 横滑线性目标换算：对称增量与边界夹紧（底部进度条已恢复标准全片刻度，不走此函数）
        long base = 600_000L;
        long tPlus = SeekMath.targetMs(base, 200f, 2146f, lectureMs);
        long tMinus = SeekMath.targetMs(base, -200f, 2146f, lectureMs);
        if (tPlus <= base || tMinus >= base) throw new RuntimeException("direction wrong");
        if (Math.abs((tPlus + tMinus) - 2L * base) > 5L) throw new RuntimeException("linear asymmetry");

        System.out.println("SeekMath tests OK: lecture 100px delta=" + d100 + "ms fullSpan=" + SeekMath.fullSpanMs(lectureMs) + "ms");
    }
}
