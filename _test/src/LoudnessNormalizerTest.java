import com.quarkplay.app.player.LoudnessNormalizer;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 音量统一测试：直接驱动真实 LoudnessNormalizer（替换原先测试内部镜像 Norm 的假保护——镜像测法改真类源码也不会挂）。
 * 校验：说话->停顿->再说话停顿期增益不漂移、开口增益不涨、静音期不拉低电平、MAX_GAIN 上限、软限幅 0.98 不顶满、关态直通。
 */
public class LoudnessNormalizerTest {
    static final int SR = 44100;

    private static LoudnessNormalizer newConfigured() throws Exception {
        LoudnessNormalizer ln = new LoudnessNormalizer();
        AudioProcessor.AudioFormat fmt = new AudioProcessor.AudioFormat(SR, 2, C.ENCODING_PCM_16BIT);
        ln.configure(fmt);
        ln.flush();
        ln.setEnabled(true);
        return ln;
    }

    /** 分块送入正弦 16bit PCM 到真实处理器并收干输出，返回块内输出最大绝对幅值并统计满幅样本数。 */
    static int feed(LoudnessNormalizer ln, float amp, double totalSeconds, int periodSamples, int[] fullScaleCounter) {
        int chunkFrames = 2205; // 50ms
        int remainingFrames = (int) Math.round(totalSeconds * SR);
        int peak = 0;
        while (remainingFrames > 0) {
            int n = Math.min(chunkFrames, remainingFrames);
            ByteBuffer in = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.LITTLE_ENDIAN);
            short[] raw = new short[n * 2];
            for (int i = 0; i < n; i++) {
                // 以绝对样本序号计算相位，跨块相位连续
                short v = (short) Math.round(amp * 32767f * Math.sin(2 * Math.PI * (double) sampleCursor / periodSamples));
                sampleCursor++;
                in.putShort(v);
                in.putShort(v);
                raw[i * 2] = v;
                raw[i * 2 + 1] = v;
            }
            in.flip();
            ln.queueInput(in);
            ByteBuffer out = ln.getOutput();
            ByteBuffer dup = out.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            int j = 0;
            while (dup.hasRemaining()) {
                short s = dup.getShort();
                int a = Math.abs((int) s);
                if (a > peak) peak = a;
                if (s == Short.MAX_VALUE || s == Short.MIN_VALUE) fullScaleCounter[0]++;
                if (!ln.isEnabled() && j < raw.length) {
                    if (s != raw[j]) throw new RuntimeException("off not bit-exact passthrough");
                }
                j++;
            }
            remainingFrames -= n;
        }
        return peak;
    }

    private static int sampleCursor = 0;

    public static void main(String[] a) throws Exception {
        int[] fullScale = new int[1];

        // 1) 说话 2s -> 近静音停顿 1.5s -> 再说话 2s（真实 LoudnessNormalizer）
        sampleCursor = 0;
        LoudnessNormalizer ln = newConfigured();
        feed(ln, 0.5f, 2.0, 100, fullScale);
        float g1 = ln.getGainDb();
        if (g1 < -25f || g1 > -2f) throw new RuntimeException("unexpected speech gain dB: " + g1);
        feed(ln, 0.0005f, 1.5, 50, fullScale); // 幅度 0.0005 < SAMPLE_GATE_ABS 0.004，停顿不应把电平/增益拉高
        float gPause = ln.getGainDb();
        if (Math.abs(gPause - g1) > 0.3f) {
            throw new RuntimeException("gain drifted during pause (gate failed): " + g1 + " -> " + gPause);
        }
        feed(ln, 0.5f, 2.0, 100, fullScale);
        float g2 = ln.getGainDb();
        if (g2 > gPause + 0.8f) throw new RuntimeException("gain surged on speech onset: " + gPause + " -> " + g2);
        if (g2 < -25f) throw new RuntimeException("gain collapsed too low: " + g2);
        if (fullScale[0] != 0) throw new RuntimeException("speech hit full scale samples: " + fullScale[0]);

        // 2) MAX_GAIN 上限测试：持续弱声 0.006 共 40s，增益不应超过 +12dB（12.04dB 附近）——杀上限删除变异体
        sampleCursor = 0;
        LoudnessNormalizer weak = newConfigured();
        for (int i = 0; i < 20; i++) feed(weak, 0.006f, 2.0, 100, fullScale);
        float gWeak = weak.getGainDb();
        if (gWeak > 12.3f) throw new RuntimeException("MAX_GAIN ceiling removed: gainDb=" + gWeak);
        if (gWeak < 8f) throw new RuntimeException("weak signal not boosted enough: " + gWeak);

        // 3) 软限幅上限 0.98：满幅 0.9 热输入输出也不得顶到 ±32767
        sampleCursor = 0;
        LoudnessNormalizer hot = newConfigured();
        int hotPeak = feed(hot, 0.9f, 1.5, 100, fullScale);
        if (hotPeak > 32120 || fullScale[0] > 0) throw new RuntimeException("normalizer softClip not capping below full scale: peak=" + hotPeak);

        // 4) 关态直通逐样本一致 + 重开从 1.0 平滑过渡（不沿用旧大增益突跳）
        hot.setEnabled(false);
        feed(hot, 0.5f, 0.5, 100, fullScale);
        if (hot.getGainDb() != 0f) throw new RuntimeException("gainDb should display 0 when disabled");
        hot.setEnabled(true);
        feed(hot, 0.3f, 0.1, 100, fullScale); // 刚重开 0.1s，增益刚从 1.0(0dB) 平滑出发，不应瞬间跳到十几 dB
        float gReopen = hot.getGainDb();
        if (Math.abs(gReopen) > 6f) throw new RuntimeException("gain jumped abruptly on re-enable: " + gReopen);

        System.out.println(String.format(java.util.Locale.US,
                "LoudnessNormalizer(real) tests OK: sp1=%.2fdB pause=%.2fdB sp2=%.2fdB weakMax=%.2fdB hotPeak=%d reopen=%.2fdB",
                g1, gPause, g2, gWeak, hotPeak, gReopen));
    }
}
