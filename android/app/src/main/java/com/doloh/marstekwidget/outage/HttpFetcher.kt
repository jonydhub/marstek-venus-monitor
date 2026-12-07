package com.doloh.marstekwidget.outage

import java.util.Base64

/** [bytes]: the raw body of a [HttpFetcher.getBytes] download (images); [body] stays null then. */
data class HttpResponse(
    val code: Int,
    val body: String?,
    val etag: String?,
    val lastModified: String?,
    val bytes: ByteArray? = null,
)

fun interface HttpFetcher {
    fun get(url: String, headers: Map<String, String>): HttpResponse

    /** Raw body download (schedule images): a PNG must not go through a text decoder. */
    fun getBytes(url: String, headers: Map<String, String>): HttpResponse =
        throw OutageSourceException("binary download not supported")
}

fun HttpFetcher.get(url: String): HttpResponse = get(url, emptyMap())

data class HttpCacheEntry(val body: String, val etag: String?, val lastModified: String?, val fetchedAtMillis: Long)

interface HttpCache {
    fun get(url: String): HttpCacheEntry?
    fun put(url: String, entry: HttpCacheEntry)

    class InMemory : HttpCache {
        private val map = mutableMapOf<String, HttpCacheEntry>()
        override fun get(url: String) = synchronized(map) { map[url] }
        override fun put(url: String, entry: HttpCacheEntry) { synchronized(map) { map[url] = entry } }
    }
}

/**
 * Polite fetching for public outage sources: one network request per URL per [minIntervalMillis] (≥ 10 min),
 * conditional requests with ETag / If-Modified-Since, and an identifying User-Agent.
 */
class CachingHttpFetcher(
    private val delegate: HttpFetcher,
    private val cache: HttpCache,
    private val minIntervalMillis: Long = 10 * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
    private val userAgent: String = DEFAULT_USER_AGENT,
) : HttpFetcher {
    override fun get(url: String, headers: Map<String, String>): HttpResponse {
        val now = clock()
        val cached = cache.get(url)
        if (cached != null && now - cached.fetchedAtMillis in 0 until minIntervalMillis) {
            return HttpResponse(200, cached.body, cached.etag, cached.lastModified)
        }
        val request = LinkedHashMap(headers)
        request["User-Agent"] = userAgent
        cached?.etag?.let { request["If-None-Match"] = it }
        cached?.lastModified?.let { request["If-Modified-Since"] = it }
        val response = delegate.get(url, request)
        if (response.code == 304 && cached != null) {
            cache.put(url, cached.copy(fetchedAtMillis = now))
            return HttpResponse(200, cached.body, cached.etag, cached.lastModified)
        }
        if (response.code == 200 && response.body != null) {
            cache.put(url, HttpCacheEntry(response.body, response.etag, response.lastModified, now))
        }
        return response
    }

    /**
     * Same politeness for binary bodies. The cache stores text, so the bytes are kept as Base64 under a separate
     * key ("bytes:" + url) — never as a decoded String, which would corrupt a PNG.
     */
    override fun getBytes(url: String, headers: Map<String, String>): HttpResponse {
        val key = BYTES_PREFIX + url
        val now = clock()
        val cached = cache.get(key)
        val cachedBytes = cached?.let { runCatching { Base64.getDecoder().decode(it.body) }.getOrNull() }
        if (cached != null && cachedBytes != null && now - cached.fetchedAtMillis in 0 until minIntervalMillis) {
            return HttpResponse(200, null, cached.etag, cached.lastModified, cachedBytes)
        }
        val request = LinkedHashMap(headers)
        request["User-Agent"] = userAgent
        if (cachedBytes != null) {
            cached.etag?.let { request["If-None-Match"] = it }
            cached.lastModified?.let { request["If-Modified-Since"] = it }
        }
        val response = delegate.getBytes(url, request)
        if (response.code == 304 && cached != null && cachedBytes != null) {
            cache.put(key, cached.copy(fetchedAtMillis = now))
            return HttpResponse(200, null, cached.etag, cached.lastModified, cachedBytes)
        }
        if (response.code == 200 && response.bytes != null) {
            cache.put(key, HttpCacheEntry(Base64.getEncoder().encodeToString(response.bytes), response.etag, response.lastModified, now))
        }
        return response
    }

    companion object {
        const val BYTES_PREFIX = "bytes:"
        const val DEFAULT_USER_AGENT = "MarstekEnergy/1.0.0 (Android; +https://github.com/jonydhub)"
    }
}

fun HttpFetcher.fetchTextPublic(url: String): String = fetchText(url)

internal fun HttpFetcher.fetchText(url: String, accept: String = "application/json"): String {
    val response = get(url, mapOf("Accept" to accept))
    if (response.code != 200 || response.body == null) throw OutageSourceException("HTTP ${response.code}")
    return response.body
}

internal fun HttpFetcher.fetchBytes(url: String, accept: String): ByteArray {
    val response = getBytes(url, mapOf("Accept" to accept))
    if (response.code != 200 || response.bytes == null) throw OutageSourceException("HTTP ${response.code}")
    return response.bytes
}
