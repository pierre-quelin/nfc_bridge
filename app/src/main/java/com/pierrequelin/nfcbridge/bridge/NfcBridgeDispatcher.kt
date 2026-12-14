package com.pierrequelin.nfcbridge.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abstraction over Android IsoDep so [NfcBridgeDispatcher] can be unit-tested on JVM.
 */
interface IIsoDepSession {
    val isConnected: Boolean
    fun transceive(apdu: ByteArray): ByteArray
    fun close()
}

/**
 * Dispatches NDJSON v1 `hal`, `io`, and `sys` requests to the NFC IsoDep session and UI feedback.
 */
class NfcBridgeDispatcher(
    private val transport: IBridgeTransport,
    private val onFeedback: (colorHex: String?, statusText: String?, vibrateMs: Long?) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val apduExecutor = Executors.newSingleThreadExecutor()
    private val pollingActive = AtomicBoolean(false)

    @Volatile
    private var activeSession: IIsoDepSession? = null

    @Volatile
    private var activeUidHex: String = ""

    init {
        transport.setMessageHandler(::onIncomingMessage)
    }

    fun attachCard(uidHex: String, techWire: String, atsHex: String, session: IIsoDepSession) {
        activeSession = session
        activeUidHex = uidHex
        val payload = JSONObject().apply {
            put("antenna", 0)
            put("uidHex", uidHex.lowercase())
            put("tech", techWire)
            if (atsHex.isNotEmpty()) put("atsHex", atsHex.lowercase())
        }
        transport.send(
            BridgeMessage(
                domain = BridgeDomain.Hal,
                type = BridgeMessageType.Evt,
                op = "cardPresent",
                payload = payload
            )
        )
        onLog("EVT hal.cardPresent uid=$uidHex tech=$techWire")
    }

    fun detachCard() {
        val current = activeSession ?: return
        runCatching { current.close() }
        activeSession = null
        if (activeUidHex.isNotEmpty()) {
            val payload = JSONObject().apply {
                put("antenna", 0)
                put("uidHex", activeUidHex.lowercase())
            }
            transport.send(
                BridgeMessage(
                    domain = BridgeDomain.Hal,
                    type = BridgeMessageType.Evt,
                    op = "cardAbsent",
                    payload = payload
                )
            )
            onLog("EVT hal.cardAbsent uid=$activeUidHex")
            activeUidHex = ""
        }
    }

    fun shutdown() {
        apduExecutor.shutdownNow()
    }

    private fun onIncomingMessage(msg: BridgeMessage) {
        if (msg.type != BridgeMessageType.Req) return

        when (msg.domain) {
            BridgeDomain.Hal -> handleHalRequest(msg)
            BridgeDomain.Io -> handleIoRequest(msg)
            BridgeDomain.Sys -> handleSysRequest(msg)
            else -> replyError(msg, "UNSUPPORTED_DOMAIN", "Unsupported domain ${msg.domain.wire}")
        }
    }

    private fun handleHalRequest(msg: BridgeMessage) {
        when (msg.op) {
            "open", "close" -> replyOk(msg)
            "getCapabilities" -> {
                val payload = JSONObject().apply {
                    put("maxAntennas", 1)
                    put("maxSams", 0)
                    put("techs", JSONArray(listOf("iso14443a", "iso14443b")))
                }
                replyOk(msg, payload)
            }
            "startPolling" -> {
                pollingActive.set(true)
                onFeedback("#1565C0", "Polling NFC actif...", null)
                replyOk(msg)
            }
            "stopPolling" -> {
                pollingActive.set(false)
                onFeedback("#455A64", "Polling NFC arrêté", null)
                replyOk(msg)
            }
            "exchange" -> {
                val apduHex = msg.payload.optString("apduHex", "").replace(" ", "")
                if (apduHex.isEmpty() || apduHex.length % 2 != 0) {
                    replyError(msg, "INVALID_APDU", "Missing or invalid apduHex")
                    return
                }
                apduExecutor.execute {
                    val session = activeSession
                    if (session == null || !session.isConnected) {
                        replyError(msg, "NO_CARD_PRESENT", "No active IsoDep card")
                        return@execute
                    }
                    runCatching {
                        val capdu = hexToBytes(apduHex)
                        val rapdu = session.transceive(capdu)
                        val rapduHex = bytesToHex(rapdu)
                        val rspPayload = JSONObject().apply {
                            put("apduHex", rapduHex)
                        }
                        replyOk(msg, rspPayload)
                        onLog("APDU >> $apduHex | << $rapduHex")
                    }.onFailure { e ->
                        replyError(msg, "TRANSCEIVE_ERROR", e.message ?: "IsoDep error")
                        detachCard()
                    }
                }
            }
            else -> replyError(msg, "UNKNOWN_OP", "Unknown hal op ${msg.op}")
        }
    }

    private fun handleIoRequest(msg: BridgeMessage) {
        when (msg.op) {
            "setLed" -> {
                val color = msg.payload.optString("color", "off")
                val hex = when (color) {
                    "green" -> "#2E7D32"
                    "red" -> "#B00020"
                    "yellow" -> "#F57C00"
                    "blue" -> "#1565C0"
                    else -> "#455A64"
                }
                onFeedback(hex, null, null)
                replyOk(msg)
            }
            "beep" -> {
                val durationMs = msg.payload.optLong("durationMs", 120L).coerceIn(20L, 1500L)
                onFeedback(null, null, durationMs)
                replyOk(msg)
            }
            else -> replyError(msg, "UNKNOWN_OP", "Unknown io op ${msg.op}")
        }
    }

    private fun handleSysRequest(msg: BridgeMessage) {
        when (msg.op) {
            "ping" -> replyOk(msg, JSONObject().apply { put("pong", true) })
            else -> replyError(msg, "UNKNOWN_OP", "Unknown sys op ${msg.op}")
        }
    }

    private fun replyOk(req: BridgeMessage, payload: JSONObject = JSONObject()) {
        transport.send(
            BridgeMessage(
                v = req.v,
                domain = req.domain,
                type = BridgeMessageType.Rsp,
                id = req.id,
                op = req.op,
                status = BridgeStatus.Ok,
                payload = payload
            )
        )
    }

    private fun replyError(req: BridgeMessage, code: String, message: String) {
        transport.send(
            BridgeMessage(
                v = req.v,
                domain = req.domain,
                type = BridgeMessageType.Rsp,
                id = req.id,
                op = req.op,
                status = BridgeStatus.Error,
                errorCode = code,
                errorMessage = message
            )
        )
    }

    companion object {
        fun bytesToHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        fun hexToBytes(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "Invalid hex length" }
            return ByteArray(hex.length / 2) { i ->
                hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }
    }
}
