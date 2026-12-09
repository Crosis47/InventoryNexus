package org.mvplugins.multiverse.inventories.profile;

import org.bukkit.Server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** Archives vanilla advancement progress before admitting players to a new season. */
final class SeasonalAdvancements {
    private SeasonalAdvancements() {
    }

    static Path worldRoot(Server server) {
        try {
            var handle = server.getClass().getMethod("getServer").invoke(server);
            var resource = Class.forName("net.minecraft.world.level.storage.LevelResource", false,
                    handle.getClass().getClassLoader());
            return (Path) handle.getClass().getMethod("getWorldPath", resource)
                    .invoke(handle, resource.getField("ROOT").get(null));
        } catch (ClassNotFoundException | NoSuchMethodException | NoSuchFieldException unavailable) {
            var worlds = server.getWorlds();
            return worlds.isEmpty() ? null : worlds.getFirst().getWorldFolder().toPath();
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not resolve the server's advancement storage.", error);
        }
    }

    static void archive(Path worldRoot, UUID generation, Consumer<Path> archived) throws IOException {
        if (worldRoot == null) {
            return;
        }
        // Paper 26 moved native progression into players/. Include the legacy path as well.
        for (var source : List.of(worldRoot.resolve("players/advancements"), worldRoot.resolve("advancements"))) {
            if (Files.notExists(source, NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isDirectory(source, NOFOLLOW_LINKS)) {
                throw new IOException("Expected a regular advancement directory at " + source);
            }
            var directory = source.toRealPath();
            if (!directory.startsWith(worldRoot.toRealPath())) {
                throw new IOException("Advancement data resolves outside the server world: " + directory);
            }
            var backup = directory.resolveSibling("advancements-before-seasonal-reset-" + generation);
            if (Files.exists(backup, NOFOLLOW_LINKS)) {
                try (var files = Files.list(directory)) {
                    if (Files.isDirectory(backup, NOFOLLOW_LINKS) && files.findAny().isEmpty()) {
                        continue;
                    }
                }
                throw new IOException("The advancement backup already exists and the source requires review: " + backup);
            }
            Files.move(directory, backup, ATOMIC_MOVE);
            archived.accept(backup);
        }
    }
}
