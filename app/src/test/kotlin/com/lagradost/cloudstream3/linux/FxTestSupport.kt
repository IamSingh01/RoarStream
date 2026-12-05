package com.lagradost.cloudstream3.linux

import javafx.application.Platform
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Starts JavaFX once for headless integration tests and keeps the toolkit alive
 * between test classes. Tests create and mutate controls on the FX application
 * thread without requiring a visible Stage or TestFX's global window registry.
 */
internal object FxTestSupport {
    private val startupLock = Any()
    @Volatile private var initialized = false

    fun ensureStarted() {
        if (initialized) return
        synchronized(startupLock) {
            if (initialized) return
            try {
                val started = CountDownLatch(1)
                Platform.startup {
                    Platform.setImplicitExit(false)
                    started.countDown()
                }
                check(started.await(15, TimeUnit.SECONDS)) {
                    "JavaFX toolkit did not start within 15 seconds"
                }
            } catch (_: IllegalStateException) {
                // Another test may already have initialized the one-shot JavaFX toolkit.
                val ready = CountDownLatch(1)
                Platform.runLater {
                    Platform.setImplicitExit(false)
                    ready.countDown()
                }
                check(ready.await(15, TimeUnit.SECONDS)) {
                    "JavaFX toolkit did not become ready within 15 seconds"
                }
            }
            initialized = true
        }
    }

    fun <T> onFx(block: () -> T): T {
        ensureStarted()
        if (Platform.isFxApplicationThread()) return block()

        val completed = CountDownLatch(1)
        var value: T? = null
        var failure: Throwable? = null
        Platform.runLater {
            try {
                value = block()
            } catch (error: Throwable) {
                failure = error
            } finally {
                completed.countDown()
            }
        }
        check(completed.await(15, TimeUnit.SECONDS)) {
            "Timed out waiting for the JavaFX application thread"
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }
}
