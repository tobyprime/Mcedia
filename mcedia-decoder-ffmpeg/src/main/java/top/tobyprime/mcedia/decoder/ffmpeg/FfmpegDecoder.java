package top.tobyprime.mcedia.decoder.ffmpeg;

import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.FFmpegLogCallback;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.FrameGrabber;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.decoder.Decoder;
import top.tobyprime.mcedia.api.media.MediaPlayInfo;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetrics;
import top.tobyprime.mcedia.api.stream.FrameStream;
import top.tobyprime.mcedia.api.video.VideoFrame;
import top.tobyprime.mcedia.decoder.ffmpeg.frame.FfmpegAudioFrame;
import top.tobyprime.mcedia.decoder.ffmpeg.frame.FfmpegVideoFrame;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.FfmpegProcessImageFlags;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.FfmpegSwsColorSpaceConfigurer;

import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class FfmpegDecoder implements Decoder {
    private static final Logger LOGGER = LoggerFactory.getLogger(FfmpegDecoder.class);
    private static final int LOW_OVERHEAD_MAX_VIDEO_FRAMES = 8;

    static {
        FFmpegLogCallback.set();
    }

    private final ReentrantReadWriteLock masterGrabberLock = new ReentrantReadWriteLock();
    private final ReentrantReadWriteLock audioGrabberLock = new ReentrantReadWriteLock();
    private final MediaPlayInfo mediaDisc;
    private final DecoderConfiguration config;
    /** close() 等待全部解码线程退出的总时长；超时后 grabber 释放交给最后退出的 grabber 使用者。 */
    private static final long DECODER_THREAD_JOIN_TIMEOUT_MILLIS = 2_000L;
    /** 配置的 I/O 超时为 0（FFmpeg 语义为无限等待）时使用的默认值，单位微秒。 */
    static final long DEFAULT_IO_TIMEOUT_MICROS = 5_000_000L;
    /** 单次网络 I/O 等待上限，单位微秒；open/seek/grab 都在持锁时做网络 I/O，必须有界。 */
    static final long MAX_IO_TIMEOUT_MICROS = 30_000_000L;
    /** HTTP 断线重连的次数与累计退避上限（FFmpeg 7.1 默认分别为无限次与 256 秒）。 */
    static final int RECONNECT_MAX_RETRIES = 3;
    static final int RECONNECT_DELAY_TOTAL_MAX_SECONDS = 10;
    private final AtomicBoolean isOpen = new AtomicBoolean(false);
    private final AtomicBoolean isClosed = new AtomicBoolean(false);
    private final AtomicBoolean isEnded = new AtomicBoolean(false);
    private final AtomicBoolean closeRequested = new AtomicBoolean(false);
    private final AtomicBoolean metricsDecoderOpened = new AtomicBoolean(false);
    private final AtomicLong decodeGeneration = new AtomicLong(0);
    /** 正在执行的 open() 数量；close() 据此区分"打开前关闭"（无操作）与"打开中关闭"（必须中止打开）。 */
    private final AtomicInteger openInProgress = new AtomicInteger(0);
    /**
     * 当前可能触碰 grabber 的使用者数量（open/seek/close/查询调用与存活的解码线程）。
     * close() 请求后，计数归零的那个使用者负责释放 grabber，保证慢网络占用者退出后一定有人清理，
     * 且清理方不会在网络等待上阻塞（计数归零时不存在持锁做网络 I/O 的使用者）。
     */
    private final AtomicInteger grabberUsers = new AtomicInteger(0);
    private static final int DECODER_MAX_AUDIO_FRAMES = 128; // 低于 100 frame 对于 bilibili hls 直播切片可能会卡顿
    private static final int DECODER_MAX_VIDEO_FRAMES = 24;
    private final AtomicBoolean lowOverhead = new AtomicBoolean(false);
    private final AtomicBoolean runtimeVideoEnabled = new AtomicBoolean(true);
    private final AtomicBoolean runtimeAudioEnabled = new AtomicBoolean(true);
    private final FrameStream<VideoFrame> videoStream = new FrameStream<>(DECODER_MAX_VIDEO_FRAMES);
    private final FrameStream<AudioFrame> audioStream = new FrameStream<>(DECODER_MAX_AUDIO_FRAMES);
    @Nullable
    private FfmpegSwsColorSpaceConfigurer colorSpaceConfigurer;

    @Nullable
    private volatile Thread masterDecoderThread;
    @Nullable
    private volatile Thread audioDecodeThread;
    @Nullable
    private volatile FFmpegFrameGrabber masterGrabber = null;
    @Nullable
    private volatile FFmpegFrameGrabber audioGrabber = null;

    public FfmpegDecoder(MediaPlayInfo mediaDisc, DecoderConfiguration decoderConfiguration) {
        this.mediaDisc = mediaDisc;
        config = decoderConfiguration;
    }

    public void open() {
        if (isOpen.get()) return;
        if (closeRequested.get()) {
            throw new IllegalStateException("解码器已关闭，不能重新打开");
        }
        // 先登记"打开中"：之后到达的 close() 会发出关闭信号让本次打开中止，而不是当作打开前关闭直接返回
        openInProgress.incrementAndGet();
        beginGrabberUse();
        try {
            if (openGrabbers()) {
                startDecoder();
            }
        } finally {
            openInProgress.decrementAndGet();
            endGrabberUseQuietly();
        }
    }

    /**
     * 持两把写锁创建并启动 grabber。每次可能阻塞在网络上的 start() 之后都检查关闭请求，
     * 打开过程中被 close() 时在这里释放已创建的 grabber 并抛出异常。
     *
     * @return true 表示本次调用完成了打开；false 表示已被并发的 open() 打开
     */
    private boolean openGrabbers() {
        masterGrabberLock.writeLock().lock();
        audioGrabberLock.writeLock().lock();
        try {
            if (isOpen.get()) {
                return false;
            }
            throwIfCloseRequested();
            if (colorSpaceConfigurer == null) {
                colorSpaceConfigurer = new FfmpegSwsColorSpaceConfigurer();
            }
            runtimeVideoEnabled.set(config.getEnableVideo());
            runtimeAudioEnabled.set(config.getEnableAudio());
            if (config.getEnableVideo()) {
                masterGrabber = buildGrabber(mediaDisc.getUrl(), true);
                masterGrabber.start();
                throwIfCloseRequested();
                applyRuntimeVideoState(masterGrabber);
            }

            if (config.getEnableAudio() && mediaDisc.hasAudio()) {
                var audioUrl = mediaDisc.getAudioUrl();
                if (audioUrl == null) {
                    throw new IllegalStateException("audioUrl must not be null when hasAudio() is true");
                }
                // 如果没有视频流，则将音频流作为主流
                if (masterGrabber == null) {
                    masterGrabber = buildGrabber(audioUrl, false);
                    masterGrabber.start();
                } else {
                    audioGrabber = buildGrabber(audioUrl, false);
                    audioGrabber.start();
                }
                throwIfCloseRequested();
            }

            if (masterGrabber == null) {
                throw new RuntimeException("无可用流");
            }

            isEnded.set(false);
            isClosed.set(false);
            isOpen.set(true);
            if (metricsDecoderOpened.compareAndSet(false, true)) {
                DecoderMetrics.tracker().onDecoderOpened();
            }
            // 先置 isOpen/打开计数再检查：并发的 close() 要么在这里被看到并由 catch 释放 grabber，
            // 要么在之后把 isOpen 改回 false 并扣回打开计数。
            throwIfCloseRequested();
            LOGGER.info("打开媒体完成. 长度 {} 地址 {}", masterGrabber.getLengthInTime(), mediaDisc.getUrl());
            return true;
        } catch (Exception e) {
            LOGGER.info("打开解码器失败. 地址 {}", mediaDisc.getUrl());
            RuntimeException cleanupError = null;
            try {
                closeGrabbersUnsafe();
            } catch (RuntimeException closeError) {
                cleanupError = closeError;
            }
            isOpen.set(false);
            isClosed.set(true);
            isEnded.set(true);
            if (metricsDecoderOpened.compareAndSet(true, false)) {
                DecoderMetrics.tracker().onDecoderClosed();
            }

            if (e instanceof RuntimeException runtimeException) {
                if (cleanupError != null) {
                    runtimeException.addSuppressed(cleanupError);
                }
                throw runtimeException;
            }

            RuntimeException wrapped = new RuntimeException(e);
            if (cleanupError != null) {
                wrapped.addSuppressed(cleanupError);
            }
            throw wrapped;
        } finally {
            audioGrabberLock.writeLock().unlock();
            masterGrabberLock.writeLock().unlock();
        }
    }

    private void throwIfCloseRequested() {
        if (closeRequested.get()) {
            throw new IllegalStateException("解码器在打开过程中被关闭");
        }
    }

    public void close() {
        // 先读打开计数：读到 0 时要么 open() 尚未开始（视为打开前关闭，保持无操作），
        // 要么已经结束（成功则 isOpen/grabber 已可见，失败则已自行清理）。
        if (openInProgress.get() == 0 && !isOpen.get() && masterGrabber == null && audioGrabber == null) {
            return;
        }

        beginGrabberUse();
        RuntimeException closeError = null;
        try {
            // 第一阶段：无锁发出关闭信号。解码线程可能正卡在原生 grab() 中并持有读锁，
            // 此时若先抢写锁，close() 会被一起卡住直到网络超时。
            boolean firstCloseRequest = closeRequested.compareAndSet(false, true);
            isOpen.set(false);
            isClosed.set(true);
            decodeGeneration.incrementAndGet();
            Thread masterThread = masterDecoderThread;
            Thread audioThread = audioDecodeThread;
            clearQueue();
            interruptDecoderThread(masterThread);
            interruptDecoderThread(audioThread);

            // 第二阶段：有限时间等待解码线程退出（重复 close 不再重复等待）
            if (firstCloseRequest) {
                awaitDecoderThreadsShutdown(masterThread, audioThread);
            }
        } finally {
            // 第三阶段：退出使用者登记。若本次是最后一个使用者就地释放 grabber；
            // 否则由仍在使用 grabber 的 open/seek/解码线程在退出时释放，close() 不在网络等待上阻塞。
            closeError = endGrabberUse();
        }
        if (masterGrabber != null || audioGrabber != null) {
            LOGGER.warn("解码器关闭时 grabber 仍被占用，释放推迟到最后一个占用方退出后执行: url={}", mediaDisc.getUrl());
        }

        videoStream.close();
        audioStream.close();
        isEnded.set(true);
        if (metricsDecoderOpened.compareAndSet(true, false)) {
            DecoderMetrics.tracker().onDecoderClosed();
        }

        if (closeError != null) {
            throw closeError;
        }
    }

    public void startDecoder() {
        if (closeRequested.get()) {
            return;
        }
        isEnded.set(false);

        // 先登记线程再启动：线程立即退出时其 finally 清空登记，不会留下已死线程的引用
        if (masterGrabber != null && masterDecoderThread == null) {
            Thread thread = newDecoderThread(this::masterDecodeLoop, "mcedia-decoder-thread-master");
            masterDecoderThread = thread;
            startDecoderThread(thread);
        }

        if (audioGrabber != null && audioDecodeThread == null) {
            Thread thread = newDecoderThread(this::audioDecodeLoop, "mcedia-decoder-thread-audio");
            audioDecodeThread = thread;
            startDecoderThread(thread);
        }
    }

    /** 解码线程在整个生命周期内都算作 grabber 使用者，退出时若是最后一个使用者负责补做释放。 */
    private Thread newDecoderThread(Runnable decodeLoop, String name) {
        Thread thread = new Thread(() -> {
            try {
                decodeLoop.run();
            } finally {
                endGrabberUseQuietly();
            }
        });
        thread.setDaemon(true);
        thread.setName(name);
        return thread;
    }

    private void startDecoderThread(Thread thread) {
        beginGrabberUse();
        try {
            thread.start();
        } catch (RuntimeException | Error e) {
            if (masterDecoderThread == thread) {
                masterDecoderThread = null;
            }
            if (audioDecodeThread == thread) {
                audioDecodeThread = null;
            }
            endGrabberUseQuietly();
            throw e;
        }
    }

    /** 创建未配置的 grabber；包内可见以便测试替换原生实现。 */
    FFmpegFrameGrabber newGrabber(String url) {
        return new FFmpegFrameGrabber(url);
    }

    /** 把 FFmpeg 的 I/O 超时（微秒）限制在有限区间内：0 在 FFmpeg 中表示无限等待，不允许透传。 */
    static long effectiveIoTimeoutMicros(long configuredMicros) {
        if (configuredMicros <= 0L) {
            return DEFAULT_IO_TIMEOUT_MICROS;
        }
        return Math.min(configuredMicros, MAX_IO_TIMEOUT_MICROS);
    }

    private static boolean isRemoteUrl(String url) {
        int schemeEnd = url.indexOf("://");
        return schemeEnd > 0 && !url.regionMatches(true, 0, "file", 0, schemeEnd);
    }

    FFmpegFrameGrabber buildGrabber(String url, boolean isVideoGrabber) {

        var grabber = newGrabber(url);
        String ioTimeout = String.valueOf(effectiveIoTimeoutMicros(config.getTimeout()));
        if (isRemoteUrl(url)) {
            // rw_timeout 是所有协议通用的 URLContext 选项：保证 start()/grab()/seek 的单次网络等待有界
            grabber.setOption("rw_timeout", ioTimeout);
        }
        if (url.startsWith("http")) {
            StringBuilder headerStrBuilder = new StringBuilder();

            if (mediaDisc.getCustomHeaders() != null) {
                mediaDisc.getCustomHeaders().forEach((k, v) -> headerStrBuilder.append(k).append(": ").append(v).append("\r\n"));
            }

            if ((mediaDisc.getCustomHeaders() == null || !mediaDisc.getCustomHeaders().containsKey("User-Agent")) && config.getUserAgent() != null) {
                headerStrBuilder.append("User-Agent: ").append(config.getUserAgent()).append("\r\n");
            }

            if (mediaDisc.getCookie() != null && !mediaDisc.getCookie().isEmpty() && (mediaDisc.getCustomHeaders() == null || !mediaDisc.getCustomHeaders().containsKey("Cookie"))) {
                headerStrBuilder.append("Cookie: ").append(mediaDisc.getCookie()).append("\r\n");
            }

            grabber.setOption("headers", headerStrBuilder.toString());

            grabber.setOption("reconnect", "1");
            grabber.setOption("reconnect_streamed", "1");
            grabber.setOption("reconnect_delay_max", "5");
            grabber.setOption("reconnect_max_retries", String.valueOf(RECONNECT_MAX_RETRIES));
            grabber.setOption("reconnect_delay_total_max", String.valueOf(RECONNECT_DELAY_TOTAL_MAX_SECONDS));
            grabber.setOption("timeout", ioTimeout);
        }

        grabber.setOption("buffer_size", String.valueOf(config.getBufferSize()));
        grabber.setOption("probesize", String.valueOf(config.getProbesize()));
        grabber.setOption("analyzeduration", String.valueOf(config.getCacheDuration()));

        if (config.getUseHardwareDecoding()) grabber.setOption("hwaccel", "auto");
        if (isVideoGrabber) {
            grabber.setOption("an", config.getEnableAudio() ? "0" : "1"); // 视频解码禁用音频

            grabber.setOption("vf", "format=rgba");
            // Bilibili 等来源的部分 H.264 流在 FFmpeg 帧线程解码时会在原生层崩溃，固定为单线程解码
            grabber.setVideoOption("threads", "1");
            grabber.setPixelFormat(avutil.AV_PIX_FMT_RGBA);
            if (config.getMaxVideoWidth() > 0 || config.getMaxVideoHeight() > 0) {
                var width = config.getMaxVideoWidth() > 0 ? config.getMaxVideoWidth() : -1;
                var height = config.getMaxVideoHeight() > 0 ? config.getMaxVideoHeight() : -1;
                grabber.setImageWidth(width);
                grabber.setImageHeight(height);
            }
        } else {
            grabber.setOption("vn", "1"); // 音频解码禁用视频

            if (config.getAudioSampleRate() > 0) {
                grabber.setSampleRate(config.getAudioSampleRate());
            }
        }
        return grabber;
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
        return isOpen.get();
    }

    @Override
    public boolean isEnded() {
        return isEnded.get();
    }

    @Override
    public long getDuration() {
        beginGrabberUse();
        try {
            masterGrabberLock.readLock().lock();
            try {
                if (masterGrabber == null) return 0;
                return masterGrabber.getLengthInTime();
            } finally {
                masterGrabberLock.readLock().unlock();
            }
        } finally {
            endGrabberUseQuietly();
        }
    }

    @Override
    public long getTime() {
        beginGrabberUse();
        try {
            masterGrabberLock.readLock().lock();
            try {
                if (masterGrabber == null) return 0;
                return masterGrabber.getTimestamp();
            } finally {
                masterGrabberLock.readLock().unlock();
            }
        } finally {
            endGrabberUseQuietly();
        }
    }

    @Override
    public void seek(long time) {
        beginGrabberUse();
        try {
            seekUnderLock(time);
        } finally {
            // seek 期间若被 close() 且本次是最后一个使用者，由这里补做被推迟的 grabber 释放
            endGrabberUseQuietly();
        }
    }

    private void seekUnderLock(long time) {
        masterGrabberLock.writeLock().lock();
        audioGrabberLock.writeLock().lock();
        try {
            if (closeRequested.get()) {
                return;
            }
            if (isLiveStream(masterGrabber) || isLiveStream(audioGrabber)) {
                LOGGER.debug("忽略直播流 seek 请求: target={} url={}", time, mediaDisc.getUrl());
                return;
            }
            decodeGeneration.incrementAndGet();
            this.clearQueue();
            try {
                if (masterGrabber != null) {
                    masterGrabber.setTimestamp(Math.clamp(time, 0, masterGrabber.getLengthInTime()), true);
                }
                if (audioGrabber != null) {
                    audioGrabber.setTimestamp(Math.clamp(time, 0, audioGrabber.getLengthInTime()), true);
                }

                startDecoder();
            } catch (FFmpegFrameGrabber.Exception e) {
                LOGGER.warn("Seek 出现异常", e);
            }
        } finally {
            audioGrabberLock.writeLock().unlock();
            masterGrabberLock.writeLock().unlock();
        }
    }

    @Override
    public boolean isLowOverhead() {
        return lowOverhead.get();
    }

    @Override
    public void setLowOverhead(boolean lowOverhead) {
        this.lowOverhead.set(lowOverhead);
    }

    @Override
    public void setRuntimeVideoEnabled(boolean enabled) {
        boolean effectiveEnabled = enabled && config.getEnableVideo();
        runtimeVideoEnabled.set(effectiveEnabled);
        beginGrabberUse();
        try {
            masterGrabberLock.writeLock().lock();
            try {
                applyRuntimeVideoState(masterGrabber);
                if (!effectiveEnabled) {
                    videoStream.clear();
                }
            } finally {
                masterGrabberLock.writeLock().unlock();
            }
        } finally {
            endGrabberUseQuietly();
        }
    }

    @Override
    public void setRuntimeAudioEnabled(boolean enabled) {
        boolean effectiveEnabled = enabled && config.getEnableAudio();
        runtimeAudioEnabled.set(effectiveEnabled);
        if (!effectiveEnabled) {
            audioStream.clear();
        }
    }

    private void clearQueue() {
        getVideoStream().clear();
        getAudioStream().clear();
    }

    private int videoCapacityLimit() {
        return lowOverhead.get() ? LOW_OVERHEAD_MAX_VIDEO_FRAMES : DECODER_MAX_VIDEO_FRAMES;
    }

    /**
     * 把帧放入流中，必要时等待空位（低开销模式下上限更小）。
     * <p>
     * 等待期间若解码器关闭、发生 seek（代次变化）或对应轨道被运行时禁用则放弃入队。
     * 未能入队（包括被中断）的帧在这里关闭，避免原生内存泄漏。
     *
     * @return true 表示已入队，所有权已交给流
     */
    private <T extends Closeable> boolean enqueueFrame(FrameStream<T> stream, T frame, int capacityLimit,
                                                       long generation, AtomicBoolean trackEnabled) throws InterruptedException {
        boolean accepted = false;
        try {
            accepted = stream.offer(frame, capacityLimit, () -> trackEnabled.get() && shouldAcceptFrames(generation));
            return accepted;
        } finally {
            if (!accepted) {
                closeFrameQuietly(frame);
            }
        }
    }

    private static void closeFrameQuietly(Closeable frame) {
        try {
            frame.close();
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("关闭未入队的帧失败", e);
        }
    }

    private boolean isLiveStream(@Nullable FFmpegFrameGrabber grabber) {
        return grabber != null && grabber.getLengthInTime() < 0;
    }

    /**
     * 运行时关闭视频时只跳过 swscale（经 MixinFFmpegFrameGrabber 拦截私有 processImage()），视频包仍照常解码。
     * <p>
     * 已核实 JavaCV 1.5.11 的公共 {@code grabFrame(doAudio, doVideo, doProcessing, keyFrames, doData)} 不能安全替代：
     * <ul>
     *   <li>{@code doProcessing=false} 同时跳过 processImage() 与 processSamples()，音频不再重采样到配置的格式/采样率；</li>
     *   <li>{@code doVideo=false} 在 avcodec_send_packet 之前直接丢弃视频包，解码器参考帧断档，
     *       重新启用视频后要到下一个关键帧才恢复（直播长 GOP 下花屏/灰屏可达数秒）；</li>
     *   <li>没有音频流的主 grabber 在 {@code doVideo=false && doData=false} 时立即返回 null，会被解码循环当作 EOF；
     *       改为 {@code doData=true} 则会在不返回的情况下持续读完网络流。</li>
     * </ul>
     * 因此保留 Mixin 与 {@link FfmpegProcessImageFlags} 公开 API。
     */
    private void applyRuntimeVideoState(@Nullable FFmpegFrameGrabber grabber) {
        if (grabber != null) {
            FfmpegProcessImageFlags.setProcessImage(grabber, runtimeVideoEnabled.get());
        }
    }

    private void interruptDecoderThread(@Nullable Thread thread) {
        if (thread != null && thread.isAlive()) {
            thread.interrupt();
        }
    }

    private static boolean isThreadRunning(@Nullable Thread thread) {
        return thread != null && thread.isAlive() && thread != Thread.currentThread();
    }

    /**
     * 在共享的总时限内等待解码线程退出；调用线程被中断时不再继续等待，但保留中断标记。
     */
    private void awaitDecoderThreadsShutdown(@Nullable Thread masterThread, @Nullable Thread audioThread) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DECODER_THREAD_JOIN_TIMEOUT_MILLIS);
        boolean interrupted = false;
        for (Thread thread : new Thread[]{masterThread, audioThread}) {
            if (interrupted || !isThreadRunning(thread)) {
                continue;
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            try {
                TimeUnit.NANOSECONDS.timedJoin(thread, remainingNanos);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (isThreadRunning(masterThread)) {
            LOGGER.warn("等待主解码线程退出超时: thread={}", masterThread.getName());
        }
        if (isThreadRunning(audioThread)) {
            LOGGER.warn("等待音频解码线程退出超时: thread={}", audioThread.getName());
        }
    }

    private void beginGrabberUse() {
        grabberUsers.incrementAndGet();
    }

    /**
     * 退出 grabber 使用者登记；必须在释放本线程持有的 grabber 锁之后调用。
     * 关闭已请求且本次是最后一个使用者时就地释放 grabber。此时不存在持锁做网络 I/O 的使用者
     * （close 之后 open 直接失败、seek 立即返回、不再启动解码线程），获取写锁只会短暂等待。
     *
     * @return 释放 grabber 时的异常，没有则为 null
     */
    @Nullable
    private RuntimeException endGrabberUse() {
        if (grabberUsers.decrementAndGet() != 0 || !closeRequested.get()) {
            return null;
        }
        masterGrabberLock.writeLock().lock();
        audioGrabberLock.writeLock().lock();
        try {
            if (closeRequested.get()) {
                closeGrabbersUnsafe();
            }
            return null;
        } catch (RuntimeException e) {
            return e;
        } finally {
            audioGrabberLock.writeLock().unlock();
            masterGrabberLock.writeLock().unlock();
        }
    }

    private void endGrabberUseQuietly() {
        RuntimeException error = endGrabberUse();
        if (error != null) {
            LOGGER.warn("推迟释放 grabber 失败: url={}", mediaDisc.getUrl(), error);
        }
    }

    private boolean shouldAcceptFrames(long generation) {
        return !closeRequested.get() && decodeGeneration.get() == generation;
    }

    private void closeGrabbersUnsafe() {
        FrameGrabber.Exception closeError = null;

        if (masterGrabber != null) {
            try {
                FfmpegProcessImageFlags.remove(masterGrabber);
                masterGrabber.close();
            } catch (FrameGrabber.Exception e) {
                closeError = e;
            } finally {
                masterGrabber = null;
            }
        }

        if (audioGrabber != null) {
            try {
                FfmpegProcessImageFlags.remove(audioGrabber);
                audioGrabber.close();
            } catch (FrameGrabber.Exception e) {
                if (closeError == null) {
                    closeError = e;
                } else {
                    closeError.addSuppressed(e);
                }
            } finally {
                audioGrabber = null;
            }
        }

        if (closeError != null) {
            throw new RuntimeException(closeError);
        }
    }

    private void updateEndedStateIfStopped() {
        if (masterDecoderThread == null && audioDecodeThread == null) {
            isEnded.set(true);
        }
    }

    private void masterDecodeLoop() {
        try {
            while (!Thread.currentThread().isInterrupted() && !isClosed.get()) {
                long generation = decodeGeneration.get();
                Frame frame;
                long decodeElapsedNanos;
                masterGrabberLock.readLock().lock();
                try {
                    if (masterGrabber == null || isClosed.get()) {
                        break;
                    }

                    long decodeStartNanos = System.nanoTime();
                    frame = masterGrabber.grab();
                    decodeElapsedNanos = System.nanoTime() - decodeStartNanos;

                    // 逐帧校正 swscale 色彩空间与亮度范围（发灰/亮度不准）
                    var colorConfigurer = colorSpaceConfigurer;
                    if (frame != null && frame.image != null && colorConfigurer != null) {
                        colorConfigurer.configure(masterGrabber, frame);
                    }

                    if (frame == null) {
                        break;
                    }

                } catch (FFmpegFrameGrabber.Exception e) {
                    if (!isClosed.get()) {
                        LOGGER.warn("视频解码发生异常.", e);
                    }
                    break;
                } finally {
                    masterGrabberLock.readLock().unlock();
                }
                boolean isAudio = frame.samples != null;
                boolean isVideo = frame.image != null;
                if (!shouldAcceptFrames(generation)) {
                    frame.close();
                    continue;
                }

                boolean acceptAudio = isAudio && runtimeAudioEnabled.get();
                boolean acceptVideo = isVideo && runtimeVideoEnabled.get() && config.getEnableVideo();
                if (isVideo) {
                    DecoderMetrics.tracker().onVideoDecodeLatencySample(decodeElapsedNanos);
                } else if (isAudio) {
                    DecoderMetrics.tracker().onAudioDecodeLatencySample(decodeElapsedNanos);
                }

                if (!acceptAudio && !acceptVideo) {
                    frame.close();
                    continue;
                }

                if (acceptAudio) {
                    enqueueFrame(audioStream, new FfmpegAudioFrame(frame), DECODER_MAX_AUDIO_FRAMES, generation, runtimeAudioEnabled);
                }

                if (acceptVideo) {
                    enqueueFrame(videoStream, new FfmpegVideoFrame(frame), videoCapacityLimit(), generation, runtimeVideoEnabled);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!isClosed.get()) {
                LOGGER.error("在解码循环中发生未捕获的错误", e);
            }
        } finally {
            if (masterDecoderThread == Thread.currentThread()) {
                masterDecoderThread = null;
            }
            updateEndedStateIfStopped();
        }
    }

    private void audioDecodeLoop() {
        try {
            while (!Thread.currentThread().isInterrupted() && !isClosed.get()) {
                long generation = decodeGeneration.get();
                Frame frame;
                FFmpegFrameGrabber currentAudioGrabber;

                // 只持音频锁：grabSamples() 可能长时间等待网络，不能连带挡住主流的 seek/close/运行时切换
                audioGrabberLock.readLock().lock();
                try {
                    currentAudioGrabber = audioGrabber;
                    if (currentAudioGrabber == null) {
                        return;
                    }

                    if (isClosed.get()) {
                        break;
                    }

                    long decodeStartNanos = System.nanoTime();
                    frame = currentAudioGrabber.grabSamples();
                    DecoderMetrics.tracker().onAudioDecodeLatencySample(System.nanoTime() - decodeStartNanos);

                } catch (FFmpegFrameGrabber.Exception e) {
                    if (!isClosed.get()) {
                        LOGGER.warn("音频解码发生异常.", e);
                    }
                    break;
                } finally {
                    audioGrabberLock.readLock().unlock();
                }
                if (frame == null) {
                    break;
                }

                boolean isAudio = frame.samples != null;
                if (!shouldAcceptFrames(generation)) {
                    frame.close();
                    continue;
                }
                if (isAudio && runtimeAudioEnabled.get()) {
                    enqueueFrame(audioStream, new FfmpegAudioFrame(frame), DECODER_MAX_AUDIO_FRAMES, generation, runtimeAudioEnabled);
                    continue;
                }
                frame.close();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!isClosed.get()) {
                LOGGER.error("在解码循环中发生未捕获的错误", e);
            }
        } finally {
            if (audioDecodeThread == Thread.currentThread()) {
                audioDecodeThread = null;
            }
            updateEndedStateIfStopped();
        }
    }

}
