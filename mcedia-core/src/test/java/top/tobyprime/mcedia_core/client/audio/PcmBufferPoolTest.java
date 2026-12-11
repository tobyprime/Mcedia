package top.tobyprime.mcedia_core.client.audio;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PcmBufferPoolTest {

    @Test
    void reusesReleasedBuffers() {
        var tracker = new Tracker();
        var pool = tracker.pool(4);

        var first = pool.acquire(100);
        assertNotNull(first);
        first.putShort((short) 1);
        pool.release(first);

        var second = pool.acquire(80);
        assertSame(first, second);
        assertEquals(0, second.position());
        assertEquals(1, tracker.allocated.size());
    }

    @Test
    void replacesBuffersThatAreTooSmall() {
        var tracker = new Tracker();
        var pool = tracker.pool(4);

        var small = pool.acquire(16);
        pool.release(small);
        var large = pool.acquire(PcmBufferPool.roundUp(16) + 1);

        assertNotNull(large);
        assertTrue(large.capacity() > small.capacity());
        assertFreed(tracker, small);
    }

    @Test
    void freesBuffersBeyondRetentionLimit() {
        var tracker = new Tracker();
        var pool = tracker.pool(1);

        var a = pool.acquire(8);
        var b = pool.acquire(8);
        pool.release(a);
        pool.release(b);

        assertEquals(1, pool.retainedCount());
        assertFreed(tracker, b);
    }

    @Test
    void closeFreesRetainedBuffersAndLateReleases() {
        var tracker = new Tracker();
        var pool = tracker.pool(4);

        var retained = pool.acquire(8);
        var inFlight = pool.acquire(8);
        pool.release(retained);

        pool.close();
        assertFreed(tracker, retained);
        assertNull(pool.acquire(8));

        // 关闭时仍被其他线程持有的缓冲，归还时立即释放而不是放回池中。
        pool.release(inFlight);
        assertFreed(tracker, retained, inFlight);
        assertEquals(0, pool.retainedCount());
    }

    @Test
    void roundsAllocationsUpToAlignment() {
        assertEquals(4096, PcmBufferPool.roundUp(1));
        assertEquals(4096, PcmBufferPool.roundUp(4096));
        assertEquals(8192, PcmBufferPool.roundUp(4097));
        assertEquals(4096, PcmBufferPool.roundUp(0));
    }

    private static void assertFreed(Tracker tracker, ByteBuffer... expected) {
        assertEquals(expected.length, tracker.freed.size());
        for (int i = 0; i < expected.length; i++) {
            assertSame(expected[i], tracker.freed.get(i));
        }
    }

    private static final class Tracker {
        final List<ByteBuffer> allocated = new ArrayList<>();
        final List<ByteBuffer> freed = new ArrayList<>();

        PcmBufferPool pool(int maxRetained) {
            return new PcmBufferPool(bytes -> {
                var buffer = ByteBuffer.allocate(bytes);
                allocated.add(buffer);
                return buffer;
            }, freed::add, maxRetained);
        }
    }
}
