package org.mvplugins.multiverse.inventories.view;

import org.bukkit.Material;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Read-only catalog of vanilla item types, indexed by the first letter of their material names. */
final class CreativeItemCatalog {
    private static final int PAGE_SIZE = 45;
    static final int RETURN_TO_EDITOR = 45;
    private static final int PREVIOUS_PAGE = 47;
    private static final int LETTERS = 49;
    private static final int NEXT_PAGE = 51;

    private static final Map<Character, List<Material>> ITEMS = new TreeMap<>();

    static {
        Arrays.stream(Material.values()).filter(material -> !material.isLegacy() && !material.isAir() && material.isItem())
                .sorted(Comparator.comparing(Material::name)).forEach(material ->
                        ITEMS.computeIfAbsent(material.name().charAt(0), ignored -> new ArrayList<>()).add(material));
    }

    private Character letter;
    private int page;

    void show(Inventory top, InventoryGUIHelper gui) {
        top.clear();
        top.setItem(InventoryCommands.EXIT_SLOT, gui.exitItem(true));
        top.setItem(RETURN_TO_EDITOR, gui.createFillerItem(Material.ARROW, "Back to Inventory", "Return to the editor"));
        if (letter == null) {
            ITEMS.forEach((initial, items) -> top.setItem(initial - 'A', gui.createFillerItem(
                    Material.PAPER, initial.toString(), "Browse items beginning with " + initial)));
            top.setItem(LETTERS, gui.createFillerItem(Material.BOOK, "Creative Catalog", "Choose the first letter of an item"));
            return;
        }
        var items = ITEMS.get(letter);
        int start = page * PAGE_SIZE;
        for (int slot = 0; slot < PAGE_SIZE && start + slot < items.size(); slot++) {
            top.setItem(slot, ItemStack.of(items.get(start + slot)));
        }
        if (page > 0) {
            top.setItem(PREVIOUS_PAGE, gui.createFillerItem(Material.ARROW, "Previous Page", "Browse earlier items"));
        }
        top.setItem(LETTERS, gui.createFillerItem(Material.BOOK,
                "Items beginning with " + letter + " (" + (page + 1) + "/" + ((items.size() - 1) / PAGE_SIZE + 1) + ")",
                "Return to the letter index"));
        if (start + PAGE_SIZE < items.size()) {
            top.setItem(NEXT_PAGE, gui.createFillerItem(Material.ARROW, "Next Page", "Browse more items"));
        }
        top.setItem(53, gui.createFillerItem(Material.CHEST, "Pick an Item",
                List.of("Left-click for a stack", "Right-click for one")));
    }

    Material select(Inventory top, int slot, InventoryGUIHelper gui) {
        if (letter == null) {
            char initial = (char) ('A' + slot);
            if (slot >= 0 && slot < 26 && ITEMS.containsKey(initial)) {
                letter = initial;
                page = 0;
                show(top, gui);
            }
            return null;
        }
        var items = ITEMS.get(letter);
        int index = page * PAGE_SIZE + slot;
        if (slot >= 0 && slot < PAGE_SIZE) {
            return index < items.size() ? items.get(index) : null;
        }
        switch (slot) {
            case PREVIOUS_PAGE -> {
                if (page == 0) return null;
                page--;
            }
            case NEXT_PAGE -> {
                if ((page + 1) * PAGE_SIZE >= items.size()) return null;
                page++;
            }
            case LETTERS -> letter = null;
            default -> { return null; }
        }
        show(top, gui);
        return null;
    }
}
