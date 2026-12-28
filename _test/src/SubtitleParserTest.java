import com.quarkplay.app.subtitle.*;

import java.util.List;

/** SubtitleParser 单测（SRT/VTT 解析、HTML 清理、时间查找、容差）。 */
public class SubtitleParserTest {
    public static void main(String[] a) {
        String srt = "1\r\n00:00:01,000 --> 00:00:04,500\r\nHello <i>world</i>\r\nsecond line\r\n\r\n"
                + "2\r\n00:01:05,250 --> 00:01:08,000\r\nEnd cue\r\n";
        List<SubtitleCue> cues = SubtitleParser.parse(srt);
        if (cues.size() != 2) throw new RuntimeException("srt size=" + cues.size());
        if (cues.get(0).startMs != 1000 || cues.get(0).endMs != 4500) throw new RuntimeException("cue0 times");
        if (!cues.get(0).text.equals("Hello world\nsecond line")) throw new RuntimeException("cue0 text: " + cues.get(0).text);
        if (cues.get(1).startMs != 65250 || !cues.get(1).text.equals("End cue")) throw new RuntimeException("cue1 " + cues.get(1).startMs + " " + cues.get(1).text);
        String vtt = "WEBVTT\n\n00:00:02.000 --> 00:00:03.000\nHi VTT\n";
        List<SubtitleCue> v = SubtitleParser.parse(vtt);
        if (v.size() != 1 || v.get(0).startMs != 2000) throw new RuntimeException("vtt");
        if (SubtitleParser.findAt(cues, 500) != null) throw new RuntimeException("findAt early");
        SubtitleCue c = SubtitleParser.findAt(cues, 2000);
        if (c == null || !c.text.startsWith("Hello")) throw new RuntimeException("findAt mid");
        if (SubtitleParser.findAt(cues, 4700) != null) throw new RuntimeException("findAt gap");
        if (SubtitleParser.findAt(cues, 4600) == null) throw new RuntimeException("findAt tolerance");
        System.out.println("SubtitleParser tests OK: " + cues.size() + " srt cues, " + v.size() + " vtt cues");
    }
}
