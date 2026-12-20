package pl.msoltysiak.deskclock

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

/** Niezmienny obraz stanu przekazywany z wątku głównego do serwera HTTP. */
data class RemoteRadioSnapshot(
    val stations: List<RadioStation>,
    val currentStationId: String?,
    val state: RadioController.State,
    val detail: String,
    val volumePercent: Int,
    val sleepMinutes: Int = 0,
    val rdsEnabled: Boolean = false,
    val photoFrame: Boolean = false,
    val eqSupported: Boolean = false,
    val bassLevel: Int = 0,
    val speechOn: Boolean = false,
    val appVersion: String = "",
    val updateChannel: String = "",
    val updateAvailable: String? = null,
    val updateStatus: String = "",
    val updateBusy: Boolean = false
)

/** Wąski interfejs serwera. Implementacja pilnuje wątku głównego dla RadioController. */
interface RemoteRadioControl {
    fun snapshot(): RemoteRadioSnapshot
    fun toggleStation(id: String): Boolean
    fun stopPlayback()
    fun setVolume(percent: Int)
    fun addValidatedStation(station: RadioStation): RadioStationRepository.AddResult
    fun reorderStations(ids: List<String>): Boolean
    fun removeStation(id: String): Boolean
    fun bluetoothState(): BtState
    fun bluetoothPower(on: Boolean): Boolean
    fun bluetoothConnect(address: String): Boolean
    fun bluetoothDisconnect(address: String): Boolean
    /** Wyłącznik czasowy 30 → 60 → 90 → 0; null, gdy radio nie gra. */
    fun cycleSleep(): Int?
    /** Zeruje istniejący cykl odświeżania (jak dotknięcie zegara). */
    fun refreshNow()
    /** Następne zdjęcie; false, gdy ekran nie jest w trybie ramki na zdjęcia. */
    fun nextPhoto(): Boolean
    fun setRds(on: Boolean)
    /** Bass 0 → +1 → +2 → +3 → 0; null, gdy urządzenie nie ma korektora. */
    fun eqCycleBass(): Int?
    /** Mowa ON/OFF; null, gdy urządzenie nie ma korektora. */
    fun eqToggleSpeech(): Boolean?
    /** Sprawdza aktualizację w tle; wynik trafia do snapshot().updateStatus. */
    fun updateCheck()
    /** Pobiera i otwiera instalację na tablecie. Zwraca opis błędu albo null. */
    fun updateInstall(): String?
}

/** Adres bieżącego Wi-Fi/Ethernetu oraz kontrola nagłówków Host/Origin bez DNS. */
@Suppress("DEPRECATION")
object RemoteNetworkAddress {
    fun controlUrl(context: Context, port: Int): String? {
        val address = primaryAddress(context) ?: return null
        val raw = address.hostAddress.orEmpty()
        val host = if (address is Inet6Address) "[${raw.replace("%", "%25")}]" else raw
        return "http://$host:$port"
    }

    fun matchesLocalHost(context: Context, rawHost: String): Boolean {
        val host = stripZone(rawHost.trim().removePrefix("[").removeSuffix("]")).lowercase()
        if (host == "localhost" || host == "127.0.0.1" || host == "::1") return true
        return localAddresses(context).any { stripZone(it.hostAddress.orEmpty()).lowercase() == host }
    }

    fun isAllowedClient(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
        val bytes = address.address
        if (address is Inet6Address && bytes.isNotEmpty() && (bytes[0].toInt() and 0xFE) == 0xFC) return true
        if (bytes.size == 16 && bytes.sliceArray(0..9).all { it.toInt() == 0 } &&
            bytes[10].toInt() == 0xFF && bytes[11].toInt() == 0xFF) {
            val first = bytes[12].toInt() and 0xFF
            val second = bytes[13].toInt() and 0xFF
            return first == 10 || first == 127 || first == 192 && second == 168 ||
                first == 169 && second == 254 || first == 172 && second in 16..31
        }
        return false
    }

    fun primaryAddress(context: Context): InetAddress? {
        val activeType = try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.activeNetworkInfo?.takeIf { it.isConnected }?.type
        } catch (_: Exception) {
            null
        }

        if (activeType == ConnectivityManager.TYPE_WIFI) {
            wifiAddress(context)?.let { if (usable(it)) return it }
        }

        val addresses = localAddresses(context)
        val preferredPrefix = if (activeType == ConnectivityManager.TYPE_ETHERNET) "eth" else "wlan"
        return addresses.firstOrNull { interfaceName(it).startsWith(preferredPrefix, ignoreCase = true) && it is Inet4Address }
            ?: addresses.firstOrNull { it is Inet4Address }
            ?: addresses.firstOrNull()
    }

    private fun wifiAddress(context: Context): InetAddress? = try {
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ip = wm.connectionInfo?.ipAddress ?: 0
        if (ip == 0) null else InetAddress.getByAddress(byteArrayOf(
            (ip and 0xFF).toByte(),
            (ip shr 8 and 0xFF).toByte(),
            (ip shr 16 and 0xFF).toByte(),
            (ip shr 24 and 0xFF).toByte()
        ))
    } catch (_: Exception) {
        null
    }

    private fun localAddresses(context: Context): List<InetAddress> {
        val result = ArrayList<Pair<String, InetAddress>>()
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            interfaces.forEach { network ->
                if (!network.isUp || network.isLoopback || ignoredInterface(network.name.orEmpty())) return@forEach
                Collections.list(network.inetAddresses).forEach { address ->
                    if (usable(address)) result += network.name.orEmpty() to address
                }
            }
        } catch (_: Exception) {
        }
        return result.sortedWith(compareBy<Pair<String, InetAddress>>(
            { if (it.first.startsWith("wlan", true) || it.first.startsWith("eth", true)) 0 else 1 },
            { if (it.second is Inet4Address) 0 else if (!it.second.isLinkLocalAddress) 1 else 2 }
        )).map { it.second }
    }

    private fun interfaceName(address: InetAddress): String = try {
        NetworkInterface.getByInetAddress(address)?.name.orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun usable(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress &&
            (address.isSiteLocalAddress || address.isLinkLocalAddress ||
                address is Inet6Address && address.address.isNotEmpty() && (address.address[0].toInt() and 0xFE) == 0xFC)

    private fun ignoredInterface(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("rmnet") || lower.startsWith("pdp") || lower.startsWith("ccmni") ||
            lower.startsWith("dummy") || lower.startsWith("tun") || lower.startsWith("vpn")
    }

    private fun stripZone(host: String): String = host.substringBefore('%')
}
