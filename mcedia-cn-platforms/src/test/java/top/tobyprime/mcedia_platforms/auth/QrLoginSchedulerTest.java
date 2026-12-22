package top.tobyprime.mcedia_platforms.auth;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

class QrLoginSchedulerTest {

    @Test
    void pollingThreadsAreDaemonAndNamed() throws Exception {
        var scheduler = QrLoginScheduler.create("mcedia-test-qr-login");
        try {
            var thread = new CompletableFuture<Thread>();
            scheduler.execute(() -> thread.complete(Thread.currentThread()));
            var pollThread = thread.get(5, TimeUnit.SECONDS);
            assertTrue(pollThread.isDaemon(), "QR 轮询线程必须是守护线程，避免阻止游戏退出");
            assertTrue(pollThread.getName().startsWith("mcedia-test-qr-login"));
        } finally {
            scheduler.shutdownNow();
        }
    }
}
