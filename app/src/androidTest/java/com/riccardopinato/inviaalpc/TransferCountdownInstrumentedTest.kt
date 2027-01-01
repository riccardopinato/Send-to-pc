package com.riccardopinato.inviaalpc

import android.app.Application
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.riccardopinato.inviaalpc.transfer.SessionEndReason
import com.riccardopinato.inviaalpc.transfer.TransferRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TransferCountdownInstrumentedTest {
    @Test
    fun activeSessionCountdownResumesWithNewViewModelAndClearsOnEnd() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        TransferRuntime.initialize(app)
        val manager = TransferRuntime.sessionManager
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        val factory = ViewModelProvider.AndroidViewModelFactory.getInstance(app)
        // Do not touch any existing live transfer or open a network listener.
        assertNull(manager.session.value)
        var admittedId: String? = null
        try {
            lateinit var first: TransferViewModel
            lateinit var second: TransferViewModel
            instrumentation.runOnMainSync {
                first = ViewModelProvider(firstStore, factory)[TransferViewModel::class.java]
                admittedId = manager.create(
                    "127.0.0.1", 8734, "synthetic", emptyList(), null, null
                ).id
            }
            instrumentation.waitForIdleSync()
            assertTrue(first.uiState.value.remainingSeconds > 0L)

            val sessionId = checkNotNull(manager.session.value).id
            instrumentation.runOnMainSync {
                firstStore.clear()
                second = ViewModelProvider(secondStore, factory)[TransferViewModel::class.java]
            }
            instrumentation.waitForIdleSync()
            assertEquals(sessionId, manager.session.value?.id)
            assertTrue(second.uiState.value.remainingSeconds > 0L)

            instrumentation.runOnMainSync {
                manager.end(SessionEndReason.USER_STOP)
                manager.destroy()
            }
            instrumentation.waitForIdleSync()
            assertEquals(0L, second.uiState.value.remainingSeconds)
        } finally {
            instrumentation.runOnMainSync {
                firstStore.clear()
                secondStore.clear()
                if (admittedId != null && manager.session.value?.id == admittedId) {
                    manager.end(SessionEndReason.USER_STOP)
                    manager.destroy()
                }
                if (admittedId != null && manager.session.value == null) {
                    manager.clearLastEndReason()
                }
            }
        }
    }
}
