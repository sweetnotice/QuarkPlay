import com.quarkplay.app.subtitle.SubtitleStyle;

/** SubtitleStyle 纯逻辑单测。 */
public class SubtitleStyleTest {
    public static void main(String[] a) {
        if (SubtitleStyle.origSp(1) != 19f) throw new RuntimeException("orig medium");
        if (SubtitleStyle.transSp(1) != 15f) throw new RuntimeException("trans medium");
        if (SubtitleStyle.origSp(-5) != SubtitleStyle.origSp(0)) throw new RuntimeException("clamp low");
        if (SubtitleStyle.origSp(99) != SubtitleStyle.origSp(3)) throw new RuntimeException("clamp high");
        if (SubtitleStyle.marginBottomDp(0) != 36 || SubtitleStyle.marginBottomDp(2) != 230) throw new RuntimeException("margin");
        if (SubtitleStyle.bgAlpha(0) != 0 || SubtitleStyle.bgAlpha(100) != 255) throw new RuntimeException("bgAlpha");
        int c = SubtitleStyle.withAlpha(0xFF123456, 50);
        if (((c >>> 24) & 0xFF) != 128 || (c & 0xFFFFFF) != 0x123456) throw new RuntimeException("withAlpha: " + Integer.toHexString(c));
        if (SubtitleStyle.withAlpha(0xFF123456, 200) >>> 24 != 255) throw new RuntimeException("alpha clamp high");
        System.out.println("SubtitleStyle tests OK");
    }
}
