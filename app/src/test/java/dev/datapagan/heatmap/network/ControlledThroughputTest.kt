package dev.datapagan.heatmap.network

import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Actual WebSocket transport against a controlled loopback endpoint, not Wi-Fi/TLS validation. */
@RunWith(RobolectricTestRunner::class)
class ControlledThroughputTest {
    @Test
    fun downloadCountsActualFramesAndElapsedTime() = runBlocking {
        withTimeout(10_000) {
            val payload = Random(26).nextBytes(320_000).toByteString()
            val frames = 3
            val sent = CompletableDeferred<Long>()
            val listener =
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        var count = 0L
                        repeat(frames) {
                            check(webSocket.send(payload))
                            count += payload.size
                        }
                        sent.complete(count)
                    }
                }
            val instants = mutableListOf<Long>()
            val clock = TimeSource.Monotonic.markNow()
            endpoint(listener, "download") { client, request ->
                val cap = (payload.size * frames).toLong()
                val rate =
                    transfer(client, request, false, cap) {
                        clock.elapsedNow().inWholeNanoseconds.also(instants::add)
                    }
                assertEquals(cap, sent.await())
                assertEquals(frames + 1, instants.size)
                val elapsedSeconds = (instants.last() - instants.first()) / 1e9
                assertTrue(elapsedSeconds > 0)
                val expectedMbps = (cap * 8 / 1e6 / elapsedSeconds).toFloat()
                assertEquals(expectedMbps, rate, expectedMbps * .0001f)
            }
        }
    }

    @Test
    fun uploadUsesBytesActuallyReceivedAndServerElapsedTime() = runBlocking {
        withTimeout(10_000) {
            // Deliberately not a multiple of the client's 64 KiB frame.
            val cap = 730_123L
            val measured = CompletableDeferred<Pair<Long, Long>>()
            val listener =
                object : WebSocketListener() {
                    private var count = 0L
                    private var start = TimeSource.Monotonic.markNow()

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        start = TimeSource.Monotonic.markNow()
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        count += bytes.size
                        if (count < cap) return
                        val elapsedUs = start.elapsedNow().inWholeMicroseconds
                        check(elapsedUs > 0)
                        measured.complete(count to elapsedUs)
                        check(
                            webSocket.send(
                                """{"AppInfo":{"ElapsedTime":$elapsedUs,"NumBytes":$count}}"""
                            )
                        )
                    }
                }
            endpoint(listener, "upload") { client, request ->
                val rate = transfer(client, request, true, cap)
                val (bytes, micros) = measured.await()
                assertEquals(cap, bytes)
                val expectedMbps = (bytes * 8.0 / micros).toFloat()
                assertEquals(expectedMbps, rate, expectedMbps * .0001f)
            }
        }
    }

    @Test
    fun uploadAcceptsTcpInfoWithoutAppInfoFromRealWebSocket() = runBlocking {
        withTimeout(10_000) {
            val cap = 730_123L
            val overhead = 1_200L // Synthetic transport overhead, not measured by MockWebServer.
            val measured = CompletableDeferred<Pair<Long, Long>>()
            val listener =
                object : WebSocketListener() {
                    private var count = 0L
                    private var start = TimeSource.Monotonic.markNow()

                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        start = TimeSource.Monotonic.markNow()
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        count += bytes.size
                        if (count < cap) return
                        val elapsedUs = start.elapsedNow().inWholeMicroseconds
                        check(elapsedUs > 0)
                        measured.complete(count to elapsedUs)
                        check(
                            webSocket.send(
                                """{
                                "TCPInfo":{"ElapsedTime":$elapsedUs,"BytesReceived":${count + overhead}},
                                "BBRInfo":{}, "ConnectionInfo":{}
                                }"""
                                    .trimIndent()
                            )
                        )
                    }
                }
            endpoint(listener, "upload") { client, request ->
                val rate = transfer(client, request, true, cap)
                val (bytes, micros) = measured.await()
                assertEquals(cap, bytes)
                val expectedMbps = ((bytes + overhead) * 8.0 / micros).toFloat()
                assertEquals(expectedMbps, rate, expectedMbps * .0001f)
            }
        }
    }

    @Test
    fun abnormalCloseCannotReportPartialRate() = runBlocking {
        withTimeout(10_000) {
            val listener =
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        check(webSocket.send(ByteArray(100).toByteString()))
                        check(webSocket.close(1011, "interrupted"))
                    }
                }
            endpoint(listener, "download") { client, request ->
                val failure = runCatching { transfer(client, request, false, 1_000_000) }
                assertEquals("Speed test interrupted", failure.exceptionOrNull()?.message)
            }
        }
    }

    @Test
    fun cancellingStalledTransferDisconnectsRealSocket() = runBlocking {
        withTimeout(10_000) {
            val stalled = Stalled()
            endpoint(stalled, "download") { client, request ->
                val task = async { transfer(client, request, false, 1_000_000) }
                stalled.opened.await()
                task.cancelAndJoin()
                stalled.disconnected.await()
                assertTrue(task.isCancelled)
            }
        }
    }

    @Test
    fun stalledOpenTransferTimesOutAndDisconnects() = runBlocking {
        withTimeout(15_000) {
            val stalled = Stalled()
            endpoint(stalled, "download") { client, request ->
                val result = runCatching {
                    withTimeout(5_000) { transfer(client, request, false, 1_000_000) }
                }
                assertTrue(stalled.opened.isCompleted)
                assertTrue(result.exceptionOrNull() is TimeoutCancellationException)
                stalled.disconnected.await()
            }
        }
    }

    private class Stalled : WebSocketListener() {
        val opened = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.complete(Unit)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            disconnected.complete(Unit)
        }
    }

    private suspend fun endpoint(
        listener: WebSocketListener,
        direction: String,
        run: suspend (OkHttpClient, Request) -> Unit,
    ) {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse.Builder()
                    .webSocketUpgrade(listener)
                    .addHeader("Sec-WebSocket-Protocol", "net.measurementlab.ndt.v7")
                    .build()
            )
            server.start()
            val client = OkHttpClient.Builder().build()
            val path = "/ndt/v7/$direction"
            val request =
                Request.Builder()
                    .url(server.url(path))
                    .header("Sec-WebSocket-Protocol", "net.measurementlab.ndt.v7")
                    .build()
            try {
                run(client, request)
                val received = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals(path, received.target)
                assertEquals(
                    "net.measurementlab.ndt.v7",
                    received.headers["Sec-WebSocket-Protocol"],
                )
            } finally {
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }
}
