package org.mvplugins.multiverse.inventories.util;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class FutureNow {

    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(10);

    public static <T> T get(CompletableFuture<T> future) {
        return await(future, TIMEOUT);
    }

    public static <T> T before(CompletableFuture<T> future, long deadline) {
        return await(future, deadline - System.nanoTime());
    }

    /** Shares a limit across blocking reads while allowing completed operations to be consumed immediately. */
    public static final class ReadBudget {
        private long remainingNanos;

        public ReadBudget(long milliseconds) {
            remainingNanos = TimeUnit.MILLISECONDS.toNanos(milliseconds);
        }

        public <T> T get(CompletableFuture<T> future) {
            if (future.isDone()) {
                return await(future, 0);
            }
            long started = System.nanoTime();
            try {
                return await(future, remainingNanos);
            } finally {
                remainingNanos -= System.nanoTime() - started;
            }
        }
    }

    private static <T> T await(CompletableFuture<T> future, long timeout) {
        try {
            return future.get(timeout, TimeUnit.NANOSECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new java.util.concurrent.CompletionException("Interrupted while waiting for a profile operation", error);
        } catch (TimeoutException error) {
            throw new java.util.concurrent.CompletionException("Profile operation exceeded the wait timeout", error);
        } catch (ExecutionException error) {
            throw new java.util.concurrent.CompletionException(error.getCause());
        }
    }
}
