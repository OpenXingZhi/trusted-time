package com.xingzhi.trustedtime

import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

/** Reads an RFC 7231 Date header over platform-validated TLS. */
class HttpsDateTimeSource(
    uri: URI,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectTimeoutMillis: Int = 5_000,
    private val readTimeoutMillis: Int = 5_000,
) : TimeSource {
    private val endpoint = uri.also {
        require(it.scheme.equals("https", ignoreCase = true)) { "Trusted time endpoint must use HTTPS." }
        require(!it.host.isNullOrBlank()) { "Trusted time endpoint must have a host." }
        require(it.userInfo == null) { "Trusted time endpoint must not contain user info." }
    }.toURL()

    override suspend fun now(): Instant = readDate { endpoint.openConnection() as HttpURLConnection }

    internal suspend fun readDate(open: () -> HttpURLConnection): Instant = suspendCancellableCoroutine { continuation ->
        val executor = dispatcher.asExecutor()
        executor.execute {
            if (!continuation.isActive) return@execute
            continuation.resumeWith(runCatching {
                val connection = open()
                // Disconnect off the caller's thread even if a socket read is still blocked.
                val closed = AtomicBoolean()
                val close = Runnable {
                    if (closed.compareAndSet(false, true)) connection.disconnect()
                }
                continuation.invokeOnCancellation { executor.execute(close) }
                try {
                    if (!continuation.isActive) return@execute
                    fetchDate(connection)
                } finally {
                    close.run()
                }
            })
        }
    }

    private fun fetchDate(connection: HttpURLConnection): Instant {
        connection.instanceFollowRedirects = false
        connection.connectTimeout = connectTimeoutMillis
        connection.readTimeout = readTimeoutMillis
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "*/*")
        connection.setRequestProperty("Range", "bytes=0-0")
        connection.responseCode
        val date = requireNotNull(connection.getHeaderField("Date")) {
            "HTTPS time response has no Date header."
        }
        return ZonedDateTime.parse(date, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
    }
}
