package dev.datapagan.heatmap.network

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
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

@RunWith(RobolectricTestRunner::class)
class ThroughputTest {
    @Test
    fun downloadUsesReferenceBytesAndClockAndStopsAtCap() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            var now = 100L
            lateinit var socket: FakeSocket
            val factory = FakeFactory { listener, fake, request ->
                socket = fake
                listener.onOpen(fake, response(request))
                now += 500_000_000L
                repeat(2) { listener.onMessage(fake, ByteArray(500_000).toByteString()) }
            }

            assertEquals(16f, transfer(factory, request(), false, cap) { now }, .001f)
            assertTrue(socket.cancelled)
        }
    }

    @Test
    fun finalFrameMayExceedCapAndRateUsesBytesActuallyReceived() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            var now = 0L
            val factory = FakeFactory { listener, socket, request ->
                listener.onOpen(socket, response(request))
                now = 500_000_000L
                listener.onMessage(socket, ByteArray(1_200_000).toByteString())
            }

            assertEquals(19.2f, transfer(factory, request(), false, cap) { now }, .001f)
        }
    }

    @Test
    fun uploadUsesServerAcknowledgedBytesAndElapsedTime() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            lateinit var socket: FakeSocket
            val factory = FakeFactory { listener, fake, request ->
                socket = fake
                fake.onSend = {
                    if (fake.sentBytes >= cap) {
                        listener.onMessage(
                            fake,
                            """{"AppInfo":{"ElapsedTime":250000,"NumBytes":750000}}""",
                        )
                        listener.onClosing(fake, 1000, "done")
                    }
                }
                listener.onOpen(fake, response(request))
            }

            assertEquals(24f, transfer(factory, request(), true, cap), .001f)
            assertEquals(cap, socket.sentBytes)
            assertTrue(socket.cancelled)
        }
    }

    @Test
    fun malformedOrImpossibleUploadReportCannotReturnAnEarlierRate() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            val invalid =
                listOf(
                    """{"AppInfo":{"ElapsedTime":0,"NumBytes":1000000}}""",
                    """{"AppInfo":{"ElapsedTime":400000,"NumBytes":1000001}}""",
                    """{"AppInfo":{"ElapsedTime":249999,"NumBytes":1000000}}""",
                    """{"AppInfo":{"ElapsedTime":400000,"NumBytes":749999}}""",
                    """{"AppInfo":{"ElapsedTime":400000,"NumBytes":-1}}""",
                    """{"AppInfo":{"ElapsedTime":400000,"NumBytes":1000000.1}}""",
                    """{"AppInfo":{"ElapsedTime":"400000","NumBytes":1000000}}""",
                    """{"AppInfo":{"NumBytes":1000000}}""",
                    """{"AppInfo":null}""",
                    """{"AppInfo":""",
                )
            for (bad in invalid) {
                lateinit var socket: FakeSocket
                val factory = FakeFactory { listener, fake, request ->
                    socket = fake
                    fake.onSend = {
                        if (fake.sentBytes >= cap) {
                            listener.onMessage(
                                fake,
                                """{"AppInfo":{"ElapsedTime":250000,"NumBytes":750000}}""",
                            )
                            listener.onMessage(fake, bad)
                            listener.onClosing(fake, 1000, "done")
                        }
                    }
                    listener.onOpen(fake, response(request))
                }
                val failure = runCatching { transfer(factory, request(), true, cap) }
                assertEquals("Invalid upload measurement", failure.exceptionOrNull()?.message)
                assertTrue(socket.cancelled)
            }
        }
    }

    @Test
    fun uploadAllowsInitialZeroMeasurementAndOptionalAppInfo() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            val factory = FakeFactory { listener, fake, request ->
                fake.onSend = {
                    if (fake.sentBytes >= cap) {
                        listener.onMessage(fake, """{"AppInfo":{"ElapsedTime":0,"NumBytes":0}}""")
                        listener.onMessage(fake, """{"TCPInfo":{"ElapsedTime":10000}}""")
                        listener.onMessage(
                            fake,
                            """{"AppInfo":{"ElapsedTime":250000,"NumBytes":750000}}""",
                        )
                        listener.onMessage(fake, """{"TCPInfo":{"ElapsedTime":260000}}""")
                        listener.onMessage(
                            fake,
                            """{"AppInfo":{"ElapsedTime":400000,"NumBytes":1000000}}""",
                        )
                    }
                }
                listener.onOpen(fake, response(request))
            }
            assertEquals(20f, transfer(factory, request(), true, cap), .001f)
        }
    }

    @Test
    fun tcpInfoOnlyUploadAcceptsTransportOverheadAbovePayloadCap() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            lateinit var socket: FakeSocket
            val factory = FakeFactory { listener, fake, request ->
                socket = fake
                fake.onSend = {
                    if (fake.sentBytes >= cap) {
                        listener.onMessage(fake, """{"TCPInfo":{"ElapsedTime":50000}}""")
                        listener.onMessage(
                            fake,
                            """{"TCPInfo":{"ElapsedTime":250000,"BytesReceived":750800},"BBRInfo":{}}""",
                        )
                        listener.onMessage(
                            fake,
                            """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":1001200},"ConnectionInfo":{}}""",
                        )
                    }
                }
                listener.onOpen(fake, response(request))
            }
            assertEquals(20.024f, transfer(factory, request(), true, cap), .001f)
            assertEquals(cap, socket.sentBytes)
            assertTrue(socket.cancelled)
        }
    }

    @Test
    fun uploadNeverMixesApplicationAndTransportCounters() = runBlocking {
        withTimeout(5_000) {
            val cap = 1_000_000L
            val appFirst =
                listOf(
                    """
                    {
                                        "AppInfo":{"ElapsedTime":250000,"NumBytes":750000},
                                        "TCPInfo":{"ElapsedTime":250000,"BytesReceived":752000}
                                        }
                    """
                        .trimIndent(),
                    """{"TCPInfo":{"ElapsedTime":300000,"BytesReceived":1001200}}""",
                    """{"AppInfo":{"ElapsedTime":400000,"NumBytes":1000000}}""",
                )
            val tcpFirst =
                listOf(
                    """{"TCPInfo":{"ElapsedTime":250000,"BytesReceived":750800}}""",
                    """{"AppInfo":{"ElapsedTime":100000,"NumBytes":1000000}}""",
                    """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":1001200}}""",
                )
            for ((reports, expected) in listOf(appFirst to 20f, tcpFirst to 20.024f)) {
                val factory = FakeFactory { listener, fake, request ->
                    fake.onSend = {
                        if (fake.sentBytes >= cap) {
                            reports.forEach { listener.onMessage(fake, it) }
                        }
                    }
                    listener.onOpen(fake, response(request))
                }
                assertEquals(expected, transfer(factory, request(), true, cap), .001f)
            }
        }
    }

    @Test
    fun invalidTcpCountersCannotReturnStaleUploadRate() = runBlocking {
        withTimeout(5_000) {
            val invalid =
                listOf(
                    """{"TCPInfo":{"ElapsedTime":0,"BytesReceived":1001200}}""",
                    """{"TCPInfo":{"ElapsedTime":249999,"BytesReceived":1001200}}""",
                    """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":750799}}""",
                    """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":-1}}""",
                    """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":1001200.1}}""",
                    """{"TCPInfo":{"ElapsedTime":"400000","BytesReceived":1001200}}""",
                )
            val cap = 1_000_000L
            for (bad in invalid) {
                val factory = FakeFactory { listener, fake, request ->
                    fake.onSend = {
                        if (fake.sentBytes >= cap) {
                            listener.onMessage(
                                fake,
                                """{"TCPInfo":{"ElapsedTime":250000,"BytesReceived":750800}}""",
                            )
                            listener.onMessage(fake, bad)
                            listener.onClosing(fake, 1000, "done")
                        }
                    }
                    listener.onOpen(fake, response(request))
                }
                assertEquals(
                    bad,
                    "Invalid upload measurement",
                    runCatching { transfer(factory, request(), true, cap) }
                        .exceptionOrNull()
                        ?.message,
                )
            }
        }
    }

    @Test
    fun tcpIdleCorrectionUsesMillisecondsAndFallsBackForInvalidOptionalField() = runBlocking {
        withTimeout(5_000) {
            val cases =
                listOf(
                    ""","LastDataRecv":100""" to 26.698667f,
                    ""","LastDataRecv":0""" to 20.024f,
                    "" to 20.024f,
                    ""","LastDataRecv":-1""" to 20.024f,
                    ""","LastDataRecv":400""" to 20.024f,
                    ""","LastDataRecv":401""" to 20.024f,
                    ""","LastDataRecv":9223372036854775807""" to 20.024f,
                    ""","LastDataRecv":100.5""" to 20.024f,
                    ""","LastDataRecv":"100" """ to 20.024f,
                )
            for ((field, expected) in cases) {
                val report = """{"TCPInfo":{"ElapsedTime":400000,"BytesReceived":1001200$field}}"""
                assertEquals(field, expected, fakeUpload(listOf(report)), .001f)
            }
        }
    }

    @Test
    fun tcpIdleCorrectionDoesNotReplaceRawElapsedMonotonicCheck() = runBlocking {
        withTimeout(5_000) {
            val first =
                """
                {
                                "TCPInfo":{"ElapsedTime":400000,"BytesReceived":750800,"LastDataRecv":300}
                                }
                """
                    .trimIndent()
            val regressed =
                """
                {
                                "TCPInfo":{"ElapsedTime":390000,"BytesReceived":1001200,"LastDataRecv":100}
                                }
                """
                    .trimIndent()
            val failure = runCatching { fakeUpload(listOf(first, regressed)) }
            assertEquals("Invalid upload measurement", failure.exceptionOrNull()?.message)
        }
    }

    @Test
    fun appInfoIgnoresTcpIdleField() = runBlocking {
        withTimeout(5_000) {
            val report =
                """
                {
                                "AppInfo":{"ElapsedTime":400000,"NumBytes":1000000,"LastDataRecv":100},
                                "TCPInfo":{"ElapsedTime":400000,"BytesReceived":1001200,"LastDataRecv":100}
                                }
                """
                    .trimIndent()
            assertEquals(20f, fakeUpload(listOf(report)), .001f)
        }
    }

    private suspend fun fakeUpload(reports: List<String>): Float {
        val cap = 1_000_000L
        val factory = FakeFactory { listener, fake, request ->
            fake.onSend = {
                if (fake.sentBytes >= cap) {
                    reports.forEach { listener.onMessage(fake, it) }
                    listener.onClosing(fake, 1000, "done")
                }
            }
            listener.onOpen(fake, response(request))
        }
        return transfer(factory, request(), true, cap)
    }

    @Test
    fun timeoutAndCancellationCloseTheSocket() = runBlocking {
        withTimeout(5_000) {
            lateinit var timedOut: FakeSocket
            val timeoutFactory = FakeFactory { _, socket, _ -> timedOut = socket }
            val failure = runCatching {
                withTimeout(50) { transfer(timeoutFactory, request(), false, 1_000_000) }
            }
            assertTrue(failure.exceptionOrNull() is TimeoutCancellationException)
            assertTrue(timedOut.cancelled)

            lateinit var cancelled: FakeSocket
            val cancelFactory = FakeFactory { _, socket, _ -> cancelled = socket }
            val job =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    transfer(cancelFactory, request(), false, 1_000_000)
                }
            job.cancelAndJoin()
            assertTrue(cancelled.cancelled)
        }
    }

    @Test
    fun observedConnectionChangeCancelsAnInProgressOrStalledTransfer() = runBlocking {
        withTimeout(5_000) {
            for (upload in listOf(false, true)) {
                val current = AtomicBoolean(true)
                val started = CompletableDeferred<FakeSocket>()
                val factory = FakeFactory { listener, socket, request ->
                    listener.onOpen(socket, response(request))
                    // No further callbacks: the independently polled identity must stop it.
                    started.complete(socket)
                }
                val measured = async {
                    runCatching {
                        whileConnectionCurrent(current::get) {
                            transfer(factory, request(), upload, 1_000_000)
                        }
                    }
                }
                val socket = started.await()
                current.set(false)
                assertEquals(
                    "Wi-Fi changed during test",
                    measured.await().exceptionOrNull()?.message,
                )
                assertTrue(socket.cancelled)
            }
        }
    }

    @Test
    fun connectionChangeBeforeOpeningOrAfterFinalFrameCannotReturnRate() = runBlocking {
        val current = AtomicBoolean(false)
        var opened = false
        var now = 100L
        lateinit var socket: FakeSocket
        val factory = FakeFactory { listener, fake, request ->
            opened = true
            socket = fake
            listener.onOpen(fake, response(request))
            now += 1_000_000L
            listener.onMessage(fake, ByteArray(100).toByteString())
            current.set(false)
        }
        val before = runCatching {
            whileConnectionCurrent(current::get) {
                transfer(factory, request(), false, 100) { now }
            }
        }
        assertEquals("Wi-Fi changed during test", before.exceptionOrNull()?.message)
        assertTrue(!opened)
        current.set(true)
        val after = runCatching {
            whileConnectionCurrent(current::get) {
                transfer(factory, request(), false, 100) { now }
            }
        }
        assertEquals("Wi-Fi changed during test", after.exceptionOrNull()?.message)
        assertTrue(socket.cancelled)
    }

    @Test
    fun closedEndpointWithoutBytesFailsInsteadOfReportingRate() = runBlocking {
        withTimeout(5_000) {
            lateinit var closedSocket: FakeSocket
            val factory = FakeFactory { listener, socket, request ->
                closedSocket = socket
                listener.onOpen(socket, response(request))
                listener.onClosing(socket, 1000, "done")
            }

            val failure = runCatching {
                transfer(factory, request(), false, 1_000_000)
            }
            assertEquals("No throughput data", failure.exceptionOrNull()?.message)
            assertTrue(closedSocket.cancelled)
        }
    }

    private fun request() = Request.Builder().url("https://example.test/ndt").build()

    private fun response(request: Request) =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(101)
            .message("Switching Protocols")
            .build()

    private class FakeFactory(
        private val connect: (WebSocketListener, FakeSocket, Request) -> Unit
    ) : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val socket = FakeSocket(request)
            connect(listener, socket, request)
            return socket
        }
    }

    private class FakeSocket(private val request: Request) : WebSocket {
        var sentBytes = 0L
        var cancelled = false
        var onSend: (ByteString) -> Unit = {}

        override fun request() = request

        override fun queueSize() = 0L

        override fun send(text: String) = false

        override fun send(bytes: ByteString): Boolean {
            if (cancelled) return false
            sentBytes += bytes.size
            onSend(bytes)
            return true
        }

        override fun close(code: Int, reason: String?) = true

        override fun cancel() {
            cancelled = true
        }
    }
}
