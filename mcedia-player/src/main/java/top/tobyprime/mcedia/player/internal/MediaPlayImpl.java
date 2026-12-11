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

public class MediaPlayImpl implements MediaPlay {
    private static final Logger LOGGER = LoggerFactory.getLogger(MediaPlayImpl.class);
    private static final int OPEN_MAX_ATTEMPTS = 3;
    private static final long[] OPEN_RETRY_BACKOFF_MILLIS = {100L, 300L};

    final private @NotNull Media media;
    private final AudioProcessor audioProcessor;
    private final VideoProcessor videoProcessor;
    private final PlayClock playClock = new PlayClock();
    ReentrantLock lock = new ReentrantLock();
    @Nullable Decoder decoder;
    private volatile long duration = 0;
    private boolean lowoverhead = false;
    private double speed = 1;
    private boolean paused = false;
    private boolean runtimeVideoEnabled = true;
    private boolean runtimeAudioEnabled = true;
    private boolean decoderSuspended = false;
    private boolean liveLike = false;
    private long suspendedTimeUs = 0;
    private @Nullable DecoderConfiguration decoderConfiguration;
    /** 每次 open/stop/close 递增；open 完成时代次已变化说明已被取代，不得安装解码器。受 {@link #lock} 保护。 */
    private long openGeneration = 0;
    /** 正在打开（尚未安装）的解码器，供并发的 close/stop/新 open 直接关闭以中止阻塞的打开。受 {@link #lock} 保护。 */
    private @Nullable Decoder openingDecoder;

    public MediaPlayImpl(@NotNull Media media, AudioProcessor audioProcessor, VideoProcessor videoProcessor) {
        this.media = media;
        this.audioProcessor = audioProcessor;
        this.videoProcessor = videoProcessor;
    }

    /**
     * 打开视频流。
     * <p>
     * 打开过程（可能阻塞在网络上）中若被 {@link #close()}/{@link #stop()} 或更新的一次打开取代，
     * 本次打开的解码器会被关闭且不会安装，并抛出 {@link CancellationException}。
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

        boolean installed = false;
        this.lock.lock();
        try {
            if (generation == this.openGeneration && this.openingDecoder == newDecoder) {
                this.openingDecoder = null;
                installDecoder(newDecoder, resetClock, resumeTimeUs, shouldResumePlaying);
                installed = true;
            }
        } finally {
            this.lock.unlock();
        }
        if (!installed) {
            closeQuietly(newDecoder);
            throw superseded(null);
        }
    }

    /** 调用方须持有 {@link #lock}。 */
    private void installDecoder(Decoder newDecoder, boolean resetClock, long resumeTimeUs, boolean shouldResumePlaying) {
        this.decoder = newDecoder;
        this.duration = newDecoder.getDuration();
        this.liveLike = this.duration < 0;
        this.audioProcessor.bindStream(newDecoder.getAudioStream());
        this.videoProcessor.bindStream(newDecoder.getVideoStream());
        if (resetClock) {
            this.playClock.reset();
            resumeTimeUs = 0;
        }
        this.audioProcessor.setSpeed(speed);
        this.playClock.setSpeed(speed);
        newDecoder.setLowOverhead(lowoverhead);
        newDecoder.setRuntimeVideoEnabled(runtimeVideoEnabled);
        newDecoder.setRuntimeAudioEnabled(runtimeAudioEnabled);
        this.decoderSuspended = false;
        pause();
        if (!resetClock && !liveLike && resumeTimeUs > 0) {
            newDecoder.seek(resumeTimeUs);
            this.audioProcessor.seek(resumeTimeUs);
            this.playClock.seek(resumeTimeUs);
        }
        if (shouldResumePlaying) {
            play();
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
            return generation == this.openGeneration;
        } finally {
            this.lock.unlock();
        }
    }

    private boolean registerOpeningDecoder(long generation, Decoder attemptDecoder) {
        this.lock.lock();
        try {
            if (generation != this.openGeneration) {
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

    public void tickAudio() {
        this.audioProcessor.tick(getTime());
    }


    public void tickVideo() {
        this.videoProcessor.tick(getTime());
    }


    @Override
    public @NotNull Media getMedia() {
        return media;
    }

    @Override
    public void pause() {
        this.paused = true;
        this.audioProcessor.pause();
        this.playClock.pause();
    }

    @Override
    public void play() {
        this.paused = false;
        this.audioProcessor.play();
        this.playClock.play();
        if (this.isEnded()){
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
     * 在同一临界区内作废进行中的 open、摘下当前解码器（close 时同时解绑处理器与配置），
     * 之后在锁外关闭被摘下的解码器。打开中的解码器被关闭后，其 open 会尽快失败并放弃安装。
     */
    private void detachDecoders(boolean closing) {
        Decoder preDecoder;
        Decoder preOpeningDecoder;
        this.lock.lock();
        try {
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
                audioProcessor.bindStream(null);
                videoProcessor.bindStream(null);
            }
            audioProcessor.pause();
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
     * 跳转到时间
     */
    @Override
    public void seek(long time) {
        this.lock.lock();
        try {
            this.suspendedTimeUs = time;
            if (this.decoder != null) {
                this.decoder.seek(time);
            }
            this.audioProcessor.seek(time);
            this.playClock.seek(time);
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
     * 如果音频主时钟可用，则返回音频时钟，否则返回基于系统时间的时钟
     */
    @Override
    public long getTime() {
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
        audioProcessor.setSpeed(speed);
        playClock.setSpeed(speed);
    }

    public boolean isEnded() {
        if (decoder == null) return decoderSuspended ? false : true;
        return this.decoder.isEnded() && audioProcessor.isEnded() && getTime() >= getDuration();
    }

    public void setLowOverhead(boolean lowOverhead) {
        this.lowoverhead = lowOverhead;
        if (!this.lock.tryLock()) return;
        try {
            if (this.decoder != null) {
                this.decoder.setLowOverhead(lowOverhead);
            }
        } finally {
            this.lock.unlock();
        }
    }

    public void setRuntimeVideoEnabled(boolean enabled) {
        this.runtimeVideoEnabled = enabled;
        if (!this.lock.tryLock()) return;
        try {
            if (this.decoder != null) {
                this.decoder.setRuntimeVideoEnabled(enabled);
            }
        } finally {
            this.lock.unlock();
        }
    }

    public void setRuntimeAudioEnabled(boolean enabled) {
        this.runtimeAudioEnabled = enabled;
        if (!this.lock.tryLock()) return;
        try {
            if (this.decoder != null) {
                this.decoder.setRuntimeAudioEnabled(enabled);
            }
        } finally {
            this.lock.unlock();
        }
    }

    public void suspendDecoder() {
        Decoder preDecoder;
        this.lock.lock();
        try {
            if (this.decoder == null || this.decoderSuspended) {
                return;
            }
            this.suspendedTimeUs = getEstimatedTime();
            preDecoder = this.decoder;
            this.decoder = null;
            this.decoderSuspended = true;
            this.audioProcessor.bindStream(null);
            this.videoProcessor.bindStream(null);
            this.audioProcessor.pause();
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
            if (!decoderSuspended || this.decoder != null) {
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

}
