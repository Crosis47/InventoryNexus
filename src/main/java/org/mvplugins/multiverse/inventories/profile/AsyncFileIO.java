package org.mvplugins.multiverse.inventories.profile;

import com.dumptruckman.minecraft.util.Logging;
import jakarta.annotation.PreDestroy;
import org.jvnet.hk2.annotations.Service;

import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Service
final class AsyncFileIO {

    private final ExecutorService executor = Executors.newWorkStealingPool();
    private final Map<Path, CompletableFuture<?>> fileTails = new HashMap<>();

    CompletableFuture<Void> queueFilesAction(File[] files, Runnable action) {
        return queueFiles(files, () -> {
            action.run();
            return null;
        });
    }

    CompletableFuture<Void> queueFileAction(File file, Runnable action) {
        return queueFilesAction(new File[]{file}, action);
    }

    <T> CompletableFuture<T> queueFileCallable(File file, Supplier<T> supplier) {
        return queueFiles(new File[]{file}, supplier);
    }

    synchronized <T> CompletableFuture<T> queueFiles(File[] files, Supplier<T> action) {
        return enqueue(files, () -> CompletableFuture.completedFuture(action.get()));
    }

    synchronized CompletableFuture<Void> queuePublication(File[] files, Runnable publish, Consumer<RuntimeException> onRetry) {
        return queuePreparedPublication(files, () -> publish, onRetry);
    }

    synchronized CompletableFuture<Void> queuePreparedPublication(File[] files, Supplier<Runnable> prepare,
                                                                    Consumer<RuntimeException> onRetry) {
        return enqueue(files, () -> {
            var publish = prepare.get();
            var completed = new CompletableFuture<Void>();
            publishWithRetry(publish, onRetry, 100, completed);
            return completed;
        });
    }

    private void publishWithRetry(Runnable publish, Consumer<RuntimeException> onRetry, long delayMillis,
                                  CompletableFuture<Void> completed) {
        try {
            publish.run();
            completed.complete(null);
        } catch (RuntimeException failure) {
            if (delayMillis == 100) {
                onRetry.accept(failure);
            }
            var delay = CompletableFuture.delayedExecutor(delayMillis, TimeUnit.MILLISECONDS, executor);
            delay.execute(() -> publishWithRetry(publish, onRetry, Math.min(5000, delayMillis * 2), completed));
        }
    }

    private <T> CompletableFuture<T> enqueue(File[] files, Supplier<CompletableFuture<T>> action) {
        var paths = Arrays.stream(files).map(file -> file.toPath().toAbsolutePath().normalize()).distinct().toList();
        var preceding = paths.stream().map(fileTails::get).filter(tail -> tail != null)
                .distinct().toArray(CompletableFuture[]::new);
        // Starting after all prior operations avoids blocked worker threads and lock-order cycles for two-file edits.
        var result = CompletableFuture.allOf(preceding).handle((ignored, previousFailure) -> null)
                .thenComposeAsync(ignored -> action.get(), executor);
        paths.forEach(path -> fileTails.put(path, result));
        result.whenComplete((ignored, failure) -> {
            synchronized (this) {
                paths.forEach(path -> fileTails.remove(path, result));
            }
        });
        return result;
    }

    ExecutorService getExecutor() {
        return executor;
    }

    @PreDestroy
    private void close() {
        try {
            CompletableFuture<?>[] pending;
            synchronized (this) {
                pending = fileTails.values().stream().distinct().toArray(CompletableFuture[]::new);
            }
            CompletableFuture.allOf(pending).handle((ignored, failure) -> {
                if (failure != null) {
                    Logging.severe("InventoryNexus stopped with an unsuccessful profile operation: %s", failure.getMessage());
                }
                return null;
            }).get(30, TimeUnit.SECONDS);
            executor.shutdown();
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                Logging.severe("Profile file workers did not terminate in time");
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            Logging.severe("Could not drain profile file operations: %s", e.getMessage());
            executor.shutdownNow();
        }
    }
}
