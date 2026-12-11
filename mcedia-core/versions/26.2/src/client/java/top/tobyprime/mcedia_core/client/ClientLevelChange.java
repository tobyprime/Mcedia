package top.tobyprime.mcedia_core.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;

final class ClientLevelChange {
    private ClientLevelChange() {}

    static void register(Runnable cleanup) {
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client, level) -> cleanup.run());
    }
}
