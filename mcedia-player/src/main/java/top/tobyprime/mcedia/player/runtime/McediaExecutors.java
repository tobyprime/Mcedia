package top.tobyprime.mcedia.player.runtime;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

public class McediaExecutors {
    /** Blocking media resolution, seek, open and close work. */
    public static ExecutorService ioExecutor = Executors.newFixedThreadPool(4, daemonFactory("mcedia-io-executor-"));
    /**
     * Decoder/media teardown. Kept off {@link #ioExecutor} so cleanup never queues behind slow network
     * open/seek work; each close is bounded, so an unbounded cached pool cannot pile up indefinitely.
     */
    public static ExecutorService cleanupExecutor = Executors.newCachedThreadPool(daemonFactory("mcedia-cleanup-"));
    public static ThreadFactory decoderThreadFactory = daemonFactory("mcedia-decoder-thread-");

    private static ThreadFactory daemonFactory(String prefix) {
        return Thread.ofPlatform().daemon().name(prefix, 1).factory();
    }

    /** Drain queued cleanup without delaying the client shutdown callback. */
    public static void shutdown() {
        ioExecutor.shutdown();
        cleanupExecutor.shutdown();
    }
}
