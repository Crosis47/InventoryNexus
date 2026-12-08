package org.mvplugins.multiverse.inventories.history;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface HistoryStore extends AutoCloseable {

    record Capture(UUID player, String name, String world, String mode, String owners, Instant capturedAt,
                   HistoryTrigger trigger, int formatVersion, int dataVersion, int occupiedSlots, byte[] payload) {
        public Capture {
            payload = payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    record Entry(long id, UUID player, String name, String world, String mode, String owners, Instant capturedAt,
                 HistoryTrigger trigger, int occupiedSlots) {
    }

    record Snapshot(Entry entry, int formatVersion, int dataVersion, String hash, byte[] payload) {
    }

    record PlayerEntry(UUID id, String name) {
    }

    record Layout(String stream, String owners) {
    }

    CompletableFuture<OptionalLong> record(Capture capture);

    default CompletableFuture<List<Entry>> list(UUID player, int limit) {
        return list(player, limit, 0);
    }

    CompletableFuture<List<Entry>> list(UUID player, int limit, long offset);

    CompletableFuture<List<PlayerEntry>> listPlayers(int limit, long offset);

    CompletableFuture<List<Layout>> listLayouts(UUID player);

    CompletableFuture<List<Entry>> listInLayouts(UUID player, Set<String> streams, int limit, long offset);

    CompletableFuture<Optional<Snapshot>> find(long id);

    CompletableFuture<Optional<Snapshot>> findAtOrBefore(UUID player, Instant cutoff);

    CompletableFuture<Boolean> cleanBefore(Instant cutoff);

    int pending();

    @Override
    void close();
}
