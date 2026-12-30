package com.riccardopinato.inviaalpc.transfer

/**
 * Main-thread service ownership. A runtime session may be replaced before
 * Android delivers the next ACTION_START; both the ticket and live ID matter.
 */
internal class SessionHealthFence {
    class Ticket internal constructor(
        val sessionId: String,
        val expectedIp: String,
        val startId: Int
    )

    var active: Ticket? = null
        private set

    var latestStartId: Int? = null
        private set

    // Android assigns a start ID even to an ignored/null intent.
    fun observeStart(startId: Int) {
        latestStartId = startId
    }

    /** Service-level deadline applies to the actual live runtime, not a ticket. */
    fun retireForTimeout(liveSessionId: String?): String? {
        active = null
        return liveSessionId
    }

    fun begin(sessionId: String, expectedIp: String, startId: Int): Ticket =
        Ticket(sessionId, expectedIp, startId).also { active = it }

    fun isCurrent(ticket: Ticket, liveSessionId: String?): Boolean =
        active === ticket && ticket.sessionId == liveSessionId

    fun retire(ticket: Ticket) {
        if (active === ticket) active = null
    }
}
