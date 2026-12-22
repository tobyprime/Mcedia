package top.tobyprime.mcedia.api.stream;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Closeable;
import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * 帧流容器。
 * <p>
 * 所有权约定：
 * 1) 入队后由 FrameStream 持有帧；
 * 2) 调用 poll() / poll(condition) 成功出队后，所有权转移给调用方，调用方必须负责 close()；
 * 3) 仍留在队列中的帧由 clear()/close() 统一释放；
 * 4) 入队失败（put 抛异常、offer 返回 false 或抛异常）时帧未入队，所有权仍归调用方。
 *    唯一例外：put() 已入队后才发现流被关闭，该帧由流负责关闭后再抛出异常。
 */
public class FrameStream<TFrame extends Closeable> implements Closeable {
    /**
     * offer() 等待空位时的最长单次等待；到期后重新评估 stillWanted，
     * 以便外部状态（关闭、seek 代次变化）在没有出队通知时也能及时生效。
     */
    private static final long CAPACITY_RECHECK_MILLIS = 10L;

    private final int maxFrames;
    private final LinkedBlockingQueue<TFrame> queue;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public FrameStream(int maxFrames) {
        this.maxFrames = maxFrames;
        queue = new LinkedBlockingQueue<>(maxFrames);
    }

    public long size() {
        return queue.size();
    }

    /**
     * 出队一帧并将所有权转移给调用方；返回非空时调用方必须 close()。
     */
    public @Nullable TFrame poll() {
        synchronized (this) {
            var data = queue.poll();
            if (data != null) {
                notifyAll();
            }
            return data;
        }
    }

    /**
     * 条件满足时出队并转移所有权给调用方；返回非空时调用方必须 close()。
     */
    public @Nullable TFrame poll(@NotNull Predicate<TFrame> condition) {
        synchronized (this) {
            var data = queue.peek();
            if (data == null) return null;
            if (condition.test(data)) {
                var polled = queue.poll();
                if (polled != null) {
                    notifyAll();
                }
                return polled;
            }
            return null;
        }
    }

    public @Nullable TFrame peek() {
        return queue.peek();
    }

    public void put(@NotNull TFrame frame) throws InterruptedException {
        if (closed.get()) {
            throw new IllegalStateException("FrameStream is closed");
        }
        queue.put(frame);
        if (closed.get() && queue.remove(frame)) {
            closeQuietly(frame);
            throw new IllegalStateException("FrameStream is closed");
        }
    }

    /**
     * 在队列长度低于 {@code capacityLimit}（不超过构造容量）时入队，否则等待空位。
     * <p>
     * 每次尝试入队前都会检查流是否关闭以及 {@code stillWanted}；检查与入队在同一把锁内完成，
     * 并与 {@link #clear()} 互斥。因此调用方若先让 {@code stillWanted} 失效再调用 {@link #clear()}，
     * 就不会在 clear() 之后收到过期帧。
     *
     * @param frame         要入队的帧
     * @param capacityLimit 本次入队允许的队列长度上限，小于 1 时按 1 处理
     * @param stillWanted   返回 false 表示该帧已不需要，放弃入队
     * @return true 表示已入队，所有权转移给流；false 表示流已关闭或帧已不需要，所有权仍归调用方
     * @throws InterruptedException 等待空位时被中断；帧未入队，所有权仍归调用方
     */
    public boolean offer(@NotNull TFrame frame, int capacityLimit, @NotNull BooleanSupplier stillWanted) throws InterruptedException {
        Objects.requireNonNull(frame, "frame");
        Objects.requireNonNull(stillWanted, "stillWanted");
        int limit = Math.max(1, Math.min(capacityLimit, maxFrames));
        synchronized (this) {
            while (true) {
                if (closed.get() || !stillWanted.getAsBoolean()) {
                    return false;
                }
                if (queue.size() < limit && queue.offer(frame)) {
                    return true;
                }
                wait(CAPACITY_RECHECK_MILLIS);
            }
        }
    }

    public void clear() {
        synchronized (this) {
            while (true) {
                var frame = queue.poll();
                if (frame == null) break;
                closeQuietly(frame);
            }
            queue.clear();
            notifyAll();
        }
    }

    @Override
    public void close() {
        closed.set(true);
        clear();
    }

    private void closeQuietly(@NotNull TFrame frame) {
        try {
            frame.close();
        } catch (IOException ignored) {
        }
    }
}
