package pl.msoltysiak.deskclock

import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * Sieć używana wyłącznie przez OTA. Łączy systemowy magazyn CA z kilkoma
 * zaufanymi certyfikatami głównymi zapisanymi w aplikacji, co pomaga na
 * Androidzie 4.4 z nieaktualnym magazynem certyfikatów.
 */
object UpdateNetwork {
    private const val MAX_REDIRECTS = 5
    private const val MAX_JSON_BYTES = 128 * 1024
    private const val MAX_DOCUMENT_BYTES = 512 * 1024

    private val allowedHosts = setOf(
        "raw.githubusercontent.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    fun getText(context: Context, url: String): String {
        return readText(context, url, "application/json", MAX_JSON_BYTES, "Plik update.json jest zbyt duży")
    }

    fun getDocumentText(context: Context, url: String): String {
        return readText(context, url, "text/plain,text/markdown;q=0.9,*/*;q=0.5", MAX_DOCUMENT_BYTES,
            "Dokument jest zbyt duży", 8_000, 12_000)
    }

    private fun readText(
        context: Context,
        url: String,
        accept: String,
        limit: Int,
        tooLarge: String,
        connectTimeout: Int = 20_000,
        readTimeout: Int = 60_000
    ): String {
        val connection = open(context, url, accept, connectTimeout, readTimeout)
        try {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            connection.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > limit) throw IOException(tooLarge)
                    out.write(buffer, 0, read)
                }
            }
            return out.toString("UTF-8")
        } finally {
            connection.disconnect()
        }
    }

    fun downloadAndVerify(
        context: Context,
        url: String,
        destination: File,
        expectedSha256: String,
        onProgress: (Int) -> Unit
    ) {
        val connection = open(context, url, "application/vnd.android.package-archive")
        val part = File(destination.parentFile, destination.name + ".part")
        part.delete()
        try {
            val expectedLength = connection.contentLength.toLong()
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            var lastPercent = -1
            connection.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        copied += read
                        val percent = if (expectedLength > 0) {
                            ((copied * 100L) / expectedLength).toInt().coerceIn(0, 100)
                        } else -1
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                        }
                    }
                    output.fd.sync()
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                throw IOException("SHA-256 pobranego APK nie zgadza się z update.json")
            }
            destination.delete()
            if (!part.renameTo(destination)) {
                part.copyTo(destination, overwrite = true)
                part.delete()
            }
            onProgress(100)
        } catch (e: Exception) {
            part.delete()
            throw e
        } finally {
            connection.disconnect()
        }
    }

    private fun open(
        context: Context,
        initialUrl: String,
        accept: String,
        connectTimeout: Int = 20_000,
        readTimeout: Int = 60_000
    ): HttpsURLConnection {
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) { redirect ->
            val parsed = URL(current)
            if (parsed.protocol != "https" || parsed.host.lowercase() !in allowedHosts) {
                throw IOException("Niedozwolony adres OTA: $current")
            }
            val connection = parsed.openConnection() as? HttpsURLConnection
                ?: throw IOException("OTA wymaga HTTPS")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeout
            connection.readTimeout = readTimeout
            connection.useCaches = false
            connection.sslSocketFactory = socketFactory(context.applicationContext)
            connection.setRequestProperty("User-Agent", "DeskClock/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE})")
            connection.setRequestProperty("Accept", accept)
            val code = connection.responseCode
            if (code in 300..399) {
                val next = connection.getHeaderField("Location")
                connection.disconnect()
                if (redirect >= MAX_REDIRECTS || next.isNullOrBlank()) {
                    throw IOException("Zbyt wiele przekierowań OTA")
                }
                current = URL(parsed, next).toString()
            } else {
                if (code !in 200..299) {
                    val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    connection.disconnect()
                    throw IOException("HTTP $code ${detail.take(160)}")
                }
                return connection
            }
        }
        throw IOException("Nie udało się otworzyć adresu OTA")
    }

    /** Wspólne zaufanie aplikacji: system + dołączone certyfikaty główne (AppTls). */
    private fun socketFactory(context: Context): SSLSocketFactory = AppTls.factory(context)
}
