package top.tobyprime.mcedia_core.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.tobyprime.mcedia.player.media_resolvers.direct.DirectMediaResolverBootstrap;
import top.tobyprime.mcedia.player.runtime.McediaExecutors;
import top.tobyprime.mcedia.runtime.NativeRuntime;
import top.tobyprime.mcedia_core.client.command.ClientCommands;
import top.tobyprime.mcedia_core.client.compat.IrisCompat;
import top.tobyprime.mcedia_core.client.compat.SoundPhysicsCompat;
import top.tobyprime.mcedia_core.client.config.PlayerConfigManager;
import top.tobyprime.mcedia_core.client.events.MinecraftClientEvents;
import top.tobyprime.mcedia_core.client.player.MediaPlayerHostManager;

public class FabricEntryPointClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger(FabricEntryPointClient.class);

    @Override
    public void onInitializeClient() {
        configureOptionalNativeDownload();
        DirectMediaResolverBootstrap.init();
        MinecraftClientEvents.init();
        ClientCommands.register();
        MinecraftClientEvents.onAudioTick.addHandler((ignored) -> MediaPlayerHostManager.get().tickAudio());

        SoundPhysicsCompat.init();
        IrisCompat.init();

        ClientLifecycleEvents.CLIENT_STARTED.register(client -> PlayerConfigManager.load());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            runSafely("save player configuration", PlayerConfigManager::save);
            runSafely("destroy media player hosts on stopping", MediaPlayerHostManager.get()::destroyAllHosts);
            McediaExecutors.shutdown();
        });
        // 断线可能在网络线程上触发；销毁 host 会关闭 GL 纹理，必须切回客户端（渲染）线程执行
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() ->
                runSafely("destroy media player hosts on disconnect", MediaPlayerHostManager.get()::onDisconnect)));
        ClientLevelChange.register(() -> runSafely("destroy media player hosts on world change",
                MediaPlayerHostManager.get()::destroyAllHosts));
    }

    // Opt-in for standalone thin distributions. Embedded natives never need a network client.
    private static void configureOptionalNativeDownload() {
        String mirrors = System.getProperty(NativeRuntime.MIRRORS_PROPERTY, "");
        if (mirrors.isBlank() || NativeRuntime.state() != NativeRuntime.State.MISSING) return;
        var loader = FabricLoader.getInstance();
        String version = loader.getModContainer("mcedia_core_runtime").orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        NativeRuntime.configure(loader.getGameDir(), version, "", System.getProperty("mcedia.native.sha256"));
        if (NativeRuntime.state() == NativeRuntime.State.MISSING) NativeRuntime.downloadAsync();
    }

    private static void runSafely(String action, Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to {}", action, e);
        }
    }
}
