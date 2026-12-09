package org.mvplugins.multiverse.inventories.profile.bulkedit;

import org.bukkit.Bukkit;
import org.mvplugins.multiverse.inventories.MultiverseInventories;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/** Admits one bulk target at a time, including across overlapping batches. */
public final class BulkEditRunner implements AutoCloseable {

    private final MultiverseInventories plugin;
    private final Set<CompletableFuture<?>> scheduled = new HashSet<>();
    private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);
    private CompletableFuture<?> activeStorage;
    private volatile boolean closed;

    public BulkEditRunner(MultiverseInventories plugin) {
        this.plugin = plugin;
    }

    <T> CompletableFuture<T> enqueue(Supplier<CompletableFuture<T>> batch) {
        var released = new CompletableFuture<Void>();
        CompletableFuture<Void> previous;
        synchronized (this) {
            previous = tail;
            tail = released;
        }
        return previous.thenCompose(ignored -> batch.get())
                .whenComplete((result, failure) -> released.complete(null)).copy();
    }

    boolean isClosed() {
        return closed;
    }

    <T> CompletableFuture<T> trackStorage(Supplier<CompletableFuture<T>> submit) {
        var result = new CompletableFuture<T>();
        synchronized (this) {
            if (closed) {
                return CompletableFuture.failedFuture(new NotStarted());
            }
            activeStorage = result;
        }
        CompletableFuture.completedFuture(null).thenCompose(ignored -> submit.get()).whenComplete((value, failure) -> {
            synchronized (this) {
                if (activeStorage == result) {
                    activeStorage = null;
                }
            }
            if (failure == null) {
                result.complete(value);
            } else {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    public <T> CompletableFuture<T> onServer(Supplier<T> action) {
        return onServerAsync(() -> CompletableFuture.completedFuture(action.get()));
    }

    synchronized <T> CompletableFuture<T> onServerAsync(Supplier<CompletableFuture<T>> action) {
        if (closed) {
            return CompletableFuture.failedFuture(closedError());
        }
        var result = new CompletableFuture<T>();
        scheduled.add(result);
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                synchronized (this) {
                    if (!scheduled.contains(result)) {
                        return;
                    }
                }
                CompletableFuture.completedFuture(null).thenCompose(ignored -> action.get())
                        .whenComplete((value, failure) -> {
                            synchronized (this) {
                                scheduled.remove(result);
                            }
                            if (failure == null) {
                                result.complete(value);
                            } else {
                                result.completeExceptionally(failure);
                            }
                        });
            });
        } catch (RuntimeException failure) {
            scheduled.remove(result);
            result.completeExceptionally(failure);
        }
        return result;
    }

    @Override
    public void close() {
        Set<CompletableFuture<?>> cancelled;
        CompletableFuture<?> storage;
        synchronized (this) {
            closed = true;
            cancelled = Set.copyOf(scheduled);
            scheduled.clear();
            storage = activeStorage;
            activeStorage = null;
        }
        cancelled.forEach(future -> future.completeExceptionally(closedError()));
        if (storage != null) {
            storage.completeExceptionally(new RejectedExecutionException(
                    "InventoryNexus stopped before storage confirmed the in-flight bulk edit target"));
        }
    }

    private static RejectedExecutionException closedError() {
        return new RejectedExecutionException("InventoryNexus stopped before the scheduled bulk edit work ran");
    }

    static final class NotStarted extends RejectedExecutionException {
        NotStarted() {
            super("InventoryNexus stopped before the bulk edit target started");
        }
    }
}
