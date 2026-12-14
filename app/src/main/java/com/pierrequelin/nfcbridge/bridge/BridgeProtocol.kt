package com.pierrequelin.nfcbridge.bridge

import org.json.JSONObject

enum class BridgeDomain(val wire: String) {
    Serport("serport"),
    Io("io"),
    Hal("hal"),
    Sam("sam"),
    Ticketing("ticketing"),
    Sys("sys");

    companion object {
        fun fromWire(value: String): BridgeDomain? = entries.firstOrNull { it.wire == value }
    }
}

enum class BridgeMessageType(val wire: String) {
    Req("req"),
    Rsp("rsp"),
    Evt("evt");

    companion object {
        fun fromWire(value: String): BridgeMessageType? = entries.firstOrNull { it.wire == value }
    }
}

enum class BridgeStatus(val wire: String) {
    Ok("ok"),
    Error("error");

    companion object {
        fun fromWire(value: String): BridgeStatus? = entries.firstOrNull { it.wire == value }
    }
}

data class BridgeMessage(
    val v: Int = 1,
    val domain: BridgeDomain,
    val type: BridgeMessageType,
    val id: String = "",
    val op: String,
    val status: BridgeStatus = BridgeStatus.Ok,
    val errorCode: String = "",
    val errorMessage: String = "",
    val payload: JSONObject = JSONObject()
)

object BridgeCodec {
    const val PROTOCOL_VERSION = 1

    fun encodeNdjsonLine(msg: BridgeMessage): String {
        val obj = JSONObject().apply {
            put("v", msg.v)
            put("domain", msg.domain.wire)
            put("type", msg.type.wire)
            if (msg.id.isNotEmpty()) put("id", msg.id)
            put("op", msg.op)
            if (msg.type == BridgeMessageType.Rsp) {
                put("status", msg.status.wire)
                if (msg.errorCode.isNotEmpty()) put("errorCode", msg.errorCode)
                if (msg.errorMessage.isNotEmpty()) put("errorMessage", msg.errorMessage)
            }
            put("payload", msg.payload)
        }
        return obj.toString() + "\n"
    }

    fun tryDecodeNdjsonLine(line: String): BridgeMessage? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            val v = obj.optInt("v", 0)
            if (v != PROTOCOL_VERSION) return null
            val domain = BridgeDomain.fromWire(obj.optString("domain", "")) ?: return null
            val type = BridgeMessageType.fromWire(obj.optString("type", "")) ?: return null
            val op = obj.optString("op", "")
            if (op.isEmpty()) return null
            val status = BridgeStatus.fromWire(obj.optString("status", "ok")) ?: BridgeStatus.Ok
            val payload = obj.optJSONObject("payload") ?: JSONObject()

            BridgeMessage(
                v = v,
                domain = domain,
                type = type,
                id = obj.optString("id", ""),
                op = op,
                status = status,
                errorCode = obj.optString("errorCode", ""),
                errorMessage = obj.optString("errorMessage", ""),
                payload = payload
            )
        }.getOrNull()
    }
}

interface IBridgeTransport {
    fun open(): Boolean
    fun close()
    fun isConnected(): Boolean
    fun send(message: BridgeMessage): Boolean
    fun setMessageHandler(handler: ((BridgeMessage) -> Unit)?)
    fun setStateHandler(handler: ((Boolean, String) -> Unit)?)
}
