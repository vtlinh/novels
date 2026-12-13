package dev.vtlinh.noveldownloader

import java.util.concurrent.ConcurrentHashMap

/* One lock per key, so work on one key runs one caller at a time
   while other keys go ahead. A lock object is kept for every key
   ever used: removing it would let a third caller take a fresh
   object while the second still waits on the old one, and the pair
   would no longer exclude each other. Reentrant on the same thread,
   like `synchronized`. */
class KeyedLocks {
    private val locks = ConcurrentHashMap<String, Any>()

    @PublishedApi
    internal fun lockFor(key: String): Any = locks.getOrPut(key) { Any() }

    inline fun <T> withLock(key: String, block: () -> T): T =
        synchronized(lockFor(key)) { block() }
}
