package pl.msoltysiak.deskclock

import android.content.Context
import android.content.SharedPreferences
import android.preference.PreferenceManager

/** Typowany dostęp do ustawień. Domyślne wartości muszą być zgodne z res/xml/preferences.xml. */
@Suppress("DEPRECATION")
class Prefs(context: Context) {
    private val appContext = context.applicationContext
    val sp: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(appContext)

    private fun str(k: String, d: String): String = try { sp.getString(k, d) ?: d } catch (e: ClassCastException) { d }
    private fun int(k: String, d: Int): Int = try { sp.getInt(k, d) } catch (e: ClassCastException) { d }
    private fun bool(k: String, d: Boolean): Boolean = try { sp.getBoolean(k, d) } catch (e: ClassCastException) { d }

    // Wygląd
    val dateFormat get() = str("date_format", "d MMM yyyy EEEE")
    val use24h get() = str("time_format", "24") != "12"
    val landscapeMode get() = str("landscape_mode", "sensor")
    val textColor get() = int("text_color", 0xFFEAF0FF.toInt())
    val showWifi get() = bool("show_wifi", true)
    val burnIn get() = bool("burn_in", true)

    // Elastyczny układ, globalny font i liczba dni prognozy
    val globalFont get() = str("global_font", FontCatalog.CURRENT)
    val forecastDays get() = str("forecast_days", "3").toIntOrNull()?.coerceIn(0, 3) ?: 3
    fun loadLayout(): ClockLayout = if (sp.contains("layout_json")) {
        ClockLayout.fromJson(str("layout_json", ""))
    } else {
        LayoutPersistence.bundledDefault(appContext) ?: ClockLayout.default()
    }
    fun saveLayout(layout: ClockLayout) { sp.edit().putString("layout_json", layout.toJson()).apply() }
    fun saveLayoutWithBackup(layout: ClockLayout) { LayoutPersistence.saveWithBackup(appContext, layout) }
    fun defaultLayout(): ClockLayout = LayoutPersistence.bundledDefault(appContext) ?: ClockLayout.default()
    val edgePercent get() = int("edge_percent", 4).coerceIn(0, 8)
    val avoidCamera get() = bool("avoid_camera", false)
    val calendarFontPercent get() = int("calendar_font_percent", 78).coerceIn(40, 100)
    val warningFontPercent get() = int("warning_font_percent", 78).coerceIn(40, 100)

    // Zegar / temperatura / ikona
    val outlineWidth get() = int("outline_width", 0).coerceIn(0, 8)
    val outlineColor get() = int("outline_color", 0xFF000000.toInt())
    val tempColors get() = bool("temp_colors", false)
    val iconOpacity get() = int("icon_opacity", 55).coerceIn(0, 100) / 100f
    val iconDim get() = int("icon_dim", 20).coerceIn(0, 80) / 100f
    val hideIconWithClouds get() = bool("hide_icon_with_clouds", false)
    val iconSet get() = str("icon_set", "photo")

    // Tło
    val bgMode get() = str("bg_mode", "gradient")
    val bgColor1 get() = int("bg_color1", 0xFF13284A.toInt())
    val bgColor2 get() = int("bg_color2", 0xFF070D1C.toInt())
    val bgDir get() = str("bg_dir", "vertical")
    val bgFit get() = str("bg_fit", "crop")
    val bgImageDim get() = int("bg_image_dim", 40).coerceIn(0, 90)
    val bgImageGradient get() = bool("bg_image_gradient", true)
    val bgImageBlur get() = int("bg_image_blur", 0).coerceIn(0, 20)
    val bgImageVer get() = sp.getLong("bg_image_ver", 0L)
    val frameIntervalMinutes get() = str("frame_interval", "5").toIntOrNull()?.coerceIn(1, 120) ?: 5
    val frameOrder get() = str("frame_order", "name")
    fun bumpBackgroundImage() { sp.edit().putLong("bg_image_ver", System.currentTimeMillis()).apply() }
    val dayIntensity get() = int("day_intensity", 65).coerceIn(0, 100)

    // Kalendarz
    val calEnabled get() = bool("cal_enabled", true)

    // Ostrzeżenia meteorologiczne. USTAWIENIE TYMCZASOWE DLA DYSTRYBUCJI TESTOWEJ:
    // po testach zmienić domyślne imgw_enabled na false i usunąć domyślną lokalizację.
    val imgwEnabled get() = bool("imgw_enabled", true)
    val imgwApiUrl get() = str("imgw_api_url", "").trim()
    val imgwProvinceCode get() = str("imgw_province", "14")
    val imgwCountyCode get() = str("imgw_county", "1465")
    val imgwMunicipalityCode get() = str("imgw_municipality", "1465048")
    val imgwEligibleLocation: Boolean
        get() {
            if (imgwCountyCode.isBlank() || imgwMunicipalityCode.isBlank()) return false
            if (locMode == "city") return cityCountryCode.equals("PL", ignoreCase = true)
            val location = if (locMode == "auto" && hasAuto) Pair(autoLat, autoLon)
                else Pair(coordLat ?: cityLat, coordLon ?: cityLon)
            return location.first in 49.0..54.9 && location.second in 14.0..24.3
        }

