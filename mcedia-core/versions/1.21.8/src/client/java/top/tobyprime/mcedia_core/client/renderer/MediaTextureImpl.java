package top.tobyprime.mcedia_core.client.renderer;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetrics;
import top.tobyprime.mcedia.api.video.MediaTexture;
import top.tobyprime.mcedia.api.video.VideoFrame;
import top.tobyprime.mcedia.player.config.Configs;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MediaTextureImpl extends AbstractTexture implements MediaTexture {
    private static final Logger LOGGER = LoggerFactory.getLogger(MediaTextureImpl.class);

    private final ResourceLocation textureId;
    /** Slot leased from {@link MediaTextureSlotPool}, or {@code -1} for caller-supplied identifiers. */
    private final int slot;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean uploadScheduled = new AtomicBoolean(false);
    private final PendingFrameBuffer pendingFrames = new PendingFrameBuffer();
    private final PendingFrameBuffer.Sink flushSink = this::flushDirect;

    private GpuTexture textureA;
    private GpuTextureView viewA;
    private GpuTexture textureB;
    private GpuTextureView viewB;
    private int writeIndex;
    private volatile int currentWidth;
    private volatile int currentHeight;

    private TextureUploader uploader;
    /** 渲染线程独占；保证标识只向 TextureManager 注册一次。 */
    private boolean registered;
    /** 至少上传过一帧真实画面；占位纹理阶段为 false，尺寸查询返回 0 以免调用方把占位当成视频帧。 */
    private volatile boolean hasFrame;

    private volatile boolean uploadEnabled = true;
    private volatile boolean uploadThrottled;
    private long lastUploadTime;

    public MediaTextureImpl() {
        this(MediaTextureSlotPool.shared().acquire());
    }

    private MediaTextureImpl(int slot) {
        this(ResourceLocation.fromNamespaceAndPath(MediaTextureSlotPool.NAMESPACE, MediaTextureSlotPool.texturePath(slot)), slot);
    }

    public MediaTextureImpl(ResourceLocation textureId) {
        this(textureId, -1);
    }

    private MediaTextureImpl(ResourceLocation textureId, int slot) {
        this.textureId = textureId;
        this.slot = slot;
        try {
            ensureInitialTextures();
        } catch (RuntimeException | Error e) {
            MediaTextureSlotPool.shared().release(slot);
            throw e;
        }
    }

    /**
     * 注册一张 1x1 占位纹理，使首帧到达前即可按标识绑定；A/B 共享同一占位纹理与视图。
     * 占位不算真实帧：{@link #getTextureWidth()}/{@link #getTextureHeight()} 在首帧上传前返回 0。
     */
    private void ensureInitialTextures() {
        var device = RenderSystem.getDevice();
        int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
        GpuTexture defaultTex = device.createTexture(() -> "mcedia:" + textureId + ":default", usage, TextureFormat.RGBA8, 1, 1, 1, 1);
        GpuTextureView defaultView;
        try {
            defaultView = device.createTextureView(defaultTex);
        } catch (RuntimeException | Error e) {
            defaultTex.close();
            throw e;
        }
        this.textureA = defaultTex;
        this.textureB = defaultTex;
        this.viewA = defaultView;
        this.viewB = defaultView;
        this.texture = defaultTex;
        this.textureView = defaultView;
        this.currentWidth = 1;
        this.currentHeight = 1;
        try {
            Minecraft.getInstance().getTextureManager().register(textureId, this);
            registered = true;
        } catch (RuntimeException | Error e) {
            closeTextures();
            throw e;
        }
    }

    public ResourceLocation getTextureId() {
        return textureId;
    }

    public int getTextureWidth() {
        return hasFrame ? currentWidth : 0;
    }

    public int getTextureHeight() {
        return hasFrame ? currentHeight : 0;
    }

    public void setUploadEnabled(boolean enabled) {
        this.uploadEnabled = enabled;
    }

    public void setUploadThrottled(boolean throttled) {
        this.uploadThrottled = throttled;
    }

    @Override
    public void upload(VideoFrame frame) {
        if (closed.get() || !uploadEnabled) {
            return;
        }

        if (uploadThrottled) {
            int uploadFps = Math.max(1, Configs.LOW_OVERHEAD_UPLOAD_FPS);
            long minUploadIntervalMillis = Math.max(1L, 1000L / uploadFps);
            long now = System.currentTimeMillis();
            if (now - lastUploadTime < minUploadIntervalMillis) {
                return;
            }
            lastUploadTime = now;
        }

        int width = frame.getWidth();
        int height = frame.getHeight();
        if (width <= 0 || height <= 0) {
            LOGGER.warn("Ignore invalid video frame size {}x{} for {}", width, height, textureId);
            return;
        }

        long expectedBytesLong = (long) width * height * 4L;
        if (expectedBytesLong > Integer.MAX_VALUE) {
            LOGGER.warn("Ignore oversized video frame {}x{} for {}", width, height, textureId);
            return;
        }
        int expectedBytes = (int) expectedBytesLong;

        ByteBuffer source = frame.getBuffer();
        if (source.remaining() < expectedBytes) {
            LOGGER.warn("Ignore short video frame buffer for {}, remaining={}, expected={}", textureId, source.remaining(), expectedBytes);
            return;
        }

        // 渲染线程 + 直接缓冲：零拷贝直传，不经过中转缓冲。
        if (Minecraft.getInstance().isSameThread() && source.isDirect()) {
            flushDirect(width, height, source);
            return;
        }

        if (pendingFrames.offer(source, width, height, expectedBytes)) {
            requestFlush();
        }
    }

    @Override
    public void tick(long time) {
        if (closed.get()) {
            return;
        }
        requestFlush();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        Minecraft minecraft = Minecraft.getInstance();
        Runnable releaseTask = () -> {
            pendingFrames.close();
            closeTextures();
            try {
                minecraft.getTextureManager().release(textureId);
            } finally {
                // 只有从 TextureManager 注销后才归还槽位，保证复用的标识不会同时指向两张存活纹理。
                MediaTextureSlotPool.shared().release(slot);
            }
        };
        if (minecraft.isSameThread()) {
            releaseTask.run();
        } else {
            minecraft.execute(releaseTask);
        }
    }

    private void requestFlush() {
        Minecraft minecraft = Minecraft.getInstance();

        if (minecraft.isSameThread()) {
            flushPending();
            return;
        }

        if (uploadScheduled.compareAndSet(false, true)) {
            minecraft.execute(() -> {
                uploadScheduled.set(false);
                flushPending();
            });
        }
    }

    private void flushPending() {
        if (closed.get()) {
            return;
        }
        // 渲染线程在 drainTo 期间独占该缓冲；生产者此时写入另一块缓冲，不会覆写或释放正在上传的数据。
        pendingFrames.drainTo(flushSink);
    }

    private void flushDirect(int width, int height, ByteBuffer directBuffer) {
        if (closed.get()) {
            return;
        }
        ensureTextures(width, height);
        if (textureA == null || textureB == null) {
            return;
        }

        int bytes = width * height * 4;
        ByteBuffer pixels = directBuffer.slice(directBuffer.position(), bytes).order(directBuffer.order());

        GpuTexture writeTex = (writeIndex == 0) ? textureA : textureB;
        GpuTextureView nextReadView = (writeIndex == 0) ? viewA : viewB;

        if (writeTex instanceof GlTexture glTex && "OpenGL".equals(RenderSystem.getDevice().getBackendName())) {
            if (uploader == null) {
                uploader = new GlTextureUploader();
            }
            uploader.upload(glTex.glId(), width, height, pixels, writeIndex);
        } else {
            RenderSystem.getDevice().createCommandEncoder()
                .writeToTexture(writeTex, pixels.asIntBuffer(), NativeImage.Format.RGBA, 0, 0, 0, 0, width, height);
        }
        DecoderMetrics.tracker().onVideoFrameUploaded();

        writeIndex ^= 1;
        this.texture = writeTex;
        this.textureView = nextReadView;
        hasFrame = true;
    }

    private void ensureTextures(int width, int height) {
        // 占位纹理（A/B 共享）即使尺寸相同也要替换为真正的双缓冲。
        boolean placeholder = textureA != null && textureA == textureB;
        if (!placeholder && textureA != null && currentWidth == width && currentHeight == height) {
            return;
        }

        // 先完整创建新的 A/B 再替换、最后释放旧纹理：创建失败时旧纹理保持可用，
        // 替换过程中 this.texture/textureView 也不会指向已释放的对象。
        var device = RenderSystem.getDevice();
        int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
        GpuTexture newA = null;
        GpuTextureView newViewA = null;
        GpuTexture newB = null;
        GpuTextureView newViewB = null;
        try {
            newA = device.createTexture(() -> "mcedia:" + textureId + ":a", usage, TextureFormat.RGBA8, width, height, 1, 1);
            newViewA = device.createTextureView(newA);
            newB = device.createTexture(() -> "mcedia:" + textureId + ":b", usage, TextureFormat.RGBA8, width, height, 1, 1);
            newViewB = device.createTextureView(newB);
        } catch (RuntimeException | Error e) {
            closeTextureSet(newA, newViewA, newB, newViewB);
            throw e;
        }

        GpuTexture oldA = textureA;
        GpuTextureView oldViewA = viewA;
        GpuTexture oldB = textureB;
        GpuTextureView oldViewB = viewB;

        textureA = newA;
        viewA = newViewA;
        textureB = newB;
        viewB = newViewB;
        currentWidth = width;
        currentHeight = height;
        writeIndex = 0;

        this.texture = newB;
        this.textureView = newViewB;

        closeTextureSet(oldA, oldViewA, oldB, oldViewB);

        // 构造时已注册占位纹理；改分辨率只替换内部 GPU 纹理，TextureManager 中始终是同一对象。
        if (!registered) {
            Minecraft.getInstance().getTextureManager().register(textureId, this);
            registered = true;
        }
    }

    private void closeTextures() {
        if (uploader != null) {
            uploader.close();
            uploader = null;
        }
        // 视图只由 viewA/viewB 持有，this.textureView 始终指向其中之一，不单独关闭以免重复释放。
        hasFrame = false;
        this.texture = null;
        this.textureView = null;
        closeTextureSet(textureA, viewA, textureB, viewB);
        textureA = null;
        viewA = null;
        textureB = null;
        viewB = null;
        currentWidth = 0;
        currentHeight = 0;
    }

    /** 先关视图再关纹理；占位阶段 A/B 共享同一对象，只关闭一次。 */
    private static void closeTextureSet(GpuTexture a, GpuTextureView viewA, GpuTexture b, GpuTextureView viewB) {
        if (viewA != null) {
            viewA.close();
        }
        if (viewB != null && viewB != viewA) {
            viewB.close();
        }
        if (a != null) {
            a.close();
        }
        if (b != null && b != a) {
            b.close();
        }
    }
}
