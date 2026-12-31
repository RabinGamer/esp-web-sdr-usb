package com.espargos.espwebsdr

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns the Android USB-UART side of the bridge.
 *
 * Everything that touches the [UsbSerialPort] or [SerialInputOutputManager] runs on a single
 * background executor so that open, write, signal changes and close are serialized. Device
 * permission requests are asynchronous (system dialog + broadcast), so generation tokens are
 * used to discard results that belong to a session which has already been closed or replaced.
 */
class UsbSerialBridge(
    context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onSerialData(data: ByteArray)
        fun onSerialError(message: String)
    }

    data class OpenRequest(
        val baudRate: Int,
        val dataBits: Int,
        val stopBits: Int,
        val parity: String,
        val flowControl: String,
    ) {
        fun isSupported(): Boolean =
            baudRate > 0 &&
                dataBits == UsbSerialPort.DATABITS_8 &&
                stopBits == UsbSerialPort.STOPBITS_1 &&
                parity.equals("none", ignoreCase = true) &&
                flowControl.equals("none", ignoreCase = true)
    }

    data class PortInfo(
        val usbVendorId: Int,
        val usbProductId: Int,
    )

    data class OpenResult(
        val ok: Boolean,
        val info: PortInfo?,
        val error: String?,
    )

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val serialExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "UsbSerialBridge").apply { isDaemon = true }
    }

    // Guards the ordering of generation increments and serial executor submissions.
    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private val released = AtomicBoolean(false)

    @Volatile
    private var shuttingDown = false

    // Only touched on serialExecutor.
    private var activePort: UsbSerialPort? = null
    private var activeManager: SerialInputOutputManager? = null

    // Permission state is guarded by permissionLock.
    private val permissionLock = Any()
    private var pendingPermission: PendingPermission? = null
    private var permissionTokenCounter = 0L
    private var receiverRegistered = false

    private class PendingPermission(
        val token: Long,
        val generation: Long,
        val device: UsbDevice,
        val request: OpenRequest,
        val callback: (OpenResult) -> Unit,
    ) {
        var timeout: Runnable? = null
    }

    private val permissionIntent: PendingIntent by lazy {
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        PendingIntent.getBroadcast(appContext, 0, intent, flags)
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val received = intent ?: return
            if (received.action != ACTION_USB_PERMISSION) return
            val device = received.usbDeviceExtra() ?: return
            val granted = received.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            val pending = claimPendingPermission(deviceId = device.deviceId) ?: return
            if (generation.get() != pending.generation) return
            if (!granted) {
                pending.callback(
                    OpenResult(
                        false,
                        null,
                        "USB permission was denied. Allow the app to access the USB serial adapter and try again.",
                    ),
                )
                return
            }
            continueAfterPermission(pending, device)
        }
    }

    init {
        try {
            ContextCompat.registerReceiver(
                appContext,
                permissionReceiver,
                IntentFilter(ACTION_USB_PERMISSION),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not register USB permission receiver", e)
        }
    }

    /** Starts opening the first supported USB-UART adapter. The callback may run on any thread. */
    fun open(request: OpenRequest, callback: (OpenResult) -> Unit) {
        if (shuttingDown) {
            callback(OpenResult(false, null, "The USB bridge is shutting down."))
            return
        }
        var rejected = false
        synchronized(stateLock) {
            val gen = generation.incrementAndGet()
            cancelPendingPermission()
            try {
                serialExecutor.execute { openOnExecutor(gen, request, callback) }
            } catch (e: RejectedExecutionException) {
                rejected = true
            }
        }
        if (rejected) {
            callback(OpenResult(false, null, "The USB bridge is shutting down."))
        }
    }

    /** Queues raw bytes for transmission to the serial port. */
    fun write(data: ByteArray) {
        if (shuttingDown || data.isEmpty()) return
        val gen = generation.get()
        try {
            serialExecutor.execute {
                if (shuttingDown || generation.get() != gen) return@execute
                val port = activePort ?: return@execute
                try {
                    port.write(data, WRITE_TIMEOUT_MS)
                } catch (e: Exception) {
                    handleIoError(gen, e)
                }
            }
        } catch (e: RejectedExecutionException) {
            // Bridge is going away.
        }
    }

    /**
     * Updates DTR/RTS/BREAK. Only non-null values are changed. The callback reports success or a
     * human-readable error and may run on any thread.
     */
    fun setSignals(
        dtr: Boolean?,
        rts: Boolean?,
        brk: Boolean?,
        callback: (Boolean, String?) -> Unit,
    ) {
        if (shuttingDown) {
            callback(false, "The USB bridge is shutting down.")
            return
        }
        val gen = generation.get()
        try {
            serialExecutor.execute {
                if (shuttingDown || generation.get() != gen) {
                    callback(false, "The USB serial port is not open.")
                    return@execute
                }
                val port = activePort
                if (port == null) {
                    callback(false, "The USB serial port is not open.")
                    return@execute
                }
                try {
                    if (dtr != null) port.setDTR(dtr)
                    if (rts != null) port.setRTS(rts)
                    if (brk != null) port.setBreak(brk)
                    callback(true, null)
                } catch (e: UnsupportedOperationException) {
                    callback(
                        false,
                        "The USB serial adapter does not support one of the requested control lines.",
                    )
                } catch (e: Exception) {
                    callback(false, "Could not update the serial control lines: ${errorMessage(e)}")
                    handleIoError(gen, e)
                }
            }
        } catch (e: RejectedExecutionException) {
            callback(false, "The USB bridge is shutting down.")
        }
    }

    /** Closes any open serial port and invalidates pending open/permission attempts. */
    fun close() {
        if (shuttingDown) return
        synchronized(stateLock) {
            generation.incrementAndGet()
            cancelPendingPermission()
            try {
                serialExecutor.execute { closeResourcesOnExecutor() }
            } catch (e: RejectedExecutionException) {
                // Bridge is going away.
            }
        }
    }

    fun hasPendingPermissionRequest(): Boolean = synchronized(permissionLock) {
        pendingPermission != null
    }

    /** Permanently releases the USB port, permission receiver and worker thread. */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        shuttingDown = true
        generation.incrementAndGet()
        cancelPendingPermission()

        if (receiverRegistered) {
            receiverRegistered = false
            try {
                appContext.unregisterReceiver(permissionReceiver)
            } catch (e: Exception) {
                Log.w(TAG, "Could not unregister USB permission receiver", e)
            }
        }

        val latch = CountDownLatch(1)
        try {
            serialExecutor.execute {
                try {
                    closeResourcesOnExecutor()
                } finally {
                    latch.countDown()
                }
            }
            serialExecutor.shutdown()
        } catch (e: RejectedExecutionException) {
            latch.countDown()
        }
        try {
            latch.await(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun openOnExecutor(gen: Long, request: OpenRequest, callback: (OpenResult) -> Unit) {
        if (shuttingDown || generation.get() != gen) return
        // Defensive cleanup in case a previous port was not explicitly closed.
        closeResourcesOnExecutor()

        if (!request.isSupported()) {
            callback(OpenResult(false, null, "Only 8N1 serial without flow control is supported."))
            return
        }

        val driver = findSupportedDriver()
        if (driver == null) {
            callback(
                OpenResult(
                    false,
                    null,
                    "No supported USB serial adapter found. Connect an ESP32 through a CP2102, CH340 or FTDI USB-UART adapter.",
                ),
            )
            return
        }

        val device = driver.device
        if (!usbManager.hasPermission(device)) {
            beginPermissionRequest(gen, device, request, callback)
            return
        }
        openDriverOnExecutor(gen, driver, request, callback)
    }

    private fun findSupportedDriver(): UsbSerialDriver? {
        val drivers = try {
            UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        } catch (e: Exception) {
            Log.w(TAG, "USB device probe failed", e)
            emptyList()
        }
        return drivers.firstOrNull { it.device.vendorId in SUPPORTED_VENDOR_IDS }
    }

    private fun beginPermissionRequest(
        gen: Long,
        device: UsbDevice,
        request: OpenRequest,
        callback: (OpenResult) -> Unit,
    ) {
        val pending = synchronized(permissionLock) {
            if (shuttingDown || generation.get() != gen) return
            val item = PendingPermission(
                token = ++permissionTokenCounter,
                generation = gen,
                device = device,
                request = request,
                callback = callback,
            )
            pendingPermission = item
            val timeout = Runnable {
                val claimed = claimPendingPermission(token = item.token, deviceId = device.deviceId)
                    ?: return@Runnable
                if (generation.get() == claimed.generation) {
                    claimed.callback(
                        OpenResult(
                            false,
                            null,
                            "Timed out waiting for USB permission. Allow the app to access the USB serial adapter and try again.",
                        ),
                    )
                }
            }
            item.timeout = timeout
            mainHandler.postDelayed(timeout, PERMISSION_TIMEOUT_MS)
            item
        }

        val posted = mainHandler.post {
            val stillPending = synchronized(permissionLock) {
                pendingPermission?.token == pending.token
            }
            if (!stillPending) return@post
            try {
                usbManager.requestPermission(device, permissionIntent)
            } catch (e: Exception) {
                val claimed = claimPendingPermission(
                    token = pending.token,
                    deviceId = pending.device.deviceId,
                ) ?: return@post
                if (generation.get() == claimed.generation) {
                    claimed.callback(
                        OpenResult(
                            false,
                            null,
                            "Could not request USB permission: ${errorMessage(e)}",
                        ),
                    )
                }
            }
        }
        if (!posted) {
            val claimed = claimPendingPermission(
                token = pending.token,
                deviceId = pending.device.deviceId,
            ) ?: return
            if (generation.get() == claimed.generation) {
                claimed.callback(OpenResult(false, null, "Could not request USB permission."))
            }
        }
    }

    private fun claimPendingPermission(token: Long? = null, deviceId: Int? = null): PendingPermission? {
        synchronized(permissionLock) {
            val current = pendingPermission ?: return null
            if (token != null && current.token != token) return null
            if (deviceId != null && current.device.deviceId != deviceId) return null
            pendingPermission = null
            current.timeout?.let { mainHandler.removeCallbacks(it) }
            current.timeout = null
            return current
        }
    }

    private fun cancelPendingPermission() {
        val pending = synchronized(permissionLock) {
            val current = pendingPermission
            pendingPermission = null
            current
        }
        pending?.timeout?.let { mainHandler.removeCallbacks(it) }
        if (pending != null) pending.timeout = null
    }

    private fun continueAfterPermission(pending: PendingPermission, device: UsbDevice) {
        try {
            serialExecutor.execute {
                if (shuttingDown || generation.get() != pending.generation) return@execute
                if (!usbManager.hasPermission(device)) {
                    pending.callback(OpenResult(false, null, "USB permission was not granted."))
                    return@execute
                }
                val driver = findSupportedDriver()?.takeIf { it.device.deviceId == device.deviceId }
                if (driver == null) {
                    pending.callback(
                        OpenResult(false, null, "The USB serial adapter is no longer connected."),
                    )
                    return@execute
                }
                openDriverOnExecutor(pending.generation, driver, pending.request, pending.callback)
            }
        } catch (e: RejectedExecutionException) {
            // Bridge is shutting down.
        }
    }

    private fun openDriverOnExecutor(
        gen: Long,
        driver: UsbSerialDriver,
        request: OpenRequest,
        callback: (OpenResult) -> Unit,
    ) {
        if (shuttingDown || generation.get() != gen) return
        val device = driver.device
        val port = driver.ports.firstOrNull()
        if (port == null) {
            callback(OpenResult(false, null, "The USB serial adapter exposed no serial ports."))
            return
        }

        val connection: UsbDeviceConnection? = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            Log.w(TAG, "openDevice failed", e)
            null
        }
        if (connection == null) {
            if (generation.get() == gen) {
                callback(
                    OpenResult(
                        false,
                        null,
                        "Could not open the USB serial adapter. It may be in use by another app; reconnect it and try again.",
                    ),
                )
            }
            return
        }
        if (generation.get() != gen) {
            try {
                connection.close()
            } catch (_: Exception) {
            }
            return
        }

        try {
            port.open(connection)
        } catch (e: Exception) {
            try {
                connection.close()
            } catch (_: Exception) {
            }
            if (generation.get() == gen) {
                callback(
                    OpenResult(false, null, "Could not open the USB serial port: ${errorMessage(e)}"),
                )
            }
            return
        }
        if (generation.get() != gen) {
            try {
                port.close()
            } catch (_: Exception) {
            }
            return
        }

        try {
            port.setParameters(
                request.baudRate,
                UsbSerialPort.DATABITS_8,
                UsbSerialPort.STOPBITS_1,
                UsbSerialPort.PARITY_NONE,
            )
            val manager = SerialInputOutputManager(
                port,
                object : SerialInputOutputManager.Listener {
                    override fun onNewData(data: ByteArray) {
                        if (!shuttingDown && generation.get() == gen) {
                            listener.onSerialData(data)
                        }
                    }

                    override fun onRunError(e: Exception) {
                        handleIoError(gen, e)
                    }
                },
            )
            manager.setReadBufferSize(READ_BUFFER_SIZE)
            manager.setReadTimeout(0)
            manager.setWriteTimeout(WRITE_TIMEOUT_MS)
            manager.setReadQueue(READ_QUEUE_BUFFERS)
            activePort = port
            activeManager = manager
            manager.start()
        } catch (e: Exception) {
            closeResourcesOnExecutor()
            if (generation.get() == gen) {
                callback(
                    OpenResult(
                        false,
                        null,
                        "Could not configure the USB serial port: ${errorMessage(e)}",
                    ),
                )
            }
            return
        }

        if (shuttingDown || generation.get() != gen) return
        callback(OpenResult(true, PortInfo(device.vendorId, device.productId), null))
    }

    private fun closeResourcesOnExecutor() {
        val manager = activeManager
        activeManager = null
        val port = activePort
        activePort = null
        if (manager != null) {
            try {
                // With readTimeout == 0 the reader only unblocks once the port is closed, so
                // stop() is followed by port.close().
                manager.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping serial IO manager", e)
            }
        }
        if (port != null) {
            try {
                port.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing serial port", e)
            }
        }
    }

    private fun handleIoError(gen: Long, error: Throwable) {
        if (!generation.compareAndSet(gen, gen + 1)) return
        try {
            serialExecutor.execute { closeResourcesOnExecutor() }
        } catch (e: RejectedExecutionException) {
            // Bridge is shutting down.
        }
        if (!shuttingDown) {
            listener.onSerialError(describeIoError(error))
        }
    }

    private fun errorMessage(error: Throwable): String {
        val detail = error.message?.trim().orEmpty()
        return if (detail.isEmpty()) error.javaClass.simpleName else detail
    }

    private fun describeIoError(error: Throwable): String {
        val detail = error.message?.trim().orEmpty()
        return if (detail.isEmpty()) {
            "USB serial connection lost."
        } else {
            "USB serial connection lost: $detail"
        }
    }

    private companion object {
        const val TAG = "UsbSerialBridge"
        const val ACTION_USB_PERMISSION = "com.espargos.espwebsdr.USB_PERMISSION"
        const val PERMISSION_TIMEOUT_MS = 60_000L
        const val RELEASE_WAIT_MS = 1_500L
        const val READ_BUFFER_SIZE = 16 * 1024
        const val READ_QUEUE_BUFFERS = 8
        const val WRITE_TIMEOUT_MS = 2_000
        val SUPPORTED_VENDOR_IDS = setOf(0x10c4, 0x1a86, 0x0403)
    }
}

@Suppress("DEPRECATION")
private fun Intent.usbDeviceExtra(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    } else {
        getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
