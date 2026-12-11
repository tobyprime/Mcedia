package top.tobyprime.mcedia_core.client.audio;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MinecraftSoundEngineAdapterTest {

    @Test
    void resultArrivingAfterTimeoutIsReclaimed() {
        var future = new CompletableFuture<String>();
        List<String> reclaimed = new ArrayList<>();

        assertNull(MinecraftSoundEngineAdapter.awaitBounded(future, 1L, reclaimed::add));
        assertTrue(reclaimed.isEmpty());

        // 声音线程在调用方放弃等待后才创建出 handle：必须归还，不能无人持有。
        future.complete("late-handle");
        assertEquals(List.of("late-handle"), reclaimed);
    }

    @Test
    void lateNullResultIsIgnored() {
        var future = new CompletableFuture<String>();
        List<String> reclaimed = new ArrayList<>();

        assertNull(MinecraftSoundEngineAdapter.awaitBounded(future, 1L, reclaimed::add));
        future.complete(null);

        assertTrue(reclaimed.isEmpty());
    }

    @Test
    void resultWithinTimeoutIsReturnedAndNotReclaimed() {
        List<String> reclaimed = new ArrayList<>();

        assertEquals("handle",
                MinecraftSoundEngineAdapter.awaitBounded(CompletableFuture.completedFuture("handle"), 50L, reclaimed::add));
        assertTrue(reclaimed.isEmpty());
    }
}
