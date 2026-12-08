package org.mvplugins.multiverse.inventories.internal.config.handle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.logging.Logger;

import io.github.townyadvanced.commentedconfiguration.CommentedConfiguration;
import io.vavr.control.Try;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mvplugins.multiverse.inventories.internal.config.migration.ConfigMigrator;
import org.mvplugins.multiverse.inventories.internal.config.node.CommentedNode;
import org.mvplugins.multiverse.inventories.internal.config.node.ListValueNode;
import org.mvplugins.multiverse.inventories.internal.config.node.NodeGroup;
import org.mvplugins.multiverse.inventories.internal.config.node.ValueNode;

/**
 * Configuration handle for commented YAML files.
 */
public class CommentedConfigurationHandle extends FileConfigurationHandle<CommentedConfiguration> {

    /**
     * Creates a new builder for a {@link CommentedConfigurationHandle}.
     *
     * @param configPath    The path to the config file.
     * @param nodes         The nodes.
     * @return The builder.
     */
    public static @NotNull Builder builder(@NotNull Path configPath, @NotNull NodeGroup nodes) {
        return new Builder(configPath, nodes);
    }

    protected CommentedConfigurationHandle(
            @NotNull Path configPath,
            @Nullable Logger logger,
            @NotNull NodeGroup nodes,
            @Nullable ConfigMigrator migrator) {
        super(configPath, logger, nodes, migrator);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    protected void loadConfigObject() throws IOException {
        config = new CommentedConfiguration(configPath, logger);
        if (!config.load()) {
            throw new IOException("Failed to load commented config file " + configPath
                    + ". See console for details.");
        }
    }

    /** Reads and migrates an isolated document, without invoking live node callbacks. */
    public CommentedConfigurationHandle readCandidate() throws Exception {
        var candidate = new CommentedConfigurationHandle(configPath, logger, nodes, migrator);
        candidate.config = new CommentedConfiguration(configPath, logger);
        if (!Files.notExists(configPath)) {
            try {
                candidate.config.loadFromString(StrictYaml.read(configPath));
            } catch (InvalidConfigurationException invalid) {
                throw new IllegalArgumentException(configFile.getName() + " has invalid YAML: " + invalid.getMessage(), invalid);
            }
        }
        candidate.migrateConfig();
        for (var node : nodes) {
            if (node instanceof ValueNode<?> valueNode) {
                candidate.readStrict(valueNode);
            }
        }
        return candidate;
    }

    private <T> void readStrict(ValueNode<T> node) {
        String path = node.getPath();
        for (int dot = path.indexOf('.'); dot >= 0; dot = path.indexOf('.', dot + 1)) {
            String parent = path.substring(0, dot);
            if (config.contains(parent) && !(config.get(parent) instanceof ConfigurationSection)) {
                throw new IllegalArgumentException("config.yml " + parent + " must be a mapping");
            }
        }
        try {
            Object raw = config.get(path);
            T value;
            if (raw == null) {
                value = node.getDefaultValue();
            } else {
                if (node instanceof ListValueNode<?> listNode && (!(raw instanceof List<?> list)
                        || list.stream().anyMatch(item -> !listNode.getItemType().isInstance(item)))) {
                    throw new IllegalArgumentException("expected a list of " + listNode.getItemType().getSimpleName() + " values");
                }
                if (node.getType() == String.class && !(raw instanceof String)) {
                    throw new IllegalArgumentException("expected a string");
                }
                value = node.getSerializer() == null ? node.getType().cast(raw)
                        : node.getSerializer().deserialize(raw, node.getType());
                node.validate(value).get();
            }
            nodeValueMap.put(node, value);
            serializeNodeToConfig(node);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("config.yml " + path + " is invalid: " + invalid.getMessage(), invalid);
        }
    }

    public void publish(CommentedConfigurationHandle candidate) {
        config = candidate.config;
        nodeValueMap = new HashMap<>(candidate.nodeValueMap);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public Try<Void> save() {
        return Try.run(() -> {
            config = new CommentedConfiguration(configPath, logger);
            nodes.forEach(node -> {
                if (node instanceof CommentedNode typedNode) {
                    if (typedNode.getComments().length > 0) {
                        config.addComment(typedNode.getPath(), typedNode.getComments());
                    }
                }
                if (node instanceof ValueNode valueNode) {
                    serializeNodeToConfig(valueNode);
                }
            });
            config.save();
        });
    }

    /**
     * Builder for {@link CommentedConfigurationHandle}.
     */
    public static class Builder extends FileConfigurationHandle.Builder<CommentedConfiguration, Builder> {

        protected Builder(@NotNull Path configPath, @NotNull NodeGroup nodes) {
            super(configPath, nodes);
        }

        /**
         * {@inheritDoc}
         */
        @Override
        public @NotNull CommentedConfigurationHandle build() {
            return new CommentedConfigurationHandle(configPath, logger, nodes, migrator);
        }
    }
}
