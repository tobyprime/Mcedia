package top.tobyprime.mcedia.player.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.decoder.Decoder;
import top.tobyprime.mcedia.api.media.Media;
import top.tobyprime.mcedia.api.media.MediaInfo;
import top.tobyprime.mcedia.api.media.MediaPlayInfo;
import top.tobyprime.mcedia.api.stream.FrameStream;
import top.tobyprime.mcedia.api.video.VideoFrame;
import top.tobyprime.mcedia.player.internal.MediaPlayImpl;
import top.tobyprime.mcedia.player.internal.PlaybackOutputs;
import top.tobyprime.mcedia.player.internal.processors.AudioProcessor;
import top.tobyprime.mcedia.player.internal.processors.VideoProcessor;
import top.tobyprime.mcedia.player.runtime.McediaExecutors;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SingleMediaPlayer 并发回归测试：旧播放对象与共享输出的归属隔离、目标状态调和的单飞与不丢更新。
 * 所有时序都由 latch / 手动执行器 / 调和释放窗口的测试接缝确定性地控制。
 */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class SingleMediaPlayerConcurrencyTest {
    private ExecutorService originalIo;
    private ExecutorService originalCleanup;

    @BeforeEach
    void saveExecutors() {
        originalIo = McediaExecutors.ioExecutor;
        originalCleanup = McediaExecutors.cleanupExecutor;
    }

    @AfterEach
    void restoreExecutors() {
        McediaExecutors.ioExecutor = originalIo;
        McediaExecutors.cleanupExecutor = originalCleanup;
    }

    // ------------------------------------------------------------------
    // Critical 1：被替换的旧 MediaPlayImpl 不能影响新媒体的共享输出，也不能留下孤儿解码器
    // ------------------------------------------------------------------

    /// 旧对象的关闭被推迟（排在清理线程里），外部仍持有旧对象并对它 seek/setSpeed/pause/play/suspend/resume/open：
    /// 新媒体绑定的音视频流、倍速与播放状态都必须保持不变，旧对象新建的解码器必须被关闭。
    @Test
    void replacedPlayHeldExternallyCannotTouchSharedOutputsOrLeakDecoders() throws Exception {
        var cleanup = new ManualExecutorService();
        McediaExecutors.cleanupExecutor = cleanup;
        var decoderA = new StubDecoder();
        var decoderB = new StubDecoder();
        var initialDecoders = new ConcurrentLinkedQueue<Decoder>(List.of(decoderA, decoderB));
        var createdPlays = new CopyOnWriteArrayList<DecoderPlay>();
        var player = new SingleMediaPlayer() {
            @Override
            MediaPlayImpl createMediaPlay(Media media) {
                var play = new DecoderPlay(media, outputs(), initialDecoders.poll());
                createdPlays.add(play);
                return play;
            }
        };

        var first = (MediaPlayImpl) player.playAsync(TestMedia::new).get(5, TimeUnit.SECONDS);
        assertSame(decoderA.getAudioStream(), audioStream(player));

        var second = (MediaPlayImpl) player.playAsync(TestMedia::new).get(5, TimeUnit.SECONDS);
        assertSame(second, player.getMedia());
        assertSame(decoderB.getAudioStream(), audioStream(player));
        assertSame(decoderB.getVideoStream(), videoStream(player));
        assertFalse(first.isClosed(), "旧对象的关闭仍排在清理线程中");
        assertEquals(1, cleanup.pending());

        // 外部仍持有旧对象：所有操作都只能影响它自己
        first.setSpeed(3.0);
        first.pause();
        first.seek(7_000_000L);
        first.play();
        first.suspendDecoder();
        assertTrue(decoderA.closed, "旧对象挂起只关闭它自己的解码器");
        assertThrows(CancellationException.class, first::resumeDecoder,
                "不再持有输出的旧对象恢复时不得安装解码器");
        var firstPlay = createdPlays.get(0);
        assertEquals(1, firstPlay.extraDecoders.size());
        assertTrue(firstPlay.extraDecoders.get(0).closed, "旧对象恢复时新建的解码器必须被关闭，不能成为孤儿");

        // 迟到的 close，以及 close 之后迟到的 open
        cleanup.runAll();
        assertTrue(first.isClosed());
        assertThrows(CancellationException.class, () -> first.open(config()));
        assertEquals(1, firstPlay.extraDecoders.size(), "已关闭对象的 open 不得创建解码器");

        // 新媒体的共享输出完全不受影响
        assertSame(decoderB.getAudioStream(), audioStream(player));
        assertSame(decoderB.getVideoStream(), videoStream(player));
        assertEquals(1.0, audioSpeed(player));
        assertFalse(audioPaused(player));
        assertFalse(second.isPaused());
        assertFalse(decoderB.closed);

        player.close();
        cleanup.runAll();
        assertTrue(decoderB.closed);
        assertNull(audioStream(player));
    }

    /// 旧媒体的 open 阻塞期间被新的 playAsync 替换（旧对象的 close 被推迟，只靠归属隔离）：
    /// 旧 open 迟到完成时不能把它的流绑定到共享输出，它的解码器必须被关闭。
    @Test
    void lateOpenOfReplacedPlayIsDiscardedWithoutTouchingNewOutputs() throws Exception {
        var cleanup = new ManualExecutorService();
        McediaExecutors.cleanupExecutor = cleanup;
        var decoderA = new BlockingOpenDecoder();
        var decoderB = new StubDecoder();
        var initialDecoders = new ConcurrentLinkedQueue<Decoder>(List.of(decoderA, decoderB));
        var player = new SingleMediaPlayer() {
            @Override
            MediaPlayImpl createMediaPlay(Media media) {
                return new DecoderPlay(media, outputs(), initialDecoders.poll());
            }
        };

        player.playAsync(TestMedia::new);
        assertTrue(decoderA.openEntered.await(5, TimeUnit.SECONDS));

        var second = player.playAsync(TestMedia::new).get(5, TimeUnit.SECONDS);
        assertSame(decoderB.getAudioStream(), audioStream(player));
        assertEquals(1, cleanup.pending(), "旧对象的关闭被推迟，只有归属隔离在保护新输出");

        decoderA.releaseOpen.countDown();
        assertTrue(decoderA.closedLatch.await(5, TimeUnit.SECONDS), "迟到完成的旧解码器必须被关闭而不是安装");

        assertSame(second, player.getMedia());
        assertSame(decoderB.getAudioStream(), audioStream(player));
        assertSame(decoderB.getVideoStream(), videoStream(player));
        assertFalse(decoderB.closed);

        cleanup.runAll();
        player.close();
        cleanup.runAll();
    }

    // ------------------------------------------------------------------
    // Critical 2：目标状态调和单飞、不丢更新、最终状态正确，异常与关停边界安全
    // ------------------------------------------------------------------

    /// 在调和者"释放调和权之后、复查版本之前"的窗口里写入新状态：
    /// 该写入既不能丢失，也不能出现第二个调和者（旧实现 finally 会误清新调和者的标记）。
    @Test
    void writeInReconcilerReleaseWindowIsNeitherLostNorDoubleScheduled() throws Exception {
        var io = new ManualExecutorService();
        McediaExecutors.ioExecutor = io;
        var target = new ProbePlay();
        var raced = new AtomicBoolean();
        var player = new SingleMediaPlayer() {
            @Override
            void afterReconcilerReleased() {
                if (raced.compareAndSet(false, true)) {
                    setSpeed(4.0);
                }
            }
        };
        setField(player, "mediaPlay", target);

        player.setSpeed(2.0);
        assertEquals(1, io.pending());
        player.setPaused(true);
        assertEquals(1, io.pending(), "已有调和者排队时不应再调度");

        io.runNext();
        assertTrue(raced.get());
        assertEquals(2.0, target.getSpeed());
        assertTrue(target.isPaused());
        assertEquals(1, io.pending(), "释放窗口内的写入必须且只能调度一个新的调和者");
        assertTrue(reconcilerActive(player), "新调度的调和者持有调和权");

        player.setRuntimeAudioEnabled(false);
        assertEquals(1, io.pending(), "调和权被持有时不应重复调度");

        io.runNext();
        assertEquals(0, io.pending());
        assertFalse(reconcilerActive(player));
        assertEquals(4.0, target.getSpeed(), "释放窗口内写入的倍速不能丢失");
        assertTrue(target.isPaused());
        assertFalse(target.runtimeAudioEnabled);

        player.setSpeed(1.5);
        assertEquals(1, io.pending(), "空闲后新的写入照常调度");
        io.runAll();
        assertEquals(1.5, target.getSpeed());
        assertFalse(reconcilerActive(player));
    }

    /// 调和者阻塞在当前媒体上时，setDecoderConfiguration 的重开路径只请求调和、不直接改动媒体：
    /// 媒体上的调和调用永不并发，且重开后请求的那一轮调和不会丢失。
    @Test
    void configureReopenNeverReconcilesConcurrentlyWithWorker() throws Exception {
        var target = new ProbePlay();
        target.blockFirstSetSpeed = true;
        var player = new SingleMediaPlayer();
        setField(player, "mediaPlay", target);

        player.setSpeed(2.0);
        assertTrue(target.setSpeedEntered.await(5, TimeUnit.SECONDS));
        long versionBefore = reconcileVersion(player);

        player.setDecoderConfiguration(config());
        assertTrue(target.opened.await(5, TimeUnit.SECONDS));
        waitUntil(() -> reconcileVersion(player) > versionBefore);
        assertEquals(1, target.setSpeedInFlight.get(), "重开路径不得绕过调和者直接改动媒体");

        target.releaseSetSpeed.countDown();
        waitUntil(() -> !reconcilerActive(player) && target.setSpeedCalls.get() >= 2);

        assertEquals(1, target.maxSetSpeedInFlight.get(), "同一媒体上的调和必须单飞");
        assertEquals(1, target.openCalls.get());
        assertEquals(2.0, target.getSpeed());
        assertFalse(target.isPaused());
    }

    @Test
    void changingSettingsDoesNotReplayAnEndedItem() throws Exception {
        var io = new ManualExecutorService();
        McediaExecutors.ioExecutor = io;
        var seeks = new AtomicInteger();
        var ended = new MediaPlayImpl(new TestMedia(), new AudioProcessor(), new VideoProcessor()) {
            @Override public boolean isEnded() { return true; }
            @Override public void seek(long time) { assertEquals(0, time); seeks.incrementAndGet(); }
        };
        var player = new SingleMediaPlayer();
        setField(player, "mediaPlay", ended);
        player.setLowOverhead(true);
        player.setRuntimeVideoEnabled(false);
        player.setSpeed(2);
        io.runAll();
        assertEquals(0, seeks.get());
        player.setPaused(false);
        io.runAll();
        assertEquals(1, seeks.get(), "an explicit play command still restarts the item");
        player.setSpeed(1);
        io.runAll();
        assertEquals(1, seeks.get());
    }

    /// 调和过程中媒体抛出运行时异常：调和权必须被释放，后续写入照常生效。
    @Test
    void reconcileFailureReleasesReconcilerForLaterUpdates() throws Exception {
        var io = new ManualExecutorService();
        McediaExecutors.ioExecutor = io;
        var target = new ProbePlay();
        target.failOnSpeed = 9.0;
        var player = new SingleMediaPlayer();
        setField(player, "mediaPlay", target);

        player.setSpeed(9.0);
        assertDoesNotThrow(io::runAll);
        assertFalse(reconcilerActive(player));

        player.setSpeed(2.0);
        assertEquals(1, io.pending());
        io.runAll();
        assertEquals(2.0, target.getSpeed());
        assertFalse(reconcilerActive(player));
    }

    /// 客户端退出后线程池已关闭：setter 不抛异常、不把调和权永久卡住；close() 就地关闭媒体。
    @Test
    void shutdownExecutorsDoNotWedgeReconcilerOrSkipClose() throws Exception {
        var rejecting = new ManualExecutorService();
        rejecting.shutdown();
        McediaExecutors.ioExecutor = rejecting;
        McediaExecutors.cleanupExecutor = rejecting;
        var target = new ProbePlay();
        var player = new SingleMediaPlayer();
        setField(player, "mediaPlay", target);

        assertDoesNotThrow(() -> player.setSpeed(3.0));
        assertDoesNotThrow(() -> player.setDecoderConfiguration(config()));
        assertFalse(reconcilerActive(player), "调度被拒绝时必须释放调和权");

        var io = new ManualExecutorService();
        McediaExecutors.ioExecutor = io;
        player.setSpeed(3.5);
        assertEquals(1, io.pending());
        io.runAll();
        assertEquals(3.5, target.getSpeed());

        assertDoesNotThrow(player::close);
        assertTrue(target.isClosed(), "清理线程池已关闭时 close() 必须就地关闭媒体");
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static DecoderConfiguration config() {
        return new DecoderConfiguration.Builder().build();
    }

    private static Object audioStream(SingleMediaPlayer player) throws Exception {
        return getField(player.outputs().audio(), AudioProcessor.class, "stream");
    }

    private static Object videoStream(SingleMediaPlayer player) throws Exception {
        return getField(player.outputs().video(), VideoProcessor.class, "stream");
    }

    private static double audioSpeed(SingleMediaPlayer player) throws Exception {
        return (double) getField(player.outputs().audio(), AudioProcessor.class, "speed");
    }

    private static boolean audioPaused(SingleMediaPlayer player) throws Exception {
        return (boolean) getField(player.outputs().audio(), AudioProcessor.class, "paused");
    }

    private static boolean reconcilerActive(SingleMediaPlayer player) throws Exception {
        return ((AtomicBoolean) getField(player, SingleMediaPlayer.class, "reconcilerActive")).get();
    }

    private static long reconcileVersion(SingleMediaPlayer player) throws Exception {
        return ((AtomicLong) getField(player, SingleMediaPlayer.class, "reconcileVersion")).get();
    }

    private static Object getField(Object target, Class<?> owner, String name) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(SingleMediaPlayer target, String name, Object value) throws Exception {
        Field field = SingleMediaPlayer.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void waitUntil(Check check) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("condition not met before timeout");
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    /** 共享播放器输出的播放对象：首个解码器由测试给定，之后（如恢复）新建的解码器记录下来以检查是否泄漏。 */
    private static final class DecoderPlay extends MediaPlayImpl {
        private final AtomicReference<Decoder> initial;
        final List<StubDecoder> extraDecoders = new CopyOnWriteArrayList<>();

        private DecoderPlay(Media media, PlaybackOutputs outputs, Decoder initialDecoder) {
            super(media, outputs);
            this.initial = new AtomicReference<>(initialDecoder);
        }

        @Override
        protected Decoder createDecoder(DecoderConfiguration decoderConfiguration) {
            var first = initial.getAndSet(null);
            if (first != null) {
                return first;
            }
            var extra = new StubDecoder();
            extraDecoders.add(extra);
            return extra;
        }
    }

    /** 独占输出、无解码器的探针：记录调和调用及其并发度。 */
    private static final class ProbePlay extends MediaPlayImpl {
        final CountDownLatch setSpeedEntered = new CountDownLatch(1);
        final CountDownLatch releaseSetSpeed = new CountDownLatch(1);
        final CountDownLatch opened = new CountDownLatch(1);
        final AtomicInteger setSpeedInFlight = new AtomicInteger();
        final AtomicInteger maxSetSpeedInFlight = new AtomicInteger();
        final AtomicInteger setSpeedCalls = new AtomicInteger();
        final AtomicInteger openCalls = new AtomicInteger();
        volatile boolean blockFirstSetSpeed;
        volatile double failOnSpeed = Double.NaN;
        volatile boolean runtimeAudioEnabled = true;
        private final AtomicBoolean blocked = new AtomicBoolean();

        private ProbePlay() {
            super(new TestMedia(), new AudioProcessor(), new VideoProcessor());
        }

        @Override
        public void setSpeed(double speed) {
            int inFlight = setSpeedInFlight.incrementAndGet();
            maxSetSpeedInFlight.accumulateAndGet(inFlight, Math::max);
            setSpeedCalls.incrementAndGet();
            try {
                if (blockFirstSetSpeed && blocked.compareAndSet(false, true)) {
                    setSpeedEntered.countDown();
                    releaseSetSpeed.await(5, TimeUnit.SECONDS);
                }
                if (Double.compare(speed, failOnSpeed) == 0) {
                    failOnSpeed = Double.NaN;
                    throw new IllegalStateException("simulated reconcile failure");
                }
                super.setSpeed(speed);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                setSpeedInFlight.decrementAndGet();
            }
        }

        @Override
        public void setRuntimeAudioEnabled(boolean enabled) {
            runtimeAudioEnabled = enabled;
            super.setRuntimeAudioEnabled(enabled);
        }

        @Override
        public void open(DecoderConfiguration decoderConfiguration) {
            openCalls.incrementAndGet();
            opened.countDown();
        }
    }

    private static class StubDecoder implements Decoder {
        private final FrameStream<VideoFrame> videoStream = new FrameStream<>(1);
        private final FrameStream<AudioFrame> audioStream = new FrameStream<>(1);
        final CountDownLatch closedLatch = new CountDownLatch(1);
        volatile boolean closed;

        @Override
        public void open() {
        }

        @Override
        public void close() {
            closed = true;
            closedLatch.countDown();
        }

        @Override
        public FrameStream<VideoFrame> getVideoStream() {
            return videoStream;
        }

        @Override
        public FrameStream<AudioFrame> getAudioStream() {
            return audioStream;
        }

        @Override
        public boolean isOpen() {
            return !closed;
        }

        @Override
        public boolean isEnded() {
            return false;
        }

        @Override
        public long getDuration() {
            return 60_000_000L;
        }

        @Override
        public long getTime() {
            return 0;
        }

        @Override
        public void seek(long time) {
        }

        @Override
        public void setLowOverhead(boolean lowOverhead) {
        }

        @Override
        public void setRuntimeVideoEnabled(boolean enabled) {
        }

        @Override
        public void setRuntimeAudioEnabled(boolean enabled) {
        }

        @Override
        public boolean isLowOverhead() {
            return false;
        }
    }

    /** open() 阻塞直到测试放行；被关闭不会让 open 提前失败，用来模拟"关闭来不及中止、打开迟到完成"。 */
    private static final class BlockingOpenDecoder extends StubDecoder {
        final CountDownLatch openEntered = new CountDownLatch(1);
        final CountDownLatch releaseOpen = new CountDownLatch(1);

        @Override
        public void open() {
            openEntered.countDown();
            try {
                releaseOpen.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 手动执行器：任务排队，由测试线程决定何时运行；shutdown 后拒绝新任务。 */
    private static final class ManualExecutorService extends AbstractExecutorService {
        private final ConcurrentLinkedDeque<Runnable> tasks = new ConcurrentLinkedDeque<>();
        private volatile boolean shutdown;

        @Override
        public void execute(Runnable command) {
            if (shutdown) {
                throw new RejectedExecutionException("executor shut down");
            }
            tasks.addLast(command);
        }

        int pending() {
            return tasks.size();
        }

        void runNext() {
            var task = tasks.pollFirst();
            if (task == null) {
                throw new AssertionError("no pending task");
            }
            task.run();
        }

        void runAll() {
            Runnable task;
            while ((task = tasks.pollFirst()) != null) {
                task.run();
            }
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public List<Runnable> shutdownNow() {
            shutdown = true;
            var drained = List.copyOf(tasks);
            tasks.clear();
            return drained;
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return shutdown && tasks.isEmpty();
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return isTerminated();
        }
    }

    private static final class TestMedia implements Media {
        private final MediaPlayInfo playInfo = new MediaPlayInfo("test");

        @Override
        public MediaPlayInfo getPlayInfo() {
            return playInfo;
        }

        @Override
        public MediaInfo getInfo() {
            return new MediaInfo();
        }
    }
}
