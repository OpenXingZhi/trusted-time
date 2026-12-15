package com.xingzhi.trustedtime

import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HttpsDateTimeSourceTest {
    private val uri = URI("https://example.org/")
    private val source = HttpsDateTimeSource(uri)

    @Test
    fun `reads the authenticated date header and closes the connection`() = runBlocking {
        val connection = Connection()
        assertEquals(Instant.parse("2026-08-13T12:00:00Z"), source.readDate { connection })
        assertEquals(0L, connection.closed.count)
    }

    @Test
    fun `cancelling a blocked response disconnects it without waiting for read timeout`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val connection = object : Connection() {
            override fun getResponseCode(): Int {
                started.complete(Unit)
                closed.await(10, TimeUnit.SECONDS)
                return 200
            }
        }
        val request = launch { source.readDate { connection } }
        withTimeout(3_000) {
            started.await()
            request.cancelAndJoin()
        }
        assertTrue(connection.closed.await(3, TimeUnit.SECONDS))
    }

    private open inner class Connection : HttpURLConnection(uri.toURL()) {
        val closed = CountDownLatch(1)
        override fun connect() = Unit
        override fun disconnect() = closed.countDown()
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getHeaderField(name: String) = "Thu, 13 Aug 2026 12:00:00 GMT"
    }
}
