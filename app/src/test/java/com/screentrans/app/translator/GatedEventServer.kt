package com.screentrans.app.translator

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okio.buffer
import okio.source

/** Local one-shot fixture. The tail cannot reach the client until the test releases it. */
internal class GatedEventServer(first: String, tail: String) : Closeable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:" + server.localPort + "/v1/chat/completions"
    val release = CountDownLatch(1)
    private val worker = thread(isDaemon = true, name = "test-events") {
        server.accept().use { client ->
            client.soTimeout = 8000
            val input = client.source().buffer()
            var length = 0L
            while (true) {
                val line = input.readUtf8LineStrict()
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    length = line.substringAfter(':').trim().toLong()
                }
            }
            input.skip(length)
            val output = client.getOutputStream()
            output.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" + first).toByteArray())
            output.flush()
            if (release.await(8, TimeUnit.SECONDS) && tail.isNotEmpty()) output.write(tail.toByteArray())
        }
    }

    override fun close() {
        release.countDown()
        server.close()
        worker.join(2000)
    }
}
