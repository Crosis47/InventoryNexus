package org.mvplugins.multiverse.inventories.profile

import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OrderedDatabaseExecutorTest {

    @Test
    fun `waiting work counts toward capacity and unrelated players can run in parallel`() {
        val player = UUID.randomUUID()
        val other = UUID.randomUUID()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        OrderedDatabaseExecutor(2, 3, Duration.ofSeconds(5)).use { queue ->
            val first = queue.submit(listOf(player)) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                1
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val second = queue.submit(listOf(player)) { 2 }
                val third = queue.submit(listOf(other)) { 3 }
                assertFalse(second.isDone)
                assertEquals(3, third.get(5, TimeUnit.SECONDS))
                val barrier = queue.submit(emptyList<UUID>()) { 4 }
                assertFalse(barrier.isDone)
                val rejected = queue.submit(listOf(other)) { 5 }
                assertIs<RejectedExecutionException>(assertFailsWith<CompletionException> { rejected.join() }.cause)
                release.countDown()
                assertEquals(listOf(1, 2, 4), listOf(first.join(), second.join(), barrier.join()))
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `close drains accepted operations even when a caller cancels its future`() {
        val player = UUID.randomUUID()
        val release = CountDownLatch(1)
        val queue = OrderedDatabaseExecutor(1, 3, Duration.ofSeconds(5))
        val writing = queue.submit(listOf(player)) {
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("failed write")
        }
        val next = queue.submit(listOf(player)) { "accepted" }
        writing.cancel(false)
        release.countDown()
        CompletableFuture.runAsync { queue.close() }.get(5, TimeUnit.SECONDS)
        assertEquals("accepted", next.join())
        assertIs<RejectedExecutionException>(assertFailsWith<CompletionException> {
            queue.submit(listOf(player)) { "too late" }.join()
        }.cause)
    }

    @Test
    fun `shutdown timeout completes pending operations exceptionally`() {
        val player = UUID.randomUUID()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queue = OrderedDatabaseExecutor(1, 2, Duration.ofMillis(100))
        val active = queue.submit(listOf(player)) {
            started.countDown()
            // Simulate a database call that finishes asynchronously after the shutdown deadline.
            runCatching { release.await(5, TimeUnit.SECONDS) }
            1
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val waiting = queue.submit(listOf(player)) { 2 }
            assertFailsWith<IllegalStateException> { queue.close() }
            assertFailsWith<CompletionException> { waiting.orTimeout(2, TimeUnit.SECONDS).join() }
            assertTrue(active.isDone)
        } finally {
            release.countDown()
        }
    }
}
