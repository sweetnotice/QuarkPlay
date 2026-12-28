package com.quarkplay.app.player;

import android.content.Context;
import android.media.AudioManager;
import android.provider.Settings;
import android.view.Window;
import android.view.WindowManager;

/** 屏幕亮度 / 系统媒体音量的读取与设置（左右滑手势用）。 */
public final class SystemTuning {
    private SystemTuning() { }

    /** 当前窗口亮度 0..1（-1 表示跟随系统）。 */
    public static float currentBrightness(Window window, Context ctx) {
        float b = window.getAttributes().screenBrightness;
        if (b < 0) {
            try {
                b = Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS) / 255f;
            } catch (Exception e) {
                b = 0.5f;
            }
        }
        return clamp(b);
    }

    /** 设置窗口亮度（-1 恢复跟随系统）。 */
    public static void setBrightness(Window window, float value) {
        WindowManager.LayoutParams lp = window.getAttributes();
        lp.screenBrightness = value < 0 ? -1f : Math.max(0.01f, clamp(value));
        window.setAttributes(lp);
    }

    /** 当前媒体音量占比 0..1。 */
    public static float currentVolume(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return 0f;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (max <= 0) return 0f;
            return clamp(am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max);
        } catch (Exception e) {
            return 0f;
        }
    }

    /** 按占比设置媒体音量。 */
    public static void setVolume(Context ctx, float ratio) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int v = Math.round(clamp(ratio) * max);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
        } catch (Exception ignored) { }
    }

    public static float clamp(float v) {
        return v < 0f ? 0f : Math.min(1f, v);
    }
}
