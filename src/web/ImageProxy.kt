package com.fantamomo.slack.cia.web

import com.fantamomo.slack.cia.insignia.Insignia
import com.fantamomo.slack.cia.insignia.InsigniaService
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import okhttp3.Dns
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.net.*
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

// this class proxies every image that we use in the web app
// we do this so that we don't leak ip addresses from users to the hosts of the images
// we would also recommend to not use the public addresses of images from the internet,
// we recommend downloading them and hosting them on trusted server or CDNs
object ImageProxy {
    private val logger = LoggerFactory.getLogger(ImageProxy::class.java)

    private const val MAX_BYTES = 5L * 1024 * 1024
    private const val MAX_REDIRECTS = 3
    private const val CACHE_BYTES = 48L * 1024 * 1024
    private val FRESH = 6.hours
    private val FAILED = 5.minutes

    class Image(val bytes: ByteArray, val type: ContentType)

    class ImageException(message: String) : Exception(message)

    private object PublicOnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = InetAddress.getAllByName(hostname).toList()
            // if the server returns at least one private address, we refuse to connect
            // (no normal provider returns private addresses)
            if (all.isEmpty() || all.any { !isPublic(it) }) throw UnknownHostException("$hostname does not resolve to a public address")
            return all
        }
    }

    private val client = HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 5.seconds.inWholeMilliseconds
            socketTimeoutMillis = 10.seconds.inWholeMilliseconds
            requestTimeoutMillis = 15.seconds.inWholeMilliseconds
        }
        engine {
            config {
                dns(PublicOnlyDns)
                proxy(Proxy.NO_PROXY)
                followRedirects(false)
                followSslRedirects(false)
                retryOnConnectionFailure(false)
            }
        }
    }

    // downloads [url] and returns it as an image but only if it is a real image, throws ImageException otherwise
    suspend fun fetch(url: String): Image {
        var current = checkedUrl(url)
        repeat(MAX_REDIRECTS + 1) {
            // a redirect gives the next url, anything else ends here
            val result: Any = client.prepareGet(current) {
                header(HttpHeaders.Accept, "image/png,image/jpeg,image/gif,image/webp")
                header(HttpHeaders.UserAgent, "insignia-image-proxy")
            }.execute { response ->
                if (response.status.value in 300..399) {
                    val location = response.headers[HttpHeaders.Location] ?: throw ImageException("redirect without a location")
                    return@execute checkedUrl(URLBuilder(current).takeFrom(location).buildString())
                }
                if (response.status != HttpStatusCode.OK) throw ImageException("answered ${response.status}")
                val length = response.contentLength()
                if (length != null && length > MAX_BYTES) throw ImageException("too big ($length bytes)")
                val bytes = response.bodyAsChannel().readAtMost(MAX_BYTES)
                val type = sniff(bytes) ?: throw ImageException("not a PNG, JPEG, GIF or WebP picture")
                Image(bytes, type)
            }
            if (result is Image) return result
            current = result as String
        }
        throw ImageException("too many redirects")
    }

    private suspend fun checkedUrl(raw: String): String {
        val url = runCatching { Url(raw) }.getOrNull() ?: throw ImageException("not a valid url")
        if (url.protocol != URLProtocol.HTTPS) throw ImageException("only https is allowed")
        if (url.port != 443) throw ImageException("only the default https port is allowed")
        if (url.user != null || url.password != null) throw ImageException("urls with credentials are not allowed")
        if (url.host.isBlank()) throw ImageException("no host")
        try {
            withContext(Dispatchers.IO) { PublicOnlyDns.lookup(url.host.removePrefix("[").removeSuffix("]")) }
        } catch (e: UnknownHostException) {
            throw ImageException(e.message ?: "unknown host")
        }
        return url.toString()
    }

    private suspend fun ByteReadChannel.readAtMost(limit: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = readAvailable(buffer, 0, buffer.size)
            if (read == -1) break
            if (out.size() + read > limit) throw ImageException("too big (over $limit bytes)")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun sniff(b: ByteArray): ContentType? {
        fun at(offset: Int, vararg sig: Int) = b.size >= offset + sig.size && sig.indices.all { b[offset + it] == sig[it].toByte() }
        return when {
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> ContentType.Image.PNG
            at(0, 0xFF, 0xD8, 0xFF) -> ContentType.Image.JPEG
            at(0, 0x47, 0x49, 0x46, 0x38, 0x37, 0x61) || at(0, 0x47, 0x49, 0x46, 0x38, 0x39, 0x61) -> ContentType.Image.GIF
            at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> ContentType("image", "webp")
            else -> null
        }
    }

    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val b = address.address.map { it.toInt() and 0xFF }
        return when (address) {
            is Inet4Address -> isPublicV4(b)
            is Inet6Address -> when {
                b[0] and 0xFE == 0xFC -> false // fc00::/7 unique local
                b[0] == 0xFE && b[1] and 0xC0 == 0xC0 -> false // fec0::/10 old site local
                b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && b[3] == 0xB8 -> false // 2001:db8::/32 documentation
                b[0] == 0x20 && b[1] == 0x02 -> isPublicV4(b.subList(2, 6)) // 6to4 carries an ipv4 address
                b.subList(0, 12) == listOf(0, 0x64, 0xFF, 0x9B, 0, 0, 0, 0, 0, 0, 0, 0) -> isPublicV4(b.subList(12, 16)) // NAT64
                b.subList(0, 10).all { it == 0 } && b[10] == 0xFF && b[11] == 0xFF -> isPublicV4(b.subList(12, 16)) // v4 mapped
                b.subList(0, 12).all { it == 0 } -> false // v4 compatible, ::, ::1
                else -> true
            }
            else -> false
        }
    }

    private fun isPublicV4(b: List<Int>): Boolean = when {
        b[0] == 0 || b[0] == 10 || b[0] == 127 -> false
        b[0] == 100 && b[1] in 64..127 -> false // CGNAT, also used by Tailscale
        b[0] == 169 && b[1] == 254 -> false // link local, cloud metadata
        b[0] == 172 && b[1] in 16..31 -> false
        b[0] == 192 && b[1] == 168 -> false
        b[0] == 192 && b[1] == 0 && b[2] in setOf(0, 2) -> false
        b[0] == 198 && b[1] in 18..19 -> false // benchmarking
        b[0] == 198 && b[1] == 51 && b[2] == 100 -> false
        b[0] == 203 && b[1] == 0 && b[2] == 113 -> false
        b[0] >= 224 -> false // multicast, reserved, broadcast
        else -> true
    }

    private class Entry(val url: String, val image: Image?, val at: TimeSource.Monotonic.ValueTimeMark) {
        val size get() = image?.bytes?.size?.toLong() ?: 0L
        fun fresh() = at.elapsedNow() < if (image != null) FRESH else FAILED
    }

    private val cache = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {}
    private var cachedBytes = 0L
    private val inFlight = ConcurrentHashMap<String, Deferred<Image?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun cached(id: String, url: String): Entry? = synchronized(cache) {
        cache[id]?.takeIf { it.url == url && it.fresh() }
    }

    private fun store(id: String, entry: Entry) = synchronized(cache) {
        cache.put(id, entry)?.let { cachedBytes -= it.size }
        cachedBytes += entry.size
        val iterator = cache.entries.iterator()
        while (cachedBytes > CACHE_BYTES && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key == id) continue
            cachedBytes -= eldest.value.size
            iterator.remove()
        }
    }

    private suspend fun imageOf(insignia: Insignia): Image? {
        val url = insignia.imageUrl
        cached(insignia.id, url)?.let { return it.image }
        val key = insignia.id + "\n" + url
        val job = inFlight.computeIfAbsent(key) {
            scope.async {
                val image = try {
                    fetch(url)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("Picture of insignia {} ({}) not served: {}", insignia.id, url, e.message ?: e.javaClass.simpleName)
                    null
                }
                store(insignia.id, Entry(url, image, TimeSource.Monotonic.markNow()))
                image
            }.also { it.invokeOnCompletion {
                @Suppress("DeferredResultUnused")
                inFlight.remove(key)
            } }
        }
        return job.await()
    }

    private fun version(url: String) =
        MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).take(6).joinToString("") { "%02x".format(it) }

    fun url(insignia: Insignia): String =
        if (insignia.imageUrl.startsWith("https://")) "/img/insignia/${insignia.id.encodeURLPathPart()}?v=${version(insignia.imageUrl)}"
        else insignia.imageUrl // data: pictures of the local test data

    fun Route.imageRoutes() {
        get("/img/insignia/{id}") {
            val id = call.parameters["id"].orEmpty()
            if (id.isEmpty() || id.length > 64) return@get call.respond(HttpStatusCode.NotFound)
            val insignia = InsigniaService.find(id)
            if (insignia == null || !insignia.imageUrl.startsWith("https://")) return@get call.respond(HttpStatusCode.NotFound)
            val image = imageOf(insignia) ?: return@get call.respond(HttpStatusCode.NotFound)

            val headers = call.response.headers
            val current = call.request.queryParameters["v"] == version(insignia.imageUrl)
            headers.append(HttpHeaders.CacheControl, if (current) "public, max-age=604800, immutable" else "public, max-age=300")
            headers.append(HttpHeaders.ContentDisposition, "inline")
            call.respondBytes(image.bytes, image.type)
        }
    }
}
