package com.quarkplay.app.player;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 从视频直链中解码音频，转成 16kHz / 单声道 / PCM16 流（供夸克 AI 字幕实时转写使用）。
 * 使用系统 MediaExtractor + MediaCodec 解码，不依赖 ffmpeg。
 */
public class AudioExtractor {
    private static final int OUT_RATE = 16000;
    private static final int CHUNK_BYTES = 6400; // 200ms @ 16k mono PCM16

    public interface PcmConsumer {
        /**
         * @param pcm      16kHz mono PCM16 little-endian
         * @param length   有效字节数
         * @param sourceMs 该块音频在视频时间轴上的起始毫秒
         */
        void onPcm(byte[] pcm, int length, long sourceMs) throws IOException;
    }

    /**
     * 解码并流式输出 PCM。阻塞直到结束或 stop 置位。
     * @return 首块音频对应的时间轴毫秒（basePts）
     */
    public static long stream(Context ctx, String url, Map<String, String> headers, long startMs,
                              AtomicBoolean stop, PcmConsumer consumer) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        long basePtsMs = startMs > 0 ? startMs : 0;
        try {
            extractor.setDataSource(ctx, Uri.parse(url), headers);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0 || fmt == null) throw new IllegalStateException("视频里没有音轨");
            extractor.selectTrack(track);

            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int srcRate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int srcCh = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int enc = fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ? fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();

            if (startMs > 0) extractor.seekTo(startMs * 1000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC);

            float[] buf = new float[1 << 15];
            int bufLen = 0;
            double pos = 0;
            double step = srcRate / (double) OUT_RATE;
            byte[] out = new byte[CHUNK_BYTES];
            int outLen = 0;
            long emitted = 0;     // 已重采样输出的样本数
            boolean firstChunk = true;
            boolean inputDone = false, outputDone = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputDone && !stop.get()) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(inIdx);
                        int n = ib == null ? -1 : extractor.readSampleData(ib, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                info.flags = 0;
                int oi = codec.dequeueOutputBuffer(info, 10_000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) enc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                    step = srcRate / (double) OUT_RATE;
                    continue;
                }
                if (oi < 0) {
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                    continue;
                }
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    if (ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        if (firstChunk) {
                            long ptsMs = info.presentationTimeUs / 1000L;
                            basePtsMs = startMs > 0 ? startMs : Math.max(0, ptsMs);
                            firstChunk = false;
                        }
                        int frames;
                        if (enc == AudioFormat.ENCODING_PCM_FLOAT) {
                            ob.order(ByteOrder.LITTLE_ENDIAN);
                            FloatBuffer fb = ob.asFloatBuffer();
                            frames = fb.remaining() / srcCh;
                            if (bufLen + frames > buf.length) buf = Arrays.copyOf(buf, bufLen + frames + 1024);
                            for (int i = 0; i < frames; i++) {
                                float sum = 0;
                                for (int c = 0; c < srcCh; c++) sum += fb.get();
                                buf[bufLen++] = sum / srcCh;
                            }
                        } else if (enc == AudioFormat.ENCODING_PCM_8BIT) {
                            frames = ob.remaining() / srcCh;
                            if (bufLen + frames > buf.length) buf = Arrays.copyOf(buf, bufLen + frames + 1024);
                            for (int i = 0; i < frames; i++) {
                                float sum = 0;
                                for (int c = 0; c < srcCh; c++) sum += ((ob.get() & 0xFF) - 128) / 128f;
                                buf[bufLen++] = sum / srcCh;
                            }
                        } else {
                            ob.order(ByteOrder.LITTLE_ENDIAN);
                            ShortBuffer sb = ob.asShortBuffer();
                            frames = sb.remaining() / srcCh;
                            if (bufLen + frames > buf.length) buf = Arrays.copyOf(buf, bufLen + frames + 1024);
                            for (int i = 0; i < frames; i++) {
                                float sum = 0;
                                for (int c = 0; c < srcCh; c++) sum += sb.get() / 32768f;
                                buf[bufLen++] = sum / srcCh;
                            }
                        }
                    }
                    // 重采样并输出
                    while (pos + 1 < bufLen && !stop.get()) {
                        int i0 = (int) pos;
                        double frac = pos - i0;
                        float v = (float) (buf[i0] * (1 - frac) + buf[i0 + 1] * frac);
                        int s = Math.round(v * 32767f);
                        if (s > 32767) s = 32767;
                        if (s < -32768) s = -32768;
                        out[outLen++] = (byte) (s & 0xFF);
                        out[outLen++] = (byte) ((s >> 8) & 0xFF);
                        emitted++;
                        pos += step;
                        if (outLen >= CHUNK_BYTES) {
                            long chunkStartSample = emitted - outLen / 2;
                            long ms = basePtsMs + chunkStartSample * 1000L / OUT_RATE;
                            consumer.onPcm(Arrays.copyOf(out, outLen), outLen, ms);
                            outLen = 0;
                        }
                    }
                    int drop = (int) Math.floor(pos);
                    if (drop > 0) {
                        int remain = bufLen - drop;
                        if (remain > 0) System.arraycopy(buf, drop, buf, 0, remain);
                        bufLen = Math.max(0, remain);
                        pos -= drop;
                    }
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(oi, false);
                if (eos) outputDone = true;
            }

            // 收尾：重采样残留样本（允许用最后一个样本插值）
            if (!stop.get()) {
                while (pos < bufLen) {
                    int i0 = (int) pos;
                    int i1 = Math.min(i0 + 1, bufLen - 1);
                    double frac = pos - i0;
                    float v = (float) (buf[i0] * (1 - frac) + buf[i1] * frac);
                    int s = Math.round(v * 32767f);
                    if (s > 32767) s = 32767;
                    if (s < -32768) s = -32768;
                    out[outLen++] = (byte) (s & 0xFF);
                    out[outLen++] = (byte) ((s >> 8) & 0xFF);
                    emitted++;
                    pos += step;
                    if (outLen >= CHUNK_BYTES) {
                        long chunkStartSample = emitted - outLen / 2;
                        long ms = basePtsMs + chunkStartSample * 1000L / OUT_RATE;
                        consumer.onPcm(Arrays.copyOf(out, outLen), outLen, ms);
                        outLen = 0;
                    }
                }
                if (outLen > 0) {
                    long chunkStartSample = emitted - outLen / 2;
                    long ms = basePtsMs + chunkStartSample * 1000L / OUT_RATE;
                    consumer.onPcm(Arrays.copyOf(out, outLen), outLen, ms);
                }
            }
        } finally {
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) { }
            try { extractor.release(); } catch (Exception ignored) { }
        }
        return basePtsMs;
    }
}
