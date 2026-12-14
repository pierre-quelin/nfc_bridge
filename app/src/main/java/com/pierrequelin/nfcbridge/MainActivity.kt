package com.pierrequelin.nfcbridge

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.pierrequelin.nfcbridge.bridge.IBridgeTransport
import com.pierrequelin.nfcbridge.bridge.IIsoDepSession
import com.pierrequelin.nfcbridge.bridge.LanTlsTransport
import com.pierrequelin.nfcbridge.bridge.NfcBridgeDispatcher
import com.pierrequelin.nfcbridge.bridge.UsbAoaTransport
import org.json.JSONObject
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity(), NfcAdapter.ReaderCallback {

    enum class TransportMode(val label: String) {
        LAN_TLS("LAN TLS (NDJSON v1)"),
        USB_AOA("USB AOA 2.0 (sans root)"),
        MQTT_LEGACY("MQTT TLS (Legacy)")
    }

    private var nfcAdapter: NfcAdapter? = null
    private lateinit var mqttBridge: MqttBridgeClient

    private var activeBridgeTransport: IBridgeTransport? = null
    private var dispatcher: NfcBridgeDispatcher? = null

    @Volatile
    private var activeIsoDep: IsoDep? = null
    private var activeUidHex: String = ""

    private lateinit var statusBanner: TextView
    private lateinit var lanIdentityLabel: TextView
    private lateinit var modeSpinner: Spinner
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var topicInput: EditText
    private lateinit var certStatusLabel: TextView
    private lateinit var logView: TextView

    private val recentLogs = ArrayDeque<String>()
    private val prefs by lazy { getSharedPreferences("nfc_bridge_prefs", Context.MODE_PRIVATE) }

    private val importCertLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importCertificateFromUri(uri)
        }
    }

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
            onCommand = ::handleMqttCommand
        )

        if (nfcAdapter == null) {
            updateBanner("Matériel NFC non disponible", "#B00020")
        } else {
            reconnect()
        }
        handleUsbIntentIfPresent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUsbIntentIfPresent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopBridgeTransport()
    }

    private fun handleUsbIntentIfPresent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_ACCESSORY_ATTACHED) {
            val usbTransport = activeBridgeTransport as? UsbAoaTransport
            if (usbTransport != null) {
                usbTransport.onAccessoryAttachedIntent(intent)
            } else {
                prefs.edit().putString("mode", TransportMode.USB_AOA.name).apply()
                modeSpinner.setSelection(TransportMode.USB_AOA.ordinal)
                reconnect()
            }
        }
    }

    private fun currentMode(): TransportMode {
        val raw = prefs.getString("mode", TransportMode.LAN_TLS.name)
        return runCatching { TransportMode.valueOf(raw!!) }.getOrDefault(TransportMode.LAN_TLS)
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

        lanIdentityLabel = TextView(this).apply {
            text = ""
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#263238"))
            setBackgroundColor(Color.parseColor("#ECEFF1"))
            setPadding(20, 14, 20, 14)
            visibility = View.GONE
        }
        root.addView(lanIdentityLabel)

        root.addView(TextView(this).apply {
            text = "Mode de transport"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#37474F"))
            setPadding(0, 24, 0, 4)
        })

        modeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                TransportMode.entries.map { it.label }
            )
            setSelection(currentMode().ordinal)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    val chosen = TransportMode.entries[position]
                    if (chosen != currentMode()) {
                        prefs.edit().putString("mode", chosen.name).apply()
                        reconnect()
                    }
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(modeSpinner)

        hostInput = addLabeledInput(
            parent = root,
            labelText = "Hôte (MQTT) / Service mDNS (LAN)",
            hintText = "ex: 192.168.1.50",
            defaultVal = prefs.getString("host", "192.168.1.50")!!
        )

        portInput = addLabeledInput(
            parent = root,
            labelText = "Port (9443 LAN / 8883 MQTT)",
            hintText = "ex: 9443",
            defaultVal = prefs.getInt("port", 9443).toString(),
            type = InputType.TYPE_CLASS_NUMBER
        )

        topicInput = addLabeledInput(
            parent = root,
            labelText = "Path (Topic de base MQTT)",
            hintText = "ex: foundation/nfc/tag",
            defaultVal = prefs.getString("topic", "foundation/nfc/tag")!!
        )

        certStatusLabel = TextView(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 24, 0, 8)
        }
        updateCertLabel()
        root.addView(certStatusLabel)

        val certButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        certButtonsRow.addView(Button(this).apply {
            text = "Importer ca.crt"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                importCertLauncher.launch(arrayOf("*/*"))
            }
        })

        certButtonsRow.addView(Button(this).apply {
            text = "Effacer"
            setOnClickListener {
                prefs.edit().remove("custom_ca_pem").apply()
                updateCertLabel()
                appendLog("Certificat importé supprimé")
                reconnect()
            }
        })

        root.addView(certButtonsRow)

        root.addView(Button(this).apply {
            text = "Enregistrer & Connecter"
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 16
            }
            layoutParams = params
            setOnClickListener {
                prefs.edit()
                    .putString("host", hostInput.text.toString().trim())
                    .putInt("port", portInput.text.toString().toIntOrNull() ?: 9443)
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

    private fun addLabeledInput(
        parent: LinearLayout,
        labelText: String,
        hintText: String,
        defaultVal: String,
        type: Int = InputType.TYPE_CLASS_TEXT
    ): EditText {
        val label = TextView(this).apply {
            text = labelText
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#37474F"))
            setPadding(0, 24, 0, 4)
        }
        parent.addView(label)

        val editText = EditText(this).apply {
            hint = hintText
            setText(defaultVal)
            inputType = type
            setSingleLine(true)
        }
        parent.addView(editText)
        return editText
    }

    private fun importCertificateFromUri(uri: Uri) {
        runCatching {
            val pemContent = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                ?: throw IllegalArgumentException("Impossible de lire le fichier")

            CertificateFactory.getInstance("X.509").generateCertificate(pemContent.byteInputStream())

            prefs.edit().putString("custom_ca_pem", pemContent).apply()
            updateCertLabel()
            appendLog("Certificat CA importé avec succès")
            reconnect()
        }.onFailure { e ->
            appendLog("Erreur import certificat : ${e.message}")
            updateBanner("Certificat invalide", "#B00020")
        }
    }

    private fun updateCertLabel() {
        val hasCustom = !prefs.getString("custom_ca_pem", null).isNullOrBlank()
        certStatusLabel.text = if (hasCustom) {
            "Certificat TLS : Importé (actif)"
        } else {
            "Certificat TLS : Aucun (TOFU / permissif)"
        }
    }

    private fun stopBridgeTransport() {
        dispatcher?.shutdown()
        dispatcher = null
        activeBridgeTransport?.close()
        activeBridgeTransport = null
    }

    private fun reconnect() {
        stopBridgeTransport()
        val mode = currentMode()
        val port = portInput.text.toString().toIntOrNull() ?: 9443

        when (mode) {
            TransportMode.LAN_TLS -> {
                val lan = LanTlsTransport(
                    context = this,
                    port = port,
                    onIdentityReady = { ip, pairingCode, fingerprint ->
                        runOnUiThread {
                            lanIdentityLabel.visibility = View.VISIBLE
                            lanIdentityLabel.text =
                                "IP LAN : $ip:$port\n" +
                                "Code appairage : $pairingCode\n" +
                                "SHA-256 : $fingerprint"
                        }
                        appendLog("Empreinte TLS : $fingerprint")
                    },
                    onLog = ::appendLog
                )
                startBridgeTransport(lan)
            }
            TransportMode.USB_AOA -> {
                lanIdentityLabel.visibility = View.GONE
                val usb = UsbAoaTransport(
                    context = this,
                    onLog = ::appendLog
                )
                startBridgeTransport(usb)
            }
            TransportMode.MQTT_LEGACY -> {
                lanIdentityLabel.visibility = View.GONE
                mqttBridge.connect(
                    host = hostInput.text.toString().trim(),
                    port = port,
                    baseTopic = topicInput.text.toString().trim()
                )
            }
        }
    }

    private fun startBridgeTransport(transport: IBridgeTransport) {
        activeBridgeTransport = transport
        transport.setStateHandler { connected, label ->
            updateBanner(label, if (connected) "#2E7D32" else "#F57C00")
        }
        dispatcher = NfcBridgeDispatcher(
            transport = transport,
            onFeedback = { colorHex, statusText, vibrateMs ->
                if (statusText != null || colorHex != null) {
                    updateBanner(
                        statusText ?: statusBanner.text.toString(),
                        colorHex ?: "#455A64"
                    )
                }
                if (vibrateMs != null) {
                    vibrate(vibrateMs)
                }
            },
            onLog = ::appendLog
        )
        transport.open()
    }

    private fun handleMqttCommand(cmd: String, json: JSONObject) {
        when (cmd) {
            "apdu" -> {
                val requestId = json.optString("id", "")
                val capduHex = json.optString("apdu", "").replace(" ", "")
                val isoDep = activeIsoDep

                if (isoDep == null || !isoDep.isConnected) {
                    mqttBridge.publishApduResponse(requestId, null, "NO_CARD_PRESENT")
                    appendLog("APDU échoué : aucune carte")
                    return
                }

                try {
                    val capduBytes = capduHex.hexToByteArray()
                    val rapduBytes = isoDep.transceive(capduBytes)
                    val rapduHex = rapduBytes.toHexString()
                    mqttBridge.publishApduResponse(requestId, rapduHex)
                    appendLog("APDU >> $capduHex\nAPDU << $rapduHex")
                } catch (e: Exception) {
                    mqttBridge.publishApduResponse(requestId, null, e.message ?: "TRANSCEIVE_ERROR")
                    appendLog("Erreur APDU : ${e.message}")
                    closeActiveCard()
                }
            }
            "apdu_batch" -> {
                val requestId = json.optString("id", "")
                val apdusArray = json.optJSONArray("apdus")
                val stopOnError = json.optBoolean("stopOnError", true)
                val isoDep = activeIsoDep

                if (isoDep == null || !isoDep.isConnected) {
                    mqttBridge.publishApduBatchResponse(requestId, emptyList(), "NO_CARD_PRESENT")
                    appendLog("BATCH échoué : aucune carte")
                    return
                }

                if (apdusArray == null || apdusArray.length() == 0) {
                    mqttBridge.publishApduBatchResponse(requestId, emptyList(), "EMPTY_BATCH")
                    return
                }

                val responses = mutableListOf<String>()
                var batchError: String? = null

                for (i in 0 until apdusArray.length()) {
                    val capduHex = apdusArray.optString(i, "").replace(" ", "")
                    try {
                        val rapduBytes = isoDep.transceive(capduHex.hexToByteArray())
                        val rapduHex = rapduBytes.toHexString()
                        responses.add(rapduHex)

                        if (stopOnError && !rapduHex.endsWith("9000")) {
                            batchError = "SW_ERROR_AT_INDEX_$i"
                            break
                        }
                    } catch (e: Exception) {
                        batchError = e.message ?: "TRANSCEIVE_ERROR_AT_INDEX_$i"
                        closeActiveCard()
                        break
                    }
                }

                mqttBridge.publishApduBatchResponse(requestId, responses, batchError)
                appendLog("BATCH (${responses.size}/${apdusArray.length()}) -> ${batchError ?: "OK"}")
            }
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
            NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS
        val extras = Bundle().apply {
            putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 1500)
        }
        nfcAdapter?.enableReaderMode(this, this, flags, extras)
    }

    override fun onPause() {
        super.onPause()
        closeActiveCard()
        nfcAdapter?.disableReaderMode(this)
    }

    override fun onTagDiscovered(tag: Tag) {
        closeActiveCard()

        val uidHex = tag.id.toHexString()
        val techs = tag.techList.map { it.substringAfterLast('.') }
        val isoDep = IsoDep.get(tag)

        if (isoDep == null) {
            appendLog("Tag non ISO-DEP ignoré ($uidHex)")
            return
        }

        try {
            isoDep.connect()
            isoDep.timeout = 2000
            activeIsoDep = isoDep
            activeUidHex = uidHex

            val atrBytes = isoDep.historicalBytes ?: isoDep.hiLayerResponse ?: ByteArray(0)
            val atrHex = atrBytes.toHexString()

            vibrate(50L)

            val bridgeDispatcher = dispatcher
            if (bridgeDispatcher != null) {
                val techWire = if (techs.any { it.contains("NfcB", ignoreCase = true) }) {
                    "iso14443b"
                } else {
                    "iso14443a"
                }
                bridgeDispatcher.attachCard(
                    uidHex = uidHex,
                    techWire = techWire,
                    atsHex = atrHex,
                    session = object : IIsoDepSession {
                        override val isConnected: Boolean get() = isoDep.isConnected
                        override fun transceive(apdu: ByteArray): ByteArray = isoDep.transceive(apdu)
                        override fun close() = isoDep.close()
                    }
                )
            } else {
                mqttBridge.publishCardPresent(uidHex, atrHex, techs)
            }

            while (isoDep.isConnected) {
                Thread.sleep(250)
            }
        } catch (e: Exception) {
            appendLog("Fin session carte ($uidHex)")
        } finally {
            closeActiveCard()
        }
    }

    private fun closeActiveCard() {
        val bridgeDispatcher = dispatcher
        if (bridgeDispatcher != null) {
            bridgeDispatcher.detachCard()
            activeIsoDep = null
            activeUidHex = ""
            return
        }
        val current = activeIsoDep
        if (current != null) {
            runCatching { current.close() }
            activeIsoDep = null
            if (activeUidHex.isNotEmpty()) {
                mqttBridge.publishCardRemoved(activeUidHex)
                activeUidHex = ""
            }
        }
    }

    private fun ByteArray.toHexString(): String = joinToString("") { "%02X".format(it) }

    private fun String.hexToByteArray(): ByteArray {
        check(length % 2 == 0) { "Chaîne hexadécimale invalide" }
        return chunked(2).map { it.toInt(16).toByte() }.toByteArray()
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
            if (recentLogs.size > 10) recentLogs.removeLast()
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
