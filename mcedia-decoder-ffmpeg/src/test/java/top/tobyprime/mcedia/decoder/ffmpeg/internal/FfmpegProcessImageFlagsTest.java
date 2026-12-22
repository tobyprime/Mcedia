package top.tobyprime.mcedia.decoder.ffmpeg.internal;

import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FfmpegProcessImageFlagsTest {
    @Test
    void setAndRemoveFlagUsesExpectedDefaults() {
        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber("test");
        try {
            assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(grabber));

            FfmpegProcessImageFlags.setProcessImage(grabber, false);
            assertFalse(FfmpegProcessImageFlags.isEnableProcessImage(grabber));

            FfmpegProcessImageFlags.remove(grabber);
            assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(grabber));
        } finally {
            FfmpegProcessImageFlags.remove(grabber);
        }
    }

    @Test
    void reEnablingDropsTrackedEntrySoClosedGrabbersAreNotRetained() {
        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber("test");
        FFmpegFrameGrabber other = new FFmpegFrameGrabber("test");
        int before = FfmpegProcessImageFlags.trackedCount();
        try {
            FfmpegProcessImageFlags.setProcessImage(grabber, true);
            assertEquals(before, FfmpegProcessImageFlags.trackedCount());

            FfmpegProcessImageFlags.setProcessImage(grabber, false);
            assertEquals(before + 1, FfmpegProcessImageFlags.trackedCount());
            assertFalse(FfmpegProcessImageFlags.isEnableProcessImage(grabber));
            assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(other));

            FfmpegProcessImageFlags.setProcessImage(grabber, true);
            assertEquals(before, FfmpegProcessImageFlags.trackedCount());
            assertTrue(FfmpegProcessImageFlags.isEnableProcessImage(grabber));
        } finally {
            FfmpegProcessImageFlags.remove(grabber);
            FfmpegProcessImageFlags.remove(other);
        }
    }
}
