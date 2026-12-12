package com.jmreader.data.page

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Owns one load per page for the lifetime of a reader store. */
internal class PageLoads<T : Any>(
    private val scope: CoroutineScope,
    private val cached: (Int) -> T?,
    private val cache: (Int, T) -> Unit,
) {
    private val lock = Any()
    private val inflight = mutableMapOf<Int, Deferred<T?>>()
    private var closed = false

    suspend fun load(page: Int, fetch: suspend () -> T?): T? {
        val request = synchronized(lock) {
            if (closed) return null
            cached(page)?.let { return it }
            inflight[page] ?: scope.async(start = CoroutineStart.LAZY) {
                fetch()?.also { result ->
                    synchronized(lock) {
                        if (!closed) cache(page, result)
                    }
                }
            }.also { started ->
                inflight[page] = started
                started.invokeOnCompletion {
                    synchronized(lock) {
                        if (inflight[page] === started) inflight.remove(page)
                    }
                }
            }
        }
        return request.await()
    }

    fun close() {
        synchronized(lock) {
            closed = true
            inflight.clear()
        }
    }
}
