package dev.vtlinh.noveldownloader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/* The Generate button and the automatic pass both asked Slack for the
   same chapter at once: each read "nothing posted" before the other
   wrote its row, and one picture was paid for twice. The second
   caller on a key must see what the first one wrote. */
class KeyedLocksTest {

    @Test
    fun secondCallerOnTheSameKeySeesTheFirstCallersWrite() {
        val locks = KeyedLocks()
        val rows = Collections.synchronizedList(mutableListOf<String>())
        val firstIn = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        var seen: List<String>? = null
        val first = Thread {
            locks.withLock("novel\u0000slug\u0000Chapter 7.txt") {
                firstIn.countDown()
                letFirstFinish.await()
                rows.add("posted")
            }
        }
        val second = Thread {
            seen = locks.withLock("novel\u0000slug\u0000Chapter 7.txt") { rows.toList() }
        }
        first.start()
        assertTrue(firstIn.await(10, TimeUnit.SECONDS))
        second.start()
        /* Let the first caller finish only once the second is
           actually parked on the lock. */
        while (second.state != Thread.State.BLOCKED) {
            assertTrue(second.isAlive)
            Thread.yield()
        }
        letFirstFinish.countDown()
        first.join(10_000)
        second.join(10_000)
        assertEquals(listOf("posted"), seen)
    }

    @Test
    fun differentKeysDoNotWaitForEachOther() {
        val locks = KeyedLocks()
        val firstIn = CountDownLatch(1)
        val letFirstFinish = CountDownLatch(1)
        val otherDone = CountDownLatch(1)
        val first = Thread {
            locks.withLock("a") {
                firstIn.countDown()
                letFirstFinish.await()
            }
        }
        first.start()
        assertTrue(firstIn.await(10, TimeUnit.SECONDS))
        Thread { locks.withLock("b") { otherDone.countDown() } }.start()
        try {
            assertTrue(otherDone.await(10, TimeUnit.SECONDS))
        } finally {
            letFirstFinish.countDown()
            first.join(10_000)
        }
    }

    @Test
    fun theBlocksValueComesBack() {
        val locks = KeyedLocks()
        assertEquals(42, locks.withLock("k") { 42 })
        assertEquals("inner", locks.withLock("k") { locks.withLock("k") { "inner" } })
    }
}
