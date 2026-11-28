package com.dormpanel.app.airplay

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URL

/** One active RAOP session. The DACP address must be the actual RTSP peer. */
internal class AirPlayRemote(
    private val nsd: NsdManager,
    private val worker: Handler,
    private val peer: InetAddress,
    id: String,
    private val token: String,
    private val onCommands: (Map<AirPlayCommand, AirPlayCommandSupport>) -> Unit,
) {
    private val name = "iTunes_Ctrl_$id"
    private var open = true
    private var port = 0
    private var attempts = 0
    private var commands = emptyMap<AirPlayCommand, AirPlayCommandSupport>()
    private var request: Thread? = null
    @Volatile private var closed = false
    private val retry = Runnable { start() }

    @Suppress("DEPRECATION")
    fun start() {
        if (!open || ++attempts > 3) return
        val service = NsdServiceInfo().apply {
            serviceName = name
            serviceType = "_dacp._tcp."
        }
        try {
            nsd.resolveService(service, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, code: Int) {
                    worker.post { retryIfOpen() }
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    worker.post {
                        if (!open || !info.serviceName.equals(name, ignoreCase = true) ||
                            info.host != peer || info.port !in 1..65535) return@post
                        port = info.port
                        discoverCommands()
                    }
                }
            })
        } catch (_: RuntimeException) {
            retryIfOpen()
        }
    }

    private fun retryIfOpen() {
        if (open && attempts < 3) worker.postDelayed(retry, 2_500)
    }

    private data class Capabilities(
        val shouldRetry: Boolean,
        val commands: Map<AirPlayCommand, AirPlayCommandSupport>,
    )

    private fun discoverCommands() {
        runRequest({
            val status = exchange("GET", "playstatusupdate?revision-number=1") { connection, code ->
                if (code != 200) code
                else {
                    val signature = ByteArray(4)
                    java.io.DataInputStream(connection.inputStream).readFully(signature)
                    if (signature.contentEquals("cmst".toByteArray(Charsets.US_ASCII))) code else 0
                }
            } ?: 0
            when {
                status == 401 || status == 403 -> Capabilities(false, unavailableCommands())
                status == 200 || status in unsupportedCodes -> Capabilities(false, probeCommands())
                else -> Capabilities(true, emptyMap())
            }
        }) { capability ->
            if (capability.shouldRetry) retryIfOpen()
            setCommands(capability.commands)
        }
    }

    private fun probeCommands(): Map<AirPlayCommand, AirPlayCommandSupport> {
        val detected = mutableMapOf<AirPlayCommand, AirPlayCommandSupport>()
        for (command in AirPlayCommand.entries) {
            var advertisedGet = false
            val code = exchange("OPTIONS", command.path) { connection, response ->
                advertisedGet = response in 200..299 && connection.getHeaderField("Allow")
                    ?.split(',')?.any { it.trim().equals("GET", ignoreCase = true) } == true
                response
            }
            if (code == 401 || code == 403) return unavailableCommands()
            detected[command] = if (advertisedGet) AirPlayCommandSupport.AVAILABLE else AirPlayCommandSupport.UNCONFIRMED
        }
        return detected
    }

    fun send(command: AirPlayCommand) {
        if (!commands.canSend(command)) return
        runRequest({ exchange("GET", command.path) { _, code -> code } ?: 0 }) { code ->
            val next = when {
                code in 200..299 -> commands + (command to AirPlayCommandSupport.AVAILABLE)
                code == 401 || code == 403 -> unavailableCommands()
                code in unsupportedCodes -> commands + (command to AirPlayCommandSupport.UNAVAILABLE)
                else -> commands
            }
            setCommands(next)
        }
    }

    private fun setCommands(value: Map<AirPlayCommand, AirPlayCommandSupport>) {
        if (value == commands) return
        commands = value
        onCommands(value)
    }

    private fun unavailableCommands() =
        AirPlayCommand.entries.associateWith { AirPlayCommandSupport.UNAVAILABLE }

    private fun <T> runRequest(action: () -> T, complete: (T) -> Unit) {
        if (!open || port == 0 || request != null) return
        request = Thread({
            val result = action()
            worker.post {
                request = null
                if (open) complete(result)
            }
        }, "AirPlay DACP").apply { start() }
    }

    private fun <T> exchange(
        method: String,
        path: String,
        read: (HttpURLConnection, Int) -> T,
    ): T? {
        if (closed) return null
        val host = if (peer is Inet6Address) "[${peer.hostAddress}]" else peer.hostAddress
        return try {
            val connection = URL("http", host, port, "/ctrl-int/1/$path")
                .openConnection(Proxy.NO_PROXY) as HttpURLConnection
            try {
                connection.requestMethod = method
                connection.connectTimeout = 1_500
                connection.readTimeout = 1_500
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Active-Remote", token)
                connection.setRequestProperty("Connection", "close")
                read(connection, connection.responseCode)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private companion object {
        val unsupportedCodes = setOf(404, 405, 410, 501)
    }

    fun close() {
        closed = true
        open = false
        worker.removeCallbacks(retry)
        request?.interrupt()
    }
}
