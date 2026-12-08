package com.doloh.marstekwidget.direct

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarstekUdpClientTest {
    private class FakeClock(var now: Long = 1_000_000L) {
        val sleeps = mutableListOf<Long>()
        fun sleep(ms: Long) { sleeps += ms; now += ms }
    }

    /** Answers chosen at send time are delivered at once; [receive] without one lets the whole timeout pass. */
    private class FakeTransport(private val clock: FakeClock, private val responder: (JSONObject, Int) -> List<Datagram>) : UdpTransport {
        val sent = mutableListOf<JSONObject>()
        val sentAt = mutableListOf<Long>()
        val rawSent = mutableListOf<String>()
        private val inbox = ArrayDeque<Datagram>()
        override fun send(payload: ByteArray) {
            val request = JSONObject(String(payload))
            sent += request; sentAt += clock.now; rawSent += String(payload)
            inbox.addAll(responder(request, sent.size))
        }
        override fun receive(timeoutMs: Int): Datagram? = inbox.removeFirstOrNull() ?: run { clock.now += timeoutMs; null }
        override fun close() = Unit
    }

    /** Delivers scheduled datagrams at fake times (late answers). */
    private class TimedTransport(private val clock: FakeClock) : UdpTransport {
        val sent = mutableListOf<JSONObject>()
        val sentAt = mutableListOf<Long>()
        val scheduled = mutableListOf<Pair<Long, Datagram>>()
        var onSend: (JSONObject, Int) -> Unit = { _, _ -> }
        override fun send(payload: ByteArray) {
            val r = JSONObject(String(payload)); sent += r; sentAt += clock.now; onSend(r, sent.size)
        }
        override fun receive(timeoutMs: Int): Datagram? {
            val next = scheduled.minByOrNull { it.first }
            if (next != null && next.first <= clock.now + timeoutMs) {
                scheduled.remove(next); clock.now = maxOf(clock.now, next.first); return next.second
            }
            clock.now += timeoutMs
            return null
        }
        override fun close() = Unit
    }

    private fun answer(id: Int, peer: String = "192.0.2.150") =
        Datagram("""{"id":$id,"src":"VenusE","result":{"soc":50}}""".toByteArray(), peer)

    private fun client(t: UdpTransport, c: FakeClock, timeoutMs: Int = 1500, attempts: Int = 1, retryDelayMs: Long = 0,
                       minGapMs: Long = 0, firstId: Int = 500) =
        MarstekUdpClient(t, host = "192.0.2.150", timeoutMs = timeoutMs, attempts = attempts, retryDelayMs = retryDelayMs,
            minGapMs = minGapMs, firstId = firstId, clock = { c.now }, sleeper = c::sleep)

    @Test
    fun matchesResponseByRequestIdSkippingStaleAndForeignPackets() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, _ ->
            val id = request.getInt("id")
            listOf(answer(id - 1), answer(id, peer = "192.0.2.99"), answer(id))
        }
        assertTrue(client(transport, c, attempts = 2).query("Bat.GetStatus") is RpcResult.Ok)
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun retryIsANewRequestIdNeverAnIdenticalCopy() {
        val c = FakeClock()
        val transport = FakeTransport(c) { _, _ -> emptyList() }
        assertEquals(RpcResult.NoResponse, client(transport, c, attempts = 2).query("ES.GetStatus"))
        assertEquals(2, transport.sent.size)
        assertNotEquals(transport.sent[0].getInt("id"), transport.sent[1].getInt("id"))
        assertNotEquals(transport.rawSent[0], transport.rawSent[1])
    }

    @Test
    fun retryWaitsTimeoutPlusAtLeastOneSecondEvenWithZeroPause() {
        val c = FakeClock()
        val transport = FakeTransport(c) { _, _ -> emptyList() }
        client(transport, c, timeoutMs = 1500, attempts = 3, retryDelayMs = 0, minGapMs = 0).query("Bat.GetStatus")
        assertEquals(3, transport.sent.size)
        assertTrue(transport.sentAt[1] - transport.sentAt[0] >= 1500 + 1000)
        assertTrue(transport.sentAt[2] - transport.sentAt[1] >= 1500 + 1000)
    }

    @Test
    fun retryPauseUsesTheLargerOfDelayAndMinGap() {
        val c = FakeClock()
        val transport = FakeTransport(c) { _, _ -> emptyList() }
        client(transport, c, timeoutMs = 1500, attempts = 2, retryDelayMs = 200, minGapMs = 3000).query("Bat.GetStatus")
        assertTrue(transport.sentAt[1] - transport.sentAt[0] >= 1500 + 3000)
    }

    @Test
    fun lateAnswerToTheFirstIdIsAcceptedDuringTheRetryWait() {
        val c = FakeClock()
        val transport = TimedTransport(c)
        transport.onSend = { r, n -> if (n == 1) transport.scheduled += (c.now + 2000) to answer(r.getInt("id")) }
        val result = client(transport, c, timeoutMs = 1500, attempts = 2).query("Bat.GetStatus")
        assertTrue(result is RpcResult.Ok)
        assertEquals(1, transport.sent.size) // the late answer arrived before the retry went out
    }

    @Test
    fun lateAnswerToTheFirstIdIsAcceptedAfterTheRetry() {
        val c = FakeClock()
        val transport = TimedTransport(c)
        transport.onSend = { r, n -> if (n == 1) transport.scheduled += (c.now + 3000) to answer(r.getInt("id")) }
        val result = client(transport, c, timeoutMs = 1500, attempts = 2, retryDelayMs = 0, minGapMs = 0).query("Bat.GetStatus")
        assertTrue(result is RpcResult.Ok)
        assertEquals(2, transport.sent.size)
    }

    @Test
    fun secondAttemptCanSucceed() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, count -> if (count == 1) emptyList() else listOf(answer(request.getInt("id"))) }
        assertTrue(client(transport, c, attempts = 2).query("ES.GetMode") is RpcResult.Ok)
    }

    @Test
    fun noRetryByDefault() {
        val c = FakeClock()
        val transport = FakeTransport(c) { _, _ -> emptyList() }
        MarstekUdpClient(transport, host = "192.0.2.150", clock = { c.now }, sleeper = c::sleep).query("Bat.GetStatus")
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun requestIdsIncrease() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, _ -> listOf(answer(request.getInt("id"))) }
        val client = client(transport, c)
        client.query("Bat.GetStatus"); client.query("ES.GetStatus")
        assertTrue(transport.sent[1].getInt("id") > transport.sent[0].getInt("id"))
    }

    @Test
    fun pacesRequestsAtLeastMinGapApart() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, _ -> listOf(answer(request.getInt("id"))) }
        val client = client(transport, c, minGapMs = 1200)
        client.query("Bat.GetStatus"); client.query("ES.GetStatus")
        assertTrue(transport.sentAt[1] - transport.sentAt[0] >= 1200)
    }

    @Test
    fun minGapHoldsAcrossClients() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, _ -> listOf(answer(request.getInt("id"))) }
        val first = client(transport, c, minGapMs = 3000)
        first.query("EM.GetStatus")
        val second = MarstekUdpClient(transport, host = "192.0.2.150", timeoutMs = 1500, minGapMs = 3000, firstId = 900,
            clock = { c.now }, sleeper = c::sleep, lastActivityAt = first.lastActivity)
        second.query("Bat.GetStatus")
        assertTrue(transport.sentAt[1] - transport.sentAt[0] >= 3000)
    }

    @Test
    fun pacesWithTheRealClock() {
        val times = mutableListOf<Long>()
        val transport = object : UdpTransport {
            var pending: Datagram? = null
            override fun send(payload: ByteArray) {
                times += System.currentTimeMillis()
                pending = answer(JSONObject(String(payload)).getInt("id"))
            }
            override fun receive(timeoutMs: Int) = pending.also { pending = null }
            override fun close() = Unit
        }
        val client = MarstekUdpClient(transport, host = "192.0.2.150", timeoutMs = 50, attempts = 1, retryDelayMs = 0, minGapMs = 120)
        client.query("Bat.GetStatus"); client.query("ES.GetStatus")
        assertTrue(times[1] - times[0] >= 115)
    }

    @Test
    fun requestIdsStayInsideUint16AndWrap() {
        val c = FakeClock()
        val transport = FakeTransport(c) { request, _ -> listOf(answer(request.getInt("id"))) }
        val client = client(transport, c, firstId = 65534)
        repeat(3) { assertTrue(client.query("Bat.GetStatus") is RpcResult.Ok) }
        assertEquals(listOf(65535, 1, 2), transport.sent.map { it.getInt("id") })
    }

    @Test
    fun attemptsBoundsTheNumberOfSendsAndIdsAreUnique() {
        for (n in listOf(1, 3, 6)) {
            val c = FakeClock()
            val transport = FakeTransport(c) { _, _ -> emptyList() }
            assertEquals(RpcResult.NoResponse, client(transport, c, timeoutMs = 500, attempts = n).query("Bat.GetStatus"))
            assertEquals(n, transport.sent.size)
            assertEquals(n, transport.sent.map { it.getInt("id") }.toSet().size)
        }
    }

    @Test
    fun earlyEmptyReceiveDoesNotShortenTheWait() {
        val c = FakeClock()
        val transport = object : UdpTransport {
            val sentAt = mutableListOf<Long>()
            override fun send(payload: ByteArray) { sentAt += c.now }
            override fun receive(timeoutMs: Int): Datagram? = null // returns at once without advancing time
            override fun close() = Unit
        }
        client(transport, c, timeoutMs = 1500, attempts = 2).query("Bat.GetStatus")
        assertTrue(transport.sentAt[1] - transport.sentAt[0] >= 2500)
        assertFalse(c.sleeps.isEmpty())
    }

    @Test
    fun timeoutIsPassedToTheTransportAndBounded() {
        val c = FakeClock()
        val seen = mutableListOf<Int>()
        val transport = object : UdpTransport {
            override fun send(payload: ByteArray) = Unit
            override fun receive(timeoutMs: Int): Datagram? { seen += timeoutMs; c.now += timeoutMs; return null }
            override fun close() = Unit
        }
        client(transport, c, timeoutMs = 700).query("Bat.GetStatus")
        assertEquals(1, seen.size)
        assertTrue(seen[0] in 1..700)
    }
}
