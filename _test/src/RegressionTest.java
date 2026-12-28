import com.quarkplay.app.player.SleepTimer;
import com.quarkplay.app.subtitle.*;

import java.util.List;

/** 最终回归：字幕解析 + 样式换算 + 定时关闭逻辑（扩展边界与非法输入）。 */
public class RegressionTest {
    public static void main(String[] a) {
        SubtitleParserTest.main(a);
        SubtitleStyleTest.main(a);
        SleepTimerTest.main(a);

        // 额外：VTT 多行 + 去标签 + 小时格式
        String srt = "1\n00:00:10,000 --> 00:00:12,500\n<i>你好</i>\n<b>世界</b>\n\n" +
                "2\n01:02:03,000 --> 01:02:05,000\n第三句</b>";
        List<SubtitleCue> cues = SubtitleParser.parse(srt);
        if (cues.size() != 2) throw new RuntimeException("extra srt size=" + cues.size());
        if (!cues.get(0).text.equals("你好\n世界")) throw new RuntimeException("extra text=" + cues.get(0).text);
        if (cues.get(1).startMs != 3723000) throw new RuntimeException("hour parse=" + cues.get(1).startMs);
        if (SubtitleParser.findAt(cues, 3725000) == null) throw new RuntimeException("hour findAt");
        if (!SubtitleParser.parse("").isEmpty()) throw new RuntimeException("empty parse");

        // 额外：样式越界输入全部夹紧
        if (SubtitleStyle.origSp(100) != 27f) throw new RuntimeException("orig clamp high");
        if (SubtitleStyle.transSp(-1) != 12.5f) throw new RuntimeException("trans clamp low");
        if (SubtitleStyle.marginBottomDp(100) != 230) throw new RuntimeException("margin clamp high");
        if (SubtitleStyle.bgAlpha(999) != 255 || SubtitleStyle.bgAlpha(-1) != 0) throw new RuntimeException("alpha clamp");

        System.out.println("Regression tests OK");
    }
}
