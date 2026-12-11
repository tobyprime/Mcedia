package top.tobyprime.mcedia_core.client.compat;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.player.config.Configs;
import top.tobyprime.mcedia_core.client.audio.CoalescedAudioTask;
import top.tobyprime.mcedia_core.client.audio.MinecraftSoundEngineAdapter;
import top.tobyprime.mcedia_core.client.audio.OpenAlAudioSource;
import top.tobyprime.mcedia_core.client.events.MinecraftClientEvents;

import java.lang.reflect.Method;

public final class SoundPhysicsCompat {
    private static final Logger LOGGER = LoggerFactory.getLogger(SoundPhysicsCompat.class);
    private static final ResourceLocation SOUND_ID = ResourceLocation.fromNamespaceAndPath("mcedia", "video_sound");
    private static final MinecraftSoundEngineAdapter SOUND_ENGINE = new MinecraftSoundEngineAdapter();
    private static final CoalescedAudioTask PROCESS_TASK = new CoalescedAudioTask();

    private static volatile Method processSoundMethod;
    private static volatile Object soundIdArgument;
    private static volatile boolean active;

    private SoundPhysicsCompat() {
    }

    public static void init() {
        if (!FabricLoader.getInstance().isModLoaded("sound_physics_remastered")) {
            return;
        }

        if (!resolveMethod()) {
            LOGGER.warn("SoundPhysics Remastered 存在但无法找到 processSound 方法，兼容将禁用");
            return;
        }

        MinecraftClientEvents.onPostAudioTick.addHandler(ignored -> onAudioTick());
        active = true;
        LOGGER.info("已启用物理声效兼容");
    }

    private static boolean resolveMethod() {
        Class<?> soundPhysicsClass;
        try {
            soundPhysicsClass = Class.forName("com.sonicether.soundphysics.SoundPhysics");
        } catch (ClassNotFoundException e) {
            return false;
        }

        var method = SoundPhysicsReflection.findProcessSoundMethod(soundPhysicsClass, ResourceLocation.class);
        if (method == null) {
            return false;
        }
        processSoundMethod = method;
        soundIdArgument = SoundPhysicsReflection.soundIdArgumentFor(method, SOUND_ID);
        return true;
    }

    /** 主线程：每个声音 tick 至多提交一次批次，物理声效的 EFX 调用必须在声音线程执行。 */
    private static void onAudioTick() {
        if (!Configs.PHYSICS || !active || !OpenAlAudioSource.hasActiveSources()) {
            return;
        }
        if (!PROCESS_TASK.tryMarkScheduled(MinecraftSoundEngineAdapter.taskEpoch(), System.nanoTime())) {
            return;
        }
        if (!SOUND_ENGINE.executeOnAudioThread(SoundPhysicsCompat::processActiveSources)) {
            PROCESS_TASK.cancel();
        }
    }

    /** 声音线程：与 OpenAlAudioSource 的批次串行，读取的源 ID 不会被并发删除。 */
    private static void processActiveSources() {
        PROCESS_TASK.markRunning();
        var method = processSoundMethod;
        var soundId = soundIdArgument;
        if (!Configs.PHYSICS || !active || method == null) {
            return;
        }

        for (var source : OpenAlAudioSource.getActiveSources()) {
            int sourceId = source.getSourceId();
            if (sourceId == 0) continue;

            var pos = source.getLastPosition();
            if (pos == null) continue;

            try {
                method.invoke(null, sourceId, pos.x, pos.y, pos.z, SoundSource.MASTER, soundId);
            } catch (Exception e) {
                LOGGER.error("处理物理声效异常", e);
                active = false;
                return;
            }
        }
    }
}
