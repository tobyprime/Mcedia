package top.tobyprime.mcedia_core.client.audio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.api.audio.AudioFrame;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenAlAudioSourceTest {
    private final List<OpenAlAudioSource> created = new ArrayList<>();
    private final List<FakeSoundEngineAdapter> adapters = new ArrayList<>();

    @AfterEach
    void closeCreatedSources() {
        // 以「声音引擎已销毁」的方式关闭，回收 Java 侧资源并清理静态的待关闭集合。
        for (var adapter : adapters) {
            adapter.loaded = false;
        }
        MinecraftSoundEngineAdapter.onAudioContextDestroyed();
        for (var source : created) {
            source.close();
        }
        OpenAlAudioSource.retryPendingCloses();
        created.clear();
        adapters.clear();
    }

    @Test
    void convertsSecondsToMicroseconds() {
        assertEquals(500_000L, OpenAlAudioSource.secondsToMicros(0.5D));
        assertEquals(1_000_000L, OpenAlAudioSource.secondsToMicros(1.0D));
        assertEquals(2_000_000L, OpenAlAudioSource.secondsToMicros(2.0D));
    }

    @Test
    void clampsMaxDistanceToZeroOrAbove() {
        assertEquals(0.0F, OpenAlAudioSource.sanitizeMaxDistance(-5.0F), 0.0F);
        assertEquals(16.0F, OpenAlAudioSource.sanitizeMaxDistance(16.0F), 0.0F);
    }

    @Test
    void resetAudioStateClearsTrackedState() throws Exception {
        var source = new OpenAlAudioSource(new MinecraftSoundEngineAdapter(), () -> null);
        source.sourceId = 42;
        setField(source, "sampleRate", 48_000);
        setField(source, "cachedPlaytime", 123L);
        source.setChannelMode(SpeakerAudioChannelMode.RIGHT);

        invokeNoArg(source, "resetAudioStateInternal");

        assertEquals(0, source.getSourceId());
        assertEquals(-1L, getField(source, "cachedPlaytime"));
        assertEquals(-1, getField(source, "sampleRate"));
    }

    @Test
    void invalidateAudioStateClearsTrackedState() throws Exception {
        var source = new OpenAlAudioSource(new MinecraftSoundEngineAdapter(), () -> null);
        source.sourceId = 17;
        setField(source, "sampleRate", 48_000);
        setField(source, "cachedPlaytime", 321L);
        setField(source, "bufferIds", new int[]{7, 8});

        invokeNoArg(source, "invalidateAudioState");

        assertEquals(0, source.getSourceId());
        assertEquals(-1L, getField(source, "cachedPlaytime"));
        assertEquals(-1, getField(source, "sampleRate"));
        assertNull(getField(source, "bufferIds"));
    }

    @Test
    void uploadQueuesPcmWithoutTouchingSoundThread() {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());

        for (int i = 0; i < OpenAlAudioSource.MAX_PENDING_UPLOADS; i++) {
            assertTrue(source.getRequiredFrame());
            source.upload(new ShortFrame(i * 1_000L, 256));
        }

        assertFalse(source.getRequiredFrame());
        assertEquals(0, adapter.submitted.size(), "upload must not submit work or wait for the sound thread");
    }

    @Test
    void tickCoalescesStateChangesIntoSingleBatch() {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());

        source.upload(new ShortFrame(0L, 128));
        source.tick();
        source.pause();
        source.play();
        source.tick();
        source.clear();

        assertEquals(1, adapter.submitted.size());
    }

    @Test
    void batchCanBeResubmittedAfterSoundEngineDropsQueuedTasks() {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());

        source.tick();
        assertEquals(1, adapter.submitted.size());

        // SoundEngine.stopAll() -> SoundEngineExecutor.shutDown() 丢弃了排队的批次
        MinecraftSoundEngineAdapter.onPendingTasksDropped();
        source.tick();

        assertEquals(2, adapter.submitted.size());
    }

    @Test
    void clearDiscardsPendingUploadsAndResetsCachedState() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);
        setField(source, "cachedPlaytime", 5_000L);
        setField(source, "cachedEnded", true);

        for (int i = 0; i < OpenAlAudioSource.MAX_PENDING_UPLOADS; i++) {
            source.upload(new ShortFrame(i, 64));
        }
        assertFalse(source.getRequiredFrame());

        source.clear();

        assertTrue(source.getRequiredFrame());
        assertEquals(-1L, source.getPlaytime());
        assertFalse(source.isEnded());
        assertEquals(OpenAlAudioSource.MAX_PENDING_UPLOADS, pool.pool.retainedCount(),
                "discarded PCM buffers must be returned to the pool for reuse");
    }

    @Test
    void closeWithoutSoundEngineReleasesNativeBuffers() {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);
        source.upload(new ShortFrame(0L, 64));
        source.upload(new ShortFrame(1L, 64));

        adapter.loaded = false;
        source.close();

        assertTrue(pool.pool.isClosed());
        assertEquals(pool.allocated, pool.freed);
        assertFalse(source.getRequiredFrame());
    }

    @Test
    void closeIsRetriedAfterSoundEngineDropsQueuedTasks() {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);

        source.close();
        assertEquals(1, adapter.submitted.size());

        OpenAlAudioSource.retryPendingCloses();
        assertEquals(1, adapter.submitted.size(), "close task is still queued, no duplicate submission");

        MinecraftSoundEngineAdapter.onPendingTasksDropped();
        OpenAlAudioSource.retryPendingCloses();
        assertEquals(2, adapter.submitted.size(), "dropped close task must be resubmitted to avoid leaking AL sources");

        // SoundEngine.destroy()：OpenAL 上下文已销毁，重试时只回收 Java 侧资源
        adapter.loaded = false;
        MinecraftSoundEngineAdapter.onAudioContextDestroyed();
        OpenAlAudioSource.retryPendingCloses();
        assertTrue(pool.pool.isClosed());
    }

    @Test
    void closeFallbackDoesNotDestroyStateWhileAudioWorkIsInFlight() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);
        source.upload(new ShortFrame(0L, 64));

        // 模拟声音线程正在执行批次（持有工作锁）
        var lock = (ReentrantLock) getField(source, "audioWorkLock");
        var locked = new CountDownLatch(1);
        var unlock = new CountDownLatch(1);
        var audioThread = new Thread(() -> {
            lock.lock();
            try {
                locked.countDown();
                unlock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        audioThread.start();
        assertTrue(locked.await(5, TimeUnit.SECONDS));

        adapter.loaded = false;
        source.close();
        assertFalse(pool.pool.isClosed(), "fallback close must not free resources still in use by the sound thread");
        assertTrue(pool.allocated > pool.freed);

        unlock.countDown();
        audioThread.join(5_000L);
        OpenAlAudioSource.retryPendingCloses();

        assertTrue(pool.pool.isClosed());
        assertEquals(pool.allocated, pool.freed);
    }

    @Test
    void closedSourceIsUnregisteredAndQueuedBatchIsSkipped() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());
        source.tick();
        var queuedBatch = adapter.submitted.getFirst();
        source.sourceId = 42;
        activeSources().put(42, source);

        adapter.loaded = false;
        source.close();
        assertFalse(OpenAlAudioSource.getActiveSources().contains(source));

        // 关闭后才执行的批次不得调用 OpenAL，也不得重新注册源
        queuedBatch.run();
        assertEquals(0, source.getSourceId());
        assertFalse(OpenAlAudioSource.getActiveSources().contains(source));
    }

    @Test
    void audioContextDestroyedReleasesSourcesWhoseCloseTaskWasDropped() {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);
        source.upload(new ShortFrame(0L, 64));
        source.upload(new ShortFrame(1L, 64));

        source.close();
        assertEquals(1, adapter.submitted.size());
        assertFalse(pool.pool.isClosed());
        var droppedCloseTask = adapter.submitted.getFirst();

        // SoundEngine.destroy()：stopAll() 丢弃了关闭任务，退出游戏时不会再有声音 tick 重试
        adapter.loaded = false;
        MinecraftSoundEngineAdapter.onAudioContextDestroyed();
        OpenAlAudioSource.onAudioContextDestroyed();

        assertTrue(pool.pool.isClosed());
        assertEquals(pool.allocated, pool.freed);

        // 过期的关闭任务若仍被执行，必须是空操作
        droppedCloseTask.run();
        assertEquals(pool.allocated, pool.freed);
    }

    @Test
    void audioContextDestroyedReturnsPendingPcmOfLiveSourcesToPool() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var pool = new CountingPool();
        var source = newSource(adapter, pool);
        source.upload(new ShortFrame(0L, 64));
        source.upload(new ShortFrame(1L, 64));
        source.sourceId = 7;
        activeSources().put(7, source);

        OpenAlAudioSource.onAudioContextDestroyed();

        assertFalse(OpenAlAudioSource.getActiveSources().contains(source));
        assertEquals(2, pool.pool.retainedCount(), "stale PCM must go back to the pool");
        assertTrue(source.getRequiredFrame());
    }

    @Test
    void closedSourceIsNeverReportedAsEnded() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());
        setField(source, "cachedEnded", true);
        assertTrue(source.isEnded());

        source.close();

        assertFalse(source.isEnded());
    }

    @Test
    void sanitizesParametersBeforeTheyReachOpenAl() {
        assertEquals(0.0F, OpenAlAudioSource.sanitizeVolume(Float.NaN), 0.0F);
        assertEquals(OpenAlAudioSource.MAX_VOLUME, OpenAlAudioSource.sanitizeVolume(Float.POSITIVE_INFINITY), 0.0F);
        assertEquals(0.0F, OpenAlAudioSource.sanitizeVolume(-1.0F), 0.0F);
        assertEquals(1.5F, OpenAlAudioSource.sanitizeVolume(1.5F), 0.0F);

        assertEquals(0.0F, OpenAlAudioSource.sanitizeGain(Float.NaN), 0.0F);
        assertEquals(0.0F, OpenAlAudioSource.sanitizeGain(-0.5F), 0.0F);
        assertEquals(Float.MAX_VALUE, OpenAlAudioSource.sanitizeGain(Float.POSITIVE_INFINITY), 0.0F);
        assertEquals(0.5F, OpenAlAudioSource.sanitizeGain(0.5F), 0.0F);

        assertEquals(1.0F, OpenAlAudioSource.sanitizePitch(Double.NaN), 0.0F);
        assertEquals(1.0F, OpenAlAudioSource.sanitizePitch(0.0D), 0.0F);
        assertEquals(1.0F, OpenAlAudioSource.sanitizePitch(-2.0D), 0.0F);
        assertEquals(1.0F, OpenAlAudioSource.sanitizePitch(Double.POSITIVE_INFINITY), 0.0F);
        assertEquals(OpenAlAudioSource.MIN_PITCH, OpenAlAudioSource.sanitizePitch(1e-9D), 0.0F);
        assertEquals(OpenAlAudioSource.MAX_PITCH, OpenAlAudioSource.sanitizePitch(1_000.0D), 0.0F);
        assertEquals(1.5F, OpenAlAudioSource.sanitizePitch(1.5D), 0.0F);

        assertEquals(16.0F, OpenAlAudioSource.sanitizeMaxDistance(Float.NaN), 0.0F);
        assertEquals(Float.MAX_VALUE, OpenAlAudioSource.sanitizeMaxDistance(Float.POSITIVE_INFINITY), 0.0F);
    }

    @Test
    void setVolumeRejectsNaN() {
        var source = newSource(new FakeSoundEngineAdapter(), new CountingPool());
        source.setVolume(Float.NaN);
        assertEquals(0.0F, source.getVolume(), 0.0F);
    }

    @Test
    void getPlaytimeExtrapolatesCachedValueWithinBound() throws Exception {
        var adapter = new FakeSoundEngineAdapter();
        var source = newSource(adapter, new CountingPool());
        setField(source, "cachedPlaytime", 1_000_000L);
        setField(source, "cachedAlPlaying", true);
        setField(source, "cachedPitch", 1.0D);
        setField(source, "cachedPlaytimeNanos", System.nanoTime() - TimeUnit.SECONDS.toNanos(1));

        assertEquals(1_000_000L + OpenAlAudioSource.MAX_PLAYTIME_EXTRAPOLATION_US, source.getPlaytime());

        source.pause();
        assertEquals(1_000_000L, source.getPlaytime());
    }

    @Test
    void extrapolatePlaytimeHandlesEdgeCases() {
        assertEquals(-1L, OpenAlAudioSource.extrapolatePlaytime(-1L, 1_000_000L, 1.0D));
        assertEquals(1_020L, OpenAlAudioSource.extrapolatePlaytime(1_000L, 20_000L, 1.0D));
        assertEquals(1_040L, OpenAlAudioSource.extrapolatePlaytime(1_000L, 20_000L, 2.0D));
        assertEquals(1_000L, OpenAlAudioSource.extrapolatePlaytime(1_000L, -5_000L, 1.0D));
        assertEquals(1_000L, OpenAlAudioSource.extrapolatePlaytime(1_000L, 20_000L, Double.NaN));
    }

    @Test
    void writesPcm16FromSupportedSampleFormats() {
        assertPcm(ShortBuffer.wrap(new short[]{1, -2, Short.MAX_VALUE}), 1, -2, Short.MAX_VALUE);
        assertPcm(ByteBuffer.wrap(new byte[]{1, -1}), 256, -256);
        assertPcm(IntBuffer.wrap(new int[]{0x7FFF_0000, -0x0001_0000}), Short.MAX_VALUE, -1);
        assertPcm(FloatBuffer.wrap(new float[]{0.0F, 1.0F, -2.0F}), 0, 32767, -32767);
    }

    @Test
    void pcmConversionDoesNotConsumeSourceBuffer() {
        var input = ShortBuffer.wrap(new short[]{5, 6, 7});
        var output = ByteBuffer.allocate(6);

        OpenAlAudioSource.writePcm16Mono(input, output);

        assertEquals(0, input.position());
        assertEquals(6, output.position());
    }

    @Test
    void rejectsUnsupportedSampleFormat() {
        var output = ByteBuffer.allocate(8);
        assertThrows(IllegalArgumentException.class,
                () -> OpenAlAudioSource.writePcm16Mono(java.nio.LongBuffer.wrap(new long[]{1L}), output));
    }

    private OpenAlAudioSource newSource(FakeSoundEngineAdapter adapter, CountingPool pool) {
        var source = new OpenAlAudioSource(adapter, () -> null, pool.pool);
        created.add(source);
        adapters.add(adapter);
        return source;
    }

    private static void assertPcm(Buffer input, int... expected) {
        var output = ByteBuffer.allocate(expected.length * 2).order(ByteOrder.nativeOrder());
        OpenAlAudioSource.writePcm16Mono(input, output);
        output.flip();
        for (int value : expected) {
            assertEquals((short) value, output.getShort());
        }
        assertFalse(output.hasRemaining());
    }

    private static final class FakeSoundEngineAdapter extends MinecraftSoundEngineAdapter {
        final List<Runnable> submitted = new ArrayList<>();
        volatile boolean loaded = true;

        @Override
        public boolean isLoaded() {
            return loaded;
        }

        @Override
        public boolean executeOnAudioThread(Runnable action) {
            if (!loaded) {
                return false;
            }
            // 不执行：真正的批次会调用 OpenAL，这里只验证提交行为。
            submitted.add(action);
            return true;
        }

        @Override
        public float getMasterVolume() {
            return 1.0F;
        }
    }

    private static final class CountingPool {
        int allocated;
        int freed;
        final PcmBufferPool pool = new PcmBufferPool(bytes -> {
            allocated++;
            return ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder());
        }, buffer -> freed++, OpenAlAudioSource.MAX_PENDING_UPLOADS + 2);
    }

    private static final class ShortFrame implements AudioFrame {
        private final long time;
        private final int samples;

        ShortFrame(long time, int samples) {
            this.time = time;
            this.samples = samples;
        }

        @Override
        public long getTime() {
            return time;
        }

        @Override
        public int getSampleRate() {
            return 48_000;
        }

        @Override
        public Buffer getBuffer(int channel) {
            return ShortBuffer.allocate(samples);
        }

        @Override
        public void close() {
        }
    }

    private static void setField(OpenAlAudioSource source, String fieldName, Object value) throws Exception {
        var field = OpenAlAudioSource.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(source, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, OpenAlAudioSource> activeSources() throws Exception {
        var field = OpenAlAudioSource.class.getDeclaredField("ACTIVE_SOURCES");
        field.setAccessible(true);
        return (Map<Integer, OpenAlAudioSource>) field.get(null);
    }

    private static Object getField(OpenAlAudioSource source, String fieldName) throws Exception {
        var field = OpenAlAudioSource.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(source);
    }

    private static void invokeNoArg(OpenAlAudioSource source, String methodName) throws Exception {
        var method = OpenAlAudioSource.class.getDeclaredMethod(methodName);
        method.setAccessible(true);
        method.invoke(source);
    }
}
