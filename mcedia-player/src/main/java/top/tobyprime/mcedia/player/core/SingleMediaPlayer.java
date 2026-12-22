package top.tobyprime.mcedia.player.core;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.audio.AudioSource;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.media.Media;
import top.tobyprime.mcedia.api.player.MediaPlay;
import top.tobyprime.mcedia.api.player.MediaPlayer;
import top.tobyprime.mcedia.api.player.PlaybackState;
import top.tobyprime.mcedia.api.video.MediaTexture;
import top.tobyprime.mcedia.player.internal.MediaPlayImpl;
import top.tobyprime.mcedia.player.internal.PlaybackOutputs;
import top.tobyprime.mcedia.player.internal.processors.AudioProcessor;
import top.tobyprime.mcedia.player.internal.processors.VideoProcessor;
import top.tobyprime.mcedia.player.runtime.McediaExecutors;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 单媒体播放器。
 * <p>
 * 并发设计：
 * <ul>
 *     <li><b>归属隔离</b>：共享的音视频输出由 {@link PlaybackOutputs} 管理，切换/关闭时在 {@link #lock} 内原子地把归属转交给
 *     新的 {@link MediaPlayImpl}（或无人）。被替换的旧对象——包括外部仍持有的引用和仍在后台执行的 close/seek/open——
 *     之后对共享输出的写入全部失效；旧对象本身在清理线程上异步关闭（终态，不会再创建解码器）。
 *     {@link #lock} 内绝不做网络 I/O。</li>
 *     <li><b>单飞调和</b>：暂停/倍速/挂起/运行时开关等目标状态写入 volatile 字段后递增 {@link #reconcileVersion}；
 *     同一时刻最多一个调和者（{@link #reconcilerActive}）把目标状态应用到当前媒体，并在版本不再变化时才退出，
 *     退出时复查版本，保证并发写入既不丢失也不会启动第二个调和者。加载/重配路径不再直接改动媒体状态，只请求调和。</li>
 * </ul>
 */
public class SingleMediaPlayer implements MediaPlayer {
    private static final Logger LOGGER = LoggerFactory.getLogger(SingleMediaPlayer.class);

    final ReentrantLock lock = new ReentrantLock();
    private final AtomicReference<@Nullable CompletableFuture<MediaPlay>> loadFuture = new AtomicReference<>(null);
    private final AtomicLong loadRequestId = new AtomicLong(0);
    private final AtomicLong seekRequestId = new AtomicLong(0);
    private final AtomicReference<CompletableFuture<Void>> seekFuture = new AtomicReference<>(CompletableFuture.completedFuture(null));
    private final AudioProcessor audioProcessor = new AudioProcessor();
    private final VideoProcessor videoProcessor = new VideoProcessor();
    private final PlaybackOutputs outputs = new PlaybackOutputs(audioProcessor, videoProcessor);
    private volatile boolean paused = false;
    // Only an explicit play command may restart an already-ended, unpaused item.
    private final AtomicReference<MediaPlayImpl> explicitPlay = new AtomicReference<>();
    private volatile double speed = 1;
    private volatile boolean runtimeVideoEnabled = true;
    private volatile boolean runtimeAudioEnabled = true;
    private volatile boolean lowOverhead;
    private volatile boolean decoderSuspended;
    private volatile DecoderConfiguration decoderConfiguration = new DecoderConfiguration(new DecoderConfiguration.Builder());
    /** 目标状态（或当前媒体）每变化一次递增一次。 */
    private final AtomicLong reconcileVersion = new AtomicLong();
    /** 是否已有调和者在运行；只有持有者自己能清除它。 */
    private final AtomicBoolean reconcilerActive = new AtomicBoolean(false);

    @Nullable
    private volatile MediaPlayImpl mediaPlay;
    private volatile @Nullable Throwable loadError;

    public CompletableFuture<MediaPlay> playAsync(Supplier<Media> mediaSupplier) {
        seekRequestId.incrementAndGet();
        var requestId = loadRequestId.incrementAndGet();
        loadError = null;
        // 打开阶段必须显式异步：supplier 很快完成时，同步的 thenApply 会在调用线程（客户端主线程）上执行阻塞的 open()
        var newFuture = CompletableFuture.supplyAsync(mediaSupplier, McediaExecutors.ioExecutor).thenApplyAsync(media -> {
            if (requestId != loadRequestId.get()) {
                throw new CancellationException("stale media load request");
            }

            var play = createMediaPlay(media);
            // 发布前先写入目标状态：此时尚未持有共享输出，只改它自己的字段，安装解码器时直接按这些状态起播
            applyInitialState(play);

            MediaPlayImpl preMedia;
            lock.lock();
            try {
                if (requestId != loadRequestId.get()) {
                    throw new CancellationException("stale media load request");
                }
                preMedia = this.mediaPlay;
                explicitPlay.compareAndSet(preMedia, null);
                this.mediaPlay = play;
                // 原子转交共享输出：旧对象此后的任何 close/seek/open 都碰不到新媒体的音视频
                outputs.transferTo(play);
            } finally {
                lock.unlock();
            }
            // 旧对象的关闭走清理线程：不在锁内、也不让新媒体的打开排在旧对象的 I/O 后面
            closeDetached(preMedia);

            // open() 期间若被 close() 或更新的 playAsync 取代，MediaPlayImpl 会自行丢弃新解码器并抛出 CancellationException；
            // 取代方负责关闭 play 本身。
            try {
                play.open(decoderConfiguration);
            } catch (CancellationException e) {
                if (!isCurrentLoad(requestId, play)) {
                    throw e;
                }
                // 仍是当前加载：被同一 play 上更新的 open（如 setDecoderConfiguration）取代，由那次 open 安装解码器
            }
            if (!isCurrentLoad(requestId, play)) {
                throw new CancellationException("stale media load request");
            }
            // 打开完成后的状态对齐统一交给单飞调和者，避免与正在运行的调和者并发改动同一媒体
            requestReconcile(true);
            return (MediaPlay) play;
        }, McediaExecutors.ioExecutor);
        var preFuture = this.loadFuture.getAndSet(newFuture);
        if (preFuture != null && !preFuture.isDone()) {
            preFuture.cancel(true);
        }

        var trackedFuture = newFuture.whenComplete((result, error) -> {
            if (error != null && requestId == loadRequestId.get()) {
                loadError = error;
            }
        });
        return trackedFuture;
    }

    /** 创建本次加载使用的 MediaPlayImpl；包内可见以便测试替换。 */
    MediaPlayImpl createMediaPlay(Media media) {
        return new MediaPlayImpl(media, outputs);
    }

    /** 共享输出；包内可见以便测试用自定义解码器构造共享输出的播放对象。 */
    PlaybackOutputs outputs() {
        return outputs;
    }

    private void applyInitialState(MediaPlayImpl play) {
        play.setSpeed(speed);
        play.setLowOverhead(lowOverhead);
        play.setRuntimeVideoEnabled(runtimeVideoEnabled);
        play.setRuntimeAudioEnabled(runtimeAudioEnabled);
        if (paused) {
            play.pause();
        }
    }

    private boolean isCurrentLoad(long requestId, MediaPlayImpl play) {
        lock.lock();
        try {
            return requestId == loadRequestId.get() && mediaPlay == play;
        } finally {
            lock.unlock();
        }
    }

    /** 在清理线程上关闭已脱离播放器的旧媒体；清理线程池已关闭（客户端退出）时就地关闭。 */
    private static void closeDetached(@Nullable MediaPlayImpl detached) {
        if (detached == null) {
            return;
        }
        try {
            McediaExecutors.cleanupExecutor.execute(() -> closeQuietly(detached));
        } catch (RejectedExecutionException e) {
            closeQuietly(detached);
        }
    }

    private static void closeQuietly(MediaPlayImpl detached) {
        try {
            detached.close();
        } catch (RuntimeException e) {
            LOGGER.warn("关闭被替换的媒体失败", e);
        }
    }

    public @Nullable MediaPlay getMedia() {
        return mediaPlay;
    }

    public PlaybackState getPlaybackState() {
        var lf = loadFuture.get();
        if (lf != null && !lf.isDone()) {
            return PlaybackState.LOADING;
        }

        if (loadError != null) {
            return PlaybackState.ERROR;
        }

        var mp = mediaPlay;
        if (mp == null) {
            return PlaybackState.IDLE;
        }

        if (mp.isEnded()) {
            return PlaybackState.ENDED;
        }

        if (mp.isPaused()) {
            return PlaybackState.PAUSED;
        }

        return PlaybackState.PLAYING;
    }

    public @Nullable String getErrorMessage() {
        var error = loadError;
        if (error == null) return null;
        var cursor = error;
        while (cursor.getCause() != null) {
            cursor = cursor.getCause();
        }
        var msg = cursor.getMessage();
        return msg != null && !msg.isBlank() ? msg : cursor.getClass().getSimpleName();
    }

    public CompletableFuture<Void> seekAsync(long time) {
        var requestId = seekRequestId.incrementAndGet();
        var newFuture = seekFuture.updateAndGet(previous -> previous.handle((ignored, throwable) -> null)
                .thenCompose(ignored -> beginSeek(requestId, time)));
        return newFuture;
    }

    private CompletableFuture<Void> beginSeek(long requestId, long time) {
        var currentLoad = loadFuture.get();
        if (currentLoad != null && !currentLoad.isDone()) {
            return currentLoad.handle((ignored, throwable) -> null)
                    .thenRunAsync(() -> {
                        var target = mediaPlay;
                        if (target != null) {
                            seekCurrentMedia(requestId, target, time);
                        }
                    }, McediaExecutors.ioExecutor);
        }

        var target = mediaPlay;
        if (target == null) {
            return CompletableFuture.completedFuture(null);
        }

        return CompletableFuture.runAsync(() -> seekCurrentMedia(requestId, target, time), McediaExecutors.ioExecutor);
    }

    private void seekCurrentMedia(long requestId, MediaPlayImpl target, long time) {
        if (requestId != seekRequestId.get()) {
            return;
        }

        this.lock.lock();
        try {
            if (requestId != seekRequestId.get() || mediaPlay != target) {
                return;
            }
        } finally {
            this.lock.unlock();
        }
        // Don't hold SingleMediaPlayer.lock during target.seek() — decoder.seek()
        // may block on I/O, which would prevent close() from acquiring the lock
        // and hang the calling thread. If target is replaced meanwhile, it no longer
        // owns the shared outputs, so the late seek only touches its own decoder.
        target.seek(time);
    }

    @Override
    public void close() {
        loadRequestId.incrementAndGet();
        seekRequestId.incrementAndGet();
        var pendingLoad = loadFuture.getAndSet(null);
        if (pendingLoad != null && !pendingLoad.isDone()) {
            pendingLoad.cancel(true);
        }
        MediaPlayImpl target;
        this.lock.lock();
        try {
            target = mediaPlay;
            mediaPlay = null;
            explicitPlay.set(null);
            outputs.transferTo(null);
        } finally {
            this.lock.unlock();
        }
        // 清理走独立线程池：不能排在慢网络的 open/seek 后面饿死
        closeDetached(target);
        decoderSuspended = false;
        loadError = null;
    }

    @Override
    public void tickVideo() {
        if (!this.lock.tryLock()) {
            return;
        }
        try {
            if (this.mediaPlay != null) {
                this.mediaPlay.tickVideo();
            }
        } finally {
            this.lock.unlock();
        }
    }

    @Override
    public void tickAudio() {
        var target = this.mediaPlay;
        if (target == null) {
            return;
        }
        target.tickAudio();
    }

    @Override
    public void bindTexture(@Nullable MediaTexture texture) {
        this.videoProcessor.bindTexture(texture);
    }

    @Override
    public void bindAudioSource(@NotNull AudioSource audioSource) {
        this.audioProcessor.bindAudioSources(audioSource);
    }

    @Override
    public void unbindAudioSource(@NotNull AudioSource audioSource) {
        this.audioProcessor.unbindAudioSources(audioSource);
    }

    @Override
    public DecoderConfiguration getDecoderConfiguration() {
        return decoderConfiguration;
    }

    @Override
    public void setDecoderConfiguration(@NotNull DecoderConfiguration decoderConfiguration) {
        this.decoderConfiguration = Objects.requireNonNull(decoderConfiguration, "decoderConfiguration");
        var target = mediaPlay;
        if (target == null) {
            return;
        }
        try {
            McediaExecutors.ioExecutor.execute(() -> reopenWithCurrentConfiguration(target));
        } catch (RejectedExecutionException e) {
            LOGGER.debug("IO 线程池已关闭，忽略解码配置变更");
        }
    }

    private void reopenWithCurrentConfiguration(MediaPlayImpl target) {
        if (mediaPlay != target) {
            return;
        }
        try {
            // 已关闭的 target 会直接以 CancellationException 拒绝，不会创建孤儿解码器
            target.open(this.decoderConfiguration);
        } catch (CancellationException ignored) {
            // 打开期间被 close() 或更新的打开取代，由取代方负责后续状态
            return;
        } catch (RuntimeException e) {
            LOGGER.warn("按新的解码配置重新打开失败", e);
            if (mediaPlay == target) {
                loadError = e;
            }
            return;
        }
        requestReconcile(true);
    }

    @Override
    public double getSpeed() {
        return this.speed;
    }

    @Override
    public void setSpeed(double speed) {
        this.speed = speed;
        requestReconcile(false);
    }

    @Override
    public void setLowOverhead(boolean lowOverhead) {
        this.lowOverhead = lowOverhead;
        requestReconcile(false);
    }

    public void setRuntimeVideoEnabled(boolean enabled) {
        this.runtimeVideoEnabled = enabled;
        requestReconcile(false);
    }

    public void setRuntimeAudioEnabled(boolean enabled) {
        this.runtimeAudioEnabled = enabled;
        requestReconcile(false);
    }

    public boolean isPaused() {
        return this.paused;
    }

    public void setPaused(boolean paused) {
        this.paused = paused;
        explicitPlay.set(paused ? null : mediaPlay);
        requestReconcile(false);
    }

    public void suspendDecoder() {
        decoderSuspended = true;
        requestReconcile(false);
    }

    public void resumeDecoder() {
        decoderSuspended = false;
        requestReconcile(false);
    }

    public boolean isDecoderSuspended() {
        return decoderSuspended;
    }

    /**
     * 请求把目标状态应用到当前媒体。写入目标字段必须发生在调用本方法之前。
     *
     * @param runInline 调用方已在 IO 线程上（加载/重配路径）时可直接就地成为调和者，省一次线程切换；
     *                  客户端线程上的 setter 必须传 {@code false}，交给 IO 线程池执行（恢复解码器会阻塞在网络上）。
     */
    private void requestReconcile(boolean runInline) {
        reconcileVersion.incrementAndGet();
        if (!reconcilerActive.compareAndSet(false, true)) {
            // 已有调和者：它退出前会复查版本，必然看到本次更新
            return;
        }
        if (runInline) {
            drainReconcile();
            return;
        }
        try {
            McediaExecutors.ioExecutor.execute(this::drainReconcile);
        } catch (RejectedExecutionException e) {
            // 线程池已关闭（客户端退出）：释放调和权，不再调度
            reconcilerActive.set(false);
            LOGGER.debug("IO 线程池已关闭，跳过播放状态调和");
        }
    }

    /** 调和者主循环；调用前必须已持有 {@link #reconcilerActive}。 */
    private void drainReconcile() {
        boolean holding = true;
        try {
            while (true) {
                long seen = reconcileVersion.get();
                reconcileOnce();
                if (reconcileVersion.get() != seen) {
                    continue;
                }
                reconcilerActive.set(false);
                holding = false;
                afterReconcilerReleased();
                // 释放后复查：若有写入者在"读版本"与"释放"之间递增了版本，它的 CAS 可能已经失败，需要由本线程接手
                if (reconcileVersion.get() == seen || !reconcilerActive.compareAndSet(false, true)) {
                    return;
                }
                holding = true;
            }
        } finally {
            if (holding) {
                // 只在异常（Error）退出时到达：本线程仍是持有者，释放调和权，下一次请求会重新调度
                reconcilerActive.set(false);
            }
        }
    }

    /** 测试接缝：调和者刚释放调和权、尚未复查版本时调用，用于确定性地复现“释放窗口内的并发写入”。生产实现为空。 */
    void afterReconcilerReleased() {
    }

    private void reconcileOnce() {
        var target = mediaPlay;
        if (target == null) {
            return;
        }
        try {
            reconcileTargetState(target);
        } catch (CancellationException ignored) {
            // 恢复期间被 close() 或更新的打开取代，后续状态由取代方负责
        } catch (RuntimeException e) {
            LOGGER.warn("应用播放状态失败", e);
        }
    }

    private void reconcileTargetState(MediaPlayImpl target) {
        if (decoderSuspended) {
            if (!target.isDecoderSuspended()) {
                target.suspendDecoder();
            }
            return;
        }
        if (target.isDecoderSuspended()) {
            target.resumeDecoder();
        }
        target.setLowOverhead(lowOverhead);
        target.setRuntimeVideoEnabled(runtimeVideoEnabled);
        target.setRuntimeAudioEnabled(runtimeAudioEnabled);
        target.setSpeed(speed);
        boolean playRequested = explicitPlay.compareAndSet(target, null);
        if (paused) {
            if (!target.isPaused()) target.pause();
        } else if (target.isPaused() || playRequested) {
            target.play();
        }
    }

}
