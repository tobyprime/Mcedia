package top.tobyprime.mcedia.player.internal.processors;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.stream.FrameStream;
import top.tobyprime.mcedia.api.video.MediaTexture;
import top.tobyprime.mcedia.api.video.VideoFrame;

/**
 * Selects the video frame to present on each render tick and uploads it to the bound texture.
 *
 * <p>{@link #tick(long)} runs on the render thread, so the selected frame is uploaded synchronously:
 * the texture can take its zero-copy path instead of bouncing the frame through a worker thread and a
 * full-frame staging copy. Every polled frame is closed before {@code tick} returns.
 */
public class VideoProcessor {
    private static final Logger LOGGER = LoggerFactory.getLogger(VideoProcessor.class);
    /** 呈现提前量：帧时间戳略微超前于显示时间，补偿解码/上传管线延迟，避免画面落后于音频。 */
    private static final long PRESENTATION_LEAD_US = 12_000;

    private volatile @Nullable MediaTexture texture;
    private volatile @Nullable FrameStream<VideoFrame> stream;
    private long lastClockTimeUs = Long.MIN_VALUE;
    private boolean uploadFailureLogged;

    public void bindTexture(@Nullable MediaTexture texture) {
        this.texture = texture;
        this.uploadFailureLogged = false;
    }

    public void bindStream(@Nullable FrameStream<VideoFrame> stream) {
        this.stream = stream;
        lastClockTimeUs = Long.MIN_VALUE;
    }

    /** Must be called on the render thread. */
    public void tick(long time) {
        MediaTexture tex = texture;
        if (tex != null) {
            tex.tick(time);
        }
        FrameStream<VideoFrame> currentStream = stream;
        if (currentStream == null) {
            return;
        }

        VideoFrame selectedFrame = pollBestFrameForPresentation(currentStream, presentationTargetTime(time));
        lastClockTimeUs = time;
        if (selectedFrame == null) {
            return;
        }

        try {
            if (tex != null) {
                tex.upload(selectedFrame);
            }
        } catch (RuntimeException e) {
            // 上传失败只丢弃这一帧，不能让异常打断渲染线程；同一纹理只记录一次完整堆栈以免刷屏。
            if (!uploadFailureLogged) {
                uploadFailureLogged = true;
                LOGGER.warn("Failed to upload video frame at {}us", selectedFrame.getTime(), e);
            } else {
                LOGGER.debug("Failed to upload video frame at {}us: {}", selectedFrame.getTime(), e.toString());
            }
        } finally {
            selectedFrame.close();
        }
    }

    /** 目标呈现时刻：首帧按当前时刻，之后在时钟基础上加提前量。 */
    private long presentationTargetTime(long time) {
        if (lastClockTimeUs == Long.MIN_VALUE || time <= lastClockTimeUs) {
            return time;
        }
        return time + PRESENTATION_LEAD_US;
    }

    /** 消费所有不晚于目标时刻的帧，只保留最新一帧（其余直接关闭）。 */
    private static @Nullable VideoFrame pollBestFrameForPresentation(FrameStream<VideoFrame> currentStream, long targetTime) {
        VideoFrame selected = null;
        VideoFrame frame;
        while ((frame = currentStream.poll(candidate -> candidate.getTime() <= targetTime)) != null) {
            if (selected != null) {
                selected.close();
            }
            selected = frame;
        }
        return selected;
    }
}
