package top.tobyprime.mcedia_core.client.player;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetrics;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetricsSnapshot;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetricsTracker;
import top.tobyprime.mcedia.api.decoder.metrics.DefaultDecoderMetricsTracker;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.DirectBufferPool;
import top.tobyprime.mcedia_core.client.renderer.McediaRenderer;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MediaPlayerHostManagerTest {
    private final MediaPlayerHostManager manager = MediaPlayerHostManager.get();
    private DecoderMetricsTracker originalTracker;
    private RecordingTracker tracker;

    @BeforeEach
    void setUp() {
        manager.destroyAllHosts();
        originalTracker = DecoderMetrics.tracker();
        tracker = new RecordingTracker();
        DecoderMetrics.setTracker(tracker);
    }

    @AfterEach
    void tearDown() {
        manager.destroyAllHosts();
        DecoderMetrics.setTracker(originalTracker);
        DirectBufferPool.exitIdle();
    }

    @Test
    void destroyAllHostsDestroysEveryHostAndEntersPoolIdle() {
        var first = manager.createHostAndGetId();
        var second = manager.createHostAndGetId();
        assertEquals(2, manager.hostCount());
        assertFalse(DirectBufferPool.isIdle());

        manager.destroyAllHosts();

        assertEquals(0, manager.hostCount());
        assertNull(manager.getHostById(first.hostId()));
        assertNull(manager.getHostById(second.hostId()));
        assertTrue(first.host().isDestroyed());
        assertTrue(second.host().isDestroyed());
        assertTrue(DirectBufferPool.isIdle());
    }

    @Test
    void disconnectWithoutHostsStillReleasesPool() {
        DirectBufferPool.exitIdle();

        manager.onDisconnect();

        assertEquals(0, manager.hostCount());
        assertTrue(DirectBufferPool.isIdle());
    }

    @Test
    void creatingFirstHostAfterIdleResumesPooling() {
        manager.destroyAllHosts();
        assertTrue(DirectBufferPool.isIdle());

        manager.createHost();

        assertFalse(DirectBufferPool.isIdle());
    }

    @Test
    void destroyingLastHostViaTickEntersPoolIdle() {
        var host = manager.createHost();
        assertTrue(manager.requestDestroy(host));
        assertEquals(1, manager.hostCount(), "destroy is deferred until the next tick");

        manager.tickAudio();

        assertEquals(0, manager.hostCount());
        assertTrue(host.isDestroyed());
        assertTrue(DirectBufferPool.isIdle());
    }

    @Test
    void destroyIsRobustWhenPeripheralCloseThrows() {
        var failingHost = manager.createHost();
        var throwing = new FakePeripheral();
        throwing.throwOnClose = true;
        var detachFails = new FakePeripheral();
        detachFails.throwOnDetach = true;
        McediaRenderer.get().registerPeripheral(failingHost, detachFails);
        var sibling = new FakePeripheral();
        McediaRenderer.get().registerPeripheral(failingHost, throwing);
        McediaRenderer.get().registerPeripheral(failingHost, sibling);

        var otherHost = manager.createHost();
        var other = new FakePeripheral();
        McediaRenderer.get().registerPeripheral(otherHost, other);

        assertDoesNotThrow(manager::destroyAllHosts);

        assertEquals(0, manager.hostCount());
        assertTrue(failingHost.isDestroyed());
        assertTrue(otherHost.isDestroyed());
        assertTrue(sibling.closed, "sibling peripheral must still be closed");
        assertTrue(detachFails.closed, "peripheral whose detach throws must still be closed");
        assertTrue(other.closed);
        assertNull(sibling.host);
        assertEquals(0, McediaRenderer.get().peripheralCount());
        assertTrue(DirectBufferPool.isIdle());
    }

    @Test
    void destroyAllHostsIsIdempotent() {
        manager.createHost();
        manager.destroyAllHosts();
        assertDoesNotThrow(manager::destroyAllHosts);
        assertEquals(0, manager.hostCount());
    }

    @Test
    void decoderStateIsPublishedOnlyWhenCountsChange() {
        manager.publishDecoderStateIfChanged(1, 2, 3);
        manager.publishDecoderStateIfChanged(1, 2, 3);
        manager.publishDecoderStateIfChanged(1, 2, 3);
        manager.publishDecoderStateIfChanged(0, 2, 3);
        manager.publishDecoderStateIfChanged(0, 2, 3);

        assertEquals(List.of(
                "active=1,throttled=2,suspended=3",
                "active=0,throttled=2,suspended=3"
        ), tracker.states);
    }

    @Test
    void ticksWithoutHostsDoNotRepublishDecoderState() {
        manager.tickVideo(null); // 首帧可能从非零状态切到 0/0/0
        tracker.states.clear();

        for (int i = 0; i < 100; i++) {
            manager.tickVideo(null);
            manager.tickAudio();
        }

        assertTrue(tracker.states.isEmpty(), () -> "unexpected notifications: " + tracker.states);
    }

    @Test
    void ticksWithIdleHostPublishOnlyOnce() {
        manager.createHost(); // 无外设的空闲 host
        manager.tickVideo(null);
        tracker.states.clear();

        for (int i = 0; i < 50; i++) {
            manager.tickVideo(null);
        }

        assertTrue(tracker.states.isEmpty(), () -> "unexpected notifications: " + tracker.states);
    }

    @Test
    void ticksWithoutHostsDoNotAllocate() {
        var bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean);
        var threadBean = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(threadBean.isThreadAllocatedMemorySupported() && threadBean.isThreadAllocatedMemoryEnabled());

        // 预热：完成首帧状态上报与类加载
        for (int i = 0; i < 1_000; i++) {
            manager.tickVideo(null);
            manager.tickAudio();
        }

        // 取多轮最小值：首轮可能计入 JIT/OSR 切换带来的一次性运行时分配，与被测代码无关
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            long before = threadBean.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < 100_000; i++) {
                manager.tickVideo(null);
                manager.tickAudio();
            }
            allocated = Math.min(allocated, threadBean.getCurrentThreadAllocatedBytes() - before);
        }

        // 任何逐次分配（哪怕一个 16 字节对象）都会累计到 >1.6MB；留少量余量给测量本身
        assertTrue(allocated < 64 * 1024, "idle ticks allocated " + allocated + " bytes");
    }

    static final class FakePeripheral implements MediaPlayerPeripheral, AutoCloseable {
        volatile boolean alive = true;
        volatile boolean closed;
        volatile boolean throwOnClose;
        volatile boolean throwOnDetach;
        volatile @Nullable PlayerHost host;

        @Override
        public void setPlayerHost(@Nullable PlayerHost host) {
            if (host == null && throwOnDetach) {
                throw new IllegalStateException("detach boom");
            }
            this.host = host;
        }

        @Override
        public boolean isActive() {
            return alive && !closed;
        }

        @Override
        public boolean isAlive() {
            return alive && !closed;
        }

        @Override
        public double getDistance() {
            return 1.0;
        }

        @Override
        public PeripheralType getPeripheralType() {
            return PeripheralType.Speaker;
        }

        @Override
        public void close() {
            if (throwOnClose) {
                throw new IllegalStateException("boom");
            }
            closed = true;
        }
    }

    private static final class RecordingTracker implements DecoderMetricsTracker {
        private final DefaultDecoderMetricsTracker delegate = new DefaultDecoderMetricsTracker();
        final List<String> states = new ArrayList<>();

        @Override public void onDecoderOpened() { delegate.onDecoderOpened(); }
        @Override public void onDecoderClosed() { delegate.onDecoderClosed(); }
        @Override public void onVideoFrameCreated() { delegate.onVideoFrameCreated(); }
        @Override public void onVideoFrameReleased() { delegate.onVideoFrameReleased(); }
        @Override public void onVideoFrameBytesAllocated(long bytes) { delegate.onVideoFrameBytesAllocated(bytes); }
        @Override public void onVideoFrameBytesReleased(long bytes) { delegate.onVideoFrameBytesReleased(bytes); }
        @Override public void onAudioFrameCreated() { delegate.onAudioFrameCreated(); }
        @Override public void onAudioFrameReleased() { delegate.onAudioFrameReleased(); }
        @Override public void onAudioFrameBytesAllocated(long bytes) { delegate.onAudioFrameBytesAllocated(bytes); }
        @Override public void onAudioFrameBytesReleased(long bytes) { delegate.onAudioFrameBytesReleased(bytes); }
        @Override public void onVideoDecodeLatencySample(long nanos) { delegate.onVideoDecodeLatencySample(nanos); }
        @Override public void onAudioDecodeLatencySample(long nanos) { delegate.onAudioDecodeLatencySample(nanos); }
        @Override public void onVideoFrameUploaded() { delegate.onVideoFrameUploaded(); }

        @Override
        public void onDecoderStateChanged(String state) {
            states.add(state);
            delegate.onDecoderStateChanged(state);
        }

        @Override
        public DecoderMetricsSnapshot snapshot() {
            return delegate.snapshot();
        }
    }
}
