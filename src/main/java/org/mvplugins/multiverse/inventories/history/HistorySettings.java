package org.mvplugins.multiverse.inventories.history;

import org.bukkit.configuration.file.FileConfiguration;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Set;

public record HistorySettings(boolean enabled, Duration interval, Duration retention, Duration cleanupInterval,
                              Set<HistoryTrigger> triggers) {

    public static HistorySettings read(FileConfiguration config) {
        boolean enabled = config.getBoolean("history.enabled", false);
        int seconds = config.getInt("history.snapshot-interval-seconds", 30);
        int hours = config.getInt("history.retention.snapshot-hours", 48);
        int cleanupMinutes = config.getInt("history.retention.cleanup-interval-minutes", 60);
        if (enabled && (seconds < 0 || hours < 1 || cleanupMinutes < 1)) {
            throw new IllegalArgumentException("History needs a nonnegative snapshot interval and positive retention settings");
        }
        var triggers = EnumSet.of(HistoryTrigger.PERIODIC, HistoryTrigger.MANUAL);
        add(config, triggers, HistoryTrigger.WORLD_CHANGE, "world-change");
        add(config, triggers, HistoryTrigger.GAME_MODE_CHANGE, "gamemode-change");
        add(config, triggers, HistoryTrigger.DEATH, "death");
        add(config, triggers, HistoryTrigger.DISCONNECT, "disconnect");
        add(config, triggers, HistoryTrigger.SHUTDOWN, "shutdown");
        add(config, triggers, HistoryTrigger.ADMIN_EDIT, "admin-edit");
        return new HistorySettings(enabled, Duration.ofSeconds(seconds), Duration.ofHours(hours),
                Duration.ofMinutes(cleanupMinutes), Set.copyOf(triggers));
    }

    private static void add(FileConfiguration config, Set<HistoryTrigger> triggers, HistoryTrigger trigger, String key) {
        if (config.getBoolean("history.triggers." + key, true)) {
            triggers.add(trigger);
        }
    }
}
