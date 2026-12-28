package com.quarkplay.app.player;

import static androidx.media3.common.C.ENCODING_PCM_16BIT;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;
import java.util.Locale;

/**
 * 均衡器（EQ）音频处理器：5 段峰值滤波（60Hz / 230Hz / 910Hz / 3.6kHz / 14kHz），
 * 按预设给各段加/减 dB；运行在 ExoPlayer 音频线程，16bit PCM 逐样本处理，不改变采样率与声道数。
 * 预设切换只写 volatile 字段，音频线程在下一块数据开头重建 biquad 系数（懒生效），无需加锁。
 */
public class EqualizerProcessor extends BaseAudioProcessor {
    /** 预设 id / 名称 / 说明，三者下标一一对应；第一个是原声（全 0 直通）。 */
    public static final String[] PRESET_IDS = {"off", "vocal", "pop", "bass", "bright", "cinema"};
    public static final String[] PRESET_LABELS = {"原声", "清晰人声", "流行", "低音增强", "高音增强", "影院"};
    public static final String[] PRESET_DESCS = {
            "关闭均衡器，不改变声音",
            "压低低频、抬高 1k～4k，人声更清楚",
            "中高频微抬，适合流行乐",
            "加强 60～230Hz 低频，鼓点更足",
            "抬高 3.6k 以上高频，声音更亮",
            "低频和高频两端抬起，电影感更宽"
    };

    /** 各段中心频率（Hz）。 */
    private static final float[] BAND_HZ = {60f, 230f, 910f, 3600f, 14000f};
    /** 峰值滤波 Q 值（约 1 个倍频程宽，过渡自然）。 */
    private static final float BAND_Q = 1.0f;
    private static final int BANDS = 5;
    private static final int MAX_CHANNELS = 8;
    /** 每段最大增益（dB），系数计算时再夹一次，防止误配把增益给爆。 */
    private static final float MAX_GAIN_DB = 9f;

    /** 各预设每段增益（dB），列顺序同 BAND_HZ。 */
    private static final float[][] PRESET_GAIN_DB = {
            {0f, 0f, 0f, 0f, 0f},          // 原声
            {-3f, -1.5f, 2.5f, 3.5f, 1f},  // 清晰人声
            {-1f, 1.5f, 2.5f, 2f, 0.5f},   // 流行
            {6f, 3f, 0.5f, 0f, 1f},        // 低音增强
            {0f, -1f, 1f, 3f, 4f},         // 高音增强
            {4f, 0.5f, 1f, 3f, 2.5f},      // 影院
    };

    private volatile String presetId = PRESET_IDS[0];

    // 以下状态只在音频线程访问
    private String activePreset = null;
    private int channels = 2;
    private int sampleRate = 44100;
    private boolean bypass = true;
    /** 每段 biquad 系数：b0,b1,b2,a1,a2（已按 a0 归一化）。 */
    private final float[][] coef = new float[BANDS][5];
    /** 每声道每段的直接 II 型转置状态。 */
    private final float[][] s1 = new float[MAX_CHANNELS][BANDS];
    private final float[][] s2 = new float[MAX_CHANNELS][BANDS];

    /** 切换预设（任意线程可调）；非法 id 当作原声。 */
    public void setPreset(String id) {
        presetId = cleanId(id);
    }

    public String getPreset() { return presetId; }

    private static String cleanId(String id) {
        if (id != null) {
            for (String pid : PRESET_IDS) if (pid.equals(id)) return id;
        }
        return PRESET_IDS[0];
    }

    private static int indexOf(String id) {
        String cid = cleanId(id);
        for (int i = 0; i < PRESET_IDS.length; i++) if (PRESET_IDS[i].equals(cid)) return i;
        return 0;
    }

    /** 预设中文名（id 非法时返回“原声”）。 */
    public static String labelOf(String id) {
        return PRESET_LABELS[indexOf(id)];
    }

