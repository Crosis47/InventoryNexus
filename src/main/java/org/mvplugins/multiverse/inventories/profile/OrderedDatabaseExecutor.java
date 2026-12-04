package org.mvplugins.multiverse.inventories.profile;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** Orders work for the same player while limiting all accepted work, including waiting operations. */
final class OrderedDatabaseExecutor implements AutoCloseable {

    private final ExecutorService workers;
    private final int capacity;
    private final Duration drainTimeout;
    private final Map<UUID, CompletableFuture<?>> tails = new HashMap<>();
    private final Set<CompletableFuture<?>> outstanding = new HashSet<>();
    private CompletableFuture<?> barrier = CompletableFuture.completedFuture(null);
    private boolean closing;

    OrderedDatabaseExecutor(int parallelism, int capacity, Duration drainTimeout) {
        this.capacity = capacity;
        this.drainTimeout = drainTimeout;
        workers = Executors.newFixedThreadPool(parallelism,
                Thread.ofPlatform().name("InventoryNexus database worker-", 1).daemon().factory());
    }

    synchronized <T> CompletableFuture<T> submit(List<UUID> players, Supplier<T> work) {
        if (closing || outstanding.size() >= capacity) {
            return CompletableFuture.failedFuture(new RejectedExecutionException(closing
                    ? "InventoryNexus database queue is closed" : "InventoryNexus database queue is full"));
        }
        List<UUID> keys = players.stream().distinct().toList();
        var preceding = new ArrayList<CompletableFuture<?>>();
        preceding.add(barrier);
        if (keys.isEmpty()) {
            preceding.addAll(tails.values());
        } else {
            keys.stream().map(tails::get).filter(Objects::nonNull).forEach(preceding::add);
        }
        var result = CompletableFuture.allOf(preceding.toArray(CompletableFuture[]::new))
                .handle((ignored, failure) -> null)
                .thenApplyAsync(ignored -> work.get(), workers);
        outstanding.add(result);
        if (keys.isEmpty()) {
            barrier = result;
        } else {
            keys.forEach(key -> tails.put(key, result));
        }
        return result.whenComplete((ignored, failure) -> release(keys, result)).copy();
    }

    private synchronized void release(List<UUID> keys, CompletableFuture<?> result) {
        keys.forEach(key -> tails.remove(key, result));
        if (barrier == result) {
            barrier = CompletableFuture.completedFuture(null);
        }
        outstanding.remove(result);
    }

    synchronized int pending() {
        return outstanding.size();
    }

    @Override
    public void close() {
        CompletableFuture<?>[] active;
        synchronized (this) {
            closing = true;
            active = outstanding.toArray(CompletableFuture[]::new);
        }
        try {
            CompletableFuture.allOf(active).handle((ignored, failure) -> null)
                    .get(drainTimeout.toMillis(), TimeUnit.MILLISECONDS);
            workers.shutdown();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw stopNow(active, "Interrupted while draining InventoryNexus database operations", error);
        } catch (ExecutionException | TimeoutException error) {
            throw stopNow(active, "Could not drain InventoryNexus database operations before the deadline", error);
        }
    }

    private IllegalStateException stopNow(CompletableFuture<?>[] active, String message, Exception cause) {
        workers.shutdownNow();
        var failure = new IllegalStateException(message, cause);
        for (CompletableFuture<?> operation : active) {
            operation.completeExceptionally(failure);
        }
        return failure;
    }
}
