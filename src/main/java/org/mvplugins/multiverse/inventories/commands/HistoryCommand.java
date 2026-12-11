package org.mvplugins.multiverse.inventories.commands;

import co.aikar.commands.InvalidCommandArgument;
import co.aikar.commands.annotation.CommandCompletion;
import co.aikar.commands.annotation.CommandPermission;
import co.aikar.commands.annotation.Default;
import co.aikar.commands.annotation.Description;
import co.aikar.commands.annotation.Subcommand;
import jakarta.inject.Inject;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.history.InventoryAdminMenu;
import org.mvplugins.multiverse.inventories.history.HistoryStore;
import org.mvplugins.multiverse.inventories.history.HistoryTrigger;
import org.mvplugins.multiverse.inventories.history.InventoryHistory;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.profile.PlayerNamesMapper;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Service
final class HistoryCommand extends InventoriesCommand {

    private static final String PERMISSION = InventoryAdminMenu.HISTORY_PERMISSION;
    private static final Pattern RELATIVE_TIME = Pattern.compile("([0-9]+)([smhd])", Pattern.CASE_INSENSITIVE);

    private final MultiverseInventories plugin;
    private final InventoryHistory history;
    private final InventoryAdminMenu menu;
    private final PlayerNamesMapper names;

    @Inject
    HistoryCommand(MultiverseInventories plugin, InventoryHistory history, InventoryAdminMenu menu, PlayerNamesMapper names) {
        this.plugin = plugin;
        this.history = history;
        this.menu = menu;
        this.names = names;
    }

    @Subcommand("history")
    @CommandPermission(PERMISSION)
    @Description("Browse inventory history by player, world group, and profile.")
    void history(MVCommandIssuer issuer) {
        if (!available(issuer)) {
            return;
        }
        var sender = issuer.getIssuer();
        if (sender instanceof Player viewer) {
            menu.browsePlayers(viewer, 1);
        } else {
            sender.sendMessage("Use inventorynexus history list <player> [page] to list snapshots from the console.");
        }
    }

    @Subcommand("history status")
    @CommandPermission(PERMISSION)
    @Description("Show inventory history status and queue counts.")
    void status(MVCommandIssuer issuer) {
        issuer.getIssuer().sendMessage(history.status());
    }

    @Subcommand("history list")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames")
    @Description("List snapshots for a player name or UUID, 20 per page.")
    void list(MVCommandIssuer issuer, String player, @Default("1") int page) {
        if (!available(issuer)) {
            return;
        }
        if (page < 1) {
            throw new InvalidCommandArgument("History pages start at 1.");
        }
        var sender = issuer.getIssuer();
        UUID target = playerId(player);
        if (sender instanceof Player viewer) {
            menu.browse(viewer, target, player, page);
            return;
        }
        int pageSize = InventoryAdminMenu.ENTRIES_PER_PAGE;
        respond(sender, history.store().list(target, pageSize, (page - 1L) * pageSize), entries -> {
            if (entries.isEmpty()) {
                sender.sendMessage("No inventory snapshots found for " + player + ".");
            } else {
                entries.forEach(entry -> sender.sendMessage(describe(entry)));
            }
        });
    }

    @Subcommand("history show")
    @CommandPermission(PERMISSION)
    @Description("Show the saved items and profile ownership for a snapshot ID.")
    void show(MVCommandIssuer issuer, long snapshotId) {
        if (!available(issuer)) {
            return;
        }
        var sender = issuer.getIssuer();
        var request = history.store().find(snapshotId);
        String missing = "No inventory snapshot found with ID " + snapshotId + ".";
        if (sender instanceof Player viewer) {
            menu.preview(viewer, request, missing);
            return;
        }
        respond(sender, request, result -> {
            if (result.isEmpty()) {
                sender.sendMessage(missing);
                return;
            }
            showSnapshot(sender, result.get());
        });
    }

