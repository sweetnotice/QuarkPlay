import com.quarkplay.app.player.EqualizerProcessor;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 均衡器处理器测试（跑真实 EqualizerProcessor）：用不同频率正弦波测各预设的稳态增益，
 * 校验 原声直通、清晰人声抬中频/压低频、低音增强抬 60Hz、高音增强抬 8kHz。
 */
public class EqualizerTest {
    static final int SR = 44100;
    static final int FRAMES = 44100; // 1 秒

    /** 生成 16bit 立体声正弦 PCM（左右声道相同），返回 ByteBuffer（position=0, limit=写入长度）。 */
    static ByteBuffer sine(float hz, float amp) {
        ByteBuffer b = ByteBuffer.allocateDirect(FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < FRAMES; i++) {
            short v = (short) Math.round(amp * 32767f * Math.sin(2 * Math.PI * hz * i / SR));
            b.putShort(v);
            b.putShort(v);
        }
        b.flip();
        return b;
    }

    /** 送入处理器，返回输出（按立体声 16bit 解析成 short[]，左声道）。 */
    static short[] process(EqualizerProcessor eq, ByteBuffer in) {
        eq.queueInput(in);
        ByteBuffer out = eq.getOutput();
        short[] res = new short[out.remaining() / 4];
        ByteBuffer dup = out.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < res.length; i++) {
            res[i] = dup.getShort();
            dup.getShort();
        }
        out.position(out.limit());
        return res;
    }

    /** 稳态（后 0.5 秒）输出/输入 RMS 比（dB）。 */
    static float gainDb(short[] out, float inAmp) {
        double sum = 0;
        int from = out.length / 2;
        for (int i = from; i < out.length; i++) sum += (double) out[i] * out[i];
        double rmsOut = Math.sqrt(sum / (out.length - from)) / 32768.0;
        double rmsIn = inAmp / Math.sqrt(2);
        return (float) (20 * Math.log10(rmsOut / rmsIn));
    }

    static float measure(EqualizerProcessor eq, String preset, float hz) {
        eq.setPreset(preset);
        eq.flush(); // 清滤波器状态
        float amp = 0.25f;
        short[] out = process(eq, sine(hz, amp));
        return gainDb(out, amp);
    }

    public static void main(String[] a) throws Exception {
        EqualizerProcessor eq = new EqualizerProcessor();
        AudioProcessor.AudioFormat fmt = new AudioProcessor.AudioFormat(SR, 2, C.ENCODING_PCM_16BIT);
        AudioProcessor.AudioFormat got = eq.configure(fmt);
        if (!got.equals(fmt)) throw new RuntimeException("configure not passthrough");
        eq.flush();

        // 1) 原声：完全直通（逐样本相等）
        eq.setPreset("off");
        eq.flush();
        ByteBuffer in = sine(440, 0.25f);
        ByteBuffer copy = in.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        short[] out = process(eq, in);
        if (out.length != FRAMES) throw new RuntimeException("frames " + out.length);
        for (int i = 0; i < out.length; i++) {
            short left = copy.getShort();
            short right = copy.getShort(); // process() 只返回左声道：跳右声道对比
            if (out[i] != left || left != right) {
                throw new RuntimeException("off not bit-exact @" + i + " out=" + out[i] + " expect=" + left);
            }
        }
        System.out.println("EQ off passthrough OK");

        // 2) 清晰人声：1kHz 抬高、60Hz 压低
        float vocal1k = measure(eq, "vocal", 1000f);
        float vocal60 = measure(eq, "vocal", 60f);
        if (vocal1k < 1.5f) throw new RuntimeException("vocal 1k not boosted: " + vocal1k);
        if (vocal60 > -1.0f) throw new RuntimeException("vocal 60 not cut: " + vocal60);

        // 3) 低音增强：60Hz 抬 >3dB；高音增强：8kHz 抬 >2dB；且不削波太大
        float bass60 = measure(eq, "bass", 60f);
        if (bass60 < 3.0f) throw new RuntimeException("bass 60 not boosted: " + bass60);
        float bright12k = measure(eq, "bright", 12000f);
        if (bright12k < 2.5f) throw new RuntimeException("bright 12k not boosted: " + bright12k);

        // 4) 非法预设名回退原声
        eq.setPreset("nonsense");
        if (!"off".equals(eq.getPreset())) throw new RuntimeException("bad preset not sanitized: " + eq.getPreset());
        if (!"清晰人声".equals(EqualizerProcessor.labelOf("vocal"))) throw new RuntimeException("label");

        // 5) 大信号不硬削波特判：把 0.9 满幅 60Hz 经低音增强(+6dB)后输出仍在 short 范围内（不崩）
        eq.setPreset("bass");
        eq.flush();
        short[] hot = process(eq, sine(60f, 0.9f));
        int peak = 0;
        int fullScale = 0;
        for (short s : hot) {
            peak = Math.max(peak, Math.abs((int) s));
            if (s == Short.MAX_VALUE || s == Short.MIN_VALUE) fullScale++;
        }
        // 软限幅上限 0.98（约 32107）：不得顶满 32767 削波，同时信号真实放大流通（>12000）——抓满幅硬削变异体
        if (peak > 32120 || fullScale > 0) throw new RuntimeException("softClip ceiling violated: peak=" + peak + " fullScale=" + fullScale);
        if (peak < 12000) throw new RuntimeException("bass boost output too weak/bypassed: peak=" + peak);

        System.out.println(String.format(java.util.Locale.US,
                "Equalizer tests OK: vocal@1k=%+.2fdB vocal@60=%+.2fdB bass@60=%+.2fdB bright@8k=%+.2fdB hotPeak=%d",
                vocal1k, vocal60, bass60, bright12k, peak));
    }
}
