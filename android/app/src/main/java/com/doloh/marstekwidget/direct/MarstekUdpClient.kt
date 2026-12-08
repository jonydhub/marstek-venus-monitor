package com.doloh.marstekwidget.direct

data class Datagram(val payload: ByteArray, val peerHost: String)

interface UdpTransport : AutoCloseable {
    fun send(payload: ByteArray)
    /** Blocks up to [timeoutMs]; null on timeout. */
    fun receive(timeoutMs: Int): Datagram?
    override fun close()
}

/**
 * Request/response over one UDP source socket. Only an answer from the battery's address with one of this query's
 * request ids is accepted.
 *
 * Retries never re-send the same packet right away: duplicate copies of a request reboot some Venus E firmwares.
 * After a timeout the client keeps listening for [retryPauseMs] (≥ 1 s — a late answer to the first id still
 * counts), then sends the retry with a NEW id; answers to any earlier id of the query stay accepted.
 */
class MarstekUdpClient(
    private val transport: UdpTransport,
    private val host: String,
    private val timeoutMs: Int = 4000,
    private val attempts: Int = 1,
    /** Asked pause before a retry; the effective pause is at least [minGapMs] and [PollConfig.MIN_RETRY_PAUSE_MS]. */
    retryDelayMs: Long = 0,
    /** VenusE answers only one request at a time and drops anything sent < ~1 s after the previous exchange. */
    private val minGapMs: Long = 0,
    firstId: Int = ((System.nanoTime() / 1000L) % 50_000L).toInt().let { if (it < 0) -it else it } + 100,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    /** Last send/answer of a previous client (another poll on a new socket): the min gap holds across polls too. */
    lastActivityAt: Long = 0L,
) {
    private var seq = firstId
    /** Time of the last request sent or answer received; carry it into the next client. */
    var lastActivity = lastActivityAt
        private set
    val retryPauseMs: Long = maxOf(retryDelayMs, minGapMs, PollConfig.MIN_RETRY_PAUSE_MS)

    private fun pace() {
        if (minGapMs <= 0) return
        val wait = lastActivity + minGapMs - clock()
        if (wait > 0) sleeper(wait)
    }

    private fun nextId(): Int {
        // VenusE echoes the id as uint16 (515419 comes back as 56667): keep ids in 1..65535.
        seq = if (seq >= MarstekRpc.MAX_ID) 1 else seq + 1
        return seq
    }

    /** Waits until [deadline] for an answer to any of [ids]; null when none came. */
    private fun listen(ids: List<Int>, deadline: Long): RpcResult? {
        while (true) {
            val remaining = (deadline - clock()).toInt()
            if (remaining <= 0) return null
            val packet = transport.receive(remaining)
            if (packet == null) {
                // A real socket blocks for the whole wait; a transport that returns early must not make us re-send early.
                val rest = deadline - clock()
                if (rest > 0) sleeper(rest)
                return null
            }
            if (packet.peerHost != host) continue
            val decoded = ids.firstNotNullOfOrNull { MarstekRpc.decode(packet.payload, it) } ?: continue
            lastActivity = clock()
            return decoded
        }
    }

    fun query(method: String): RpcResult {
        val ids = mutableListOf<Int>()
        repeat(attempts.coerceAtLeast(1)) { attempt ->
            if (attempt == 0) pace() else listen(ids, clock() + retryPauseMs)?.let { return it }
            val id = nextId()
            ids += id
            transport.send(MarstekRpc.encodeRequest(id, method))
            lastActivity = clock()
            listen(ids, lastActivity + timeoutMs)?.let { return it }
        }
        return RpcResult.NoResponse
    }
}
