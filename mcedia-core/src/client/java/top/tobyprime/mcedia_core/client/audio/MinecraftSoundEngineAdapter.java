package top.tobyprime.mcedia_core.client.audio;

import com.mojang.blaze3d.audio.Library;
import net.minecraft.client.Minecraft;
import net.minecraft.client.sounds.ChannelAccess;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundEngineExecutor;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.sounds.SoundSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia_core.client.mixin.accessor.SoundEngineAccessor;
import top.tobyprime.mcedia_core.client.mixin.accessor.SoundManagerAccessor;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 声音线程访问入口。
 * <p>
 * 所有常规路径都应使用 {@link #executeOnAudioThread(Runnable)} 异步提交；同步等待只保留带超时的兼容入口，
 * 绝不在主线程上无限期 {@code join()}：原版 {@code SoundEngine.stopAll()} 会丢弃排队任务，
 * 重载资源包、切换声卡或退出游戏时无超时等待会让客户端永久假死。
 */
public class MinecraftSoundEngineAdapter {
    private static final Logger LOGGER = LoggerFactory.getLogger(MinecraftSoundEngineAdapter.class);
    private static final String SOUND_THREAD_NAME = "Sound engine";
    /** 同步兼容入口的默认等待上限。 */
    public static final long DEFAULT_BLOCKING_TIMEOUT_MILLIS = 250L;

    /** 声音线程排队任务被丢弃（stopAll / destroy）的次数。 */
    private static volatile long taskEpoch;
    /** OpenAL 上下文被销毁（destroy / reload / 切换设备）的次数，所有 AL 对象随之失效。 */
    private static volatile long contextEpoch;

    public @Nullable ChannelAccess.ChannelHandle createStreamingHandle() {
        var soundEngine = getSoundEngine();
        if (soundEngine == null || !((SoundEngineAccessor) soundEngine).mcedia$isLoaded()) {
            return null;
        }

        var channelAccess = ((SoundEngineAccessor) soundEngine).mcedia$getChannelAccess();
        // 超时后声音线程仍可能创建出 handle：没人持有它就会永久占用流式通道池的名额，必须归还。
        // release() 会删除 AL 源，只能在声音线程执行；提交失败说明引擎已卸载，通道已随上下文销毁。
        return awaitBounded(channelAccess.createHandle(Library.Pool.STREAMING), DEFAULT_BLOCKING_TIMEOUT_MILLIS,
                handle -> executeOnAudioThread(handle::release));
    }

    public boolean executeOnAudioThread(Runnable action) {
        var executor = getExecutor();
        if (executor == null) {
            return false;
        }

        if (isAudioThread()) {
            action.run();
            return true;
        }

        try {
            executor.execute(action);
            return true;
        } catch (RuntimeException e) {
            LOGGER.debug("Failed to submit task to sound engine thread", e);
            return false;
        }
    }

    /**
     * 同步在声音线程执行并等待结果，最多等待 {@link #DEFAULT_BLOCKING_TIMEOUT_MILLIS} 毫秒。
     *
     * @return 结果；声音引擎不可用、任务被丢弃或超时时返回 {@code null}
     */
    public <T> @Nullable T executeBlockingOnAudioThread(Supplier<T> action) {
        return executeBlockingOnAudioThread(action, DEFAULT_BLOCKING_TIMEOUT_MILLIS);
    }

    /**
     * 同步在声音线程执行并等待结果，最多等待 {@code timeoutMillis} 毫秒。
     *
     * @return 结果；声音引擎不可用、任务被丢弃或超时时返回 {@code null}
     */
    public <T> @Nullable T executeBlockingOnAudioThread(Supplier<T> action, long timeoutMillis) {
        var executor = getExecutor();
        if (executor == null) {
            return null;
        }

        if (isAudioThread()) {
            return action.get();
        }

        var future = new CompletableFuture<T>();
        try {
            executor.execute(() -> {
                try {
                    future.complete(action.get());
                } catch (Throwable throwable) {
                    future.completeExceptionally(throwable);
                }
            });
        } catch (RuntimeException e) {
            LOGGER.debug("Failed to submit blocking task to sound engine thread", e);
            return null;
        }
        return awaitBounded(future, timeoutMillis);
    }

    public boolean isLoaded() {
        return getExecutor() != null;
    }

    /** 当前主音量设置；客户端尚未初始化时返回 1。 */
    public float getMasterVolume() {
        var minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.options == null) {
            return 1.0F;
        }
        return minecraft.options.getSoundSourceVolume(SoundSource.MASTER);
    }

    /** 当前任务纪元；纪元变化代表此前提交但未执行的任务已被丢弃。 */
    public static long taskEpoch() {
        return taskEpoch;
    }

    /** 当前 OpenAL 上下文纪元；纪元变化代表此前创建的 AL 源与缓冲已随上下文销毁。 */
    public static long contextEpoch() {
        return contextEpoch;
    }

    /** 由 {@code SoundEngine.stopAll()} 结束时调用：声音线程排队任务已被丢弃。 */
    public static synchronized void onPendingTasksDropped() {
        taskEpoch++;
    }

    /** 由 {@code SoundEngine.destroy()} 结束时调用：OpenAL 上下文已销毁。 */
    public static synchronized void onAudioContextDestroyed() {
        taskEpoch++;
        contextEpoch++;
    }

    static <T> @Nullable T awaitBounded(CompletableFuture<T> future, long timeoutMillis) {
        return awaitBounded(future, timeoutMillis, null);
    }

    /**
     * 有限等待结果。超时或被中断时调用方已放弃结果，若结果之后才产生（非 null），
     * 交给 {@code lateResultReclaimer} 回收，避免资源无人持有。
     */
    static <T> @Nullable T awaitBounded(CompletableFuture<T> future, long timeoutMillis,
                                         @Nullable Consumer<? super T> lateResultReclaimer) {
        try {
            return future.get(Math.max(0L, timeoutMillis), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            LOGGER.warn("Timed out after {} ms waiting for sound engine thread", timeoutMillis);
            reclaimLateResult(future, lateResultReclaimer);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reclaimLateResult(future, lateResultReclaimer);
            return null;
        } catch (ExecutionException e) {
            LOGGER.error("Sound engine task failed", e.getCause());
            return null;
        }
    }

    private static <T> void reclaimLateResult(CompletableFuture<T> future, @Nullable Consumer<? super T> reclaimer) {
        if (reclaimer == null) {
            return;
        }
        future.thenAccept(result -> {
            if (result == null) {
                return;
            }
            try {
                reclaimer.accept(result);
            } catch (RuntimeException e) {
                LOGGER.error("Failed to reclaim late sound engine result", e);
            }
        });
    }

    private static boolean isAudioThread() {
        return SOUND_THREAD_NAME.equals(Thread.currentThread().getName());
    }

    private static @Nullable SoundEngineExecutor getExecutor() {
        var soundEngine = getSoundEngine();
        if (soundEngine == null) {
            return null;
        }

        var accessor = (SoundEngineAccessor) soundEngine;
        if (!accessor.mcedia$isLoaded()) {
            return null;
        }
        return accessor.mcedia$getExecutor();
    }

    private static @Nullable SoundEngine getSoundEngine() {
        var minecraft = Minecraft.getInstance();
        if (minecraft == null) {
            return null;
        }
        SoundManager soundManager = minecraft.getSoundManager();
        if (soundManager == null) {
            return null;
        }
        return ((SoundManagerAccessor) soundManager).mcedia$getSoundEngine();
    }
}
