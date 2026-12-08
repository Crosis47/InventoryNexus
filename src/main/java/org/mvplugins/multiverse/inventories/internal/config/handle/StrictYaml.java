package org.mvplugins.multiverse.inventories.internal.config.handle;

import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.nodes.Tag;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Checks source entries that Bukkit's YAML conversion would otherwise discard. */
public final class StrictYaml {
    private StrictYaml() {
    }

    public static String read(Path path) throws IOException {
        String text = Files.readString(path);
        Node root;
        try {
            root = new Yaml().compose(new StringReader(text));
        } catch (YAMLException invalid) {
            throw new IllegalArgumentException(path.getFileName() + " has invalid YAML: " + invalid.getMessage(), invalid);
        }
        if (root == null || Tag.NULL.equals(root.getTag())) {
            return text;
        }
        if (!(root instanceof MappingNode mapping)) {
            throw new IllegalArgumentException(path.getFileName() + " must contain a YAML mapping");
        }
        checkKeys(mapping, path.getFileName().toString(), Collections.newSetFromMap(new IdentityHashMap<>()));
        if (entries(mapping, "").get("groups") instanceof MappingNode groups) {
            for (var entry : entries(groups, "groups").entrySet()) {
                String name = "groups." + entry.getKey();
                if (entry.getKey().contains(".")) {
                    throw new IllegalArgumentException(name + " has an invalid group name");
                }
                if (!(entry.getValue() instanceof MappingNode group)) {
                    throw new IllegalArgumentException(name + " must be a mapping");
                }
                var fields = entries(group, name);
                for (String field : new String[]{"worlds", "shares", "disabled-shares", "gamemode-shares", "spawn"}) {
                    if (fields.containsKey(field) && Tag.NULL.equals(fields.get(field).getTag())) {
                        throw new IllegalArgumentException(name + "." + field + " is empty");
                    }
                }
            }
        }
        return text;
    }

    private static void checkKeys(Node node, String path, Set<Node> visited) {
        if (!visited.add(node)) {
            return;
        }
        if (node instanceof MappingNode mapping) {
            entries(mapping, path).forEach((key, value) -> checkKeys(value, path + "." + key, visited));
        } else if (node instanceof SequenceNode sequence) {
            for (int index = 0; index < sequence.getValue().size(); index++) {
                checkKeys(sequence.getValue().get(index), path + "[" + index + "]", visited);
            }
        }
    }

    private static Map<String, Node> entries(MappingNode mapping, String path) {
        var result = new LinkedHashMap<String, Node>();
        for (var entry : mapping.getValue()) {
            if (!(entry.getKeyNode() instanceof ScalarNode key)) {
                throw new IllegalArgumentException(path + " must use scalar field names");
            }
            if (result.putIfAbsent(key.getValue(), entry.getValueNode()) != null) {
                throw new IllegalArgumentException(path + "." + key.getValue() + " is defined more than once");
            }
        }
        return result;
    }
}
