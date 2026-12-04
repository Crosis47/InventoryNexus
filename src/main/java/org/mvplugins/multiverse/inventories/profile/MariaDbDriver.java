package org.mvplugins.multiverse.inventories.profile;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Keeps Connector/J as a separate, replaceable library. */
final class MariaDbDriver {

    private static final String FILE = "mariadb-java-client-4.0.0.jar";
    private static final String SHA256 = "bb1211dac59ef4c54b7a8ad4755a913d36d2e81b34ca1d4cb9ffa9d5633df01f";
    private static final int SIZE = 817345;
    private static final URI DOWNLOAD = URI.create("https://repo.maven.apache.org/maven2/org/mariadb/jdbc/mariadb-java-client/4.0.0/" + FILE);

    static URLClassLoader load(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path driver = directory.resolve(FILE);
        if (!Files.exists(driver)) {
            download(directory, driver);
        }
        verify(driver);
        return new URLClassLoader(new URL[]{driver.toUri().toURL()}, MariaDbDriver.class.getClassLoader());
    }

    private static void download(Path directory, Path driver) throws IOException {
        Path temp = Files.createTempFile(directory, "connector-", ".tmp");
        try {
            var connection = DOWNLOAD.toURL().openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            try (var response = connection.getInputStream()) {
                Files.write(temp, response.readNBytes(SIZE + 1));
            }
            verify(temp);
            Files.move(temp, driver, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            throw new IOException("Could not install " + FILE + ". Place the official JAR in " + directory + " and restart.", error);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void verify(Path driver) throws IOException {
        if (Files.size(driver) != SIZE) {
            throw new IOException("Unexpected file size for the MariaDB driver at " + driver);
        }
        try {
            byte[] bytes = Files.readAllBytes(driver);
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!SHA256.equals(hash)) {
                throw new IOException("Invalid MariaDB driver checksum at " + driver);
            }
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
