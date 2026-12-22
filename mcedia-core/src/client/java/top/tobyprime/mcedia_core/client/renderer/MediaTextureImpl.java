package top.tobyprime.mcedia_core.client.renderer;

import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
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

    private final Identifier textureId;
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

    private volatile boolean uploadEnabled = true;
    private volatile boolean uploadThrottled;
    private long lastUploadTime;

    public MediaTextureImpl() {
        this(MediaTextureSlotPool.shared().acquire());
    }

    private MediaTextureImpl(int slot) {
        this(Identifier.fromNamespaceAndPath(MediaTextureSlotPool.NAMESPACE, MediaTextureSlotPool.texturePath(slot)), slot);
    }

    public MediaTextureImpl(Identifier textureId) {
        this(textureId, -1);
    }

    private MediaTextureImpl(Identifier textureId, int slot) {
        this.textureId = textureId;
        this.slot = slot;
    }

    public Identifier getTextureId() {
        return textureId;
    }

    public int getTextureWidth() {
        return currentWidth;
    }

    public int getTextureHeight() {
        return currentHeight;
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
                .writeToTexture(writeTex, pixels, NativeImage.Format.RGBA, 0, 0, 0, 0, width, height);
        }
        DecoderMetrics.tracker().onVideoFrameUploaded();

        writeIndex ^= 1;
        this.texture = writeTex;
        this.textureView = nextReadView;
    }

    private void ensureTextures(int width, int height) {
        if (textureA != null && currentWidth == width && currentHeight == height) {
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
        this.sampler = RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST);

        closeTextureSet(oldA, oldViewA, oldB, oldViewB);

        // 标识在整个生命周期只注册一次；改分辨率只替换内部 GPU 纹理，TextureManager 中始终是同一对象。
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

    /** 先关视图再关纹理；同一对象（A/B 共享时）只关闭一次。 */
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
