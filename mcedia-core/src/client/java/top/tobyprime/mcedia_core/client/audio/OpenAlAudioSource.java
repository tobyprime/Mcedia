package top.tobyprime.mcedia_core.client.audio;

import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jspecify.annotations.Nullable;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.AL11;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.audio.AudioSource;
import top.tobyprime.mcedia.player.config.Configs;

import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 基于 OpenAL 的流式声源。
 * <p>
 * 线程模型：所有 OpenAL 调用只在 Minecraft 声音线程上执行。调用方线程（主线程 / 加载线程）只写入请求状态、
 * 把转换好的 PCM 放进待上传队列，并在 {@link #tick()} 时提交一次合并的异步批次；
 * 播放时间、结束状态等查询都读取批次发布的缓存，绝不同步等待声音线程。
 * <p>
 * 关闭策略：{@link #close()} 之后不再提交批次，已排队的批次在执行时发现已关闭会直接返回而不调用 OpenAL；
 * 关闭后唯一的 OpenAL 调用是声音线程上的关闭任务（停止并删除源与缓冲）。声音线程不可用时由调用线程兜底，
 * 兜底路径只回收 Java 侧资源、绝不调用 OpenAL，并且必须先拿到 {@link #audioWorkLock}——
 * 拿不到说明声音线程仍在使用 AL 状态/PCM，留到下次 {@link #retryPendingCloses()} 再试。
 */
public final class OpenAlAudioSource implements AudioSource, AutoCloseable {

    private enum AlErrorHandling {
        LOG_ONLY,
        INVALIDATE_AUDIO_STATE
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(OpenAlAudioSource.class);
    private static final int BUFFER_COUNT = 4;
    /** 等待声音线程消费的 PCM 帧上限；与 AL 队列一起保证一次 tick 间隔内不会断流。 */
    static final int MAX_PENDING_UPLOADS = BUFFER_COUNT;
    private static final int PENDING_UPLOAD_HARD_LIMIT = MAX_PENDING_UPLOADS * 2;
    private static final float DEFAULT_MAX_DISTANCE = 16.0F;
    static final float MAX_VOLUME = 4.0F;
    /** OpenAL 只接受有限正数音调；超出此范围的速度在提交前被钳制。 */
    static final float MIN_PITCH = 0.01F;
    static final float MAX_PITCH = 16.0F;
    private static final double MICROS_PER_SECOND = 1_000_000.0D;
    /** 主线程读取缓存播放时间时允许外推的最大时长，避免声音线程卡顿时时钟跑飞。 */
    static final long MAX_PLAYTIME_EXTRAPOLATION_US = 100_000L;

    private static final ConcurrentHashMap<Integer, OpenAlAudioSource> ACTIVE_SOURCES = new ConcurrentHashMap<>();
    /** 已关闭但 AL 资源尚未在声音线程上释放的声源（关闭任务可能被 stopAll 丢弃，需要重试）。 */
    private static final Set<OpenAlAudioSource> PENDING_CLOSE = ConcurrentHashMap.newKeySet();

    /** 使用普通类而非 record：队列删除依赖对象身份，ByteBuffer 的 equals 会比较内容。 */
    private static final class PendingUpload {
        final ByteBuffer data;
        final int sampleRate;
        final long time;
        final long generation;

        PendingUpload(ByteBuffer data, int sampleRate, long time, long generation) {
            this.data = data;
            this.sampleRate = sampleRate;
            this.time = time;
            this.generation = generation;
        }
    }

    private final MinecraftSoundEngineAdapter soundEngineAdapter;
    private final Supplier<Vec3> positionSupplier;
    private final PcmBufferPool bufferPool;
    private final CoalescedAudioTask batchTask = new CoalescedAudioTask();
    private final CoalescedAudioTask closeTask = new CoalescedAudioTask();
    private final Object stateLock = new Object();
    /**
     * 串行化本源的声音线程工作（批次、关闭任务）与非声音线程上的兜底关闭，
     * 保证 AL 状态与正在上传的 PCM 不会被另一线程中途销毁。
     */
    private final ReentrantLock audioWorkLock = new ReentrantLock();

    // ---- 仅声音线程访问的 AL 状态 ----
    private final Queue<Integer> availableBuffers = new ArrayBlockingQueue<>(BUFFER_COUNT);
    private final Map<Integer, Long> bufferTimestamp = new ConcurrentHashMap<>();
    volatile int sourceId; // package-private for compat access
    private volatile int[] bufferIds;
    private volatile int sampleRate = -1;
    private volatile long lastFrameTimestamp = -1L;
    private long appliedClearGeneration;
    private long alContextEpoch;

    // ---- 调用方写入的请求状态 ----
    private final ConcurrentLinkedQueue<PendingUpload> pendingUploads = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingUploadCount = new AtomicInteger();
    private volatile boolean playing = true;
    private volatile boolean closed;
    /** 关闭已最终完成：AL 对象已删除（或随上下文失效）、Java 资源已回收；之后重复的关闭任务直接跳过。 */
    private volatile boolean released;
    private volatile double speed = 1.0;
    private volatile float volume = 1.0F;
    private volatile float masterVolume = 1.0F;
    private volatile float maxDistance = DEFAULT_MAX_DISTANCE;
    private volatile SpeakerAudioChannelMode channelMode = SpeakerAudioChannelMode.MIX;
    private volatile boolean relative;
    private volatile @Nullable Vec3 lastPosition;
    private volatile long clearGeneration;

    // ---- 声音线程发布、调用方无锁读取的缓存 ----
    private volatile long cachedPlaytime = -1L;
    private volatile long cachedPlaytimeNanos;
    private volatile double cachedPitch = 1.0D;
    private volatile boolean cachedAlPlaying;
    private volatile boolean cachedEnded;

    public OpenAlAudioSource(MinecraftSoundEngineAdapter soundEngineAdapter, Supplier<Vec3> positionSupplier) {
        this(soundEngineAdapter, positionSupplier,
                new PcmBufferPool(OpenAlAudioSource::allocateNative, OpenAlAudioSource::freeNative, MAX_PENDING_UPLOADS + 2));
    }

    OpenAlAudioSource(MinecraftSoundEngineAdapter soundEngineAdapter, Supplier<Vec3> positionSupplier, PcmBufferPool bufferPool) {
        this.soundEngineAdapter = soundEngineAdapter;
        this.positionSupplier = positionSupplier;
        this.bufferPool = bufferPool;
    }

    /**
     * 采集本 tick 的位置与音量，并把本 tick 的全部 OpenAL 工作（状态更新、采样上传、播放时间读取）
     * 合并为一次异步批次提交到声音线程。
     */
    @Override
    public void tick() {
        if (closed) {
            return;
        }

        var position = positionSupplier.get();
        if (position != null) {
            lastPosition = position;
        }
        masterVolume = soundEngineAdapter.getMasterVolume();
        scheduleBatch();
    }

    /**
     * 在调用线程把帧转换成 16 位单声道 PCM 并放入待上传队列，帧可以在返回后立即关闭。
     * 实际的 {@code alBufferData} 在下一次 {@link #tick()} 提交的批次中执行。
     */
    @Override
    public void upload(@NotNull AudioFrame frame) {
        if (closed || !soundEngineAdapter.isLoaded()) {
            // 没有声音引擎时丢弃帧，保持旧行为：音频流仍被消费，播放不会卡住。
            return;
        }
        if (pendingUploadCount.get() >= PENDING_UPLOAD_HARD_LIMIT) {
            return;
        }

        var mono = frame.getBuffer(channelMode.frameChannel());
        int samples = mono.remaining();
        if (samples <= 0) {
            return;
        }

        var pcm = bufferPool.acquire(samples * 2);
        if (pcm == null) {
            return;
        }
        try {
            writePcm16Mono(mono, pcm);
            pcm.flip();
        } catch (RuntimeException e) {
            bufferPool.release(pcm);
            throw e;
        }

        pendingUploads.add(new PendingUpload(pcm, frame.getSampleRate(), frame.getTime(), clearGeneration));
        pendingUploadCount.incrementAndGet();
        if (closed) {
            // 与 close() 并发时由本线程回收刚入队的缓冲，避免泄漏。
            discardPendingUploads();
        }
    }

    @Override
    public boolean getRequiredFrame() {
        if (closed) {
            return false;
        }
        if (!soundEngineAdapter.isLoaded()) {
            return true;
        }
        return pendingUploadCount.get() < MAX_PENDING_UPLOADS;
    }

    @Override
    public long getPlaytime() {
        long base = cachedPlaytime;
        if (base < 0L || !playing || !cachedAlPlaying) {
            return base;
        }
        return extrapolatePlaytime(base, System.nanoTime() - cachedPlaytimeNanos, cachedPitch);
    }

    @Override
    public void pause() {
        if (closed || !playing) {
            return;
        }
        playing = false;
        scheduleBatch();
    }

    @Override
    public void play() {
        if (closed || playing) {
            return;
        }
        playing = true;
        scheduleBatch();
    }

    @Override
    public void setSpeed(double speed) {
        this.speed = speed;
    }

    @Override
    public void setVolume(float gain) {
        this.volume = sanitizeVolume(gain);
    }

    @Override
    public float getVolume() {
        return this.volume;
    }

    public int getSourceId() {
        return sourceId;
    }

    public Vec3 getPos() {
        return positionSupplier.get();
    }

    /**
     * 最近一次 {@link #tick()} 在调用线程采集的位置快照，可在声音线程安全读取。
     */
    public @Nullable Vec3 getLastPosition() {
        return lastPosition;
    }

    public static Set<OpenAlAudioSource> getActiveSources() {
        return Set.copyOf(ACTIVE_SOURCES.values());
    }

    public static boolean hasActiveSources() {
        return !ACTIVE_SOURCES.isEmpty();
    }

    public void setChannelMode(SpeakerAudioChannelMode channelMode) {
        this.channelMode = channelMode;
    }

    public void setMaxDistance(float maxDistance) {
        this.maxDistance = sanitizeMaxDistance(maxDistance);
    }

    public void setRelative(boolean relative) {
        this.relative = relative;
    }

    /**
     * 异步清空：立即丢弃尚未上传的帧并重置缓存，AL 队列在下一个批次中清空。
     */
    @Override
    public void clear() {
        if (closed) {
            return;
        }

        synchronized (stateLock) {
            clearGeneration++;
            cachedPlaytime = -1L;
            cachedAlPlaying = false;
            cachedEnded = false;
        }
        discardPendingUploads();
        scheduleBatch();
    }

    /**
     * 返回最近一次批次发布的结束状态：AL 源已停止、AL 队列为空且没有待上传帧。
     * 已关闭的声源恒为 {@code false}（与旧的同步实现在源已删除时返回 false 一致）；
     * {@link #clear()} 会立即把它重置为 {@code false}，直到下一个批次重新计算。
     */
    @Override
    public boolean isEnded() {
        return !closed && cachedEnded;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }

        closed = true;
        PENDING_CLOSE.add(this);
        scheduleClose();
    }

    /**
     * 声音引擎 tick 开头由主线程调用：重试被 {@code stopAll()} 丢弃的关闭任务，避免 AL 源泄漏。
     */
    public static void retryPendingCloses() {
        if (PENDING_CLOSE.isEmpty()) {
            return;
        }
        for (var source : PENDING_CLOSE) {
            source.scheduleClose();
        }
    }

    /**
     * OpenAL 上下文销毁后调用（须在 {@link MinecraftSoundEngineAdapter#onAudioContextDestroyed()} 之后）：
     * 旧的源 ID 已失效且可能被新上下文复用，不能再交给兼容模组；
     * 关闭任务已被 {@code stopAll()} 丢弃的声源在此直接回收 Java 侧资源（游戏退出时不会再有声音 tick 来重试），
     * 仍在使用的声源丢弃过期的待上传 PCM，缓冲回到各自的池中。
     */
    public static void onAudioContextDestroyed() {
        for (var source : ACTIVE_SOURCES.values()) {
            source.discardPendingUploads();
        }
        ACTIVE_SOURCES.clear();
        for (var source : PENDING_CLOSE) {
            source.releaseWithoutAudioThread();
        }
    }

    private void scheduleBatch() {
        if (closed) {
            return;
        }
        if (!batchTask.tryMarkScheduled(MinecraftSoundEngineAdapter.taskEpoch(), System.nanoTime())) {
            return;
        }
        if (!soundEngineAdapter.executeOnAudioThread(this::runBatch)) {
            batchTask.cancel();
        }
    }

    private void scheduleClose() {
        if (released) {
            PENDING_CLOSE.remove(this);
            return;
        }
        if (!closeTask.tryMarkScheduled(MinecraftSoundEngineAdapter.taskEpoch(), System.nanoTime())) {
            return;
        }
        if (!soundEngineAdapter.executeOnAudioThread(this::runClose)) {
            closeTask.cancel();
            // 声音引擎未加载时 OpenAL 上下文不存在，AL 对象已随之销毁，只需回收 Java 侧资源。
            releaseWithoutAudioThread();
        }
    }

    /**
     * 在非声音线程兜底完成关闭：不调用 OpenAL，只丢弃 AL 句柄并回收 Java 侧资源。
     * 声音线程仍持有 {@link #audioWorkLock}（批次/关闭任务执行中）时不等待，保留在 {@link #PENDING_CLOSE} 中稍后重试。
     */
    private void releaseWithoutAudioThread() {
        if (!audioWorkLock.tryLock()) {
            return;
        }
        try {
            finishClose(false);
        } finally {
            audioWorkLock.unlock();
        }
    }

    private void runBatch() {
        batchTask.markRunning();
        if (closed) {
            return;
        }
        audioWorkLock.lock();
        try {
            // 在锁内复查：兜底关闭可能刚刚完成，之后绝不能再调用 OpenAL 或重新注册源。
            if (closed) {
                return;
            }
            runBatchInternal();
        } catch (Throwable throwable) {
            LOGGER.error("OpenAL audio batch failed (sourceId={})", sourceId, throwable);
        } finally {
            audioWorkLock.unlock();
        }
    }

    private void runClose() {
        closeTask.markRunning();
        audioWorkLock.lock();
        try {
            finishClose(true);
        } finally {
            audioWorkLock.unlock();
        }
    }

    private void runBatchInternal() {
        discardIfContextLost();

        long generation = clearGeneration;
        if (generation != appliedClearGeneration) {
            clearInternal();
            appliedClearGeneration = generation;
        }

        if (!initInternal()) {
            return;
        }

        cleanupProcessedBuffersInternal();
        if (sourceId == 0) {
            return;
        }

        drainPendingUploadsInternal(generation);
        if (sourceId == 0) {
            return;
        }

        float pitch = sanitizePitch(speed);
        if (!updateSourceStateInternal(pitch)) {
            return;
        }

        int state = AL10.alGetSourcei(sourceId, AL10.AL_SOURCE_STATE);
        int queued = AL10.alGetSourcei(sourceId, AL10.AL_BUFFERS_QUEUED);
        if (checkError("query source state", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return;
        }

        if (!playing) {
            if (state == AL10.AL_PLAYING) {
                AL10.alSourcePause(sourceId);
                if (checkError("pause source", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
                    return;
                }
                state = AL10.AL_PAUSED;
            }
        } else if (queued > 0 && state != AL10.AL_PLAYING) {
            AL10.alSourcePlay(sourceId);
            if (checkError("play source", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
                return;
            }
            state = AL10.AL_PLAYING;
        }

        long playtime = queryPlaytimeInternal();
        if (sourceId == 0) {
            return;
        }
        boolean alPlaying = state == AL10.AL_PLAYING;
        boolean ended = !alPlaying && queued == 0 && pendingUploadCount.get() == 0;
        publishCaches(generation, playtime, pitch, alPlaying, ended);
    }

    private void publishCaches(long generation, long playtime, double pitch, boolean alPlaying, boolean ended) {
        synchronized (stateLock) {
            if (clearGeneration != generation) {
                // clear() 在批次执行期间发生：本批次结果已过期，保持 clear() 写入的重置值。
                return;
            }
            cachedPlaytime = playtime;
            cachedPlaytimeNanos = System.nanoTime();
            cachedPitch = pitch;
            cachedAlPlaying = alPlaying;
            cachedEnded = ended;
        }
    }

    /**
     * 所有参数在提交前已清洗为 OpenAL 可接受的值；即便个别参数仍被拒绝（AL_INVALID_VALUE），
     * 也只记录日志并继续本批次的播放控制与缓存发布，只有源失效（AL_INVALID_NAME）才中止批次。
     */
    private boolean updateSourceStateInternal(float pitch) {
        var position = lastPosition;
        if (position != null && isFinitePosition(position)) {
            AL10.alSource3f(sourceId, AL10.AL_POSITION, (float) position.x, (float) position.y, (float) position.z);
        }
        AL10.alSourcef(sourceId, AL10.AL_GAIN, sanitizeGain(volume * Configs.VOLUME_FACTOR * masterVolume));
        AL10.alSourcef(sourceId, AL10.AL_PITCH, pitch);
        AL10.alSourcef(sourceId, AL10.AL_MAX_DISTANCE, maxDistance);
        AL10.alSourcef(sourceId, AL10.AL_REFERENCE_DISTANCE, 1.0F);
        AL10.alSourcef(sourceId, AL10.AL_ROLLOFF_FACTOR, 1.0F);
        AL10.alSourcei(sourceId, AL10.AL_SOURCE_RELATIVE, relative ? AL10.AL_TRUE : AL10.AL_FALSE);
        checkError("update source state", AlErrorHandling.INVALIDATE_AUDIO_STATE);
        return sourceId != 0;
    }

    private void drainPendingUploadsInternal(long generation) {
        while (sourceId != 0) {
            var upload = pendingUploads.peek();
            if (upload == null || upload.generation > generation) {
                // 晚于本批次 clear 的帧留给下一个批次，避免在清空前被写入 AL 队列。
                return;
            }
            boolean current = upload.generation == generation;
            if (current && availableBuffers.isEmpty()) {
                return;
            }
            if (!pendingUploads.remove(upload)) {
                // 已被并发的 clear()/close() 取走并回收。
                continue;
            }
            pendingUploadCount.decrementAndGet();
            try {
                if (current) {
                    uploadInternal(upload.sampleRate, upload.time, upload.data);
                }
            } finally {
                bufferPool.release(upload.data);
            }
        }
    }

    private void uploadInternal(int frameSampleRate, long frameTime, ByteBuffer pcm16Mono) {
        if (sampleRate != frameSampleRate) {
            clearInternal();
            sampleRate = frameSampleRate;
        }
        if (sourceId == 0) {
            return;
        }

        Integer bufferId = availableBuffers.poll();
        if (bufferId == null) {
            return;
        }

        bufferTimestamp.put(bufferId, frameTime);
        AL10.alBufferData(bufferId, AL10.AL_FORMAT_MONO16, pcm16Mono, frameSampleRate);
        if (checkError("buffer data", AlErrorHandling.LOG_ONLY)) {
            bufferTimestamp.remove(bufferId);
            availableBuffers.offer(bufferId);
            return;
        }

        AL10.alSourceQueueBuffers(sourceId, bufferId.intValue());
        if (checkError("queue buffer", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            bufferTimestamp.remove(bufferId);
        }
    }

    private boolean initInternal() {
        if (closed) {
            return false;
        }

        if (!initSourceInternal()) {
            return false;
        }
        return initBuffersInternal();
    }

    private boolean initSourceInternal() {
        if (sourceId != 0 && validateSourceInternal()) {
            return true;
        }

        int[] idHolder = new int[1];
        AL10.alGenSources(idHolder);
        if (checkError("gen source", AlErrorHandling.LOG_ONLY)) {
            sourceId = 0;
            return false;
        }

        sourceId = idHolder[0];
        alContextEpoch = MinecraftSoundEngineAdapter.contextEpoch();
        if (!closed) {
            // 已关闭的源不再注册；本批次结束后排队的关闭任务会删除刚生成的 AL 源。
            ACTIVE_SOURCES.put(sourceId, this);
        }

        // 只设置本源的距离模型（原版启用了 AL_SOURCE_DISTANCE_MODEL），不修改全局 alDistanceModel，
        // 以免破坏原版与其他音频模组的空间衰减。扩展不可用时仅记录日志，沿用 OpenAL 默认的反比钳制模型。
        AL10.alSourcei(sourceId, AL10.AL_DISTANCE_MODEL, AL10.AL_INVERSE_DISTANCE_CLAMPED);
        checkError("set source distance model", AlErrorHandling.LOG_ONLY);

        AL10.alSourcef(sourceId, AL10.AL_GAIN, 1.0F);
        AL10.alSourcef(sourceId, AL10.AL_MAX_DISTANCE, maxDistance);
        AL10.alSourcef(sourceId, AL10.AL_REFERENCE_DISTANCE, 1.0F);
        AL10.alSourcef(sourceId, AL10.AL_ROLLOFF_FACTOR, 1.0F);
        AL10.alSourcei(sourceId, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
        AL10.alSourcei(sourceId, AL10.AL_LOOPING, AL10.AL_FALSE);
        AL10.alSource3f(sourceId, AL10.AL_POSITION, 0.0F, 0.0F, 0.0F);
        if (checkError("init source", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return false;
        }

        return true;
    }

    private boolean initBuffersInternal() {
        if (bufferIds != null) {
            return true;
        }

        int[] ids = new int[BUFFER_COUNT];
        AL10.alGenBuffers(ids);
        if (checkError("gen buffers", AlErrorHandling.LOG_ONLY)) {
            deleteBuffersInternal();
            return false;
        }

        bufferIds = ids;
        availableBuffers.clear();
        bufferTimestamp.clear();
        for (int id : ids) {
            availableBuffers.offer(id);
        }
        return true;
    }

    private boolean validateSourceInternal() {
        AL10.alGetSourcei(sourceId, AL10.AL_SOURCE_STATE);
        if (checkError("validate source", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return false;
        }
        return true;
    }

    /** OpenAL 上下文已被销毁并重建：旧 AL 对象随上下文消失，只重置本地状态，下一步重新创建。 */
    private void discardIfContextLost() {
        if ((sourceId != 0 || bufferIds != null) && !isAlContextCurrent()) {
            if (sourceId != 0) {
                ACTIVE_SOURCES.remove(sourceId, this);
            }
            resetAudioStateInternal();
        }
    }

    private boolean isAlContextCurrent() {
        return alContextEpoch == MinecraftSoundEngineAdapter.contextEpoch();
    }

    private void cleanupProcessedBuffersInternal() {
        if (sourceId == 0) {
            return;
        }

        int processed = AL10.alGetSourcei(sourceId, AL10.AL_BUFFERS_PROCESSED);
        if (checkError("query processed buffers", AlErrorHandling.INVALIDATE_AUDIO_STATE) || processed <= 0) {
            return;
        }

        int[] unqueuedIds = new int[processed];
        AL10.alSourceUnqueueBuffers(sourceId, unqueuedIds);
        if (checkError("unqueue processed buffers", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return;
        }

        long latestTimestamp = -1L;
        for (int bufferId : unqueuedIds) {
            availableBuffers.offer(bufferId);
            Long timestamp = bufferTimestamp.remove(bufferId);
            if (timestamp != null && timestamp > latestTimestamp) {
                latestTimestamp = timestamp;
            }
        }

        if (latestTimestamp >= 0L) {
            lastFrameTimestamp = latestTimestamp;
        }
    }

    private void clearInternal() {
        if (sourceId == 0) {
            resetRuntimeState();
            return;
        }

        AL10.alSourceStop(sourceId);
        if (checkError("stop source", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return;
        }

        int queued = AL10.alGetSourcei(sourceId, AL10.AL_BUFFERS_QUEUED);
        if (checkError("query queued buffers", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return;
        }
        if (queued > 0) {
            int[] queuedIds = new int[queued];
            AL10.alSourceUnqueueBuffers(sourceId, queuedIds);
            if (checkError("unqueue queued buffers", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
                return;
            }
        }

        sampleRate = -1;
        lastFrameTimestamp = -1L;
        cachedPlaytime = -1L;

        availableBuffers.clear();
        bufferTimestamp.clear();
        if (bufferIds != null) {
            for (int id : bufferIds) {
                availableBuffers.offer(id);
            }
        }
    }

    private long queryPlaytimeInternal() {
        if (sourceId == 0 || sampleRate <= 0 || lastFrameTimestamp < 0L) {
            return -1L;
        }

        float offsetSec = AL10.alGetSourcef(sourceId, AL11.AL_SEC_OFFSET);
        if (checkError("query sec offset", AlErrorHandling.INVALIDATE_AUDIO_STATE)) {
            return cachedPlaytime;
        }

        return lastFrameTimestamp + secondsToMicros(offsetSec);
    }

    static long secondsToMicros(double seconds) {
        return (long) (seconds * MICROS_PER_SECOND);
    }

    /**
     * 按缓存发布以来流逝的时间外推播放时间，最多外推 {@link #MAX_PLAYTIME_EXTRAPOLATION_US}。
     */
    static long extrapolatePlaytime(long basePlaytimeUs, long elapsedNanos, double pitch) {
        if (basePlaytimeUs < 0L) {
            return basePlaytimeUs;
        }
        long elapsedUs = Math.max(0L, elapsedNanos / 1_000L);
        double rate = Double.isFinite(pitch) && pitch > 0.0D ? pitch : 0.0D;
        long advanced = (long) (elapsedUs * rate);
        return basePlaytimeUs + Math.min(advanced, MAX_PLAYTIME_EXTRAPOLATION_US);
    }

    /**
     * 最终完成关闭，必须持有 {@link #audioWorkLock}。幂等：重复的关闭任务（被误判丢弃后重提交）直接返回。
     *
     * @param onAudioThread 是否在声音线程上；只有在声音线程且 AL 上下文未变时才删除 AL 对象
     */
    private void finishClose(boolean onAudioThread) {
        if (released) {
            PENDING_CLOSE.remove(this);
            return;
        }
        try {
            if (onAudioThread && isAlContextCurrent()) {
                if (sourceId != 0) {
                    AL10.alSourceStop(sourceId);
                    checkError("stop source on close", AlErrorHandling.LOG_ONLY);
                }
                deleteSourceInternal();
                deleteBuffersInternal();
            }
        } catch (Throwable throwable) {
            LOGGER.error("Failed to close OpenAL audio source (sourceId={})", sourceId, throwable);
        } finally {
            released = true;
            unregisterActiveSource();
            resetAudioStateInternal();
            releaseJavaResources();
        }
    }

    /** 按对象身份移除注册，不依赖可能已被重置的 sourceId。 */
    private void unregisterActiveSource() {
        ACTIVE_SOURCES.values().removeIf(source -> source == this);
    }

    private void releaseJavaResources() {
        discardPendingUploads();
        bufferPool.close();
        PENDING_CLOSE.remove(this);
    }

    /** 取走并回收所有待上传帧；队列元素的所有权以 poll 成功为准。 */
    private void discardPendingUploads() {
        PendingUpload upload;
        while ((upload = pendingUploads.poll()) != null) {
            pendingUploadCount.decrementAndGet();
            bufferPool.release(upload.data);
        }
    }

    private void deleteSourceInternal() {
        if (sourceId == 0) {
            return;
        }

        ACTIVE_SOURCES.remove(sourceId, this);
        AL10.alDeleteSources(new int[]{sourceId});
        checkError("delete source", AlErrorHandling.LOG_ONLY);
        sourceId = 0;
    }

    private void deleteBuffersInternal() {
        var ids = bufferIds;
        if (ids == null) {
            return;
        }

        AL10.alDeleteBuffers(ids);
        checkError("delete buffers", AlErrorHandling.LOG_ONLY);
        bufferIds = null;
    }

    private void invalidateAudioState() {
        ACTIVE_SOURCES.remove(sourceId, this);
        resetAudioStateInternal();
    }

    private void resetAudioStateInternal() {
        sourceId = 0;
        bufferIds = null;
        resetRuntimeState();
    }

    private void resetRuntimeState() {
        availableBuffers.clear();
        bufferTimestamp.clear();
        sampleRate = -1;
        lastFrameTimestamp = -1L;
        cachedPlaytime = -1L;
        cachedAlPlaying = false;
    }

    private static float clampFloat(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    /** NaN 视为静音，其余钳制到 [0, {@link #MAX_VOLUME}]。 */
    static float sanitizeVolume(float gain) {
        if (Float.isNaN(gain)) {
            return 0.0F;
        }
        return clampFloat(gain, 0.0F, MAX_VOLUME);
    }

    /** 提交给 AL_GAIN 的最终增益：必须是有限非负数。 */
    static float sanitizeGain(float gain) {
        if (!(gain > 0.0F)) {
            return 0.0F;
        }
        return Float.isFinite(gain) ? gain : Float.MAX_VALUE;
    }

    /** 提交给 AL_PITCH 的音调：非有限或非正的速度回退为 1，其余钳制到 [{@link #MIN_PITCH}, {@link #MAX_PITCH}]。 */
    static float sanitizePitch(double speed) {
        if (!Double.isFinite(speed) || speed <= 0.0D) {
            return 1.0F;
        }
        return (float) Math.max(MIN_PITCH, Math.min(MAX_PITCH, speed));
    }

    static float sanitizeMaxDistance(float maxDistance) {
        if (Float.isNaN(maxDistance)) {
            return DEFAULT_MAX_DISTANCE;
        }
        return clampFloat(maxDistance, 0.0F, Float.MAX_VALUE);
    }

    private static boolean isFinitePosition(Vec3 position) {
        return Double.isFinite(position.x) && Double.isFinite(position.y) && Double.isFinite(position.z);
    }

    private boolean checkError(String status, AlErrorHandling handling) {
        int err = AL10.alGetError();
        if (err == AL10.AL_NO_ERROR) {
            return false;
        }

        LOGGER.error(
                "Got OpenAL error at {}: {} (sourceId={}, hasBuffers={}, closed={}, playing={}, sampleRate={})",
                status,
                err,
                sourceId,
                bufferIds != null,
                closed,
                playing,
                sampleRate
        );

        if (handling == AlErrorHandling.INVALIDATE_AUDIO_STATE && err == AL10.AL_INVALID_NAME) {
            invalidateAudioState();
        }
        return true;
    }

    private static ByteBuffer allocateNative(int bytes) {
        return MemoryUtil.memAlloc(bytes);
    }

    private static void freeNative(ByteBuffer buffer) {
        MemoryUtil.memFree(buffer);
    }

    /**
     * 把单声道采样转换为 16 位有符号 PCM 写入 {@code output}（使用 output 的字节序），不修改源缓冲位置。
     */
    static void writePcm16Mono(Buffer monoBuffer, ByteBuffer output) {
        switch (monoBuffer) {
            case ByteBuffer source -> {
                var input = source.duplicate();
                while (input.hasRemaining()) {
                    output.putShort((short) (input.get() << 8));
                }
            }
            case ShortBuffer source -> {
                var input = source.duplicate();
                while (input.hasRemaining()) {
                    output.putShort(input.get());
                }
            }
            case IntBuffer source -> {
                var input = source.duplicate();
                while (input.hasRemaining()) {
                    output.putShort((short) (input.get() >> 16));
                }
            }
            case FloatBuffer source -> {
                var input = source.duplicate();
                while (input.hasRemaining()) {
                    float sample = clampFloat(input.get(), -1.0F, 1.0F);
                    output.putShort((short) (sample * 32767.0F));
                }
            }
            default -> throw new IllegalArgumentException("Unsupported audio buffer type: " + monoBuffer.getClass());
        }
    }
}
