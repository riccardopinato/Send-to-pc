package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpRangeTest {

    @Test
    fun parsesClosedRange() {
        assertEquals(
            100L..199L,
            HttpRange.parse(
                "bytes=100-199",
                1000L
            )
        )
    }

    @Test
    fun parsesOpenEndedRange() {
        assertEquals(
            900L..999L,
            HttpRange.parse(
                "bytes=900-",
                1000L
            )
        )
    }

    @Test
    fun parsesSuffixRange() {
        assertEquals(
            900L..999L,
            HttpRange.parse(
                "bytes=-100",
                1000L
            )
        )
    }

    @Test
    fun clampsEndToFileSize() {
        assertEquals(
            950L..999L,
            HttpRange.parse(
                "bytes=950-5000",
                1000L
            )
        )
    }

    @Test
    fun rejectsOutOfBoundsStart() {
        assertNull(
            HttpRange.parse(
                "bytes=1000-",
                1000L
            )
        )
    }

    @Test
    fun rejectsMalformedRange() {
        assertNull(
            HttpRange.parse(
                "items=1-2",
                1000L
            )
        )

        assertNull(
            HttpRange.parse(
                "bytes=abc-def",
                1000L
            )
        )
    }
    @Test
    fun handlesEmptyAndExtremeFileSizes() {
        assertNull(HttpRange.parse("bytes=0-", 0L))
        assertNull(HttpRange.parse("bytes=0-", -1L))
        assertEquals(0L..0L, HttpRange.parse("bytes=-99", 1L))
        assertEquals(
            (Long.MAX_VALUE - 1)..(Long.MAX_VALUE - 1),
            HttpRange.parse("bytes=9223372036854775806-", Long.MAX_VALUE)
        )
    }

    @Test
    fun rejectsInvalidAndOverflowingRanges() {
        for (header in listOf(
            "bytes=-0", "bytes=10-9", "bytes=-",
            "bytes=9223372036854775808-", "bytes=0-9223372036854775808"
        )) {
            assertNull(header, HttpRange.parse(header, 1000L))
        }
    }
}
