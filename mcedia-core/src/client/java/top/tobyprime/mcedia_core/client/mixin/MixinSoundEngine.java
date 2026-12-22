package top.tobyprime.mcedia_core.client.mixin;

import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.tobyprime.mcedia_core.client.audio.MinecraftSoundEngineAdapter;
import top.tobyprime.mcedia_core.client.audio.OpenAlAudioSource;
import top.tobyprime.mcedia_core.client.events.MinecraftClientEvents;

@Mixin(SoundEngine.class)
public class MixinSoundEngine  {

    @Inject(method = "tick", at=@At("HEAD"))
    public void tick(CallbackInfo info) {
        OpenAlAudioSource.retryPendingCloses();
        MinecraftClientEvents.onAudioTick.handle(null);
    }

    @Inject(method = "tick", at=@At("TAIL"))
    public void postTick(CallbackInfo info) {
        MinecraftClientEvents.onPostAudioTick.handle(null);
    }

    /**
     * stopAll() 通过 SoundEngineExecutor.shutDown() 丢弃了所有排队任务（含本模组的异步批次与关闭任务），
     * 推进任务纪元让后续批次可以重新提交。
     */
    @Inject(method = "stopAll", at = @At("TAIL"))
    public void mcedia$onStopAll(CallbackInfo info) {
        MinecraftSoundEngineAdapter.onPendingTasksDropped();
    }

    /**
     * destroy() 会销毁 OpenAL 上下文（重载资源包 / 切换声卡 / 退出游戏），所有 AL 源与缓冲随之失效。
     */
    @Inject(method = "destroy", at = @At("TAIL"))
    public void mcedia$onDestroy(CallbackInfo info) {
        MinecraftSoundEngineAdapter.onAudioContextDestroyed();
        OpenAlAudioSource.onAudioContextDestroyed();
    }
}
