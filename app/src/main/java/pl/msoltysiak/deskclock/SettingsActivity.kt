@file:Suppress("DEPRECATION")

package pl.msoltysiak.deskclock

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.preference.EditTextPreference
import android.preference.ListPreference
import android.preference.MultiSelectListPreference
import android.preference.PreferenceFragment
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {
    companion object {
        const val EXTRA_OPEN_SCREEN = "open_screen"
        const val SCREEN_UPDATES = "screen_updates"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val fragment = SettingsFragment().apply {
                arguments = Bundle().apply {
                    putString(EXTRA_OPEN_SCREEN, intent.getStringExtra(EXTRA_OPEN_SCREEN))
                }
            }
            fragmentManager.beginTransaction().replace(android.R.id.content, fragment).commit()
        }
    }
}

class SettingsFragment : PreferenceFragment(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var prefs: Prefs

    companion object {
        private const val REQ_PERM_LOC = 2
        private const val REQ_PERM_CAL = 3
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val updatesOnly = arguments?.getString(SettingsActivity.EXTRA_OPEN_SCREEN) == SettingsActivity.SCREEN_UPDATES
        addPreferencesFromResource(if (updatesOnly) R.xml.preferences_updates else R.xml.preferences)
        prefs = Prefs(activity)

        click("city_search") { showCitySearch() }
        click("fx_preview") { showPreviewChooser() }
        click("diagnostics") { showDiagnostics() }
        click("cal_select") { showCalendarChooser() }
        click("bg_frame_manage") { startActivity(Intent(activity, PhotoFrameActivity::class.java)) }
        click("layout_editor") { startActivity(Intent(activity, LayoutEditorActivity::class.java)) }
        click("check_updates") { checkUpdatesManually() }
        click("install_update") { showCachedUpdate() }
        click("user_manual") { activity?.let { RemoteDocuments.showManual(it) } }
        findPreference("remote_radio_address")?.isSelectable = true
        click("remote_radio_address") { showRemoteRadioQr() }
        click("keys_mapping") { activity?.let { KeyBindingsDialog(it) { updateSummaries() }.show() } }
        setupTerytPreferences()
        click("about") {
            AlertDialog.Builder(activity).setTitle(R.string.p_about)
                .setMessage(getString(R.string.about_text, BuildConfig.VERSION_NAME) + "\n\n" + getString(R.string.imgw_attribution))
                .setPositiveButton(R.string.close, null).show()
        }
        click("sensor_info") { showDiagnostics() }
        click("support_author") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(getString(R.string.support_url))))
            } catch (_: Exception) {
                Toast.makeText(activity, R.string.support_no_browser, Toast.LENGTH_LONG).show()
            }
        }
        click("imgw_terms") {
            AlertDialog.Builder(activity).setTitle(R.string.p_imgw_terms_title)
                .setMessage(getString(R.string.imgw_attribution) + "\n\n" + getString(R.string.p_imgw_terms))
                .setPositiveButton(R.string.close, null).show()
        }

    }

    private fun click(key: String, action: () -> Unit) {
        findPreference(key)?.setOnPreferenceClickListener { action(); true }
    }

    override fun onResume() {
        super.onResume()
        preferenceScreen.sharedPreferences.registerOnSharedPreferenceChangeListener(this)
        updateSummaries()
    }

    override fun onPause() {
        preferenceScreen.sharedPreferences.unregisterOnSharedPreferenceChangeListener(this)
        super.onPause()
    }

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        when (key) {
            "launcher_mode" -> applyLauncherMode()
            "loc_mode" -> if (prefs.locMode == "auto") askLocationPermission()
            "show_wifi" -> if (prefs.showWifi) askLocationPermission()
            "cal_enabled" -> if (prefs.calEnabled) askCalendarPermission()
            "update_channel" -> activity?.let {
                UpdateManager.clearCached(it)
            }
            "remote_radio_port" -> prefs.rememberRemoteRadioPort(null)
            "imgw_province" -> {
                prefs.sp.edit().remove("imgw_county").remove("imgw_municipality").remove("warning_cache").apply()
                populateCounties()
                populateMunicipalities()
            }
            "imgw_county" -> {
                prefs.sp.edit().remove("imgw_municipality").remove("warning_cache").apply()
                populateMunicipalities()
            }
        }
        updateSummaries()
    }

    private fun askLocationPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !LocationHelper.hasFinePermission(activity)) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_PERM_LOC)
        }
    }

    private fun askCalendarPermission() {
        if (Build.VERSION.SDK_INT >= 23 && !CalendarReader.hasPermission(activity)) {
            requestPermissions(arrayOf(Manifest.permission.READ_CALENDAR), REQ_PERM_CAL)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        updateSummaries()
    }

    private fun applyLauncherMode() {
        val on = prefs.launcherMode
        val cn = ComponentName(activity, "pl.msoltysiak.deskclock.HomeAlias")
        activity.packageManager.setComponentEnabledSetting(
            cn,
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        Diag.log("Tryb ekranu startowego: " + if (on) "włączony" else "wyłączony")
        if (on) {
            AlertDialog.Builder(activity).setTitle(R.string.p_launcher)
                .setMessage(R.string.launcher_hint).setPositiveButton(android.R.string.ok, null).show()
        }
    }

    private fun enable(key: String, on: Boolean) {
        findPreference(key)?.isEnabled = on
    }

    private fun setupTerytPreferences() {
        val repository = TerytRepository.get(activity)
        (findPreference("imgw_province") as? ListPreference)?.apply {
            entries = (listOf(getString(R.string.teryt_none)) + repository.provinces.map { "${it.name} (${it.code})" }).toTypedArray()
            entryValues = (listOf("") + repository.provinces.map { it.code }).toTypedArray()
            val selected = value
            if (selected == null || (selected.isNotBlank() && repository.unit(selected) == null)) value = "14"
        }
        populateCounties()
        populateMunicipalities()
    }

    private fun populateCounties() {
        val repository = TerytRepository.get(activity)
        val province = repository.unit(prefs.imgwProvinceCode)
        val counties = repository.counties(prefs.imgwProvinceCode)
        (findPreference("imgw_county") as? ListPreference)?.apply {
            entries = (listOf(getString(R.string.teryt_none)) +
                counties.map { "${it.name} — ${province?.name ?: it.provinceCode} (${it.code})" }).toTypedArray()
            entryValues = (listOf("") + counties.map { it.code }).toTypedArray()
            if (counties.none { it.code == value }) value = ""
        }
    }

    private fun populateMunicipalities() {
        val repository = TerytRepository.get(activity)
        val municipalities = repository.municipalities(prefs.imgwCountyCode)
        (findPreference("imgw_municipality") as? ListPreference)?.apply {
            entries = (listOf(getString(R.string.teryt_none)) + municipalities.map { unit ->
                val suffix = unit.kind.takeIf { it.isNotBlank() }?.let { " – $it" } ?: ""
                "${unit.name}$suffix (${unit.code})"
            }).toTypedArray()
            entryValues = (listOf("") + municipalities.map { it.code }).toTypedArray()
            if (municipalities.none { it.code == value }) value = ""
        }
    }

    private fun updateSummaries() {
        val act = activity ?: return
        listOf("date_format", "time_format", "landscape_mode", "global_font", "forecast_days", "loc_mode",
            "fx_intensity", "bright_mode", "bg_mode", "bg_dir", "bg_fit", "frame_interval", "frame_order", "icon_set", "update_channel",
            "imgw_province", "imgw_county", "imgw_municipality").forEach { k ->
            (findPreference(k) as? ListPreference)?.let { it.summary = it.entry ?: "" }
        }
        (findPreference("fx_types") as? MultiSelectListPreference)?.let { p ->
            val entries = p.entries
            val values = p.entryValues
            val sel = p.values
            val names = values.indices.filter { sel.contains(values[it].toString()) }.map { entries[it] }
            p.summary = if (names.isEmpty()) "—" else names.joinToString(", ")
        }
        listOf("coord_lat", "coord_lon").forEach { k ->
            (findPreference(k) as? EditTextPreference)?.let { it.summary = it.text ?: "" }
        }
        (findPreference("imgw_api_url") as? EditTextPreference)?.summary = prefs.imgwApiUrl
        findPreference("keys_mapping")?.let { p ->
            val count = KeyBindings.load(prefs).size
            p.summary = if (count == 0) getString(R.string.keys_mapping_none) else getString(R.string.keys_mapping_count, count)
        }
        enable("keys_mapping", prefs.keysEnabled)
        findPreference("city_search")?.summary = String.format(Locale.US, "%s (%.3f, %.3f)", prefs.cityName, prefs.cityLat, prefs.cityLon)
        val mode = prefs.locMode
        enable("city_search", mode == "city")
        enable("coord_lat", mode == "coords")
        enable("coord_lon", mode == "coords")

        val bm = prefs.brightMode
        enable("bright_fixed", bm == "fixed")
        enable("night_cap", bm == "auto")
        enable("lux_dark", bm == "auto")
        enable("lux_bright", bm == "auto")

        findPreference("sensor_info")?.summary = if (Status.hasLightSensor || hasLightSensor())
            getString(R.string.sensor_yes, if (Status.lastLux >= 0) String.format(Locale.US, "%.0f", Status.lastLux) else "–")
        else getString(R.string.sensor_no)
        enable("daily_restart_time", prefs.dailyRestart)

        val remoteOn = prefs.remoteRadioEnabled
        enable("remote_radio_port", remoteOn)
        (findPreference("remote_radio_port") as? EditTextPreference)?.summary =
            getString(R.string.remote_radio_port_summary, prefs.remoteRadioPort)
        val remoteUrl = currentRemoteRadioUrl()
        findPreference("remote_radio_address")?.isSelectable = remoteOn && remoteUrl != null
        findPreference("remote_radio_address")?.summary = when {
            !remoteOn -> getString(R.string.remote_radio_address_off)
            remoteUrl != null -> getString(R.string.remote_radio_address_value, remoteUrl) + "\n" +
                getString(R.string.remote_radio_qr_tap_hint)
            else -> getString(R.string.remote_radio_address_unavailable)
        }

        val imgwOn = prefs.imgwEnabled
        listOf("imgw_api_url", "imgw_province", "imgw_county", "imgw_municipality", "warning_font_percent")
            .forEach { enable(it, imgwOn) }
        enable("imgw_county", imgwOn && prefs.imgwProvinceCode.isNotBlank())
        enable("imgw_municipality", imgwOn && prefs.imgwCountyCode.isNotBlank())

        // tło
        val bg = prefs.bgMode
        enable("bg_color1", bg == "solid" || bg == "gradient")
        enable("bg_color2", bg == "gradient")
        enable("bg_dir", bg == "gradient")
        enable("day_intensity", bg == "daycycle")
        val img = bg == "image"
        val frameCount = PhotoFrame.count(act)
        enable("bg_frame_manage", true)
        enable("frame_interval", img && frameCount > 1)
        enable("frame_order", img && frameCount > 1)
        enable("bg_fit", img)
        enable("bg_image_dim", img)
        enable("bg_image_gradient", img)
        enable("bg_image_blur", img)
        findPreference("bg_frame_manage")?.summary = if (frameCount > 0)
            getString(R.string.p_frame_count, frameCount) else getString(R.string.p_frame_empty)

        // ikona / obrys
        enable("outline_color", (prefs.outlineWidth) > 0)
        enable("wifi_reconnect_minutes", prefs.wifiReconnectEnabled)

        // kalendarz
        enable("cal_select", prefs.calEnabled)
        val calPref = findPreference("cal_select")
        if (!CalendarReader.hasPermission(act)) {
            calPref?.summary = getString(R.string.cal_no_perm)
        } else {
            Thread {
                val list = CalendarReader.listCalendars(act)
                val n = CalendarReader.selectedIds(prefs, list).count { id -> list.any { it.id.toString() == id } }
                act.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    calPref?.summary = if (list.isEmpty()) getString(R.string.cal_none) else getString(R.string.cal_selected_fmt, n)
                }
            }.start()
        }
        updateUpdateSummary()
    }

    private fun currentRemoteRadioUrl(): String? {
        val act = activity ?: return null
        if (!prefs.remoteRadioEnabled) return null
        val actualPort = prefs.remoteRadioActualPort ?: return null
        return RemoteNetworkAddress.controlUrl(act, actualPort)
    }

    private fun showRemoteRadioQr() {
        val act = activity ?: return
        val address = currentRemoteRadioUrl() ?: return
        val density = resources.displayMetrics.density
        val padding = (20 * density).toInt()
        val imageSize = minOf((resources.displayMetrics.widthPixels * 0.72f).toInt(), (320 * density).toInt())
        val bitmap = try {
            QrCodeGenerator.createBitmap(address, imageSize)
        } catch (e: Exception) {
            Diag.log("Kod QR sterowania radiem: ${e.javaClass.simpleName}")
            Toast.makeText(act, R.string.remote_radio_qr_error, Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(padding, padding, padding, padding / 2)
        }
        box.addView(ImageView(act).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.remote_radio_qr_description)
            setImageBitmap(bitmap)
        }, LinearLayout.LayoutParams(imageSize, imageSize))
        box.addView(TextView(act).apply {
            text = address
            gravity = Gravity.CENTER
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, padding / 2, 0, 0)
        }, LinearLayout.LayoutParams(-1, -2))
        AlertDialog.Builder(act)
            .setTitle(R.string.remote_radio_qr_title)
            .setView(box)
            .setPositiveButton(R.string.close, null)
            .show()
    }

    // ---------------------------------------------------------------- aktualizacje OTA
    private fun updateUpdateSummary() {
        val act = activity ?: return
        val status = findPreference("update_status")
        val install = findPreference("install_update")
        val available = UpdateManager.cachedUpdate(act)
        val lastCheck = UpdateManager.lastCheck(act)
        val lastError = UpdateManager.lastError(act)
        status?.summary = when {
            available != null -> getString(R.string.update_available_summary, available.versionName, available.versionCode)
            lastError.isNotBlank() -> getString(R.string.update_status_error, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, lastError)
            lastCheck > 0L -> {
                val text = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(lastCheck))
                getString(R.string.update_status_checked, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, text)
            }
            else -> getString(R.string.update_status_never, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        }
        install?.isEnabled = available != null
        install?.summary = if (available == null) {
            getString(R.string.p_install_update_none)
        } else {
            getString(R.string.update_available_summary, available.versionName, available.versionCode)
        }
    }

    private fun checkUpdatesManually() {
        val act = activity ?: return
        val pref = findPreference("check_updates")
        pref?.isEnabled = false
        pref?.summary = getString(R.string.update_checking)
        UpdateManager.check(act) { result ->
            if (!isAdded) return@check
            pref?.isEnabled = true
            pref?.summary = getString(R.string.p_check_updates_sum)
            updateUpdateSummary()
            when (result) {
                is UpdateCheckResult.Available -> showUpdateDialog(result.info)
                UpdateCheckResult.UpToDate -> Toast.makeText(act, R.string.update_up_to_date, Toast.LENGTH_LONG).show()
                is UpdateCheckResult.Error -> Toast.makeText(act, getString(R.string.update_check_failed, result.message), Toast.LENGTH_LONG).show()
                UpdateCheckResult.Skipped -> Unit
            }
        }
    }

    private fun showCachedUpdate() {
        val act = activity ?: return
        val info = UpdateManager.cachedUpdate(act) ?: run {
            Toast.makeText(act, R.string.p_install_update_none, Toast.LENGTH_SHORT).show()
            updateUpdateSummary()
            return
        }
        showUpdateDialog(info)
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val act = activity ?: return
        val notes = info.changelog.ifBlank { "—" }
        val message = getString(R.string.update_download_confirm, info.versionName) + "\n\n" +
            getString(R.string.update_changelog, notes)
        AlertDialog.Builder(act)
            .setTitle(R.string.p_install_update)
            .setMessage(message)
            .setPositiveButton(R.string.update_download_install) { _, _ -> prepareInstall(info) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun prepareInstall(info: UpdateInfo) {
        val act = activity ?: return
        if (!UpdateManager.installationAllowed(act)) {
            AlertDialog.Builder(act)
                .setTitle(R.string.update_install_permission_title)
                .setMessage(if (Build.VERSION.SDK_INT >= 26) R.string.update_install_permission_o else R.string.update_install_permission_legacy)
                .setPositiveButton(R.string.update_open_settings) { _, _ -> UpdateManager.openInstallationSettings(act) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        val progress = ProgressDialog(act).apply {
            setTitle(R.string.p_install_update)
            setMessage(getString(R.string.update_downloading))
            setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
            max = 100
            isIndeterminate = true
            setCancelable(false)
            show()
        }
        UpdateManager.downloadAndInstall(
            act,
            info,
            onProgress = { percent ->
                if (percent >= 0) {
                    progress.isIndeterminate = false
                    progress.progress = percent
                    progress.setMessage(getString(R.string.update_progress, percent))
                }
                if (percent >= 100 && progress.isShowing) progress.dismiss()
            },
            onError = { message ->
                if (progress.isShowing) progress.dismiss()
                AlertDialog.Builder(act)
                    .setTitle(R.string.p_install_update)
                    .setMessage(getString(R.string.update_download_failed, message))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        )
    }

    private fun hasLightSensor(): Boolean {
        val sm = activity.getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
        return sm.getDefaultSensor(android.hardware.Sensor.TYPE_LIGHT) != null
    }

    // ---------------------------------------------------------------- kalendarze
    private fun showCalendarChooser() {
        val act = activity ?: return
        if (!CalendarReader.hasPermission(act)) {
            askCalendarPermission()
            Toast.makeText(act, R.string.cal_no_perm, Toast.LENGTH_SHORT).show()
            return
        }
        Thread {
            val list = CalendarReader.listCalendars(act)
            act.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                if (list.isEmpty()) {
                    Toast.makeText(act, R.string.cal_none, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val sel = CalendarReader.selectedIds(prefs, list)
                val checked = BooleanArray(list.size) { sel.contains(list[it].id.toString()) }
                val labels = Array<CharSequence>(list.size) { i ->
                    val ci = list[i]
                    val s = SpannableString("●  ${ci.name}  (${ci.account})")
                    s.setSpan(ForegroundColorSpan(ci.color or 0xFF000000.toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    s
                }
                AlertDialog.Builder(act).setTitle(R.string.p_cal_select)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        val ids = HashSet<String>()
                        for (i in list.indices) if (checked[i]) ids.add(list[i].id.toString())
                        prefs.sp.edit().putStringSet("cal_ids", ids).apply()
                        Diag.log("Wybrane kalendarze: ${ids.size}")
                        updateSummaries()
                    }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
        }.start()
    }

    // ---------------------------------------------------------------- wyszukiwanie miasta
    private fun showCitySearch() {
        val act = activity ?: return
        val input = EditText(act).apply {
            hint = getString(R.string.city_hint)
            setSingleLine()
            setText(prefs.cityName)
            setSelection(text.length)
        }
        AlertDialog.Builder(act).setTitle(R.string.city_search_title).setView(input)
            .setPositiveButton(R.string.search) { _, _ -> doSearch(input.text.toString()) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun doSearch(q: String) {
        if (q.isBlank()) return
        val act = activity ?: return
        Toast.makeText(act, R.string.searching, Toast.LENGTH_SHORT).show()
        val allowHttp = prefs.allowHttp
        Thread {
            val res: List<City>? = try {
                WeatherApi.searchCity(q, allowHttp)
            } catch (e: Exception) {
                Diag.log("Wyszukiwanie miasta: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            act.runOnUiThread {
                if (!isAdded) return@runOnUiThread
                when {
                    res == null -> Toast.makeText(act, R.string.search_error, Toast.LENGTH_LONG).show()
                    res.isEmpty() -> Toast.makeText(act, R.string.search_none, Toast.LENGTH_LONG).show()
                    else -> {
                        val labels = res.map { if (it.detail.isBlank()) it.name else "${it.name} – ${it.detail}" }.toTypedArray()
                        AlertDialog.Builder(act).setTitle(R.string.choose_city)
                            .setItems(labels) { _, which ->
                                val city = res[which]
                                prefs.saveCity(city.name, city.lat, city.lon, city.countryCode)
                                (findPreference("loc_mode") as? ListPreference)?.value = "city"
                                Diag.log("Wybrano miasto: ${city.name} (${city.lat}, ${city.lon})")
                                updateSummaries()
                            }
                            .setNegativeButton(android.R.string.cancel, null).show()
                    }
                }
            }
        }.start()
    }

    // ---------------------------------------------------------------- podgląd efektów
    private fun showPreviewChooser() {
        val act = activity ?: return
        val entries = resources.getStringArray(R.array.fx_entries)
        val values = resources.getStringArray(R.array.fx_values)
        AlertDialog.Builder(act).setTitle(R.string.p_fx_preview)
            .setItems(entries) { _, which ->
                prefs.sp.edit().putString("preview_fx", values[which])
                    .putLong("preview_until", System.currentTimeMillis() + 20_000L).commit()
                Toast.makeText(act, R.string.preview_started, Toast.LENGTH_SHORT).show()
                act.finish()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // ---------------------------------------------------------------- diagnostyka
    private fun showDiagnostics() {
        val act = activity ?: return
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append("Wersja: ").append(BuildConfig.VERSION_NAME).append('\n')
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
        sb.append("Urządzenie: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("Lokalizacja: ").append(Status.location).append('\n')
        sb.append("Ostatnie pobranie: ").append(if (Status.lastFetch > 0) df.format(Date(Status.lastFetch)) else "–").append('\n')
        sb.append("Połączenie: ").append(Status.lastTransport).append('\n')
        sb.append("Ostatni błąd: ").append(Status.lastError).append('\n')
        sb.append("Kalendarz – uprawnienie: ").append(if (CalendarReader.hasPermission(act)) "tak" else "nie").append('\n')
        sb.append("Czujnik światła: ").append(if (Status.hasLightSensor) String.format(Locale.US, "tak, %.0f lx", Status.lastLux) else "brak").append('\n')
        sb.append("Jasność: ").append(if (Status.brightness >= 0) String.format(Locale.US, "%.0f%%", Status.brightness * 100) else "–").append('\n')
        sb.append("Jakość efektów: ").append(String.format(Locale.US, "%.0f%%", Status.effectsQuality * 100)).append('\n')
        sb.append("Zegar systemowy poprawny: ").append(if (TimeSource.systemValid()) "tak" else "nie").append("\n\n")
        val base = sb.toString()
        Toast.makeText(act, R.string.reading_sensors, Toast.LENGTH_SHORT).show()
        SensorDiagnostics.collect(act) { sensors ->
            if (!isAdded) return@collect
            val text = base + sensors + "\nDziennik / Log:\n" + Diag.text().ifBlank { "(empty)" }
            val pad = (16 * resources.displayMetrics.density).toInt()
            val tv = TextView(act).apply {
                this.text = text
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setPadding(pad, pad, pad, pad)
                setTextIsSelectable(true)
            }
            val scroll = ScrollView(act).apply { addView(tv) }
            AlertDialog.Builder(act).setTitle(R.string.p_diag).setView(scroll)
                .setPositiveButton(R.string.close, null)
                .setNeutralButton(R.string.clear) { _, _ -> Diag.clear() }
                .show()
        }
    }
}
