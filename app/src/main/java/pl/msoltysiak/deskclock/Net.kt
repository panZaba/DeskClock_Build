package pl.msoltysiak.deskclock

import android.os.Build
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object Net {
    class Resp(val body: String, val date: Long, val transport: String)

    /** Android 4.4 ma TLS 1.2, ale domyślnie wyłączony – włączamy go ręcznie. */
    private val legacyFactory: SSLSocketFactory? by lazy {
        if (Build.VERSION.SDK_INT < 21) {
            try {
                val ctx = SSLContext.getInstance("TLSv1.2")
                ctx.init(null, null, null)
                Tls12SocketFactory(ctx.socketFactory)
            } catch (e: Exception) {
                Diag.log("Nie udało się włączyć TLS 1.2: ${e.message}")
                null
            }
        } else null
    }

    fun get(url: String, allowHttp: Boolean): Resp {
        try {
            return request(url, "HTTPS")
        } catch (e: IOException) {
            if (!allowHttp || !url.startsWith("https://")) throw e
            Diag.log("HTTPS nieudane (${e.javaClass.simpleName}: ${e.message}) – próba HTTP")
            return request("http://" + url.removePrefix("https://"), "HTTP (zapasowe)")
        }
    }

    private fun request(url: String, label: String): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        if (c is HttpsURLConnection) (AppTls.legacyFactory() ?: legacyFactory)?.let { c.sslSocketFactory = it }
        c.connectTimeout = 15000
        c.readTimeout = 20000
        c.useCaches = false
        c.setRequestProperty("User-Agent", "DeskClock/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE})")
        c.setRequestProperty("Accept", "application/json")
        try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("HTTP $code ${body.take(160)}")
            return Resp(body, c.date, label)
        } finally {
            c.disconnect()
        }
    }
}

class Tls12SocketFactory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
        patch(delegate.createSocket(s, host, port, autoClose))

    override fun createSocket(host: String?, port: Int): Socket = patch(delegate.createSocket(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        patch(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket = patch(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        patch(delegate.createSocket(address, port, localAddress, localPort))

    private fun patch(s: Socket): Socket {
        if (s is SSLSocket) {
            val wanted = s.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.1" || it == "TLSv1" }
            if (wanted.isNotEmpty()) s.enabledProtocols = wanted.toTypedArray()
        }
        return s
    }
}
