package top.tobyprime.mcedia.player.internal.processors;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import top.tobyprime.mcedia.api.audio.AudioFrame;
import top.tobyprime.mcedia.api.audio.AudioSource;
import top.tobyprime.mcedia.api.stream.FrameStream;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;

public class AudioProcessor {
    private final ReentrantLock lock = new ReentrantLock();
    private final List<@NotNull AudioSource> audioSources = new ArrayList<>();
    @Nullable private volatile FrameStream<AudioFrame> stream;
    private volatile int audioSourceCount = 0;
    private volatile long playtime = -1;
    private volatile boolean ended = false;
    boolean paused = false;

    private double speed = 1.0;
    private final Executor closeExecutor;

    public AudioProcessor() {
        // Releasing a frame is local bookkeeping, not blocking media I/O.
        this(Runnable::run);
    }

    AudioProcessor(Executor closeExecutor) {
        this.closeExecutor = closeExecutor;
    }

    public void bindStream(FrameStream<AudioFrame> stream) {
        this.stream = stream;
        lock.lock();
        try {
            for (var source : audioSources) {
                source.clear();
            }
            playtime = -1;
            ended = false;
            audioSourceCount = this.audioSources.size();
        } finally {
            lock.unlock();
        }
    }

    public void seek(long time) {
        lock.lock();
        try {
            for (var source : audioSources) {
                source.clear();
            }
            playtime = time;
            ended = false;
        } finally {
            lock.unlock();
        }
    }

    public void bindAudioSources(@NotNull AudioSource source) {
        lock.lock();
        try {
            source.setSpeed(speed);
            if (this.paused) {
                source.pause();
            } else {
                source.play();
            }
            this.audioSources.add(source);
            audioSourceCount = this.audioSources.size();
            playtime = -1;
            ended = false;
        } finally {
            lock.unlock();
        }
    }

    public void unbindAudioSources(AudioSource source) {
        lock.lock();
        try {
            this.audioSources.remove(source);
            audioSourceCount = this.audioSources.size();
            if (this.audioSources.isEmpty()) {
                playtime = -1;
                ended = false;
            }
        } finally {
            lock.unlock();
        }
    }

    public void setSpeed(double speed) {
        lock.lock();
        try {
            // 与 bindAudioSources 读取 speed 在同一把锁内，避免新绑定的声源拿到旧速度。
            this.speed = speed;
            for (var source : audioSources) {
                source.setSpeed(speed);
            }
        } finally {
            lock.unlock();
        }
    }

    public void pause() {
        lock.lock();
        try {
            // 写入与 tick()/bindAudioSources 的读取在同一把锁内，保证可见性与顺序。
            paused = true;
            for (var source : audioSources) {
                source.pause();
            }
        } finally {
            lock.unlock();
        }
    }

    public void play() {
        lock.lock();
        try {
            paused = false;
            for (var source : audioSources) {
                source.play();
            }
        } finally {
            lock.unlock();
        }
    }


    /**
     * 每个声音 tick 调用一次。顺序：同步播放/暂停状态 → 上传音频帧 → {@link AudioSource#tick()}，
     * 让声源把本 tick 的状态更新与采样上传合并为一次批次；播放时间与结束状态读取声源缓存，不阻塞。
     */
    public void tick(long time) {
        lock.lock();

        try {
            int sourceCount = audioSources.size();
            audioSourceCount = sourceCount;
            var currentStream = stream;

            if (sourceCount == 0) {
                // 没有声源时仍然消费过期的音频帧，避免解码器因音频队列写满而停滞
                ended = false;
                playtime = -1;
                while (currentStream != null) {
                    var nextFrame = currentStream.poll(x -> x.getTime() < time);

                    if (nextFrame == null) {
                        break;
                    }
                    closeExecutor.execute(nextFrame::close);
                }
                return;
            }

            for (var source : audioSources) {
                if (paused) {
                    source.pause();
                } else {
                    source.play();
                }
            }

            if (!paused && currentStream != null) {
                // 上传音频数据，直到任意一声源不需要音频帧
                while (allSourcesRequireFrame()) {
                    var frame = currentStream.poll();
                    if (frame == null) {
                        break;
                    }
                    try {
                        for (AudioSource source : audioSources) {
                            source.upload(frame);
                        }
                    } finally {
                        closeExecutor.execute(frame::close);
                    }
                }
            }

            // 提交本 tick 的声源批次（位置/音量/播放状态 + 上面入队的采样）
            for (var source : audioSources) {
                source.tick();
            }

            var primary = audioSources.getFirst();
            ended = !paused && currentStream != null && primary.isEnded();
            playtime = currentStream == null ? -1 : primary.getPlaytime();
        } finally {
            lock.unlock();
        }
    }

    private boolean allSourcesRequireFrame() {
        for (var source : audioSources) {
            if (!source.getRequiredFrame()) {
                return false;
            }
        }
        return true;
    }

    public long getPlaytime() {
        var currentPlaytime = playtime;
        if (stream == null || audioSourceCount == 0) {
            return -1;
        }
        return currentPlaytime;
    }

    public boolean isEnded() {
        return ended;
    }
}
