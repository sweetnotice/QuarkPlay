package com.quarkplay.app.player;

import static androidx.media3.common.C.ENCODING_PCM_16BIT;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;

/**
 * 网课修音处理器（针对换麦后低频/低中频严重轰头、人声被埋住的网课片源）。
 * 链路（RBJ biquad，16bit PCM，不改变采样率与声道数）：
 *  1. 90Hz 高通（Q=0.7071，12dB/oct 滚降，去掉次低频轰头与喷麦低频）
 *  2. 180Hz 峰值衰减 -8dB（Q=1.1，压掉 150～250Hz 闷轰主体）
 *  3. 95Hz 峰值衰减 -4dB（Q=1.0，补强低中频清理）
 *  4. 2200Hz 峰值提升 +5.5dB（Q=1.2，拉回被埋住的人声清晰度）
 *  5. 4000Hz 峰值提升 +2.5dB（Q=1.5，补一点齿音/明亮度）
 * 之后加 +6dB 补偿增益，最后做软限幅（knee 0.78、上限 0.86 约 -1.3dBFS，绝不硬削波）。
 * 接在 LoudnessNormalizer 与 EqualizerProcessor 之前；关闭时逐样本直通。
 */
public class VocalRepairProcessor extends BaseAudioProcessor {
    private static final int MAX_CHANNELS = 8;
    private static final int STAGES = 5;
    /** 补偿增益（+6dB），补回低频衰减损失的整体响度。 */
    private static final float MAKEUP_GAIN = 2.0f;

    private volatile boolean enabled = false;

    private boolean configuredEnabled = false;
    private int channels = 2;
    private int sampleRate = 48000;
    /** 每级 biquad 系数：b0,b1,b2,a1,a2（已按 a0 归一化）。 */
    private final float[][] coef = new float[STAGES][5];
    private final float[][] s1 = new float[MAX_CHANNELS][STAGES];
    private final float[][] s2 = new float[MAX_CHANNELS][STAGES];

    public void setEnabled(boolean on) { this.enabled = on; }
    public boolean isEnabled() { return enabled; }

    @Override
    public AudioFormat onConfigure(AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != ENCODING_PCM_16BIT) return AudioFormat.NOT_SET;
        if (inputAudioFormat.channelCount < 1) return AudioFormat.NOT_SET;
        channels = inputAudioFormat.channelCount;
        sampleRate = inputAudioFormat.sampleRate > 0 ? inputAudioFormat.sampleRate : 48000;
        // 标记系数失效，下一块数据强制重建；不可写 !enabled（关态 configure 后首帧前开启会误判已就绪导致零系数静音）
        configuredEnabled = false;
        clearStates();
        return inputAudioFormat;
    }

    private static double[] highpass(double fs, double f0, double q) {
        double w0 = 2.0 * Math.PI * f0 / fs;
        double cos = Math.cos(w0), sin = Math.sin(w0);
        double alpha = sin / (2.0 * q);
        double b0 = (1 + cos) / 2.0, b1 = -(1 + cos), b2 = (1 + cos) / 2.0;
        double a0 = 1 + alpha, a1 = -2 * cos, a2 = 1 - alpha;
        return new double[]{b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
    }

    private static double[] peaking(double fs, double f0, double q, double gainDb) {
        double w0 = 2.0 * Math.PI * f0 / fs;
        double cos = Math.cos(w0), sin = Math.sin(w0);
        double A = Math.pow(10.0, gainDb / 40.0);
        double alpha = sin / (2.0 * q);
        double b0 = 1 + alpha * A, b1 = -2 * cos, b2 = 1 - alpha * A;
        double a0 = 1 + alpha / A, a1 = -2 * cos, a2 = 1 - alpha / A;
        return new double[]{b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
    }

    private void ensureCoefficients() {
        boolean on = enabled;
        if (on == configuredEnabled) return;
        configuredEnabled = on;
        clearStates();
        if (!on) return;
        double fs = sampleRate;
        writeCoef(0, highpass(fs, Math.min(90.0, fs * 0.45), 0.70710678));
        writeCoef(1, peaking(fs, Math.min(180.0, fs * 0.45), 1.1, -8.0));
        writeCoef(2, peaking(fs, Math.min(95.0, fs * 0.45), 1.0, -4.0));
        writeCoef(3, peaking(fs, Math.min(2200.0, fs * 0.45), 1.2, 5.5));
        writeCoef(4, peaking(fs, Math.min(4000.0, fs * 0.45), 1.5, 2.5));
    }

    private void writeCoef(int idx, double[] c) {
        for (int k = 0; k < 5; k++) coef[idx][k] = (float) c[k];
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining <= 0) return;
        int ch = channels;
        int frameBytes = 2 * ch;
        int frames = remaining / frameBytes;
        if (frames <= 0) { inputBuffer.position(inputBuffer.limit()); return; }

        ByteBuffer out = replaceOutputBuffer(frames * frameBytes);
        if (!enabled || ch > MAX_CHANNELS) {
            configuredEnabled = false; // 下次开启时强制重建并清状态
            out.put(inputBuffer);
            out.flip();
            inputBuffer.position(inputBuffer.limit());
            return;
        }

        ensureCoefficients();
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < ch; c++) {
                float x = inputBuffer.getShort() / 32768f;
                for (int k = 0; k < STAGES; k++) {
                    float[] ck = coef[k];
                    float y = ck[0] * x + s1[c][k];
                    s1[c][k] = ck[1] * x - ck[3] * y + s2[c][k];
                    s2[c][k] = ck[2] * x - ck[4] * y;
                    x = y;
                }
                x = limit(x * MAKEUP_GAIN);
                int v = Math.round(x * 32767f);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                out.putShort((short) v);
            }
        }
        out.flip();
        inputBuffer.position(inputBuffer.limit());
    }

    /** 软限幅：0.78 以下线性，之上平滑压缩到 0.86 上限以内。 */
    private static float limit(float v) {
        float a = Math.abs(v);
        final float knee = 0.78f;
        final float ceiling = 0.86f;
        if (a <= knee) return v;
        float over = (a - knee) / (1f - knee);
        float limited = knee + (ceiling - knee) * (float) Math.tanh(over);
        return v < 0 ? -limited : limited;
    }

    private void clearStates() {
        for (int c = 0; c < MAX_CHANNELS; c++) {
            for (int k = 0; k < STAGES; k++) { s1[c][k] = 0f; s2[c][k] = 0f; }
        }
    }

    @Override protected void onFlush() { clearStates(); }
    @Override protected void onReset() { clearStates(); configuredEnabled = false; }
}
