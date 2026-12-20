package pl.msoltysiak.deskclock

import android.content.Context
import android.os.Build
import java.net.InetAddress
import java.net.Socket
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Wspólne zaufanie TLS dla całej aplikacji: systemowy magazyn CA + kilka zaufanych
 * certyfikatów głównych dołączonych do aplikacji (res/raw).
 *
 * Stare Androidy (przed 7.1.1) nie znają m.in. ISRG Root X1 (Let's Encrypt), więc odrzucają
 * katalog stacji i część strumieni HTTPS („Trust anchor for certification path not found”).
 * Na nich [install] ustawia tę fabrykę jako domyślną dla wszystkich połączeń HttpsURLConnection
 * w procesie (pogoda, IMGW, katalog, ExoPlayer). Na nowszych Androidach nic się nie zmienia.
 *
 * Weryfikacja certyfikatów NIE jest wyłączana — dochodzą tylko brakujące, zaufane korzenie.
 */
object AppTls {
    /** Android 7.1.1 = API 25: od tej wersji systemowy magazyn zawiera ISRG Root X1. */
    private const val LEGACY_BELOW_SDK = 25

    private val ROOTS = intArrayOf(
        R.raw.digicert_global_root_g2,
        R.raw.digicert_tls_rsa4096_root_g5,
        R.raw.isrg_root_x1,
        R.raw.isrg_root_x2,
        R.raw.usertrust_ecc_certification_authority,
        R.raw.usertrust_rsa_certification_authority,
        R.raw.amazon_root_ca_1,
        R.raw.gts_root_r1
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var cached: SSLSocketFactory? = null
    @Volatile private var installed = false

    val isLegacy: Boolean get() = Build.VERSION.SDK_INT < LEGACY_BELOW_SDK

    /** Wywoływane w App.onCreate. Błąd nie blokuje startu — zostaje zachowanie systemowe. */
    fun install(context: Context) {
        appContext = context.applicationContext
        if (!isLegacy || installed) return
        synchronized(this) {
            if (installed) return
            try {
                HttpsURLConnection.setDefaultSSLSocketFactory(factory(context))
                Diag.log("TLS: dodatkowe certyfikaty główne włączone (Android ${Build.VERSION.RELEASE})")
            } catch (e: Exception) {
                Diag.log("TLS: nie udało się włączyć dodatkowych certyfikatów: ${e.javaClass.simpleName}: ${e.message}")
            }
            installed = true
        }
    }

    /** Fabryka dla starych Androidów albo null (wtedy połączenie używa ustawień systemu). */
    fun legacyFactory(): SSLSocketFactory? {
        if (!isLegacy) return null
        val context = appContext ?: return null
        return try { factory(context) } catch (e: Exception) {
            Diag.log("TLS: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /** Fabryka z połączonym zaufaniem (system + dołączone korzenie); na API < 21 wymusza TLS 1.2. */
    fun factory(context: Context): SSLSocketFactory {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val app = context.applicationContext
            val system = trustManager(null)
            val customStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            val certificateFactory = CertificateFactory.getInstance("X.509")
            ROOTS.forEachIndexed { index, id ->
                try {
                    app.resources.openRawResource(id).use { input ->
                        customStore.setCertificateEntry("deskclock-root-$index", certificateFactory.generateCertificate(input))
                    }
                } catch (e: Exception) {
                    Diag.log("TLS: pominięto certyfikat $index: ${e.message}")
                }
            }
            val combined = CompositeTrustManager(listOf(system, trustManager(customStore)))
            val ssl = SSLContext.getInstance(if (Build.VERSION.SDK_INT < 21) "TLSv1.2" else "TLS")
            ssl.init(null, arrayOf(combined), null)
            val result = if (Build.VERSION.SDK_INT < 21) Tls12SocketFactory(ssl.socketFactory) else ssl.socketFactory
            cached = result
            return result
        }
    }

    private fun trustManager(store: KeyStore?): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("Brak X509TrustManager")
    }

    private class CompositeTrustManager(private val delegates: List<X509TrustManager>) : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            delegates.first().checkClientTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            var last: CertificateException? = null
            for (delegate in delegates) {
                try {
                    delegate.checkServerTrusted(chain, authType)
                    return
                } catch (e: CertificateException) {
                    last = e
                }
            }
            throw last ?: CertificateException("Niezaufany certyfikat serwera")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            delegates.flatMap { it.acceptedIssuers.asList() }.toTypedArray()
    }
}
