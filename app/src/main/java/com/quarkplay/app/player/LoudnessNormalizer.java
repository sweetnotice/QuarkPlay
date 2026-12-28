package com.quarkplay.app.player;

import static androidx.media3.common.C.ENCODING_PCM_16BIT;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;

/**
 * 音量统一（响度归一化）音频处理器。
 *
 * 思路：用“长时语声电平”作参考，把有声段拉向目标响度（约 -19 dBFS）：
 *  - 只统计有声样本（原始幅度高于门限）的包络并缓慢更新长时电平，静音/底噪完全不参与；
 *  - 因此“停顿后突然开口”不会被当成弱声把增益放大（旧实现静音时增益冲到上限、开口前几个字爆音再回落）；
 *  - 增益下调快（防瞬间过响）、上调慢（避免每句话开头忽大忽小），限制在 [-12dB, +12dB]；
 *  - 输出前做软限幅。运行在 ExoPlayer 音频线程，不改变采样率与声道数。
 */
public class LoudnessNormalizer extends BaseAudioProcessor {
    private static final float TARGET_ABS = 0.115f;       // 约 -19 dBFS（包络目标）
    private static final float MAX_GAIN = 4.0f;           // +12 dB
    private static final float MIN_GAIN = 0.25f;          // -12 dB
    /** 有声样本门限：原始幅度低于此值视为静音/底噪，不参与电平统计。 */
    private static final float SAMPLE_GATE_ABS = 0.004f;
    /** 长时语声电平初始假设（正常说话约 -15 dBFS），避免起播第一句被放大。 */
    private static final float INIT_LEVEL = 0.18f;

    private volatile boolean enabled = true;
    private volatile float currentGainDb = 0f;

    private float attackCoef = 0.02f;
    private float releaseCoef = 0.0008f;
    private float gainDownCoef = 0.001f;
    private float gainUpCoef = 0.0002f;
    private float levelCoef = 0.00002f;

    private float envelope = 0.0f;
    private float speechLevel = INIT_LEVEL;
    private float gain = 1.0f;
    private int channels = 2;
    private int sampleRate = 44100;

    /** 请求音频线程在下一块输入前复位包络/增益状态（跨线程安全，避免重开时直接套用旧大增益跳变）。 */
    private volatile boolean pendingStateReset = false;

    public void setEnabled(boolean on) {
        if (this.enabled != on) pendingStateReset = true;
        this.enabled = on;
        if (!on) currentGainDb = 0f;
    }

    public boolean isEnabled() { return enabled; }

    /** 当前实际增益（dB），供界面展示。 */
    public float getGainDb() { return currentGainDb; }

    @Override
    public AudioFormat onConfigure(AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != ENCODING_PCM_16BIT) {
            return AudioFormat.NOT_SET;
        }
        if (inputAudioFormat.channelCount != 1 && inputAudioFormat.channelCount != 2) {
            return AudioFormat.NOT_SET;
        }
        channels = inputAudioFormat.channelCount;
        sampleRate = inputAudioFormat.sampleRate;
        // 时间常数（按采样率折算）：包络 attack ~12ms / release ~300ms；
        // 增益下调 ~40ms（防止瞬间过响）/ 上调 ~350ms（避免开头突增）；
        // 语声电平参考更新很慢（约 1s），只用于“这一段说话整体多响”的判断。
        attackCoef = coefForMs(12f);
        releaseCoef = coefForMs(300f);
        gainDownCoef = coefForMs(40f);
        gainUpCoef = coefForMs(350f);
        levelCoef = coefForMs(1000f);
        return inputAudioFormat;
    }

    private float coefForMs(float ms) {
        float samples = Math.max(1f, sampleRate * ms / 1000f);
        return (float) (1.0 - Math.exp(-1.0 / samples));
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining <= 0) return;
        if (pendingStateReset) {
            pendingStateReset = false;
            envelope = 0.0f;
            speechLevel = INIT_LEVEL;
            gain = 1.0f;
            currentGainDb = 0f;
        }
        int frameBytes = 2 * channels;
        int frames = remaining / frameBytes;
        if (frames <= 0) { inputBuffer.position(inputBuffer.limit()); return; }
        ByteBuffer out = replaceOutputBuffer(frames * frameBytes);

        if (!enabled) {
            out.put(inputBuffer);
            out.flip();
            inputBuffer.position(inputBuffer.limit());
            return;
        }

        float env = envelope;
        float level = speechLevel;
        float g = gain;
        for (int i = 0; i < frames; i++) {
            float v0 = 0f, v1 = 0f;
            float inst = 0f;
            for (int c = 0; c < channels; c++) {
                short sh = inputBuffer.getShort();
                float v = sh / 32768f;
                if (c == 0) v0 = v; else v1 = v;
                float a = Math.abs(v);
                if (a > inst) inst = a;
            }
            // 包络跟随：起音快、释放稍慢
            env += (inst - env) * (inst > env ? attackCoef : releaseCoef);

            // 只在原始样本确实有声时才更新“长时语声电平”，静音时保持不变
            if (inst > SAMPLE_GATE_ABS) {
                level += (env - level) * levelCoef;
            }

            float target = TARGET_ABS / Math.max(level, 0.004f);
            if (target > MAX_GAIN) target = MAX_GAIN;
            if (target < MIN_GAIN) target = MIN_GAIN;
            // 下调快、上调慢：语音开头不会先放大再回落，也不随停顿忽大忽小
            g += (target - g) * (target < g ? gainDownCoef : gainUpCoef);

            for (int c = 0; c < channels; c++) {
                float v = (c == 0 ? v0 : v1) * g;
                v = softClip(v);
                int s = (int) Math.round(v * 32767f);
                if (s > 32767) s = 32767;
                if (s < -32768) s = -32768;
                out.putShort((short) s);
            }
        }
        out.flip();
        inputBuffer.position(inputBuffer.limit());
        envelope = env;
        speechLevel = level;
        gain = g;
        currentGainDb = (float) (20.0 * Math.log10(Math.max(g, 0.0001f)));
    }

    /** 软限幅：小信号线性，接近满幅时平滑压缩；上限收至 0.98（约 -0.17dBFS），绝不顶满 32767 削波。 */
    private static float softClip(float v) {
        final float a = Math.abs(v);
        final float knee = 0.92f, ceiling = 0.98f;
        if (a <= knee) return v;
        float over = (a - knee) / (ceiling - knee);
        float limited = knee + (ceiling - knee) * (float) Math.tanh(over);
        return v < 0 ? -limited : limited;
    }

    @Override
    protected void onFlush() {
        envelope = 0.0f;
        speechLevel = INIT_LEVEL;
        gain = 1.0f;
        currentGainDb = 0f;
    }

    @Override
    protected void onReset() {
        envelope = 0.0f;
        speechLevel = INIT_LEVEL;
        gain = 1.0f;
        currentGainDb = 0f;
    }
}
