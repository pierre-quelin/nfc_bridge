package com.pierrequelin.nfcbridge

import android.content.Context
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.MqttClientSslConfig
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.TrustManagerFactory

class MqttBridgeClient(
    private val context: Context,
    private val clientId: String,
    private val onStatus: (message: String, colorHex: String) -> Unit,
    private val onLog: (entry: String) -> Unit,
    private val onCommand: (cmd: String, json: JSONObject) -> Unit
) {
    private var client: Mqtt3AsyncClient? = null
    private var currentBaseTopic: String = "foundation/nfc/tag"

    fun connect(host: String, port: Int, baseTopic: String) {
        disconnect()
        currentBaseTopic = baseTopic
        onStatus("Connexion TLS à $host:$port...", "#F57C00")

        try {
            val cf = CertificateFactory.getInstance("X.509")
            val caCert = context.resources.openRawResource(R.raw.ca).use { cf.generateCertificate(it) }
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("ca", caCert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }

            val sslConfig = MqttClientSslConfig.builder()
                .trustManagerFactory(tmf)
                .hostnameVerifier { _, _ -> true }
                .build()

            client = MqttClient.builder()
                .useMqttVersion3()
                .identifier(clientId)
                .serverHost(host)
                .serverPort(port)
                .sslConfig(sslConfig)
                .automaticReconnectWithDefaultConfig()
                .buildAsync()

            client?.connect()?.whenComplete { _, err ->
                if (err == null) {
                    onStatus("Connecté TLS ($host:$port) — Prêt NFC", "#2E7D32")
                    onLog("TLS connecté à $host:$port")
                    subscribeCommands("$baseTopic/cmd")
                } else {
                    onStatus("Erreur TLS : ${err.message}", "#C62828")
                    onLog("Erreur TLS : ${err.message}")
                }
            }
        } catch (e: Exception) {
            onStatus("Erreur Certificat : ${e.message}", "#C62828")
        }
    }

    fun disconnect() {
        client?.disconnect()
    }

    fun publishTag(uidHex: String, techs: List<String>) {
        val payload = JSONObject().apply {
            put("uid", uidHex)
            put("techs", techs)
            put("timestamp", System.currentTimeMillis())
        }.toString()

        publish(currentBaseTopic, payload) { ok, err ->
            if (ok) {
                onStatus("Tag envoyé : $uidHex", "#1565C0")
                onLog("TAG -> $uidHex ($techs)")
            } else {
                onStatus("Échec envoi MQTT", "#C62828")
                onLog("ERR -> $uidHex : $err")
            }
        }
    }

    fun publishPong() {
        val pong = JSONObject().apply {
            put("status", "pong")
            put("device", clientId)
            put("timestamp", System.currentTimeMillis())
        }.toString()
        publish("$currentBaseTopic/status", pong)
    }

    private fun publish(topic: String, payload: String, callback: ((Boolean, String?) -> Unit)? = null) {
        client?.publishWith()
            ?.topic(topic)
            ?.payload(payload.toByteArray(StandardCharsets.UTF_8))
            ?.send()
            ?.whenComplete { _, err -> callback?.invoke(err == null, err?.message) }
    }

    private fun subscribeCommands(cmdTopic: String) {
        client?.subscribeWith()
            ?.topicFilter(cmdTopic)
            ?.qos(MqttQos.AT_LEAST_ONCE)
            ?.callback { msg ->
                val raw = String(msg.payloadAsBytes, StandardCharsets.UTF_8)
                try {
                    val json = JSONObject(raw)
                    onCommand(json.optString("cmd"), json)
                } catch (_: Exception) {
                    onLog("CMD invalide : $raw")
                }
            }
            ?.send()
            ?.whenComplete { _, err ->
                onLog(if (err == null) "Écoute : $cmdTopic" else "Err souscription : ${err.message}")
            }
    }
}
package com.pierrequelin.nfcbridge

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), NfcAdapter.ReaderCallback {

    private var nfcAdapter: NfcAdapter? = null
    private lateinit var mqttBridge: MqttBridgeClient

    private lateinit var statusBanner: TextView
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var topicInput: EditText
    private lateinit var logView: TextView

    private val recentLogs = ArrayDeque<String>()
    private val prefs by lazy { getSharedPreferences("nfc_bridge_prefs", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        buildUi()
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        mqttBridge = MqttBridgeClient(
            context = this,
            clientId = "android-a10-nfc",
            onStatus = ::updateBanner,
            onLog = ::appendLog,
            onCommand = ::handleCommand
        )

        if (nfcAdapter == null) {
            updateBanner("Matériel NFC non disponible", "#B00020")
        } else {
            reconnect()
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 36)
        }

        statusBanner = TextView(this).apply {
            text = "Initialisation..."
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 32, 24, 32)
            setBackgroundColor(Color.parseColor("#455A64"))
        }
        root.addView(statusBanner)

        hostInput = createInput("IP / Hôte Broker", prefs.getString("host", "192.168.1.50")!!)
        portInput = createInput("Port TLS", prefs.getInt("port", 8883).toString(), InputType.TYPE_CLASS_NUMBER)
        topicInput = createInput("Topic de base MQTT", prefs.getString("topic", "foundation/nfc/tag")!!)
        root.addView(hostInput)
        root.addView(portInput)
        root.addView(topicInput)

        root.addView(Button(this).apply {
            text = "Enregistrer & Connecter (TLS)"
            setOnClickListener {
                prefs.edit()
                    .putString("host", hostInput.text.toString().trim())
                    .putInt("port", portInput.text.toString().toIntOrNull() ?: 8883)
                    .putString("topic", topicInput.text.toString().trim())
                    .apply()
                reconnect()
            }
        })

        root.addView(TextView(this).apply {
            text = "\nActivité récente :"
            setTypeface(null, Typeface.BOLD)
            textSize = 15f
        })

        logView = TextView(this).apply {
            text = "En attente..."
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(0, 16, 0, 0)
        }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun createInput(hintText: String, defaultVal: String, type: Int = InputType.TYPE_CLASS_TEXT) =
        EditText(this).apply {
            hint = hintText
            setText(defaultVal)
            inputType = type
            setSingleLine(true)
        }

    private fun reconnect() {
        mqttBridge.connect(
            host = hostInput.text.toString().trim(),
            port = portInput.text.toString().toIntOrNull() ?: 8883,
            baseTopic = topicInput.text.toString().trim()
        )
    }

    private fun handleCommand(cmd: String, json: JSONObject) {
        when (cmd) {
            "vibrate" -> {
                val ms = json.optLong("ms", 200L).coerceIn(20L, 2000L)
                vibrate(ms)
                appendLog("CMD -> vibrate (${ms}ms)")
            }
            "banner" -> {
                val text = json.optString("text", "Message reçu")
                updateBanner(text, json.optString("color", "#1565C0"))
                appendLog("CMD -> banner: $text")
            }
            "ping" -> {
                mqttBridge.publishPong()
                appendLog("CMD -> ping (pong)")
            }
            else -> appendLog("CMD inconnue : $cmd")
        }
    }

    override fun onResume() {
        super.onResume()
        val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V
        nfcAdapter?.enableReaderMode(this, this, flags, null)
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableReaderMode(this)
    }

    override fun onTagDiscovered(tag: Tag) {
        vibrate(60L)
        val uidHex = tag.id.joinToString("") { "%02X".format(it) }
        val techs = tag.techList.map { it.substringAfterLast('.') }
        mqttBridge.publishTag(uidHex, techs)
    }

    private fun updateBanner(message: String, hexColor: String) {
        runOnUiThread {
            statusBanner.text = message
            runCatching { statusBanner.setBackgroundColor(Color.parseColor(hexColor)) }
                .onFailure { statusBanner.setBackgroundColor(Color.parseColor("#455A64")) }
        }
    }

    private fun appendLog(entry: String) {
        runOnUiThread {
            val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            recentLogs.addFirst("[$time] $entry")
            if (recentLogs.size > 8) recentLogs.removeLast()
            logView.text = recentLogs.joinToString("\n")
        }
    }

    private fun vibrate(durationMs: Long) {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
