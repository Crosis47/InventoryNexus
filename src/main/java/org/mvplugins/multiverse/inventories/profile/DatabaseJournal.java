package org.mvplugins.multiverse.inventories.profile;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.mvplugins.multiverse.inventories.profile.key.ContainerType;

final class DatabaseJournal {

    private static final int VERSION = 2;
    private static final int NAME_CHANGES_VERSION = 3;
    private static final int MAX_FIELD_BYTES = 64 * 1024 * 1024;
    private final Path directory;
    private long next;

    DatabaseJournal(Path directory) throws IOException {
        this.directory = Files.createDirectories(directory);
        List<Path> pending = entries();
        next = pending.isEmpty() ? 0 : Long.parseLong(pending.getLast().getFileName().toString().split("\\.")[0]);
    }

    List<Path> entries() throws IOException {
        try (var files = Files.list(directory)) {
            return files.filter(file -> file.getFileName().toString().matches("[0-9]{20}\\.pending")).sorted().toList();
        }
    }

    Path directory() {
        return directory;
    }

    Path append(DatabaseState.Edit edit) throws IOException {
        Path target = directory.resolve(String.format(Locale.ROOT, "%020d.pending", ++next));
        Path temp = Files.createTempFile(directory, "write-", ".tmp");
        try {
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE);
                 var out = new DataOutputStream(Channels.newOutputStream(channel))) {
                write(out, edit);
                out.flush();
                channel.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            return target;
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static void committed(Path entry) {
        try {
            Files.deleteIfExists(entry);
        } catch (IOException error) {
            throw new UncheckedIOException("Could not clear a committed profile journal entry", error);
        }
    }

    private static void write(DataOutputStream out, DatabaseState.Edit edit) throws IOException {
        out.writeInt(edit.nameChanges() == null ? VERSION : NAME_CHANGES_VERSION);
        out.writeInt(edit.profiles().size());
        for (var row : edit.profiles()) {
            var key = row.key();
            text(out, key.player().toString());
            text(out, key.scopeType().name());
            text(out, key.scopeName());
            text(out, key.type());
            text(out, row.payload());
        }
        out.writeInt(edit.globals().size());
        for (var row : edit.globals()) {
            text(out, row.player().toString());
            var snapshot = row.snapshot();
            out.writeBoolean(snapshot != null);
            if (snapshot != null) {
                text(out, snapshot.lastKnownName());
                text(out, snapshot.lastWorld());
                out.writeBoolean(snapshot.loadOnLogin());
                text(out, snapshot.inventoryReloads());
            }
        }
        var names = edit.nameChanges() == null ? edit.names() : edit.nameChanges();
        out.writeBoolean(names != null);
        if (names != null) {
            out.writeInt(names.size());
            for (var row : names.entrySet()) {
                text(out, row.getKey().toString());
                text(out, row.getValue());
            }
        }
    }

    static DatabaseState.Edit read(Path entry) throws IOException {
        try (var in = new DataInputStream(Files.newInputStream(entry))) {
            int version = in.readInt();
            if (version != 1 && version != VERSION && version != NAME_CHANGES_VERSION) {
                throw new IOException("Unsupported MariaDB journal version: " + entry.getFileName());
            }
            var profiles = new ArrayList<DatabaseState.ProfileEdit>();
            for (int remaining = count(in); remaining > 0; remaining--) {
                var key = new DatabaseState.Key(UUID.fromString(text(in)), ContainerType.valueOf(text(in)), text(in), text(in));
                profiles.add(new DatabaseState.ProfileEdit(key, text(in)));
            }
            var globals = new ArrayList<DatabaseState.GlobalEdit>();
            for (int remaining = count(in); remaining > 0; remaining--) {
                UUID player = UUID.fromString(text(in));
                var snapshot = in.readBoolean() ? new GlobalProfile.Snapshot(player, text(in), text(in), in.readBoolean(),
                        version == 1 ? "" : text(in)) : null;
                globals.add(new DatabaseState.GlobalEdit(player, snapshot));
            }
            Map<UUID, String> names = null;
            if (in.readBoolean()) {
                names = new LinkedHashMap<>();
                for (int remaining = count(in); remaining > 0; remaining--) {
                    names.put(UUID.fromString(text(in)), text(in));
                }
            }
            if (in.read() != -1) {
                throw new IOException("Unexpected trailing MariaDB journal data: " + entry.getFileName());
            }
            if (version == NAME_CHANGES_VERSION && names == null) {
                throw new IOException("Missing name changes in MariaDB journal entry: " + entry.getFileName());
            }
            return version == NAME_CHANGES_VERSION
                    ? new DatabaseState.Edit(profiles, globals, null, Map.copyOf(names))
                    : new DatabaseState.Edit(profiles, globals, names);
        }
    }

    private static int count(DataInputStream in) throws IOException {
        int count = in.readInt();
        if (count < 0) {
            throw new IOException("Invalid MariaDB journal length");
        }
        return count;
    }

    private static void text(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text == null ? null : text.getBytes(StandardCharsets.UTF_8);
        if (bytes != null && bytes.length > MAX_FIELD_BYTES) {
            throw new IOException("MariaDB journal field exceeds the maximum size");
        }
        out.writeInt(bytes == null ? -1 : bytes.length);
        if (bytes != null) {
            out.write(bytes);
        }
    }

    private static String text(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length == -1) {
            return null;
        }
        if (length < 0 || length > MAX_FIELD_BYTES) {
            throw new IOException("Invalid MariaDB journal field length");
        }
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw new IOException("Incomplete MariaDB journal field");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

}
