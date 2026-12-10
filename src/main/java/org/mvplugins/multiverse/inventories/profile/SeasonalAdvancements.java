package org.mvplugins.multiverse.inventories.profile;

import org.bukkit.Server;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** Archives vanilla advancement progress before admitting players to a new season. */
final class SeasonalAdvancements {
    private SeasonalAdvancements() {
    }

    static Path worldRoot(Server server) throws IOException {
        Path root = null;
        try {
            var handle = server.getClass().getMethod("getServer").invoke(server);
            if (handle == null) {
                throw new IOException("Paper's server handle is unavailable");
            }
            var resource = Class.forName("net.minecraft.world.level.storage.LevelResource", false,
                    handle.getClass().getClassLoader());
            root = (Path) handle.getClass().getMethod("getWorldPath", resource)
                    .invoke(handle, resource.getField("ROOT").get(null));
            if (root == null) {
                throw new IOException("Paper did not report a main-world storage path");
            }
            var realRoot = root.toRealPath();
            if (!Files.readAttributes(realRoot, BasicFileAttributes.class, NOFOLLOW_LINKS).isDirectory()) {
                throw new IOException("The reported main-world path is not a directory");
            }
            return realRoot;
        } catch (ReflectiveOperationException | IOException | RuntimeException | LinkageError error) {
            throw new IOException("Clear Advancements could not verify Paper's main-world storage"
                    + (root == null ? "" : " at " + root)
                    + ". The reset is still pending. Check the configured world path and permissions "
                    + "and use a supported Paper build before restarting.", error);
        }
    }

    static void archive(Path worldRoot, UUID generation, Consumer<Path> archived) throws IOException {
        if (worldRoot == null || !directoryExists(worldRoot)) {
            throw new IOException("Verified main-world storage is unavailable at " + worldRoot);
        }
        var moves = new ArrayList<AdvancementMove>();
        // Paper 26 moved native progression into players/. Keep covering the legacy path.
        var players = worldRoot.resolve("players");
        if (directoryExists(players)) {
            planMove(players, generation, moves);
        }
        planMove(worldRoot, generation, moves);
        for (var move : moves) {
            Files.move(move.source(), move.backup(), ATOMIC_MOVE);
            archived.accept(move.backup());
        }
    }

    private static void planMove(Path parent, UUID generation, List<AdvancementMove> moves) throws IOException {
        var source = parent.resolve("advancements");
        var backup = parent.resolve("advancements-before-seasonal-reset-" + generation);
        boolean hasBackup = directoryExists(backup);
        if (!directoryExists(source)) {
            return;
        }
        try (var files = Files.newDirectoryStream(source)) {
            if (!files.iterator().hasNext()) {
                return;
            }
        } catch (DirectoryIteratorException error) {
            throw error.getCause();
        }
        if (hasBackup) {
            throw new FileAlreadyExistsException(backup.toString(), source.toString(),
                    "The advancement backup already exists and the source requires review");
        }
        moves.add(new AdvancementMove(source, backup));
    }

    private static boolean directoryExists(Path path) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return false;
        }
        if (!attributes.isDirectory() || !path.toRealPath().equals(path)) {
            throw new IOException("Expected a regular directory at " + path);
        }
        return true;
    }

    private record AdvancementMove(Path source, Path backup) {}
}
