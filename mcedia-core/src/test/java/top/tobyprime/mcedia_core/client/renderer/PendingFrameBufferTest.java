package top.tobyprime.mcedia_core.client.renderer;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PendingFrameBufferTest {

    @Test
    void offerCopiesFromSourcePositionWithoutMovingIt() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);
        ByteBuffer source = frame(12, (byte) 9);
        for (int i = 2; i < 10; i++) {
            source.put(i, (byte) 1);
        }
        source.position(2);

        assertTrue(buffer.offer(source, 1, 2, 8));
        assertEquals(2, source.position());
        assertEquals(12, source.limit());

        assertTrue(buffer.drainTo((w, h, pixels) -> {
            assertEquals(8, pixels.remaining());
            assertFilled(pixels, (byte) 1);
        }));
        buffer.close();
        allocator.assertAllFreed();
    }

    @Test
    void drainDeliversOnlyLatestFrame() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);

        assertTrue(buffer.offer(frame(8, (byte) 1), 1, 2, 8));
        assertTrue(buffer.offer(frame(8, (byte) 2), 2, 1, 8));
        assertTrue(buffer.hasPending());

        List<String> delivered = new ArrayList<>();
        assertTrue(buffer.drainTo((w, h, pixels) -> {
            delivered.add(w + "x" + h);
            assertEquals(8, pixels.remaining());
            assertFilled(pixels, (byte) 2);
        }));
        assertEquals(List.of("2x1"), delivered);
        assertFalse(buffer.drainTo((w, h, pixels) -> fail("no frame should be pending")));
        assertFalse(buffer.hasPending());
    }

    @Test
    void producerDuringUploadNeitherOverwritesNorFreesBufferInUse() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);
        buffer.offer(frame(16, (byte) 1), 2, 2, 16);

        buffer.drainTo((w, h, pixels) -> {
            // 上传期间生产者写入同尺寸帧，再写入更大的帧（触发扩容）。
            assertTrue(buffer.offer(frame(16, (byte) 2), 2, 2, 16));
            assertTrue(buffer.offer(frame(64, (byte) 3), 4, 4, 64));
            assertFilled(pixels, (byte) 1);
            assertTrue(allocator.isLive(pixels), "buffer in use was freed");
        });

        assertTrue(buffer.drainTo((w, h, pixels) -> {
            assertEquals(4, w);
            assertEquals(4, h);
            assertFilled(pixels, (byte) 3);
        }));
        buffer.close();
        allocator.assertAllFreed();
    }

    @Test
    void closeDuringUploadDefersFreeUntilSinkReturns() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);
        buffer.offer(frame(8, (byte) 5), 1, 2, 8);

        AtomicReference<ByteBuffer> inUse = new AtomicReference<>();
        buffer.drainTo((w, h, pixels) -> {
            inUse.set(pixels);
            buffer.close();
            assertTrue(allocator.isLive(pixels), "buffer freed while sink still reading it");
            assertFilled(pixels, (byte) 5);
        });

        assertFalse(allocator.isLive(inUse.get()));
        allocator.assertAllFreed();
    }

    @Test
    void sinkFailureStillRecyclesBuffer() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);
        buffer.offer(frame(8, (byte) 1), 1, 2, 8);

        try {
            buffer.drainTo((w, h, pixels) -> {
                throw new IllegalStateException("upload failed");
            });
            fail("sink exception should propagate");
        } catch (IllegalStateException expected) {
            // expected
        }

        buffer.close();
        allocator.assertAllFreed();
    }

    @Test
    void offerAfterCloseIsRejectedWithoutAllocating() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);
        buffer.close();

        assertFalse(buffer.offer(frame(8, (byte) 1), 1, 2, 8));
        assertEquals(0, allocator.allocs);
        AtomicBoolean called = new AtomicBoolean();
        assertFalse(buffer.drainTo((w, h, pixels) -> called.set(true)));
        assertFalse(called.get());
    }

    @Test
    void steadyStateReusesSingleBuffer() {
        TrackingAllocator allocator = new TrackingAllocator();
        PendingFrameBuffer buffer = new PendingFrameBuffer(allocator);

        ByteBuffer first = null;
        for (int i = 0; i < 100; i++) {
            buffer.offer(frame(16, (byte) i), 2, 2, 16);
            AtomicReference<ByteBuffer> seen = new AtomicReference<>();
            buffer.drainTo((w, h, pixels) -> seen.set(pixels));
            if (first == null) {
                first = seen.get();
            }
            assertSame(first, seen.get());
        }

        assertEquals(1, allocator.allocs);
        buffer.close();
        allocator.assertAllFreed();
    }

    private static ByteBuffer frame(int bytes, byte value) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(bytes);
        for (int i = 0; i < bytes; i++) {
            buffer.put(i, value);
        }
        return buffer;
    }

    private static void assertFilled(ByteBuffer pixels, byte value) {
        for (int i = pixels.position(); i < pixels.limit(); i++) {
            assertEquals(value, pixels.get(i), "byte " + i);
        }
    }

    private static final class TrackingAllocator implements PendingFrameBuffer.Allocator {
        private final List<ByteBuffer> live = new ArrayList<>();
        private int allocs;
        private int frees;

        @Override
        public ByteBuffer alloc(int bytes) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(bytes);
            live.add(buffer);
            allocs++;
            return buffer;
        }

        @Override
        public void free(ByteBuffer buffer) {
            for (int i = 0; i < live.size(); i++) {
                if (live.get(i) == buffer) {
                    live.remove(i);
                    frees++;
                    return;
                }
            }
            fail("double free or foreign buffer");
        }

        boolean isLive(ByteBuffer buffer) {
            for (ByteBuffer candidate : live) {
                if (candidate == buffer) {
                    return true;
                }
            }
            return false;
        }

        void assertAllFreed() {
            assertTrue(live.isEmpty(), live.size() + " buffer(s) leaked");
            assertEquals(allocs, frees);
        }
    }
}
