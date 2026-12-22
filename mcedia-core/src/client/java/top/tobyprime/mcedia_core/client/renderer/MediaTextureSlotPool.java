package top.tobyprime.mcedia_core.client.renderer;

import java.util.BitSet;

/**
 * Bounded pool of texture identifier slots for {@link MediaTextureImpl}.
 *
 * <p>Vanilla {@code RenderTypes} and {@link McediaRenderTypes} memoize render types per texture
 * identifier without eviction. Handing out a fresh identifier for every texture would grow those
 * caches forever, so identifiers are recycled instead: the number of distinct identifiers ever
 * created is bounded by the peak number of simultaneously live media textures.
 *
 * <p>Slots are always handed out lowest-first. A slot must only be released after the texture
 * using it has been removed from the {@code TextureManager}, so a recycled identifier never
 * points at two live textures.
 */
final class MediaTextureSlotPool {
    static final String NAMESPACE = "mcedia_core";
    private static final String PATH_PREFIX = "dynamic/media_texture_slot_";
    private static final MediaTextureSlotPool SHARED = new MediaTextureSlotPool();

    private final BitSet used = new BitSet();
    private int highWaterMark;

    static MediaTextureSlotPool shared() {
        return SHARED;
    }

    static String texturePath(int slot) {
        if (slot < 0) {
            throw new IllegalArgumentException("slot must be >= 0: " + slot);
        }
        return PATH_PREFIX + slot;
    }

    /** Acquires the lowest free slot. */
    synchronized int acquire() {
        int slot = used.nextClearBit(0);
        used.set(slot);
        if (slot + 1 > highWaterMark) {
            highWaterMark = slot + 1;
        }
        return slot;
    }

    /** Returns a slot to the pool. Negative and already-free slots are ignored, so release is idempotent. */
    synchronized void release(int slot) {
        if (slot < 0) {
            return;
        }
        used.clear(slot);
    }

    synchronized int inUse() {
        return used.cardinality();
    }

    /** Number of distinct slots (and therefore identifiers) ever handed out by this pool. */
    synchronized int highWaterMark() {
        return highWaterMark;
    }
}
