package top.tobyprime.mcedia_platforms.http;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Duration;

/** 平台模块共享的 HTTP 客户端与带超时的请求构造器，避免每次请求新建客户端或无限等待。 */
public final class PlatformHttp {
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8L);
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20L);

    /** 跟随重定向的共享客户端。 */
    private static final HttpClient FOLLOW = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.ALWAYS)
            .build();
    /** 不跟随重定向的共享客户端（登录态检查等）。 */
    private static final HttpClient NO_FOLLOW = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private PlatformHttp() {
    }

    public static HttpClient followRedirects() {
        return FOLLOW;
    }

    public static HttpClient noRedirects() {
        return NO_FOLLOW;
    }

    /** 带默认请求超时的 {@link HttpRequest.Builder}。 */
    public static HttpRequest.Builder request() {
        return HttpRequest.newBuilder().timeout(REQUEST_TIMEOUT);
    }
}
