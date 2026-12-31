package com.espargos.espwebsdr

import android.content.Context
import android.util.Log
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SerialWsServer"

/**
 * Loopback WebSocket bridge between the bundled esp-web-sdr page and the USB-UART port.
 *
 * Wire protocol (ws://127.0.0.1:8765):
 *  - WebView -> native, binary frames: raw bytes written to the UART.
 *  - native -> WebView, binary frames: raw bytes read from the UART.
 *  - WebView -> native, text frames (JSON):
 *      {"type":"open","baudRate":2000000,"dataBits":8,"stopBits":1,"parity":"none","flowControl":"none"}
 *      {"type":"setSignals","id":1,"dataTerminalReady":false,"requestToSend":true,"break":false}
 *      {"type":"close"}
 *  - native -> WebView, text frames (JSON):
 *      {"type":"open","ok":true,"info":{"usbVendorId":4292,"usbProductId":60000}}
 *      {"type":"open","ok":false,"error":"..."}
 *      {"type":"setSignals","id":1,"ok":true}
 *      {"type":"setSignals","id":1,"ok":false,"error":"..."}
 *      {"type":"error","message":"..."}   (unsolicited device failure, followed by WS close 1011)
 *
 * Only one WebSocket client is served at a time; a new connection replaces the previous one.
 */
