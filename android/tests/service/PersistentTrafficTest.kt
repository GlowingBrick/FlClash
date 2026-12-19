package com.follow.clash.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class PersistentTrafficTest {
    private fun serve(
        handler: (authHeader: String?, write: (String) -> Unit) -> Unit,
    ): Pair<ServerSocket, String> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}/traffic"
        thread(isDaemon = true) {
            server.use { srv ->
                runCatching {
                    srv.accept().use { socket ->
                        val reader = BufferedReader(
                            InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8),
                        )
                        var auth: String? = null
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Authorization:", ignoreCase = true)) {
                                auth = line.substringAfter(':').trim()
                            }
                        }
                        val out = socket.getOutputStream()
                        handler(auth) { chunk ->
                            out.write(chunk.toByteArray(StandardCharsets.UTF_8))
                            out.flush()
                        }
                    }
                }
            }
        }
        return server to url
    }

    @Test
    fun `streams chunked samples with bearer auth and reports loss on EOF`() {
        val received = mutableListOf<Pair<Long, Long>>()
        val authSeen = AtomicReference<String?>(null)
        val lost = CountDownLatch(1)
        val gotTwo = CountDownLatch(2)
        val (server, url) = serve { auth, write ->
            authSeen.set(auth)
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n")
            val frame1 = "{\"up\":120,\"down\":3400,\"upTotal\":1,\"downTotal\":2}\n"
            write("${frame1.length.toString(16)}\r\n$frame1\r\n")
            val frame2 = "{\"up\":0,\"down\":512}\n"
            write("${frame2.length.toString(16)}\r\n$frame2\r\n")
            write("0\r\n\r\n")
        }

        val watch = watchPersistentTraffic(
            secret = "top-secret",
            onLost = { lost.countDown() },
            onTraffic = { up, down ->
                received.add(up to down)
                gotTwo.countDown()
            },
            url = url,
        )
        try {
            assertTrue(gotTwo.await(3, TimeUnit.SECONDS))
            assertTrue(lost.await(3, TimeUnit.SECONDS))
            assertEquals("Bearer top-secret", authSeen.get())
            assertEquals(listOf(120L to 3400L, 0L to 512L), received)
        } finally {
            watch.close()
            server.close()
        }
    }

    @Test
    fun `close stops stream without calling onLost`() {
        val gotFirst = CountDownLatch(1)
        val lost = AtomicBoolean(false)
        val releaseServer = CountDownLatch(1)
        val (server, url) = serve { _, write ->
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n\r\n")
            write("{\"up\":10,\"down\":20}\n")
            releaseServer.await(5, TimeUnit.SECONDS)
        }

        val watch = watchPersistentTraffic(
            secret = "",
            onLost = { lost.set(true) },
            onTraffic = { _, _ -> gotFirst.countDown() },
            url = url,
        )
        try {
            assertTrue(gotFirst.await(3, TimeUnit.SECONDS))
            watch.close()
            Thread.sleep(200)
            assertFalse(lost.get())
        } finally {
            releaseServer.countDown()
            server.close()
        }
    }

    @Test
    fun `non-200 response triggers onLost`() {
        val lost = CountDownLatch(1)
        val (server, url) = serve { _, write ->
            write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n")
        }

        val watch = watchPersistentTraffic(
            secret = "wrong",
            onLost = { lost.countDown() },
            onTraffic = { _, _ -> },
            url = url,
        )
        try {
            assertTrue(lost.await(3, TimeUnit.SECONDS))
        } finally {
            watch.close()
            server.close()
        }
    }
}
