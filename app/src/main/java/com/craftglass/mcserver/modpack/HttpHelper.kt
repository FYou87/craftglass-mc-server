package com.craftglass.mcserver.modpack

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Shared OkHttp networking helpers providing:
 * - IPv4-preferred DNS resolution with IP-based China DoH fallback (AliDNS 223.5.5.5 + DNSPod 1.12.12.12)
 *   when local Wi-Fi DNS fails to resolve upstream Minecraft/Forge hosts
 * - Automatic encoding of unescaped spaces/brackets in `3xx Location` redirect headers
 *   (fixes MCIM `302 -> cdn.modrinth.com/.../Zombie Invade 100 Days 2.3.mrpack` HTTP 404 bug!)
 * - Automatic multi-mirror to upstream fallback with HTTP `Range: bytes=<len>-` resume (`206`),
 *   HTTP/1.1 fallback on HTTP/2 resets/stalls, and aggregated per-host error reporting
 * - Streaming downloads with progress reporting, retries, and SHA1/SHA256/SHA512 verification
 */
object HttpHelper {

    const val USER_AGENT = "CraftGlass-MCServer/1.0 (https://github.com/craftglass/mcserver)"
    private const val BUFFER_SIZE = 16 * 1024

    fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .dns(ResilientDns())
        .addNetworkInterceptor(SafeRedirectLocationInterceptor)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Builds an HTTP/1.1-only sibling client sharing the same connection pool / DNS for
     * retrying large file downloads when HTTP/2 multiplexing stalls or resets on lossy mobile links.
     */
    private fun http1FallbackClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .build()

