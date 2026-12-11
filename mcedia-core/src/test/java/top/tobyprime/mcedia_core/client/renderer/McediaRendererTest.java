package top.tobyprime.mcedia_core.client.renderer;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.DirectBufferPool;
import top.tobyprime.mcedia_core.client.player.HudScreenPeripheral;
import top.tobyprime.mcedia_core.client.player.MediaPlayerHostManager;
import top.tobyprime.mcedia_core.client.player.MediaPlayerPeripheral;
import top.tobyprime.mcedia_core.client.player.PeripheralType;
import top.tobyprime.mcedia_core.client.player.PlayerHost;

import java.lang.management.ManagementFactory;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class McediaRendererTest {
    private final McediaRenderer renderer = McediaRenderer.get();
    private final MediaPlayerHostManager manager = MediaPlayerHostManager.get();

    @BeforeEach
    void setUp() {
        manager.destroyAllHosts();
    }

    @AfterEach
    void tearDown() {
        manager.destroyAllHosts();
        DirectBufferPool.exitIdle();
    }

    @Test
    void submitHudScreensWithoutHudScreensReturnsBeforeTouchingGraphics() {
        assertEquals(0, renderer.hudScreenCount());
        // graphics 为 null：若在早退之前访问了它就会 NPE
        assertDoesNotThrow(() -> renderer.submitHudScreens(null));
    }

    @Test
    void submitHudScreensWithoutHudScreensDoesNotAllocate() {
        var bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean);
        var threadBean = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(threadBean.isThreadAllocatedMemorySupported() && threadBean.isThreadAllocatedMemoryEnabled());

        for (int i = 0; i < 1_000; i++) {
            renderer.submitHudScreens(null);
            renderer.cleanup();
        }
        // 取多轮最小值：首轮可能计入 JIT/OSR 切换带来的一次性运行时分配，与被测代码无关
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            long before = threadBean.getCurrentThreadAllocatedBytes();
            for (int i = 0; i < 100_000; i++) {
                renderer.submitHudScreens(null);
                renderer.cleanup();
            }
            allocated = Math.min(allocated, threadBean.getCurrentThreadAllocatedBytes() - before);
        }

        assertTrue(allocated < 64 * 1024, "idle HUD submit allocated " + allocated + " bytes");
    }

    @Test
    void hudScreenIsTrackedAndPrunedFromSnapshot() {
        var host = manager.createHost();
        var hud = new HudScreenPeripheral();

        renderer.registerPeripheral(host, hud);

        assertEquals(1, renderer.peripheralCount());
        assertEquals(1, renderer.hudScreenCount());
        assertEquals(0, renderer.screenCount());

        hud.close();
        renderer.cleanup();

        assertEquals(0, renderer.peripheralCount());
        assertEquals(0, renderer.hudScreenCount());
    }

    @Test
    void unregisterRemovesFromAllSnapshots() {
        var host = manager.createHost();
        var hud = new HudScreenPeripheral();
        renderer.registerPeripheral(host, hud);

        assertTrue(host.removePeripheral(hud));

        assertEquals(0, renderer.peripheralCount());
        assertEquals(0, renderer.hudScreenCount());
    }

    @Test
    void registeringOnDestroyedHostLeavesNoStaleEntry() {
        var host = manager.createHost();
        manager.destroyAllHosts();

        renderer.registerPeripheral(host, new StubPeripheral());
        renderer.registerPeripheral(host, new HudScreenPeripheral());

        assertEquals(0, host.peripheralCount());
        assertEquals(0, renderer.peripheralCount());
        assertEquals(0, renderer.hudScreenCount());
    }

    @Test
    void destroyingHostUnregistersItsPeripherals() {
        var host = manager.createHost();
        renderer.registerPeripheral(host, new HudScreenPeripheral());
        renderer.registerPeripheral(host, new StubPeripheral());
        assertEquals(2, renderer.peripheralCount());

        manager.destroyAllHosts();

        assertEquals(0, renderer.peripheralCount());
        assertEquals(0, renderer.hudScreenCount());
    }

    private static final class StubPeripheral implements MediaPlayerPeripheral {
        @Override
        public void setPlayerHost(@Nullable PlayerHost host) {
        }

        @Override
        public boolean isActive() {
            return true;
        }

        @Override
        public boolean isAlive() {
            return true;
        }

        @Override
        public double getDistance() {
            return 0;
        }

        @Override
        public PeripheralType getPeripheralType() {
            return PeripheralType.Speaker;
        }
    }
}
