package com.follow.clash.service

import com.follow.clash.common.PersistentConfigStore
import com.google.gson.JsonParser
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

private const val CONNECT_TIMEOUT_MILLIS = 2_000
private const val READ_TIMEOUT_MILLIS = 5_000

internal fun watchPersistentTraffic(
    secret: String,
    onLost: () -> Unit,
    onTraffic: (up: Long, down: Long) -> Unit,
    url: String = "http://${PersistentConfigStore.CONTROLLER_ADDR}/traffic",
): AutoCloseable {
    val closed = AtomicBoolean(false)
    val connectionRef = AtomicReference<HttpURLConnection?>(null)
    val worker = thread(start = true, isDaemon = true, name = "persistent-traffic") {
        try {
            val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connectionRef.set(connection)
            if (closed.get()) {
                return@thread
            }
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            if (secret.isNotEmpty()) {
                connection.setRequestProperty("Authorization", "Bearer $secret")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return@thread
            }
            BufferedReader(InputStreamReader(connection.inputStream, StandardCharsets.UTF_8))
                .use { reader ->
                    while (!closed.get()) {
                        val line = reader.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) continue
                        val obj = JsonParser.parseString(trimmed).asJsonObject
                        val up = obj.get("up")?.asLong ?: 0L
                        val down = obj.get("down")?.asLong ?: 0L
                        onTraffic(up, down)
                    }
                }
        } catch (_: Exception) {
        } finally {
            connectionRef.getAndSet(null)?.disconnect()
            if (!closed.get()) {
                onLost()
            }
        }
    }
    return AutoCloseable {
        if (closed.compareAndSet(false, true)) {
            worker.interrupt()
            connectionRef.getAndSet(null)?.disconnect()
        }
    }
}
