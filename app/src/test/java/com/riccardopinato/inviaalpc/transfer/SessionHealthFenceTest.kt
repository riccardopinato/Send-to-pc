package com.riccardopinato.inviaalpc.transfer

import org.junit.Assert.*
import org.junit.Test

class SessionHealthFenceTest {
    @Test
    fun runtimeReplacementInvalidatesOldGraceBeforeNewServiceStart() {
        val fence = SessionHealthFence()
        val old = fence.begin("old", "192.168.1.10", 1)
        assertTrue(fence.isCurrent(old, "old"))
        // Runtime may create a successor before ACTION_START dispatch.
        assertFalse(fence.isCurrent(old, "new"))
        val next = fence.begin("new", "192.168.1.11", 2)
        assertFalse(fence.isCurrent(old, "new"))
        assertTrue(fence.isCurrent(next, "new"))
        assertEquals("192.168.1.11", next.expectedIp)
    }

    @Test
    fun repeatedStartForSameSessionRetiresOldTimedWork() {
        val fence = SessionHealthFence()
        val old = fence.begin("same", "192.168.1.10", 1)
        val current = fence.begin("same", "192.168.1.10", 2)
        assertFalse(fence.isCurrent(old, "same"))
        assertTrue(fence.isCurrent(current, "same"))
        assertEquals(2, current.startId)
        fence.retire(old)
        assertTrue(fence.isCurrent(current, "same"))
    }

    @Test
    fun terminalAndDestroyRetireOnlyExactOwner() {
        val fence = SessionHealthFence()
        val old = fence.begin("old", "192.168.1.10", 1)
        val live = fence.begin("new", "192.168.1.10", 2)
        fence.retire(old)
        assertTrue(fence.isCurrent(live, "new"))
        assertFalse(fence.isCurrent(live, null))
        fence.retire(live)
        assertFalse(fence.isCurrent(live, "new"))
        assertNull(fence.active)
    }

    @Test
    fun ignoredStaleStopStillAdvancesDeliveredAndroidStartId() {
        val fence = SessionHealthFence()
        fence.observeStart(2)
        val current = fence.begin("new", "192.168.1.10", 2)
        fence.observeStart(3) // stale Stop, ignored by session identity
        assertTrue(fence.isCurrent(current, "new"))
        assertEquals(3, fence.latestStartId)
        assertEquals(2, current.startId)
    }

    @Test
    fun serviceTimeoutRetiresTicketAndTargetsActualLiveRuntime() {
        val fence = SessionHealthFence()
        fence.observeStart(2)
        val old = fence.begin("old", "192.168.1.10", 2)
        fence.observeStart(3)
        // Runtime successor exists before delivery of its ACTION_START.
        assertEquals("new", fence.retireForTimeout("new"))
        assertNull(fence.active)
        assertFalse(fence.isCurrent(old, "old"))
        assertNull(fence.retireForTimeout(null))
    }

}
