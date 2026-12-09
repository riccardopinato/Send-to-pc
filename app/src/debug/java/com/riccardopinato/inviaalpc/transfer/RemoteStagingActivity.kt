package com.riccardopinato.inviaalpc.transfer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * DEBUG ONLY. Browser QR is physically scanned by the phone, but the
 * signaling origin is strictly pinned to adb-reversed localhost:18734.
 * Not a public WAN product, production APK feature or paid TURN client.
 */
class RemoteStagingActivity : ComponentActivity() {
    companion object {
        private const val STAGING_ORIGIN = "http://127.0.0.1:18734"
    }

    private val signalingOrigin: String get() =
        com.riccardopinato.inviaalpc.BuildConfig.REMOTE_WAN_ORIGIN
            .ifBlank { STAGING_ORIGIN }

    private var screenStatus by mutableStateOf("Nessuna sessione remota.")
    private var candidateQr by mutableStateOf<RemoteDtlsQrBinding.QrSession?>(null)
    private var connected by mutableStateOf(false)
    private var sending by mutableStateOf(false)
    private var streamingV2 by mutableStateOf(false)
    private var pausedV2 by mutableStateOf(false)
    private var peer: AndroidWebRtcStagingPeer? = null
    private var bridge: AndroidRemoteSignalBridge? = null
    private var signalJob: Job? = null

