package com.quarkplay.app.player;

import static androidx.media3.common.C.ENCODING_PCM_16BIT;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;

import java.nio.ByteBuffer;

/**
 * 声道平衡与单声道合并处理器（16bit PCM，不改变采样率与声道数）。
 *  - mono 开启时把左右声道平均后写到两边，消除左右电平差；
 *  - balance 范围 [-100, 100]：负值向左偏（-100 只听左声道），正值向右偏（+100 只听右声道），0 居中。
 * 状态只通过 volatile 字段下发，音频线程下一块数据即生效，无状态滤波器、无需清状态。
 */
public class ChannelBalanceProcessor extends BaseAudioProcessor {
    private volatile boolean mono = false;
    private volatile int balance = 0;
    private int channels = 2;

    public void setMono(boolean on) { this.mono = on; }
    public boolean isMono() { return mono; }

    public void setBalance(int value) {
        this.balance = Math.max(-100, Math.min(100, value));
    }
    public int getBalance() { return balance; }

    /** 面板摘要文案（不受单声道合并影响，描述平衡本身）。 */
    public static String balanceLabel(int value) {
        int b = Math.max(-100, Math.min(100, value));
        if (b == 0) return "居中";
        if (b == -100) return "仅左声道";
        if (b == 100) return "仅右声道";
        return b < 0 ? ("偏左 " + (-b) + "%") : ("偏右 " + b + "%");
    }

    @Override
    public AudioFormat onConfigure(AudioFormat inputAudioFormat) {
        if (inputAudioFormat.encoding != ENCODING_PCM_16BIT) return AudioFormat.NOT_SET;
        channels = inputAudioFormat.channelCount;
        return inputAudioFormat;
    }

    @Override
    public void queueInput(ByteBuffer inputBuffer) {
        int remaining = inputBuffer.remaining();
        if (remaining <= 0) return;
        int frameBytes = 2 * channels;
        int frames = remaining / frameBytes;
        if (frames <= 0) { inputBuffer.position(inputBuffer.limit()); return; }

        ByteBuffer out = replaceOutputBuffer(frames * frameBytes);
        boolean monoOn = mono;
        int bal = balance;
        if (channels != 2 || (!monoOn && bal == 0)) {
            out.put(inputBuffer);
            out.flip();
            inputBuffer.position(inputBuffer.limit());
            return;
        }

        for (int i = 0; i < frames; i++) {
            short sl = inputBuffer.getShort();
            short sr = inputBuffer.getShort();
            if (monoOn) {
                short m = (short) (((int) sl + (int) sr) / 2);
                out.putShort(m);
                out.putShort(m);
            } else if (bal < 0) {
                float gr = 1f + bal / 100f;
                out.putShort(sl);
                out.putShort((short) Math.round(sr * gr));
            } else {
                float gl = 1f - bal / 100f;
                out.putShort((short) Math.round(sl * gl));
                out.putShort(sr);
            }
        }
        out.flip();
        inputBuffer.position(inputBuffer.limit());
    }

    @Override protected void onFlush() { }
    @Override protected void onReset() { }
}