    @Subcommand("history inspect")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames 30s|15m|2h|1d")
    @Description("Show a player's snapshot by time or #ID.")
    void inspect(MVCommandIssuer issuer, String player, String selector) {
        if (!available(issuer)) {
            return;
        }
        var sender = issuer.getIssuer();
        var request = select(playerId(player), selector, Instant.now());
        if (sender instanceof Player viewer) {
            menu.preview(viewer, request, snapshotMissing(player, selector));
            return;
        }
        respond(sender, request, snapshot -> {
            if (snapshot.isPresent()) {
                showSnapshot(sender, snapshot.get());
            } else {
                sender.sendMessage(snapshotMissing(player, selector));
            }
        });
    }

    @Subcommand("history compare")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@mvinvplayernames 30s|15m|2h|1d current|30s|15m|2h|1d")
    @Description("Compare a snapshot with the player's live inventory or another snapshot.")
    void compare(MVCommandIssuer issuer, String player, String from, @Default("current") String to) {
        if (!available(issuer)) {
            return;
        }
        var sender = issuer.getIssuer();
        var playerId = playerId(player);
        var now = Instant.now();
        if (to.equalsIgnoreCase("current")) {
            respond(sender, select(playerId, from, now), snapshot -> compareCurrent(sender, player, playerId, from, snapshot));
        } else {
            var snapshots = select(playerId, from, now).thenCombine(select(playerId, to, now), SnapshotPair::new);
            respond(sender, snapshots, pair -> {
                if (pair.from().isEmpty()) {
                    sender.sendMessage(snapshotMissing(player, from));
                } else if (pair.to().isEmpty()) {
                    sender.sendMessage(snapshotMissing(player, to));
                } else {
                    var before = pair.from().get();
                    var after = pair.to().get();
                    var differences = history.compare(before, after);
                    displayComparison(sender, before.entry(), describe(after.entry()), differences);
                }
            });
        }
    }

    @Subcommand("history capture")
    @CommandPermission(PERMISSION)
    @CommandCompletion("@players")
    @Description("Save a snapshot if an online player's inventory has changed.")
    void capture(MVCommandIssuer issuer, String playerName) {
        if (!available(issuer)) {
            return;
        }
        var player = Bukkit.getPlayerExact(playerName);
        if (player == null) {
            throw new InvalidCommandArgument("Player is not online: " + playerName);
        }
        var sender = issuer.getIssuer();
        respond(sender, history.capture(player, HistoryTrigger.MANUAL), id -> sender.sendMessage(id.isPresent()
                ? "Saved inventory snapshot #" + id.getAsLong() + " for " + playerName + "."
                : "No new inventory snapshot for " + playerName
                        + ". Possible reasons include unchanged data, Spectator mode, or unverified inventory ownership."));
    }

    private boolean available(MVCommandIssuer issuer) {
        if (!history.enabled()) {
            issuer.getIssuer().sendMessage(history.status());
            return false;
        }
        return true;
    }

    private void showSnapshot(CommandSender sender, HistoryStore.Snapshot snapshot) {
        var items = history.describe(snapshot);
        sender.sendMessage(describe(snapshot.entry()));
        sender.sendMessage("Profile owners " + snapshot.entry().owners());
        items.forEach(sender::sendMessage);
    }

    private void compareCurrent(CommandSender sender, String player, UUID id, String selector,
                                Optional<HistoryStore.Snapshot> snapshot) {
        if (snapshot.isEmpty()) {
            sender.sendMessage(snapshotMissing(player, selector));
            return;
        }
        var live = Bukkit.getPlayer(id);
        if (live == null || !live.isOnline()) {
            sender.sendMessage(player + " is offline. Specify a second snapshot time or #ID to compare.");
            return;
        }
        var before = snapshot.get();
        var current = history.compareWithCurrent(before, live);
        displayComparison(sender, before.entry(), "live inventory for " + current.world()
                + "  " + current.mode().toLowerCase(Locale.ROOT), current.changes());
    }

    private static void displayComparison(CommandSender sender, HistoryStore.Entry from, String to, List<String> changes) {
        sender.sendMessage("From " + describe(from));
        sender.sendMessage("To " + to);
        sender.sendMessage("Profile owners " + from.owners());
        changes.forEach(sender::sendMessage);
    }

