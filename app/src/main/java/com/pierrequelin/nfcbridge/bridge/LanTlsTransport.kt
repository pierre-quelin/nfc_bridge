package com.pierrequelin.nfcbridge.bridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * TCP + OS TLS transport (AndroidKeyStore + SSLContext) with SHA-256 fingerprint
 * pinning and NsdManager mDNS service advertisement (`_nfcbridge._tcp.`).
 */
class LanTlsTransport(
    private val context: Context,
    private val port: Int = 9443,
    private val serviceName: String = "TvmNfcBridge",
    private val pinnedFingerprint: String = "",
    private val allowTrustOnFirstUse: Boolean = true,
    private val usePlainTcpFallback: Boolean = false,
    private val onIdentityReady: ((ip: String, pairingCode: String, fingerprint: String) -> Unit)? = null,
    private val onLog: (String) -> Unit
) : IBridgeTransport {

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var clientSocket: Socket? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var messageHandler: ((BridgeMessage) -> Unit)? = null

    @Volatile
    private var stateHandler: ((Boolean, String) -> Unit)? = null

    private val writeLock = Any()
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    @Volatile
    var localSha256Fingerprint: String = ""
        private set

    @Volatile
    var localPairingCode: String = ""
        private set

    @Volatile
    var lastPeerFingerprint: String = ""
        private set

    override fun open(): Boolean {
        if (running.getAndSet(true)) return true
        executor.execute { acceptLoop() }
        registerNsdService()
        return true
    }

    override fun close() {
        running.set(false)
        connected.set(false)
        unregisterNsdService()
        runCatching { clientSocket?.close() }
        runCatching { serverSocket?.close() }
        clientSocket = null
        serverSocket = null
        writer = null
        stateHandler?.invoke(false, "LAN arrêté")
    }

    override fun isConnected(): Boolean = connected.get()

    override fun send(message: BridgeMessage): Boolean {
        val w = writer ?: return false
        val line = BridgeCodec.encodeNdjsonLine(message)
        return synchronized(writeLock) {
            runCatching {
                w.write(line)
                w.flush()
                true
            }.getOrElse {
                onLog("LAN send error: ${it.message}")
                false
            }
        }
    }

    override fun setMessageHandler(handler: ((BridgeMessage) -> Unit)?) {
        messageHandler = handler
    }

    override fun setStateHandler(handler: ((Boolean, String) -> Unit)?) {
        stateHandler = handler
    }

    private fun acceptLoop() {
        try {
            val ss = createServerSocket()
            serverSocket = ss
            val ip = getLocalIpAddress()
            onIdentityReady?.invoke(ip, localPairingCode, localSha256Fingerprint)
            onLog("LAN écoute sur $ip:$port (code $localPairingCode)")
            stateHandler?.invoke(false, "En attente PC sur $ip:$port...")

            while (running.get()) {
                val sock = ss.accept()
                handleClient(sock)
            }
        } catch (e: Exception) {
            if (running.get()) {
                onLog("LAN acceptLoop erreur: ${e.message}")
                stateHandler?.invoke(false, "Erreur LAN: ${e.message}")
            }
        }
    }

    private fun handleClient(sock: Socket) {
        clientSocket = sock
        connected.set(true)
        val remote = (sock.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress ?: "peer"
        onLog("Client LAN connecté : $remote")
        stateHandler?.invoke(true, "Connecté ($remote)")

        try {
            writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
            while (running.get()) {
                val line = reader.readLine() ?: break
                val msg = BridgeCodec.tryDecodeNdjsonLine(line)
                if (msg != null) {
                    messageHandler?.invoke(msg)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onLog("Client LAN déconnecté : ${e.message}")
            }
        } finally {
            connected.set(false)
            writer = null
            runCatching { sock.close() }
            clientSocket = null
            val ip = getLocalIpAddress()
            stateHandler?.invoke(false, "En attente PC sur $ip:$port...")
        }
    }

    private fun createServerSocket(): ServerSocket {
        if (usePlainTcpFallback) {
            return ServerSocket(port)
        }

        val keyStore = ensureOrCreateServerKeyStore()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, null)

        val cert = keyStore.getCertificate(KEY_ALIAS) as? X509Certificate
        if (cert != null) {
            localSha256Fingerprint = sha256Hex(cert.encoded)
            localPairingCode = shortPairingCode(localSha256Fingerprint)
        }

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val peerCert = chain?.firstOrNull() ?: return
                val fp = sha256Hex(peerCert.encoded)
                lastPeerFingerprint = fp
                if (pinnedFingerprint.isNotBlank() && !allowTrustOnFirstUse) {
                    val normPin = pinnedFingerprint.replace(":", "").lowercase()
                    if (fp != normPin) {
                        throw SecurityException("Peer SHA-256 mismatch: $fp")
                    }
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, arrayOf<TrustManager>(trustManager), SecureRandom())
        return sslContext.serverSocketFactory.createServerSocket(port)
    }

    private fun ensureOrCreateServerKeyStore(): KeyStore {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS)) {
            val now = System.currentTimeMillis()
            val notAfter = Date(now + 10L * 365L * 24L * 3600L * 1000L)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_SIGN or
                    KeyProperties.PURPOSE_VERIFY or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=$serviceName"))
                .setCertificateSerialNumber(BigInteger.valueOf(now))
                .setCertificateNotBefore(Date(now - 60_000L))
                .setCertificateNotAfter(notAfter)
                .build()

            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }
        return keyStore
    }

    private fun registerNsdService() {
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = mgr
            val info = NsdServiceInfo().apply {
                this.serviceName = this@LanTlsTransport.serviceName
                this.serviceType = "_nfcbridge._tcp."
                this.port = this@LanTlsTransport.port
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                    onLog("mDNS enregistré : ${nsdServiceInfo.serviceName}")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    onLog("mDNS échec ($errorCode)")
                }

                override fun onServiceUnregistered(arg0: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            registrationListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    private fun unregisterNsdService() {
        runCatching {
            val listener = registrationListener ?: return
            nsdManager?.unregisterService(listener)
        }
        registrationListener = null
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "tvm_nfc_bridge_tls"

        fun getLocalIpAddress(): String {
            return runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                for (iface in ifaces) {
                    if (!iface.isUp || iface.isLoopback) continue
                    for (addr in iface.inetAddresses) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            return addr.hostAddress ?: continue
                        }
                    }
                }
                "0.0.0.0"
            }.getOrDefault("0.0.0.0")
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun shortPairingCode(fingerprintHex: String): String {
            if (fingerprintHex.length < 6) return "000000"
            val value = fingerprintHex.take(6).toLongOrNull(16) ?: 0L
            return "%06d".format(value % 1_000_000L)
        }
    }
}
