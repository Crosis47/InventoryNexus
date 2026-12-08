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
import org.mvplugins.multiverse.inventories.config.InventoriesConfig;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;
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
public final class HistoryMenu {

    public static final int ENTRIES_PER_PAGE = 20;
    private static final int BACK = 45;
    private static final int DETAILS = 49;
    private static final int ENDER_CHEST_BUTTON = 53;
    private static final String PERMISSION = "inventorynexus.history";

    private final MultiverseInventories plugin;
    private final InventoryHistory history;
    private final InventoriesConfig config;
    private final Map<UUID, Object> requests = new HashMap<>();
    private final Cache<UUID, CompletableFuture<PlayerProfile>> skins = Caffeine.newBuilder()
            .maximumSize(512).expireAfterWrite(Duration.ofMinutes(10)).build();

    @Inject
    HistoryMenu(MultiverseInventories plugin, InventoryHistory history, InventoriesConfig config) {
        this.plugin = plugin;
        this.history = history;
        this.config = config;
    }

    public void browsePlayers(Player viewer, long page) {
        request(viewer, history.store().listPlayers(ENTRIES_PER_PAGE + 1, offset(page)), players -> {
            var choices = players.stream().map(player -> new Choice(Material.PLAYER_HEAD, player.name(),
                    List.of(player.id().toString()), () -> browseProfiles(viewer, player, () -> browsePlayers(viewer, page)),
                    player.id()))
                    .toList();
            showPage(viewer, "Inventory history · Players", "No players with inventory snapshots on this page.",
                    page, choices, selected -> browsePlayers(viewer, selected), null);
        });
    }

    private void browseProfiles(Player viewer, HistoryStore.PlayerEntry player, Runnable back) {
        request(viewer, history.store().listLayouts(player.id()), layouts -> {
            var scopes = new TreeMap<Scope, Map<String, Set<String>>>(
                    Comparator.comparing((Scope scope) -> scope.type() != ContainerType.GROUP)
                            .thenComparing(Scope::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Scope::name));
            for (var layout : layouts) {
                for (var owner : owners(layout.owners())) {
                    scopes.computeIfAbsent(owner.scope(), ignored -> new TreeMap<>())
                            .computeIfAbsent(owner.profile(), ignored -> new HashSet<>()).add(layout.stream());
                }
            }
            showScopes(viewer, player, scopes, 1, back);
        });
    }

    private void showScopes(Player viewer, HistoryStore.PlayerEntry player, Map<Scope, Map<String, Set<String>>> scopes,
                            long page, Runnable back) {
        var choices = scopes.entrySet().stream().skip(offset(page)).limit(ENTRIES_PER_PAGE + 1).map(entry -> {
            var scope = entry.getKey();
            boolean group = scope.type() == ContainerType.GROUP;
            return new Choice(group ? Material.BOOKSHELF : Material.GRASS_BLOCK, scope.name(),
                    List.of(group ? "World group" : "Individual world"), () -> {
                        Runnable toScopes = () -> showScopes(viewer, player, scopes, page, back);
                        var profiles = entry.getValue();
                        if (config.getEnableGamemodeShareHandling()) {
                            showModes(viewer, player, scope, profiles, 1, toScopes);
                        } else {
                            var streams = new HashSet<String>();
                            profiles.values().forEach(streams::addAll);
                            browseSnapshots(viewer, player, scope.name(), streams, 1, toScopes);
                        }
                    });
        }).toList();
        showPage(viewer, player.name() + " · Worlds and groups", "No inventory profiles found for " + player.name() + ".",
                page, choices, selected -> showScopes(viewer, player, scopes, selected, back), back);
    }

