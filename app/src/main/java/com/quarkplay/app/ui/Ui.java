package com.quarkplay.app.ui;

import android.view.View;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 界面小工具：系统栏 inset、大小/时长格式化。 */
public class Ui {
    public static void applyInsets(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets b = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(0, b.top, 0, b.bottom);
            return insets;
        });
    }

    public static String formatSize(long bytes) {
        if (bytes <= 0) return "0 B";
        double b = bytes;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int i = 0;
        while (b >= 1024 && i < units.length - 1) { b /= 1024; i++; }
        if (i == 0) return String.format(Locale.US, "%.0f %s", b, units[i]);
        return String.format(Locale.US, "%.1f %s", b, units[i]);
    }

    public static String formatDuration(long ms) {
        if (ms <= 0) return "00:00";
        long totalSec = ms / 1000;
        long h = totalSec / 3600;
        long m = (totalSec % 3600) / 60;
        long s = totalSec % 60;
        if (h > 0) return String.format(Locale.US, "%d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    public static String timeAgo(long ts) {
        if (ts <= 0) return "";
        long diff = System.currentTimeMillis() - ts;
        if (diff < 60_000) return "刚刚";
        if (diff < 3600_000) return (diff / 60_000) + " 分钟前";
        if (diff < 86400_000) return (diff / 3600_000) + " 小时前";
        if (diff < 7 * 86400_000L) return (diff / 86400_000) + " 天前";
        return new SimpleDateFormat("MM-dd", Locale.US).format(new Date(ts));
    }
}
