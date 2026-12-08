package dev.nanochat.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ClientPoolTest {
    private class FakeModel(val id: Int, val mode: NanoMode, val channel: Channel) {
        var closeCount = 0
        val isClosed get() = closeCount > 0
    }

    @Test fun releaseDefersCloseUntilWithClientExits() = runTest {
        val nextId = AtomicInteger()
        val created = mutableListOf<FakeModel>()
        val pool = ClientPool(
            createModel = { mode, channel ->
                FakeModel(nextId.incrementAndGet(), mode, channel).also { created += it }
            },
            isPreviewAvailable = { true },
            closeModel = { it.closeCount++ },
        )

        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val job = launch {
            pool.withClient(NanoMode.FULL, preferPreview = true) { entry ->
                assertEquals(Channel.PREVIEW, entry.channel)
                entered.complete(Unit)
                finish.await()
            }
        }

        entered.await()
        assertEquals(1, created.size)
        pool.release(keep = NanoMode.FAST)
        // Still active, so it must NOT be closed yet.
        assertFalse(created[0].isClosed)

        finish.complete(Unit)
        job.join()
        assertEquals(1, created[0].closeCount)
    }

    @Test fun releaseDefersCloseUntilWithClientCancels() = runTest {
        val nextId = AtomicInteger()
        val created = mutableListOf<FakeModel>()
        val pool = ClientPool(
            createModel = { mode, channel ->
                FakeModel(nextId.incrementAndGet(), mode, channel).also { created += it }
            },
            isPreviewAvailable = { true },
            closeModel = { it.closeCount++ },
        )

        val entered = CompletableDeferred<Unit>()
        val job = launch {
            pool.withClient(NanoMode.FULL, preferPreview = true) {
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }

        entered.await()
        pool.release(keep = null)
        assertFalse(created[0].isClosed)

        job.cancel()
        job.join()
        assertEquals(1, created[0].closeCount)
    }

    @Test fun previewFallbackSharesSingleStableClient() = runTest {
        val nextId = AtomicInteger()
        val created = mutableListOf<FakeModel>()
        val pool = ClientPool(
            createModel = { mode, channel ->
                FakeModel(nextId.incrementAndGet(), mode, channel).also { created += it }
            },
            isPreviewAvailable = { false },
            closeModel = { it.closeCount++ },
        )

        val fromPreviewPref = pool.withClient(NanoMode.FAST, preferPreview = true) { entry ->
            assertEquals(Channel.STABLE, entry.channel)
            entry.model
        }
        val fromStablePref = pool.withClient(NanoMode.FAST, preferPreview = false) { entry ->
            assertEquals(Channel.STABLE, entry.channel)
            entry.model
        }
        val secondPreviewPref = pool.withClient(NanoMode.FAST, preferPreview = true) { entry ->
            assertEquals(Channel.STABLE, entry.channel)
            entry.model
        }

        assertSame(fromPreviewPref, fromStablePref)
        assertSame(fromPreviewPref, secondPreviewPref)
        // 1 rejected PREVIEW probe (closed) + 1 shared STABLE client (open).
        assertEquals(2, created.size)
        assertEquals(Channel.PREVIEW, created[0].channel)
        assertEquals(1, created[0].closeCount)
        assertEquals(Channel.STABLE, created[1].channel)
        assertFalse(created[1].isClosed)
    }

    @Test fun concurrentWithClientDoesNotHoldLockAcrossProbeOrLeakDuplicates() = runTest {
        val nextId = AtomicInteger()
        val created = mutableListOf<FakeModel>()
        val probeStarted = CompletableDeferred<Unit>()
        val allowProbeFinish = CompletableDeferred<Unit>()
        val probes = AtomicInteger()

        val pool = ClientPool(
            createModel = { mode, channel ->
                FakeModel(nextId.incrementAndGet(), mode, channel).also { created += it }
            },
            isPreviewAvailable = { model ->
                if (model.mode == NanoMode.FULL) {
                    if (probes.incrementAndGet() == 1) {
                        probeStarted.complete(Unit)
                    }
                    allowProbeFinish.await()
                }
                true
            },
            closeModel = { it.closeCount++ },
        )

        val first = async { pool.withClient(NanoMode.FULL, preferPreview = true) { it.model } }
        probeStarted.await()

        // While FULL is probing PREVIEW, another mode (FAST) must not be blocked on the pool mutex.
        val fastModel = pool.withClient(NanoMode.FAST, preferPreview = false) { it.model }
        assertEquals(Channel.STABLE, fastModel.channel)

        // A second concurrent FULL caller may also probe; only one PREVIEW model should survive.
        val second = async { pool.withClient(NanoMode.FULL, preferPreview = true) { it.model } }
        allowProbeFinish.complete(Unit)

        val m1 = first.await()
        val m2 = second.await()
        assertSame(m1, m2)

        val fullModels = created.filter { it.mode == NanoMode.FULL }
        val openFull = fullModels.filter { !it.isClosed }
        val closedFull = fullModels.filter { it.isClosed }
        assertEquals(1, openFull.size)
        assertSame(m1, openFull.single())
        assertTrue(closedFull.all { it.closeCount == 1 })
    }

    @Test fun refreshPreviewProbeReprobesPreviewAfterFallback() = runTest {
        val nextId = AtomicInteger()
        val created = mutableListOf<FakeModel>()
        var previewReady = false
        val pool = ClientPool(
            createModel = { mode, channel ->
                FakeModel(nextId.incrementAndGet(), mode, channel).also { created += it }
            },
            isPreviewAvailable = { previewReady },
            closeModel = { it.closeCount++ },
        )

        // Initial call: PREVIEW unavailable -> falls back to STABLE.
        val firstChannel = pool.withClient(NanoMode.FULL, preferPreview = true) { it.channel }
        assertEquals(Channel.STABLE, firstChannel)

        // Without refreshPreviewProbe, cached previewUnavailable prevents re-probing.
        previewReady = true
        val stillStable = pool.withClient(NanoMode.FULL, preferPreview = true, refreshPreviewProbe = false) { it.channel }
        assertEquals(Channel.STABLE, stillStable)

        // With refreshPreviewProbe = true, PREVIEW is probed again and succeeds.
        val upgraded = pool.withClient(NanoMode.FULL, preferPreview = true, refreshPreviewProbe = true) { it.channel }
        assertEquals(Channel.PREVIEW, upgraded)
        assertEquals(1, created.count { it.channel == Channel.PREVIEW && !it.isClosed })
    }
}