    private void showModes(Player viewer, HistoryStore.PlayerEntry player, Scope scope, Map<String, Set<String>> profiles,
                           long page, Runnable back) {
        var choices = profiles.entrySet().stream().skip(offset(page)).limit(ENTRIES_PER_PAGE + 1).map(entry -> {
            String profile = entry.getKey();
            return new Choice(Material.NAME_TAG, capitalize(words(profile)) + " profile", List.of(), () ->
                    browseSnapshots(viewer, player, scope.name() + " · " + words(profile), entry.getValue(), 1,
                            () -> showModes(viewer, player, scope, profiles, page, back)));
        }).toList();
        showPage(viewer, scope.name() + " · Game-mode profiles", "No game-mode profiles found for " + scope.name() + ".",
                page, choices, selected -> showModes(viewer, player, scope, profiles, selected, back), back);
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
        request(viewer, result, rows -> {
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
                    "No inventory snapshots found for " + player.name() + " on page " + page + ".", page, choices, reload, back);
        });
    }

    private void showPage(Player viewer, String title, String empty, long page, List<Choice> choices,
                          LongConsumer reload, Runnable back) {
        if (choices.isEmpty()) {
            viewer.sendMessage(empty);
            return;
        }

        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 36, title, actions);
        for (int slot = 0; slot < Math.min(ENTRIES_PER_PAGE, choices.size()); slot++) {
            var choice = choices.get(slot);
            menu.setItem(slot, icon(choice.material(), choice.title(), choice.lore()));
            actions.put(slot, choice.select());
            if (choice.skinOwner() != null) {
                showSkin(viewer, menu, slot, choice.skinOwner());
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
        viewer.openInventory(menu);
    }

    private void showSkin(Player viewer, Inventory menu, int slot, UUID owner) {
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
                            && viewer.hasPermission(PERMISSION) && profile.getTextures().getSkin() != null) {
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
        request(viewer, result, snapshot -> {
            if (snapshot.isEmpty()) {
                viewer.sendMessage(missing);
                return;
            }
            var found = snapshot.get();
            var inventory = HistoryInventory.decode(found.formatVersion(), found.payload());
            Runnable backToList = back == null
                    ? () -> browse(viewer, found.entry().player(), found.entry().name(), 1)
                    : back;
            showInventory(viewer, found.entry(), inventory, backToList);
        });
    }

    void showInventory(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot, Runnable back) {
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 54, "Snapshot #" + entry.id() + " · " + entry.name(), actions);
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
        menu.setItem(DETAILS, icon(Material.PAPER, "Snapshot details", previewDetails(entry)));
        button(menu, actions, BACK, Material.ARROW, "Back to history", back);
        if (snapshot.hasSection(ENDER_CHEST)) {
            button(menu, actions, ENDER_CHEST_BUTTON, Material.ENDER_CHEST, "Ender chest",
                    () -> showEnderChest(viewer, entry, snapshot, back));
        }
        viewer.openInventory(menu);
    }

    private void showEnderChest(Player viewer, HistoryStore.Entry entry, HistoryInventory snapshot, Runnable back) {
        var actions = new HashMap<Integer, Runnable>();
        var menu = create(viewer, 36, "Ender chest · #" + entry.id(), actions);
        for (int slot = 0; slot < 27; slot++) {
            menu.setItem(slot, snapshot.copyItem(ENDER_CHEST, slot));
        }
        menu.setItem(31, icon(Material.PAPER, "Snapshot details", previewDetails(entry)));
        button(menu, actions, 27, Material.ARROW, "Back to inventory", () -> showInventory(viewer, entry, snapshot, back));
        viewer.openInventory(menu);
    }

    public void close() {
        requests.clear();
        skins.invalidateAll();
        if (!history.enabled()) {
            return;
        }
        for (var viewer : Bukkit.getOnlinePlayers()) {
            if (viewer.getOpenInventory().getTopInventory().getHolder() instanceof ReadOnlyInventoryHolder holder
                    && holder.isInteractive()) {
                viewer.closeInventory();
            }
        }
    }

    private <T> void request(Player viewer, CompletableFuture<T> result, Consumer<T> display) {
        var viewerId = viewer.getUniqueId();
        var origin = viewer.getOpenInventory();
        var token = new Object();
        requests.put(viewerId, token);
        result.whenComplete((value, failure) -> {
            if (!plugin.isEnabled()) {
                return;
            }
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!requests.remove(viewerId, token) || !viewer.isOnline() || !viewer.hasPermission(PERMISSION)
                        || viewer.getOpenInventory() != origin) {
                    return;
                }
                if (failure != null) {
                    viewer.sendMessage("Could not load inventory history.");
                    return;
                }
                try {
                    display.accept(value);
                } catch (RuntimeException invalid) {
                    viewer.sendMessage("Could not display inventory history. " + invalid.getMessage());
                }
            });
        });
    }

    private static Inventory create(Player viewer, int size, String title, Map<Integer, Runnable> actions) {
        var holder = new ReadOnlyInventoryHolder((who, slot) -> {
            if (who == viewer && viewer.hasPermission(PERMISSION)) {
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

    private static List<String> previewDetails(HistoryStore.Entry entry) {
        var details = new ArrayList<>(captureDetails(entry));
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

    private record Choice(Material material, String title, List<String> lore, Runnable select, UUID skinOwner) {
        private Choice(Material material, String title, List<String> lore, Runnable select) {
            this(material, title, lore, select, null);
        }
    }
}
