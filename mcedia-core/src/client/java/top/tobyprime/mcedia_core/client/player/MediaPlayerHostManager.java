package top.tobyprime.mcedia_core.client.player;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.api.config.DecoderConfiguration;
import top.tobyprime.mcedia.api.decoder.metrics.DecoderMetrics;
import top.tobyprime.mcedia.api.player.PlaybackState;
import top.tobyprime.mcedia.decoder.ffmpeg.internal.DirectBufferPool;
import top.tobyprime.mcedia.player.config.Configs;
import top.tobyprime.mcedia_core.client.renderer.MediaTextureImpl;
import top.tobyprime.mcedia_core.client.renderer.McediaRenderer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class MediaPlayerHostManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(MediaPlayerHostManager.class);
    private static final MediaPlayerHostManager INSTANCE = new MediaPlayerHostManager();

    private final Object lock = new Object();
    private final Set<PlayerHost> hosts = new LinkedHashSet<>();
    private final Set<PlayerHost> pendingDestroyHosts = new LinkedHashSet<>();
    private final Map<Integer, PlayerHost> hostsById = new LinkedHashMap<>();
    private final Map<PlayerHost, Integer> hostIds = new LinkedHashMap<>();
    private int nextHostId = 1;
    /** == hosts.size()；只在 lock 内写，tick 热路径无锁读取，用于无 host 时 O(1) 早退。 */
    private volatile int liveHostCount;
    private static final int HYSTERESIS_TICKS = 60; // 1s 滞回，防止状态频繁切换
    // 销毁可能来自非渲染线程（断线/停止事件），故用并发 Map
    private final Map<PlayerHost, DecoderResidencyState> residencyStates = new ConcurrentHashMap<>();
    private final Map<PlayerHost, Integer> lastTransitionTicks = new ConcurrentHashMap<>();
    private int currentTick; // 全局帧计数器
    // 上次上报的解码器驻留计数（-1 = 尚未上报），仅在计数变化时通知 metrics
    private int lastReportedActive = -1;
    private int lastReportedThrottled = -1;
    private int lastReportedSuspended = -1;

    private MediaPlayerHostManager() {
    }

    public static MediaPlayerHostManager get() {
        return INSTANCE;
    }

    public Set<PlayerHost> getHosts() {
        synchronized (lock) {
            return Collections.unmodifiableSet(new LinkedHashSet<>(hosts));
        }
    }

    /** O(1)、无锁的 host 数量，避免为计数复制整个集合。 */
    public int hostCount() {
        return liveHostCount;
    }

    /**
     * 请求销毁并立即销毁所有 host（用于客户端停止 / 断开连接），之后解码器直接内存池进入空闲：
     * 闲置缓冲立即释放，异步关闭中的解码器晚归还的帧也会直接释放而不再入池。
     * 必须在渲染线程调用（会关闭 GL 纹理）。幂等。
     */
    public void destroyAllHosts() {
        PlayerHost[] snapshot = snapshotHosts();
        for (var host : snapshot) {
            requestDestroy(host);
        }
        drainPendingDestroyHosts();
        synchronized (lock) {
            if (hosts.isEmpty()) {
                DirectBufferPool.enterIdle();
            }
        }
    }

    /** 断开连接：销毁所有 host 并释放解码器直接内存池。 */
    public void onDisconnect() {
        destroyAllHosts();
    }

    public PlayerHost createHost() {
        return createHostInternal().host();
    }

    public PlayerHost createHost(@Nullable DecoderConfiguration decoderConfiguration) {
        return createHostInternal(decoderConfiguration).host();
    }

    public HostHandle createHostAndGetId() {
        return createHostInternal();
    }

    public HostHandle createHostAndGetId(@Nullable DecoderConfiguration decoderConfiguration) {
        return createHostInternal(decoderConfiguration);
    }

    public @Nullable PlayerHost getHostById(int hostId) {
        synchronized (lock) {
            return hostsById.get(hostId);
        }
    }

    public @Nullable Integer getHostId(PlayerHost host) {
        synchronized (lock) {
            return hostIds.get(host);
        }
    }

    public boolean assignPeripheralToHost(int hostId, MediaPlayerPeripheral peripheral) {
        synchronized (lock) {
            var host = hostsById.get(hostId);
            if (host == null) {
                LOGGER.warn("Failed to assign peripheral to unknown hostId={}", hostId);
                return false;
            }

            for (var each : hosts) {
                each.removePeripheral(peripheral);
            }
            McediaRenderer.get().registerPeripheral(host, peripheral);
            LOGGER.debug("Assigned peripheral to hostId={}", hostId);
            return true;
        }
    }

    public Map<Integer, PlayerHost> getHostsByIdSnapshot() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(hostsById));
        }
    }

    private HostHandle createHostInternal() {
        return createHostInternal(null);
    }

    private HostHandle createHostInternal(@Nullable DecoderConfiguration decoderConfiguration) {
        synchronized (lock) {
            var host = new PlayerHost(this);
            if (decoderConfiguration != null) {
                host.getPlayer().setDecoderConfiguration(decoderConfiguration);
            }
            var hostId = nextHostId++;
            boolean wasEmpty = hosts.isEmpty();
            hosts.add(host);
            liveHostCount = hosts.size();
            hostsById.put(hostId, host);
            hostIds.put(host, hostId);
            if (wasEmpty) {
                // 与 destroyHostNow 的 enterIdle 同在 lock 内，保证空闲状态与 host 数量一致
                DirectBufferPool.exitIdle();
            }
            LOGGER.info("Created media player host hostId={}", hostId);
            return new HostHandle(hostId, host);
        }
    }

    public boolean requestDestroy(PlayerHost host) {
        synchronized (lock) {
            if (!hosts.contains(host)) {
                LOGGER.debug("Ignore destroy request for unmanaged host");
                return false;
            }
            if (!host.markDestroyRequested()) {
                return true;
            }
            var hostId = hostIds.get(host);
            LOGGER.info("Destroy requested for media player host hostId={}", hostId);
            pendingDestroyHosts.add(host);
            return true;
        }
    }

    public void tickVideo(@Nullable Frustum frustum) {
        currentTick++;
        if (liveHostCount == 0) {
            // 无 host：O(1)，不加锁、不复制集合
            publishDecoderStateIfChanged(0, 0, 0);
            return;
        }

        ProfilerFiller profiler = Profiler.get();
        profiler.push("hostsVideo");

        McediaRenderer.get().cleanup();
        var snapshot = snapshotHosts();

        var candidates = new ArrayList<HostCandidate>();

        for (var host : snapshot) {
            host.cleanupPeripherals();
            if (host.isDestroyRequested() || host.isDestroyed()) {
                requestDestroy(host);
                residencyStates.remove(host);
                lastTransitionTicks.remove(host);
                continue;
            }
            host.syncRuntimeVideoDecoderState();
            if (!host.isRuntimeVideoEnabled()) continue;

            candidates.add(buildCandidate(host, frustum));
        }

        var activeCandidates = candidates.stream()
                .filter(HostCandidate::activeEligible)
                .sorted(Comparator.comparingDouble(HostCandidate::distancePriority))
                .toList();
        var activeHosts = pickHosts(activeCandidates, Configs.ACTIVE_DECODER_LIMIT);

        var throttledCandidates = candidates.stream()
                .filter(candidate -> !activeHosts.contains(candidate.host()))
                .sorted(Comparator.comparingDouble(HostCandidate::distancePriority))
                .toList();
        var throttledHosts = pickHosts(throttledCandidates, Configs.THROTTLED_DECODER_LIMIT);

        int activeCount = 0;
        int throttledCount = 0;
        int suspendedCount = 0;
        for (var candidate : candidates) {
            var host = candidate.host();
            boolean active = activeHosts.contains(host);
            boolean throttled = !active && throttledHosts.contains(host);
            var targetState = decideResidencyState(host, active, throttled);

            switch (targetState) {
                case ACTIVE -> activeCount++;
                case THROTTLED -> throttledCount++;
                case SUSPENDED -> suspendedCount++;
            }
            applyResidencyState(host, targetState, candidate.visible());
            host.tickVideo();
        }
        publishDecoderStateIfChanged(activeCount, throttledCount, suspendedCount);

        drainPendingDestroyHosts();
        profiler.pop();
    }

    /** 仅在计数变化时通知 metrics（避免每帧拼接字符串 + 解析）。仅在渲染线程调用。 */
    void publishDecoderStateIfChanged(int active, int throttled, int suspended) {
        if (active == lastReportedActive && throttled == lastReportedThrottled && suspended == lastReportedSuspended) {
            return;
        }
        lastReportedActive = active;
        lastReportedThrottled = throttled;
        lastReportedSuspended = suspended;
        DecoderMetrics.tracker().onDecoderStateChanged(active, throttled, suspended);
    }

    private static HostCandidate buildCandidate(PlayerHost host, @Nullable Frustum frustum) {
        double nearestDistanceSq = Double.POSITIVE_INFINITY;
        boolean visible = false;
        if (!host.hasPeripherals()) {
            // 空闲 host：O(1) 跳过，不复制外设集合
            return new HostCandidate(host, false, nearestDistanceSq, false);
        }
        for (var peripheral : host.getPeripherals()) {
            if (!peripheral.isActive()) {
                continue;
            }
            double distanceSq = Math.max(peripheral.getDistance(), 0.01D);
            nearestDistanceSq = Math.min(nearestDistanceSq, distanceSq);
            if (!visible && (frustum == null || peripheral.isVisible(frustum))) {
                visible = true;
            }
        }
        return new HostCandidate(
                host,
                visible,
                nearestDistanceSq,
                host.getPlaybackState() != PlaybackState.IDLE && visible
        );
    }

    private static Set<PlayerHost> pickHosts(List<HostCandidate> candidates, int limit) {
        if (limit == 0 || candidates.isEmpty()) {
            return Set.of();
        }
        int endExclusive = limit < 0 ? candidates.size() : Math.min(limit, candidates.size());
        var selected = new LinkedHashSet<PlayerHost>();
        for (int i = 0; i < endExclusive; i++) {
            selected.add(candidates.get(i).host());
        }
        return selected;
    }

    private record HostCandidate(PlayerHost host, boolean visible, double distancePriority, boolean activeEligible) {}

    private enum DecoderResidencyState {
        ACTIVE,
        THROTTLED,
        SUSPENDED
    }

    private DecoderResidencyState decideResidencyState(PlayerHost host, boolean active, boolean throttled) {
        if (active) {
            return DecoderResidencyState.ACTIVE;
        }
        if (throttled) {
            return DecoderResidencyState.THROTTLED;
        }

        var prev = residencyStates.get(host);
        if (prev == DecoderResidencyState.SUSPENDED) {
            return DecoderResidencyState.SUSPENDED;
        }

        var lastTick = lastTransitionTicks.getOrDefault(host, 0);
        if (currentTick - lastTick >= HYSTERESIS_TICKS) {
            return DecoderResidencyState.SUSPENDED;
        }
        return DecoderResidencyState.THROTTLED;
    }

    private void applyResidencyState(PlayerHost host, DecoderResidencyState state, boolean visible) {
        var prev = residencyStates.get(host);
        if (prev != state) {
            lastTransitionTicks.put(host, currentTick);
            residencyStates.put(host, state);
            switch (state) {
                case ACTIVE -> {
                    host.resumeDecoderIfNeeded();
                    host.getPlayer().setLowOverhead(false);
                }
                case THROTTLED -> {
                    host.resumeDecoderIfNeeded();
                    host.getPlayer().setLowOverhead(true);
                }
                case SUSPENDED -> {
                    host.getPlayer().setLowOverhead(true);
                    host.suspendDecoder();
                }
            }
        }

        applyTextureUploadState(host, state != DecoderResidencyState.SUSPENDED && visible, state == DecoderResidencyState.THROTTLED && visible);
    }

    /** 视锥外时直接跳过上传；可见时按 throttled 状态做 15fps 节流。 */
    private static void applyTextureUploadState(PlayerHost host, boolean visible, boolean throttled) {
        // 仅作用于已存在的纹理；不为空闲 host 创建纹理
        MediaTextureImpl tex = host.peekTexture();
        if (tex != null) {
            tex.setUploadEnabled(visible);
            tex.setUploadThrottled(visible && throttled);
        }
    }

    public void tickAudio() {
        if (liveHostCount == 0) {
            // 无 host：O(1)，不加锁、不复制集合
            return;
        }
        McediaRenderer.get().cleanup();
        var snapshot = snapshotHosts();

        for (var host : snapshot) {
            host.cleanupPeripherals();
            if (host.isDestroyRequested() || host.isDestroyed()) {
                requestDestroy(host);
                continue;
            }

            host.syncRuntimeAudioDecoderState();
            if (host.isRuntimeAudioEnabled()) {
                host.tickAudio();
            }
        }

        drainPendingDestroyHosts();
    }

    // 在锁内拍快照，避免遍历过程中集合被并发修改。
    private PlayerHost[] snapshotHosts() {
        synchronized (lock) {
            return hosts.toArray(PlayerHost[]::new);
        }
    }

    private void drainPendingDestroyHosts() {
        var snapshot = snapshotPendingDestroyHosts();
        for (var host : snapshot) {
            destroyHostNow(host);
        }
    }

    private PlayerHost[] snapshotPendingDestroyHosts() {
        synchronized (lock) {
            var snapshot = pendingDestroyHosts.toArray(PlayerHost[]::new);
            pendingDestroyHosts.clear();
            return snapshot;
        }
    }

    private void destroyHostNow(PlayerHost host) {
        Integer hostId;
        synchronized (lock) {
            if (!hosts.remove(host)) {
                pendingDestroyHosts.remove(host);
                return;
            }
            liveHostCount = hosts.size();
            hostId = hostIds.remove(host);
            if (hostId != null) {
                hostsById.remove(hostId);
            }
            pendingDestroyHosts.remove(host);
            if (hosts.isEmpty()) {
                // 最后一个 host：在销毁前进入空闲，使本次及异步关闭中晚归还的帧缓冲直接释放
                DirectBufferPool.enterIdle();
            }
        }
        residencyStates.remove(host);
        lastTransitionTicks.remove(host);
        try {
            host.destroyNow();
        } catch (RuntimeException e) {
            // 单个 host 销毁失败不能阻断其余 host 的销毁
            LOGGER.warn("Failed to destroy media player host hostId={}", hostId, e);
            return;
        }
        LOGGER.info("Destroyed media player host hostId={}", hostId);
    }

    public record HostHandle(int hostId, PlayerHost host) {
    }
}
