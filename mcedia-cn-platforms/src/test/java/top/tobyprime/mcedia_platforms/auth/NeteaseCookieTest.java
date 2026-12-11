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
    void platformHttpRequestsCarryTimeout() {
        var request = PlatformHttp.request().uri(java.net.URI.create("https://example.com")).build();
        assertEquals(PlatformHttp.REQUEST_TIMEOUT, request.timeout().orElseThrow());
    }
}
