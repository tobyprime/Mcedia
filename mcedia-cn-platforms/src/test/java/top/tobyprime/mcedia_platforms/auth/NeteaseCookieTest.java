package top.tobyprime.mcedia_platforms.auth;

import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia_platforms.http.PlatformHttp;

import static org.junit.jupiter.api.Assertions.*;

class NeteaseCookieTest {

    @Test
    void hasLoginCookieRequiresNonEmptyMusicU() {
        assertTrue(NeteaseCookie.hasLoginCookie("__csrf=abc; MUSIC_U=token"));
        assertTrue(NeteaseCookie.hasLoginCookie("MUSIC_U=token; __csrf=abc"));
        assertFalse(NeteaseCookie.hasLoginCookie("MUSIC_U=; __csrf=abc"));
        assertFalse(NeteaseCookie.hasLoginCookie("XMUSIC_U=token"));
        assertFalse(NeteaseCookie.hasLoginCookie(""));
        assertFalse(NeteaseCookie.hasLoginCookie(null));
    }

    @Test
    void cookieBearingRequestsNeverFollowRedirects() {
        var withCookie = PlatformHttp.request().uri(java.net.URI.create("https://example.com"))
                .header("Cookie", "a=b").build();
        var without = PlatformHttp.request().uri(java.net.URI.create("https://b23.tv/x")).build();
        assertSame(PlatformHttp.noRedirects(), PlatformHttp.clientFor(withCookie));
        assertSame(PlatformHttp.followRedirects(), PlatformHttp.clientFor(without));
        assertEquals(java.net.http.HttpClient.Redirect.NORMAL, PlatformHttp.followRedirects().followRedirects());
    }

    @Test
    void csrfTokenMatchesExactCookieNameAndSurvivesRoundTrip() {
        var props = new java.util.Properties();
        props.setProperty("NETEASE_COOKIES", "X__csrf=bad; __csrf=good; MUSIC_U=t");
        NeteaseCookie.fromProperties(props);
        try {
            assertEquals("good", NeteaseCookie.csrfToken());
            var out = new java.util.Properties();
            NeteaseCookie.writeToProperties(out);
            assertEquals("X__csrf=bad; __csrf=good; MUSIC_U=t", out.getProperty("NETEASE_COOKIES"));
        } finally {
            NeteaseCookie.saveCookies("");
        }
    }

    @Test
    void platformHttpRequestsCarryTimeout() {
        var request = PlatformHttp.request().uri(java.net.URI.create("https://example.com")).build();
        assertEquals(PlatformHttp.REQUEST_TIMEOUT, request.timeout().orElseThrow());
    }
}
