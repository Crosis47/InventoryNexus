package org.mvplugins.multiverse.inventories.internal.command.queue;

import jakarta.inject.Inject;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

import java.util.HashMap;
import java.util.Map;

@Service
public final class CommandQueueManager {

    private static final int TIMEOUT_SECONDS = 30;
    private final MultiverseInventories plugin;
    private final Map<String, CommandQueuePayload> pending = new HashMap<>();

    @Inject
    CommandQueueManager(MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    public void addToQueue(CommandQueuePayload payload) {
        String key = senderKey(payload.issuer());
        var previous = pending.put(key, payload);
        if (previous != null) {
            previous.expireTask().cancel();
        }
        payload.expireTask(plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            if (pending.remove(key, payload)) {
                payload.issuer().sendInfo("Your queued command has expired.");
            }
        }, TIMEOUT_SECONDS * 20L));
        payload.issuer().sendInfo(payload.prompt());
        payload.issuer().sendInfo("Run /inventorynexus confirm " + payload.otp() + " within " + TIMEOUT_SECONDS + " seconds.");
    }

    public void confirm(MVCommandIssuer issuer, String code) {
        String key = senderKey(issuer);
        var payload = pending.get(key);
        if (payload == null || !payload.otp().equals(code)) {
            issuer.sendError("No matching command is queued for you.");
            return;
        }
        pending.remove(key);
        payload.expireTask().cancel();
        payload.action().run();
    }

    private static String senderKey(MVCommandIssuer issuer) {
        return switch (issuer.getIssuer()) {
            case Player player -> "player:" + player.getUniqueId();
            case BlockCommandSender block -> "block:" + block.getBlock().getLocation();
            default -> "sender:" + issuer.getIssuer().getName();
        };
    }
}
