package top.tobyprime.mcedia_core.client.renderer;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import top.tobyprime.mcedia_core.client.player.HudScreenPeripheral;
import top.tobyprime.mcedia_core.client.player.MediaPlayerPeripheral;
import top.tobyprime.mcedia_core.client.player.PlayerHost;
import top.tobyprime.mcedia_core.client.player.ScreenPeripheral;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

public final class McediaRenderer {
    // 必须先于 INSTANCE 初始化：构造实例时实例字段会引用这两个空数组
    private static final ScreenPeripheral[] NO_SCREENS = new ScreenPeripheral[0];
    private static final HudScreenPeripheral[] NO_HUD_SCREENS = new HudScreenPeripheral[0];
    private static final McediaRenderer INSTANCE = new McediaRenderer();

    private final Object lock = new Object();
    private final Set<ScreenPeripheral> screens = new LinkedHashSet<>();
    private final Set<HudScreenPeripheral> hudScreens = new LinkedHashSet<>();
    private final Set<MediaPlayerPeripheral> peripherals = new LinkedHashSet<>();
    // 写时复制快照：只在 lock 内（注册/注销/清理，低频）重建；渲染与 tick 路径无锁读取。
    // 无 screen 时为共享空数组，渲染路径零分配、零加锁。
    private volatile ScreenPeripheral[] screenSnapshot = NO_SCREENS;
    private volatile HudScreenPeripheral[] hudScreenSnapshot = NO_HUD_SCREENS;
    private volatile int peripheralCount;
    private volatile @Nullable Frustum currentFrustum;

    private McediaRenderer() {
    }

    public static McediaRenderer get() {
        return INSTANCE;
    }

    public void registerPeripheral(PlayerHost host, MediaPlayerPeripheral peripheral) {
        host.addPeripheral(peripheral);
        if (!host.containsPeripheral(peripheral)) {
            return;
        }
        synchronized (lock) {
            addLocked(peripheral);
        }
        // host 可能在上面两步之间并发移除/销毁该外设（其 unregister 早于这里的 add），复查以免残留陈旧外设
        if (!host.containsPeripheral(peripheral)) {
            unregisterPeripheral(peripheral);
        }
    }

    public void unregisterPeripheral(MediaPlayerPeripheral peripheral) {
        synchronized (lock) {
            boolean changed = peripherals.remove(peripheral);
            if (peripheral instanceof ScreenPeripheral screen) {
                changed |= screens.remove(screen);
            }
            if (peripheral instanceof HudScreenPeripheral hudScreen) {
                changed |= hudScreens.remove(hudScreen);
            }
            if (changed) {
                refreshSnapshotsLocked();
            }
        }
    }

    private void addLocked(MediaPlayerPeripheral peripheral) {
        boolean changed = peripherals.add(peripheral);
        if (peripheral instanceof ScreenPeripheral screen) {
            changed |= screens.add(screen);
        }
        if (peripheral instanceof HudScreenPeripheral hudScreen) {
            changed |= hudScreens.add(hudScreen);
        }
        if (changed) {
            refreshSnapshotsLocked();
        }
    }

    private void refreshSnapshotsLocked() {
        peripheralCount = peripherals.size();
        screenSnapshot = screens.isEmpty() ? NO_SCREENS : screens.toArray(NO_SCREENS);
        hudScreenSnapshot = hudScreens.isEmpty() ? NO_HUD_SCREENS : hudScreens.toArray(NO_HUD_SCREENS);
    }

    public Set<MediaPlayerPeripheral> getPeripherals() {
        synchronized (lock) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(peripherals));
        }
    }

    public Set<MediaPlayerPeripheral> getPeripherals(PlayerHost host) {
        return host.getPeripherals();
    }

    public boolean hasActivePeripheral(PlayerHost host, top.tobyprime.mcedia_core.client.player.PeripheralType type) {
        if (!host.hasPeripherals()) {
            return false;
        }
        return host.hasActivePeripheral(type);
    }

    /** 无锁读取。 */
    public int peripheralCount() {
        return peripheralCount;
    }

    /** 无锁读取。 */
    public int screenCount() {
        return screenSnapshot.length;
    }

    /** 无锁读取。 */
    public int hudScreenCount() {
        return hudScreenSnapshot.length;
    }

    public void cleanup() {
        if (peripheralCount == 0) {
            return;
        }
        synchronized (lock) {
            boolean changed = peripherals.removeIf(peripheral -> !peripheral.isAlive());
            changed |= screens.removeIf(screen -> !screen.isAlive());
            changed |= hudScreens.removeIf(hudScreen -> !hudScreen.isAlive());
            if (changed) {
                refreshSnapshotsLocked();
            }
        }
    }

    public void setCurrentFrustum(@Nullable Frustum frustum) {
        this.currentFrustum = frustum;
    }

    public @Nullable Frustum getCurrentFrustum() {
        return currentFrustum;
    }

    public void submitScreens(PoseStack poseStack, LevelRenderState levelRenderState, SubmitNodeCollector submitNodeCollector) {
        var snapshot = screenSnapshot;
        if (snapshot.length == 0) {
            return;
        }
        var level = Minecraft.getInstance().level;
        if (level == null) {
            return;
        }
        Vec3 cameraPos = levelRenderState.cameraRenderState.pos;

        var frustum = getCurrentFrustum();
        for (var screen : snapshot) {
            if (!screen.isAlive()) {
                continue;
            }
            if (frustum != null && !screen.isVisible(frustum)) {
                continue;
            }

            var screenPos = screen.getPosition();
            var state = PlayerScreenEntityRenderer.createRenderState();
            int light = LevelRenderer.getLightCoords(level, BlockPos.containing(screenPos));
            PlayerScreenEntityRenderer.extractRenderState(screen, state, light);
            poseStack.pushPose();
            poseStack.translate(
                    screenPos.x - cameraPos.x,
                    screenPos.y - cameraPos.y,
                    screenPos.z - cameraPos.z
            );
            PlayerScreenEntityRenderer.submit(state, poseStack, submitNodeCollector, levelRenderState.cameraRenderState);
            poseStack.popPose();
        }
    }

    public void submitHudScreens(GuiGraphicsExtractor guiGraphics) {
        var hudScreens = hudScreenSnapshot;
        if (hudScreens.length == 0) {
            return;
        }
        for (var hudScreen : hudScreens) {
            if (hudScreen.isAlive()) {
                HudScreenRenderer.render(hudScreen, guiGraphics);
            }
        }
    }
}
