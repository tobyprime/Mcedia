package top.tobyprime.mcedia_core.client.audio;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 合并提交到声音线程的任务：同一时刻最多只有一个待执行的批次。
 * <p>
 * 原版 {@code SoundEngine.stopAll()} 会通过 {@code SoundEngineExecutor.shutDown()} 丢弃所有排队任务，
 * 因此除了「已排队」标记外还记录提交时的任务纪元与时间戳：纪元变化（任务被丢弃）或排队过久时允许重新提交，
 * 保证批次不会因为一次丢弃而永久停摆。重复执行批次是幂等的，所以宁可多提交也不能卡死。
 */
public final class CoalescedAudioTask {
    static final long DEFAULT_STALE_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final long staleNanos;
    private volatile long scheduledEpoch;
    private volatile long scheduledAtNanos;

    public CoalescedAudioTask() {
        this(DEFAULT_STALE_NANOS);
    }

    CoalescedAudioTask(long staleNanos) {
        this.staleNanos = staleNanos;
    }

    /**
     * @return {@code true} 表示调用方需要真正提交一次任务
     */
    public boolean tryMarkScheduled(long taskEpoch, long nowNanos) {
        if (scheduled.compareAndSet(false, true)) {
            scheduledEpoch = taskEpoch;
            scheduledAtNanos = nowNanos;
            return true;
        }

        if (scheduledEpoch != taskEpoch || nowNanos - scheduledAtNanos > staleNanos) {
            scheduledEpoch = taskEpoch;
            scheduledAtNanos = nowNanos;
            return true;
        }
        return false;
    }

    /** 任务开始执行时调用，之后的状态变化会触发新的批次。 */
    public void markRunning() {
        scheduled.set(false);
    }

    /** 提交失败（声音引擎不可用）时撤销排队标记。 */
    public void cancel() {
        scheduled.set(false);
    }

    public boolean isScheduled() {
        return scheduled.get();
    }
}
