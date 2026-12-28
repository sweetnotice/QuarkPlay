package com.quarkplay.app.subtitle;

/** 一条字幕（可含译文）。 */
public class SubtitleCue {
    public long startMs;
    public long endMs;
    public String text;
    public String translation;

    public SubtitleCue() { }

    public SubtitleCue(long startMs, long endMs, String text, String translation) {
        this.startMs = startMs;
        this.endMs = endMs;
        this.text = text;
        this.translation = translation;
    }

    public String display() {
        if (translation != null && !translation.isEmpty()) {
            return text + "\n" + translation;
        }
        return text == null ? "" : text;
    }
}
