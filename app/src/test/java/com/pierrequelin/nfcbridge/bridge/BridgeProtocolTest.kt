package com.pierrequelin.nfcbridge.bridge

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BridgeProtocolTest {

    private class FakeTransport : IBridgeTransport {
        val sent = CopyOnWriteArrayList<BridgeMessage>()
        private var handler: ((BridgeMessage) -> Unit)? = null
        private var connected = true

        override fun open(): Boolean {
            connected = true
            return true
        }

        override fun close() {
            connected = false
        }

        override fun isConnected(): Boolean = connected

        override fun send(message: BridgeMessage): Boolean {
            sent.add(message)
            return true
        }

        override fun setMessageHandler(handler: ((BridgeMessage) -> Unit)?) {
            this.handler = handler
        }

        override fun setStateHandler(handler: ((Boolean, String) -> Unit)?) {}

        fun inject(msg: BridgeMessage) {
            handler?.invoke(msg)
        }
    }

    @Test
    fun ndjson_roundtrip_and_validation() {
        val req = BridgeMessage(
            v = 1,
            domain = BridgeDomain.Hal,
            type = BridgeMessageType.Req,
            id = "req-42",
            op = "exchange",
            payload = JSONObject().apply {
                put("antenna", 0)
                put("apduHex", "00a4040000")
            }
        )
        val line = BridgeCodec.encodeNdjsonLine(req)
        assertTrue(line.endsWith("\n"))

        val decoded = BridgeCodec.tryDecodeNdjsonLine(line)
        assertNotNull(decoded)
        assertEquals(BridgeDomain.Hal, decoded!!.domain)
        assertEquals(BridgeMessageType.Req, decoded.type)
        assertEquals("req-42", decoded.id)
        assertEquals("exchange", decoded.op)
        assertEquals("00a4040000", decoded.payload.getString("apduHex"))

        assertNull(BridgeCodec.tryDecodeNdjsonLine("{\"v\":2,\"domain\":\"hal\",\"type\":\"req\",\"op\":\"open\"}"))
        assertNull(BridgeCodec.tryDecodeNdjsonLine("not json"))
    }

    @Test
    fun dispatcher_handles_polling_exchange_feedback_and_events() {
        val transport = FakeTransport()
        val feedbackCalls = mutableListOf<String>()
        val dispatcher = NfcBridgeDispatcher(
            transport = transport,
            onFeedback = { color, status, vibrate ->
                feedbackCalls.add("${color ?: ""}|${status ?: ""}|${vibrate ?: ""}")
            },
            onLog = {}
        )

        val fakeIso = object : IIsoDepSession {
            override var isConnected: Boolean = true
            override fun transceive(apdu: ByteArray): ByteArray {
                assertArrayEquals(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x00), apdu)
                return byteArrayOf(0x6F, 0x02, 0x90.toByte(), 0x00)
            }
            override fun close() {
                isConnected = false
            }
        }

        dispatcher.attachCard("04A1B2C3", "iso14443a", "057880", fakeIso)
        assertEquals(1, transport.sent.size)
        assertEquals("cardPresent", transport.sent[0].op)

        transport.inject(
            BridgeMessage(
                domain = BridgeDomain.Hal,
                type = BridgeMessageType.Req,
                id = "1",
                op = "startPolling"
            )
        )
        assertEquals("startPolling", transport.sent[1].op)
        assertEquals(BridgeStatus.Ok, transport.sent[1].status)

        val latch = CountDownLatch(1)
        val apduTransport = object : IBridgeTransport by transport {
            override fun send(message: BridgeMessage): Boolean {
                val ok = transport.send(message)
                if (message.op == "exchange") latch.countDown()
                return ok
            }
        }
        val d2 = NfcBridgeDispatcher(apduTransport, { _, _, _ -> }, {})
        d2.attachCard("04A1B2C3", "iso14443a", "", fakeIso)
        apduTransport.let {
            val req = BridgeMessage(
                domain = BridgeDomain.Hal,
                type = BridgeMessageType.Req,
                id = "2",
                op = "exchange",
                payload = JSONObject().put("apduHex", "00a4040000")
            )
            // Invoke via transport's registered handler
            transport.inject(req)
        }
        assertTrue(latch.await(2, TimeUnit.SECONDS))
        val exRsp = transport.sent.last { it.op == "exchange" }
        assertEquals(BridgeStatus.Ok, exRsp.status)
        assertEquals("6f029000", exRsp.payload.getString("apduHex"))

        d2.detachCard()
        assertEquals("cardAbsent", transport.sent.last().op)

        dispatcher.shutdown()
        d2.shutdown()
    }
}
