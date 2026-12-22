package top.tobyprime.mcedia_core.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientWorldEvents;

final class ClientLevelChange {
    private ClientLevelChange() {}

    static void register(Runnable cleanup) {
        ClientWorldEvents.AFTER_CLIENT_WORLD_CHANGE.register((client, level) -> cleanup.run());
    }
}