    /**
     * Re-encodes unescaped unsafe characters (` `, `[`, `]`, `{`, `}`, `|`, `\`, `^`) in HTTP `3xx`
     * `Location` headers before OkHttp follows the redirect.
     *
     * Live root cause fixed: MCIM (`mod.mcimirror.top`) decodes `%20`/`%5B`/`%5D` in incoming URLs
     * and emits raw spaces/brackets in `Location: https://cdn.modrinth.com/.../Zombie Invade 100 Days 2.3.mrpack`,
     * which Fastly CDN rejects with HTTP 404 unless spaces are percent-encoded (`%20`).
     */
    internal object SafeRedirectLocationInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val response = chain.proceed(chain.request())
            if (response.isRedirect) {
                val rawLocation = response.header("Location")
                if (!rawLocation.isNullOrBlank()) {
                    val sanitized = sanitizeRedirectLocation(rawLocation)
                    if (sanitized != rawLocation) {
                        return response.newBuilder()
                            .header("Location", sanitized)
                            .build()
                    }
                }
            }
            return response
        }
    }

    internal fun sanitizeRedirectLocation(rawLocation: String): String {
        val sb = StringBuilder(rawLocation.length + 16)
        for (ch in rawLocation) {
            when (ch) {
                ' ' -> sb.append("%20")
                '[' -> sb.append("%5B")
                ']' -> sb.append("%5D")
                '{' -> sb.append("%7B")
                '}' -> sb.append("%7D")
                '|' -> sb.append("%7C")
                '^' -> sb.append("%5E")
                '\\' -> sb.append("%5C")
                '"' -> sb.append("%22")
                '<' -> sb.append("%3C")
                '>' -> sb.append("%3E")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    suspend fun getStringWithFallback(
        httpClient: OkHttpClient,
        urls: List<String>,
        retriesPerUrl: Int = 1,
    ): String = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) throw IOException("No candidate URLs provided")
        var lastError: Throwable? = null
        val failureDetails = LinkedHashSet<String>()

        for (url in urls) {
            repeat(retriesPerUrl.coerceAtLeast(1)) { attempt ->
                coroutineContext.ensureActive()
                try {
                    val request = Request.Builder()
                        .url(url)
                        .header("User-Agent", USER_AGENT)
                        .header("Accept", "application/json, */*")
                        .get()
                        .build()

                    httpClient.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw IOException("HTTP ${response.code} from ${extractHost(url)}")
                        }
                        val body = response.body?.string()
                            ?: throw IOException("Empty response body from ${extractHost(url)}")
                        return@withContext body
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    lastError = e
                    failureDetails.add("${extractHost(url)}: ${e.message ?: e.javaClass.simpleName}")
                    if (attempt + 1 < retriesPerUrl) {
                        delay(250L * (attempt + 1))
                    }
                }
            }
        }
        val summary = failureDetails.take(6).joinToString("; ")
        throw IOException(
            "All candidate endpoints failed ($summary)",
            lastError,
        )
    }

    suspend fun downloadFileWithFallback(
        httpClient: OkHttpClient,
        urls: List<String>,
        destination: File,
        expectedSha1: String? = null,
        expectedSha512: String? = null,
        expectedSha256: String? = null,
        maxRetries: Int = 3,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)? = null,
    ): File = withContext(Dispatchers.IO) {
        if (urls.isEmpty()) throw IOException("No download URLs provided for ${destination.name}")

        // Skip re-download if destination already exists and passes hash verification.
        if (destination.isFile && hasExpectedHash(expectedSha1, expectedSha512, expectedSha256)) {
            if (verifyFileHashes(destination, expectedSha1, expectedSha512, expectedSha256)) {
                val len = destination.length()
                onProgress?.invoke(len, len)
                return@withContext destination
            }
        }

        destination.parentFile?.mkdirs()
        val partFile = File(destination.parentFile, "${destination.name}.part")
        var lastError: Throwable? = null
        val failureDetails = LinkedHashSet<String>()
        var useHttp1Fallback = false
        var http1Client: OkHttpClient? = null
        val effectiveRetries = maxRetries.coerceAtLeast(1)

        for (round in 1..effectiveRetries) {
            for (url in urls) {
                coroutineContext.ensureActive()
                val activeClient = if (useHttp1Fallback) {
                    http1Client ?: http1FallbackClient(httpClient).also { http1Client = it }
                } else {
                    httpClient
                }
                try {
                    downloadSingleAttempt(
                        httpClient = activeClient,
                        url = url,
                        partFile = partFile,
                        expectedSha1 = expectedSha1,
                        expectedSha512 = expectedSha512,
                        expectedSha256 = expectedSha256,
                        onProgress = onProgress,
                    )
                    if (destination.exists() && !destination.delete()) {
                        partFile.copyTo(destination, overwrite = true)
                        partFile.delete()
                    } else if (!partFile.renameTo(destination)) {
                        partFile.copyTo(destination, overwrite = true)
                        partFile.delete()
                    }
                    return@withContext destination
                } catch (ce: CancellationException) {
                    partFile.delete()
                    throw ce
                } catch (e: ResetPartialDownloadException) {
                    partFile.delete()
                    lastError = e
                    failureDetails.add("${extractHost(url)}: ${e.message ?: e.javaClass.simpleName}")
                } catch (e: Throwable) {
                    // Keep non-empty partFile across transport drops so the next attempt can HTTP Range resume!
                    if (partFile.length() == 0L) {
                        partFile.delete()
                    }
                    // Switch to HTTP/1.1 after any HTTP/2 stream reset, EOF, or socket timeout on lossy links
                    val errText = "${e.javaClass.simpleName}: ${e.message.orEmpty()}"
                    if (!useHttp1Fallback && (
                            errText.contains("StreamReset", ignoreCase = true) ||
                                errText.contains("EOF", ignoreCase = true) ||
                                errText.contains("Timeout", ignoreCase = true) ||
                                errText.contains("PROTOCOL_ERROR", ignoreCase = true) ||
                                errText.contains("Truncated", ignoreCase = true)
                            )
                    ) {
                        useHttp1Fallback = true
                    }
                    lastError = e
                    failureDetails.add("${extractHost(url)}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            if (round < effectiveRetries) {
                val backoffMs = (400L * round * round).coerceAtMost(4000L)
                delay(backoffMs)
            }
        }

        partFile.delete()
        val summary = failureDetails.take(6).joinToString("; ")
        logWarn("Download failed for ${destination.name}: $summary")
        throw IOException(
            "Failed to download ${destination.name} after $effectiveRetries attempts ($summary)",
            lastError,
        )
    }

    internal fun logWarn(message: String) {
        runCatching {
            android.util.Log.w("CraftGlassModpack", message)
        }
    }

    private class ResetPartialDownloadException(message: String) : IOException(message)

    private suspend fun downloadSingleAttempt(
        httpClient: OkHttpClient,
        url: String,
        partFile: File,
        expectedSha1: String?,
        expectedSha512: String?,
        expectedSha256: String?,
        onProgress: ((bytesRead: Long, totalBytes: Long) -> Unit)?,
    ) {
        val existingBytes = if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L
        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 416) {
                throw ResetPartialDownloadException("HTTP 416 Range Not Satisfiable from ${extractHost(url)}")
            }
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} downloading ${extractHost(url)}")
            }
            val body = response.body ?: throw IOException("Empty download body from ${extractHost(url)}")

            val resumed = existingBytes > 0L && response.code == 206
            val startOffset = if (resumed) existingBytes else 0L
            val contentLength = body.contentLength().coerceAtLeast(-1L)
            val totalBytes = if (resumed) {
                parseTotalLengthFromContentRange(response.header("Content-Range"))
                    ?: if (contentLength >= 0L) startOffset + contentLength else -1L
            } else {
                contentLength
            }

            // Compute hashes inline for fresh downloads; for resumed downloads verify the complete file afterwards.
            val sha1Digest = if (!resumed && !expectedSha1.isNullOrBlank()) MessageDigest.getInstance("SHA-1") else null
            val sha512Digest = if (!resumed && !expectedSha512.isNullOrBlank()) MessageDigest.getInstance("SHA-512") else null
            val sha256Digest = if (!resumed && !expectedSha256.isNullOrBlank()) MessageDigest.getInstance("SHA-256") else null

            val buffer = ByteArray(BUFFER_SIZE)
            var downloaded = startOffset

            body.byteStream().use { input ->
                FileOutputStream(partFile, resumed).use { output ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        sha1Digest?.update(buffer, 0, read)
                        sha512Digest?.update(buffer, 0, read)
                        sha256Digest?.update(buffer, 0, read)
                        downloaded += read
                        onProgress?.invoke(downloaded, totalBytes)
                    }
                    output.flush()
                }
            }

            if (totalBytes > 0L && downloaded < totalBytes) {
                throw IOException("Truncated download from ${extractHost(url)} ($downloaded/$totalBytes bytes)")
            }

            if (resumed && hasExpectedHash(expectedSha1, expectedSha512, expectedSha256)) {
                if (!verifyFileHashes(partFile, expectedSha1, expectedSha512, expectedSha256)) {
                    throw ResetPartialDownloadException("Hash mismatch after Range resume for ${extractHost(url)}")
                }
            } else {
                if (sha1Digest != null) {
                    val actual = sha1Digest.digest().toHexString()
                    if (!actual.equals(expectedSha1!!.trim(), ignoreCase = true)) {
                        throw ResetPartialDownloadException("SHA-1 mismatch for $url (expected $expectedSha1, got $actual)")
                    }
                }
                if (sha512Digest != null) {
                    val actual = sha512Digest.digest().toHexString()
                    if (!actual.equals(expectedSha512!!.trim(), ignoreCase = true)) {
                        throw ResetPartialDownloadException("SHA-512 mismatch for $url")
                    }
                }
                if (sha256Digest != null) {
                    val actual = sha256Digest.digest().toHexString()
                    if (!actual.equals(expectedSha256!!.trim(), ignoreCase = true)) {
                        throw ResetPartialDownloadException("SHA-256 mismatch for $url (expected $expectedSha256, got $actual)")
                    }
                }
            }
        }
    }

    private fun parseTotalLengthFromContentRange(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    fun computeHash(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        val buffer = ByteArray(BUFFER_SIZE)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    private fun extractHost(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: url

    private fun hasExpectedHash(sha1: String?, sha512: String?, sha256: String?): Boolean =
        !sha1.isNullOrBlank() || !sha512.isNullOrBlank() || !sha256.isNullOrBlank()

    private fun verifyFileHashes(
        file: File,
        expectedSha1: String?,
        expectedSha512: String?,
        expectedSha256: String?,
    ): Boolean {
        if (!expectedSha1.isNullOrBlank() &&
            !computeHash(file, "SHA-1").equals(expectedSha1.trim(), ignoreCase = true)
        ) return false
        if (!expectedSha512.isNullOrBlank() &&
            !computeHash(file, "SHA-512").equals(expectedSha512.trim(), ignoreCase = true)
        ) return false
        if (!expectedSha256.isNullOrBlank() &&
            !computeHash(file, "SHA-256").equals(expectedSha256.trim(), ignoreCase = true)
        ) return false
        return true
    }

    private fun ByteArray.toHexString(): String {
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val i = b.toInt() and 0xFF
            sb.append(HEX_CHARS[i ushr 4])
            sb.append(HEX_CHARS[i and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}

/**
 * Resilient OkHttp [Dns] implementation:
 * 1. Tries [Dns.SYSTEM] first and sorts IPv4 ([Inet4Address]) ahead of IPv6 to prevent
 *    broken residential IPv6 blackholes (e.g., CERNET OpenBMCLAPI nodes) from stalling TLS.
 * 2. On [UnknownHostException] for non-local hostnames, falls back to IP-literal China DoH
 *    endpoints (`223.5.5.5` AliDNS and `1.12.12.12` DNSPod) that require zero system DNS.
 */
internal class ResilientDns(
    private val systemDns: Dns = Dns.SYSTEM,
    private val dohEndpoints: List<String> = DEFAULT_DOH_ENDPOINTS,
) : Dns {

    private data class CachedEntry(val addresses: List<InetAddress>, val expiresAtMs: Long)

    private val dohCache = ConcurrentHashMap<String, CachedEntry>()

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val host = hostname.trim()
        try {
            val resolved = systemDns.lookup(host)
            if (resolved.isNotEmpty()) {
                return preferIpv4(resolved)
            }
        } catch (systemError: UnknownHostException) {
            if (isLocalOrLiteral(host)) {
                throw systemError
            }
            val dohResult = resolveViaDoh(host)
            if (dohResult.isNotEmpty()) {
                return dohResult
            }
            throw systemError
        }
        throw UnknownHostException("Unable to resolve host \"$host\"")
    }

    private fun preferIpv4(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val ipv4 = ArrayList<InetAddress>(addresses.size)
        val other = ArrayList<InetAddress>()
        for (addr in addresses) {
            if (addr is Inet4Address) ipv4.add(addr) else other.add(addr)
        }
        return if (ipv4.isEmpty() || other.isEmpty()) addresses else ipv4 + other
    }

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        dohCache[hostname]?.takeIf { it.expiresAtMs > now }?.let { return it.addresses }

        val encoded = URLEncoder.encode(hostname, StandardCharsets.UTF_8.name())
        for (endpoint in dohEndpoints) {
            val resolved = runCatching {
                val req = Request.Builder()
                    .url("$endpoint?name=$encoded&type=A")
                    .header("Accept", "application/dns-json")
                    .header("User-Agent", HttpHelper.USER_AGENT)
                    .get()
                    .build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty()
                    parseDohJsonIpv4(body)
                }
            }.getOrDefault(emptyList())

            if (resolved.isNotEmpty()) {
                dohCache[hostname] = CachedEntry(resolved, now + DOH_CACHE_TTL_MS)
                return resolved
            }
        }
        return emptyList()
    }

    internal fun parseDohJsonIpv4(json: String): List<InetAddress> {
        if (json.isBlank()) return emptyList()
        val root = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return emptyList()
        val answers = root.getAsJsonArray("Answer") ?: return emptyList()
        val result = ArrayList<InetAddress>()
        for (el in answers) {
            if (!el.isJsonObject) continue
            val obj = el.asJsonObject
            if (obj.optInt("type", -1) != 1) continue // Type A (IPv4)
            val ip = obj.optString("data").trim()
            if (IPV4_REGEX.matches(ip)) {
                runCatching { InetAddress.getByName(ip) }.getOrNull()?.let { result.add(it) }
            }
        }
        return result
    }

    private fun isLocalOrLiteral(host: String): Boolean {
        val lower = host.lowercase()
        return lower == "localhost" ||
            lower.endsWith(".local") ||
            lower == "::1" ||
            IPV4_REGEX.matches(lower) ||
            lower.contains(':')
    }

    companion object {
        private const val DOH_CACHE_TTL_MS = 5 * 60 * 1000L
        private val IPV4_REGEX = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        val DEFAULT_DOH_ENDPOINTS = listOf(
            "https://223.5.5.5/resolve",
            "https://1.12.12.12/resolve",
        )
    }
}
