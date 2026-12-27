package com.riccardopinato.inviaalpc.transfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class TransferMutationScopeInstrumentedTest {
    @Test
    fun staleCompletionKeepsOldHistoryAndCannotChangeNewSession() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = TransferSessionManager(context)
        val old = manager.create("127.0.0.1", 8734, "synthetic", emptyList(), null, null)
        val oldScope = checkNotNull(manager.captureMutationScope(old.id))
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val marker = java.util.UUID.randomUUID().toString()
        val worker = thread {
            try {
                ready.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                manager.updateStatus(TransferStatus.CONNECTED, oldScope)
                manager.updateProgress(TransferProgress("old", "old", 3, 10, 1, TransferDirection.PC_TO_PHONE), oldScope)
                manager.registerExpectedBatch("stale", 9, 99, oldScope)
                manager.expire(oldScope)
                check(manager.completeTransfer("old", 3, TransferDirection.PC_TO_PHONE,
                    kind = TransferContentKind.TEXT, textContent = marker, completionKey = "same", scope = oldScope))
                check(!manager.completeTransfer("old", 3, TransferDirection.PC_TO_PHONE,
                    kind = TransferContentKind.TEXT, textContent = marker, completionKey = "same", scope = oldScope))
            } catch (failure: Throwable) {
                failures.add(failure)
            } finally { done.countDown() }
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            manager.end(SessionEndReason.USER_STOP)
            assertNull(manager.captureMutationScope(old.id))
            val fresh = manager.create("127.0.0.1", 8734, "synthetic", emptyList(), null, null)
            val freshScope = checkNotNull(manager.captureMutationScope(fresh.id))
            val current = manager.session.value
            val progress = manager.progress.value
            val operation = manager.operationSummary.value
            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertTrue(failures.toString(), failures.isEmpty())
            assertEquals(current, manager.session.value)
            assertEquals(progress, manager.progress.value)
            assertEquals(operation, manager.operationSummary.value)
            assertEquals(listOf(old.id), manager.history.value.filter { it.textContent == marker }.map { it.sessionId })
            assertTrue(manager.completeTransfer("new", 3, TransferDirection.PC_TO_PHONE,
                kind = TransferContentKind.TEXT, textContent = marker, completionKey = "same", scope = freshScope))
            assertEquals(listOf(fresh.id, old.id), manager.history.value.filter { it.textContent == marker }.map { it.sessionId })
            assertEquals(1, manager.operationSummary.value?.completedFiles)
        } finally {
            release.countDown()
            worker.join(6000)
        }
    }
}
