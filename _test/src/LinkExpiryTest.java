import com.quarkplay.app.net.PlaySource;

/** 播放链接过期解析测试：auth_key=<过期秒时间戳>-...-<有效期秒>-... 。 */
public class LinkExpiryTest {
    public static void main(String[] a) {
        // 真实夸克转码流链接样本（签发 10:30:42，过期 13:30:42，有效期 10800 秒）
        String url = "https://video-play-c-zb.drive.quark.cn/Lat4PBfC/9220882521/abc?flag=ho&cht=_0_ho"
                + "&auth_key=1798176642-920322-10800-82a07751eacda7f789022fd7e321a177&sp=386"
                + "5-1bf2bbaf9ac2ea21450a44ffc19c9dfe-8-2-1158-36da6d1aef054e06ab492421ef990671-0-0-0-0-1798165842171-25b039658c79b63be6c4a702360a7bc6";
        long exp = PlaySource.parseAuthKeyExpiryMs(url);
        if (exp != 1798176642_000L) throw new RuntimeException("exp=" + exp);
        if (exp - 1798165842_000L != 10_800_000L) throw new RuntimeException("ttl mismatch");
        if (PlaySource.parseAuthKeyExpiryMs(null) != 0) throw new RuntimeException("null");
        if (PlaySource.parseAuthKeyExpiryMs("https://x/y.mp4") != 0) throw new RuntimeException("no auth_key");
        if (PlaySource.parseAuthKeyExpiryMs("https://x/y?auth_key=bad-1-2-3") != 0) throw new RuntimeException("bad auth_key");
        long exp2 = PlaySource.parseAuthKeyExpiryMs("https://dl-pc.quark.cn/a/b?Expires=1798212416&x=1");
        if (exp2 != 1798212416000L) throw new RuntimeException("expires exp=" + exp2);
        if (PlaySource.parseAuthKeyExpiryMs("https://dl-pc.quark.cn/a/b?expires=1798212416") != 1798212416000L) throw new RuntimeException("expires tail");
        if (PlaySource.parseAuthKeyExpiryMs("https://x/y?Expires=abc") != 0) throw new RuntimeException("bad Expires");
        if (PlaySource.parseAuthKeyExpiryMs("https://x/y?Expires=1798212416&auth_key=1798176642-a-10800-b") != 1798176642000L) throw new RuntimeException("priority");
        if (PlaySource.parseAuthKeyExpiryMs("https://x/y?auth_key=1600000000-a-10800-b") != 1600000000000L) throw new RuntimeException("past exp");
        System.out.println("LinkExpiry tests OK: exp=" + exp);
    }
}
