package top.tobyprime.mcedia_core.client.renderer;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaTextureSlotPoolTest {

    @Test
    void acquiresLowestFreeSlotFirst() {
        MediaTextureSlotPool pool = new MediaTextureSlotPool();

        assertEquals(0, pool.acquire());
        assertEquals(1, pool.acquire());
        assertEquals(2, pool.acquire());

        pool.release(1);
        assertEquals(1, pool.acquire());
        assertEquals(3, pool.acquire());
        assertEquals(4, pool.inUse());
    }

    @Test
    void repeatedCreateAndCloseKeepsIdentifierSetBounded() {
        MediaTextureSlotPool pool = new MediaTextureSlotPool();

        for (int i = 0; i < 10_000; i++) {
            int a = pool.acquire();
            int b = pool.acquire();
            pool.release(a);
            pool.release(b);
        }

        assertEquals(2, pool.highWaterMark());
        assertEquals(0, pool.inUse());
    }

    @Test
    void releaseIsIdempotentAndIgnoresNegativeSlots() {
        MediaTextureSlotPool pool = new MediaTextureSlotPool();
        int slot = pool.acquire();

        pool.release(slot);
        pool.release(slot);
        pool.release(-1);

        assertEquals(0, pool.inUse());
        assertEquals(slot, pool.acquire());
        assertEquals(1, pool.inUse());
    }

    @Test
    void texturePathIsStablePerSlot() {
        assertEquals("dynamic/media_texture_slot_0", MediaTextureSlotPool.texturePath(0));
        assertEquals("dynamic/media_texture_slot_7", MediaTextureSlotPool.texturePath(7));
        assertThrows(IllegalArgumentException.class, () -> MediaTextureSlotPool.texturePath(-1));
    }

    @Test
    void concurrentAcquireHandsOutDistinctSlots() throws Exception {
        MediaTextureSlotPool pool = new MediaTextureSlotPool();
        int threads = 8;
        int perThread = 64;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<List<Integer>>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    List<Integer> slots = new ArrayList<>();
                    for (int i = 0; i < perThread; i++) {
                        slots.add(pool.acquire());
                    }
                    return slots;
                }));
            }
            start.countDown();

            Set<Integer> all = new HashSet<>();
            for (Future<List<Integer>> future : futures) {
                for (int slot : future.get(10, TimeUnit.SECONDS)) {
                    assertTrue(all.add(slot), "slot handed out twice: " + slot);
                }
            }
            assertEquals(threads * perThread, all.size());
            assertEquals(threads * perThread, pool.highWaterMark());
        } finally {
            executor.shutdownNow();
        }
    }
}
