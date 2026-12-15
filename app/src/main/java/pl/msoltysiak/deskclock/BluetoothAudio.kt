package pl.msoltysiak.deskclock

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Sparowane urządzenie widoczne w panelu radia i na stronie WWW. */
data class BtDevice(val address: String, val name: String, val connected: Boolean, val audio: Boolean)

data class BtState(val supported: Boolean, val enabled: Boolean, val devices: List<BtDevice>)

/**
 * Sterowanie Bluetooth dla wyjścia audio radia.
 *
 * Działa tylko do Androida 11 (API 30): tam włączanie/wyłączanie BT jest dostępne dla zwykłych
 * aplikacji z uprawnieniem BLUETOOTH_ADMIN. Na Androidzie 12+ funkcja jest ukryta.
 * Łączenie z konkretnym głośnikiem korzysta z ukrytej metody BluetoothA2dp.connect (refleksja);
 * publiczne API Androida jej nie udostępnia. Parowanie zostaje w ustawieniach systemu.
 *
 * Metody blokujące (state/connect/disconnect) wywoływać poza wątkiem głównym.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
object BluetoothAudio {
    @Volatile private var a2dp: BluetoothA2dp? = null
    @Volatile private var requested = false

    val supported: Boolean get() = Build.VERSION.SDK_INT <= 30 && adapter() != null

    private fun adapter(): BluetoothAdapter? = try { BluetoothAdapter.getDefaultAdapter() } catch (_: Throwable) { null }

    /** Asynchronicznie przygotowuje proxy A2DP. Bezpieczne do wywołania z wątku głównego. */
    fun prepare(context: Context) {
        if (!supported || a2dp != null || requested) return
        val adapter = adapter() ?: return
        if (!adapter.isEnabled) return
        requested = true
        try {
            adapter.getProfileProxy(context.applicationContext, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                    if (profile == BluetoothProfile.A2DP) a2dp = proxy as? BluetoothA2dp
                    requested = false
                }
                override fun onServiceDisconnected(profile: Int) {
                    if (profile == BluetoothProfile.A2DP) a2dp = null
                    requested = false
                }
            }, BluetoothProfile.A2DP)
        } catch (e: Throwable) {
            requested = false
            Diag.log("Bluetooth – proxy A2DP: ${e.javaClass.simpleName}")
        }
    }

    private fun awaitProxy(context: Context): BluetoothA2dp? {
        a2dp?.let { return it }
        if (Looper.myLooper() == Looper.getMainLooper()) { prepare(context); return null }
        prepare(context)
        val latch = CountDownLatch(1)
        val deadline = System.currentTimeMillis() + 3_000L
        while (a2dp == null && System.currentTimeMillis() < deadline) latch.await(100, TimeUnit.MILLISECONDS)
        return a2dp
    }

    fun state(context: Context): BtState {
        if (!supported) return BtState(false, false, emptyList())
        val adapter = adapter() ?: return BtState(false, false, emptyList())
        return try {
            val enabled = adapter.isEnabled
            if (!enabled) return BtState(true, false, emptyList())
            val proxy = awaitProxy(context)
            val connected = try { proxy?.connectedDevices?.map { it.address }?.toSet() } catch (_: Throwable) { null } ?: emptySet()
            val devices = (adapter.bondedDevices ?: emptySet()).map { d ->
                BtDevice(
                    address = d.address,
                    name = (d.name ?: d.address).take(60),
                    connected = d.address in connected,
                    audio = isAudio(d)
                )
            }.sortedWith(compareBy<BtDevice>({ !it.connected }, { !it.audio }, { it.name.lowercase() }))
            BtState(true, true, devices)
        } catch (e: Throwable) {
            Diag.log("Bluetooth – stan: ${e.javaClass.simpleName}")
            BtState(true, false, emptyList())
        }
    }

    fun setEnabled(on: Boolean): Boolean {
        if (!supported) return false
        val adapter = adapter() ?: return false
        return try {
            if (on) adapter.enable() else {
                a2dp?.let { try { adapter.closeProfileProxy(BluetoothProfile.A2DP, it) } catch (_: Throwable) { } }
                a2dp = null
                adapter.disable()
            }
        } catch (e: Throwable) {
            Diag.log("Bluetooth – włącz/wyłącz: ${e.javaClass.simpleName}")
            false
        }
    }

    /** Łączy wybrany głośnik; inne połączenia A2DP są najpierw rozłączane. */
    fun connect(context: Context, address: String): Boolean {
        if (!supported) return false
        val adapter = adapter() ?: return false
        if (!adapter.isEnabled) return false
        val proxy = awaitProxy(context) ?: return false
        return try {
            val device = adapter.bondedDevices?.firstOrNull { it.address == address } ?: return false
            proxy.connectedDevices.filter { it.address != address }.forEach { invoke(proxy, "disconnect", it) }
            if (Build.VERSION.SDK_INT >= 19) adapter.cancelDiscovery()
            invoke(proxy, "connect", device)
        } catch (e: Throwable) {
            Diag.log("Bluetooth – łączenie: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    fun disconnect(context: Context, address: String): Boolean {
        if (!supported) return false
        val proxy = awaitProxy(context) ?: return false
        return try {
            val device = proxy.connectedDevices.firstOrNull { it.address == address } ?: return true
            invoke(proxy, "disconnect", device)
        } catch (e: Throwable) {
            Diag.log("Bluetooth – rozłączanie: ${e.javaClass.simpleName}")
            false
        }
    }

    private fun invoke(proxy: BluetoothA2dp, method: String, device: BluetoothDevice): Boolean {
        val m = BluetoothA2dp::class.java.getMethod(method, BluetoothDevice::class.java)
        m.isAccessible = true
        return (m.invoke(proxy, device) as? Boolean) ?: false
    }

    private fun isAudio(device: BluetoothDevice): Boolean = try {
        val cls = device.bluetoothClass
        cls != null && (cls.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO ||
            cls.hasService(BluetoothClass.Service.AUDIO) || cls.hasService(BluetoothClass.Service.RENDER))
    } catch (_: Throwable) {
        false
    }
}
