package com.riccardopinato.inviaalpc.transfer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.riccardopinato.inviaalpc.AppLanguageStore
import com.riccardopinato.inviaalpc.AppText
import com.riccardopinato.inviaalpc.MainActivity
import com.riccardopinato.inviaalpc.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class TransferForegroundService : Service() {

    companion object {
        const val ACTION_START =
            "com.riccardopinato.inviaalpc.action.START"

        const val ACTION_STOP =
            "com.riccardopinato.inviaalpc.action.STOP"

        private const val EXTRA_SESSION_ID = "session_id"

        private const val CHANNEL_ID =
            "transfer_session"

        private const val NOTIFICATION_ID = 101

        private const val WAKE_LOCK_WINDOW_MS =
            2L * 60L * 60L * 1000L

        private const val HEALTH_CHECK_MS = 5_000L
    }

    private val serviceScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val connectivityManager by lazy {
        getSystemService(ConnectivityManager::class.java)
    }

    private var sessionJob: Job? = null
    private var networkGraceJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallbackRegistered = false
    // Main-confined health state; every new service start has its own ticket.
    private val healthFence = SessionHealthFence()
    private var mismatchSinceMillis: Long? = null

    private val networkCallback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scheduleNetworkEvaluation()
            }

            override fun onLost(network: Network) {
                scheduleNetworkEvaluation()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: android.net.NetworkCapabilities
            ) {
                scheduleNetworkEvaluation()
            }

            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties
            ) {
                scheduleNetworkEvaluation()
            }
        }

    override fun onCreate() {
        super.onCreate()
        TransferRuntime.initialize(applicationContext)
        createChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        healthFence.observeStart(startId)
        when (intent?.action) {
            ACTION_STOP -> {
                val requestedId = intent?.getStringExtra(EXTRA_SESSION_ID)
                val ticket = healthFence.active
                if (ticket != null && ticket.sessionId == requestedId) {
                    terminateSession(ticket, SessionEndReason.USER_STOP)
                } else if (TransferRuntime.sessionManager.session.value == null) {
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val session =
                    TransferRuntime.sessionManager.session.value
                        ?: run {
                            stopSelf(startId)
                            return START_NOT_STICKY
                        }

                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(session.id)
                )

                sessionJob?.cancel()
                networkGraceJob?.cancel()
                networkGraceJob = null
                val ticket = healthFence.begin(session.id, session.localIp, startId)
                mismatchSinceMillis = null
                ensureWakeLock()
                registerNetworkCallback()
                startSessionHealthLoop(ticket)
            }
        }

        return START_NOT_STICKY
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) {
            return
        }

        runCatching {
            connectivityManager.registerDefaultNetworkCallback(
                networkCallback
            )
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) {
            return
        }

        runCatching {
            connectivityManager.unregisterNetworkCallback(
                networkCallback
            )
        }
        networkCallbackRegistered = false
    }

    private fun isCurrent(ticket: SessionHealthFence.Ticket): Boolean =
        healthFence.isCurrent(ticket, TransferRuntime.sessionManager.session.value?.id)

    private fun scheduleNetworkEvaluation() {
        serviceScope.launch {
            healthFence.active?.let(::evaluateNetwork)
        }
    }

    private fun startSessionHealthLoop(ticket: SessionHealthFence.Ticket) {
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            while (isCurrent(ticket)) {
                ensureWakeLock()
                val session = TransferRuntime.sessionManager.session.value ?: break
                if (session.isExpired()) {
                    terminateSession(ticket, SessionEndReason.EXPIRED)
                    break
                }
                evaluateNetwork(ticket)
                delay(HEALTH_CHECK_MS)
            }
        }
    }

    private fun evaluateNetwork(ticket: SessionHealthFence.Ticket) {
        if (!isCurrent(ticket)) return
        val expected = ticket.expectedIp
        val observed =
            NetworkUtils.findLanIpv4(
                applicationContext
            )

        if (observed == expected) {
            mismatchSinceMillis = null
            networkGraceJob?.cancel()
            networkGraceJob = null
            return
        }

        if (mismatchSinceMillis == null) {
            mismatchSinceMillis =
                SystemClock.elapsedRealtime()
        }

        if (networkGraceJob?.isActive == true) {
            return
        }

        networkGraceJob =
            serviceScope.launch {
                delay(
                    NetworkRecoveryPolicy.DEFAULT_GRACE_MS
                )

                if (!isCurrent(ticket)) return@launch
                val current =
                    NetworkUtils.findLanIpv4(
                        applicationContext
                    )

                val since = mismatchSinceMillis
                val now = SystemClock.elapsedRealtime()

                if (
                    NetworkRecoveryPolicy.graceExpired(
                        expectedIp = expected,
                        observedIp = current,
                        mismatchSinceMillis = since,
                        nowMillis = now
                    )
                ) {
                    val reason =
                        if (current == null) {
                            SessionEndReason.NETWORK_LOST
                        } else {
                            SessionEndReason.IP_CHANGED
                        }

                    terminateSession(ticket, reason)
                } else {
                    mismatchSinceMillis = null
                }
            }
    }

    private fun terminateSession(
        ticket: SessionHealthFence.Ticket,
        reason: SessionEndReason
    ) {
        if (!isCurrent(ticket)) return
        if (!TransferRuntime.stopEverythingIfSession(ticket.sessionId, reason)) return

        healthFence.retire(ticket)
        sessionJob?.cancel()
        networkGraceJob?.cancel()
        unregisterNetworkCallback()
        releaseWakeLock()

        stopForeground(STOP_FOREGROUND_REMOVE)
        // Ignored older-session Stop/null commands still consume Android
        // start IDs. Stop up to the latest *delivered* command; a newer
        // pending start is not accidentally stopped.
        stopSelf(healthFence.latestStartId ?: ticket.startId)
    }

    private fun ensureWakeLock() {
        val current = wakeLock

        if (current?.isHeld == true) {
            return
        }

        val powerManager =
            getSystemService(
                PowerManager::class.java
            )

        wakeLock =
            powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                packageName + ":transfer"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_WINDOW_MS)
            }
    }

    private fun releaseWakeLock() {
        val current = wakeLock

        if (current?.isHeld == true) {
            runCatching {
                current.release()
            }
        }

        wakeLock = null
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int
    ) {
        // Android dataSync timeout is service-level, not a ticket timeout.
        // Honor it even if the latest start was an ignored stale Stop or a
        // successor runtime exists before its ACTION_START is delivered.
        val timedOutSession = healthFence.retireForTimeout(
            TransferRuntime.sessionManager.session.value?.id
        )
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf() // Android requires stopping this timed-out service.
        sessionJob?.cancel()
        networkGraceJob?.cancel()
        unregisterNetworkCallback()
        releaseWakeLock()
        timedOutSession?.let {
            TransferRuntime.stopEverythingIfSession(it, SessionEndReason.ANDROID_TIMEOUT)
        }
        super.onTimeout(startId, fgsType)
    }

    override fun onDestroy() {
        healthFence.active?.let(healthFence::retire)
        sessionJob?.cancel()
        networkGraceJob?.cancel()
        unregisterNetworkCallback()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(sessionId: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(localized("app_name"))
            .setContentText(localized("notification_active"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    10,
                    Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
            )
            .addAction(
                0,
                localized("notification_end"),
                PendingIntent.getService(
                    this,
                    11,
                    Intent(
                        this,
                        TransferForegroundService::class.java
                    ).apply {
                        action = ACTION_STOP
                        // A PendingIntent from an old notification must not
                        // acquire the successor's identity via UPDATE_CURRENT.
                        data = Uri.parse("send-to-pc://session-stop/$sessionId")
                        putExtra(EXTRA_SESSION_ID, sessionId)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    private fun localized(
        key: String
    ): String =
        AppText.get(
            AppLanguageStore.current(
                applicationContext
            ),
            key
        )

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    localized("notification_channel"),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description =
                        localized(
                            "notification_channel_desc"
                        )
                }
            )
    }
}
