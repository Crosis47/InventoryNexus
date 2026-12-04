package org.mvplugins.multiverse.inventories.profile;

import jakarta.inject.Inject;
import org.jvnet.hk2.annotations.Service;
import org.mvplugins.multiverse.inventories.MultiverseInventories;
import org.mvplugins.multiverse.inventories.profile.key.ContainerType;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;

@Service
final class ProfileFilesLocator {

    private static final String JSON = ".json";
    private final Path root;

    @Inject
    ProfileFilesLocator(MultiverseInventories plugin) throws IOException {
        root = plugin.getDataFolder().toPath().toAbsolutePath().normalize();
        Files.createDirectories(root.resolve("worlds"));
        Files.createDirectories(root.resolve("groups"));
        Files.createDirectories(root.resolve("players"));
    }

    private Path containerRoot(ContainerType type) {
        return root.resolve(switch (type) {
            case WORLD -> "worlds";
            case GROUP -> "groups";
        });
    }

    private Path containerPath(ContainerType type, String name) {
        var base = containerRoot(type);
        var path = base.resolve(name).normalize();
        if (Path.of(name).isAbsolute() || !path.startsWith(base) || path.equals(base)) {
            throw new IllegalArgumentException("Invalid profile scope: " + name);
        }
        return path;
    }

    File playerProfile(ContainerType type, String name, String playerName) {
        return containerPath(type, name).resolve(profileFileName(playerName)).toFile();
    }

    File globalProfile(UUID uuid) {
        return root.resolve("players").resolve(uuid + JSON).toFile();
    }

    File legacyGlobalProfile(String name) {
        return root.resolve("players").resolve(profileFileName(name)).toFile();
    }

    File nameIndex() {
        return root.resolve("playernames.json").toFile();
    }

    List<String> listContainers(ContainerType type) {
        var base = containerRoot(type);
        try (var entries = Files.walk(base)) {
            return entries.filter(path -> !path.equals(base))
                    .filter(path -> (path.getParent().equals(base) && Files.isDirectory(path)) || isJsonProfile(path))
                    .map(path -> isJsonProfile(path) ? path.getParent() : path)
                    .filter(path -> !path.equals(base))
                    .distinct()
                    .sorted(Comparator.naturalOrder())
                    .map(path -> base.relativize(path).toString().replace(File.separatorChar, '/'))
                    .toList();
        } catch (NoSuchFileException absent) {
            return List.of();
        } catch (IOException error) {
            throw new UncheckedIOException("Could not list profile scopes in " + base, error);
        }
    }

    List<String> listPlayerProfiles(ContainerType type, String name) {
        return list(containerPath(type, name), ProfileFilesLocator::isJsonProfile).stream()
                .map(ProfileFilesLocator::withoutExtension)
                .toList();
    }

    List<String> listGlobalProfiles() {
        return list(root.resolve("players"), ProfileFilesLocator::isJsonProfile).stream()
                .map(ProfileFilesLocator::withoutExtension)
                .toList();
    }

    private static List<Path> list(Path directory, Predicate<Path> include) {
        try (var entries = Files.list(directory)) {
            return entries.filter(include).sorted().toList();
        } catch (NoSuchFileException absent) {
            return List.of();
        } catch (IOException error) {
            throw new UncheckedIOException("Could not list profiles in " + directory, error);
        }
    }

    private static boolean isJsonProfile(Path path) {
        return Files.isRegularFile(path) && path.getFileName().toString().endsWith(JSON);
    }

    private static String withoutExtension(Path path) {
        var fileName = path.getFileName().toString();
        return fileName.substring(0, fileName.length() - JSON.length());
    }

    private static String profileFileName(String playerName) {
        if (playerName == null || playerName.isBlank() || playerName.equals(".") || playerName.equals("..")
                || playerName.indexOf('/') >= 0 || playerName.indexOf('\\') >= 0 || playerName.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Invalid player name for JSON storage");
        }
        return playerName + JSON;
    }
}
