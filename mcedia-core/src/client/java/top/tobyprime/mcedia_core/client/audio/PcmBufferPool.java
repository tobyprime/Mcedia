package top.tobyprime.mcedia_core.client.audio;

import org.jspecify.annotations.Nullable;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * 每个声源私有的 PCM 直接缓冲池。
 * <p>
 * 缓冲的所有权始终唯一：从池里 {@link #acquire(int)} 出来的缓冲归调用方所有，直到 {@link #release(ByteBuffer)} 归还；
 * {@link #close()} 只释放池内空闲缓冲，关闭后归还的缓冲会被立即释放，避免跨线程 use-after-free。
 */
final class PcmBufferPool implements AutoCloseable {
    private static final int ALIGNMENT = 4096;

    private final IntFunction<ByteBuffer> allocator;
    private final Consumer<ByteBuffer> deallocator;
    private final int maxRetained;
    private final ArrayDeque<ByteBuffer> free = new ArrayDeque<>();
    private boolean closed;

    PcmBufferPool(IntFunction<ByteBuffer> allocator, Consumer<ByteBuffer> deallocator, int maxRetained) {
        this.allocator = allocator;
        this.deallocator = deallocator;
        this.maxRetained = Math.max(0, maxRetained);
    }

    /**
     * @return 容量不小于 {@code minBytes} 的已清空缓冲；池已关闭时返回 {@code null}
     */
    synchronized @Nullable ByteBuffer acquire(int minBytes) {
        if (closed) {
            return null;
        }

        int required = Math.max(1, minBytes);
        ByteBuffer buffer = free.pollFirst();
        if (buffer != null && buffer.capacity() < required) {
            deallocator.accept(buffer);
            buffer = null;
        }
        if (buffer == null) {
            buffer = allocator.apply(roundUp(required));
        }
        buffer.clear();
        return buffer;
    }

    synchronized void release(@Nullable ByteBuffer buffer) {
        if (buffer == null) {
            return;
        }
        if (closed || free.size() >= maxRetained) {
            deallocator.accept(buffer);
            return;
        }
        buffer.clear();
        free.addLast(buffer);
    }

    @Override
    public synchronized void close() {
        closed = true;
        ByteBuffer buffer;
        while ((buffer = free.pollFirst()) != null) {
            deallocator.accept(buffer);
        }
    }

    synchronized int retainedCount() {
        return free.size();
    }

    synchronized boolean isClosed() {
        return closed;
    }

    static int roundUp(int bytes) {
        int value = Math.max(1, bytes);
        long rounded = ((long) value + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT;
        return rounded > Integer.MAX_VALUE ? value : (int) rounded;
    }
}
