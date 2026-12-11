package top.tobyprime.mcedia.player.internal.processors;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.audio.AudioSource;
import top.tobyprime.mcedia.api.stream.FrameStream;

import java.lang.reflect.Field;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AudioProcessorTest {

    @Test
    void tickClosesFrameWhenUploadThrows() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        TrackingAudioFrame frame = new TrackingAudioFrame();
        stream.put(frame);

        processor.bindStream(stream);
        processor.bindAudioSources(new ThrowingAudioSource());

        assertThrows(RuntimeException.class, () -> processor.tick(0));

        assertEquals(1, frame.closeCount.get());
        assertEquals(0, stream.size());
    }

    @Test
    void tickClosesFrameAfterUploadingToAllSources() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        TrackingAudioFrame frame = new TrackingAudioFrame();
        CountingAudioSource sourceA = new CountingAudioSource();
        CountingAudioSource sourceB = new CountingAudioSource();
        stream.put(frame);

        processor.bindStream(stream);
        processor.bindAudioSources(sourceA);
        processor.bindAudioSources(sourceB);

        processor.tick(0);

        assertEquals(1, sourceA.uploadCount.get());
        assertEquals(1, sourceB.uploadCount.get());
        assertEquals(1, frame.closeCount.get());
        assertEquals(0, stream.size());
    }

    @Test
    void getPlaytimeReturnsCachedValueWithoutTouchingAudioSources() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        processor.bindStream(stream);
        processor.bindAudioSources(new ThrowingPlaytimeAudioSource());
        setLong(processor, "playtime", 123_000L);

        assertEquals(123_000L, processor.getPlaytime());
    }

    @Test
    void tickDoesNotConsumeFramesWhilePaused() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        TrackingAudioFrame frame = new TrackingAudioFrame();
        CountingAudioSource source = new CountingAudioSource();
        stream.put(frame);

        processor.bindStream(stream);
        processor.bindAudioSources(source);
        processor.pause();

        processor.tick(0);

        assertEquals(0, source.uploadCount.get());
        assertEquals(0, frame.closeCount.get());
        assertEquals(1, stream.size());
        // pause is called once by processor.pause() and once inside tick()
        assertEquals(2, source.pauseCount.get());
    }

    @Test
    void tickFlushesSourcesAfterUploadingFramesOfThisTick() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        stream.put(new TrackingAudioFrame());
        stream.put(new TrackingAudioFrame());
        RecordingAudioSource source = new RecordingAudioSource();

        processor.bindStream(stream);
        processor.bindAudioSources(source);
        source.events.clear();

        processor.tick(0);

        // 声源在 tick() 中把状态更新与本 tick 上传的采样合并为一次批次，因此必须最后调用，再读取缓存状态。
        assertEquals(List.of("play", "upload", "upload", "tick", "isEnded", "getPlaytime"), source.events);
    }

    @Test
    void tickWithoutSourcesOnlyDrainsExpiredFrames() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        FrameStream<AudioFrame> stream = new FrameStream<>(4);
        TrackingAudioFrame expired = new TrackingAudioFrame(0);
        TrackingAudioFrame future = new TrackingAudioFrame(5_000_000L);
        stream.put(expired);
        stream.put(future);

        processor.bindStream(stream);
        processor.tick(1_000L);

        assertEquals(1, expired.closeCount.get());
        assertEquals(0, future.closeCount.get());
        assertEquals(1, stream.size());
        assertEquals(-1L, processor.getPlaytime());
    }

    @Test
    void pauseAndSetSpeedWriteStateOnlyWhileHoldingLock() throws Exception {
        AudioProcessor processor = new AudioProcessor(Runnable::run);
        ReentrantLock lock = (ReentrantLock) getField(processor, "lock");
        Thread pauser = new Thread(processor::pause);
        Thread speeder = new Thread(() -> processor.setSpeed(2.0));

        lock.lock();
        try {
            pauser.start();
            speeder.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (lock.getQueueLength() < 2 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(2, lock.getQueueLength());
            // 两个线程都在等锁：状态写入必须发生在拿到锁之后
            assertFalse(processor.paused);
            assertEquals(1.0, (double) getField(processor, "speed"));
        } finally {
            lock.unlock();
        }

        pauser.join(5_000L);
        speeder.join(5_000L);
        assertTrue(processor.paused);
        assertEquals(2.0, (double) getField(processor, "speed"));
    }

    private static final class TrackingAudioFrame implements AudioFrame {
        private final AtomicInteger closeCount = new AtomicInteger();
        private final long time;

        TrackingAudioFrame() {
            this(0);
        }

        TrackingAudioFrame(long time) {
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

    private static class CountingAudioSource implements AudioSource {
        private final AtomicInteger uploadCount = new AtomicInteger();
        private final AtomicInteger pauseCount = new AtomicInteger();

        @Override
        public void tick() {
        }

        @Override
        public void upload(@NotNull AudioFrame frame) {
            uploadCount.incrementAndGet();
        }

        @Override
        public boolean getRequiredFrame() {
            return true;
        }

        @Override
        public long getPlaytime() {
            return 0;
        }

        @Override
        public void pause() {
            pauseCount.incrementAndGet();
        }

        @Override
        public void play() {
        }

        @Override
        public void setSpeed(double speed) {
        }

        @Override
        public void clear() {
        }

        @Override
        public boolean isEnded() {
            return false;
        }

        @Override
        public void setVolume(float gain) {
        }

        @Override
        public float getVolume() {
            return 1.0F;
        }
    }

    private static final class RecordingAudioSource extends CountingAudioSource {
        private final List<String> events = new ArrayList<>();
        private int uploads;

        @Override
        public void tick() {
            events.add("tick");
        }

        @Override
        public void upload(@NotNull AudioFrame frame) {
            uploads++;
            events.add("upload");
        }

        @Override
        public boolean getRequiredFrame() {
            return uploads < 4;
        }

        @Override
        public void play() {
            events.add("play");
        }

        @Override
        public boolean isEnded() {
            events.add("isEnded");
            return false;
        }

        @Override
        public long getPlaytime() {
            events.add("getPlaytime");
            return 0;
        }
    }

    private static final class ThrowingAudioSource extends CountingAudioSource {
        @Override
        public void upload(@NotNull AudioFrame frame) {
            throw new RuntimeException("upload failed");
        }
    }

    private static final class ThrowingPlaytimeAudioSource extends CountingAudioSource {
        @Override
        public long getPlaytime() {
            throw new RuntimeException("getPlaytime should not be called");
        }
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setLong(Object target, String name, long value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.setLong(target, value);
    }
}
