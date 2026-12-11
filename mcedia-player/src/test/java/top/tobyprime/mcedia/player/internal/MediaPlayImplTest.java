package top.tobyprime.mcedia.player.internal;

import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.decoder.Decoder;
import top.tobyprime.mcedia.api.media.Media;
import top.tobyprime.mcedia.api.media.MediaInfo;
import top.tobyprime.mcedia.api.media.MediaPlayInfo;
import top.tobyprime.mcedia.api.stream.FrameStream;
import top.tobyprime.mcedia.api.video.VideoFrame;
import top.tobyprime.mcedia.player.internal.processors.AudioProcessor;
import top.tobyprime.mcedia.player.internal.processors.VideoProcessor;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaPlayImplTest {
    @Test
    void getEstimatedTimeReturnsPlayClockTime() {
        var media = new TestMedia();
        var player = new MediaPlayImpl(media, new AudioProcessor(), new VideoProcessor());

        player.seek(1_250_000L);

        assertEquals(1_250_000L, player.getEstimatedTime());
    }

    @Test
    void isEndedUsesActualPlaybackTimeInsteadOfEstimatedTime() throws Exception {
        var audioProcessor = new StubAudioProcessor();
        var player = new MediaPlayImpl(new TestMedia(), audioProcessor, new VideoProcessor());
        player.decoder = new StubDecoder();
        setLong(player, "duration", 1_000_000L);
        player.seek(900_000L);
        player.setSpeed(2.0D);
        audioProcessor.playtime = 950_000L;
        audioProcessor.ended = true;

        assertFalse(player.isEnded());
    }

    @Test
    void suspendMarksPlayAsNotEnded() {
        var player = new MediaPlayImpl(new TestMedia(), new AudioProcessor(), new VideoProcessor());
        player.decoder = new StubDecoder();

        player.suspendDecoder();

        assertTrue(player.isDecoderSuspended());
        assertFalse(player.isEnded());
    }

    @Test
    void openRetriesUntilThirdAttemptSucceeds() {
        var player = new RetryableMediaPlayImpl(
                new TestMedia(),
                new AudioProcessor(),
                new VideoProcessor(),
                new FlakyDecoder(),
                new FlakyDecoder(),
                new StubDecoder()
        );

        player.open(new top.tobyprime.mcedia.api.config.DecoderConfiguration.Builder().build());

        assertEquals(3, player.createCount);
        assertFalse(player.isDecoderSuspended());
    }

    @Test
    void openThrowsLastFailureAfterThreeAttempts() {
        var first = new FlakyDecoder();
        var second = new FlakyDecoder();
        var third = new FlakyDecoder();
        var player = new RetryableMediaPlayImpl(
                new TestMedia(),
                new AudioProcessor(),
                new VideoProcessor(),
                first,
                second,
                third
        );

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> player.open(new top.tobyprime.mcedia.api.config.DecoderConfiguration.Builder().build()));

        assertEquals("open failed", error.getMessage());
        assertEquals(3, player.createCount);
        assertTrue(first.closed);
        assertTrue(second.closed);
        assertTrue(third.closed);
    }

    @Test
    void closeDuringBlockedOpenClosesInFlightDecoderAndCancelsOpen() throws Exception {
        var blocking = new BlockingOpenDecoder(true);
        var player = new RetryableMediaPlayImpl(new TestMedia(), new AudioProcessor(), new VideoProcessor(), blocking, new StubDecoder());
        var opening = CompletableFuture.runAsync(() -> player.open(config()), daemonExecutor("test-open"));
        assertTrue(blocking.openEntered.await(1, TimeUnit.SECONDS));

        player.close();

        var error = assertThrows(ExecutionException.class, () -> opening.get(2, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        assertTrue(blocking.closeCount.get() >= 1, "close() 应直接关闭打开中的解码器以中止阻塞的打开");
        assertNull(player.decoder);
        assertEquals(1, player.createCount, "被关闭中止的打开不应重试");
    }

    @Test
    void openFinishingAfterCloseDoesNotInstallOrphanedDecoder() throws Exception {
        var blocking = new BlockingOpenDecoder(false);
        var player = new RetryableMediaPlayImpl(new TestMedia(), new AudioProcessor(), new VideoProcessor(), blocking);
        var opening = CompletableFuture.runAsync(() -> player.open(config()), daemonExecutor("test-open"));
        assertTrue(blocking.openEntered.await(1, TimeUnit.SECONDS));

        player.close();
        blocking.releaseOpen.countDown();

        var error = assertThrows(ExecutionException.class, () -> opening.get(2, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        assertNull(player.decoder, "close() 之后完成的打开不能安装解码器");
        assertTrue(blocking.closeCount.get() >= 1);
    }

    @Test
    void olderSlowOpenDoesNotOverwriteNewerOpen() throws Exception {
        var slow = new BlockingOpenDecoder(false);
        var fast = new StubDecoder();
        var player = new RetryableMediaPlayImpl(new TestMedia(), new AudioProcessor(), new VideoProcessor(), slow, fast);
        var opening = CompletableFuture.runAsync(() -> player.open(config()), daemonExecutor("test-open"));
        assertTrue(slow.openEntered.await(1, TimeUnit.SECONDS));

        player.open(config());
        assertSame(fast, player.decoder);
        assertTrue(slow.closeCount.get() >= 1, "新的打开应关闭仍在打开中的旧解码器");

        slow.releaseOpen.countDown();
        var error = assertThrows(ExecutionException.class, () -> opening.get(2, TimeUnit.SECONDS));
        assertInstanceOf(CancellationException.class, error.getCause());
        assertSame(fast, player.decoder, "较早的慢打开不能覆盖较新的流");
        assertFalse(fast.closed);
    }

    private static top.tobyprime.mcedia.api.config.DecoderConfiguration config() {
        return new top.tobyprime.mcedia.api.config.DecoderConfiguration.Builder().build();
    }

    private static Executor daemonExecutor(String name) {
        return command -> {
            Thread thread = new Thread(command, name);
            thread.setDaemon(true);
            thread.start();
        };
    }

    private static void setLong(Object target, String fieldName, long value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.setLong(target, value);
    }

    private static final class StubAudioProcessor extends AudioProcessor {
        private long playtime = -1L;
        private boolean ended;

        @Override
        public long getPlaytime() {
            return playtime;
        }

        @Override
        public boolean isEnded() {
            return ended;
        }
    }

    private static final class RetryableMediaPlayImpl extends MediaPlayImpl {
        private final ArrayDeque<Decoder> decoders = new ArrayDeque<>();
        private int createCount;

        private RetryableMediaPlayImpl(Media media, AudioProcessor audioProcessor, VideoProcessor videoProcessor, Decoder... decoders) {
            super(media, audioProcessor, videoProcessor);
            for (var decoder : decoders) {
                this.decoders.addLast(decoder);
            }
        }

        @Override
        protected synchronized Decoder createDecoder(top.tobyprime.mcedia.api.config.DecoderConfiguration decoderConfiguration) {
            createCount++;
            Decoder decoder = decoders.pollFirst();
            if (decoder == null) {
                throw new IllegalStateException("missing decoder for test");
            }
            return decoder;
        }
    }

    private static class StubDecoder implements Decoder {
        private final FrameStream<VideoFrame> videoStream = new FrameStream<>(1);
        private final FrameStream<AudioFrame> audioStream = new FrameStream<>(1);
        volatile boolean closed;

        @Override
        public void open() {
        }

        @Override
        public void close() {
            closed = true;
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
            return true;
        }

        @Override
        public boolean isEnded() {
            return true;
        }

        @Override
        public long getDuration() {
            return 1_000_000L;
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

    /** open() 模拟阻塞在网络上；failOpenWhenClosed 时 close() 会让进行中的 open() 失败（同 FfmpegDecoder）。 */
    private static final class BlockingOpenDecoder extends StubDecoder {
        private final CountDownLatch openEntered = new CountDownLatch(1);
        private final CountDownLatch releaseOpen = new CountDownLatch(1);
        private final AtomicInteger closeCount = new AtomicInteger();
        private final boolean failOpenWhenClosed;
        private volatile boolean closedDuringOpen;

        private BlockingOpenDecoder(boolean failOpenWhenClosed) {
            this.failOpenWhenClosed = failOpenWhenClosed;
        }

        @Override
        public void open() {
            openEntered.countDown();
            try {
                releaseOpen.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (failOpenWhenClosed && closedDuringOpen) {
                throw new IllegalStateException("closed during open");
            }
        }

        @Override
        public void close() {
            closedDuringOpen = true;
            closeCount.incrementAndGet();
            super.close();
            if (failOpenWhenClosed) {
                releaseOpen.countDown();
            }
        }
    }

    private static final class FlakyDecoder extends StubDecoder {
        @Override
        public void open() {
            throw new RuntimeException("open failed");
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
