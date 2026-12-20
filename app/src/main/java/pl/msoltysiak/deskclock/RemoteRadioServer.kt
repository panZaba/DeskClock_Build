package pl.msoltysiak.deskclock

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mały serwer tylko na czas widoczności MainActivity. Nie jest usługą Androida.
 * Obsługuje maksymalnie cztery żądania równolegle i zawsze zamyka połączenie po odpowiedzi.
 */
class RemoteRadioServer(
    context: Context,
    private val requestedPort: Int,
    private val control: RemoteRadioControl,
    private val onStarted: (Int) -> Unit,
    private val onFailed: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val running = AtomicBoolean(false)
    private val clients = Semaphore(MAX_CLIENTS, true)
    private val workers = Executors.newFixedThreadPool(MAX_CLIENTS) { runnable ->
        Thread(runnable, "DeskClock-http-client").apply { isDaemon = true }
    }
    @Volatile private var serverSocket: ServerSocket? = null
    private val worldLock = Any()
    @Volatile var actualPort: Int = 0
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({ bindAndAccept() }, "DeskClock-http-accept").apply { isDaemon = true }.start()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Exception) { }
        serverSocket = null
        workers.shutdownNow()
        actualPort = 0
    }

    private fun bindAndAccept() {
        val socket = bindFirstAvailable() ?: run {
            running.set(false)
            onFailed("Nie udało się otworzyć portu $requestedPort ani kolejnych ${PORT_ATTEMPTS - 1} portów")
            workers.shutdownNow()
            return
        }
        if (!running.get()) {
            try { socket.close() } catch (_: Exception) { }
            return
        }
        serverSocket = socket
        actualPort = socket.localPort
        onStarted(actualPort)
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: IOException) {
                if (running.get()) Diag.log("Serwer radia — accept: ${e.javaClass.simpleName}")
                break
            }
            if (!clients.tryAcquire()) {
                try { client.close() } catch (_: Exception) { }
                continue
            }
            try {
                workers.execute {
                    try { handleClient(client) } finally {
                        try { client.close() } catch (_: Exception) { }
                        clients.release()
                    }
                }
            } catch (_: Exception) {
                try { client.close() } catch (_: Exception) { }
                clients.release()
            }
        }
        try { socket.close() } catch (_: Exception) { }
    }

    private fun bindFirstAvailable(): ServerSocket? {
        val lastPort = minOf(65535, requestedPort + PORT_ATTEMPTS - 1)
        for (port in requestedPort..lastPort) {
            if (!running.get()) return null
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port), MAX_CLIENTS * 2)
                }
            } catch (_: IOException) {
            }
        }
        return null
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        socket.tcpNoDelay = true
        val output = BufferedOutputStream(socket.getOutputStream())
        if (!RemoteNetworkAddress.isAllowedClient(socket.inetAddress)) {
            writeResponse(output, 403, "text/plain; charset=utf-8", "Dostęp tylko z sieci lokalnej".toByteArray(Charsets.UTF_8))
            return
        }
        val request = try {
            readRequest(BufferedInputStream(socket.getInputStream()))
        } catch (e: RequestException) {
            writeJson(output, e.status, errorJson(e.message ?: "Nieprawidłowe żądanie"))
            return
        } catch (_: Exception) {
            writeJson(output, 400, errorJson("Nieprawidłowe żądanie"))
            return
        }
        try {
            route(request, output)
        } catch (e: RequestException) {
            writeJson(output, e.status, errorJson(e.message ?: "Nieprawidłowe żądanie"))
        } catch (e: Exception) {
            Diag.log("Serwer radia — ${request.method} ${request.path}: ${e.javaClass.simpleName}")
            writeJson(output, 500, errorJson("Wewnętrzny błąd serwera"))
        }
    }

    private fun route(request: Request, output: BufferedOutputStream) {
        if (request.method == "GET" && request.path == "/") {
            writeResponse(output, 200, "text/html; charset=utf-8", RemoteRadioPage.HTML.toByteArray(Charsets.UTF_8))
            return
        }
        if (request.method == "GET" && request.path == "/api/state") {
            writeJson(output, 200, stateJson(control.snapshot()))
            return
        }
        if (request.method == "GET" && request.path == "/api/search") {
            val query = request.query["q"].orEmpty().trim().take(80)
            if (query.length < 2) {
                writeJson(output, 400, errorJson("Wpisz co najmniej 2 znaki"))
                return
            }
            val stations = try { RadioNetwork.searchStations(query) } catch (e: Exception) {
                writeJson(output, 503, errorJson("Katalog stacji jest niedostępny: ${safeDetail(e.message)}"))
                return
            }
            writeJson(output, 200, JSONObject().put("ok", true).put("stations", stationsJson(stations)))
            return
        }
        if (request.method == "GET" && request.path == "/api/catalog") {
            val entries = try { RadioCatalog.polishStations(appContext) } catch (e: Exception) {
                writeJson(output, 503, errorJson("Katalog stacji jest niedostępny: ${safeDetail(e.message)}"))
                return
            }
            writeJson(output, 200, JSONObject().put("ok", true).put("stations", catalogJson(entries)))
            return
        }
        if (request.method == "GET" && request.path == "/api/world") {
            val query = request.query["q"].orEmpty().trim().take(60)
            if (query.length < 2) {
                writeJson(output, 400, errorJson("Wpisz co najmniej 2 znaki"))
                return
            }
            val entries = try { worldSearch(query) } catch (e: Exception) {
                writeJson(output, 503, errorJson("Katalog stacji jest niedostępny: ${safeDetail(e.message)}"))
                return
            }
            writeJson(output, 200, JSONObject().put("ok", true).put("stations", catalogJson(entries)))
            return
        }
        if (request.method == "GET" && request.path == "/api/bt") {
            writeJson(output, 200, btJson(control.bluetoothState()))
            return
        }
        if (request.method == "GET" && request.path == "/api/streams") {
            val name = request.query["name"].orEmpty().trim().take(80)
            val streamUrl = request.query["url"].orEmpty().trim().take(MAX_URL_CHARS)
            val favicon = request.query["favicon"].orEmpty().trim().take(MAX_URL_CHARS)
                .takeIf { RadioNetwork.isHttpUrl(it) }.orEmpty()
            if (name.length < 2 || !RadioNetwork.isHttpUrl(streamUrl)) {
                writeJson(output, 400, errorJson("Brak danych wybranej stacji"))
                return
            }
            val id = request.query["id"].orEmpty().trim().take(160)
                .ifBlank { RadioStation.stableId(name, streamUrl) }
            val streams = try {
                RadioNetwork.searchStreams(RadioStation(id, name, streamUrl, favicon))
            } catch (e: Exception) {
                writeJson(output, 503, errorJson("Nie udało się pobrać listy streamów: ${safeDetail(e.message)}"))
                return
            }
            writeJson(output, 200, JSONObject().put("ok", true).put("stations", stationsJson(streams)))
            return
        }
        if (request.method != "POST") {
            writeJson(output, if (request.path.startsWith("/api/")) 405 else 404, errorJson("Nie znaleziono zasobu"))
            return
        }
        if (!validMutationHeaders(request)) {
            writeJson(output, 403, errorJson("Żądanie zostało odrzucone przez ochronę sieci lokalnej"))
            return
        }
        if (!running.get()) {
            writeJson(output, 503, errorJson("Serwer został zatrzymany"))
            return
        }
        when (request.path) {
            "/api/toggle" -> {
                val id = request.json().optString("id").trim().take(160)
                if (id.isBlank() || !control.toggleStation(id)) {
                    writeJson(output, 404, errorJson("Nie znaleziono stacji"))
                } else writeJson(output, 200, okJson())
            }
            "/api/stop" -> {
                control.stopPlayback()
                writeJson(output, 200, okJson())
            }
            "/api/volume" -> {
                val value = request.json().optInt("value", -1)
                if (value !in 0..100) writeJson(output, 400, errorJson("Głośność musi mieścić się w zakresie 0–100"))
                else {
                    control.setVolume(value)
                    writeJson(output, 200, okJson())
                }
            }
            "/api/stations" -> addStation(request, output)
            "/api/remove" -> {
                val id = request.json().optString("id").trim().take(160)
                if (id.isBlank() || !control.removeStation(id)) writeJson(output, 404, errorJson("Nie znaleziono stacji"))
                else writeJson(output, 200, okJson())
            }
            "/api/bt/power" -> {
                val on = request.json().optBoolean("on", false)
                if (control.bluetoothPower(on)) writeJson(output, 200, okJson())
                else writeJson(output, 409, errorJson("Nie udało się zmienić stanu Bluetooth"))
            }
            "/api/bt/connect", "/api/bt/disconnect" -> {
                val address = request.json().optString("address").trim().take(32)
                if (!address.matches(Regex("[0-9A-Fa-f:]{17}"))) {
                    writeJson(output, 400, errorJson("Nieprawidłowy adres urządzenia"))
                } else {
                    val ok = if (request.path == "/api/bt/connect") control.bluetoothConnect(address) else control.bluetoothDisconnect(address)
                    if (ok) writeJson(output, 200, okJson())
                    else writeJson(output, 409, errorJson("Operacja Bluetooth nie powiodła się"))
                }
            }
            "/api/sleep" -> {
                val minutes = control.cycleSleep()
                if (minutes == null) writeJson(output, 409, errorJson("Wyłącznik czasowy działa tylko, gdy radio gra"))
                else writeJson(output, 200, okJson().put("sleep", minutes))
            }
            "/api/refresh" -> {
                control.refreshNow()
                writeJson(output, 200, okJson())
            }
            "/api/photo/next" -> {
                if (control.nextPhoto()) writeJson(output, 200, okJson())
                else writeJson(output, 409, errorJson("Ramka na zdjęcia nie jest włączona albo ma tylko jedno zdjęcie"))
            }
            "/api/rds" -> {
                val on = request.json().optBoolean("on", false)
                control.setRds(on)
                writeJson(output, 200, okJson().put("rds", on))
            }
            "/api/eq/bass" -> {
                val level = control.eqCycleBass()
                if (level == null) writeJson(output, 409, errorJson("Ten tablet nie obsługuje korektora"))
                else writeJson(output, 200, okJson().put("bass", level))
            }
            "/api/eq/speech" -> {
                val on = control.eqToggleSpeech()
                if (on == null) writeJson(output, 409, errorJson("Ten tablet nie obsługuje korektora"))
                else writeJson(output, 200, okJson().put("speech", on))
            }
            "/api/update/check" -> {
                control.updateCheck()
                writeJson(output, 200, okJson())
            }
            "/api/update/install" -> {
                val error = control.updateInstall()
                if (error != null) writeJson(output, 409, errorJson(error))
                else writeJson(output, 200, okJson())
            }
            "/api/reorder" -> {
                val source = request.json().optJSONArray("ids")
                if (source == null || source.length() > 200) {
                    writeJson(output, 400, errorJson("Nieprawidłowa kolejność stacji"))
                } else {
                    val ids = ArrayList<String>()
                    for (index in 0 until source.length()) {
                        val id = source.optString(index).trim().take(160)
                        if (id.isBlank()) {
                            writeJson(output, 400, errorJson("Nieprawidłowa kolejność stacji"))
                            return
                        }
                        ids += id
                    }
                    if (control.reorderStations(ids)) writeJson(output, 200, okJson())
                    else writeJson(output, 409, errorJson("Lista stacji zmieniła się — odśwież stronę"))
                }
            }
            else -> writeJson(output, 404, errorJson("Nie znaleziono zasobu"))
        }
    }

    private fun addStation(request: Request, output: BufferedOutputStream) {
        val json = request.json()
        val name = json.optString("name").trim().replace(Regex("\\s+"), " ").take(80)
        val streamUrl = json.optString("streamUrl").trim().take(MAX_URL_CHARS)
        val favicon = json.optString("faviconUrl").trim().take(MAX_URL_CHARS).takeIf { RadioNetwork.isHttpUrl(it) }.orEmpty()
        if (name.isBlank() || !RadioNetwork.isHttpUrl(streamUrl)) {
            writeJson(output, 400, errorJson("Wpisz nazwę i prawidłowy adres HTTP/HTTPS"))
            return
        }
        val requestedId = json.optString("id").trim().take(160)
        val id = requestedId.ifBlank { RadioStation.stableId(name, streamUrl) }
        val validation = if (json.optBoolean("catalog", false)) {
            RadioNetwork.Validation(true, streamUrl)
        } else {
            RadioNetwork.validateStream(streamUrl)
        }
        if (!running.get()) {
            writeJson(output, 503, errorJson("Serwer został zatrzymany"))
            return
        }
        if (!validation.ok || !RadioNetwork.isHttpUrl(validation.resolvedUrl)) {
            writeJson(output, 422, errorJson("Nie udało się potwierdzić strumienia: ${safeDetail(validation.detail)}"))
            return
        }
        val candidate = RadioStation(id, name, validation.resolvedUrl, favicon)
        when (control.addValidatedStation(candidate)) {
            RadioStationRepository.AddResult.ADDED -> writeJson(output, 200, okJson())
            RadioStationRepository.AddResult.DUPLICATE -> writeJson(output, 409, errorJson("Ta stacja jest już na liście"))
            RadioStationRepository.AddResult.FAILED -> writeJson(output, 500, errorJson("Nie udało się zapisać stacji"))
        }
    }

    private fun validMutationHeaders(request: Request): Boolean {
        if (request.headers["x-deskclock"] != "1") return false
        val port = actualPort
        val hostHeader = request.headers["host"]
        if (!hostHeader.isNullOrBlank() && !validAuthority(hostHeader, port)) return false
        val origin = request.headers["origin"]
        if (!origin.isNullOrBlank()) {
            val parsed = try { URI(origin) } catch (_: Exception) { return false }
            if (!parsed.scheme.equals("http", true) || parsed.rawUserInfo != null || parsed.host.isNullOrBlank()) return false
            val originPort = if (parsed.port == -1) 80 else parsed.port
            if (originPort != port || !RemoteNetworkAddress.matchesLocalHost(appContext, parsed.host)) return false
        }
        return true
    }

    private fun validAuthority(authority: String, port: Int): Boolean {
        val parsed = try { URI("http://$authority") } catch (_: Exception) { return false }
        if (parsed.rawUserInfo != null || parsed.host.isNullOrBlank()) return false
        val headerPort = if (parsed.port == -1) 80 else parsed.port
        return headerPort == port && RemoteNetworkAddress.matchesLocalHost(appContext, parsed.host)
    }

    private fun stateJson(snapshot: RemoteRadioSnapshot): JSONObject = JSONObject().apply {
        put("ok", true)
        put("state", snapshot.state.name.lowercase(Locale.US))
        put("detail", snapshot.detail.take(300))
        put("currentStationId", snapshot.currentStationId ?: JSONObject.NULL)
        put("volume", snapshot.volumePercent)
        put("sleep", snapshot.sleepMinutes)
        put("rds", snapshot.rdsEnabled)
        put("frame", snapshot.photoFrame)
        put("eqSupported", snapshot.eqSupported)
        put("bass", snapshot.bassLevel)
        put("speech", snapshot.speechOn)
        put("update", JSONObject()
            .put("version", snapshot.appVersion)
            .put("channel", snapshot.updateChannel)
            .put("available", snapshot.updateAvailable ?: JSONObject.NULL)
            .put("status", snapshot.updateStatus.take(300))
            .put("busy", snapshot.updateBusy))
        put("stations", stationsJson(snapshot.stations))
    }

    private fun catalogJson(entries: List<CatalogEntry>): JSONArray = JSONArray().apply {
        entries.forEach { put(it.toJson().put("cn", RadioCatalog.countryName(it.country))) }
    }

    /** Jedno światowe zapytanie naraz — kolejne czekają, zamiast mnożyć połączenia na starym tablecie. */
    private fun worldSearch(query: String): List<CatalogEntry> = synchronized(worldLock) { RadioCatalog.searchWorld(query) }

    private fun btJson(state: BtState): JSONObject = JSONObject().apply {
        put("ok", true)
        put("supported", state.supported)
        put("enabled", state.enabled)
        put("devices", JSONArray().apply {
            state.devices.forEach {
                put(JSONObject().put("address", it.address).put("name", it.name).put("connected", it.connected).put("audio", it.audio))
            }
        })
    }

    private fun stationsJson(stations: List<RadioStation>): JSONArray = JSONArray().apply {
        stations.forEach { put(it.toJson()) }
    }

    private fun okJson(): JSONObject = JSONObject().put("ok", true)
    private fun errorJson(message: String): JSONObject = JSONObject().put("ok", false).put("error", message.take(400))
    private fun safeDetail(message: String?): String = message.orEmpty().replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "adres strumienia").take(240).ifBlank { "nieznany błąd" }

    private fun readRequest(input: BufferedInputStream): Request {
        val requestLine = readAsciiLine(input, MAX_REQUEST_LINE) ?: throw RequestException(400, "Puste żądanie")
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size != 3) throw RequestException(400, "Nieprawidłowa linia żądania")
        val method = parts[0].uppercase(Locale.US)
        if (method != "GET" && method != "POST") throw RequestException(405, "Dozwolone są tylko GET i POST")
        val target = parts[1]
        val headers = LinkedHashMap<String, String>()
        var headerBytes = 0
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input, MAX_HEADER_LINE) ?: throw RequestException(400, "Niepełne nagłówki")
            headerBytes += line.length
            if (headerBytes > MAX_HEADER_BYTES) throw RequestException(413, "Nagłówki są zbyt duże")
            if (line.isEmpty()) break
            if (headerCount >= MAX_HEADERS) throw RequestException(413, "Zbyt wiele nagłówków")
            headerCount++
            val separator = line.indexOf(':')
            if (separator <= 0) throw RequestException(400, "Nieprawidłowy nagłówek")
            val name = line.substring(0, separator).trim().lowercase(Locale.US)
            val value = line.substring(separator + 1).trim()
            if (name == "content-length" && headers.containsKey(name)) throw RequestException(400, "Powtórzony Content-Length")
            headers[name] = value
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY_BYTES) throw RequestException(413, "Treść żądania jest zbyt duża")
        if (headers["transfer-encoding"]?.isNotBlank() == true) throw RequestException(400, "Transfer-Encoding nie jest obsługiwany")
        val body = ByteArray(length)
        var offset = 0
        while (offset < body.size) {
            val read = input.read(body, offset, body.size - offset)
            if (read < 0) throw EOFException("Niepełna treść żądania")
            offset += read
        }
        val uri = try { URI(target) } catch (_: Exception) { throw RequestException(400, "Nieprawidłowy adres żądania") }
        val path = uri.path?.ifBlank { "/" } ?: "/"
        return Request(method, path, parseQuery(uri.rawQuery), headers, body)
    }

    private fun readAsciiLine(input: BufferedInputStream, limit: Int): String? {
        val bytes = ArrayList<Byte>()
        while (bytes.size <= limit) {
            val value = input.read()
            if (value < 0) return if (bytes.isEmpty()) null else throw EOFException("Niepełna linia")
            if (value == '\n'.code) break
            if (value != '\r'.code) bytes += value.toByte()
        }
        if (bytes.size > limit) throw RequestException(413, "Linia żądania jest zbyt długa")
        return bytes.toByteArray().toString(Charsets.ISO_8859_1)
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        raw.split('&').take(20).forEach { part ->
            val key = decode(part.substringBefore('='))
            val value = decode(part.substringAfter('=', ""))
            if (!result.containsKey(key)) result[key] = value
        }
        return result
    }

    private fun decode(value: String): String = try { URLDecoder.decode(value, "UTF-8") } catch (_: Exception) { "" }

    private fun writeJson(output: BufferedOutputStream, status: Int, json: JSONObject) {
        writeResponse(output, status, "application/json; charset=utf-8", json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(output: BufferedOutputStream, status: Int, contentType: String, body: ByteArray) {
        val reason = when (status) {
            200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 409 -> "Conflict"; 413 -> "Payload Too Large"
            422 -> "Unprocessable Entity"; 503 -> "Service Unavailable"; else -> "Internal Server Error"
        }
        val header = "HTTP/1.1 $status $reason\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private data class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray
    ) {
        fun json(): JSONObject = try {
            if (body.isEmpty()) JSONObject() else JSONObject(body.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw RequestException(400, "Treść nie jest prawidłowym JSON-em")
        }
    }

    private class RequestException(val status: Int, message: String) : IOException(message)

    companion object {
        private const val PORT_ATTEMPTS = 8
        private const val MAX_CLIENTS = 4
        private const val SOCKET_TIMEOUT_MS = 7_000
        private const val MAX_REQUEST_LINE = 20 * 1024
        private const val MAX_HEADER_LINE = 4 * 1024
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_HEADERS = 48
        private const val MAX_BODY_BYTES = 16 * 1024
        private const val MAX_URL_CHARS = 4096
    }
}
