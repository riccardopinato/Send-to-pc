package com.riccardopinato.inviaalpc.transfer

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serializes selection admission, not merely provider reads. Capture and commit
 * stay on the caller's context (Main for TransferViewModel); the blocking
 * provider work runs on IO. The next request cannot read a stale pre-commit
 * selection, and cancellation before returning from IO cannot commit it.
 */
internal class FileSelectionWorkQueue(
    private val worker: CoroutineDispatcher = Dispatchers.IO
) {
    private val mutex = Mutex()

    suspend fun <S, R> run(
        capture: () -> S,
        work: (S) -> R,
        commit: (R) -> Unit
    ) {
        mutex.withLock {
            val snapshot = capture()
            val result = withContext(worker) { work(snapshot) }
            commit(result)
        }
    }
}

/**
 * Main-confined ownership captured when the user requests selection, before it
 * waits in the IO queue. Explicit navigation and independent error actions
 * invalidate old tickets even when their visible value is unchanged.
 * Selection-owned warnings remain ordered by the queue.
 */
internal class FileSelectionUiOwnership {
    data class Ticket internal constructor(
        internal val navigationRevision: Long,
        internal val errorRevision: Long
    )

    private var navigationRevision = 0L
    private var errorRevision = 0L

    fun capture(): Ticket = Ticket(navigationRevision, errorRevision)

    fun navigationChanged() {
        navigationRevision++
        // setSection also explicitly clears the error.
        errorChanged()
    }

    fun errorChanged() {
        errorRevision++
    }

    fun <T> navigation(ticket: Ticket, current: T, requested: T): T =
        if (ticket.navigationRevision == navigationRevision) requested else current

    fun error(ticket: Ticket, current: String?, selectionWarning: String?): String? =
        if (ticket.errorRevision == errorRevision) selectionWarning else current
}
