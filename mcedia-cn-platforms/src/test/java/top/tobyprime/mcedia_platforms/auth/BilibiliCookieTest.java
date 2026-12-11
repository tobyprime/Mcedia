package top.tobyprime.mcedia_platforms.auth;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BilibiliCookieTest {

    @AfterEach
    void tearDown() {
        BilibiliCookie.setBuvidFetcherForTests(null);
        BilibiliCookie.clearBuvidForTests();
        BilibiliCookie.saveCookies("");
    }

    private static void clearBuvid() {
        BilibiliCookie.clearBuvidForTests();
    }

    @Test
    void ensureBuvidDoesNotHoldClassLockDuringNetworkFetch() throws Exception {
        clearBuvid();
        var fetchStarted = new CountDownLatch(1);
        var releaseFetch = new CountDownLatch(1);
        var fetchCount = new AtomicInteger();
        BilibiliCookie.setBuvidFetcherForTests(() -> {
            fetchCount.incrementAndGet();
            fetchStarted.countDown();
            assertTrue(releaseFetch.await(5, TimeUnit.SECONDS));
            return new BilibiliCookie.Buvid("b3", "b4");
        });

        var first = CompletableFuture.supplyAsync(BilibiliCookie::ensureBuvid);
        assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));

        // 网络请求进行中：类锁必须可被其他线程获取，Cookie 读写不应被阻塞
        var lockAcquired = CompletableFuture.runAsync(() -> {
            synchronized (BilibiliCookie.class) {
                BilibiliCookie.saveCookies("SESSDATA=x; DedeUserID=1");
            }
        });
        lockAcquired.get(2, TimeUnit.SECONDS);

        // 并发调用合并到同一次请求
        var second = CompletableFuture.supplyAsync(BilibiliCookie::ensureBuvid);
        releaseFetch.countDown();

        assertEquals("buvid3=b3; buvid4=b4", first.get(5, TimeUnit.SECONDS));
        assertEquals("buvid3=b3; buvid4=b4", second.get(5, TimeUnit.SECONDS));
        assertEquals(1, fetchCount.get());
        assertEquals("buvid3=b3; buvid4=b4", BilibiliCookie.ensureBuvid());
        assertEquals(1, fetchCount.get());
    }

    @Test
    void ensureBuvidReturnsEmptyWhenFetchFailsAndRetriesLater() {
        clearBuvid();
        var fetchCount = new AtomicInteger();
        BilibiliCookie.setBuvidFetcherForTests(() -> {
            fetchCount.incrementAndGet();
            throw new IllegalStateException("network down");
        });

        assertEquals("", BilibiliCookie.ensureBuvid());
        assertEquals("", BilibiliCookie.ensureBuvid());
        assertEquals(2, fetchCount.get());
    }

    @Test
    void refreshBuvidReplacesStoredFingerprint() {
        var props = new Properties();
        props.setProperty("BILIBILI_BUVID3", "old3");
        props.setProperty("BILIBILI_BUVID4", "old4");
        BilibiliCookie.fromProperties(props);
        BilibiliCookie.setBuvidFetcherForTests(() -> new BilibiliCookie.Buvid("new3", "new4"));

        assertTrue(BilibiliCookie.refreshBuvid());

        assertEquals("buvid3=new3; buvid4=new4", BilibiliCookie.ensureBuvid());
        var out = new Properties();
        BilibiliCookie.writeToProperties(out);
        assertEquals("new3", out.getProperty("BILIBILI_BUVID3"));
        assertEquals("new4", out.getProperty("BILIBILI_BUVID4"));
    }
}
