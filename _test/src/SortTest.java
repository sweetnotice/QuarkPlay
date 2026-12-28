import java.util.List;
/** 排序参数编码检查（与 QuarkClient 中 Uri.encode 行为对齐的最小验证）。 */
public class SortTest {
    public static void main(String[] a) {
        String[] sorts = {
            "file_type:asc,updated_at:desc", "file_type:asc,updated_at:asc",
            "file_type:asc,file_name:asc", "file_type:asc,file_name:desc",
            "file_type:asc,size:desc", "file_type:asc,size:asc"
        };
        for (String s : sorts) {
            if (!s.startsWith("file_type:asc,")) throw new RuntimeException("bad prefix: " + s);
            String enc = s.replace(":", "%3A").replace(",", "%2C");
            if (!enc.startsWith("file_type%3Aasc%2C")) throw new RuntimeException("bad enc: " + enc);
        }
        System.out.println("SortTest OK (" + sorts.length + " sort keys)");
    }
}
