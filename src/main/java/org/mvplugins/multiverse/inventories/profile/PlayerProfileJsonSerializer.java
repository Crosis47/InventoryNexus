package org.mvplugins.multiverse.inventories.profile;

import com.dumptruckman.bukkit.configuration.json.JsonConfiguration;
import net.minidev.json.parser.JSONParser;
import net.minidev.json.parser.ParseException;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.mvplugins.multiverse.inventories.profile.data.PlayerProfile;
import org.mvplugins.multiverse.inventories.profile.key.ProfileKey;
import org.mvplugins.multiverse.inventories.share.ProfileEntry;
import org.mvplugins.multiverse.inventories.share.Sharable;
import org.mvplugins.multiverse.inventories.util.DataStrings;

import java.util.LinkedHashMap;
import java.util.Map;

final class PlayerProfileJsonSerializer {

    private static final int PAYLOAD_VERSION = 1;

    static String encodeRecord(Map<String, Object> values) {
        var document = new JsonConfiguration();
        document.options().continueOnSerializationError(false);
        document.set("version", PAYLOAD_VERSION);
        document.createSection("data", values);
        return document.saveToString();
    }

    static Map<String, Object> decodeRecord(String payload) {
        var document = new JsonConfiguration();
        document.options().continueOnSerializationError(false);
        try {
            document.loadFromString(payload);
        } catch (InvalidConfigurationException error) {
            throw new IllegalStateException("Invalid stored profile payload", error);
        }
        ConfigurationSection data = document.getConfigurationSection("data");
        if (document.getInt("version", -1) != PAYLOAD_VERSION || data == null) {
            throw new IllegalStateException("Unsupported stored profile payload");
        }
        return sectionMap(data);
    }

    static Map<String, Object> sectionMap(ConfigurationSection section) {
        var values = new LinkedHashMap<String, Object>();
        section.getValues(false).forEach((key, value) ->
                values.put(key, value instanceof ConfigurationSection nested ? sectionMap(nested) : value));
        return values;
    }

    static Map<String, Object> serialize(PlayerProfile playerProfile, Map<String, Object> previous) {
        Map<String, Object> playerData = new LinkedHashMap<>();
        Map<String, Object> jsonStats = new LinkedHashMap<>();

        for (var entry : playerProfile.getData().entrySet()) {
            Sharable sharable = entry.getKey();
            Object sharableValue = entry.getValue();
            if (sharableValue == null) {
                continue;
            }

            var serializer = sharable.getSerializer();
            var profileEntry = sharable.getProfileEntry();
            if (serializer == null || profileEntry == null) {
                continue;
            }

            String fileTag = profileEntry.fileTag();
            Object serializedValue = serializer.serialize(sharableValue);
            if (profileEntry.isStat()) {
                jsonStats.put(fileTag, serializedValue);
            } else {
                playerData.put(fileTag, serializedValue);
            }
        }

        if (!jsonStats.isEmpty()) {
            playerData.put(DataStrings.PLAYER_STATS, jsonStats);
        }

        return previous.isEmpty() ? playerData : mergeStored(previous, playerData);
    }

    /** Replaces the known fields and retains fields this version does not handle. */
    static Map<String, Object> mergeStored(Map<String, Object> previous, Map<String, Object> replacement) {
        Map<String, Object> playerData = new LinkedHashMap<>();
        Map<String, Object> jsonStats = new LinkedHashMap<>();
        for (var entry : previous.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(DataStrings.PLAYER_STATS)) {
                readStats(entry.getValue()).forEach((tag, value) -> {
                    String key = tag.toString();
                    if (ProfileEntry.lookup(true, key) == null) {
                        jsonStats.put(key, value);
                    }
                });
            } else if (ProfileEntry.lookup(false, entry.getKey()) == null) {
                playerData.put(entry.getKey(), entry.getValue());
            }
        }
        playerData.putAll(replacement);
        readStats(playerData.remove(DataStrings.PLAYER_STATS)).forEach((key, value) -> jsonStats.put(key.toString(), value));
        if (!jsonStats.isEmpty()) {
            playerData.put(DataStrings.PLAYER_STATS, jsonStats);
        }
        return playerData;
    }

    static PlayerProfile deserialize(ProfileKey key, Map<String, Object> playerData) {
        PlayerProfile profile = PlayerProfile.newProfile(key);
        playerData.forEach((tag, value) -> {
            if (tag.equalsIgnoreCase(DataStrings.PLAYER_STATS)) {
                readStats(value).forEach((name, stat) -> {
                    if (stat != null) {
                        readSharable(profile, true, name.toString(), stat.toString());
                    }
                });
            } else if (value != null) {
                readSharable(profile, false, tag, value);
            }
        });
        return profile;
    }

    private static Map<?, ?> readStats(Object stats) {
        if (stats == null || "".equals(stats)) {
            return Map.of();
        }
        if (stats instanceof Map<?, ?> map) {
            return map;
        }
        if (stats instanceof String legacyStats) {
            try {
                Object parsed = new JSONParser(JSONParser.USE_INTEGER_STORAGE | JSONParser.ACCEPT_TAILLING_SPACE)
                        .parse(legacyStats);
                if (parsed instanceof Map<?, ?> map) {
                    return map;
                }
            } catch (ParseException error) {
                throw new IllegalStateException("Invalid legacy player stats", error);
            }
        }
        throw new IllegalStateException("Invalid player stats record");
    }

    private static void readSharable(PlayerProfile profile, boolean stat, String tag, Object value) {
        Sharable sharable = ProfileEntry.lookup(stat, tag);
        if (sharable == null) {
            return;
        }
        try {
            profile.set(sharable, sharable.getSerializer().deserialize(value));
        } catch (RuntimeException error) {
            throw new IllegalStateException("Could not decode profile field " + tag + " for " + profile, error);
        }
    }
}
