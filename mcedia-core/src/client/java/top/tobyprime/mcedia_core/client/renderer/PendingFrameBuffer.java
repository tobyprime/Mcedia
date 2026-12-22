package top.tobyprime.mcedia_core.client.renderer;

import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/**
 * Hand-off area for video frames produced off the render thread.
 *
 * <p>A producer thread copies the latest frame into a staging buffer with {@link #offer}; the render
 * thread later takes ownership of that buffer via {@link #drainTo} and reads it <em>outside</em> the lock.
 * While the render thread owns a buffer, producers write into a different buffer, so a buffer is never
 * overwritten or freed while it is being uploaded. At most two native buffers are retained.
 */
final class PendingFrameBuffer {
    interface Allocator {
        ByteBuffer alloc(int bytes);

        void free(ByteBuffer buffer);
    }

    @FunctionalInterface
    interface Sink {
        void accept(int width, int height, ByteBuffer pixels);
    }

    static final Allocator NATIVE_ALLOCATOR = new Allocator() {
        @Override
        public ByteBuffer alloc(int bytes) {
            return MemoryUtil.memAlloc(bytes);
        }

        @Override
        public void free(ByteBuffer buffer) {
            MemoryUtil.memFree(buffer);
        }
    };

    private final Object lock = new Object();
    private final Allocator allocator;

    // guarded by lock
    private ByteBuffer pending;
    private ByteBuffer spare;
    private int pendingWidth;
    private int pendingHeight;
    private boolean closed;

    PendingFrameBuffer() {
        this(NATIVE_ALLOCATOR);
    }

    PendingFrameBuffer(Allocator allocator) {
        this.allocator = allocator;
    }

    /**
     * Copies {@code bytes} bytes starting at {@code source.position()} as the latest pending frame,
     * replacing any frame not yet drained. The source buffer's position and limit are left untouched.
     *
     * @return {@code false} if this buffer has been closed and the frame was dropped
     */
    boolean offer(ByteBuffer source, int width, int height, int bytes) {
        if (bytes <= 0 || source.remaining() < bytes) {
            throw new IllegalArgumentException("source has " + source.remaining() + " bytes, need " + bytes);
        }
        ByteBuffer discarded = null;
        synchronized (lock) {
            if (closed) {
                return false;
            }
            ByteBuffer target = pending;
            if (target == null) {
                target = spare;
                spare = null;
            }
            if (target == null || target.capacity() < bytes) {
                discarded = target;
                target = allocator.alloc(bytes);
            }
            target.clear();
            target.put(0, source, source.position(), bytes);
            target.limit(bytes);
            pending = target;
            pendingWidth = width;
            pendingHeight = height;
        }
        if (discarded != null) {
            allocator.free(discarded);
        }
        return true;
    }

    boolean hasPending() {
        synchronized (lock) {
            return !closed && pending != null && pendingWidth > 0;
        }
    }

    /**
     * Hands the latest pending frame to {@code sink}. The sink runs without holding the lock and has
     * exclusive access to the buffer until it returns; the buffer is recycled afterwards.
     *
     * @return {@code true} if a frame was delivered
     */
    boolean drainTo(Sink sink) {
        ByteBuffer buffer;
        int width;
        int height;
        synchronized (lock) {
            if (closed || pending == null || pendingWidth <= 0) {
                return false;
            }
            buffer = pending;
            width = pendingWidth;
            height = pendingHeight;
            pending = null;
            pendingWidth = 0;
            pendingHeight = 0;
        }
        try {
            sink.accept(width, height, buffer);
        } finally {
            recycle(buffer);
        }
        return true;
    }

    /** Frees retained buffers. A buffer currently owned by a running sink is freed when that sink returns. */
    void close() {
        ByteBuffer pendingToFree;
        ByteBuffer spareToFree;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            pendingToFree = pending;
            spareToFree = spare;
            pending = null;
            spare = null;
            pendingWidth = 0;
            pendingHeight = 0;
        }
        if (pendingToFree != null) {
            allocator.free(pendingToFree);
        }
        if (spareToFree != null) {
            allocator.free(spareToFree);
        }
    }

    private void recycle(ByteBuffer buffer) {
        ByteBuffer toFree = buffer;
        synchronized (lock) {
            if (!closed && spare == null) {
                spare = buffer;
                toFree = null;
            }
        }
        if (toFree != null) {
            allocator.free(toFree);
        }
    }
}
