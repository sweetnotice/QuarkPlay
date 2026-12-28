import com.quarkplay.app.player.ChannelBalanceProcessor;
import com.quarkplay.app.player.VocalRepairProcessor;

import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * 网课修音 + 声道平衡/单声道合并处理器测试（直接跑真实 BaseAudioProcessor 子类）。
 */
public class VocalChannelTest {
    static final int SR = 48000;
    static final int FRAMES = SR; // 1 秒

    static ByteBuffer stereoSine(float hz, float amp) {
        ByteBuffer b = ByteBuffer.allocateDirect(FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < FRAMES; i++) {
            short v = (short) Math.round(amp * 32767f * Math.sin(2 * Math.PI * hz * i / SR));
            b.putShort(v);
            b.putShort(v);
        }
        b.flip();
        return b;
    }

    static ByteBuffer stereoConst(int l, int r) {
        ByteBuffer b = ByteBuffer.allocateDirect(FRAMES * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < FRAMES; i++) { b.putShort((short) l); b.putShort((short) r); }
        b.flip();
        return b;
    }

    /** 送入处理器并收干输出，按 short[] 返回（L,R 交错）。 */
    static short[] process(androidx.media3.common.audio.BaseAudioProcessor p, ByteBuffer in) {
        p.queueInput(in);
        ByteBuffer out = p.getOutput();
        short[] res = new short[out.remaining() / 2];
        ByteBuffer dup = out.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < res.length; i++) res[i] = dup.getShort();
        out.position(out.limit());
        return res;
    }

    static float gainDb(short[] interleaved, float inAmp) {
        double sum = 0;
        int from = (interleaved.length / 2) / 2 * 2; // 后半段左声道
        for (int i = from; i < interleaved.length; i += 2) sum += (double) interleaved[i] * interleaved[i];
        double rmsOut = Math.sqrt(sum / ((interleaved.length - from) / 2)) / 32768.0;
        return (float) (20 * Math.log10(rmsOut / (inAmp / Math.sqrt(2))));
    }

    static float repairGain(VocalRepairProcessor p, float hz) {
        p.setEnabled(true);
        p.flush();
        float amp = 0.1f; // 小信号避开软限幅，纯线性区测增益
        return gainDb(process(p, stereoSine(hz, amp)), amp);
    }

    public static void main(String[] a) throws Exception {
        AudioProcessor.AudioFormat fmt = new AudioProcessor.AudioFormat(SR, 2, C.ENCODING_PCM_16BIT);

        // ---- ChannelBalanceProcessor ----
        ChannelBalanceProcessor cb = new ChannelBalanceProcessor();
        if (!cb.configure(fmt).equals(fmt)) throw new RuntimeException("cb configure");
        cb.flush();

        // 1) 默认直通逐样本相等
        short[] pas = process(cb, stereoSine(440, 0.3f));
        ByteBuffer chk = stereoSine(440, 0.3f);
        for (short s : pas) if (s != chk.getShort()) throw new RuntimeException("cb default not bit-exact");

        // 2) 单声道合并：L=16000 R=-8000 -> 两边都约 4000
        cb.setMono(true);
        short[] mono = process(cb, stereoConst(16000, -8000));
        for (int i = 0; i < mono.length; i += 2) {
            if (mono[i] != mono[i + 1] || Math.abs(mono[i] - 4000) > 2) {
                throw new RuntimeException("mono merge wrong @ " + i + ": " + mono[i] + "," + mono[i + 1]);
            }
        }
        if (!cb.isMono()) throw new RuntimeException("isMono state");

        // 3) 平衡 -100 只听左 / +100 只听右 / +50 左减半
        cb.setMono(false);
        cb.setBalance(-100);
        short[] lOnly = process(cb, stereoConst(10000, 10000));
        for (int i = 0; i < lOnly.length; i += 2) if (lOnly[i] != 10000 || lOnly[i + 1] != 0) throw new RuntimeException("balance -100");
        cb.setBalance(100);
        short[] rOnly = process(cb, stereoConst(10000, 10000));
        for (int i = 0; i < rOnly.length; i += 2) if (rOnly[i] != 0 || rOnly[i + 1] != 10000) throw new RuntimeException("balance +100");
        cb.setBalance(50);
        short[] halfL = process(cb, stereoConst(10000, 10000));
        if (Math.abs(halfL[0] - 5000) > 2 || halfL[1] != 10000) throw new RuntimeException("balance +50");
        cb.setBalance(500); // 越界夹紧
        if (cb.getBalance() != 100) throw new RuntimeException("balance clamp");
        if (!"居中".equals(ChannelBalanceProcessor.balanceLabel(0))) throw new RuntimeException("label center");
        System.out.println("ChannelBalance tests OK (passthrough / mono merge / L-R isolation / balance 50)");

        // ---- VocalRepairProcessor ----
        VocalRepairProcessor vr = new VocalRepairProcessor();
        if (!vr.configure(fmt).equals(fmt)) throw new RuntimeException("vr configure");
        vr.flush();

        // 4) 关闭时逐样本直通
        vr.setEnabled(false);
        short[] offOut = process(vr, stereoSine(440, 0.3f));
        ByteBuffer offIn = stereoSine(440, 0.3f);
        for (short s : offOut) if (s != offIn.getShort()) throw new RuntimeException("vr off not bit-exact");

        // 5) 开启：180Hz 净衰减、2200Hz 净提升、两者差 > 13dB（理论约 -3.6dB / +12dB / 差 15.6dB）
        float g180 = repairGain(vr, 180f);
        float g2200 = repairGain(vr, 2200f);
        float g60 = repairGain(vr, 60f);
        if (g180 > -2.5f) throw new RuntimeException("180Hz not cut enough: " + g180);
        if (g2200 < 9.0f) throw new RuntimeException("2200Hz not boosted enough: " + g2200);
        if (g2200 - g180 < 13f) throw new RuntimeException("presence/low-mid ratio improvement too small: " + (g2200 - g180));

        // 6) 大信号热输入不硬削波（上限 0.86*32768 ≈ 28180）
        vr.setEnabled(true);
        vr.flush();
        int peak = 0;
        for (short s : process(vr, stereoSine(60f, 0.95f))) peak = Math.max(peak, Math.abs(s));
        if (peak > 28300) throw new RuntimeException("limiter ceiling exceeded: peak=" + peak);

        // 6b) 声道平衡非对称输入（L != R）抓「增益作用到错误侧」变异体——补盲区 M09
        cb.setMono(false);
        cb.setBalance(50);
        cb.flush();
        short[] asymP = process(cb, stereoConst(20000, 4000));
        if (Math.abs(asymP[0] - 10000) > 2 || asymP[1] != 4000) {
            throw new RuntimeException("asymmetric balance +50 wrong: L=" + asymP[0] + " R=" + asymP[1]);
        }
        cb.setBalance(-50);
        cb.flush();
        short[] asymN = process(cb, stereoConst(20000, 4000));
        if (asymN[0] != 20000 || Math.abs(asymN[1] - 2000) > 2) {
            throw new RuntimeException("asymmetric balance -50 wrong: L=" + asymN[0] + " R=" + asymN[1]);
        }

        // 6c) 修音软限幅有效测试信号：2200Hz 在该滤波链是 +12dB 提升段（60Hz 衰减段根本进不了限幅区）——杀 M11/M12
        vr.setEnabled(true);
        vr.flush();
        int limPeak = 0, vrFull = 0;
        for (short s : process(vr, stereoSine(2200f, 0.5f))) {
            limPeak = Math.max(limPeak, Math.abs((int) s));
            if (s == Short.MAX_VALUE || s == Short.MIN_VALUE) vrFull++;
        }
        if (limPeak < 27000 || limPeak > 28200 || vrFull > 0) {
            throw new RuntimeException("VR limiter not engaging correctly on 2.2kHz hot sine: peak=" + limPeak + " full=" + vrFull);
        }

        // 6d) 关态 configure 后、未跑任何关闭帧之前就开启 -> 系数必须已重建、输出非零静音——P0-2 回归单测
        VocalRepairProcessor freshVr = new VocalRepairProcessor();
        if (!freshVr.configure(fmt).equals(fmt)) throw new RuntimeException("freshVr configure");
        freshVr.setEnabled(true); // 此时 enabled 原默认 false，不先跑禁用块直接开启
        int freshPeak = 0;
        for (short s : process(freshVr, stereoSine(2200f, 0.3f))) freshPeak = Math.max(freshPeak, Math.abs((int) s));
        if (freshPeak < 10000) throw new RuntimeException("VR zero-output bug reproduced: fresh peak=" + freshPeak);

        // 7) 开启后再关回 -> 恢复逐样本直通（无滤波器残留）
        vr.setEnabled(false);
        short[] offAgain = process(vr, stereoSine(440, 0.3f));
        ByteBuffer offIn2 = stereoSine(440, 0.3f);
        for (short s : offAgain) if (s != offIn2.getShort()) throw new RuntimeException("vr re-off not bit-exact");

        System.out.println(String.format(Locale.US,
                "VocalRepair tests OK: gain60=%+.2fdB gain180=%+.2fdB gain2.2k=%+.2fdB ratioDiff=%.2fdB hot60Peak=%d",
                g60, g180, g2200, g2200 - g180, peak));
    }
}
