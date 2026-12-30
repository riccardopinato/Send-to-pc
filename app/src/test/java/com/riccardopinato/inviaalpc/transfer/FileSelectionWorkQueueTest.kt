package com.riccardopinato.inviaalpc.transfer

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSelectionWorkQueueTest {
    @Test
    fun slowProviderDoesNotBlockCallerAndQueuedRequestsSeeCommittedSelection() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val queue = FileSelectionWorkQueue(io)
            val caller = Thread.currentThread()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val selected = mutableListOf("old")
            val resolved = mutableListOf<String>()

            fun commit(result: FileSelectionPolicy.Result<String>) {
                assertSame(caller, Thread.currentThread())
                selected.addAll(result.added)
            }

            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                queue.run(
                    capture = { selected.toList() },
                    work = { existing ->
                        assertNotSame(caller, Thread.currentThread())
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        FileSelectionPolicy.select(existing, listOf("a"), 2, { it }) {
                            resolved.add(it)
                            it
                        }
                    },
                    commit = ::commit
                )
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                assertFalse(first.isCompleted)
                // Main can remove a previously selected file while the worker is stalled.
                selected.remove("old")
                val second = launch(start = CoroutineStart.UNDISPATCHED) {
                    queue.run(
                        capture = { selected.toList() },
                        work = { existing ->
                            FileSelectionPolicy.select(existing, listOf("a", "b", "c"), 2, { it }) {
                                resolved.add(it)
                                it
                            }
                        },
                        commit = ::commit
                    )
                }
                assertFalse(second.isCompleted)
                release.countDown()
                first.join()
                second.join()

                assertEquals(listOf("a", "b"), selected)
                assertEquals(listOf("a", "b"), resolved)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun cancelledStalledRequestDoesNotCommitAndNextRequestCanProceed() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val queue = FileSelectionWorkQueue(io)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val commits = mutableListOf<String>()
            val first = launch(start = CoroutineStart.UNDISPATCHED) {
                queue.run(
                    capture = { "old" },
                    work = {
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        it
                    },
                    commit = { commits.add(it) }
                )
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                first.cancel()
            } finally {
                release.countDown()
            }
            first.cancelAndJoin()
            queue.run(capture = { "new" }, work = { it }, commit = { commits.add(it) })
            assertEquals(listOf("new"), commits)
        }
    }
    @Test
    fun queuedReuseAdmitsFileButKeepsNewNavigationAndError() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { io ->
            val queue = FileSelectionWorkQueue(io)
            val ownership = FileSelectionUiOwnership()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val selected = mutableListOf<String>()
            var section = "recents"
            var error: String? = null
            val blocker = launch(start = CoroutineStart.UNDISPATCHED) {
                queue.run(
                    capture = { Unit },
                    work = {
                        started.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    },
                    commit = { }
                )
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val ticket = ownership.capture() // enqueue, not delayed capture inside queue
                val reuse = launch(start = CoroutineStart.UNDISPATCHED) {
                    queue.run(
                        capture = { selected.toList() },
                        work = { FileSelectionPolicy.select(it, listOf("saved"), 2, { key -> key }) { key -> key } },
                        commit = { result ->
                            selected.addAll(result.added)
                            section = ownership.navigation(ticket, section, "send")
                            error = ownership.error(ticket, error, null)
                        }
                    )
                }
                assertFalse(reuse.isCompleted)
                ownership.navigationChanged()
                section = "settings"
                ownership.errorChanged()
                error = "network error"
                release.countDown()
                blocker.join()
                reuse.join()
                assertEquals(listOf("saved"), selected)
                assertEquals("settings", section)
                assertEquals("network error", error)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun queuedHistoryReuseCannotHijackLaterNavigationEvenIfSectionReturnsToSameValue() {
        val ownership = FileSelectionUiOwnership()
        // Capture at enqueue; even a request waiting behind another worker is stale.
        val queued = ownership.capture()
        ownership.navigationChanged()
        ownership.navigationChanged()
        assertEquals("recents", ownership.navigation(queued, "recents", "send"))
        assertEquals("new error", ownership.error(queued, "new error", null))
        assertEquals(null, ownership.error(queued, null, "stale warning"))

        val later = ownership.capture()
        assertEquals("send", ownership.navigation(later, "recents", "send"))
        assertEquals("selection warning", ownership.error(later, null, "selection warning"))
    }

    @Test
    fun independentErrorChangeProtectsNewMessageAndExplicitClearWithoutCancellingNavigation() {
        val ownership = FileSelectionUiOwnership()
        val delayed = ownership.capture()
        ownership.errorChanged()
        assertEquals("network error", ownership.error(delayed, "network error", null))
        assertEquals("network error", ownership.error(delayed, "network error", "old selection warning"))
        assertEquals("send", ownership.navigation(delayed, "recents", "send"))

        val beforeClear = ownership.capture()
        ownership.errorChanged()
        assertEquals(null, ownership.error(beforeClear, null, "old selection warning"))
        val afterClear = ownership.capture()
        assertEquals("new selection warning", ownership.error(afterClear, null, "new selection warning"))
    }

    @Test
    fun selectionWarningsRemainOrderedWithoutInvalidatingQueuedSelections() {
        val ownership = FileSelectionUiOwnership()
        val first = ownership.capture()
        val second = ownership.capture()
        assertEquals("first warning", ownership.error(first, null, "first warning"))
        assertEquals("second warning", ownership.error(second, "first warning", "second warning"))
        assertEquals(null, ownership.error(second, "first warning", null))
    }
}