class SerialWebSocketServer(context: Context) :
    WebSocketServer(InetSocketAddress("127.0.0.1", 8765), 2),
    UsbSerialBridge.Listener {

    private val bridge = UsbSerialBridge(context, this)
    private val stateLock = Any()
    private val shuttingDown = AtomicBoolean(false)

    private var activeClient: ClientSession? = null
    private var serialOwner: ClientSession? = null
    private var attemptCounter = 0L

    init {
        setReuseAddr(true)
        setTcpNoDelay(true)
        // Loopback link: no ping timer needed, USB I/O errors and socket closes drive teardown.
        setConnectionLostTimeout(0)
    }

    override fun onStart() {
        Log.i(TAG, "USB serial WebSocket bridge listening on ws://$HOST:$PORT")
    }

    override fun onOpen(conn: WebSocket?, handshake: ClientHandshake?) {
        if (conn == null) return
        // The bundled page always sends its appassets origin. Reject pages from other origins
        // (for example a website open in the phone's browser) that try to reach the loopback port.
        val origin = handshake?.getFieldValue("Origin")
        if (origin != null && !origin.startsWith(ALLOWED_ORIGIN)) {
            ClientSession(conn).closeQuietly(CLOSE_POLICY_VIOLATION, "Origin not allowed")
            return
        }
        val session = ClientSession(conn)
        var previous: ClientSession? = null
        var closeSerial = false
        var reject = false
        synchronized(stateLock) {
            if (shuttingDown.get()) {
                reject = true
            } else {
                val prev = activeClient
                if (prev != null && prev !== session) {
                    previous = prev
                    if (serialOwner === prev) {
                        serialOwner = null
                        attemptCounter++
                        closeSerial = true
                    }
                    prev.detached = true
                    prev.opening = false
                    prev.serialOpen = false
                }
                if (serialOwner != null) {
                    serialOwner = null
                    attemptCounter++
                    closeSerial = true
                }
                activeClient = session
            }
        }
        if (reject) {
            session.closeQuietly(CLOSE_GOING_AWAY, "Server shutting down")
            return
        }
        previous?.closeQuietly(CLOSE_GOING_AWAY, "Replaced by a new connection")
        if (closeSerial) bridge.close()
    }

    override fun onClose(conn: WebSocket?, code: Int, reason: String?, remote: Boolean) {
        if (conn == null) return
        var closeSerial = false
        synchronized(stateLock) {
            val active = activeClient
            if (active != null && active.ws === conn) {
                active.detached = true
                active.opening = false
                active.serialOpen = false
                activeClient = null
                if (serialOwner === active) {
                    serialOwner = null
                    attemptCounter++
                    closeSerial = true
                }
            }
            // Defensive: release ownership if this connection somehow still owns the port.
            val owner = serialOwner
            if (owner != null && owner.ws === conn) {
                serialOwner = null
                attemptCounter++
                closeSerial = true
            }
        }
        if (closeSerial && !shuttingDown.get()) {
            bridge.close()
        }
    }

    override fun onMessage(conn: WebSocket?, message: String?) {
        if (conn == null || message == null) return
        val session = activeSession(conn) ?: return
        val json = try {
            JSONObject(message)
        } catch (e: Exception) {
            return
        }
        when (json.optString("type")) {
            "open" -> handleOpenRequest(session, json)
            "setSignals" -> handleSetSignals(session, json)
            "close" -> handleCloseRequest(session)
        }
    }

    override fun onMessage(conn: WebSocket?, message: ByteBuffer?) {
        if (conn == null || message == null) return
        val session = activeSession(conn) ?: return
        val length = message.remaining()
        if (length <= 0) return
        // Copy the frame because the serial write is queued on another thread.
        val data = ByteArray(length)
        message.get(data)
        val forward = synchronized(stateLock) {
            !shuttingDown.get() &&
                activeClient === session &&
                serialOwner === session &&
                session.serialOpen
        }
        if (forward) bridge.write(data)
    }

    override fun onError(conn: WebSocket?, ex: Exception?) {
        if (conn == null) {
            Log.e(TAG, "WebSocket server error", ex)
        } else {
            Log.w(TAG, "WebSocket connection error", ex)
        }
    }

    /**
     * Drops the current WebView connection and closes the USB port. Returns true if a client
     * session was disconnected. Skipped while a USB permission dialog is pending so that a
     * background transition caused by the system dialog does not abort the open request.
     */
    fun disconnectActiveClient(): Boolean {
        if (shuttingDown.get()) return false
        var target: ClientSession? = null
        var closeSerial = false
        synchronized(stateLock) {
            if (shuttingDown.get()) return false
            if (bridge.hasPendingPermissionRequest()) return false
            val active = activeClient ?: return false
            target = active
            active.detached = true
            active.opening = false
            active.serialOpen = false
            activeClient = null
            if (serialOwner === active) {
                serialOwner = null
                attemptCounter++
                closeSerial = true
            }
            val owner = serialOwner
            if (owner != null) {
                serialOwner = null
                attemptCounter++
                closeSerial = true
            }
        }
        if (closeSerial) bridge.close()
        target?.closeQuietly(CLOSE_GOING_AWAY, "App moved to background")
        return true
    }

    /** Stops accepting clients, closes the USB port and shuts the WebSocket server down. */
    fun shutdown() {
        if (!shuttingDown.compareAndSet(false, true)) return
        var client: ClientSession? = null
        synchronized(stateLock) {
            val active = activeClient
            activeClient = null
            serialOwner = null
            attemptCounter++
            if (active != null) {
                active.detached = true
                active.opening = false
                active.serialOpen = false
                client = active
            }
        }
        bridge.release()
        client?.closeQuietly(CLOSE_GOING_AWAY, "Server shutting down")
        try {
            stop(1000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping WebSocket server", e)
        }
    }

    // UsbSerialBridge.Listener

    override fun onSerialData(data: ByteArray) {
        val target = synchronized(stateLock) {
            if (shuttingDown.get()) {
                null
            } else {
                val owner = serialOwner
                if (owner != null && owner.serialOpen && activeClient === owner) owner else null
            }
        }
        target?.sendBinary(data)
    }

    override fun onSerialError(message: String) {
        var target: ClientSession? = null
        synchronized(stateLock) {
            if (shuttingDown.get()) return
            val owner = serialOwner
            if (owner != null) {
                serialOwner = null
                attemptCounter++
                owner.opening = false
                owner.serialOpen = false
                target = owner
            }
        }
        val session = target ?: return
        session.sendText(
            JSONObject()
                .put("type", "error")
                .put("message", message)
                .toString(),
        )
        session.closeQuietly(CLOSE_UNEXPECTED, "USB serial error")
    }

    private fun activeSession(conn: WebSocket): ClientSession? {
        synchronized(stateLock) {
            if (shuttingDown.get()) return null
            val active = activeClient
            if (active != null && active.ws === conn) return active
        }
        return null
    }

    private fun handleOpenRequest(session: ClientSession, message: JSONObject) {
        val baudRate = message.optInt("baudRate", DEFAULT_BAUD_RATE)
        val dataBits = message.optInt("dataBits", 8)
        val stopBits = message.optInt("stopBits", 1)
        val parity = message.optString("parity", "none").lowercase(Locale.ROOT)
        val flowControl = message.optString("flowControl", "none").lowercase(Locale.ROOT)
        val request = UsbSerialBridge.OpenRequest(
            baudRate = baudRate,
            dataBits = dataBits,
            stopBits = stopBits,
            parity = parity,
            flowControl = flowControl,
        )
        if (!request.isSupported()) {
            session.sendText(buildOpenError("Only 8N1 serial without flow control is supported."))
            return
        }

        var rejection: String? = null
        val attempt = synchronized(stateLock) {
            if (shuttingDown.get() || activeClient !== session) return
            if (serialOwner === session && (session.opening || session.serialOpen)) {
                rejection = "The USB serial port is already open."
                0L
            } else if (serialOwner != null) {
                rejection = "Another USB serial session is active."
                0L
            } else {
                val next = ++attemptCounter
                session.attempt = next
                session.opening = true
                session.serialOpen = false
                serialOwner = session
                next
            }
        }
        val rejected = rejection
        if (rejected != null) {
            session.sendText(buildOpenError(rejected))
            return
        }
        bridge.open(request) { result ->
            handleOpenResult(session, attempt, result)
        }
    }

    private fun handleOpenResult(
        session: ClientSession,
        attempt: Long,
        result: UsbSerialBridge.OpenResult,
    ) {
        var failure: String? = null
        synchronized(stateLock) {
            if (shuttingDown.get() ||
                activeClient !== session ||
                serialOwner !== session ||
                session.attempt != attempt
            ) {
                // The session was closed or replaced; the bridge close that accompanied it
                // cleans up the port if it did open.
                return
            }
            session.opening = false
            if (result.ok) {
                session.serialOpen = true
                val info = result.info
                val ack = JSONObject()
                    .put("type", "open")
                    .put("ok", true)
                if (info != null) {
                    ack.put(
                        "info",
                        JSONObject()
                            .put("usbVendorId", info.usbVendorId)
                            .put("usbProductId", info.usbProductId),
                    )
                }
                // Send while holding the lock so serial bytes cannot overtake the open ack.
                session.sendText(ack.toString())
            } else {
                session.serialOpen = false
                serialOwner = null
                failure = result.error ?: "Could not open the USB serial port."
            }
        }
        val error = failure
        if (error != null) {
            session.sendText(buildOpenError(error))
        }
    }

    private fun handleSetSignals(session: ClientSession, message: JSONObject) {
        if (!message.has("id")) return
        val id = message.optLong("id", -1L)
        val dtr = optionalBoolean(message, "dataTerminalReady")
        val rts = optionalBoolean(message, "requestToSend")
        val brk = optionalBoolean(message, "break")
        if (dtr == null && rts == null && brk == null) {
            session.sendText(buildSignalsResult(id, true, null))
            return
        }
        val open = synchronized(stateLock) {
            !shuttingDown.get() &&
                activeClient === session &&
                serialOwner === session &&
                session.serialOpen
        }
        if (!open) {
            session.sendText(buildSignalsResult(id, false, "The USB serial port is not open."))
            return
        }
        bridge.setSignals(dtr, rts, brk) { ok, error ->
            session.sendText(buildSignalsResult(id, ok, error))
        }
    }

    private fun handleCloseRequest(session: ClientSession) {
        var closeSerial = false
        synchronized(stateLock) {
            if (shuttingDown.get() || activeClient !== session) return
            if (serialOwner === session) {
                serialOwner = null
                attemptCounter++
                session.opening = false
                session.serialOpen = false
                closeSerial = true
            }
        }
        if (closeSerial) bridge.close()
    }

    private fun optionalBoolean(message: JSONObject, key: String): Boolean? {
        if (!message.has(key) || message.isNull(key)) return null
        return message.optBoolean(key, false)
    }

    private fun buildOpenError(error: String): String =
        JSONObject()
            .put("type", "open")
            .put("ok", false)
            .put("error", error)
            .toString()

    private fun buildSignalsResult(id: Long, ok: Boolean, error: String?): String {
        val json = JSONObject()
            .put("type", "setSignals")
            .put("id", id)
            .put("ok", ok)
        if (!ok && error != null) json.put("error", error)
        return json.toString()
    }

    private class ClientSession(val ws: WebSocket) {
        val sendLock = Any()

        // Session state is guarded by SerialWebSocketServer.stateLock.
        var opening = false
        var serialOpen = false
        var detached = false
        var attempt = 0L

        fun sendText(text: String) {
            synchronized(sendLock) {
                if (!ws.isOpen) return
                try {
                    ws.send(text)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send WebSocket control message", e)
                }
            }
        }

        fun sendBinary(data: ByteArray) {
            if (data.isEmpty()) return
            synchronized(sendLock) {
                if (!ws.isOpen) return
                try {
                    ws.send(ByteBuffer.wrap(data))
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send WebSocket binary data", e)
                }
            }
        }

        fun closeQuietly(code: Int, reason: String) {
            try {
                ws.close(code, reason)
            } catch (e: Exception) {
                Log.w(TAG, "Could not close WebSocket", e)
            }
        }
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 8765

        private const val DEFAULT_BAUD_RATE = 2_000_000
        private const val ALLOWED_ORIGIN = "https://appassets.androidplatform.net"
        private const val CLOSE_GOING_AWAY = 1001
        private const val CLOSE_POLICY_VIOLATION = 1008
        private const val CLOSE_UNEXPECTED = 1011
    }
}
