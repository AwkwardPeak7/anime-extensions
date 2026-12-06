package keiyoushi.source

import android.util.Log
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import java.io.InputStream
import java.nio.ByteBuffer

internal object AppFeatures {
    /** Animiru's mpv opens `okhttp://` urls through the source (extensions-lib 18). */
    val animiruMpvStreams: Boolean by lazy {
        try {
            AnimeHttpSource::class.java.getMethod("createMPVStreamFactory")
            val streamable = Class.forName("eu.kanade.tachiyomi.animesource.model.MPVStreamable", false, AnimeHttpSource::class.java.classLoader)
            streamable.getMethod("read", ByteBuffer::class.java)
            streamable.getMethod("seek", Long::class.javaPrimitiveType)
            listOf("size", "cancel", "close").forEach { streamable.getMethod(it) }
            true
        } catch (_: ReflectiveOperationException) {
            false
        }
    }

    private val isLib17: Boolean by lazy {
        runCatching { AnimeHttpSource::class.java.getMethod("createHttpServer") }.isSuccess
    }

    // Animiru release builds strip NanoHTTPD unless they keep fi.iki.elonen.**
    val animiruHttpServer: Boolean by lazy {
        isLib17 && try {
            val loader = AnimeHttpSource::class.java.classLoader
            fun type(name: String) = Class.forName(name, false, loader)
            val nanoHttpd = type("fi.iki.elonen.NanoHTTPD")
            val session = type("fi.iki.elonen.NanoHTTPD\$IHTTPSession")
            val status = type("fi.iki.elonen.NanoHTTPD\$Response\$IStatus")
            listOf("getUri", "getMethod", "getHeaders", "getQueryParameterString", "getParameters").forEach { session.getMethod(it) }
            listOf("getDescription", "getRequestStatus").forEach { status.getMethod(it) }
            val response = type("fi.iki.elonen.NanoHTTPD\$Response")
            response.getMethod("addHeader", String::class.java, String::class.java)
            response.getMethod("setGzipEncoding", Boolean::class.javaPrimitiveType)
            nanoHttpd.getMethod("newFixedLengthResponse", status, String::class.java, String::class.java)
            type("fi.iki.elonen.NanoHTTPD\$Response\$Status").getField("FORBIDDEN")
            nanoHttpd.getMethod("newChunkedResponse", status, String::class.java, InputStream::class.java)
            nanoHttpd.getMethod("newFixedLengthResponse", status, String::class.java, InputStream::class.java, Long::class.javaPrimitiveType)
            true
        } catch (e: ReflectiveOperationException) {
            Log.w("AniSource", "App HttpServer unusable, using own proxy", e)
            false
        }
    }
}
