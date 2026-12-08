package org.mvplugins.multiverse.inventories.internal.command.queue;

import jakarta.inject.Inject;
import org.bukkit.command.BlockCommandSender;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;

import java.util.HashMap;
import java.util.Map;

@Service
public final class CommandQueueManager implements Listener {

    private static final int TIMEOUT_SECONDS = 30;
    private final MultiverseInventories plugin;
    private final Map<String, CommandQueuePayload> pending = new HashMap<>();

    @Inject
    CommandQueueManager(MultiverseInventories plugin) {
        this.plugin = plugin;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public void addToQueue(CommandQueuePayload payload) {
        String key = senderKey(payload.issuer().getIssuer());
        var previous = pending.put(key, payload);
        if (previous != null) {
            previous.expireTask().cancel();
            payload.avoidOtp(previous.otp());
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
        var sender = issuer.getIssuer();
        String key = senderKey(sender);
        var payload = pending.get(key);
        if (payload == null || !payload.otp().equals(code)) {
            issuer.sendError("No matching command is queued for you.");
            return;
        }
        pending.remove(key);
        payload.expireTask().cancel();
        if (!isCurrentSender(payload.issuer().getIssuer(), sender)) {
            issuer.sendError("Your queued command is no longer valid. Run the original command again.");
            return;
        }
        if (!payload.isAuthorized(issuer)) {
            issuer.sendError("You no longer have permission to run that queued command.");
            return;
        }
        payload.action().run();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    private void onPlayerQuit(PlayerQuitEvent event) {
        var player = event.getPlayer();
        String key = senderKey(player);
        var payload = pending.get(key);
        if (payload != null && payload.issuer().getIssuer() == player) {
            pending.remove(key);
            payload.expireTask().cancel();
        }
    }

    private static boolean isCurrentSender(CommandSender origin, CommandSender confirmingSender) {
        return switch (origin) {
            case Player player -> player == confirmingSender && player.isOnline();
            // Command blocks can receive a new sender wrapper for each dispatch. Their location is checked by senderKey.
            case BlockCommandSender ignored -> confirmingSender instanceof BlockCommandSender;
            default -> origin == confirmingSender;
        };
    }

    private static String senderKey(CommandSender sender) {
        return switch (sender) {
            case Player player -> "player:" + player.getUniqueId();
            case BlockCommandSender block -> "block:" + block.getBlock().getLocation();
            default -> "sender:" + sender.getName();
        };
    }
}
