package org.kotlinlang.mcp.cache

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal class TtlCache<K : Any, V : Any>(
    private val ttl: Duration,
    private val maxSize: Int = DEFAULT_MAX_SIZE,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    init {
        require(maxSize > 0) { "maxSize must be greater than 0, was $maxSize" }
    }

    private class Entry<V>(val value: V, val createdAt: TimeMark)

    // Access order turns the map into an LRU; even a read reorders it, so get() locks too.
    private val map = object : LinkedHashMap<K, Entry<V>>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean = size > maxSize
    }
    private val inFlight = ConcurrentHashMap<K, CompletableDeferred<V>>()

    fun get(key: K): V? = synchronized(map) {
        val entry = map[key] ?: return null
        if (entry.createdAt.elapsedNow() >= ttl) {
            map.remove(key)
            return null
        }
        entry.value
    }

    fun put(key: K, value: V) {
        synchronized(map) {
            map[key] = Entry(value, timeSource.markNow())
        }
    }

    suspend fun getOrPut(key: K, loader: suspend () -> V): V {
        while (true) {
            get(key)?.let { return it }

            val deferred = CompletableDeferred<V>()
            val existing = inFlight.putIfAbsent(key, deferred)
            if (existing != null) {
                try {
                    return existing.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    // The loader's scope was cancelled, not ours — retry
                    continue
                }
            }

            try {
                val value = loader()
                put(key, value)
                deferred.complete(value)
                return value
            } catch (e: CancellationException) {
                deferred.cancel()
                throw e
            } catch (e: Throwable) {
                deferred.completeExceptionally(e)
                throw e
            } finally {
                inFlight.remove(key, deferred)
            }
        }
    }

    companion object {
        private const val DEFAULT_MAX_SIZE = 1_000
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}
