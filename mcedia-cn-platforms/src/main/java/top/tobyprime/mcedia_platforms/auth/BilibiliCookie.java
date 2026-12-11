package top.tobyprime.mcedia_platforms.auth;

import top.tobyprime.mcedia_platforms.http.PlatformHttp;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

public final class BilibiliCookie {
    private static final Logger LOGGER = LoggerFactory.getLogger(BilibiliCookie.class);
    private static final String COOKIE_KEY = "BILIBILI_COOKIES";
    private static final String BUVID3_KEY = "BILIBILI_BUVID3";
    private static final String BUVID4_KEY = "BILIBILI_BUVID4";
    private static final String FINGER_SPI_API = "https://api.bilibili.com/x/frontend/finger/spi";
    private static final Set<String> COOKIE_ATTRIBUTES = Set.of(
            "domain", "path", "expires", "max-age", "secure", "httponly", "samesite", "priority", "partitioned");
    @Nullable
    private static volatile String COOKIES;
    /** buvid3/buvid4 作为一个不可变对整体替换，读写无需加锁且不会读到半更新状态。 */
    private static final AtomicReference<Buvid> BUVID = new AtomicReference<>();
    /** 正在进行的 buvid 获取；并发调用方共享同一次网络请求（single-flight），网络期间不持任何锁。 */
    private static final AtomicReference<CompletableFuture<String>> BUVID_FETCH = new AtomicReference<>();
    private static final BuvidFetcher DEFAULT_BUVID_FETCHER = BilibiliCookie::fetchBuvidFromSpi;
    private static volatile BuvidFetcher buvidFetcher = DEFAULT_BUVID_FETCHER;

    record Buvid(String buvid3, String buvid4) {
        static @Nullable Buvid of(@Nullable String buvid3, @Nullable String buvid4) {
            if (buvid3 == null || buvid3.isBlank() || buvid4 == null || buvid4.isBlank()) {
                return null;
            }
            return new Buvid(buvid3, buvid4);
        }

        String header() {
            return "buvid3=" + buvid3 + "; buvid4=" + buvid4;
        }
    }

    @FunctionalInterface
    interface BuvidFetcher {
        Buvid fetch() throws Exception;
    }

    private BilibiliCookie() {
    }

    static void setBuvidFetcherForTests(@Nullable BuvidFetcher fetcher) {
        buvidFetcher = fetcher == null ? DEFAULT_BUVID_FETCHER : fetcher;
    }

    static void clearBuvidForTests() {
        BUVID.set(null);
    }

    public static @Nullable String getCookie() {
        return COOKIES;
    }

    public static void saveCookies(String cookies) {
        COOKIES = normalizeForStorage(cookies);
    }

    /**
     * 返回登录 Cookie 与 buvid 设备指纹合并后的完整 Cookie 头；未登录时仅返回 buvid 指纹。
     * buvid 是 B 站识别匿名客户端的关键指纹，缺失时高频调用 playurl 等接口极易触发 412 风控。
     */
    public static String combinedCookie() {
        var buvid = ensureBuvid();
        var cookies = COOKIES;
        if (cookies == null || cookies.isBlank()) {
            return buvid;
        }
        return buvid.isBlank() ? cookies : cookies + "; " + buvid;
    }

    /**
     * 获取 buvid3/buvid4 指纹 cookie 片段（形如 "buvid3=..; buvid4=.."）；失败时返回空串。
     * <p>
     * 网络请求期间不持有类锁：已缓存时直接返回；否则并发调用方合并到同一次 spi 请求。
     */
    public static String ensureBuvid() {
        var cached = BUVID.get();
        if (cached != null) {
            return cached.header();
        }
        var mine = new CompletableFuture<String>();
        var inFlight = BUVID_FETCH.compareAndExchange(null, mine);
        if (inFlight != null) {
            return inFlight.exceptionally(e -> "").join();
        }
        try {
            // 抢到请求权后再查一次，避免刚完成的请求结果被重复获取
            cached = BUVID.get();
            var header = cached != null ? cached.header() : fetchAndStoreBuvid();
            mine.complete(header);
            return header;
        } finally {
            mine.complete("");
            BUVID_FETCH.compareAndSet(mine, null);
        }
    }

