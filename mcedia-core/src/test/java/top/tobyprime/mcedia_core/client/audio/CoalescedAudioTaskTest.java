package top.tobyprime.mcedia_core.client.audio;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoalescedAudioTaskTest {

    @Test
    void coalescesRepeatedSchedulingUntilTaskRuns() {
        var task = new CoalescedAudioTask(1_000L);

        assertTrue(task.tryMarkScheduled(0L, 0L));
        assertFalse(task.tryMarkScheduled(0L, 10L));
        assertFalse(task.tryMarkScheduled(0L, 20L));

        task.markRunning();
        assertTrue(task.tryMarkScheduled(0L, 30L));
    }

    @Test
    void reschedulesWhenQueuedTasksWereDropped() {
        var task = new CoalescedAudioTask(1_000L);

        assertTrue(task.tryMarkScheduled(0L, 0L));
        // SoundEngine.stopAll() 丢弃了排队任务：纪元变化后必须允许重新提交，否则批次永久停摆。
        assertTrue(task.tryMarkScheduled(1L, 10L));
        assertFalse(task.tryMarkScheduled(1L, 20L));
    }

    @Test
    void reschedulesWhenQueuedTaskIsStale() {
        var task = new CoalescedAudioTask(1_000L);

        assertTrue(task.tryMarkScheduled(0L, 0L));
        assertFalse(task.tryMarkScheduled(0L, 1_000L));
        assertTrue(task.tryMarkScheduled(0L, 1_001L));
    }

    @Test
    void cancelAllowsImmediateRetry() {
        var task = new CoalescedAudioTask(1_000L);

        assertTrue(task.tryMarkScheduled(0L, 0L));
        task.cancel();
        assertFalse(task.isScheduled());
        assertTrue(task.tryMarkScheduled(0L, 1L));
    }
}
