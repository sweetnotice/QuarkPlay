import com.quarkplay.app.subtitle.*;

import java.util.List;

/** 统一单测入口：SubtitleParser + SleepTimer + SubtitleStyle + LoudnessNormalizer + 链接过期解析。 */
public class AllTests {
    public static void main(String[] a) throws Exception {
        SubtitleParserTest.main(a);
        SubtitleStyleTest.main(a);
        SleepTimerTest.main(a);
        LoudnessNormalizerTest.main(a);
        LinkExpiryTest.main(a);
        EqualizerTest.main(a);
        VocalChannelTest.main(a);
        SeekMathTest.main(a);
        SeekCoalescerTest.main(a);
        com.quarkplay.app.net.PlayPickTest.main(a);
        RegressionTest.main(a);
        SortTest.main(a);
        TestMain.main(a);
        System.out.println("ALL TESTS OK (all suites)");
    }
}