    @Override
    public AudioProcessor.AudioFormat onConfigure(AudioProcessor.AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != ENCODING_PCM_16BIT) return AudioFormat.NOT_SET;
        if (inputAudioFormat.channelCount < 1 || inputAudioFormat.channelCount > MAX_CHANNELS) {
            return AudioFormat.NOT_SET;
        }
        channels = inputAudioFormat.channelCount;
        sampleRate = inputAudioFormat.sampleRate > 0 ? inputAudioFormat.sampleRate : 44100;
        activePreset = null; // 强制重建系数
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining <= 0) return;
        int frameBytes = 2 * channels;
        int frames = remaining / frameBytes;
        if (frames <= 0) { inputBuffer.position(inputBuffer.limit()); return; }

        ensureCoefficients();
        ByteBuffer out = replaceOutputBuffer(frames * frameBytes);
        if (bypass) {
            out.put(inputBuffer);
            out.flip();
            inputBuffer.position(inputBuffer.limit());
            return;
        }

        float[][] c = coef;
        for (int f = 0; f < frames; f++) {
            for (int ch = 0; ch < channels; ch++) {
                float x = inputBuffer.getShort() / 32768f;
                float[] st1 = s1[ch];
                float[] st2 = s2[ch];
                for (int k = 0; k < BANDS; k++) {
                    float[] ck = c[k];
                    float y = ck[0] * x + st1[k];
                    st1[k] = ck[1] * x - ck[3] * y + st2[k];
                    st2[k] = ck[2] * x - ck[4] * y;
                    x = y;
                }
                x = softClip(x);
                int v = Math.round(x * 32767f);
                if (v > 32767) v = 32767;
                else if (v < -32768) v = -32768;
                out.putShort((short) v);
            }
        }
        out.flip();
        inputBuffer.position(inputBuffer.limit());
    }

    /** 预设或采样率变化时重建 5 段峰值滤波系数（RBJ Audio EQ Cookbook 公式）。 */
    private void ensureCoefficients() {
        String id = cleanId(presetId);
        if (id.equals(activePreset)) return;
        activePreset = id;
        float[] gains = PRESET_GAIN_DB[indexOf(id)];
        bypass = true;
        for (int k = 0; k < BANDS; k++) {
            if (Math.abs(gains[k]) > 0.01f) { bypass = false; break; }
        }
        clearStates();
        if (bypass) return;

        double fs = sampleRate;
        for (int k = 0; k < BANDS; k++) {
            float gainDb = Math.max(-MAX_GAIN_DB, Math.min(MAX_GAIN_DB, gains[k]));
            // 中心频率太靠近奈奎斯特（如 16k 采样率下的 14k 段）时压到 0.45fs，避免系数发散
            double f0 = Math.min(BAND_HZ[k], fs * 0.45);
            double w0 = 2.0 * Math.PI * f0 / fs;
            double cos = Math.cos(w0);
            double sin = Math.sin(w0);
            double A = Math.pow(10.0, gainDb / 40.0);
            double alpha = sin / (2.0 * BAND_Q);
            double b0 = 1 + alpha * A;
            double b1 = -2 * cos;
            double b2 = 1 - alpha * A;
            double a0 = 1 + alpha / A;
            double a1 = -2 * cos;
            double a2 = 1 - alpha / A;
            coef[k][0] = (float) (b0 / a0);
            coef[k][1] = (float) (b1 / a0);
            coef[k][2] = (float) (b2 / a0);
            coef[k][3] = (float) (a1 / a0);
            coef[k][4] = (float) (a2 / a0);
        }
    }

    private void clearStates() {
        for (int ch = 0; ch < MAX_CHANNELS; ch++) {
            for (int k = 0; k < BANDS; k++) { s1[ch][k] = 0f; s2[ch][k] = 0f; }
        }
    }

    /** 软限幅：小信号线性；上限 0.98（约 32107 short），避免原渐近 1.0 长期钉在 +32767 满幅硬削波失真。 */
    private static float softClip(float v) {
        float a = Math.abs(v);
        final float knee = 0.92f, ceiling = 0.98f;
        if (a <= knee) return v;
        float over = (a - knee) / (ceiling - knee);
        float limited = knee + (ceiling - knee) * (float) Math.tanh(over);
        return v < 0 ? -limited : limited;
    }

    @Override
    protected void onFlush() {
        clearStates();
    }

    @Override
    protected void onReset() {
        clearStates();
        activePreset = null;
    }

    /** 调试/诊断用：当前预设 + 各段增益文本。 */
    public static String describe(String id) {
        float[] g = PRESET_GAIN_DB[indexOf(id)];
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < BANDS; i++) {
            if (i > 0) sb.append('/');
            sb.append(String.format(Locale.US, "%+.1f", g[i]));
        }
        return sb.append(" dB").toString();
    }
}
