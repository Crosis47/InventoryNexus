package org.mvplugins.multiverse.inventories.history;

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.share.Sharables;
import org.mvplugins.multiverse.inventories.util.ItemStackConverter;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class HistoryInventory {

    static final int FORMAT_VERSION = 1;
    private static final int MAX_SLOTS = 4096;

    enum Section {
        INVENTORY(1, Sharables.INVENTORY), ARMOR(2, Sharables.ARMOR), OFF_HAND(3, Sharables.OFF_HAND),
        ENDER_CHEST(4, Sharables.ENDER_CHEST), CURSOR(5, Sharables.INVENTORY);

        private final int id;
        private final Sharable<?> share;

        Section(int id, Sharable<?> share) {
            this.id = id;
            this.share = share;
        }

        Sharable<?> share() {
            return share;
        }

        private ItemStack[] read(Player player) {
            return switch (this) {
                case INVENTORY -> player.getInventory().getStorageContents();
                case ARMOR -> player.getInventory().getArmorContents();
                case OFF_HAND -> new ItemStack[]{player.getInventory().getItemInOffHand()};
                case ENDER_CHEST -> player.getEnderChest().getContents();
                case CURSOR -> new ItemStack[]{player.getItemOnCursor()};
            };
        }
    }

    private final EnumMap<Section, ItemStack[]> items;

    private HistoryInventory(EnumMap<Section, ItemStack[]> items) {
        this.items = items;
    }

    static HistoryInventory capture(Player player, Set<Section> sections) {
        var contents = new EnumMap<Section, ItemStack[]>(Section.class);
        for (Section section : sections) {
            var items = Arrays.stream(section.read(player))
                    .map(item -> ItemStackConverter.isEmptyItemStack(item) ? null : item).toArray(ItemStack[]::new);
            contents.put(section, items);
        }
        return new HistoryInventory(contents);
    }

    HistoryInventory detached() {
        var copy = new EnumMap<Section, ItemStack[]>(Section.class);
        items.forEach((section, contents) -> copy.put(section, Arrays.stream(contents)
                .map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new)));
        return new HistoryInventory(copy);
    }

    boolean hasSection(Section section) {
        return items.containsKey(section);
    }

    ItemStack copyItem(Section section, int slot) {
        var contents = items.get(section);
        return contents == null || slot >= contents.length || contents[slot] == null ? null : contents[slot].clone();
    }

    ItemStack[] copySection(Section section, int size) {
        var contents = items.get(section);
        if (contents == null || contents.length != size) {
            throw new IllegalArgumentException("This snapshot has an incompatible " + section.name().toLowerCase(Locale.ROOT) + " section.");
        }
        return Arrays.stream(contents).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }

    boolean sameSections(HistoryInventory other, Set<Section> sections) {
        return sections.stream().allMatch(section -> Arrays.equals(items.get(section), other.items.get(section)));
    }

    boolean sameItems(HistoryInventory previous) {
        return previous != null && items.keySet().equals(previous.items.keySet())
                && items.entrySet().stream().allMatch(entry -> Arrays.equals(entry.getValue(), previous.items.get(entry.getKey())));
    }

    int occupiedSlots() {
        return Math.toIntExact(items.values().stream().flatMap(Arrays::stream)
                .filter(item -> !ItemStackConverter.isEmptyItemStack(item)).count());
    }

    byte[] encode() {
        var flat = items.values().stream().flatMap(Arrays::stream).toArray(ItemStack[]::new);
        if (flat.length > MAX_SLOTS) {
            throw new IllegalArgumentException("Inventory exceeds the history snapshot slot limit");
        }
        byte[] inventory = ItemStack.serializeItemsAsBytes(flat);
        var output = ByteBuffer.allocate(1 + items.size() * (1 + Integer.BYTES) + inventory.length);
        output.put((byte) items.size());
        items.forEach((section, contents) -> output.put((byte) section.id).putInt(contents.length));
        return output.put(inventory).array();
    }

    static HistoryInventory decode(int version, byte[] payload) {
        var input = ByteBuffer.wrap(payload);
        if (version != FORMAT_VERSION || !input.hasRemaining()) {
            throw new IllegalArgumentException("Unsupported inventory history payload version " + version);
        }
        int count = Byte.toUnsignedInt(input.get());
        if (count < 1 || count > Section.values().length || input.remaining() <= count * (1 + Integer.BYTES)) {
            throw new IllegalArgumentException("Invalid inventory history section header");
        }
        var lengths = new LinkedHashMap<Section, Integer>();
        int total = 0;
        for (int i = 0; i < count; i++) {
            int id = Byte.toUnsignedInt(input.get());
            Section section = Arrays.stream(Section.values()).filter(value -> value.id == id).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown inventory history section " + id));
            int size = input.getInt();
            if (size < 0 || size > MAX_SLOTS - total || lengths.putIfAbsent(section, size) != null) {
                throw new IllegalArgumentException("Invalid inventory history section size");
            }
            total += size;
        }
        byte[] bytes = new byte[input.remaining()];
        input.get(bytes);
        var flat = ItemStack.deserializeItemsFromBytes(bytes);
        if (flat.length != total) {
            throw new IllegalArgumentException("Invalid inventory history slot count");
        }
        for (int slot = 0; slot < flat.length; slot++) {
            if (ItemStackConverter.isEmptyItemStack(flat[slot])) {
                flat[slot] = null;
            }
        }
        var contents = new EnumMap<Section, ItemStack[]>(Section.class);
        int start = 0;
        for (Map.Entry<Section, Integer> entry : lengths.entrySet()) {
            int end = start + entry.getValue();
            contents.put(entry.getKey(), Arrays.copyOfRange(flat, start, end));
            start = end;
        }
        return new HistoryInventory(contents);
    }

    List<String> describe() {
        var lines = new ArrayList<String>();
        items.forEach((section, inventory) -> {
            for (int slot = 0; slot < inventory.length; slot++) {
                ItemStack item = inventory[slot];
                if (!ItemStackConverter.isEmptyItemStack(item)) {
                    lines.add(section.name().toLowerCase(Locale.ROOT) + "[" + slot + "]  "
                            + item.getAmount() + " × " + itemLabel(item));
                }
            }
        });
        return List.copyOf(lines);
    }

    List<String> compareTo(HistoryInventory newer) {
        if (!items.keySet().equals(newer.items.keySet())) {
            throw new IllegalArgumentException("The compared inventories have different sections.");
        }
        var lines = new ArrayList<String>();
        items.forEach((section, before) -> {
            var after = newer.items.get(section);
            if (!Arrays.equals(before, after)) {
                compareSection(section.name().toLowerCase(Locale.ROOT), before, after, lines);
            }
        });
        return lines.isEmpty() ? List.of("No inventory differences.") : List.copyOf(lines);
    }

    private static void compareSection(String section, ItemStack[] before, ItemStack[] after, List<String> lines) {
        var oldAmounts = quantities(before);
        var newAmounts = quantities(after);
        if (oldAmounts.equals(newAmounts)) {
            lines.add(section + ": same items and quantities, different slot layout.");
            return;
        }

        var variants = new LinkedHashSet<>(oldAmounts.keySet());
        variants.addAll(newAmounts.keySet());
        for (var item : variants) {
            int oldAmount = oldAmounts.getOrDefault(item, 0);
            int newAmount = newAmounts.getOrDefault(item, 0);
            if (oldAmount != newAmount) {
                lines.add(section + "  " + itemLabel(item) + "  " + oldAmount + " -> " + newAmount);
            }
        }

        for (int slot = 0; slot < Math.min(before.length, after.length); slot++) {
            ItemStack oldItem = before[slot];
            ItemStack newItem = after[slot];
            if (oldItem != null && newItem != null && oldItem.getType() == newItem.getType() && !oldItem.isSimilar(newItem)) {
                lines.add(section + "[" + slot + "]  Item data differs for " + oldItem.getType().getKey() + ".");
            }
        }
    }

    private static Map<ItemStack, Integer> quantities(ItemStack[] inventory) {
        Map<ItemStack, Integer> totals = new LinkedHashMap<>();
        for (var item : inventory) {
            if (item != null) {
                totals.merge(item.asOne(), item.getAmount(), Integer::sum);
            }
        }
        return totals;
    }

    private static String itemLabel(ItemStack item) {
        var type = item.getType().getKey().toString();
        var metadata = item.getItemMeta();
        if (metadata == null) {
            return type;
        }
        var detail = new ArrayList<String>();
        if (metadata.customName() != null) {
            detail.add(PlainTextComponentSerializer.plainText().serialize(metadata.customName()).replaceAll("\\R", " "));
        }
        if (metadata instanceof Damageable damage && damage.hasDamage()) {
            detail.add("damage " + damage.getDamage());
        }
        var enchants = metadata instanceof EnchantmentStorageMeta book ? book.getStoredEnchants() : metadata.getEnchants();
        enchants.entrySet().stream().map(entry -> entry.getKey().getKey() + " " + entry.getValue())
                .sorted().forEach(detail::add);
        return detail.isEmpty() ? type : type + " (" + String.join(", ", detail) + ")";
    }
}