    private static String fetchAndStoreBuvid() {
        try {
            var fetched = buvidFetcher.fetch();
            if (fetched == null) {
                throw new IllegalStateException("spi 返回空 buvid");
            }
            BUVID.set(fetched);
            LOGGER.info("Obtained Bilibili buvid fingerprint");
            return fetched.header();
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOGGER.warn("Failed to obtain Bilibili buvid fingerprint: {}", e.getMessage());
            return "";
        }
    }

    private static Buvid fetchBuvidFromSpi() throws Exception {
        var request = PlatformHttp.request()
                .uri(URI.create(FINGER_SPI_API))
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                .build();
        var response = PlatformHttp.noRedirects().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("spi HTTP " + response.statusCode());
        }
        var root = JsonParser.parseString(response.body());
        var data = root.isJsonObject() ? root.getAsJsonObject().getAsJsonObject("data") : null;
        if (data == null || !data.has("b_3") || !data.has("b_4")
                || data.get("b_3").isJsonNull() || data.get("b_4").isJsonNull()) {
            throw new IllegalStateException("spi 响应缺少 buvid");
        }
        return Buvid.of(data.get("b_3").getAsString(), data.get("b_4").getAsString());
    }

    /** 丢弃当前 buvid 指纹并重新获取，用于命中 412 风控后的自愈重试。 */
    public static boolean refreshBuvid() {
        var stale = BUVID.get();
        // 仅当指纹仍是本次风控时所用的值才清空；其他线程刚刷新过的新值直接复用
        if (stale != null) {
            BUVID.compareAndSet(stale, null);
        }
        return !ensureBuvid().isBlank();
    }

    public static void fromProperties(Properties props) {
        COOKIES = normalizeForStorage(props.getProperty(COOKIE_KEY, COOKIES));
        var current = BUVID.get();
        var loaded = Buvid.of(
                props.getProperty(BUVID3_KEY, current == null ? null : current.buvid3()),
                props.getProperty(BUVID4_KEY, current == null ? null : current.buvid4()));
        BUVID.set(loaded);
    }

    public static void writeToProperties(Properties props) {
        var cookies = COOKIES;
        if (cookies != null && !cookies.isBlank()) {
            props.setProperty(COOKIE_KEY, cookies);
        }
        var buvid = BUVID.get();
        if (buvid != null) {
            props.setProperty(BUVID3_KEY, buvid.buvid3());
            props.setProperty(BUVID4_KEY, buvid.buvid4());
        }
    }

    /**
     * 将原始 Cookie 文本规范化为干净的 "k=v; k2=v2" 存储格式：
     * 去除 Cookie:/Set-Cookie: 前缀、换行，并剥离 Set-Cookie 的属性项（domain/path/expires 等）。
     */
    public static String normalizeForStorage(@Nullable String rawCookies) {
        if (rawCookies == null || rawCookies.isBlank()) {
            return "";
        }
        String text = rawCookies.replace("\r", ";").replace("\n", ";").trim();
        if (text.regionMatches(true, 0, "Cookie:", 0, "Cookie:".length())) {
            text = text.substring("Cookie:".length()).trim();
        }
        if (text.regionMatches(true, 0, "Set-Cookie:", 0, "Set-Cookie:".length())) {
            text = text.substring("Set-Cookie:".length()).trim();
        }

        var joiner = new StringJoiner("; ");
        for (var token : text.split(";")) {
            var part = token.trim();
            if (part.regionMatches(true, 0, "Cookie:", 0, "Cookie:".length())) {
                part = part.substring("Cookie:".length()).trim();
            }
            if (part.regionMatches(true, 0, "Set-Cookie:", 0, "Set-Cookie:".length())) {
                part = part.substring("Set-Cookie:".length()).trim();
            }
            if (part.isEmpty() || !part.contains("=")) {
                continue;
            }
            var name = part.substring(0, part.indexOf('=')).trim();
            var value = part.substring(part.indexOf('=') + 1).trim();
            if (name.isEmpty() || value.isEmpty() || COOKIE_ATTRIBUTES.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            joiner.add(name + "=" + value);
        }
        return joiner.toString();
    }
}
