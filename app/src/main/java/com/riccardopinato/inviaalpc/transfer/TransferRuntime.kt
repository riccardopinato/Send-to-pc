package com.riccardopinato.inviaalpc.transfer

import android.content.Context

object TransferRuntime {

    @Volatile
    private var initialized = false

    lateinit var sessionManager: TransferSessionManager
        private set

    lateinit var trustedDeviceStore: TrustedDeviceStore
        private set

    // Listener replacement can overlap a previous provider call. One process
    // ledger must own both generations; a per-listener snapshot loses receipts.
    private lateinit var uploadStore: Lazy<ResumableUploadStore>

    internal fun resumableUploadStore(): ResumableUploadStore = uploadStore.value

    @Volatile
    var server: LocalTransferServer? = null
        private set

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return

        sessionManager = TransferSessionManager(context.applicationContext)
        trustedDeviceStore = TrustedDeviceStore(context.applicationContext)
        val app = context.applicationContext
        // The lazy initializer only loads metadata. Provider maintenance runs
        // outside its monitor on the listener's IO coroutine.
        uploadStore = lazy { ResumableUploadStore(app, false, null) }
        initialized = true
    }

    @Synchronized
    fun attachServer(value: LocalTransferServer) {
        server?.stop()
        server = value
    }

    @Synchronized
    fun stopServer() {
        runCatching { server?.stop() }
        server = null
    }

    @Synchronized
    fun stopEverythingIfSession(sessionId: String, reason: SessionEndReason): Boolean {
        if (!::sessionManager.isInitialized || sessionManager.session.value?.id != sessionId) {
            return false
        }
        stopEverything(reason)
        return true
    }

    @Synchronized
    fun stopEverything(
        reason: SessionEndReason = SessionEndReason.USER_STOP
    ) {
        stopServer()

        if (::sessionManager.isInitialized) {
            sessionManager.end(reason)
            sessionManager.destroy()
        }
    }
}
