package org.mvplugins.multiverse.inventories.util;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class FutureNow {

    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(10);

    public static <T> T get(CompletableFuture<T> future) {
        try {
            return future.get(TIMEOUT, TimeUnit.NANOSECONDS);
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
