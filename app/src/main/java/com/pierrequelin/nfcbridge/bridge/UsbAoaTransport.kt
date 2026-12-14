package com.pierrequelin.nfcbridge.bridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * USB Android Open Accessory (AOA 2.0) transport framing NDJSON v1 lines
 * over the accessory bulk ParcelFileDescriptor (no root required).
 */
class UsbAoaTransport(
    private val context: Context,
    private val onLog: (String) -> Unit
) : IBridgeTransport {

    private val running = AtomicBoolean(false)
    private val connected = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor()
    private val writeLock = Any()

    @Volatile
    private var fileDescriptor: ParcelFileDescriptor? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var messageHandler: ((BridgeMessage) -> Unit)? = null

    @Volatile
    private var stateHandler: ((Boolean, String) -> Unit)? = null

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val accessory = getAccessoryExtra(intent)
                    if (granted && accessory != null) {
                        openAccessory(accessory)
                    } else {
                        onLog("Permission USB AOA refusée")
                        stateHandler?.invoke(false, "Permission USB refusée")
                    }
                }
                UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                    onLog("USB AOA débranché")
                    closeStreams()
                    stateHandler?.invoke(false, "USB AOA débranché")
                }
            }
        }
    }

    override fun open(): Boolean {
        if (running.getAndSet(true)) return true
        registerReceiver()

        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (usbManager == null) {
            onLog("UsbManager indisponible")
            return false
        }

        val accessory = usbManager.accessoryList?.firstOrNull()
        if (accessory == null) {
            stateHandler?.invoke(false, "En attente USB AOA...")
            onLog("Aucun accessoire USB AOA détecté")
            return true
        }

        if (usbManager.hasPermission(accessory)) {
            return openAccessory(accessory)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(accessory, pi)
            stateHandler?.invoke(false, "Demande permission USB AOA...")
            return true
        }
    }

    fun onAccessoryAttachedIntent(intent: Intent): Boolean {
        val accessory = getAccessoryExtra(intent) ?: return false
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return if (usbManager.hasPermission(accessory)) {
            openAccessory(accessory)
        } else {
            false
        }
    }

    override fun close() {
        running.set(false)
        closeStreams()
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(usbReceiver) }
            receiverRegistered = false
        }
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
                onLog("USB AOA send error: ${it.message}")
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

    private fun openAccessory(accessory: UsbAccessory): Boolean {
        closeStreams()
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val pfd = usbManager.openAccessory(accessory) ?: run {
            onLog("Échec openAccessory(${accessory.model})")
            stateHandler?.invoke(false, "Échec ouverture USB AOA")
            return false
        }

        fileDescriptor = pfd
        writer = BufferedWriter(
            OutputStreamWriter(FileOutputStream(pfd.fileDescriptor), StandardCharsets.UTF_8)
        )
        connected.set(true)
        onLog("USB AOA connecté : ${accessory.manufacturer} / ${accessory.model}")
        stateHandler?.invoke(true, "Connecté USB AOA (${accessory.model})")

        executor.execute { readLoop(pfd) }
        return true
    }

    private fun readLoop(pfd: ParcelFileDescriptor) {
        try {
            val reader = BufferedReader(
                InputStreamReader(FileInputStream(pfd.fileDescriptor), StandardCharsets.UTF_8)
            )
            while (running.get() && connected.get()) {
                val line = reader.readLine() ?: break
                val msg = BridgeCodec.tryDecodeNdjsonLine(line)
                if (msg != null) {
                    messageHandler?.invoke(msg)
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                onLog("USB AOA readLoop fin: ${e.message}")
            }
        } finally {
            closeStreams()
            stateHandler?.invoke(false, "USB AOA déconnecté")
        }
    }

    private fun closeStreams() {
        connected.set(false)
        writer = null
        runCatching { fileDescriptor?.close() }
        fileDescriptor = null
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_ACCESSORY_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
    }

    @Suppress("DEPRECATION")
    private fun getAccessoryExtra(intent: Intent): UsbAccessory? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY, UsbAccessory::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_ACCESSORY)
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.pierrequelin.nfcbridge.USB_PERMISSION"
    }
}
