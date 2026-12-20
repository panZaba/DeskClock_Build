package pl.msoltysiak.deskclock

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

/** Osobna sieć radia. Nie korzysta z konfiguracji i certyfikatów OTA. */
object RadioNetwork {
    const val USER_AGENT = "DeskClock/${BuildConfig.VERSION_NAME} (Android internet radio; pl.msoltysiak.deskclock)"
    private const val MAX_REDIRECTS = 6
    private const val MAX_JSON_BYTES = 1024 * 1024
    private const val MAX_PLAYLIST_BYTES = 64 * 1024
    private const val MAX_FAVICON_BYTES = 512 * 1024

    data class Validation(val ok: Boolean, val resolvedUrl: String, val detail: String = "")

    private val radioBrowserHosts = listOf(
        "all.api.radio-browser.info",
        "de1.api.radio-browser.info",
        "nl1.api.radio-browser.info",
        "at1.api.radio-browser.info",
        "fi1.api.radio-browser.info"
    )

    fun isHttpUrl(value: String): Boolean = try {
        val url = URL(value.trim())
        (url.protocol.equals("http", true) || url.protocol.equals("https", true)) && url.host.isNotBlank()
    } catch (_: Exception) {
        false
    }

    /** Wyszukiwanie po nazwie; katalog nie wymaga klucza, ale wymaga opisowego User-Agent. */
    fun searchStations(query: String): List<RadioStation> {
        val clean = query.trim()
        if (clean.length < 2) return emptyList()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        var last: Exception? = null
        var answered = false
        for (host in radioBrowserHosts) {
            val result = ArrayList<RadioStation>()
            val streams = HashSet<String>()
            val endpoints = listOf(
                // nameExact=false jest istotne dla krótkich fraz, np. „Eska”.
                "https://$host/json/stations/search?name=$encoded&nameExact=false&hidebroken=true&order=votes&reverse=true&limit=60",
                "https://$host/json/stations/byname/${encoded.replace("+", "%20")}?hidebroken=true&order=votes&reverse=true&limit=60"
            )
            for (url in endpoints) {
                try {
                    val json = readText(url, "application/json", MAX_JSON_BYTES)
                    answered = true
                    appendStations(JSONArray(json), result, streams)
                    if (result.size >= 24) break
                } catch (e: Exception) {
                    last = e
                    Diag.log("Radio Browser $host: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            if (result.isNotEmpty()) return result.take(24)
        }
        if (answered) return emptyList()
        throw IOException(last?.message ?: "Katalog stacji jest chwilowo niedostępny", last)
    }

    private fun appendStations(source: JSONArray, result: MutableList<RadioStation>, streams: MutableSet<String>) {
        for (index in 0 until source.length()) {
            val item = source.optJSONObject(index) ?: continue
            if (item.optInt("lastcheckok", 1) != 1) continue
            val name = item.optString("name").trim().replace(Regex("\\s+"), " ").take(80)
            val stream = item.optString("url_resolved").trim().ifBlank { item.optString("url").trim() }
            val favicon = item.optString("favicon").trim().takeIf { isHttpUrl(it) }.orEmpty()
            if (name.isBlank() || !isHttpUrl(stream) || !streams.add(stream)) continue
            val id = item.optString("stationuuid").trim().ifBlank { RadioStation.stableId(name, stream) }
            result += RadioStation(id, name, stream, favicon)
            if (result.size >= 24) return
        }
    }

    /**
     * Radio Browser przechowuje różne adresy/formaty tej samej rozgłośni jako
     * osobne rekordy. Zwracamy wszystkie unikalne strumienie o tej samej nazwie,
     * z rekordem wybranym przez użytkownika na początku listy.
     */
    fun searchStreams(station: RadioStation): List<RadioStation> {
        val wanted = normalizedName(station.name)
        val candidates = ArrayList<RadioStation>()
        candidates += station
        val additional = try { searchStations(station.name) } catch (e: Exception) {
            Diag.log("Lista streamów ${station.name}: ${e.message}")
            emptyList()
        }
        candidates += additional.filter {
            val name = normalizedName(it.name)
            name == wanted || name.startsWith(wanted) || wanted.startsWith(name)
        }
        val urls = HashSet<String>()
        return candidates.filter { isHttpUrl(it.streamUrl) && urls.add(it.streamUrl) }.take(20)
    }

    private fun normalizedName(value: String): String = value.lowercase(Locale.getDefault())
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /**
     * Przed zapisaniem stacji otwieramy adres, przechodzimy przez przekierowania i
     * sprawdzamy typ danych albo nagłówek listy/strumienia. Playlisty PLS/M3U są
     * rozwijane do pierwszego prawidłowego adresu.
     */
    fun validateStream(value: String): Validation = validateStream(value.trim(), 0)

    private fun validateStream(value: String, playlistDepth: Int): Validation {
        if (!isHttpUrl(value)) return Validation(false, value, "Nieprawidłowy adres HTTP/HTTPS")
        if (playlistDepth > 2) return Validation(false, value, "Zbyt wiele zagnieżdżonych playlist")
        var connection: HttpURLConnection? = null
        return try {
            connection = open(value, "audio/*,application/vnd.apple.mpegurl,application/x-mpegurl,audio/x-scpls,*/*")
            val resolved = connection.url.toString()
            val contentType = connection.contentType.orEmpty().substringBefore(';').lowercase(Locale.US)
            if (contentType.startsWith("audio/") && !contentType.contains("mpegurl") && !contentType.contains("scpls")) {
                return Validation(true, resolved)
            }
            val bytes = readLimited(connection, MAX_PLAYLIST_BYTES)
            val text = bytes.toString(Charsets.UTF_8)
            val lowerUrl = resolved.substringBefore('?').lowercase(Locale.US)
            val looksPlaylist = contentType.contains("mpegurl") || contentType.contains("scpls") ||
                lowerUrl.endsWith(".m3u") || lowerUrl.endsWith(".m3u8") || lowerUrl.endsWith(".pls") ||
                text.startsWith("#EXTM3U", ignoreCase = true) || text.contains("File1=", ignoreCase = true)
            if (looksPlaylist) {
                if (lowerUrl.endsWith(".m3u8") || contentType.contains("vnd.apple.mpegurl") || text.contains("#EXT-X-")) {
                    if (text.contains("#EXTM3U")) Validation(true, resolved)
                    else Validation(false, resolved, "Odpowiedź nie jest prawidłową playlistą HLS")
                } else {
                    val nested = firstPlaylistUrl(text, resolved)
                        ?: return Validation(false, resolved, "Playlista nie zawiera adresu strumienia")
                    validateStream(nested, playlistDepth + 1)
                }
            } else if (looksLikeAudio(bytes)) {
                Validation(true, resolved)
            } else {
                Validation(false, resolved, "Serwer nie zwrócił rozpoznawalnego strumienia audio")
            }
        } catch (e: Exception) {
            Validation(false, value, e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    fun loadFavicon(url: String): Bitmap? {
        if (!isHttpUrl(url)) return null
        var connection: HttpURLConnection? = null
        return try {
            connection = open(url, "image/*")
            val type = connection.contentType.orEmpty().lowercase(Locale.US)
            if (!type.startsWith("image/") || type.contains("svg")) return null
            val bytes = readLimited(connection, MAX_FAVICON_BYTES)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun readText(url: String, accept: String, limit: Int): String {
        val connection = open(url, accept)
        return try { readLimited(connection, limit).toString(Charsets.UTF_8) } finally { connection.disconnect() }
    }

    private fun open(initialUrl: String, accept: String): HttpURLConnection {
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            val parsed = URL(current)
            if (parsed.protocol != "http" && parsed.protocol != "https") throw IOException("Dozwolone są tylko adresy HTTP/HTTPS")
            val connection = parsed.openConnection() as HttpURLConnection
            if (connection is HttpsURLConnection) RadioTls.socketFactory()?.let { connection.sslSocketFactory = it }
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", accept)
            connection.setRequestProperty("Icy-MetaData", "0")
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank() || redirectIndex >= MAX_REDIRECTS) throw IOException("Zbyt wiele przekierowań")
                current = URL(parsed, location).toString()
            } else {
                if (code !in 200..299) {
                    connection.disconnect()
                    throw IOException("HTTP $code")
                }
                return connection
            }
        }
        throw IOException("Nie udało się otworzyć adresu")
    }

    private fun readLimited(connection: HttpURLConnection, limit: Int): ByteArray {
        val expected = connection.contentLength
        if (expected > limit) throw IOException("Odpowiedź jest zbyt duża")
        val output = ByteArrayOutputStream(minOf(if (expected > 0) expected else 8192, limit))
        val buffer = ByteArray(4096)
        connection.inputStream.use { input ->
            while (output.size() < limit) {
                val read = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
                if (read < 0) break
                output.write(buffer, 0, read)
                // Do rozpoznania strumienia wystarczy początek; nie czekamy na nieskończone radio.
                if (output.size() >= 16 * 1024 && connection.contentLength < 0) break
            }
        }
        if (output.size() >= limit && connection.contentLength > limit) throw IOException("Odpowiedź jest zbyt duża")
        return output.toByteArray()
    }

    private fun firstPlaylistUrl(text: String, base: String): String? {
        val candidates = ArrayList<String>()
        text.lineSequence().map { it.trim() }.forEach { line ->
            when {
                line.startsWith("File", true) && line.contains('=') -> candidates += line.substringAfter('=').trim()
                line.isNotBlank() && !line.startsWith('#') -> candidates += line
            }
        }
        return candidates.firstNotNullOfOrNull { candidate ->
            try { URL(URL(base), candidate).toString().takeIf { isHttpUrl(it) } } catch (_: Exception) { null }
        }
    }

    private fun looksLikeAudio(bytes: ByteArray): Boolean {
        if (bytes.size < 3) return false
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
        if (bytes.size >= 4) {
            val magic = bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII)
            if (magic == "OggS" || magic == "fLaC" || magic == "RIFF") return true
        }
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xE0) == 0xE0
    }
}

/** W Androidzie 4.4 TLS 1.2 istnieje, lecz nie jest domyślnie aktywny. */
object RadioTls {
    @Volatile private var installed = false

    private val legacyFactory: SSLSocketFactory? by lazy {
        if (Build.VERSION.SDK_INT >= 21) null else try {
            val context = SSLContext.getInstance("TLSv1.2")
            context.init(null, null, null)
            Tls12SocketFactory(context.socketFactory)
        } catch (e: Exception) {
            Diag.log("Radio TLS 1.2: ${e.message}")
            null
        }
    }

    /** Stare Androidy: wspólne zaufanie aplikacji (z dołączonymi certyfikatami głównymi). */
    fun socketFactory(): SSLSocketFactory? = AppTls.legacyFactory() ?: legacyFactory

    /** ExoPlayer 2.x używa HttpURLConnection, więc na API 19 włączamy TLS 1.2 procesowo. */
    fun installForLegacyIfNeeded() {
        if (Build.VERSION.SDK_INT >= 21 || installed) return
        synchronized(this) {
            if (installed) return
            // AppTls.install (App.onCreate) ustawia już fabrykę domyślną; to tylko zapas.
            if (AppTls.legacyFactory() == null) legacyFactory?.let { HttpsURLConnection.setDefaultSSLSocketFactory(it) }
            installed = true
        }
    }
}
