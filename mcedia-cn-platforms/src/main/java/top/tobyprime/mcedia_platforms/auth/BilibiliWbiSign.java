package top.tobyprime.mcedia_platforms.auth;

import top.tobyprime.mcedia_platforms.http.PlatformHttp;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public final class BilibiliWbiSign {
    private static final Logger LOGGER = LoggerFactory.getLogger(BilibiliWbiSign.class);
    private static final int[] MIXIN_KEY_ENC_TAB = {
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
    };

    private static volatile String cachedMixinKey;
    private static volatile long cachedDay;
    /** 仅用于合并并发刷新，不是类锁；缓存命中时完全不加锁。 */
    private static final Object REFRESH_LOCK = new Object();

    private BilibiliWbiSign() {
    }

    /**
     * Signs a parameter map with Wbi authentication (adds wts and w_rid).
     */
    public static Map<String, String> sign(Map<String, String> params) throws Exception {
        var mixinKey = getMixinKey();

        var wts = System.currentTimeMillis() / 1000;
        params.put("wts", String.valueOf(wts));

        var keys = new ArrayList<>(params.keySet());
        Collections.sort(keys);

        var sb = new StringBuilder();
        for (var key : keys) {
            if (!sb.isEmpty()) sb.append('&');
            var value = params.get(key).replaceAll("[!'()*]", "");
            sb.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                    .append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        }
        sb.append(mixinKey);

        var md = MessageDigest.getInstance("MD5");
        var wRid = HexFormat.of().formatHex(md.digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
        params.put("w_rid", wRid);

        return params;
    }

    private static String getMixinKey() throws Exception {
        var today = System.currentTimeMillis() / 86400_000;
        var cached = cachedMixinKey;
        if (cachedDay == today && cached != null) {
            return cached;
        }
        synchronized (REFRESH_LOCK) {
            cached = cachedMixinKey;
            if (cachedDay == today && cached != null) {
                return cached;
            }
            return refreshMixinKey(today);
        }
    }

    private static String refreshMixinKey(long today) throws Exception {
        var client = PlatformHttp.noRedirects();
        var request = PlatformHttp.request()
                .uri(URI.create("https://api.bilibili.com/x/web-interface/nav"))
                .header("User-Agent", "Mozilla/5.0")
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("获取 Wbi 密钥失败, HTTP " + response.statusCode());
        }
        var root = JsonParser.parseString(response.body());
        var data = root.isJsonObject() ? root.getAsJsonObject().getAsJsonObject("data") : null;
        var wbiImg = data == null ? null : data.getAsJsonObject("wbi_img");
        if (wbiImg == null || !wbiImg.has("img_url") || !wbiImg.has("sub_url")) {
            throw new IllegalStateException("获取 Wbi 密钥失败：响应缺少 wbi_img（可能触发风控）");
        }
        var imgKey = extractFileName(wbiImg.get("img_url").getAsString());
        var subKey = extractFileName(wbiImg.get("sub_url").getAsString());

        var mixinKey = getMixinKeyFromKeys(imgKey + subKey);
        // 先写 key 再写日期：无锁读方看到新日期时一定已能读到新 key
        cachedMixinKey = mixinKey;
        cachedDay = today;
        LOGGER.info("Wbi keys refreshed for today");
        return mixinKey;
    }

    private static String extractFileName(String url) {
        var lastSlash = url.lastIndexOf('/');
        var dot = url.lastIndexOf('.');
        if (lastSlash >= 0 && dot > lastSlash) {
            return url.substring(lastSlash + 1, dot);
        }
        return url;
    }

    private static String getMixinKeyFromKeys(String orig) {
        var chars = new char[MIXIN_KEY_ENC_TAB.length];
        for (int i = 0; i < MIXIN_KEY_ENC_TAB.length; i++) {
            chars[i] = orig.charAt(MIXIN_KEY_ENC_TAB[i]);
        }
        return new String(chars);
    }

    public static Map<String, String> createBaseParams(String roomId, String qn) {
        var params = new LinkedHashMap<String, String>();
        params.put("room_id", roomId);
        params.put("no_playurl", "0");
        params.put("mask", "1");
        params.put("qn", qn);
        params.put("platform", "web");
        params.put("protocol", "0,1");
        params.put("format", "0,1,2");
        params.put("codec", "0,1,2");
        params.put("dolby", "5");
        params.put("panorama", "1");
        params.put("eotf", "0,1,2");
        params.put("supported_drms", "0,1,2,3");
        params.put("web_location", "444.8");
        return params;
    }
}
