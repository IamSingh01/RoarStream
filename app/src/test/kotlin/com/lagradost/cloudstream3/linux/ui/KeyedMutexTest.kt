package com.lagradost.cloudstream3.linux.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class KeyedMutexTest {
    @Test
    fun `same key is serialized and lock entry is released after final waiter`() = runBlocking {
        val locks = KeyedMutex()
        val active = AtomicInteger()
        val peak = AtomicInteger()

        (1..64).map {
            async(Dispatchers.Default) {
                locks.withLock("poster-url") {
                    val current = active.incrementAndGet()
                    peak.updateAndGet { previous -> maxOf(previous, current) }
                    try {
                        delay(2)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
        }.awaitAll()

        assertEquals(1, peak.get(), "requests for the same key must not overlap")
        assertEquals(0, locks.retainedKeyCount, "completed keys must not remain in the lock map")
    }
}