    // Pogoda
    val weatherModel get() = str("weather_model", "best_match")
    val locMode get() = str("loc_mode", "city")
    val cityName get() = str("city_name", "Warszawa")
    val cityCountryCode get() = str("city_country_code", "PL")
    val cityLat get() = sp.getFloat("city_lat", 52.2297f).toDouble()
    val cityLon get() = sp.getFloat("city_lon", 21.0122f).toDouble()
    val coordLat get() = str("coord_lat", "52.2297").replace(',', '.').trim().toDoubleOrNull()
    val coordLon get() = str("coord_lon", "21.0122").replace(',', '.').trim().toDoubleOrNull()
    val hasAuto get() = sp.contains("auto_lat")
    val autoLat get() = sp.getFloat("auto_lat", 0f).toDouble()
    val autoLon get() = sp.getFloat("auto_lon", 0f).toDouble()
    val allowHttp get() = bool("allow_http", true)

    fun saveCity(name: String, lat: Double, lon: Double, countryCode: String = "") {
        sp.edit().putString("city_name", name).putFloat("city_lat", lat.toFloat())
            .putFloat("city_lon", lon.toFloat()).putString("city_country_code", countryCode)
            .putString("loc_mode", "city").apply()
    }

    fun saveAuto(lat: Double, lon: Double) {
        sp.edit().putFloat("auto_lat", lat.toFloat()).putFloat("auto_lon", lon.toFloat())
            .putLong("auto_time", System.currentTimeMillis()).apply()
    }

    // Efekty
    val effectsEnabled get() = bool("fx_enabled", true)
    val effectTypes: Set<String>
        get() = try {
            sp.getStringSet("fx_types", null) ?: ALL_FX
        } catch (e: ClassCastException) { ALL_FX }
    val intensity get() = when (str("fx_intensity", "medium")) { "low" -> 0.55f; "high" -> 1.6f; else -> 1f }
    val dayFlashes get() = bool("day_flashes", true)
    val nightFlashes get() = bool("night_flashes", false)

    // Jasność
    val brightMode get() = str("bright_mode", "auto")
    val brightMin get() = int("bright_min", 5)
    val brightMax get() = int("bright_max", 100)
    val brightFixed get() = int("bright_fixed", 70)
    val nightFrom get() = int("night_from", 22 * 60 + 30)
    val nightTo get() = int("night_to", 6 * 60 + 30)
    val nightLevel get() = int("night_level", 5)
    val nightCap get() = bool("night_cap", true)
    val extraDim get() = int("extra_dim", 30)
    val luxDark get() = int("lux_dark", 5)
    val luxBright get() = int("lux_bright", 300)

    // System
    val autostart get() = bool("autostart", true)
    val launcherMode get() = bool("launcher_mode", false)
    val dailyRestart get() = bool("daily_restart", true)
    val dailyRestartTime get() = int("daily_restart_time", 3 * 60 + 30)
    val crashRestart get() = bool("crash_restart", true)
    val wifiReconnectEnabled get() = bool("wifi_reconnect_enabled", true)
    val wifiReconnectMinutes get() = int("wifi_reconnect_minutes", 3).coerceIn(1, 15)
    val lastWifiNetworkId get() = int("wifi_last_network_id", -1)
    val lastWifiSsid get() = str("wifi_last_ssid", "")
    // USTAWIENIE TYMCZASOWE DLA WERSJI TESTOWEJ: po testach zmienić domyślne true na false
    // również w res/xml/preferences.xml.
    val remoteRadioEnabled get() = bool("remote_radio_enabled", true)
    val remoteRadioPort get() = str("remote_radio_port", "8080").toIntOrNull()?.coerceIn(1024, 65528) ?: 8080
    val remoteRadioActualPort get() = int("remote_radio_actual_port", 0).takeIf { it in 1..65535 }
    // RDS (tytuł utworu w polu daty) i obsługa klawiatury / pilota
    val rdsEnabled get() = bool("rds_enabled", true)
    fun setRdsEnabled(on: Boolean) { sp.edit().putBoolean("rds_enabled", on).apply() }
    val keysEnabled get() = bool("keys_enabled", false)
    var keyBindingsJson: String
        get() = str("key_bindings", "")
        set(v) { sp.edit().putString("key_bindings", v).apply() }
    val updateChannel get() = if (str("update_channel", UpdateManager.CHANNEL_STABLE) == UpdateManager.CHANNEL_BETA)
        UpdateManager.CHANNEL_BETA else UpdateManager.CHANNEL_STABLE

    fun rememberWifi(networkId: Int, ssid: String) {
        sp.edit().putInt("wifi_last_network_id", networkId).putString("wifi_last_ssid", ssid).apply()
    }

    fun rememberRemoteRadioPort(port: Int?) {
        val edit = sp.edit()
        if (port == null) edit.remove("remote_radio_actual_port") else edit.putInt("remote_radio_actual_port", port)
        edit.apply()
    }

    // Cache pogody i podgląd efektów
    var weatherJson: String?
        get() = sp.getString("weather_cache", null)
        set(v) { sp.edit().putString("weather_cache", v).apply() }

    var warningJson: String?
        get() = sp.getString("warning_cache", null)
        set(v) { sp.edit().putString("warning_cache", v).apply() }

    val previewFx get() = sp.getString("preview_fx", null)
    val previewUntil get() = sp.getLong("preview_until", 0L)

    companion object {
        val ALL_FX = setOf("rain", "snow", "sleet", "storm", "clouds", "sun", "fog", "stars")
    }
}
