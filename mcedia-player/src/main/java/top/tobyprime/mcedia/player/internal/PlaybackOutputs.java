package top.tobyprime.mcedia.player.internal;

import org.jetbrains.annotations.Nullable;
import top.tobyprime.mcedia.player.internal.processors.AudioProcessor;
import top.tobyprime.mcedia.player.internal.processors.VideoProcessor;

import java.util.concurrent.locks.ReentrantLock;

/**
 * 一个播放器共享的音视频输出（{@link AudioProcessor} / {@link VideoProcessor}）及其当前归属方。
 * <p>
 * 同一时刻只有归属方（当前的 {@link MediaPlayImpl}）可以改动共享输出。归属被转交后，旧的播放对象
 * （包括外部仍持有的引用、以及仍在后台执行的 close/suspend/seek/play/setSpeed/open）对共享输出的
 * 所有写操作都变成无操作，只影响它自己的解码器与时钟。
 * <p>
 * 锁顺序：{@code SingleMediaPlayer.lock → MediaPlayImpl.lock → 本类 lock → 处理器内部锁}。
 * 持有本类锁时只允许调用处理器的非阻塞方法，绝不做解码器/网络 I/O。
 */
public final class PlaybackOutputs {
    private final ReentrantLock lock = new ReentrantLock();
    private final AudioProcessor audio;
    private final VideoProcessor video;
    private volatile @Nullable Object owner;

    public PlaybackOutputs(AudioProcessor audio, VideoProcessor video) {
        this.audio = audio;
        this.video = video;
    }

    public AudioProcessor audio() {
        return audio;
    }

    public VideoProcessor video() {
        return video;
    }

    /**
     * 把共享输出转交给 {@code newOwner}（{@code null} 表示无人持有），并原子地清空旧归属方留下的流、暂停音频。
     * 返回后旧归属方对共享输出的任何写入都不再生效。
     */
    public void transferTo(@Nullable Object newOwner) {
        lock.lock();
        try {
            owner = newOwner;
            audio.bindStream(null);
            video.bindStream(null);
            audio.pause();
        } finally {
            lock.unlock();
        }
    }

    /** 无锁读取：仅用于渲染/声音线程上的 tick 与只读时钟查询，允许与转交有一次 tick 的竞态窗口。 */
    public boolean isOwnedBy(Object candidate) {
        return owner == candidate;
    }

    /** 仅当 {@code candidate} 仍是归属方时执行 {@code action}；检查与写入在同一临界区内完成。 */
    public boolean runIfOwnedBy(Object candidate, Runnable action) {
        lock.lock();
        try {
            if (owner != candidate) {
                return false;
            }
            action.run();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /** 独占输出的初始归属：不清空处理器状态。仅供 {@link MediaPlayImpl} 构造独占输出时使用。 */
    void adopt(Object initialOwner) {
        lock.lock();
        try {
            owner = initialOwner;
        } finally {
            lock.unlock();
        }
    }
}
