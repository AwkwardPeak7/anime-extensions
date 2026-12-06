@file:OptIn(AnimiruOnly::class)

package keiyoushi.source.stream

import eu.kanade.tachiyomi.animesource.model.MPVStreamable
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.source.AniSource
import okhttp3.Call
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.nio.ByteBuffer

/**
 * `okhttp://kps<id>@host/path`: a stream url Animiru's mpv opens through the source (extensions-lib 18).
 *
 * mpv only passes the url, so the userinfo carries the scheme (`s` https, `h` http) and the id of
 * the video's headers. Relative playlist urls keep it. When Animiru fetches a stream url itself (to
 * download it), it turns `okhttp://` into `https://`; the source's client then strips the userinfo
 * again, see [fromFetched].
 */
internal object MpvStreamUrl {
    const val SCHEME = "okhttp"
    private const val PREFIX = "$SCHEME://"
    private val marker = Regex("""kp([sh])(\d+)""")

    /** Null for a url with its own userinfo: it can't carry ours. */
    fun encode(target: HttpUrl, headersId: Int): String? {
        if (target.username.isNotEmpty() || target.password.isNotEmpty()) return null
        val flag = if (target.isHttps) "s" else "h"
        val host = if (':' in target.host) "[${target.host}]" else target.host
        // Always explicit for http: Animiru fetches it as https, whose default port differs
        val port = if (target.isHttps && target.port == 443) "" else ":${target.port}"
        val query = target.encodedQuery?.let { "?$it" }.orEmpty()
        val fragment = target.encodedFragment?.let { "#$it" }.orEmpty()
        val hint = if ('.' in target.encodedPath.substringAfterLast('/')) "" else "/_.m3u8" // EXPERIMENT
        return "${PREFIX}kp$flag$headersId@$host$port${target.encodedPath}$hint$query$fragment"
    }

    /** The target url and headers id of a stream url mpv opens. */
    fun decode(uri: String): Pair<HttpUrl, Int?>? {
        if (!uri.startsWith(PREFIX)) return null
        val rest = uri.substring(PREFIX.length)
        val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).takeIf { it >= 0 } ?: rest.length
        val at = rest.lastIndexOf('@', authorityEnd - 1)
        val match = if (at >= 0) marker.matchEntire(rest.substring(0, at)) else null
        if (match == null) return "https://$rest".toHttpUrlOrNull()?.let { it to null }
        val scheme = if (match.groupValues[1] == "s") "https" else "http"
        val url = "$scheme://${rest.substring(at + 1)}".toHttpUrlOrNull()?.stripHint() ?: return null
        return url to match.groupValues[2].toIntOrNull()
    }

    private fun HttpUrl.stripHint() = if (encodedPath.endsWith("/_.m3u8")) newBuilder().removePathSegment(pathSize - 1).build() else this // EXPERIMENT

    /** The target of a stream url fetched as `https://kps<id>@…`, or null for any other url. */
    fun fromFetched(url: HttpUrl): HttpUrl? {
        val match = marker.matchEntire(url.username) ?: return null
        if (url.password.isNotEmpty()) return null
        return url.newBuilder()
            .username("")
            .apply { if (match.groupValues[1] == "h") scheme("http").port(url.port) }
            .build().stripHint()
    }
}

/** Headers of the videos handed out as stream urls, by id. The oldest are dropped. */
internal class StreamHeaders(private val capacity: Int = 256) {
    private val byId = LinkedHashMap<Int, Headers>()
    private var nextId = 0

    @Synchronized
    fun idOf(headers: Headers): Int {
        byId.entries.firstOrNull { it.value == headers }?.let { return it.key }
        if (byId.size >= capacity) byId.remove(byId.keys.first())
        return nextId++.also { byId[it] = headers }
    }

    @Synchronized
    operator fun get(id: Int): Headers? = byId[id]
}

internal object MpvStreams {
    fun open(source: AniSource, uri: String): MPVStreamable {
        val (target, headersId) = MpvStreamUrl.decode(uri) ?: throw IOException("Not a stream url: $uri")
        val headers = headersId?.let { source.streamHeaders[it] } ?: source.headers
        val id = headersId ?: source.streamHeaders.idOf(headers)
        return OkHttpMpvStream(source.client, target, headers) { url ->
            if (source.handlesStream(url)) MpvStreamUrl.encode(url, id) ?: url.toString() else url.toString()
        }
    }
}

/**
 * [target] fetched with [client], so the source's interceptors apply. A playlist is rewritten with
 * [toStreamUrl] and served from memory; anything else is streamed, seeking with Range requests.
 */
internal class OkHttpMpvStream(
    private val client: OkHttpClient,
    private val target: HttpUrl,
    private val headers: Headers,
    private val toStreamUrl: (HttpUrl) -> String,
) : MPVStreamable {
    @Volatile
    private var cancelled = false

    @Volatile
    private var call: Call? = null

    private var response: Response? = null
    private var body: BufferedSource? = null
    private var playlist: ByteArray? = null
    private var position = 0L
    private var size = -1L

    init {
        open(0)
    }

    private fun request(from: Long) = Request.Builder()
        .url(target)
        .headers(headers)
        .apply { if (from > 0) header("Range", "bytes=$from-") }
        .build()

    private fun execute(request: Request): Response {
        if (cancelled) throw IOException("Canceled")
        val call = client.newCall(request).also { call = it }
        // cancel() may have run before call was set
        if (cancelled) call.cancel()
        val response = call.execute()
        if (!response.isSuccessful) {
            response.close()
            throw IOException("HTTP ${response.code} for $target")
        }
        return response
    }

    private fun open(from: Long) {
        closeResponse()
        var response = execute(request(from))
        try {
            if (from == 0L) {
                val rewritten = StreamPipeline.rewritePlaylist(target, response, toStreamUrl) { execute(request(0)) }
                if (rewritten !== response) {
                    playlist = rewritten.use { it.body.bytes() }.also { size = it.size.toLong() }
                    position = 0
                    return
                }
            }
            val source = response.body.source()
            if (response.code == 206) {
                response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()?.let { size = it }
            } else {
                if (size < 0) size = response.body.contentLength()
                // No range support: read up to the position
                source.skip(from)
            }
            this.response = response
            body = source
            position = from
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    override fun read(buffer: ByteBuffer): Int {
        playlist?.let { bytes ->
            val count = minOf(buffer.remaining().toLong(), bytes.size - position).toInt()
            if (count <= 0) return 0
            buffer.put(bytes, position.toInt(), count)
            position += count
            return count
        }
        if (cancelled) throw IOException("Canceled")
        val source = body ?: return 0
        val count = source.read(buffer)
        if (count < 0) return 0
        position += count
        return count
    }

    override fun seek(position: Long): Long {
        if (position < 0) return -1
        if (playlist != null || position == this.position) {
            this.position = position
            return position
        }
        if (size in 0..position) {
            // At or past the end: reads return 0 without a request
            closeResponse()
            this.position = position
            return position
        }
        return try {
            open(position)
            position
        } catch (e: IOException) {
            -1
        }
    }

    override fun size(): Long = size

    override fun cancel() {
        cancelled = true
        call?.cancel()
    }

    override fun close() {
        closeResponse()
    }

    private fun closeResponse() {
        response?.close()
        response = null
        body = null
    }
}
