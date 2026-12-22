package top.tobyprime.mcedia.player.internal;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.decoder.Decoder;
import top.tobyprime.mcedia.api.decoder.DecoderProviders;
import top.tobyprime.mcedia.api.media.Media;
import top.tobyprime.mcedia.api.player.MediaPlay;
import top.tobyprime.mcedia.player.internal.processors.AudioProcessor;
import top.tobyprime.mcedia.player.internal.processors.VideoProcessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 单个媒体的播放对象。
 * <p>
 * 并发约定：
 * <ul>
 *     <li>{@link #lock} 只保护内部状态，持有期间不做任何解码器/网络 I/O（打开、跳转、运行时开关都在锁外执行），
 *     因此 {@link #close()}/{@link #stop()} 不会被进行中的 open/seek 阻塞；它们会直接关闭进行中的解码器来中止其 I/O。</li>
 *     <li>共享的音视频输出通过 {@link PlaybackOutputs} 的归属隔离：只有当前归属方能改动它们。</li>
 *     <li>{@link #close()} 是终态：之后的 open/resume 一律以 {@link CancellationException} 拒绝，不会再创建解码器。</li>
 * </ul>
 */
public class MediaPlayImpl implements MediaPlay {
    private static final Logger LOGGER = LoggerFactory.getLogger(MediaPlayImpl.class);
    private static final int OPEN_MAX_ATTEMPTS = 3;
    private static final long[] OPEN_RETRY_BACKOFF_MILLIS = {100L, 300L};

    final private @NotNull Media media;
    private final PlaybackOutputs outputs;
    private final AudioProcessor audioProcessor;
    private final VideoProcessor videoProcessor;
    private final PlayClock playClock = new PlayClock();
    ReentrantLock lock = new ReentrantLock();
    /** 串行化"读取运行时开关 + 下发给解码器"，保证最后一次写入的值最终生效；可能阻塞在解码器上，因此独立于 {@link #lock}。 */
    private final ReentrantLock decoderFlagsLock = new ReentrantLock();
    volatile @Nullable Decoder decoder;
    private volatile long duration = 0;
    private volatile boolean lowoverhead = false;
    private volatile double speed = 1;
    private volatile boolean paused = false;
    private volatile boolean runtimeVideoEnabled = true;
    private volatile boolean runtimeAudioEnabled = true;
    private volatile boolean decoderSuspended = false;
    private boolean liveLike = false;
    private long suspendedTimeUs = 0;
    private @Nullable DecoderConfiguration decoderConfiguration;
    /** 已关闭（终态）。写入受 {@link #lock} 保护。 */
    private volatile boolean closed = false;
    /** 每次 open/stop/close 递增；open 完成时代次已变化说明已被取代，不得安装解码器。受 {@link #lock} 保护。 */
    private long openGeneration = 0;
    /** 正在打开（尚未安装）的解码器，供并发的 close/stop/新 open 直接关闭以中止阻塞的打开。受 {@link #lock} 保护。 */
    private @Nullable Decoder openingDecoder;

    /** 独占给定处理器的播放对象（始终是这些输出的归属方）。 */
    public MediaPlayImpl(@NotNull Media media, AudioProcessor audioProcessor, VideoProcessor videoProcessor) {
        this.media = media;
        this.outputs = new PlaybackOutputs(audioProcessor, videoProcessor);
        this.outputs.adopt(this);
        this.audioProcessor = audioProcessor;
        this.videoProcessor = videoProcessor;
    }

    /** 与其它播放对象共享输出的播放对象；只有被 {@link PlaybackOutputs#transferTo} 指定为归属方后才会改动输出。 */
    public MediaPlayImpl(@NotNull Media media, PlaybackOutputs outputs) {
        this.media = media;
        this.outputs = Objects.requireNonNull(outputs, "outputs");
        this.audioProcessor = outputs.audio();
        this.videoProcessor = outputs.video();
    }

    /**
     * 打开视频流。
     * <p>
     * 打开过程（可能阻塞在网络上）中若被 {@link #close()}/{@link #stop()} 或更新的一次打开取代、
     * 或者本对象已不再持有共享输出，本次打开的解码器会被关闭且不会安装，并抛出 {@link CancellationException}。
     */
    public void open(DecoderConfiguration decoderConfiguration) {
        reopenDecoder(Objects.requireNonNull(decoderConfiguration, "decoderConfiguration"), true);
    }

    private void reopenDecoder(DecoderConfiguration decoderConfiguration, boolean resetClock) {
        Decoder previousDecoder;
        Decoder previousOpeningDecoder;
        long generation;
        long resumeTimeUs;
        boolean shouldResumePlaying;
        this.lock.lock();
        try {
            if (this.closed) {
                // 已关闭：迟到的 open/resume 不得再创建解码器
                throw superseded(null);
            }
            this.decoderConfiguration = Objects.requireNonNull(decoderConfiguration, "decoderConfiguration");
            generation = ++this.openGeneration;
            previousDecoder = this.decoder;
            this.decoder = null;
            // 取代仍在打开中的上一次 open：关闭它的解码器让其尽快中止，避免它稍后覆盖本次打开的流
            previousOpeningDecoder = this.openingDecoder;
            this.openingDecoder = null;
            resumeTimeUs = this.suspendedTimeUs;
            shouldResumePlaying = !this.paused;
        } finally {
            this.lock.unlock();
        }

        closeQuietly(previousOpeningDecoder);
        if (previousDecoder != null) {
            previousDecoder.close();
        }

        var newDecoder = openDecoderWithRetry(decoderConfiguration, generation);
        long openedDuration;
        boolean seekOnInstall;
        try {
            openedDuration = newDecoder.getDuration();
            seekOnInstall = !resetClock && resumeTimeUs > 0 && openedDuration >= 0;
            if (seekOnInstall) newDecoder.seek(resumeTimeUs);
        } catch (RuntimeException e) {
            unregisterOpeningDecoder(newDecoder);
            closeQuietly(newDecoder, e);
            if (!isCurrentOpen(generation)) throw superseded(e);
            throw e;
        }

        boolean installed = false;
        this.lock.lock();
        try {
            if (!this.closed && generation == this.openGeneration && this.openingDecoder == newDecoder) {
                this.openingDecoder = null;
                installed = outputs.runIfOwnedBy(this,
                        () -> installDecoder(newDecoder, openedDuration, resetClock, seekOnInstall ? resumeTimeUs : 0, shouldResumePlaying));
            }
        } finally {
            this.lock.unlock();
        }
        if (!installed) {
            closeQuietly(newDecoder);
            throw superseded(null);
        }
        applyDecoderFlags();
    }

    /** 调用方须持有 {@link #lock} 并已确认仍是输出归属方。只做非阻塞的状态切换，不做解码器 I/O。 */
    private void installDecoder(Decoder newDecoder, long openedDuration, boolean resetClock, long resumeTimeUs, boolean shouldResumePlaying) {
        this.decoder = newDecoder;
        this.duration = openedDuration;
        this.liveLike = this.duration < 0;
        this.audioProcessor.bindStream(newDecoder.getAudioStream());
        this.videoProcessor.bindStream(newDecoder.getVideoStream());
        if (resetClock) {
            this.playClock.reset();
        }
        this.audioProcessor.setSpeed(speed);
        this.playClock.setSpeed(speed);
        this.decoderSuspended = false;
        applyPausedToOutputs(true);
        if (resumeTimeUs > 0) {
            this.audioProcessor.seek(resumeTimeUs);
            this.playClock.seek(resumeTimeUs);
        }
        if (shouldResumePlaying) {
            applyPausedToOutputs(false);
        }
    }

    /** 调用方须持有输出归属。 */
    private void applyPausedToOutputs(boolean paused) {
        this.paused = paused;
        if (paused) {
            this.audioProcessor.pause();
            this.playClock.pause();
        } else {
            this.audioProcessor.play();
            this.playClock.play();
        }
    }

    /**
     * 逐次尝试打开解码器。每个尝试中的解码器都登记为 {@link #openingDecoder}，
     * 以便并发的 close/stop/新 open 能直接关闭它来中止阻塞中的打开。
     * 成功返回时解码器仍处于登记状态，由调用方在持锁时确认代次后安装。
     */
    private Decoder openDecoderWithRetry(DecoderConfiguration decoderConfiguration, long generation) {
        RuntimeException lastError = null;
        for (int attempt = 1; attempt <= OPEN_MAX_ATTEMPTS; attempt++) {
            if (!isCurrentOpen(generation)) {
                throw superseded(lastError);
            }
            Decoder attemptDecoder = null;
            try {
                attemptDecoder = createDecoder(decoderConfiguration);
                if (!registerOpeningDecoder(generation, attemptDecoder)) {
                    throw superseded(lastError);
                }
                attemptDecoder.open();
                return attemptDecoder;
            } catch (CancellationException e) {
                unregisterOpeningDecoder(attemptDecoder);
                closeQuietly(attemptDecoder);
                throw e;
            } catch (RuntimeException e) {
                unregisterOpeningDecoder(attemptDecoder);
                closeQuietly(attemptDecoder, e);
                if (!isCurrentOpen(generation)) {
                    // 打开失败是被并发关闭/取代造成的：不重试，直接放弃
                    throw superseded(e);
                }
                lastError = e;
                if (attempt >= OPEN_MAX_ATTEMPTS) {
                    break;
                }
                LOGGER.warn(
                        "打开 decoder 失败，准备重试. url={} attempt={}/{}",
                        media.getPlayInfo().getUrl(),
                        attempt,
                        OPEN_MAX_ATTEMPTS,
                        e
                );
                sleepBeforeRetry(attempt);
            }
        }
        throw lastError == null ? new IllegalStateException("decoder open failed without exception") : lastError;
    }

    private boolean isCurrentOpen(long generation) {
        this.lock.lock();
        try {
            return !this.closed && generation == this.openGeneration;
        } finally {
            this.lock.unlock();
        }
    }

    private boolean registerOpeningDecoder(long generation, Decoder attemptDecoder) {
        this.lock.lock();
        try {
            if (this.closed || generation != this.openGeneration) {
                return false;
            }
            this.openingDecoder = attemptDecoder;
            return true;
        } finally {
            this.lock.unlock();
        }
    }

    private void unregisterOpeningDecoder(@Nullable Decoder attemptDecoder) {
        if (attemptDecoder == null) {
            return;
        }
        this.lock.lock();
        try {
            if (this.openingDecoder == attemptDecoder) {
                this.openingDecoder = null;
            }
        } finally {
            this.lock.unlock();
        }
    }

    private CancellationException superseded(@Nullable Throwable cause) {
        var cancellation = new CancellationException("decoder open superseded by close/stop or a newer open. url=" + media.getPlayInfo().getUrl());
        if (cause != null) {
            cancellation.initCause(cause);
        }
        return cancellation;
    }

    protected Decoder createDecoder(DecoderConfiguration decoderConfiguration) {
        return DecoderProviders.find(media.getPlayInfo(), decoderConfiguration)
                .create(media.getPlayInfo(), decoderConfiguration);
    }

    private static void closeQuietly(@Nullable Decoder decoder) {
        if (decoder == null) {
            return;
        }
        try {
            decoder.close();
        } catch (RuntimeException closeError) {
            LOGGER.warn("关闭被取代的 decoder 失败", closeError);
        }
    }

    private static void closeQuietly(@Nullable Decoder decoder, RuntimeException originalError) {
        if (decoder == null) {
            return;
        }
        try {
            decoder.close();
        } catch (RuntimeException closeError) {
            originalError.addSuppressed(closeError);
        }
    }

    private static void sleepBeforeRetry(int attempt) {
        int backoffIndex = Math.min(attempt - 1, OPEN_RETRY_BACKOFF_MILLIS.length - 1);
        long backoffMillis = OPEN_RETRY_BACKOFF_MILLIS[backoffIndex];
        if (backoffMillis <= 0L) {
            return;
        }
        try {
            Thread.sleep(backoffMillis);
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("decoder open retry interrupted", interruptedException);
        }
    }

    /** 只有输出归属方才会驱动共享的音频输出；被替换的旧对象 tick 为无操作。 */
    public void tickAudio() {
        if (!outputs.isOwnedBy(this)) {
            return;
        }
        this.audioProcessor.tick(getTime());
    }


    /** 只有输出归属方才会驱动共享的视频输出；被替换的旧对象 tick 为无操作。 */
    public void tickVideo() {
        if (!outputs.isOwnedBy(this)) {
            return;
        }
        this.videoProcessor.tick(getTime());
    }


    @Override
    public @NotNull Media getMedia() {
        return media;
    }

    @Override
    public void pause() {
        this.paused = true;
        outputs.runIfOwnedBy(this, this.audioProcessor::pause);
        this.playClock.pause();
    }

    @Override
    public void play() {
        this.paused = false;
        outputs.runIfOwnedBy(this, this.audioProcessor::play);
        this.playClock.play();
        if (!this.closed && this.isEnded()) {
            this.seek(0);
        }
    }

    @Override
    public void stop() {
        detachDecoders(false);
    }

    @Override
    public void close() {
        detachDecoders(true);
    }

    /**
     * 在同一临界区内作废进行中的 open、摘下当前解码器（close 时同时进入终态、解绑处理器与配置），
     * 之后在锁外关闭被摘下的解码器。打开中的解码器被关闭后，其 open 会尽快失败并放弃安装。
     * 锁内不做 I/O，因此不会被进行中的 open/seek 阻塞。
     */
    private void detachDecoders(boolean closing) {
        Decoder preDecoder;
        Decoder preOpeningDecoder;
        this.lock.lock();
        try {
            if (closing) {
                this.closed = true;
            }
            this.openGeneration++;
            preDecoder = decoder;
            decoder = null;
            preOpeningDecoder = openingDecoder;
            openingDecoder = null;
            decoderSuspended = false;
            liveLike = false;
            suspendedTimeUs = 0;
            duration = 0;
            if (closing) {
                decoderConfiguration = null;
            }
            outputs.runIfOwnedBy(this, () -> {
                if (closing) {
                    audioProcessor.bindStream(null);
                    videoProcessor.bindStream(null);
                }
                audioProcessor.pause();
            });
            playClock.pause();
        } finally {
            this.lock.unlock();
        }
        closeQuietly(preOpeningDecoder);
        if (preDecoder != null) {
            preDecoder.close();
        }
    }

    /**
     * 跳转到时间。
     * <p>
     * 解码器跳转（可能阻塞在网络上）在 {@link #lock} 外执行；期间并发的 close/stop/suspend 会直接关闭该解码器使其中止。
     * 跳转返回后若解码器已被换成另一个，则由新解码器的安装流程负责位置，本次不再改动时钟与输出。
     */
    @Override
    public void seek(long time) {
        Decoder target;
        this.lock.lock();
        try {
            if (this.closed) {
                return;
            }
            this.suspendedTimeUs = time;
            target = this.decoder;
        } finally {
            this.lock.unlock();
        }

        if (target != null) {
            try {
                target.seek(time);
            } catch (RuntimeException e) {
                if (isInstalledDecoder(target)) {
                    throw e;
                }
                // 跳转期间解码器被关闭/替换导致的失败：由取代方负责后续状态
            }
        }

        this.lock.lock();
        try {
            if (this.closed || (this.decoder != null && this.decoder != target)) {
                return;
            }
            // 解码器仍是本次跳转的对象，或已被挂起/摘下（恢复时按 suspendedTimeUs 重新定位）
            this.suspendedTimeUs = time;
            outputs.runIfOwnedBy(this, () -> this.audioProcessor.seek(time));
            this.playClock.seek(time);
        } finally {
            this.lock.unlock();
        }
    }

    private boolean isInstalledDecoder(Decoder target) {
        this.lock.lock();
        try {
            return !this.closed && this.decoder == target;
        } finally {
            this.lock.unlock();
        }
    }

    /**
     * 命令安全的近似播放时间，避免同步等待音频线程。
     */
    @Override
    public long getEstimatedTime() {
        return playClock.getPlaytime();
    }

    /**
     * 如果音频主时钟可用，则返回音频时钟，否则返回基于系统时间的时钟。
     * 不再持有共享输出的旧对象只读自己的时钟，避免读到替换后媒体的音频进度。
     */
    @Override
    public long getTime() {
        if (!outputs.isOwnedBy(this)) {
            return playClock.getPlaytime();
        }
        var time = audioProcessor.getPlaytime();
        if (time < 0) return playClock.getPlaytime();
        return time;
    }

    /**
     * 媒体长度
     */
    @Override
    public long getDuration() {
        return duration;
    }

    @Override
    public boolean isPaused() {
        return paused;
    }

    @Override
    public double getSpeed() {
        return speed;
    }

    /**
     * 设置播放速度
     */
    @Override
    public void setSpeed(double speed) {
        this.speed = speed;
        outputs.runIfOwnedBy(this, () -> audioProcessor.setSpeed(speed));
        playClock.setSpeed(speed);
    }

    public boolean isEnded() {
        Decoder current = decoder;
        if (current == null) return !decoderSuspended;
        return current.isEnded() && audioProcessor.isEnded() && getTime() >= getDuration();
    }

    public void setLowOverhead(boolean lowOverhead) {
        this.lowoverhead = lowOverhead;
        applyDecoderFlags();
    }

    public void setRuntimeVideoEnabled(boolean enabled) {
        this.runtimeVideoEnabled = enabled;
        applyDecoderFlags();
    }

    public void setRuntimeAudioEnabled(boolean enabled) {
        this.runtimeAudioEnabled = enabled;
        applyDecoderFlags();
    }

    /**
     * 把当前运行时开关下发给已安装的解码器。解码器的开关方法可能等待解码线程（网络 I/O），
     * 因此在 {@link #lock} 外执行，由 {@link #decoderFlagsLock} 串行化"读值 + 下发"，最后一次写入必然最终生效。
     * 新解码器安装后也会调用一次，补上安装前写入的值。
     */
    private void applyDecoderFlags() {
        decoderFlagsLock.lock();
        try {
            Decoder target;
            this.lock.lock();
            try {
                target = this.closed ? null : this.decoder;
            } finally {
                this.lock.unlock();
            }
            if (target == null) {
                return;
            }
            target.setLowOverhead(lowoverhead);
            target.setRuntimeVideoEnabled(runtimeVideoEnabled);
            target.setRuntimeAudioEnabled(runtimeAudioEnabled);
        } finally {
            decoderFlagsLock.unlock();
        }
    }

    public void suspendDecoder() {
        Decoder preDecoder;
        this.lock.lock();
        try {
            if (this.closed || this.decoder == null || this.decoderSuspended) {
                return;
            }
            this.suspendedTimeUs = getEstimatedTime();
            preDecoder = this.decoder;
            this.decoder = null;
            this.decoderSuspended = true;
            outputs.runIfOwnedBy(this, () -> {
                this.audioProcessor.bindStream(null);
                this.videoProcessor.bindStream(null);
                this.audioProcessor.pause();
            });
            this.playClock.pause();
        } finally {
            this.lock.unlock();
        }
        preDecoder.close();
    }

    public void resumeDecoder() {
        DecoderConfiguration config;
        this.lock.lock();
        try {
            if (this.closed || !decoderSuspended || this.decoder != null) {
                return;
            }
            config = this.decoderConfiguration;
        } finally {
            this.lock.unlock();
        }
        if (config == null) {
            return;
        }
        reopenDecoder(config, false);
    }

    public boolean isDecoderSuspended() {
        return decoderSuspended;
    }

    /** 是否已关闭（终态）。 */
    public boolean isClosed() {
        return closed;
    }

}
