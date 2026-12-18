package com.follow.clash.service

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import com.google.gson.Gson
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Hands over a VpnService TUN descriptor (`SCM_RIGHTS`) to the standalone root Concord daemon
 * over its Unix domain socket so VpnService shares the same single Core instance.
 */
object TunSocketClient {
    private val gson = Gson()

    fun startTun(
        socketPath: String,
        fd: Int,
        mtu: Int,
        address: List<String>,
        dns: List<String>,
        congestionController: String?,
    ) {
        val payload = buildMap<String, Any?> {
            put("action", "start")
            put("mtu", mtu)
            put("address", address)
            put("dns", dns)
            if (!congestionController.isNullOrEmpty()) {
                put("congestionController", congestionController)
            }
        }
        sendCommand(socketPath, gson.toJson(payload), fd)
    }

    fun stopTun(socketPath: String) {
        runCatching {
            sendCommand(socketPath, """{"action":"stop"}""", null)
        }
    }

    private fun sendCommand(socketPath: String, jsonLine: String, fd: Int?) {
        LocalSocket(LocalSocket.SOCKET_STREAM).use { socket ->
            socket.connect(
                LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM),
            )
            socket.soTimeout = 5000
            var adopted: ParcelFileDescriptor? = null
            try {
                if (fd != null) {
                    adopted = ParcelFileDescriptor.adoptFd(fd)
                    socket.setFileDescriptorsForSend(arrayOf(adopted.fileDescriptor))
                }
                val out = socket.outputStream
                out.write((jsonLine + "\n").toByteArray(StandardCharsets.UTF_8))
                out.flush()
            } finally {
                // Close our copy after `sendmsg` duplicates it into the kernel/peer.
                adopted?.close()
            }

            val line = BufferedReader(
                InputStreamReader(socket.inputStream, StandardCharsets.UTF_8),
            ).readLine() ?: error("Empty response from persistent core tun-socket")
            val obj = JsonParser.parseString(line).asJsonObject
            if (obj.get("ok")?.asBoolean != true) {
                val msg = obj.get("error")?.asString ?: "unknown tun-socket error"
                error("Persistent core tun-socket rejected command: $msg")
            }
        }
    }
}
