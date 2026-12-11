package org.mvplugins.multiverse.inventories.history;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.inject.Inject;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.minidev.json.JSONValue;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.commands.SeasonalReset;
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.internal.command.MVCommandIssuer;
import org.mvplugins.multiverse.inventories.profile.PlayerNamesMapper;
import org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager;
import org.mvplugins.multiverse.inventories.profile.key.ContainerKey;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
import org.mvplugins.multiverse.inventories.profile.key.GlobalProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.profile.key.ProfileTypes;
import org.mvplugins.multiverse.inventories.view.InventoryCommands;
import org.mvplugins.multiverse.inventories.view.InventoryOpenRequests;
import org.mvplugins.multiverse.inventories.view.InventoryDataProvider;
import org.mvplugins.multiverse.inventories.view.ReadOnlyInventoryHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

import static org.mvplugins.multiverse.inventories.history.HistoryInventory.Section.*;

@Service
public final class InventoryAdminMenu {

    public static final int ENTRIES_PER_PAGE = 20;
    private static final int BACK = 45;
    private static final int EXIT = 46;
    private static final int DETAILS = 49;
    private static final int RESTORE = 51;
    private static final int ENDER_CHEST_BUTTON = 53;
    public static final String HISTORY_PERMISSION = "inventorynexus.history";
    private static final Comparator<Scope> SCOPE_ORDER = Comparator.comparing((Scope scope) -> scope.type() != ContainerType.GROUP)
            .thenComparing(Scope::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Scope::name);

    private final MultiverseInventories plugin;
    private final InventoryHistory history;
    private final InventoriesConfig config;
    private final PlayerNamesMapper names;
    private final InventoryDataProvider data;
    private final InventoryCommands inventories;
    private final WorldGroupManager groups;
    private final SnapshotRestore restoration;
    private final SeasonalReset seasonalReset;
    private final InventoryOpenRequests requests;
    private final Cache<UUID, CompletableFuture<PlayerProfile>> skins = Caffeine.newBuilder()
            .maximumSize(512).expireAfterWrite(Duration.ofMinutes(10)).build();

    @Inject
    InventoryAdminMenu(MultiverseInventories plugin, InventoryHistory history, InventoriesConfig config,
                       PlayerNamesMapper names, InventoryDataProvider data, InventoryCommands inventories,
                       WorldGroupManager groups, SnapshotRestore restoration, SeasonalReset seasonalReset,
                       InventoryOpenRequests requests) {
        this.plugin = plugin;
        this.history = history;
        this.config = config;
        this.names = names;
        this.data = data;
        this.inventories = inventories;
        this.groups = groups;
        this.restoration = restoration;
        this.seasonalReset = seasonalReset;
        this.requests = requests;
    }