    private val qrScanner = registerForActivityResult(ScanContract()) { scan ->
        val text = scan.contents
        if (text.isNullOrBlank()) {
            screenStatus = "Scansione annullata."
        } else {
            runCatching {
                RemoteDtlsQrBinding.fromScannedQr(text, signalingOrigin)
            }.onSuccess {
                candidateQr = it
                screenStatus = "QR autenticabile. Conferma la connessione."
            }.onFailure {
                candidateQr = null
                screenStatus = "QR non valido o scaduto. Nessuna connessione avviata."
            }
        }
    }

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && connected && !sending) {
            // SAF grants allow a user to reselect a partial after app restart.
            // No file content is sent to the signaling service.
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            sendSelectedFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(
                            "Send to PC — Remote Lab",
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Text(
                            if (signalingOrigin.startsWith("https://"))
                                "PILOTA WAN DEBUG: WebRTC cifrato con QR autenticato. " +
                                    "STUN gratuito; TURN disponibile solo se autorizzato " +
                                    "sul server. La connessione diretta può non riuscire."
                            else
                                "Modalità DEBUG: WebRTC cifrato, QR autenticato, signaling " +
                                    "esclusivamente localhost tramite adb reverse. " +
                                    "Non è un collegamento Internet pubblico.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = peer == null,
                            onClick = {
                                qrScanner.launch(
                                    ScanOptions()
                                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                        .setPrompt("Scansiona il QR del PC in laboratorio")
                                        .setBeepEnabled(false)
                                )
                            }
                        ) { Text("Inquadra QR del PC") }

                        if (candidateQr != null && peer == null) {
                            Text(
                                "Associazione valida (sessione " +
                                    candidateQr!!.id.takeLast(6) +
                                    "). Le credenziali non vengono mostrate."
                            )
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { candidateQr?.let(::connect) }
                            ) { Text("Conferma collegamento") }
                        }
                        if (connected) {
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !sending,
                                onClick = { filePicker.launch(arrayOf("*/*")) }
                            ) { Text("Seleziona file da inviare (v1 o v2 streaming)") }
                            if (streamingV2 && sending) {
                                OutlinedButton(
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        pausedV2 = !pausedV2
                                        if (pausedV2) peer?.pauseFileV2()
                                        else peer?.resumeFileV2()
                                    }
                                ) { Text(if (pausedV2) "Riprendi invio" else "Metti in pausa") }
                            }
                        }
                        if (peer != null) {
                            OutlinedButton(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { disconnect(revoke = true) }
                            ) { Text("Termina e revoca QR") }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(screenStatus, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
    }

    private fun connect(qr: RemoteDtlsQrBinding.QrSession) {
        if (peer != null) return
        screenStatus = "Caricamento configurazione ICE sicura..."
        lifecycleScope.launch {
            val remote = AndroidRemoteSignalBridge(qr.origin, qr.id, qr.phoneToken)
            val ice = try {
                remote.fetchIceServers()
            } catch (_: Exception) {
                screenStatus = "Configurazione ICE non disponibile: controlla HTTPS."
                return@launch
            }
            if (peer != null || isFinishing) return@launch
            beginPeer(qr, remote, ice)
        }
    }

    private fun beginPeer(
        qr: RemoteDtlsQrBinding.QrSession,
        remote: AndroidRemoteSignalBridge,
        ice: AndroidRemoteSignalBridge.IceConfiguration
    ) {
        bridge = remote
        screenStatus = "Attesa dell'offerta SDP e verifica del fingerprint..."
        val rtc = AndroidWebRtcStagingPeer(
            context = this,
            isOfferer = false,
            onSignal = { kind, payload ->
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        remote.post(kind, payload)
                    } catch (_: Exception) {
                        runOnUiThread {
                            disconnect(revoke = false)
                            screenStatus = "Signaling non disponibile."
                        }
                    }
                }
            },
            onFile = { name, bytes, _ ->
                try {
                    // This is a staged, bounded 16-MiB receiver, not the
                    // durable v2 streaming or a public MediaStore download.
                    val dir = File(filesDir, "remote-lab-inbox")
                    check(dir.isDirectory || dir.mkdirs()) { "inbox_unavailable" }
                    val safe = name.filter { it.code in 32..126 }
                        .replace('/', '_').replace('\\', '_')
                        .take(100).ifBlank { "file.bin" }
                    val partial = File.createTempFile("remote-", ".part", dir)
                    try {
                        partial.outputStream().use { out -> out.write(bytes); out.flush() }
                        val final = File(dir, UUID.randomUUID().toString() + "-" + safe)
                        check(partial.renameTo(final)) { "commit_failed" }
                        runOnUiThread {
                            screenStatus = "File verificato e salvato nell'area privata: " +
                                final.name + " (" + bytes.size + " byte)"
                        }
                    } finally {
                        partial.delete()
                    }
                } catch (error: Exception) {
                    runOnUiThread { screenStatus = "Salvataggio non riuscito: verifica spazio libero." }
                    // Do not ACK a file that failed to persist on disk.
                    throw error
                }
            },
            onStatus = { state ->
                runOnUiThread {
                    if (state.contains("error") || state.contains("rejected")) {
                        screenStatus = "Collegamento rifiutato: " + state.take(80)
                        connected = false
                    } else if (state == "channel_OPEN") {
                        connected = rtcReady()
                        screenStatus = if (connected) "Peer verificato: trasferimento pronto."
                        else "Attesa dell'autenticazione del peer."
                    } else if (state.startsWith("v2_tx_")) {
                        val parts = state.removePrefix("v2_tx_").split("_ack_", "_of_")
                        if (parts.size == 3) {
                            screenStatus = "Streaming v2: " + parts[1] + " / " +
                                parts[2] + " byte confermati dal ricevente"
                        }
                    } else if (state == "v2_channel_OPEN") {
                        screenStatus = "Streaming v2 disponibile (QR autenticato)."
                    } else if (state == "channel_CLOSED") {
                        connected = false
                        screenStatus = "Canale chiuso."
                    }
                }
            },
            iceServers = ice.servers,
            relayOnly = ice.relayOnly,
            qrBinding = qr.binding,
            onFileV2 = { name, file, _ ->
                runOnUiThread {
                    screenStatus = "File v2 autenticato e verificato: " +
                        name.take(90) + " (" + file.length() + " byte, archivio privato)."
                }
            }
        )
        peer = rtc
        signalJob = lifecycleScope.launch(Dispatchers.IO) {
            var cursor = 0L
            try {
                while (isActive) {
                    val batch = remote.poll(cursor)
                    for (signal in batch.messages) {
                        rtc.receiveSignal(signal.kind, signal.payload)
                    }
                    cursor = batch.cursor
                    if (rtc.ready && !connected) {
                        runOnUiThread {
                            connected = true
                            screenStatus = "Peer verificato: trasferimento pronto."
                        }
                    }
                    delay(if (qr.origin.startsWith("https://")) 1200L else 200L)
                }
            } catch (_: Exception) {
                runOnUiThread {
                    connected = false
                    screenStatus = "Sessione interrotta o signaling scaduto."
                    disconnect(revoke = false)
                }
            }
        }
    }

    private fun rtcReady(): Boolean = peer?.ready == true

    private fun sendSelectedFile(uri: Uri) {
        val rtc = peer ?: return
        sending = true
        pausedV2 = false
        screenStatus = "Preparazione del file e calcolo SHA-256 incrementale..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val file = rtc.prepareFileV2(uri)
                val isV2 = file.size > AndroidWebRtcStagingPeer.MAX_FILE_SIZE
                if (isV2) {
                    check(rtc.v2Ready) { "v2_channel_not_ready" }
                    runOnUiThread { streamingV2 = true }
                    val prefs = getSharedPreferences("debug_v2_resume_source", Context.MODE_PRIVATE)
                    val identity = uri.toString() + ":" + file.name + ":" +
                        file.size + ":" + file.sha256
                    val savedId = prefs.getString("transfer_id", null)
                    val id = if (prefs.getString("identity", null) == identity &&
                        savedId != null && runCatching { UUID.fromString(savedId) }.isSuccess
                    ) savedId else UUID.randomUUID().toString()
                    // A nonsecret transfer identifier survives process/network
                    // restart, but only for the SAME exact file/hash metadata.
                    check(prefs.edit().putString("identity", identity)
                        .putString("transfer_id", id).commit()) {
                        "resume_id_not_persisted"
                    }
                    val result = rtc.sendFileV2(file, id)
                    check(result == file.sha256) { "v2_final_ack_invalid" }
                    prefs.edit().clear().apply()
                } else {
                    val bytes = ByteArrayOutputStream()
                    contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(bytes.size() + count <= AndroidWebRtcStagingPeer.MAX_FILE_SIZE) {
                                "file_too_large"
                            }
                            bytes.write(buffer, 0, count)
                        }
                    } ?: error("file_unreadable")
                    val result = rtc.sendFile(file.name, bytes.toByteArray())
                    check(result == file.sha256) { "source_changed_during_v1_send" }
                }
                runOnUiThread {
                    screenStatus = "Trasferimento " + (if (isV2) "v2" else "v1") +
                        " completo. SHA-256 verificato dal ricevente: " +
                        file.sha256.take(16) + "…"
                }
            } catch (_: Exception) {
                runOnUiThread {
                    screenStatus = "Invio non riuscito. L'eventuale ID v2 resta " +
                        "disponibile per un nuovo QR e la riselezione dello stesso file."
                }
            } finally {
                runOnUiThread {
                    sending = false
                    streamingV2 = false
                    pausedV2 = false
                }
            }
        }
    }

    private fun disconnect(revoke: Boolean) {
        val old = bridge
        signalJob?.cancel()
        signalJob = null
        peer?.close()
        peer = null
        bridge = null
        candidateQr = null
        connected = false
        sending = false
        streamingV2 = false
        pausedV2 = false
        if (revoke && old != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching { old.closeSession() }
            }
        }
        screenStatus = if (revoke) "Sessione revocata." else "Sessione terminata."
    }

    override fun onDestroy() {
        disconnect(revoke = false)
        super.onDestroy()
    }
}
