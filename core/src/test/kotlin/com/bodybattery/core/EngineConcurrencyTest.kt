package com.bodybattery.core

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The engine is touched from several threads at once: the Bluetooth session
 * thread calls `add`, the UI thread calls `state` and `history`, and the settings
 * screen calls `updateSettings`. The lock must make that safe.
 *
 * The test does not assert on the resulting values — interleaved timestamps make
 * them arbitrary — only that no call throws and that the history stays readable.
 */
class EngineConcurrencyTest {

    @Test
    fun `concurrent add, state, history and settings never throw`() {
        val engine = BodyBatteryEngine()
        val base = 1_000_000_000_000L
        val threads = 8
        val perThread = 400
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)

        repeat(threads) { thread ->
            pool.execute {
                try {
                    start.await()
                    repeat(perThread) { index ->
                        val now = base + (thread * perThread + index) * 1_000L
                        engine.add(
                            Reading(
                                watchTimeMs = now,
                                heartRate = 55.0 + (index % 30),
                                activity = 0.03 + (index % 5) * 0.01,
                            ),
                            now,
                        )
                        engine.state(now)
                        engine.history()
                        if (index % 50 == 0) engine.updateSettings(Settings())
                    }
                } catch (e: Throwable) {
                    failures.add(e)
                }
            }
        }

        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "the workers did not finish")
        assertTrue(failures.isEmpty(), "concurrent access threw: ${failures.firstOrNull()}")
        assertTrue(engine.history().isNotEmpty(), "the history must remain readable")
    }
}