    private CompletableFuture<Optional<HistoryStore.Snapshot>> select(UUID player, String selector, Instant now) {
        if (selector.startsWith("#")) {
            try {
                long id = Long.parseLong(selector.substring(1));
                if (id < 1) {
                    throw new NumberFormatException("Nonpositive snapshot ID");
                }
                return history.store().find(id).thenApply(result -> result.filter(snapshot -> snapshot.entry().player().equals(player)));
            } catch (NumberFormatException invalid) {
                throw new InvalidCommandArgument("Use a positive snapshot ID such as #42.");
            }
        }
        return history.store().findAtOrBefore(player, parseCutoff(selector, now));
    }

    private static String snapshotMissing(String player, String selector) {
        String criterion = selector.startsWith("#") ? " with ID " : " at or before ";
        return "No inventory snapshot for " + player + criterion + selector + ".";
    }

    static Instant parseCutoff(String selector, Instant now) {
        try {
            Instant cutoff;
            var relative = RELATIVE_TIME.matcher(selector);
            if (relative.matches()) {
                long amount = Long.parseLong(relative.group(1));
                var elapsed = switch (relative.group(2).toLowerCase(Locale.ROOT)) {
                    case "s" -> Duration.ofSeconds(amount);
                    case "m" -> Duration.ofMinutes(amount);
                    case "h" -> Duration.ofHours(amount);
                    case "d" -> Duration.ofDays(amount);
                    default -> throw new IllegalStateException("Unsupported relative history unit");
                };
                cutoff = now.minus(elapsed);
            } else {
                cutoff = Instant.parse(selector);
            }
            cutoff.toEpochMilli();
            return cutoff;
        } catch (DateTimeException | ArithmeticException | NumberFormatException invalid) {
            throw new InvalidCommandArgument("Use a time such as 15m or 2026-12-03T18:00:00Z, or a snapshot ID such as #42.");
        }
    }

    private UUID playerId(String player) {
        try {
            return UUID.fromString(player);
        } catch (IllegalArgumentException invalid) {
            return names.getKey(player).getOrElseThrow(() -> new InvalidCommandArgument("Unknown player name: " + player)).getPlayerUUID();
        }
    }

    private <T> void respond(CommandSender sender, CompletableFuture<T> result, Consumer<T> send) {
        result.whenComplete((value, failure) -> {
            if (!plugin.isEnabled()) {
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!sender.hasPermission(PERMISSION)) {
                    return;
                }
                if (sender instanceof Player player
                        && (!player.isOnline() || Bukkit.getPlayer(player.getUniqueId()) != player)) {
                    return;
                }
                if (failure != null) {
                    sender.sendMessage("Inventory history request failed. " + failure.getMessage());
                } else {
                    try {
                        send.accept(value);
                    } catch (RuntimeException invalid) {
                        sender.sendMessage("Could not complete the inventory history request. " + invalid.getMessage());
                    }
                }
            });
        });
    }

    private static String describe(HistoryStore.Entry entry) {
        return "#" + entry.id() + "  " + entry.capturedAt() + " (" + age(entry.capturedAt()) + ")  "
                + entry.name() + "  " + entry.world() + "  "
                + entry.mode().toLowerCase(Locale.ROOT) + "  " + entry.trigger().name().toLowerCase(Locale.ROOT)
                + "  " + entry.occupiedSlots() + " occupied slots";
    }

    private static String age(Instant capturedAt) {
        var elapsed = Duration.between(capturedAt, Instant.now());
        if (elapsed.isNegative()) {
            return "server timestamp is ahead";
        }
        if (elapsed.toDays() > 0) {
            return elapsed.toDays() + "d " + elapsed.toHoursPart() + "h ago";
        }
        if (elapsed.toHours() > 0) {
            return elapsed.toHours() + "h " + elapsed.toMinutesPart() + "m ago";
        }
        return elapsed.toMinutes() + "m " + elapsed.toSecondsPart() + "s ago";
    }

    private record SnapshotPair(Optional<HistoryStore.Snapshot> from, Optional<HistoryStore.Snapshot> to) {
    }
}
