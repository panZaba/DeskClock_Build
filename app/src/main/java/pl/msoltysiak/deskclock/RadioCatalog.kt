package pl.msoltysiak.deskclock

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Pozycja katalogu: jedna nazwa rozgłośni (z krajem) i wszystkie jej działające streamy.
 * Radio Browser przechowuje różne strumienie tej samej stacji jako osobne rekordy — tu są zgrupowane.
 */
data class CatalogEntry(
    val name: String,
    val country: String,
    val streams: List<String>,
    val favicon: String,
    val key: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("n", name)
        put("c", country)
        put("u", JSONArray(streams))
        put("f", favicon)
    }
}

/**
 * Katalog stacji dla panelu radia i strony WWW.
 * 1) Polskie stacje: jedna lista pobierana po otwarciu katalogu, trzymana w pliku (odświeżana co 7 dni)
 *    i filtrowana lokalnie na każdą literę („*wpis*”, bez wielkości liter i polskich znaków).
 * 2) Cały świat: zapytanie do Radio Browser o fragment nazwy, z limitem wyników.
 * Parsowanie strumieniowe (JsonReader) — bez budowania wielkich obiektów JSON w pamięci starego tabletu.
 */
object RadioCatalog {
    private const val CACHE_FILE = "radio_catalog_pl_v1.json"
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private const val MAX_DOWNLOAD_BYTES = 8L * 1024 * 1024
    private const val MAX_WORLD_BYTES = 2L * 1024 * 1024
    private const val PL_LIMIT = 2500
    private const val WORLD_LIMIT = 150
    private const val MAX_STREAMS_PER_ENTRY = 12

    private val hosts = listOf(
        "all.api.radio-browser.info",
        "de1.api.radio-browser.info",
        "nl1.api.radio-browser.info",
        "at1.api.radio-browser.info",
        "fi1.api.radio-browser.info"
    )
    private val LOCK = Any()
    @Volatile private var polish: List<CatalogEntry>? = null

    /** Zwraca listę polskich stacji (z pamięci, z pliku albo z sieci). Wywoływać poza wątkiem UI. */
    fun polishStations(context: Context): List<CatalogEntry> = synchronized(LOCK) {
        val file = File(context.filesDir, CACHE_FILE)
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < MAX_AGE_MS
        polish?.let { if (fresh || !file.exists()) return@synchronized it }
        if (fresh) {
            readCache(file)?.let { polish = it; return@synchronized it }
        }
        try {
            val downloaded = download(PL_LIMIT, "countrycode=PL", MAX_DOWNLOAD_BYTES)
            if (downloaded.isNotEmpty()) {
                writeCache(file, downloaded)
                polish = downloaded
                return@synchronized downloaded
            }
        } catch (e: Exception) {
            Diag.log("Katalog PL: ${e.javaClass.simpleName}: ${e.message}")
            // Stary plik jest lepszy niż nic, gdy sieć chwilowo nie działa.
            readCache(file)?.let { polish = it; return@synchronized it }
            throw e
        }
        readCache(file)?.also { polish = it } ?: emptyList()
    }

    /** Wyszukiwanie fragmentu nazwy w całym katalogu. */
    fun searchWorld(query: String): List<CatalogEntry> {
        val clean = query.trim().take(60)
        if (clean.length < 2) return emptyList()
        val q = "name=" + URLEncoder.encode(clean, "UTF-8") + "&nameExact=false"
        return download(WORLD_LIMIT, q, MAX_WORLD_BYTES)
    }

