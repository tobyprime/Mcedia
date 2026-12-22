package top.tobyprime.mcedia.decoder.ffmpeg.internal;

import org.bytedeco.javacv.FFmpegFrameGrabber;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 记录哪些 grabber 需要跳过 {@code processImage()}（由 MixinFFmpegFrameGrabber 读取）。
 * <p>
 * 只保存"已禁用"的 grabber：默认启用的 grabber 不占用条目，重新启用或 {@link #remove} 时立即清掉，
 * 避免已关闭的 grabber 被静态集合长期持有。FFmpegFrameGrabber 未覆写 equals/hashCode，按实例身份匹配。
 */
public class FfmpegProcessImageFlags {
    public static ConcurrentHashMap<FFmpegFrameGrabber, Boolean> FLAGS = new ConcurrentHashMap<>();

    public static void remove(FFmpegFrameGrabber grabber) {
        FLAGS.remove(grabber);
    }

    public static void setProcessImage(FFmpegFrameGrabber grabber, boolean value) {
        if (value) {
            FLAGS.remove(grabber);
        } else {
            FLAGS.put(grabber, false);
        }
    }

    public static boolean isEnableProcessImage(FFmpegFrameGrabber grabber) {
        return FLAGS.getOrDefault(grabber, true);
    }

    static int trackedCount() {
        return FLAGS.size();
    }
}
