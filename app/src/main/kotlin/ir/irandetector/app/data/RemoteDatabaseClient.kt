package ir.irandetector.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Optional database updater.
 *
 * Deliberately implemented on top of [HttpURLConnection] instead of OkHttp/Retrofit:
 * a one-shot, user triggered GET does not justify ~1 MB of libraries in an app
 * whose primary optimisation goal is APK size and memory use.
 *
 * The endpoint is user configurable (Settings -> Database -> Update source) and the
 * app ships with **no** hardcoded URL, so there is no pretending that a server
 * exists. Users can paste the URL of a published `detection_db.json`.
 *
 * Only `https://` URLs are accepted: the manifest declares no cleartext opt-in
 * (so plain http would fail on Android 9+ anyway), and a trust database must
 * never be downgradeable to an unauthenticated channel. Downloading only
 * fetches text; applying it is [DetectionRepository.applyRemotePayload]'s job.
 */
@Singleton
class RemoteDatabaseClient @Inject constructor() {

    suspend fun fetch(url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val trimmed = url.trim()
            require(trimmed.startsWith("https://")) {
                "Update URL must start with https:// (plain http:// is not allowed)"
            }
            val parsed = URL(trimmed)
            require(!parsed.host.isNullOrBlank()) { "Update URL has no host" }
            val connection = (parsed.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "IranianAppDetector/1.0 (database update)")
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw IOException("Server responded with HTTP $code")
                }
                val length = connection.contentLengthLong
                if (length > MAX_BYTES) {
                    throw IOException("Payload too large ($length bytes, limit $MAX_BYTES)")
                }
                // Limit counted in raw bytes, not decoded chars: a Persian-heavy
                // UTF-8 payload is ~2 bytes per char and must not slip past.
                val bytes = connection.inputStream.use { stream ->
                    val out = ByteArrayOutputStream(8 * 1024)
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_BYTES) {
                            throw IOException("Payload exceeds limit ($MAX_BYTES bytes)")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
                val body = String(bytes, Charsets.UTF_8)
                if (body.isBlank()) throw IOException("Server returned an empty body")
                body
            } finally {
                connection.disconnect()
            }
        }
    }

    private companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
    }
}