    /** Klucz do filtrowania: małe litery, bez znaków diakrytycznych (ł→l), same litery/cyfry i spacje. */
    fun normalize(value: String): String {
        val lower = value.lowercase(Locale.ROOT).replace('ł', 'l')
        val stripped = Normalizer.normalize(lower, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        return stripped.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    }

    fun filter(entries: List<CatalogEntry>, query: String): List<CatalogEntry> {
        val q = normalize(query)
        if (q.isEmpty()) return entries
        return entries.filter { it.key.contains(q) }
    }

    fun countryName(code: String): String = try {
        if (code.isBlank()) "" else Locale("", code).getDisplayCountry(Locale.getDefault()).ifBlank { code }
    } catch (_: Exception) { code }

    private fun download(limit: Int, filter: String, maxBytes: Long): List<CatalogEntry> {
        var last: Exception? = null
        for (host in hosts) {
            val url = "https://$host/json/stations/search?$filter&hidebroken=true&order=votes&reverse=true&limit=$limit"
            var connection: HttpURLConnection? = null
            try {
                connection = open(url)
                return parse(LimitedInputStream(connection.inputStream, maxBytes))
            } catch (e: Exception) {
                last = e
                Diag.log("Katalog $host: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }
        throw IOException(last?.message ?: "Katalog stacji jest chwilowo niedostępny", last)
    }

    private fun open(url: String): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        if (connection is HttpsURLConnection) RadioTls.socketFactory()?.let { connection.sslSocketFactory = it }
        connection.connectTimeout = 12_000
        connection.readTimeout = 25_000
        connection.useCaches = false
        connection.setRequestProperty("User-Agent", RadioNetwork.USER_AGENT)
        connection.setRequestProperty("Accept", "application/json")
        val code = connection.responseCode
        if (code !in 200..299) {
            connection.disconnect()
            throw IOException("HTTP $code")
        }
        return connection
    }

    /** Strumieniowe czytanie tablicy stacji i grupowanie po (nazwa, kraj). */
    private fun parse(input: InputStream): List<CatalogEntry> {
        val groups = LinkedHashMap<String, MutableEntry>()
        JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                var name = ""
                var url = ""
                var resolved = ""
                var favicon = ""
                var country = ""
                var ok = 1
                reader.beginObject()
                while (reader.hasNext()) {
                    val field = reader.nextName()
                    if (reader.peek() == JsonToken.NULL) { reader.skipValue(); continue }
                    when (field) {
                        "name" -> name = reader.nextString()
                        "url" -> url = reader.nextString()
                        "url_resolved" -> resolved = reader.nextString()
                        "favicon" -> favicon = reader.nextString()
                        "countrycode" -> country = reader.nextString()
                        "lastcheckok" -> ok = try { reader.nextInt() } catch (_: Exception) { reader.skipValue(); 1 }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (ok != 1) continue
                val cleanName = name.trim().replace(Regex("\\s+"), " ").take(80)
                val stream = resolved.trim().ifBlank { url.trim() }
                if (cleanName.isBlank() || !RadioNetwork.isHttpUrl(stream)) continue
                val key = normalize(cleanName)
                if (key.isEmpty()) continue
                val cc = country.trim().uppercase(Locale.ROOT).take(2)
                val group = groups.getOrPut("$key|$cc") { MutableEntry(cleanName, cc, key) }
                if (group.streams.size < MAX_STREAMS_PER_ENTRY && stream !in group.streams) group.streams += stream
                if (group.favicon.isBlank() && RadioNetwork.isHttpUrl(favicon.trim())) group.favicon = favicon.trim()
            }
            reader.endArray()
        }
        return groups.values.map { CatalogEntry(it.name, it.country, it.streams.toList(), it.favicon, it.key) }
    }

    private fun readCache(file: File): List<CatalogEntry>? = try {
        if (!file.exists()) null else {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            val result = ArrayList<CatalogEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("n")
                val streamsJson = o.optJSONArray("u") ?: continue
                val streams = ArrayList<String>()
                for (j in 0 until streamsJson.length()) streamsJson.optString(j).takeIf { RadioNetwork.isHttpUrl(it) }?.let(streams::add)
                if (name.isBlank() || streams.isEmpty()) continue
                result += CatalogEntry(name, o.optString("c"), streams, o.optString("f"), normalize(name))
            }
            result
        }
    } catch (e: Exception) {
        Diag.log("Katalog PL – plik uszkodzony: ${e.message}")
        null
    }

    private fun writeCache(file: File, entries: List<CatalogEntry>) {
        try {
            val arr = JSONArray()
            entries.forEach { arr.put(it.toJson()) }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: Exception) {
            Diag.log("Katalog PL – zapis: ${e.message}")
        }
    }

    private class MutableEntry(val name: String, val country: String, val key: String) {
        val streams = ArrayList<String>(2)
        var favicon = ""
    }

    private class LimitedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var count = 0L
        override fun read(): Int {
            val b = super.read()
            if (b >= 0 && ++count > limit) throw IOException("Odpowiedź katalogu jest zbyt duża")
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                count += n
                if (count > limit) throw IOException("Odpowiedź katalogu jest zbyt duża")
            }
            return n
        }
    }
}
