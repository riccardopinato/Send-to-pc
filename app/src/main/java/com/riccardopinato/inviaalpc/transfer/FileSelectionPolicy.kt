package com.riccardopinato.inviaalpc.transfer

/**
 * Admission is bounded by the remaining capacity, in the original selection
 * order. Existing and repeated keys do not consume slots or trigger a new
 * provider lookup. Failed and over-limit inputs are counted separately.
 */
internal object FileSelectionPolicy {

    data class Result<R>(
        val added: List<R>,
        val failedCount: Int,
        val limitCount: Int
    )

    fun <T, R : Any> select(
        existingKeys: Collection<String>,
        requested: List<T>,
        maxSelected: Int,
        key: (T) -> String,
        resolve: (T) -> R?
    ): Result<R> {
        val existing = existingKeys.toSet()
        val remaining = (maxSelected - existing.size).coerceAtLeast(0)
        val candidates = requested.distinctBy(key).filterNot { key(it) in existing }
        val attempted = candidates.take(remaining)
        val added = attempted.mapNotNull(resolve)

        return Result(
            added = added,
            failedCount = attempted.size - added.size,
            limitCount = candidates.size - attempted.size
        )
    }
}
