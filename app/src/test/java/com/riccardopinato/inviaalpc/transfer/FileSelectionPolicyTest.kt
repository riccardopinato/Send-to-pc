package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSelectionPolicyTest {

    @Test
    fun partialProviderFailureIsCountedAndOtherFilesAreRetained() {
        val calls = mutableListOf<String>()
        val result = FileSelectionPolicy.select(emptyList(), listOf("a", "missing", "b"), 3, { it }) {
            calls.add(it)
            it.takeUnless { value -> value == "missing" }
        }
        assertEquals(listOf("a", "b"), result.added)
        assertEquals(1, result.failedCount)
        assertEquals(0, result.limitCount)
        assertEquals(listOf("a", "missing", "b"), calls)
    }

    @Test
    fun existingAndRepeatedKeysDoNotConsumeSlotsOrTriggerProviderReads() {
        val calls = mutableListOf<String>()
        val result = FileSelectionPolicy.select(listOf("existing"), listOf("existing", "a", "a", "b"), 3, { it }) {
            calls.add(it)
            it
        }
        assertEquals(listOf("a", "b"), result.added)
        assertEquals(0, result.failedCount)
        assertEquals(0, result.limitCount)
        assertEquals(listOf("a", "b"), calls)
    }

    @Test
    fun failuresAndCapacityOmissionsAreAccountedForSeparately() {
        val calls = mutableListOf<String>()
        val result = FileSelectionPolicy.select(listOf("existing"), listOf("missing", "a", "b", "b"), 3, { it }) {
            calls.add(it)
            it.takeUnless { value -> value == "missing" }
        }
        assertEquals(listOf("a"), result.added)
        assertEquals(1, result.failedCount)
        assertEquals(1, result.limitCount)
        assertEquals(listOf("missing", "a"), calls)
    }

    @Test
    fun fullSessionReadsNothingAndReportsOnlyDistinctNewFiles() {
        var calls = 0
        val result = FileSelectionPolicy.select(listOf("existing"), listOf("existing", "new", "new"), 1, { it }) {
            calls++
            it
        }
        assertTrue(result.added.isEmpty())
        assertEquals(0, result.failedCount)
        assertEquals(1, result.limitCount)
        assertEquals(0, calls)
    }

    @Test
    fun allFailuresAndDuplicateOnlySelectionRemainDistinguishable() {
        val failed = FileSelectionPolicy.select<String, String>(emptyList(), listOf("a", "b"), 2, { it }) { null }
        assertTrue(failed.added.isEmpty())
        assertEquals(2, failed.failedCount)
        assertEquals(0, failed.limitCount)

        val duplicates = FileSelectionPolicy.select<String, String>(listOf("a"), listOf("a"), 1, { it }) { error("must not resolve") }
        assertTrue(duplicates.added.isEmpty())
        assertEquals(0, duplicates.failedCount)
        assertEquals(0, duplicates.limitCount)
    }
}