    public void open(Player viewer, MVCommandIssuer issuer) {
        if (!Access.ADMIN.allows(viewer)) {
            issuer.sendError("You do not have permission to use the InventoryNexus admin menu.");
            return;
        }
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 27, "InventoryNexus Admin", actions, Access.ADMIN);
        menu.setItem(11, icon(Material.WRITTEN_BOOK, "Snapshot History", List.of()));
        actions.put(11, () -> {
            if (Access.HISTORY.allows(viewer)) {
                browsePlayers(viewer, 1, () -> open(viewer, issuer));
            } else {
                issuer.sendError("You do not have permission to browse snapshot history.");
            }
        });
        menu.setItem(15, icon(Material.CHEST, "Current Inventory", List.of("View or edit a player's inventory")));
        actions.put(15, () -> {
            if (Access.CURRENT.allows(viewer)) {
                browseCurrentPlayers(viewer, issuer, 1);
            } else {
                issuer.sendError("You do not have permission to view or edit current inventories.");
            }
        });
        if (Access.RESET.allows(viewer)) {
            if (seasonalReset.scheduled()) {
                menu.setItem(13, icon(Material.CLOCK, "Seasonal Reset Scheduled", List.of("Applies at the next full server restart")));
            } else {
                menu.setItem(13, icon(Material.TNT, "Seasonal Reset", List.of(seasonalReset.available()
                        ? "Review the reset for the next server restart" : "Requires active MariaDB storage")));
                actions.put(13, () -> chooseSeasonalResetOptions(viewer, issuer));
            }
        }
        exit(viewer, menu, actions, 22);
        viewer.openInventory(menu);
    }

    private void chooseSeasonalResetOptions(Player viewer, MVCommandIssuer issuer) {
        if (!Access.RESET.allows(viewer)) {
            return;
        }
        if (!seasonalReset.available()) {
            issuer.sendError(SeasonalReset.REQUIRES_MARIADB);
            return;
        }
        if (seasonalReset.scheduled()) {
            open(viewer, issuer);
            return;
        }
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 27, "Seasonal Reset Options", actions, Access.RESET);
        menu.setItem(11, icon(Material.BOOK, "Keep Advancements", List.of("Retain every player's advancement progress")));
        actions.put(11, () -> confirmSeasonalReset(viewer, issuer, false));
        menu.setItem(15, icon(Material.TNT, "Clear Advancements", List.of("Archive and clear progress for all players")));
        actions.put(15, () -> confirmSeasonalReset(viewer, issuer, true));
        button(menu, actions, 18, Material.ARROW, "Back to admin", () -> open(viewer, issuer));
        exit(viewer, menu, actions, 22);
        viewer.openInventory(menu);
    }

    private void confirmSeasonalReset(Player viewer, MVCommandIssuer issuer, boolean clearAdvancements) {
        if (seasonalReset.scheduled()) {
            open(viewer, issuer);
            return;
        }
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 27, "Confirm Seasonal Reset", actions, Access.RESET);
        menu.setItem(13, icon(Material.PAPER, "Next Full Server Restart", List.of(
                "Automatic ZIP: InventoryNexus tables, markers and pending writes",
                clearAdvancements ? "Archives and clears all server advancement progress" : "Keeps all advancement progress",
                "First login overwrites native items, position and player stats")));
        menu.setItem(11, icon(Material.RED_STAINED_GLASS_PANE, "Schedule Seasonal Reset", List.of(
                "Stop the server before applying this reset.",
                "Before restarting, keep matching copies of Minecraft player data,",
                "InventoryNexus plugin data and its MariaDB tables.",
                "A coordinated external backup is fine.")));
        actions.put(11, () -> {
            if (seasonalReset.schedule(issuer, clearAdvancements)) {
                open(viewer, issuer);
            }
        });
        button(menu, actions, 15, Material.ARROW, "Cancel", () -> chooseSeasonalResetOptions(viewer, issuer));
        exit(viewer, menu, actions, 22);
        viewer.openInventory(menu);
    }

    private void browseCurrentPlayers(Player viewer, MVCommandIssuer issuer, long page) {
        var players = new HashMap<UUID, GlobalProfileKey>();
        names.getKeys().forEach(key -> players.put(key.getPlayerUUID(), key));
        Bukkit.getOnlinePlayers().forEach(player -> players.put(player.getUniqueId(), GlobalProfileKey.of(player)));
        var choices = players.values().stream().sorted(Comparator
                        .comparing(GlobalProfileKey::getPlayerName, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(GlobalProfileKey::getPlayerUUID))
                .skip(offset(page)).limit(ENTRIES_PER_PAGE + 1)
                .map(player -> playerChoice(player.getPlayerUUID(), player.getPlayerName(),
                        () -> browseCurrentProfiles(viewer, issuer, player, () -> browseCurrentPlayers(viewer, issuer, page))))
                .toList();
        showPage(viewer, "Current inventory · Players", "No current inventory players on this page.", page, choices,
                selected -> browseCurrentPlayers(viewer, issuer, selected), () -> open(viewer, issuer), Access.CURRENT);
    }

    private void browseCurrentProfiles(Player viewer, MVCommandIssuer issuer, GlobalProfileKey player, Runnable back) {
        boolean selectMode = config.getEnableGamemodeShareHandling();
        request(viewer, data.listProfiles(player), Access.CURRENT, profiles -> {
            var scoped = new TreeMap<Scope, Map<String, CurrentProfile>>(SCOPE_ORDER);
            for (var profile : profiles) {
                if (ProfileTypes.SPECTATOR.equals(profile.getProfileType())) {
                    continue;
                }
                var recorded = new Scope(profile.getContainerType(), profile.getDataName());
                var scopes = visibleScopes(recorded);
                boolean memberWithOwnData = !scopes.contains(recorded) && data.hasWorldOwnedData(profile);
                for (var scope : scopes) {
                    var selected = profile.forContainer(ContainerKey.create(scope.type(), scope.name()));
                    var mode = selected.getProfileType().getName();
                    var choice = scoped.computeIfAbsent(scope, ignored -> new TreeMap<>())
                            .computeIfAbsent(mode, ignored -> new CurrentProfile(selected, new ArrayList<>()));
                    if (memberWithOwnData) {
                        choice.worlds().add(profile);
                    }
                }
            }
            var scopes = new TreeMap<Scope, List<ProfileChoice>>(SCOPE_ORDER);
            scoped.forEach((scope, modes) -> scopes.put(scope, modes.entrySet().stream().map(entry -> {
                var mode = entry.getKey();
                var label = selectMode ? scope.name() + " · " + words(mode) : scope.name();
                var profile = entry.getValue();
                profile.worlds().sort(Comparator.comparing(ProfileKey::getDataName, String.CASE_INSENSITIVE_ORDER));
                return new ProfileChoice(mode, previous -> openCurrentProfile(viewer, issuer, player.getPlayerName(),
                        profile, label, 1, previous));
            }).toList()));
            showScopes(viewer, player.getPlayerName(), scopes, selectMode, 1, back, Access.CURRENT);
        });
    }

    private List<Scope> visibleScopes(Scope recorded) {
        if (recorded.type() == ContainerType.WORLD) {
            var assigned = groups.getGroupsForWorld(recorded.name());
            if (!assigned.isEmpty()) {
                return assigned.stream().map(group -> new Scope(ContainerType.GROUP, group.getName())).toList();
            }
        }
        return List.of(recorded);
    }

    private void openCurrentProfile(Player viewer, MVCommandIssuer issuer, String player, CurrentProfile selection,
                                    String label, long page, Runnable back) {
        var worlds = selection.worlds();
        if (worlds.size() <= 1) {
            var key = worlds.isEmpty() ? selection.profile() : worlds.getFirst();
            openCurrentInventory(viewer, issuer, player, key, label, back);
            return;
        }
        var choices = worlds.stream().skip(offset(page)).limit(ENTRIES_PER_PAGE + 1)
                .map(world -> new Choice(Material.GRASS_BLOCK, world.getDataName(),
                        List.of("View inventory in this group world"), () ->
                        openCurrentInventory(viewer, issuer, player, world, world.getDataName() + " · " + label,
                                () -> openCurrentProfile(viewer, issuer, player, selection, label, page, back))))
                .toList();
        showPage(viewer, label + " · Choose world", "No group worlds on this page.", page, choices,
                next -> openCurrentProfile(viewer, issuer, player, selection, label, next, back), back, Access.CURRENT);
    }

    private void openCurrentInventory(Player viewer, MVCommandIssuer issuer, String player, ProfileKey profile,
                                      String label, Runnable back) {
        request(viewer, data.loadProfile(profile), Access.CURRENT, snapshot ->
                inventories.showProfile(issuer, viewer, snapshot, player, label, back));
    }

    public void browsePlayers(Player viewer, long page) {
        browsePlayers(viewer, page, null);
    }

    private void browsePlayers(Player viewer, long page, Runnable back) {
        if (!history.enabled()) {
            viewer.sendMessage(history.status());
            return;
        }
        request(viewer, history.store().listPlayers(ENTRIES_PER_PAGE + 1, offset(page)), Access.HISTORY, players -> {
            var choices = players.stream().map(player -> playerChoice(player.id(), player.name(),
                    () -> browseProfiles(viewer, player, () -> browsePlayers(viewer, page, back))))
                    .toList();
            showPage(viewer, "Inventory history · Players", "No players with inventory snapshots on this page.",
                    page, choices, selected -> browsePlayers(viewer, selected, back), back, Access.HISTORY);
        });
    }

    private static Choice playerChoice(UUID id, String name, Runnable open) {
        return new Choice(Material.PLAYER_HEAD, name, List.of(id.toString()), open, id);
    }

    private void browseProfiles(Player viewer, HistoryStore.PlayerEntry player, Runnable back) {
        request(viewer, history.store().listLayouts(player.id()), Access.HISTORY, layouts -> {
            boolean selectMode = config.getEnableGamemodeShareHandling();
            var streams = new TreeMap<Scope, Map<String, Set<String>>>(SCOPE_ORDER);
            for (var layout : layouts) {
                for (var owner : owners(layout.owners())) {
                    if (InventoryHistory.isSpectator(owner.profile())) {
                        continue;
                    }
                    for (var scope : visibleScopes(owner.scope())) {
                        streams.computeIfAbsent(scope, ignored -> new TreeMap<>())
                                .computeIfAbsent(selectMode ? owner.profile() : "", ignored -> new HashSet<>()).add(layout.stream());
                    }
                }
            }
            var scopes = new TreeMap<Scope, List<ProfileChoice>>(SCOPE_ORDER);
            streams.forEach((scope, profiles) -> scopes.put(scope, profiles.entrySet().stream().map(entry -> {
                var profile = entry.getKey();
                var label = selectMode ? scope.name() + " · " + words(profile) : scope.name();
                return new ProfileChoice(profile, previous ->
                        browseSnapshots(viewer, player, label, entry.getValue(), 1, previous));
            }).toList()));
            showScopes(viewer, player.name(), scopes, selectMode, 1, back, Access.HISTORY);
        });
    }

    private void showScopes(Player viewer, String player, Map<Scope, List<ProfileChoice>> scopes,
                            boolean selectMode, long page, Runnable back, Access access) {
        var choices = scopes.entrySet().stream().skip(offset(page)).limit(ENTRIES_PER_PAGE + 1).map(entry -> {
            var scope = entry.getKey();
            boolean group = scope.type() == ContainerType.GROUP;
            return new Choice(group ? Material.BOOKSHELF : Material.GRASS_BLOCK, scope.name(),
                    List.of(group ? "World group" : "Individual world"), () -> {
                        Runnable toScopes = () -> showScopes(viewer, player, scopes, selectMode, page, back, access);
                        var profiles = entry.getValue();
                        if (selectMode) {
                            showModes(viewer, scope, profiles, 1, toScopes, access);
                        } else {
                            profiles.getFirst().open().accept(toScopes);
                        }
                    });
        }).toList();
        showPage(viewer, player + " · Worlds and groups", "No inventory profiles found for " + player + ".",
                page, choices, selected -> showScopes(viewer, player, scopes, selectMode, selected, back, access), back, access);
    }

    private void showModes(Player viewer, Scope scope, List<ProfileChoice> profiles, long page, Runnable back, Access access) {
        var choices = profiles.stream().skip(offset(page)).limit(ENTRIES_PER_PAGE + 1).map(profile ->
                new Choice(Material.NAME_TAG, capitalize(words(profile.name())) + " profile", List.of(),
                        () -> profile.open().accept(() -> showModes(viewer, scope, profiles, page, back, access)))).toList();
        showPage(viewer, scope.name() + " · Game-mode profiles", "No game-mode profiles found for " + scope.name() + ".",
                page, choices, selected -> showModes(viewer, scope, profiles, selected, back, access), back, access);
    }

    public void browse(Player viewer, UUID target, String name, long page) {
        browseSnapshots(viewer, new HistoryStore.PlayerEntry(target, name), null, null, page, null);
    }

    private void browseSnapshots(Player viewer, HistoryStore.PlayerEntry player, String scope, Set<String> streams,
                                 long page, Runnable back) {
        var store = history.store();
        var result = streams == null
                ? store.list(player.id(), ENTRIES_PER_PAGE + 1, offset(page))
                : store.listInLayouts(player.id(), streams, ENTRIES_PER_PAGE + 1, offset(page));
        request(viewer, result, Access.HISTORY, rows -> {
            LongConsumer reload = selected -> browseSnapshots(viewer, player, scope, streams, selected, back);
            var choices = rows.stream().map(entry -> new Choice(Material.WRITTEN_BOOK, "Snapshot #" + entry.id(),
                    captureDetails(entry), () -> preview(viewer, store.find(entry.id())
                                    .thenApply(snapshot -> snapshot.filter(found -> found.entry().player().equals(player.id()))),
                            "Snapshot #" + entry.id() + " is no longer available.", () -> reload.accept(page))))
                    .toList();
            String title = scope == null ? player.name() : scope;
            if (scope == null && !rows.isEmpty()) {
                title = rows.getFirst().name();
            }
            showPage(viewer, "Snapshots · " + title,
                    "No inventory snapshots found for " + player.name() + " on page " + page + ".", page, choices, reload, back, Access.HISTORY);
        });
    }

    private void showPage(Player viewer, String title, String empty, long page, List<Choice> choices,
                          LongConsumer reload, Runnable back, Access access) {
        if (choices.isEmpty()) {
            viewer.sendMessage(empty);
            return;
        }

        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 36, title, actions, access);
        for (int slot = 0; slot < Math.min(ENTRIES_PER_PAGE, choices.size()); slot++) {
            var choice = choices.get(slot);
            menu.setItem(slot, icon(choice.material(), choice.title(), choice.lore()));
            actions.put(slot, choice.select());
            if (choice.skinOwner() != null) {
                showSkin(viewer, menu, slot, choice.skinOwner(), access);
            }
        }
        menu.setItem(31, icon(Material.BOOK, "Page " + page, List.of()));
        if (page > 1) {
            button(menu, actions, 27, Material.ARROW, "Previous page", () -> reload.accept(page - 1));
        }
        if (back != null) {
            button(menu, actions, 29, Material.OAK_DOOR, "Back", back);
        }
        if (choices.size() > ENTRIES_PER_PAGE) {
            button(menu, actions, 35, Material.ARROW, "Next page", () -> reload.accept(page + 1));
        }
        exit(viewer, menu, actions, 33);
        viewer.openInventory(menu);
    }

    private void showSkin(Player viewer, Inventory menu, int slot, UUID owner, Access access) {
        var online = Bukkit.getPlayer(owner);
        if (online != null) {
            var profile = online.getPlayerProfile();
            if (profile.getTextures().getSkin() != null) {
                skins.put(owner, CompletableFuture.completedFuture(profile));
                setSkin(menu, slot, profile);
                return;
            }
        }

        // The page opens immediately while Paper resolves missing textures by UUID.
        skins.get(owner, id -> Bukkit.createProfile(id).update()).whenComplete((profile, failure) -> {
            if (failure == null && profile != null && owner.equals(profile.getId()) && plugin.isEnabled()) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (viewer.isOnline() && viewer.getOpenInventory().getTopInventory().getHolder() == menu.getHolder()
                            && access.allows(viewer) && profile.getTextures().getSkin() != null) {
                        setSkin(menu, slot, profile);
                    }
                });
            }
        });
    }

    private static void setSkin(Inventory menu, int slot, PlayerProfile profile) {
        var head = menu.getItem(slot);
        if (head != null && head.editMeta(SkullMeta.class, meta -> meta.setPlayerProfile(profile))) {
            menu.setItem(slot, head);
        }
    }

    private static long offset(long page) {
        return (page - 1) * ENTRIES_PER_PAGE;
    }

    public void preview(Player viewer, CompletableFuture<Optional<HistoryStore.Snapshot>> result, String missing) {
        preview(viewer, result, missing, null);
    }

    private void preview(Player viewer, CompletableFuture<Optional<HistoryStore.Snapshot>> result, String missing, Runnable back) {
        request(viewer, result, Access.HISTORY, snapshot -> {
            if (snapshot.isEmpty()) {
                viewer.sendMessage(missing);
                return;
            }
            var found = snapshot.get();
            if (InventoryHistory.isSpectator(found.entry().mode())) {
                viewer.sendMessage("Spectator snapshots are hidden from the inventory browser.");
                return;
            }
            var inventory = HistoryInventory.decode(found.formatVersion(), found.payload());
            Runnable backToList = back == null
                    ? () -> browse(viewer, found.entry().player(), found.entry().name(), 1)
                    : back;
            showInventory(viewer, found.entry(), inventory, backToList);
        });
    }

    void showInventory(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot, Runnable back) {
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 54, "Snapshot #" + entry.id() + " · " + entry.name(), actions, Access.HISTORY);
        for (int slot = 0; slot < 36; slot++) {
            // Display storage above the hotbar, as in the player's own inventory.
            menu.setItem(slot, snapshot.copyItem(INVENTORY, (slot + 9) % 36));
        }
        copyEquipment(menu, 36, snapshot, ARMOR, 3, "Helmet");
        copyEquipment(menu, 37, snapshot, ARMOR, 2, "Chestplate");
        copyEquipment(menu, 38, snapshot, ARMOR, 1, "Leggings");
        copyEquipment(menu, 39, snapshot, ARMOR, 0, "Boots");
        copyEquipment(menu, 40, snapshot, OFF_HAND, 0, "Off-hand");
        copyEquipment(menu, 41, snapshot, CURSOR, 0, "Cursor");
        menu.setItem(DETAILS, icon(Material.PAPER, "Snapshot details", previewDetails(entry, snapshot)));
        button(menu, actions, BACK, Material.ARROW, "Back to history", back);
        exit(viewer, menu, actions, EXIT);
        if (restoration.canOffer(viewer, entry, snapshot)) {
            menu.setItem(RESTORE, icon(Material.RECOVERY_COMPASS, "Restore Inventory",
                    List.of("Replace captured carried items in the player's current inventory", "Review and confirm before applying")));
            actions.put(RESTORE, () -> confirmRestore(viewer, entry, snapshot, back));
        }
        if (snapshot.hasSection(ENDER_CHEST)) {
            button(menu, actions, ENDER_CHEST_BUTTON, Material.ENDER_CHEST, "Ender chest",
                    () -> showEnderChest(viewer, entry, snapshot, back));
        }
        viewer.openInventory(menu);
    }

    private void confirmRestore(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot, Runnable back) {
        SnapshotRestore.Plan plan;
        try {
            plan = restoration.prepare(viewer, entry, snapshot);
        } catch (RuntimeException error) {
            viewer.sendMessage(SnapshotRestore.reason(error));
            return;
        }
        Runnable preview = () -> showInventory(viewer, entry, snapshot, back);
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 27, "Restore Snapshot #" + entry.id(), actions, Access.HISTORY);
        var sections = plan.sections().stream().map(section -> capitalize(words(section.name()))).toList();
        menu.setItem(13, icon(Material.PAPER, plan.target().getName() + " · " + plan.world().getName(),
                List.of("Current mode " + words(plan.mode().name()), "Captured " + entry.capturedAt(),
                        "Replace " + String.join(", ", sections), "Save a pre-restore snapshot first")));
        button(menu, actions, 15, Material.ARROW, "Cancel", preview);
        exit(viewer, menu, actions, 22);
        button(menu, actions, 11, Material.LIME_STAINED_GLASS_PANE, "Confirm Restore", () -> {
            actions.remove(11);
            actions.remove(15);
            menu.clear(15);
            menu.setItem(11, icon(Material.CLOCK, "Saving pre-restore snapshot", List.of()));
            var request = requests.begin(viewer);
            restoration.restore(viewer, plan).whenComplete((result, failure) -> {
                if (!plugin.isEnabled()) {
                    return;
                }
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!InventoryCommands.sameSession(viewer)) {
                        return;
                    }
                    if (failure != null) {
                        viewer.sendMessage("Restore stopped. " + SnapshotRestore.reason(failure));
                    } else {
                        var status = switch (result.outcome()) {
                            case UNCHANGED -> "The current inventory already matches the snapshot.";
                            case APPLIED_LIVE -> "Restored snapshot #" + entry.id() + " to " + plan.target().getName() + ".";
                            case LIVE_SAVE_DEFERRED -> "Restored snapshot #" + entry.id() + " live. Player-data saving will retry.";
                            default -> throw new IllegalStateException("Expected a live restore result");
                        };
                        viewer.sendMessage(status + " Pre-restore snapshot #" + result.backup() + " was saved.");
                    }
                    if (requests.finish(request) && Access.HISTORY.allows(viewer)) {
                        preview.run();
                    }
                });
            });
        });
        viewer.openInventory(menu);
    }

    private void showEnderChest(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot, Runnable back) {
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 36, "Ender chest · #" + entry.id(), actions, Access.HISTORY);
        for (int slot = 0; slot < 27; slot++) {
            menu.setItem(slot, snapshot.copyItem(ENDER_CHEST, slot));
        }
        menu.setItem(31, icon(Material.PAPER, "Snapshot details", previewDetails(entry, snapshot)));
        button(menu, actions, 27, Material.ARROW, "Back to inventory", () -> showInventory(viewer, entry, snapshot, back));
        exit(viewer, menu, actions, 33);
        viewer.openInventory(menu);
    }

    public void close() {
        requests.clear();
        skins.invalidateAll();
        for (var viewer : Bukkit.getOnlinePlayers()) {
            var inventory = viewer.getOpenInventory().getTopInventory();
            if (inventory != null && inventory.getHolder() instanceof ReadOnlyInventoryHolder holder
                    && holder.isInteractive()) {
                viewer.closeInventory();
            }
        }
    }

    private <T> void request(Player viewer, CompletableFuture<T> result, Access access, Consumer<T> display) {
        var request = requests.begin(viewer);
        result.whenComplete((value, failure) -> {
            if (!plugin.isEnabled()) {
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!requests.finish(request) || !access.allows(viewer)) {
                    return;
                }
                if (failure != null) {
                    viewer.sendMessage("Could not load " + access.description + ".");
                    return;
                }
                try {
                    display.accept(value);
                } catch (RuntimeException invalid) {
                    viewer.sendMessage("Could not display " + access.description + ". " + invalid.getMessage());
                }
            });
        });
    }

    private static Inventory create(Player viewer, int size, String title, Map<Integer, Runnable> actions, Access access) {
        var holder = new ReadOnlyInventoryHolder((who, slot) -> {
            if (who == viewer && access.allows(viewer)) {
                var action = actions.get(slot);
                if (action != null) {
                    action.run();
                }
            }
        });
        return Bukkit.createInventory(holder, size, Component.text(title));
    }

    private static void copyEquipment(Inventory menu, int slot, HistoryInventory snapshot, HistoryInventory.Section section,
                                      int source, String name) {
        var item = snapshot.copyItem(section, source);
        if (item == null) {
            item = icon(Material.GRAY_STAINED_GLASS_PANE, name,
                    List.of(snapshot.hasSection(section) ? "Empty" : "Not captured"));
        }
        menu.setItem(slot, item);
    }

    private static void button(Inventory menu, Map<Integer, Runnable> actions, int slot, Material material, String name, Runnable action) {
        menu.setItem(slot, icon(material, name, List.of()));
        actions.put(slot, action);
    }

    private static void exit(Player viewer, Inventory menu, Map<Integer, Runnable> actions, int slot) {
        button(menu, actions, slot, Material.BARRIER, "Exit", viewer::closeInventory);
    }

    private static ItemStack icon(Material material, String name, List<String> lore) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> {
            meta.customName(Component.text(name, NamedTextColor.GOLD).decoration(TextDecoration.ITALIC, false));
            meta.lore(lore.stream().<Component>map(line -> Component.text(line, NamedTextColor.GRAY)
                    .decoration(TextDecoration.ITALIC, false)).toList());
        });
        return item;
    }

    private static List<String> captureDetails(HistoryStore.Entry entry) {
        return List.of(entry.capturedAt().toString(), entry.world() + " · " + words(entry.mode()),
                words(entry.trigger().name()), entry.occupiedSlots() + " occupied slots");
    }

    private static List<String> previewDetails(HistoryStore.Entry entry, HistoryInventory snapshot) {
        var details = new ArrayList<>(captureDetails(entry));
        details.add("Main inventory: " + (snapshot.hasSection(INVENTORY) ? "Captured" : "Not captured"));
        details.add("Armor, off-hand, and cursor are in row 5.");
        owners(entry.owners()).forEach(owner -> details.add(words(owner.section()) + ": "
                + words(owner.scope().type().name()) + " " + owner.scope().name() + " · " + words(owner.profile())));
        return details;
    }

    private static List<Owner> owners(String layout) {
        var result = new ArrayList<Owner>();
        if (JSONValue.parse(layout) instanceof Map<?, ?> sections) {
            sections.forEach((section, value) -> {
                if (value instanceof List<?> scopes) {
                    for (Object scope : scopes) {
                        if (scope instanceof List<?> parts && parts.size() == 3
                                && parts.getFirst() instanceof String ownerType && parts.get(1) instanceof String name
                                && parts.get(2) instanceof String profile
                                && !profile.isBlank()) {
                            ContainerType type = switch (ownerType) {
                                case "GROUP" -> ContainerType.GROUP;
                                case "WORLD" -> ContainerType.WORLD;
                                default -> null;
                            };
                            if (type != null) {
                                result.add(new Owner(section.toString(), new Scope(type, name), profile));
                            }
                        }
                    }
                }
            });
        }
        return result;
    }

    private static String capitalize(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String words(String name) {
        return name.toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private record Scope(ContainerType type, String name) {
    }

    private record Owner(String section, Scope scope, String profile) {
    }

    private record ProfileChoice(String name, Consumer<Runnable> open) {
    }

    private record CurrentProfile(ProfileKey profile, List<ProfileKey> worlds) {
    }

    private enum Access {
        ADMIN("the admin menu"), HISTORY("inventory history"), CURRENT("current inventory"), RESET("seasonal reset");

        private final String description;

        Access(String description) {
            this.description = description;
        }

        boolean allows(Player viewer) {
            if (!InventoryCommands.sameSession(viewer)) {
                return false;
            }
            return switch (this) {
                case ADMIN -> hasCurrentPermission(viewer) || viewer.hasPermission(HISTORY_PERMISSION)
                        || viewer.hasPermission(SeasonalReset.PERMISSION);
                case HISTORY -> viewer.hasPermission(HISTORY_PERMISSION);
                case CURRENT -> hasCurrentPermission(viewer);
                case RESET -> viewer.hasPermission(SeasonalReset.PERMISSION);
            };
        }

        private static boolean hasCurrentPermission(Player viewer) {
            return viewer.hasPermission(InventoryCommands.VIEW_PERMISSION)
                    || viewer.hasPermission(InventoryCommands.MODIFY_PERMISSION);
        }
    }

    private record Choice(Material material, String title, List<String> lore, Runnable select, UUID skinOwner) {
        private Choice(Material material, String title, List<String> lore, Runnable select) {
            this(material, title, lore, select, null);
        }
    }
}
