package com.pierrequelin.nfcbridge

import android.content.Context
import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt3.Mqtt3AsyncClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class MqttBridgeClient(
    private val context: Context,
    private val clientId: String,
    private val onStatus: (String, String) -> Unit,
    private val onLog: (String) -> Unit,
    private val onCommand: (String, JSONObject) -> Unit,
) {
    private var client: Mqtt3AsyncClient? = null
    private var currentBaseTopic: String = "foundation/nfc/tag"

    fun connect(
        host: String,
        port: Int,
        baseTopic: String,
    ) {
        currentBaseTopic = baseTopic.trimEnd('/')
        onStatus("Connexion TLS à $host:$port...", "#F57C00")
        onLog("Tentative de connexion à $host:$port")

        client?.disconnect()

        try {
            val builder =
                MqttClient
                    .builder()
                    .useMqttVersion3()
                    .identifier(clientId)
                    .serverHost(host)
                    .serverPort(port)
                    .automaticReconnectWithDefaultConfig()

            if (port != 1883) {
                val tmf = loadCustomCaOrFallback()
                builder
                    .sslConfig()
                    .trustManagerFactory(tmf)
                    .applySslConfig()
            }

            val mqttClient = builder.buildAsync()
            client = mqttClient

            mqttClient
                .connect()
                .whenComplete { _, throwable ->
                    if (throwable != null) {
                        val errorMsg = throwable.cause?.message ?: throwable.message ?: "Erreur inconnue"
                        onStatus("Échec connexion MQTT", "#B00020")
                        onLog("Erreur connexion : $errorMsg")
                    } else {
                        onStatus("Connecté ($host)", "#2E7D32")
                        onLog("Connecté au broker TLS")
                        subscribeToCommands()
                    }
                }
        } catch (e: Exception) {
            onStatus("Configuration invalide", "#B00020")
            onLog("Exception : ${e.message}")
        }
    }

    private fun subscribeToCommands() {
        val cmdTopic = "$currentBaseTopic/cmd"
        client
            ?.subscribeWith()
            ?.topicFilter(cmdTopic)
            ?.qos(MqttQos.AT_LEAST_ONCE)
            ?.callback { publish ->
                val payload = String(publish.payloadAsBytes, StandardCharsets.UTF_8)
                runCatching {
                    val json = JSONObject(payload)
                    val cmd = json.optString("cmd", "")
                    if (cmd.isNotEmpty()) {
                        onCommand(cmd, json)
                    } else {
                        onLog("Payload JSON sans clé 'cmd'")
                    }
                }.onFailure {
                    onLog("Erreur parsing commande : $payload")
                }
            }?.send()
            ?.whenComplete { _, throwable ->
                if (throwable != null) {
                    onLog("Échec abonnement $cmdTopic")
                } else {
                    onLog("Abonné à $cmdTopic")
                }
            }
    }

    fun publishCardPresent(
        uidHex: String,
        atrHex: String,
        techs: List<String>,
    ) {
        val json =
            JSONObject().apply {
                put("event", "card_present")
                put("uid", uidHex)
                put("atr", atrHex)
                put("techs", JSONArray(techs))
                put("timestamp", System.currentTimeMillis())
            }
        publishJson(currentBaseTopic, json)
        onLog("Carte détectée : $uidHex (ATR: $atrHex)")
    }

    fun publishCardRemoved(uidHex: String) {
        val json =
            JSONObject().apply {
                put("event", "card_removed")
                put("uid", uidHex)
                put("timestamp", System.currentTimeMillis())
            }
        publishJson(currentBaseTopic, json)
        onLog("Carte retirée : $uidHex")
    }

    fun publishApduResponse(
        requestId: String,
        responseHex: String?,
        error: String? = null,
    ) {
        val json =
            JSONObject().apply {
                put("id", requestId)
                if (responseHex != null) put("rapdu", responseHex)
                if (error != null) put("error", error)
                put("timestamp", System.currentTimeMillis())
            }
        publishJson("$currentBaseTopic/apdu", json)
    }

    fun publishApduBatchResponse(
        requestId: String,
        responsesHex: List<String>,
        error: String? = null,
    ) {
        val json =
            JSONObject().apply {
                put("id", requestId)
                put("rapdus", JSONArray(responsesHex))
                if (error != null) put("error", error)
                put("timestamp", System.currentTimeMillis())
            }
        publishJson("$currentBaseTopic/apdu", json)
    }

    fun publishPong() {
        val json =
            JSONObject().apply {
                put("status", "pong")
                put("clientId", clientId)
                put("timestamp", System.currentTimeMillis())
            }
        publishJson("$currentBaseTopic/status", json)
    }

    private fun publishJson(
        topic: String,
        json: JSONObject,
    ) {
        val activeClient = client
        if (activeClient == null || !activeClient.state.isConnected) {
            onLog("Envoi annulé (non connecté)")
            return
        }

        activeClient
            .publishWith()
            .topic(topic)
            .qos(MqttQos.AT_LEAST_ONCE)
            .payload(json.toString().toByteArray(StandardCharsets.UTF_8))
            .send()
            .whenComplete { _, throwable ->
                if (throwable != null) {
                    onLog("Échec envoi sur $topic")
                }
            }
    }

    private fun loadCustomCaOrFallback(): TrustManagerFactory {
        val prefs = context.getSharedPreferences("nfc_bridge_prefs", Context.MODE_PRIVATE)
        val importedCaPem = prefs.getString("custom_ca_pem", null)

        // 1. Priorité au certificat importé depuis le téléphone
        if (!importedCaPem.isNullOrBlank()) {
            return runCatching {
                onLog("Chargement du certificat importé")
                buildTrustManagerFactoryFromStream(importedCaPem.byteInputStream())
            }.getOrElse { e ->
                onLog("Certificat importé invalide (${e.message}), repli...")
                createPermissiveTrustManagerFactory()
            }
        }

        // 2. Sinon, vérification de res/raw/ca.crt
        val caStream: InputStream = context.resources.openRawResource(R.raw.ca)
        return caStream.use { stream ->
            if (stream.available() > 0) {
                onLog("Chargement du certificat res/raw/ca.crt")
                buildTrustManagerFactoryFromStream(stream)
            } else {
                onLog("Aucun certificat CA : mode TLS permissif actif")
                createPermissiveTrustManagerFactory()
            }
        }
    }

    private fun buildTrustManagerFactoryFromStream(stream: InputStream): TrustManagerFactory {
        val cf = CertificateFactory.getInstance("X.509")
        val caCert = cf.generateCertificate(stream)
        val keyStore =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("ca", caCert)
            }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore)
        }
    }

    private fun createPermissiveTrustManagerFactory(): TrustManagerFactory {
        val trustAllCerts =
            arrayOf<TrustManager>(
                object : X509TrustManager {
                    override fun checkClientTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) {}

                    override fun checkServerTrusted(
                        chain: Array<out X509Certificate>?,
                        authType: String?,
                    ) {}

                    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                },
            )

        return object : TrustManagerFactory(
            object : javax.net.ssl.TrustManagerFactorySpi() {
                override fun engineInit(ks: KeyStore?) {}

                override fun engineInit(spec: javax.net.ssl.ManagerFactoryParameters?) {}

                override fun engineGetTrustManagers(): Array<TrustManager> = trustAllCerts
            },
            java.security.Security.getProviders()[0],
            "TLS",
        ) {}
    }
}
