import com.quarkplay.app.player.SeekCoalescer;

/** 首跳即时+尾随合并状态机单测：验证 14 连跳只产生首+尾 2 次 seek、位移累计不丢、慢速单点不重复跳。 */
public class SeekCoalescerTest {
    public static void main(String[] a) {
        long dur = 1_364_000L;
        // 场景1：14 次双击快进（模拟每 400ms 来一次，450ms 窗口内），只产生 1 次首跳 + 1 次尾随
        SeekCoalescer c = new SeekCoalescer(450L);
        long curPos = 50_000L;
        int immediateCount = 0;
        for (int i = 0; i < 14; i++) {
            long r = c.onSeekRequest(curPos, 10_000L, dur);
            if (r != SeekCoalescer.NONE) {
                immediateCount++;
                curPos = r; // 播放器已跳到此位置（模拟停手前位置随首跳/尾随变化）
            }
        }
        long flushR = c.onFlush();
        int totalCommits = immediateCount + (flushR != SeekCoalescer.NONE ? 1 : 0);
        if (totalCommits != 2) throw new RuntimeException("expected 2 commits, got " + totalCommits);
        if (immediateCount != 1 || flushR != 50_000L + 140_000L) {
            throw new RuntimeException("accumulated target wrong: lead=" + immediateCount + " tail=" + flushR);
        }

        // 场景2：慢速单点（每次间隔大于窗口）：每次立即生效，onFlush 不再重复跳
        SeekCoalescer slow = new SeekCoalescer(450L);
        long r1 = slow.onSeekRequest(100_000L, 10_000L, dur);
        long f1 = slow.onFlush();
        long r2 = slow.onSeekRequest(100_000L, 10_000L, dur);
        if (r1 != 110_000L || f1 != SeekCoalescer.NONE || r2 != 110_000L) {
            throw new RuntimeException("slow single tap behavior wrong: " + r1 + "," + f1 + "," + r2);
        }

        // 场景3：边界夹紧与 cancel 丢弃未提交尾随
        SeekCoalescer edge = new SeekCoalescer(450L);
        edge.onSeekRequest(5_000L, -10_000L, dur); // 首跳夹紧到 0
        edge.onSeekRequest(0L, -10_000L, dur);     // 累计也夹到 0 -> 与首跳一致，flush 无需再跳
        if (edge.onFlush() != SeekCoalescer.NONE) throw new RuntimeException("clamp flush should be NONE");
        edge.onSeekRequest(50_000L, 10_000L, dur);
        edge.onSeekRequest(50_000L, 10_000L, dur);
        edge.cancel();
        if (edge.onFlush() != SeekCoalescer.NONE) throw new RuntimeException("cancel must drop trailing");

        // 场景4：片长上界夹紧（防尾随累计冲过片长）——补变异盲区 M04
        SeekCoalescer top = new SeekCoalescer(450L);
        long upper = top.onSeekRequest(dur - 10_000L, 30_000L, dur);
        if (upper != dur) throw new RuntimeException("upper clamp failed: " + upper);
        long upper2 = top.onSeekRequest(upper, 10_000L, dur);
        if (upper2 != SeekCoalescer.NONE || top.onFlush() != SeekCoalescer.NONE) {
            throw new RuntimeException("at duration tail should need no extra trailing seek");
        }

        System.out.println("SeekCoalescer tests OK: 14连跳仅 " + totalCommits + " 次seek，累计位移精确到 +140s");
    }
}
