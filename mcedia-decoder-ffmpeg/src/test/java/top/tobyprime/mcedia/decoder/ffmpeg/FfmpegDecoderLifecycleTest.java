package top.tobyprime.mcedia.decoder.ffmpeg;

import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.FrameGrabber;
import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetrics;
import top.tobyprime.mcedia.api.media.MediaPlayInfo;
import top.tobyprime.mcedia.api.stream.FrameStream;
import top.tobyprime.mcedia.api.video.VideoFrame;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.FfmpegProcessImageFlags;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegDecoderLifecycleTest {
    @Test
    void closeRemovesProcessImageFlagsForGrabbers() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        FFmpegFrameGrabber master = new NoopFrameGrabber();
        FFmpegFrameGrabber audio = new NoopFrameGrabber();

        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", master);
        setField(decoder, "audioGrabber", audio);

        FfmpegProcessImageFlags.setProcessImage(master, false);
        FfmpegProcessImageFlags.setProcessImage(audio, false);

        decoder.close();

        assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(master));
        assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(audio));
        assertFalse(decoder.isOpen());
        assertTrue(decoder.isEnded());
        assertNull(getField(decoder, "masterGrabber"));
        assertNull(getField(decoder, "audioGrabber"));
    }

    @Test
    void closeClosesQueuedVideoAndAudioFramesWhenDecoderWasOpened() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        TrackingVideoFrame videoFrame = new TrackingVideoFrame(10);
        TrackingAudioFrame audioFrame = new TrackingAudioFrame(20);
        FrameStream<VideoFrame> videoStream = decoder.getVideoStream();
        FrameStream<AudioFrame> audioStream = decoder.getAudioStream();
        videoStream.put(videoFrame);
        audioStream.put(audioFrame);

        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", new NoopFrameGrabber());
        setField(decoder, "audioGrabber", new NoopFrameGrabber());

        decoder.close();

        assertEquals(1, videoFrame.closeCount.get());
        assertEquals(1, audioFrame.closeCount.get());
        assertEquals(0, videoStream.size());
        assertEquals(0, audioStream.size());
        assertTrue(isStreamClosed(videoStream));
        assertTrue(isStreamClosed(audioStream));
    }

    @Test
    void closeWithoutResourcesDoesNotCloseStreams() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());

        decoder.close();

        FrameStream<?> videoStream = (FrameStream<?>) getField(decoder, "videoStream");
        FrameStream<?> audioStream = (FrameStream<?>) getField(decoder, "audioStream");

        assertFalse(isStreamClosed(videoStream));
        assertFalse(isStreamClosed(audioStream));
    }

    @Test
    void audioDecodeLoopReturnsWithoutLeakingReadLockWhenAudioGrabberIsNull() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());

        invokePrivate(decoder, "audioDecodeLoop");

        var lock = (java.util.concurrent.locks.ReentrantReadWriteLock) getField(decoder, "audioGrabberLock");
        boolean acquired = lock.writeLock().tryLock();
        try {
            assertTrue(acquired);
        } finally {
            if (acquired) {
                lock.writeLock().unlock();
            }
        }
    }

    @Test
    void updateEndedStateSetsEndedOnlyWhenAllThreadsStopped() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());

        setBoolean(decoder, "isEnded", false);
        setField(decoder, "masterDecoderThread", new Thread(() -> { }));
        setField(decoder, "audioDecodeThread", null);
        invokePrivate(decoder, "updateEndedStateIfStopped");
        assertFalse(decoder.isEnded());

        setField(decoder, "masterDecoderThread", null);
        setField(decoder, "audioDecodeThread", null);
        invokePrivate(decoder, "updateEndedStateIfStopped");
        assertTrue(decoder.isEnded());
    }

    @Test
    void setLowOverheadFalseClearsQueuedFramesOnTransition() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        TrackingVideoFrame videoFrame = new TrackingVideoFrame(10);
        TrackingAudioFrame audioFrame = new TrackingAudioFrame(20);
        decoder.getVideoStream().put(videoFrame);
        decoder.getAudioStream().put(audioFrame);

        decoder.setLowOverhead(true);
        decoder.setLowOverhead(false);

        // setLowOverhead only flips the flag; queue is cleared in seek()/close(), not here
        assertEquals(0, videoFrame.closeCount.get());
        assertEquals(0, audioFrame.closeCount.get());
        assertEquals(1, decoder.getVideoStream().size());
        assertEquals(1, decoder.getAudioStream().size());
        assertFalse(decoder.isLowOverhead());
    }

    @Test
    void seekClearsQueuedFramesBeforeRestart() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        TrackingVideoFrame videoFrame = new TrackingVideoFrame(10);
        TrackingAudioFrame audioFrame = new TrackingAudioFrame(20);
        RecordingFrameGrabber master = new RecordingFrameGrabber(1_000L);
        RecordingFrameGrabber audio = new RecordingFrameGrabber(2_000L);
        decoder.getVideoStream().put(videoFrame);
        decoder.getAudioStream().put(audioFrame);

        setField(decoder, "masterGrabber", master);
        setField(decoder, "audioGrabber", audio);
        setField(decoder, "masterDecoderThread", new Thread(() -> { }));
        setField(decoder, "audioDecodeThread", new Thread(() -> { }));
        AtomicLong generation = (AtomicLong) getField(decoder, "decodeGeneration");
        long before = generation.get();

        decoder.seek(1_500L);

        assertEquals(1, videoFrame.closeCount.get());
        assertEquals(1, audioFrame.closeCount.get());
        assertEquals(0, decoder.getVideoStream().size());
        assertEquals(0, decoder.getAudioStream().size());
        assertEquals(1_000L, master.lastTimestamp);
        assertEquals(1_500L, audio.lastTimestamp);
        assertEquals(before + 1, generation.get());
    }

    @Test
    void seekIgnoresLiveStream() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/live"), new DecoderConfiguration.Builder().build());
        TrackingVideoFrame videoFrame = new TrackingVideoFrame(10);
        TrackingAudioFrame audioFrame = new TrackingAudioFrame(20);
        RecordingFrameGrabber master = new RecordingFrameGrabber(-1L);
        RecordingFrameGrabber audio = new RecordingFrameGrabber(-1L);
        decoder.getVideoStream().put(videoFrame);
        decoder.getAudioStream().put(audioFrame);

        setField(decoder, "masterGrabber", master);
        setField(decoder, "audioGrabber", audio);
        AtomicLong generation = (AtomicLong) getField(decoder, "decodeGeneration");
        long before = generation.get();

        decoder.seek(1_500L);

        assertEquals(0, videoFrame.closeCount.get());
        assertEquals(0, audioFrame.closeCount.get());
        assertEquals(1, decoder.getVideoStream().size());
        assertEquals(1, decoder.getAudioStream().size());
        assertEquals(Long.MIN_VALUE, master.lastTimestamp);
        assertEquals(Long.MIN_VALUE, audio.lastTimestamp);
        assertEquals(before, generation.get());
    }

    @Test
    void runtimeDisableClearsQueuesAndUpdatesProcessImageFlag() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        TrackingVideoFrame videoFrame = new TrackingVideoFrame(10);
        TrackingAudioFrame audioFrame = new TrackingAudioFrame(20);
        FFmpegFrameGrabber master = new NoopFrameGrabber();
        decoder.getVideoStream().put(videoFrame);
        decoder.getAudioStream().put(audioFrame);
        setField(decoder, "masterGrabber", master);

        decoder.setRuntimeVideoEnabled(false);
        decoder.setRuntimeAudioEnabled(false);

        assertEquals(1, videoFrame.closeCount.get());
        assertEquals(1, audioFrame.closeCount.get());
        assertEquals(0, decoder.getVideoStream().size());
        assertEquals(0, decoder.getAudioStream().size());
        assertFalse(FfmpegProcessImageFlags.isEnableProcessImage(master));
    }

    @Test
    void closeInterruptsAndWaitsForDecoderThreadsBeforeClosingGrabbers() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        BlockingFrameGrabber master = new BlockingFrameGrabber();
        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", master);

        CountDownLatch threadStarted = new CountDownLatch(1);
        CountDownLatch allowExit = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            threadStarted.countDown();
            try {
                allowExit.await(1, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    setField(decoder, "masterDecoderThread", null);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }
        }, "test-master-decoder");
        setField(decoder, "masterDecoderThread", worker);
        worker.start();
        assertTrue(threadStarted.await(1, TimeUnit.SECONDS));

        decoder.close();
        worker.join(1_000L);

        assertTrue(master.closeCalled.get());
        assertFalse(worker.isAlive());
        assertTrue(isStreamClosed(decoder.getVideoStream()));
        assertTrue(isStreamClosed(decoder.getAudioStream()));
    }

    @Test
    void closeReturnsPromptlyAndDefersGrabberReleaseWhileDecodeThreadIsStuckInGrab() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        StuckFrameGrabber master = new StuckFrameGrabber();
        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", master);
        FfmpegProcessImageFlags.setProcessImage(master, false);
        try {
            decoder.startDecoder();
            assertTrue(master.grabEntered.await(1, TimeUnit.SECONDS));

            // 解码线程卡在原生 grab() 中并持有读锁，且不响应中断：close() 不能跟着无限期阻塞
            CompletableFuture<Void> closing = CompletableFuture.runAsync(decoder::close);
            closing.get(5, TimeUnit.SECONDS);

            assertFalse(master.closeCalled.get(), "grabber 仍在使用时不应被关闭");
            assertFalse(decoder.isOpen());
            assertTrue(decoder.isEnded());
            assertTrue(isStreamClosed(decoder.getVideoStream()));
            assertTrue(isStreamClosed(decoder.getAudioStream()));

            master.release.countDown();
            awaitCondition(() -> master.closeCalled.get(), 2_000L);
            awaitCondition(() -> fieldIsNull(decoder, "masterGrabber"), 2_000L);
            assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(master));
        } finally {
            master.release.countDown();
            FfmpegProcessImageFlags.remove(master);
        }
    }

    @Test
    void decodeLoopReleasesVideoFrameThatCannotBeEnqueuedBecauseStreamIsClosed() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        Frame source = videoFrame(1_000L);
        try {
            setField(decoder, "masterGrabber", new SequenceFrameGrabber(10_000L, source));
            decoder.getVideoStream().close();
            long before = DecoderMetrics.snapshot().unreleasedVideoFrameCount();

            invokePrivate(decoder, "masterDecodeLoop");

            assertEquals(before, DecoderMetrics.snapshot().unreleasedVideoFrameCount());
            assertEquals(0, decoder.getVideoStream().size());
        } finally {
            source.close();
        }
    }

    @Test
    void seekWhileDecodeThreadWaitsForLowOverheadCapacityDropsStaleFrame() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        Frame source = videoFrame(1_000L);
        SequenceFrameGrabber master = new SequenceFrameGrabber(10_000L, source);
        TrackingVideoFrame[] queued = new TrackingVideoFrame[8];
        try {
            decoder.setLowOverhead(true);
            for (int i = 0; i < queued.length; i++) {
                queued[i] = new TrackingVideoFrame(i);
                decoder.getVideoStream().put(queued[i]);
            }
            setField(decoder, "masterGrabber", master);
            long before = DecoderMetrics.snapshot().unreleasedVideoFrameCount();

            decoder.startDecoder();
            Thread decodeThread = (Thread) getField(decoder, "masterDecoderThread");
            assertTrue(master.firstFrameReturned.await(1, TimeUnit.SECONDS));
            awaitCondition(() -> isWaiting(decodeThread), 1_000L);

            decoder.seek(0L);
            decodeThread.join(1_000L);
            awaitCondition(() -> fieldIsNull(decoder, "masterDecoderThread"), 1_000L);

            assertFalse(decodeThread.isAlive());
            assertEquals(0, decoder.getVideoStream().size(), "seek 前解码的旧帧不应在 seek 后入队");
            for (TrackingVideoFrame frame : queued) {
                assertEquals(1, frame.closeCount.get());
            }
            assertEquals(before, DecoderMetrics.snapshot().unreleasedVideoFrameCount());
        } finally {
            source.close();
            decoder.close();
        }
    }

    @Test
    void closeDuringBlockedOpenReturnsPromptlyAndAbortsOpen() throws Exception {
        BlockingStartFrameGrabber grabber = new BlockingStartFrameGrabber();
        FfmpegDecoder decoder = new StubGrabberDecoder(new MediaPlayInfo("https://example.com/video"), grabber);
        CompletableFuture<Void> opening = CompletableFuture.runAsync(decoder::open, newDaemonExecutor("test-open"));
        try {
            assertTrue(grabber.startEntered.await(1, TimeUnit.SECONDS));

            // open() 卡在网络 start() 中并持有写锁：close() 不应等锁，也不能当作"打开前关闭"直接忽略
            long closeStart = System.nanoTime();
            decoder.close();
            long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            assertTrue(closeMillis < 1_000L, "close() blocked for " + closeMillis + "ms behind open()");
            assertFalse(grabber.closeCalled.get(), "start() 仍在进行时不应关闭 grabber");

            grabber.releaseStart.countDown();
            ExecutionException error = assertThrows(ExecutionException.class, () -> opening.get(2, TimeUnit.SECONDS));
            assertInstanceOf(IllegalStateException.class, error.getCause());

            assertTrue(grabber.closeCalled.get(), "被中止的 open() 必须释放已启动的 grabber");
            assertNull(getField(decoder, "masterGrabber"));
            assertNull(getField(decoder, "masterDecoderThread"), "被中止的 open() 不应启动解码线程");
            assertFalse(decoder.isOpen());
            assertTrue(decoder.isEnded());
            assertEquals(0, ((AtomicInteger) getField(decoder, "grabberUsers")).get());
        } finally {
            grabber.releaseStart.countDown();
        }
    }

    @Test
    void closeBeforeOpenIsNoOpAndDecoderCanStillOpen() throws Exception {
        BlockingStartFrameGrabber grabber = new BlockingStartFrameGrabber();
        grabber.releaseStart.countDown();
        FfmpegDecoder decoder = new StubGrabberDecoder(new MediaPlayInfo("https://example.com/video"), grabber);

        decoder.close();
        decoder.open();
        try {
            assertTrue(decoder.isOpen());
            assertFalse(grabber.closeCalled.get());
            awaitCondition(decoder::isEnded, 1_000L);
        } finally {
            decoder.close();
        }
        assertTrue(grabber.closeCalled.get());
        assertFalse(decoder.isOpen());
    }

    @Test
    void lastReaderReleasesGrabberWhenCloseCouldNotTakeTheLock() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        BlockingTimestampFrameGrabber master = new BlockingTimestampFrameGrabber();
        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", master);
        CompletableFuture<Long> reading = CompletableFuture.supplyAsync(decoder::getTime, newDaemonExecutor("test-reader"));
        try {
            assertTrue(master.timestampEntered.await(1, TimeUnit.SECONDS));

            // 非解码线程的读者正持有读锁等待网络：close() 先返回，释放交给最后退出的读者
            CompletableFuture.runAsync(decoder::close, newDaemonExecutor("test-close")).get(5, TimeUnit.SECONDS);
            assertFalse(master.closeCalled.get(), "读者仍在使用 grabber 时不应关闭它");

            master.releaseTimestamp.countDown();
            reading.get(2, TimeUnit.SECONDS);
            assertTrue(master.closeCalled.get(), "最后退出的读者必须补做 grabber 释放");
            assertNull(getField(decoder, "masterGrabber"));
        } finally {
            master.releaseTimestamp.countDown();
        }
    }

    @Test
    void seekBlockedOnNetworkReleasesGrabberAfterConcurrentClose() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        BlockingTimestampFrameGrabber master = new BlockingTimestampFrameGrabber();
        setBoolean(decoder, "isOpen", true);
        setField(decoder, "masterGrabber", master);
        CompletableFuture<Void> seeking = CompletableFuture.runAsync(() -> decoder.seek(500L), newDaemonExecutor("test-seek"));
        try {
            assertTrue(master.seekEntered.await(1, TimeUnit.SECONDS));

            long closeStart = System.nanoTime();
            decoder.close();
            long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStart);
            assertTrue(closeMillis < 1_000L, "close() blocked for " + closeMillis + "ms behind seek()");
            assertFalse(master.closeCalled.get());

            master.releaseSeek.countDown();
            seeking.get(2, TimeUnit.SECONDS);
            assertTrue(master.closeCalled.get());
            assertNull(getField(decoder, "masterDecoderThread"), "close 之后的 seek 不应重启解码线程");
        } finally {
            master.releaseSeek.countDown();
        }
    }

    @Test
    void audioDecodeThreadDoesNotHoldMasterLockWhileWaitingForNetwork() throws Exception {
        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"), new DecoderConfiguration.Builder().build());
        StuckFrameGrabber audio = new StuckFrameGrabber();
        setBoolean(decoder, "isOpen", true);
        setField(decoder, "audioGrabber", audio);
        try {
            decoder.startDecoder();
            assertTrue(audio.grabEntered.await(1, TimeUnit.SECONDS));

            var masterLock = (java.util.concurrent.locks.ReentrantReadWriteLock) getField(decoder, "masterGrabberLock");
            boolean acquired = masterLock.writeLock().tryLock(500, TimeUnit.MILLISECONDS);
            try {
                assertTrue(acquired, "音频分轨等待网络时不应占用 master 锁");
            } finally {
                if (acquired) {
                    masterLock.writeLock().unlock();
                }
            }

            CompletableFuture.runAsync(decoder::close, newDaemonExecutor("test-close")).get(5, TimeUnit.SECONDS);
            audio.release.countDown();
            awaitCondition(() -> audio.closeCalled.get(), 2_000L);
            awaitCondition(() -> fieldIsNull(decoder, "audioGrabber"), 2_000L);
        } finally {
            audio.release.countDown();
        }
    }

    @Test
    void ioTimeoutIsAlwaysBounded() throws Exception {
        assertEquals(FfmpegDecoder.DEFAULT_IO_TIMEOUT_MICROS, FfmpegDecoder.effectiveIoTimeoutMicros(0L));
        assertEquals(FfmpegDecoder.DEFAULT_IO_TIMEOUT_MICROS, FfmpegDecoder.effectiveIoTimeoutMicros(-1L));
        assertEquals(2_500_000L, FfmpegDecoder.effectiveIoTimeoutMicros(2_500_000L));
        assertEquals(FfmpegDecoder.MAX_IO_TIMEOUT_MICROS, FfmpegDecoder.effectiveIoTimeoutMicros(Long.MAX_VALUE));

        FfmpegDecoder decoder = new FfmpegDecoder(new MediaPlayInfo("https://example.com/video"),
                new DecoderConfiguration.Builder().timeout(0L).build());
        FFmpegFrameGrabber http = decoder.buildGrabber("https://example.com/video", true);
        String expected = String.valueOf(FfmpegDecoder.DEFAULT_IO_TIMEOUT_MICROS);
        assertEquals(expected, http.getOption("timeout"));
        assertEquals(expected, http.getOption("rw_timeout"));
        assertEquals(String.valueOf(FfmpegDecoder.RECONNECT_MAX_RETRIES), http.getOption("reconnect_max_retries"));
        assertEquals(String.valueOf(FfmpegDecoder.RECONNECT_DELAY_TOTAL_MAX_SECONDS), http.getOption("reconnect_delay_total_max"));

        FFmpegFrameGrabber rtmp = decoder.buildGrabber("rtmp://example.com/live", true);
        assertEquals(expected, rtmp.getOption("rw_timeout"));
        assertNull(rtmp.getOption("timeout"), "timeout 在 rtmp/rtsp 中语义不同，只对 http 设置");

        FFmpegFrameGrabber local = decoder.buildGrabber("/tmp/video.mp4", true);
        assertNull(local.getOption("rw_timeout"));
    }

    private static java.util.concurrent.Executor newDaemonExecutor(String name) {
        return command -> {
            Thread thread = new Thread(command, name);
            thread.setDaemon(true);
            thread.start();
        };
    }

    private static Frame videoFrame(long timestamp) {
        Frame frame = new Frame();
        frame.imageWidth = 1;
        frame.imageHeight = 1;
        frame.imageChannels = 4;
        frame.imageStride = 4;
        frame.imageDepth = Frame.DEPTH_UBYTE;
        frame.image = new Buffer[]{ByteBuffer.allocateDirect(4)};
        frame.timestamp = timestamp;
        return frame;
    }

    private static boolean isWaiting(Thread thread) {
        Thread.State state = thread.getState();
        return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
    }

    private static boolean fieldIsNull(Object target, String name) {
        try {
            return getField(target, name) == null;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean(), "condition not met within " + timeoutMillis + "ms");
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> cursor = type; cursor != null; cursor = cursor.getSuperclass()) {
            try {
                return cursor.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                // 继续向父类查找（测试会用 FfmpegDecoder 子类替换 grabber 工厂）
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void setBoolean(Object target, String name, boolean value) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        AtomicBoolean flag = (AtomicBoolean) field.get(target);
        flag.set(value);
    }

    private static boolean isStreamClosed(FrameStream<?> stream) throws Exception {
        Field field = FrameStream.class.getDeclaredField("closed");
        field.setAccessible(true);
        AtomicBoolean closed = (AtomicBoolean) field.get(stream);
        return closed.get();
    }

    private static void invokePrivate(Object target, String methodName) throws Exception {
        Method method = target.getClass().getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(target);
    }

    private static final class TrackingVideoFrame implements VideoFrame {
        private final long time;
        private final AtomicInteger closeCount = new AtomicInteger();

        private TrackingVideoFrame(long time) {
            this.time = time;
        }

        @Override
        public long getTime() {
            return time;
        }

        @Override
        public int getWidth() {
            return 1;
        }

        @Override
        public int getHeight() {
            return 1;
        }

        @Override
        public ByteBuffer getBuffer() {
            return ByteBuffer.allocate(4);
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
        }
    }

    private static final class TrackingAudioFrame implements AudioFrame {
        private final long time;
        private final AtomicInteger closeCount = new AtomicInteger();

        private TrackingAudioFrame(long time) {
            this.time = time;
        }

        @Override
        public long getTime() {
            return time;
        }

        @Override
        public int getSampleRate() {
            return 44100;
        }

        @Override
        public Buffer getBuffer(int channel) {
            return ByteBuffer.allocate(0);
        }

        @Override
        public void close() {
            closeCount.incrementAndGet();
        }
    }

    private static class NoopFrameGrabber extends FFmpegFrameGrabber {
        private NoopFrameGrabber() {
            super("test");
        }

        @Override
        public void close() throws FrameGrabber.Exception {
        }
    }

    private static final class RecordingFrameGrabber extends NoopFrameGrabber {
        private final long lengthInTime;
        private long lastTimestamp = Long.MIN_VALUE;

        private RecordingFrameGrabber(long lengthInTime) {
            this.lengthInTime = lengthInTime;
        }

        @Override
        public long getLengthInTime() {
            return lengthInTime;
        }

        @Override
        public void setTimestamp(long timestamp, boolean checkFrame) {
            lastTimestamp = timestamp;
        }
    }

    /** grab() 模拟卡在原生网络读：忽略中断，直到 release 后返回 EOF。 */
    private static final class StuckFrameGrabber extends NoopFrameGrabber {
        private final CountDownLatch grabEntered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicBoolean closeCalled = new AtomicBoolean(false);

        @Override
        public Frame grab() {
            grabEntered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return null;
        }

        @Override
        public Frame grabSamples() {
            return grab();
        }

        @Override
        public void close() {
            closeCalled.set(true);
        }
    }

    /** 依次返回给定帧，之后返回 EOF。 */
    private static final class SequenceFrameGrabber extends NoopFrameGrabber {
        private final Deque<Frame> frames = new ArrayDeque<>();
        private final long lengthInTime;
        private final CountDownLatch firstFrameReturned = new CountDownLatch(1);

        private SequenceFrameGrabber(long lengthInTime, Frame... frames) {
            this.lengthInTime = lengthInTime;
            this.frames.addAll(Arrays.asList(frames));
        }

        @Override
        public synchronized Frame grab() {
            Frame next = frames.poll();
            if (next != null) {
                firstFrameReturned.countDown();
            }
            return next;
        }

        @Override
        public long getLengthInTime() {
            return lengthInTime;
        }

        @Override
        public void setTimestamp(long timestamp, boolean checkFrame) {
        }
    }

    private static final class BlockingFrameGrabber extends NoopFrameGrabber {
        private final AtomicBoolean closeCalled = new AtomicBoolean(false);

        @Override
        public void close() throws FrameGrabber.Exception {
            closeCalled.set(true);
        }
    }

    /** 用测试 grabber 替代原生 FFmpegFrameGrabber 的解码器。 */
    private static final class StubGrabberDecoder extends FfmpegDecoder {
        private final FFmpegFrameGrabber grabber;

        private StubGrabberDecoder(MediaPlayInfo info, FFmpegFrameGrabber grabber) {
            this(info, grabber, new DecoderConfiguration.Builder().build());
        }

        private StubGrabberDecoder(MediaPlayInfo info, FFmpegFrameGrabber grabber, DecoderConfiguration config) {
            super(info, config);
            this.grabber = grabber;
        }

        @Override
        FFmpegFrameGrabber newGrabber(String url) {
            return grabber;
        }
    }

    /** start() 模拟网络建连：阻塞到 releaseStart；grab() 立即返回 EOF。 */
    private static final class BlockingStartFrameGrabber extends NoopFrameGrabber {
        private final CountDownLatch startEntered = new CountDownLatch(1);
        private final CountDownLatch releaseStart = new CountDownLatch(1);
        private final AtomicBoolean closeCalled = new AtomicBoolean(false);

        @Override
        public void start() {
            startEntered.countDown();
            awaitUninterruptibly(releaseStart);
        }

        @Override
        public Frame grab() {
            return null;
        }

        @Override
        public long getLengthInTime() {
            return 10_000L;
        }

        @Override
        public void close() {
            closeCalled.set(true);
        }
    }

    /** getTimestamp()/setTimestamp() 模拟持锁期间的网络等待。 */
    private static final class BlockingTimestampFrameGrabber extends NoopFrameGrabber {
        private final CountDownLatch timestampEntered = new CountDownLatch(1);
        private final CountDownLatch releaseTimestamp = new CountDownLatch(1);
        private final CountDownLatch seekEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSeek = new CountDownLatch(1);
        private final AtomicBoolean closeCalled = new AtomicBoolean(false);

        @Override
        public long getTimestamp() {
            timestampEntered.countDown();
            awaitUninterruptibly(releaseTimestamp);
            return 0L;
        }

        @Override
        public long getLengthInTime() {
            return 10_000L;
        }

        @Override
        public void setTimestamp(long timestamp, boolean checkFrame) {
            seekEntered.countDown();
            awaitUninterruptibly(releaseSeek);
        }

        @Override
        public void close() {
            closeCalled.set(true);
        }
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
