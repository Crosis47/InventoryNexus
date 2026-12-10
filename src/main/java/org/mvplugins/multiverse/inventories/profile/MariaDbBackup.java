package org.mvplugins.multiverse.inventories.profile;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.CheckedInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Exports InventoryNexus SQL, installation markers and pending writes. Minecraft player files are backed up separately. */
final class MariaDbBackup {

    static Path write(MariaDbQueries queries, List<String> tables, Path directory, DatabaseJournal journal,
                      UUID installation, String reason, UUID resetRequest) throws SQLException {
        UUID backupId = resetRequest == null ? UUID.randomUUID() : resetRequest;
        var target = directory.resolve(reason + "-" + installation + "-" + backupId + ".zip");
        String generation = journal.directory().getFileName().toString();
        String resetIdentity = resetRequest == null ? null : installation + "\n" + generation + "\n" + resetRequest;
        try {
            // This archive may be the only copy of the old SQL rows after a committed reset.
            if (resetIdentity != null && !Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                verifyResetArchive(target, resetIdentity);
                return target;
            }
            Files.createDirectories(directory);
            var temp = Files.createTempFile(directory, "backup-", ".tmp");
            try {
                var digests = new LinkedHashMap<String, byte[]>();
                try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE);
                     var zip = new ZipOutputStream(Channels.newOutputStream(channel))) {
                    zip.setComment(resetIdentity);
                    writeEntry(zip, digests, "database.sql", output -> writeSql(queries, tables, installation, output));
                    writeEntry(zip, digests, "mariadb-active.id",
                            output -> output.write((installation + "\n").getBytes(StandardCharsets.UTF_8)));
                    if (!generation.equals(installation.toString())) {
                        writeEntry(zip, digests, "mariadb-seasonal-generation.id",
                                output -> output.write((installation + "\n" + generation + "\n").getBytes(StandardCharsets.UTF_8)));
                    }
                    for (var entry : journal.entries()) {
                        writeEntry(zip, digests, "journal/" + entry.getFileName(), output -> Files.copy(entry, output));
                    }
                    zip.finish();
                    zip.flush();
                    channel.force(true);
                }
                verify(temp, digests);
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                return target;
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not create or verify the InventoryNexus MariaDB backup at " + target, failure);
        }
    }

    private static void verifyResetArchive(Path archive, String resetIdentity) throws IOException {
        try (var zip = new ZipFile(archive.toFile())) {
            if (!resetIdentity.equals(zip.getComment()) || zip.getEntry("database.sql") == null
                    || zip.getEntry("mariadb-active.id") == null) {
                throw new IOException("Backup does not match the pending seasonal reset");
            }
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                try (var input = new CheckedInputStream(zip.getInputStream(entry), new CRC32())) {
                    long size = input.transferTo(OutputStream.nullOutputStream());
                    if (size != entry.getSize() || input.getChecksum().getValue() != entry.getCrc()) {
                        throw new IOException("Backup verification failed for " + entry.getName());
                    }
                }
            }
        }
    }

    private static void writeSql(MariaDbQueries queries, List<String> tables, UUID installation, OutputStream output)
            throws IOException, SQLException {
        Writer sql = new OutputStreamWriter(output, StandardCharsets.UTF_8);
        sql.write("-- InventoryNexus backup " + installation + " at " + Instant.now() + "\n");
        sql.write("-- Restore into an empty database.\nSET NAMES utf8mb4;\nSET FOREIGN_KEY_CHECKS = 0;\n");
        for (String table : tables) {
            sql.write(queries.read("SHOW CREATE TABLE " + quote(table), result -> result.getString(2)).getFirst());
            sql.write(";\n");
            try (var statement = queries.connection().prepareStatement("SELECT * FROM " + quote(table))) {
                statement.setQueryTimeout(queries.timeoutSeconds());
                statement.setFetchSize(128);
                try (var rows = statement.executeQuery()) {
                    var metadata = rows.getMetaData();
                    int count = metadata.getColumnCount();
                    var columns = new ArrayList<String>(count);
                    for (int i = 1; i <= count; i++) {
                        columns.add(quote(metadata.getColumnName(i)));
                    }
                    String insert = "INSERT INTO " + quote(table) + " (" + String.join(", ", columns) + ") VALUES (";
                    while (rows.next()) {
                        sql.write(insert);
                        for (int i = 1; i <= count; i++) {
                            if (i > 1) {
                                sql.write(", ");
                            }
                            boolean binary = switch (metadata.getColumnType(i)) {
                                case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> true;
                                default -> false;
                            };
                            byte[] bytes;
                            if (binary) {
                                bytes = rows.getBytes(i);
                            } else {
                                String value = rows.getString(i);
                                bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                            }
                            if (bytes == null) {
                                sql.write("NULL");
                            } else {
                                String hex = "X'" + HexFormat.of().formatHex(bytes) + "'";
                                sql.write(binary ? hex : "CONVERT(" + hex + " USING utf8mb4)");
                            }
                        }
                        sql.write(");\n");
                    }
                }
            }
        }
        sql.write("SET FOREIGN_KEY_CHECKS = 1;\n");
        sql.flush();
    }

    static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static void writeEntry(ZipOutputStream zip, Map<String, byte[]> digests, String name, EntryWriter writer)
            throws IOException, SQLException {
        zip.putNextEntry(new ZipEntry(name));
        var digest = sha256();
        writer.write(new DigestOutputStream(zip, digest));
        zip.closeEntry();
        digests.put(name, digest.digest());
    }

    private static void verify(Path archive, Map<String, byte[]> digests) throws IOException {
        try (var zip = new ZipFile(archive.toFile())) {
            for (var expected : digests.entrySet()) {
                var digest = sha256();
                try (var entry = new DigestInputStream(zip.getInputStream(zip.getEntry(expected.getKey())), digest)) {
                    entry.transferTo(OutputStream.nullOutputStream());
                }
                if (!MessageDigest.isEqual(expected.getValue(), digest.digest())) {
                    throw new IOException("Backup verification failed for " + expected.getKey());
                }
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is unavailable", unavailable);
        }
    }

    @FunctionalInterface
    private interface EntryWriter {
        void write(OutputStream output) throws IOException, SQLException;
    }
}
