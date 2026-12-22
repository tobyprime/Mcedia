package top.tobyprime.mcedia.decoder.ffmpeg.mixin;

import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.FfmpegProcessImageFlags;

/**
 * 运行时关闭视频输出时跳过 {@code FFmpegFrameGrabber.processImage()}（swscale 像素转换）。
 * <p>
 * 目标方法为 JavaCV 私有方法 {@code private void processImage()}，升级 JavaCV 时需由
 * {@code MixinFFmpegFrameGrabberTargetTest} 确认签名未变。
 * 不要在此 Mixin 中新增字段或其他方法，否则会导致 debug 卡死；状态统一放在 {@link FfmpegProcessImageFlags}。
 */
@Mixin(FFmpegFrameGrabber.class)
public class MixinFFmpegFrameGrabber {
    @Inject(method = "processImage()V", at = @At("HEAD"), cancellable = true, remap = false)
    private void mcedia$skipProcessImageWhenDisabled(CallbackInfo ci) {
        if (!FfmpegProcessImageFlags.isEnableProcessImage((FFmpegFrameGrabber) (Object) this)) {
            ci.cancel();
        }
    }
}
