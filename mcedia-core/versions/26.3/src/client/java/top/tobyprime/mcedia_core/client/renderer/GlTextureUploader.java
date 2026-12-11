package top.tobyprime.mcedia_core.client.renderer;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.opengl.GlConst;
import com.mojang.renderpearl.backend.opengl.GlStateManager;

import java.nio.ByteBuffer;

public final class GlTextureUploader implements TextureUploader {
    private static final int GL_MAP_INVALIDATE_BUFFER_BIT = 0x0008;
    private static final int GL_MAP_UNSYNCHRONIZED_BIT = 0x0020;
    private static final int GL_STREAM_DRAW = 0x88E0;
    private static final int GL_TEXTURE_BINDING_2D = 0x8069;
    private static final int GL_PIXEL_UNPACK_BUFFER_BINDING = 0x88EF;

    private final int[] pbo = new int[2];
    private boolean closed;

    public GlTextureUploader() {
        RenderSystem.assertOnRenderThread();
        this.pbo[0] = GlStateManager._glGenBuffers();
        this.pbo[1] = GlStateManager._glGenBuffers();
    }

    /**
     * Uploads a tightly packed RGBA frame. Only {@code width * height * 4} bytes starting at
     * {@code data.position()} are read; the caller's buffer position and limit are not modified.
     * The texture always receives <em>this</em> frame: the transfer reads the buffer that was just written.
     */
    @Override
    public void upload(int textureId, int width, int height, ByteBuffer data, int index) {
        RenderSystem.assertOnRenderThread();
        if (closed || width <= 0 || height <= 0) {
            return;
        }
        long bytesLong = (long) width * height * 4L;
        if (bytesLong > Integer.MAX_VALUE || data.remaining() < bytesLong) {
            return;
        }
        int bytes = (int) bytesLong;
        int writeSlot = index & 1;
        ByteBuffer pixels = data.slice(data.position(), bytes);

        // 保存调用者的纹理绑定、像素解包缓冲与解包参数，结束后原样恢复，不污染外部 GL 状态。
        int previousTexture = GlStateManager._getInteger(GL_TEXTURE_BINDING_2D);
        int previousUnpackBuffer = GlStateManager._getInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int previousRowLength = GlStateManager._getInteger(GlConst.GL_UNPACK_ROW_LENGTH);
        int previousSkipPixels = GlStateManager._getInteger(GlConst.GL_UNPACK_SKIP_PIXELS);
        int previousSkipRows = GlStateManager._getInteger(GlConst.GL_UNPACK_SKIP_ROWS);
        int previousAlignment = GlStateManager._getInteger(GlConst.GL_UNPACK_ALIGNMENT);
        try {
            // 每帧先孤立（orphan）旧存储：GPU 可能仍在从该 PBO 的旧存储做 DMA，
            // 之后的非同步映射只写入新存储，既不阻塞也不会撕裂正在传输的数据。
            GlStateManager._glBindBuffer(GlConst.GL_PIXEL_UNPACK_BUFFER, pbo[writeSlot]);
            GlStateManager._glBufferData(GlConst.GL_PIXEL_UNPACK_BUFFER, bytes, GL_STREAM_DRAW);
            int access = GlConst.GL_MAP_WRITE_BIT | GL_MAP_INVALIDATE_BUFFER_BIT | GL_MAP_UNSYNCHRONIZED_BIT;
            ByteBuffer mapped = GlStateManager._glMapBufferRange(GlConst.GL_PIXEL_UNPACK_BUFFER, 0, bytes, access);
            if (mapped != null) {
                mapped.put(pixels);
                GlStateManager._glUnmapBuffer(GlConst.GL_PIXEL_UNPACK_BUFFER);
            } else {
                GlStateManager._glBufferData(GlConst.GL_PIXEL_UNPACK_BUFFER, pixels, GL_STREAM_DRAW);
            }

            // 直接从刚写入本帧的 PBO 传输（仍绑定在 GL_PIXEL_UNPACK_BUFFER 上），纹理内容即为本帧。
            GlStateManager._bindTexture(textureId);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_ROW_LENGTH, 0);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_SKIP_PIXELS, 0);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_SKIP_ROWS, 0);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_ALIGNMENT, 4);
            GlStateManager._texSubImage2D(
                GlConst.GL_TEXTURE_2D,
                0,
                0, 0,
                width, height,
                GlConst.GL_RGBA,
                GlConst.GL_UNSIGNED_BYTE,
                0L
            );
        } finally {
            GlStateManager._pixelStore(GlConst.GL_UNPACK_ROW_LENGTH, previousRowLength);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_SKIP_PIXELS, previousSkipPixels);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_SKIP_ROWS, previousSkipRows);
            GlStateManager._pixelStore(GlConst.GL_UNPACK_ALIGNMENT, previousAlignment);
            GlStateManager._glBindBuffer(GlConst.GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
            GlStateManager._bindTexture(previousTexture);
        }
    }

    @Override
    public void close() {
        RenderSystem.assertOnRenderThread();
        if (!closed) {
            closed = true;
            // 若当前解包缓冲正是待删 PBO，删除后 GL 会自动解绑为 0；其余绑定保持不变。
            GlStateManager._glDeleteBuffers(pbo[0]);
            GlStateManager._glDeleteBuffers(pbo[1]);
        }
    }
}
