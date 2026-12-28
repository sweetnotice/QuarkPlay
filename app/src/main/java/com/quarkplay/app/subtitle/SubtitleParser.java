package com.quarkplay.app.subtitle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SRT / WebVTT 字幕解析（外挂字幕回退方案）。 */
public class SubtitleParser {
    private static final Pattern TIME_LINE = Pattern.compile(
            "((?:\\d{1,2}:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})\\s*-->\\s*((?:\\d{1,2}:)?\\d{1,2}:\\d{2}[.,]\\d{1,3})");

    public static List<SubtitleCue> parse(String content) {
        List<SubtitleCue> cues = new ArrayList<>();
        if (content == null) return cues;
        String text = content.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = text.split("\n", -1);
        int i = 0;
        while (i < lines.length) {
            Matcher m = TIME_LINE.matcher(lines[i]);
            if (m.find()) {
                long start = parseTime(m.group(1));
                long end = parseTime(m.group(2));
                i++;
                StringBuilder sb = new StringBuilder();
                while (i < lines.length && !lines[i].trim().isEmpty() && !TIME_LINE.matcher(lines[i]).find()) {
                    String l = clean(lines[i]);
                    if (!l.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(l);
                    }
                    i++;
                }
                if (start >= 0 && end > start && sb.length() > 0) {
                    cues.add(new SubtitleCue(start, end, sb.toString(), null));
                }
            } else {
                i++;
            }
        }
        cues.sort(Comparator.comparingLong(c -> c.startMs));
        return cues;
    }

    private static String clean(String line) {
        String s = line.replaceAll("<[^>]+>", "");       // <font> 等标签
        s = s.replaceAll("\\{\\\\[^}]*\\}", "");        // {\an8} 等 ASS 标签
        return s.trim();
    }

    private static long parseTime(String t) {
        try {
            String s = t.replace(',', '.');
            String[] parts = s.split(":");
            double sec;
            if (parts.length == 3) {
                sec = Integer.parseInt(parts[0]) * 3600.0 + Integer.parseInt(parts[1]) * 60.0 + Double.parseDouble(parts[2]);
            } else if (parts.length == 2) {
                sec = Integer.parseInt(parts[0]) * 60.0 + Double.parseDouble(parts[1]);
            } else {
                sec = Double.parseDouble(parts[0]);
            }
            return Math.round(sec * 1000.0);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 在有序字幕列表中定位当前时间对应的字幕（二分查找，找不到返回 null）。 */
    public static SubtitleCue findAt(List<SubtitleCue> cues, long positionMs) {
        if (cues == null || cues.isEmpty()) return null;
        int lo = 0, hi = cues.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            SubtitleCue c = cues.get(mid);
            if (c.startMs <= positionMs) { ans = mid; lo = mid + 1; }
            else hi = mid - 1;
        }
        if (ans < 0) return null;
        SubtitleCue c = cues.get(ans);
        return positionMs <= c.endMs + 150 ? c : null;
    }

    public static List<SubtitleCue> unmodifiableSorted(List<SubtitleCue> cues) {
        List<SubtitleCue> copy = new ArrayList<>(cues);
        copy.sort(Comparator.comparingLong(c -> c.startMs));
        return Collections.unmodifiableList(copy);
    }
}
