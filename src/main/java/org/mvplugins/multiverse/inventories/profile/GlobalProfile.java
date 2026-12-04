package org.mvplugins.multiverse.inventories.profile;

import io.vavr.control.Try;
import org.bukkit.configuration.MemoryConfiguration;
import org.mvplugins.multiverse.inventories.internal.config.handle.BaseConfigurationHandle;
import org.mvplugins.multiverse.inventories.internal.config.handle.StringPropertyHandle;
import org.mvplugins.multiverse.inventories.internal.config.node.ConfigNode;
import org.mvplugins.multiverse.inventories.internal.config.node.Node;
import org.mvplugins.multiverse.inventories.internal.config.node.NodeGroup;
import org.mvplugins.multiverse.inventories.internal.config.node.ValueNode;

import java.util.UUID;

/**
 * The global profile for a player which contains meta-data for the player.
 */
public final class GlobalProfile {

    record Snapshot(UUID uuid, String lastKnownName, String lastWorld, boolean loadOnLogin) {
    }

    private static final Nodes NODES = new Nodes();

    private final UUID uuid;
    private final MemoryHandle handle;
    private final StringPropertyHandle stringPropertyHandle;

    GlobalProfile(UUID uuid, String lastKnownName, String lastWorld, boolean loadOnLogin) {
        this.uuid = uuid;
        this.handle = new MemoryHandle();
        this.stringPropertyHandle = new StringPropertyHandle(handle);
        setLastKnownName(lastKnownName);
        setLastWorld(lastWorld);
        setLoadOnLogin(loadOnLogin);
    }

    Snapshot snapshot() {
        synchronized (handle) {
            return new Snapshot(uuid, getLastKnownName(), getLastWorld(), shouldLoadOnLogin());
        }
    }

    public StringPropertyHandle getStringPropertyHandle() {
        return stringPropertyHandle;
    }

    /**
     * Returns the UUID of the player.
     *
     * @return the UUID of the player.
     */
    public UUID getPlayerUUID() {
        return uuid;
    }

    /**
     * Returns the last name the player was known to have.
     *
     * @return the last name the player was known to have.
     */
    public String getLastKnownName() {
        return handle.get(NODES.lastKnownName);
    }

    /**
     * Sets the last name that the player was seen having.
     * <p>This should be updated when a player's name is changed through Mojang but only after their data has been
     * migrated to the new name.</p>
     *
     * @param lastKnownName the last known name for the player.
     */
    public Try<Void> setLastKnownName(String lastKnownName) {
        return handle.set(NODES.lastKnownName, java.util.Objects.requireNonNullElse(lastKnownName, ""));
    }

    /**
     * Returns the name of last world the player was in.
     *
     * @return The last world the player was in or null if not set.
     */
    public String getLastWorld() {
        return handle.get(NODES.lastWorld);
    }

    /**
     * Sets the last world the player was known to be in. This is done automatically on world change.
     *
     * @param world The world the player is in.
     */
    public Try<Void> setLastWorld(String world) {
        return handle.set(NODES.lastWorld, java.util.Objects.requireNonNullElse(world, ""));
    }

    /**
     * Says whether the player data for the player's logout world should be loaded when the player logs in.
     * The default value is false.
     *
     * @return true if player data should be loaded when they log in.
     */
    public boolean shouldLoadOnLogin() {
        return handle.get(NODES.loadOnLogin);
    }

    /**
     * Sets whether the player data for the player's logout world should be loaded when the player logs in.
     *
     * @param loadOnLogin true if player data should be loaded when they log in.
     */
    public Try<Void> setLoadOnLogin(boolean loadOnLogin) {
        return handle.set(NODES.loadOnLogin, loadOnLogin);
    }

    @Override
    public String toString() {
        return "GlobalProfile{" +
                "uuid=" + uuid +
                ", lastWorld='" + getLastWorld() + '\'' +
                ", lastKnownName='" + getLastKnownName() + '\'' +
                ", loadOnLogin=" + shouldLoadOnLogin() +
                '}';
    }

    // Keep the existing property editor API backed by memory.
    private static final class MemoryHandle extends BaseConfigurationHandle<MemoryConfiguration> {
        MemoryHandle() {
            super(null, NODES.nodes, null);
            config = new MemoryConfiguration();
            load().get();
        }

        @Override
        public synchronized <T> T get(ValueNode<T> node) {
            return super.get(node);
        }

        @Override
        public synchronized <T> Try<Void> set(ValueNode<T> node, T value) {
            return super.set(node, value);
        }
    }

    private static final class Nodes {
        private final NodeGroup nodes = new NodeGroup();

        private <N extends Node> N node(N node) {
            nodes.add(node);
            return node;
        }

        private final ConfigNode<String> lastWorld = node(ConfigNode.builder("playerData.lastWorld", String.class)
                .defaultValue("")
                .name("last-world")
                .build());

        private final ConfigNode<String> lastKnownName = node(ConfigNode.builder("playerData.lastKnownName", String.class)
                .defaultValue("")
                .name("last-known-name")
                .build());

        private final ConfigNode<Boolean> loadOnLogin = node(ConfigNode.builder("playerData.loadOnLogin", Boolean.class)
                .defaultValue(false)
                .name("load-on-login")
                .build());
    }
}
