@file:Suppress("DEPRECATION")

package pl.msoltysiak.deskclock

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.graphics.Typeface
import android.provider.CalendarContract
import android.view.Gravity
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.exitProcess

class MainActivity : Activity() {

    private fun lowPriorityExecutor(name: String): ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
            task.run()
        }, name).apply { isDaemon = true }
    }

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var bgView: BackgroundView
    private lateinit var backFx: EffectsView
    private lateinit var face: ClockFaceView
    private lateinit var frontFx: EffectsView
    private lateinit var dimView: View
    private lateinit var brightness: BrightnessController
    private lateinit var wifiReconnect: WifiReconnect
    private lateinit var radio: RadioCoordinator
    private lateinit var osd: OsdView

    // Klawiatura / pilot: przypisania i stan bieżącego naciśnięcia
    private var keysOn = false
    private var keyMap: Map<String, KeyAction> = emptyMap()
    private var keyDownCode = -1
    private var keyLongFired = false
    private var pendingLongAction: KeyAction? = null
    private val longPressTask = Runnable {
        keyLongFired = true
        pendingLongAction?.let { runKeyAction(it) }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = lowPriorityExecutor("DeskClock-weather-network")
    private val calExecutor: ExecutorService = lowPriorityExecutor("DeskClock-calendar")
    private val calendarObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            refreshCalendar()
        }
    }

    private var weather: WeatherData? = null
    private var warnings: List<WeatherWarning> = emptyList()
    private var currentWarning: WeatherWarning? = null
    private val warningSource: WarningSource = ImgwWarningSource()
    private var warningCycleKey = ""
    private var warningCycleStarted = 0L
    private var warningConfigKey = ""
    private var fetching = false
    private var lastError: String? = null

    private var dateFmt = SimpleDateFormat("d MMM yyyy EEEE", Locale.getDefault())
    private var timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var ampmFmt: SimpleDateFormat? = null
    private val isoDay = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private var lastMinuteKey = -1L
    private var lastSsidCheck = 0L
    private var lastShift = 0L
    private var shiftIndex = 0
    private var lastLocRequest = 0L
    private var previewActive = false
    private var permissionAsked = false
    private var lastDark = false
    private var calLoading = false
    private var calendarRefreshPending = false
    private var calendarObserverRegistered = false
    private val startedAt = SystemClock.elapsedRealtime()
    private var wifiLock: WifiManager.WifiLock? = null
    private var refreshCycleNumber = 1
    private var refreshCycleStartedAt = 0L

    companion object {
        private var lastDailyRestartDay = -1

        private const val REFRESH_CYCLE_MS = 300_000L
        private const val WEATHER_OFFSET_MS = 10_000L
        private const val CALENDAR_OFFSET_MS = 90_000L
        private const val UPDATE_OFFSET_MS = 270_000L
        private const val WEATHER_INTERVAL_MS = 15L * 60L * 1000L
        private const val NO_VALUE = "\u2013"

        /** Ustaw false, aby jutrzejszy komunikat kończył się na „Jutro …; 80%”. */
        private const val SHOW_START_TIME_FOR_TOMORROW = true
    }

    // ================================================================ cykl życia
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        CalendarSyncScheduler.schedule(this)
        wifiReconnect = WifiReconnect(this, prefs)
        migrate()
        setupWindow()

        root = FrameLayout(this)
        bgView = BackgroundView(this)
        backFx = EffectsView(this, front = false)
        face = ClockFaceView(this)
        frontFx = EffectsView(this, front = true)
        dimView = View(this).apply { setBackgroundColor(0xFF000000.toInt()); alpha = 0f }
        val mp = FrameLayout.LayoutParams.MATCH_PARENT
        root.addView(bgView, FrameLayout.LayoutParams(mp, mp))
        root.addView(backFx, FrameLayout.LayoutParams(mp, mp))
        root.addView(face, FrameLayout.LayoutParams(mp, mp))
        root.addView(frontFx, FrameLayout.LayoutParams(mp, mp))
        root.addView(dimView, FrameLayout.LayoutParams(mp, mp))
        osd = OsdView(this)
        root.addView(osd, FrameLayout.LayoutParams(mp, mp))
        setContentView(root)
        radio = RadioCoordinator(this, face, RadioHooks(
            refresh = { restartRefreshCycle() },
            nextPhoto = { bgView.nextPhoto() },
            isPhotoFrame = { bgView.isPhotoFrame() }
        ))

        setupInsets()
        setupGestures()

        brightness = BrightnessController(this, prefs) { overlay, dark -> onDimChanged(overlay, dark) }

        weather = WeatherData.fromJson(prefs.weatherJson)
        warnings = WeatherWarningCache.fromJson(prefs.warningJson)
        weather?.let { Status.lastFetch = it.fetchedAt; Status.lastTransport = it.transport }
        Diag.log("Start aplikacji ${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
        handler.postDelayed({ if (!isFinishing) RemoteDocuments.maybeShowStartup(this) }, 700L)
        restartRefreshCycle()
    }

    /** Jednorazowe dostosowanie ustawień po aktualizacji. */
    private fun migrate() {
        val sp = prefs.sp
        if (!sp.getBoolean("migr_sleet", false)) {
            val set = try { sp.getStringSet("fx_types", null) } catch (e: ClassCastException) { null }
            val ed = sp.edit()
            if (set != null && !set.contains("sleet")) ed.putStringSet("fx_types", HashSet(set).apply { add("sleet") })
            ed.putBoolean("migr_sleet", true).apply()
        }
        if (!sp.getBoolean("migr_flexible_layout", false)) {
            val oldForecast = try { sp.getBoolean("show_forecast", true) } catch (_: ClassCastException) { true }
            val ed = sp.edit().putBoolean("migr_flexible_layout", true)
            if (!sp.contains("forecast_days")) ed.putString("forecast_days", if (oldForecast) "3" else "0")
            ed.apply()
        }
        if (!sp.contains("city_country_code")) {
            val inPoland = prefs.cityLat in 49.0..54.9 && prefs.cityLon in 14.0..24.3
            sp.edit().putString("city_country_code", if (inPoland) "PL" else "").apply()
        }
    }

    override fun onResume() {
        super.onResume()
        applySettings()
        hideSystemUi()
        brightness.start()
        acquireWifiLock()
        radio.startForForeground(prefs.remoteRadioEnabled, prefs.remoteRadioPort)
        maybeAskPermission()
        registerCalendarObserver()
        backFx.setRunning(true)
        frontFx.setRunning(true)
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        handler.removeCallbacks(longPressTask)
        keyDownCode = -1
        osd.hideNow()
        unregisterCalendarObserver()
        brightness.stop()
        backFx.setRunning(false)
        frontFx.setRunning(false)
        releaseWifiLock()
        super.onPause()
    }

    override fun onStop() {
        // Bez usługi działającej w tle: po zniknięciu głównego ekranu zawsze zapada cisza.
        if (::radio.isInitialized) radio.stopForBackground()
        super.onStop()
    }

    override fun onDestroy() {
        removeRefreshCycleCallbacks()
        if (::radio.isInitialized) radio.release()
        executor.shutdownNow()
        calExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onBackPressed() {
        if (prefs.launcherMode) return
        super.onBackPressed()
    }

    // ================================================================ klawiatura / pilot
    /**
     * Przechwytywane są tylko przypisane klawisze; pozostałe działają jak dotąd.
     * Klawisz z samym krótkim naciśnięciem reaguje od razu. Gdy ma też akcję długą,
     * krótka wykona się po puszczeniu klawisza, a długa po 600 ms trzymania (raz).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!keysOn || keyMap.isEmpty()) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        val shortAction = keyMap[KeyBindings.key(code, false)]
        val longAction = keyMap[KeyBindings.key(code, true)]
        if (shortAction == null && longAction == null) return super.dispatchKeyEvent(event)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                handler.removeCallbacks(longPressTask)
                keyLongFired = false
                if (longAction == null) {
                    keyDownCode = -1
                    shortAction?.let { runKeyAction(it) }
                } else {
                    keyDownCode = code
                    pendingLongAction = longAction
                    handler.postDelayed(longPressTask, KeyBindings.LONG_PRESS_MS)
                }
            }
            KeyEvent.ACTION_UP -> if (code == keyDownCode) {
                handler.removeCallbacks(longPressTask)
                keyDownCode = -1
                if (!keyLongFired) shortAction?.let { runKeyAction(it) }
            }
        }
        return true
    }

    private fun runKeyAction(action: KeyAction) {
        try {
            when (action) {
                KeyAction.VOL_UP -> osd.show(OsdView.Icon.VOLUME_UP, "+ " + radio.stepVolume(5))
                KeyAction.VOL_DOWN -> osd.show(OsdView.Icon.VOLUME_DOWN, "\u2212 " + radio.stepVolume(-5))
                KeyAction.STATION_NEXT -> osd.show(OsdView.Icon.RADIO, if (radio.stepStation(1)) ">>" else NO_VALUE)
                KeyAction.STATION_PREV -> osd.show(OsdView.Icon.RADIO, if (radio.stepStation(-1)) "<<" else NO_VALUE)
                KeyAction.RADIO_TOGGLE -> osd.show(OsdView.Icon.RADIO, when (radio.toggleRadio()) {
                    true -> "ON"; false -> "OFF"; null -> NO_VALUE
                })
                KeyAction.BT_TOGGLE -> osd.show(OsdView.Icon.BLUETOOTH, when (radio.toggleBluetooth()) {
                    true -> "ON"; false -> "OFF"; null -> NO_VALUE
                })
                KeyAction.PHOTO_NEXT -> osd.show(OsdView.Icon.PHOTO, if (bgView.nextPhoto()) ">>" else NO_VALUE)
                KeyAction.SLEEP -> osd.show(OsdView.Icon.SLEEP, when (val minutes = radio.cycleSleepTimer()) {
                    null -> NO_VALUE; 0 -> "OFF"; else -> minutes.toString()
                })
                KeyAction.REFRESH -> {
                    restartRefreshCycle()
                    osd.show(OsdView.Icon.REFRESH)
                }
                else -> if (action.favorite > 0) {
                    osd.show(OsdView.Icon.HEART, if (radio.playFavorite(action.favorite)) action.favorite.toString() else NO_VALUE)
                }
            }
        } catch (e: Exception) {
            Diag.log("Klawisz ${action.id}: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ================================================================ okno / pełny ekran
    private fun setupWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }
        if (Build.VERSION.SDK_INT < 30) {
            window.decorView.setOnSystemUiVisibilityChangeListener { vis ->
                if (vis and View.SYSTEM_UI_FLAG_FULLSCREEN == 0) {
                    handler.removeCallbacks(hideRunnable)
                    handler.postDelayed(hideRunnable, 2500)
                }
            }
        }
    }

    private val hideRunnable = Runnable { hideSystemUi() }

    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN)
        }
    }

    private fun setupInsets() {
        if (Build.VERSION.SDK_INT >= 28) {
            root.setOnApplyWindowInsetsListener { _, insets ->
                val cut = insets.displayCutout
                if (cut != null) face.safe.set(cut.safeInsetLeft, cut.safeInsetTop, cut.safeInsetRight, cut.safeInsetBottom)
                else face.safe.set(0, 0, 0, 0)
                face.invalidate()
                insets
            }
        }
    }

    /** Tylko orientacja pozioma (z opcją obrotu o 180°). */
    private fun applyOrientation() {
        val o = when (prefs.landscapeMode) {
            "normal" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            "reverse" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != o) requestedOrientation = o
    }

    // ================================================================ gesty
    private fun setupGestures() {
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (face.isUpdateBadgeAt(e.x, e.y)) {
                    startActivity(Intent(this@MainActivity, SettingsActivity::class.java).apply {
                        putExtra(SettingsActivity.EXTRA_OPEN_SCREEN, SettingsActivity.SCREEN_UPDATES)
                    })
                } else {
                    when (face.topmostElementAt(e.x, e.y)) {
                        LayoutElementId.WARNING -> currentWarning?.let { showWarningDetails(it) }
                        LayoutElementId.RADIO -> radio.openPanel()
                        LayoutElementId.CLOCK -> restartRefreshCycle()
                    }
                }
                hideSystemUi()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                when (val element = face.topmostElementAt(e.x, e.y)) {
                    LayoutElementId.CLOCK -> startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    null -> Unit
                    else -> startActivity(Intent(this@MainActivity, LayoutEditorActivity::class.java).apply {
                        putExtra(LayoutEditorActivity.EXTRA_SELECTED_ELEMENT, element)
                    })
                }
            }
        })
        root.setOnTouchListener { _, ev -> gd.onTouchEvent(ev); true }
    }

    /**
     * Pięciominutowy cykl jest liczony od startu aplikacji. Dotknięcie zegara
     * zeruje go do n=1; nie uruchamia żadnego ciężkiego zadania na wątku UI.
     */
    private fun restartRefreshCycle() {
        removeRefreshCycleCallbacks()
        refreshCycleNumber = 1
        refreshCycleStartedAt = SystemClock.uptimeMillis()
        scheduleRefreshCycle(refreshCycleStartedAt)
        Diag.log("Cykl odświeżania: start n=1")
    }

    private val weatherCycleTask = Runnable {
        if (!isFinishing && refreshCycleNumber == 1) fetchWeatherInBackground()
    }

    private val calendarCycleTask = Runnable {
        if (!isFinishing) refreshCalendar()
    }

    private val updateCycleTask = Runnable {
        if (isFinishing) return@Runnable
        val channel = UpdateManager.channel(applicationContext)
        if (channel == UpdateManager.CHANNEL_BETA || refreshCycleNumber == 3) {
            UpdateManager.check(applicationContext) { result ->
                when (result) {
                    is UpdateCheckResult.Available -> Diag.log("OTA $channel: dostępna wersja ${result.info.versionName}")
                    is UpdateCheckResult.Error -> Diag.log("OTA $channel: ${result.message}")
                    UpdateCheckResult.UpToDate -> Diag.log("OTA $channel: brak nowszej wersji")
                    UpdateCheckResult.Skipped -> Unit
                }
            }
        }
    }

    private val nextRefreshCycleTask = Runnable {
        if (isFinishing) return@Runnable
        refreshCycleNumber = if (refreshCycleNumber >= 3) 1 else refreshCycleNumber + 1
        refreshCycleStartedAt += REFRESH_CYCLE_MS
        scheduleRefreshCycle(refreshCycleStartedAt)
        Diag.log("Cykl odświeżania: n=$refreshCycleNumber")
    }

    private fun scheduleRefreshCycle(startAt: Long) {
        if (refreshCycleNumber == 1) handler.postAtTime(weatherCycleTask, startAt + WEATHER_OFFSET_MS)
        handler.postAtTime(calendarCycleTask, startAt + CALENDAR_OFFSET_MS)
        handler.postAtTime(updateCycleTask, startAt + UPDATE_OFFSET_MS)
        handler.postAtTime(nextRefreshCycleTask, startAt + REFRESH_CYCLE_MS)
    }

    private fun removeRefreshCycleCallbacks() {
        handler.removeCallbacks(weatherCycleTask)
        handler.removeCallbacks(calendarCycleTask)
        handler.removeCallbacks(updateCycleTask)
        handler.removeCallbacks(nextRefreshCycleTask)
    }

    // ================================================================ ustawienia
    private fun applySettings() {
        applyOrientation()
        warnings = WeatherWarningCache.fromJson(prefs.warningJson)
        val loc = if (Locale.getDefault().language == "pl") Locale("pl", "PL") else Locale.UK
        dateFmt = try { SimpleDateFormat(prefs.dateFormat, loc) } catch (e: Exception) { SimpleDateFormat("d MMM yyyy EEEE", loc) }
        if (prefs.use24h) {
            timeFmt = SimpleDateFormat("HH:mm", loc); ampmFmt = null
        } else {
            timeFmt = SimpleDateFormat("h:mm", loc); ampmFmt = SimpleDateFormat("a", loc)
        }

        val density = resources.displayMetrics.density
        face.layout = prefs.loadLayout()
        face.globalFontKey = prefs.globalFont
        face.forecastDays = prefs.forecastDays
        face.showWifiName = prefs.showWifi
        face.textColor = prefs.textColor
        face.outlinePx = prefs.outlineWidth * density
        face.outlineColor = prefs.outlineColor
        face.tempColors = prefs.tempColors
        face.iconOpacity = prefs.iconOpacity
        face.iconDim = prefs.iconDim
        face.iconSet = prefs.iconSet
        face.edgePercent = prefs.edgePercent
        face.avoidCamera = prefs.avoidCamera
        face.calendarFontPercent = prefs.calendarFontPercent
        face.warningFontPercent = prefs.warningFontPercent
        if (!prefs.burnIn) { face.shiftX = 0f; face.shiftY = 0f }

        bgView.configure(prefs, weather)
        keysOn = prefs.keysEnabled
        keyMap = KeyBindings.load(prefs)
        radio.updateRdsText()

        previewActive = prefs.previewFx != null && System.currentTimeMillis() < prefs.previewUntil

        // Zmiana lokalizacji lub modelu rozpoczyna nowy cykl; pogoda ruszy po 10 s.
        val target = currentLocation()
        val w = weather
        if (target != null && (w == null || w.locKey != WeatherApi.locKey(target.first, target.second, prefs.weatherModel))) {
            restartRefreshCycle()
        }
        val newWarningConfig = listOf(prefs.imgwEnabled.toString(), prefs.imgwApiUrl,
            prefs.imgwCountyCode, prefs.imgwMunicipalityCode, prefs.imgwEligibleLocation.toString()).joinToString("|")
        if (newWarningConfig != warningConfigKey) {
            warningConfigKey = newWarningConfig
            restartRefreshCycle()
        }
        lastMinuteKey = -1L
        lastSsidCheck = 0L
        configureEffects()
        updateWeatherTexts()
        updateWarningDisplay(force = true)
        updateClock()
    }

    private fun maybeAskPermission() {
        if (permissionAsked || Build.VERSION.SDK_INT < 23) return
        val need = ArrayList<String>()
        if ((prefs.locMode == "auto" || prefs.showWifi) && !LocationHelper.hasFinePermission(this)) {
            need.add(Manifest.permission.ACCESS_FINE_LOCATION)
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (prefs.calEnabled && !CalendarReader.hasPermission(this)) {
            need.add(Manifest.permission.READ_CALENDAR)
        }
        if (need.isNotEmpty()) {
            permissionAsked = true
            requestPermissions(need.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        lastSsidCheck = 0L
        lastLocRequest = 0L
        registerCalendarObserver()
        refreshCalendar()
    }

    // ================================================================ zegar (co 0,5 s)
    private val tick = object : Runnable {
        override fun run() {
            try { onTick() } catch (e: Exception) { Diag.log("Błąd w pętli: ${e.message}") }
            handler.postDelayed(this, 500)
        }
    }

    private fun onTick() {
        updateClock()
        brightness.update()
        updateWarningDisplay(force = false)
        wifiReconnect.tick()

        val el = SystemClock.elapsedRealtime()
        if (lastSsidCheck == 0L || el - lastSsidCheck > 30_000L) {
            lastSsidCheck = el
            face.ssidText = if (prefs.showWifi) readNetworkName() else ""
            face.invalidate()
        }
        if (prefs.locMode == "auto" && (lastLocRequest == 0L || el - lastLocRequest > 24 * 3600_000L)) {
            lastLocRequest = el
            requestAutoLocation()
        }
        if (prefs.burnIn && el - lastShift > 120_000L) {
            lastShift = el
            shiftIndex = (shiftIndex + 1) % 9
            val m = min(face.width, face.height) * 0.012f
            face.shiftX = ((shiftIndex % 3) - 1) * m
            face.shiftY = ((shiftIndex / 3) - 1) * m
            face.invalidate()
        }
        if (previewActive && System.currentTimeMillis() > prefs.previewUntil) {
            previewActive = false
            prefs.sp.edit().remove("preview_fx").apply()
            configureEffects()
        }
        checkDailyRestart()
    }

    private fun updateClock() {
        if (!TimeSource.valid()) {
            if (face.timeText != "--:--") {
                face.timeText = "--:--"; face.ampmText = ""
                face.dateText = getString(R.string.waiting_for_time)
                face.invalidate()
            }
            return
        }
        val now = TimeSource.now()
        val minuteKey = now / 60_000L
        if (minuteKey == lastMinuteKey) return
        lastMinuteKey = minuteKey
        val d = Date(now)
        face.timeText = timeFmt.format(d)
        face.ampmText = ampmFmt?.format(d) ?: ""
        face.dateText = dateFmt.format(d)
        updateWeatherTexts()
    }

    // ================================================================ kalendarz
    private fun registerCalendarObserver() {
        if (calendarObserverRegistered || !prefs.calEnabled || !CalendarReader.hasPermission(this)) return
        try {
            contentResolver.registerContentObserver(CalendarContract.Events.CONTENT_URI, true, calendarObserver)
            calendarObserverRegistered = true
        } catch (e: Exception) {
            Diag.log("Kalendarz – nie udało się włączyć obserwatora: ${e.message}")
        }
    }

    private fun unregisterCalendarObserver() {
        if (!calendarObserverRegistered) return
        try {
            contentResolver.unregisterContentObserver(calendarObserver)
        } catch (_: Exception) {
        } finally {
            calendarObserverRegistered = false
        }
    }

    private fun refreshCalendar() {
        if (!prefs.calEnabled || !TimeSource.valid()) {
            calendarRefreshPending = false
            if (face.calText.isNotEmpty()) { face.calText = ""; face.invalidate() }
            return
        }
        if (calLoading) {
            calendarRefreshPending = true
            return
        }
        calendarRefreshPending = false
        calLoading = true
        val now = TimeSource.now()
        val ctx = applicationContext
        try {
            calExecutor.execute {
                val text = try { CalendarReader.todayText(ctx, prefs, now) } catch (e: Exception) { "" }
                handler.post {
                    calLoading = false
                    if (text != face.calText) {
                        face.calText = text
                        face.invalidate()
                    }
                    if (calendarRefreshPending) refreshCalendar()
                }
            }
        } catch (e: Exception) {
            calLoading = false
        }
    }

    // ================================================================ ostrzeżenia meteorologiczne
    private fun updateWarningDisplay(force: Boolean) {
        val now = TimeSource.now()
        val active = if (prefs.imgwEnabled && prefs.imgwEligibleLocation) warnings
            .filter { it.appliesTo(prefs.imgwMunicipalityCode) && it.isVisible(now) }
            .sortedWith(WeatherWarningOrder.at(now))
        else emptyList()
        val key = active.joinToString("|") { it.id }
        if (key != warningCycleKey) {
            warningCycleKey = key
            warningCycleStarted = now
        }
        val selected = if (active.isEmpty()) null else {
            val index = (((now - warningCycleStarted).coerceAtLeast(0L) / 8_000L) % active.size).toInt()
            active[index]
        }
        val selectedLine = selected?.let { warningDisplayLine(it, now) } ?: ""
        if (force || selected?.id != currentWarning?.id || face.warningText != selectedLine) {
            currentWarning = selected
            face.warningText = selectedLine
            face.warningColor = warningColor(selected?.level ?: 1)
            face.invalidate()
        }
    }

    private fun warningDisplayLine(warning: WeatherWarning, now: Long): String {
        val base = warning.displayLine()
        return if (warning.validFrom > now) {
            val starts = getString(R.string.warning_starts_at, ImgwTime.formatClock(warning.validFrom))
            if (ImgwTime.isTomorrow(warning.validFrom, now)) {
                val tomorrow = getString(R.string.warning_tomorrow, base)
                if (SHOW_START_TIME_FOR_TOMORROW) "$tomorrow; $starts" else tomorrow
            } else {
                "$base; $starts"
            }
        } else if (warning.validTo > ImgwTime.endOfToday(now)) {
            "$base; ${getString(R.string.warning_until_tomorrow)}"
        } else {
            "$base; ${getString(R.string.warning_ends_at, ImgwTime.formatClock(warning.validTo))}"
        }
    }

    private fun warningColor(level: Int): Int = when (level) {
        1 -> 0xFFFFD54F.toInt() // żółty
        2 -> 0xFFFF9800.toInt() // pomarańczowy
        3 -> 0xFFF44336.toInt() // czerwony — najwyższy standardowy stopień IMGW
        else -> 0xFF9C27B0.toInt() // rezerwa dla niestandardowego/przyszłego stopnia 4+
    }

    private fun showWarningDetails(warning: WeatherWarning) {
        val probability = warning.probability.trim().removeSuffix("%").ifBlank { "—" }
        val lines = ArrayList<String>()
        lines += getString(R.string.warning_probability, probability)
        lines += getString(R.string.warning_valid_from, ImgwTime.format(warning.validFrom))
        lines += getString(R.string.warning_valid_to, ImgwTime.format(warning.validTo))
        if (warning.body.isNotBlank()) lines += "\n${warning.body}"
        if (warning.comment.isNotBlank() && !warning.comment.trim().equals("Brak.", ignoreCase = true)) {
            lines += "\n${warning.comment.trim()}"
        }
        if (warning.office.isNotBlank()) lines += "\n${getString(R.string.warning_office, warning.office)}"
        lines += getString(R.string.warning_source, ImgwWarningSource.SOURCE_NAME)
        lines += "\n${getString(R.string.imgw_attribution)}"
        val density = resources.displayMetrics.density
        val title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBaselineAligned(true)
            setPadding((24 * density).toInt(), (14 * density).toInt(), (24 * density).toInt(), (4 * density).toInt())
        }
        val titleText = TextView(this).apply {
            text = warning.eventName
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        title.addView(WarningTriangleView(this).apply {
            warningColor = this@MainActivity.warningColor(warning.level)
            matchText(titleText.paint)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            rightMargin = (10 * density).toInt()
        })
        title.addView(titleText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(title)
            .setMessage(lines.joinToString("\n"))
            .setPositiveButton(R.string.close, null)
            .create()
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        handler.postDelayed({ if (!isFinishing && dialog.isShowing) dialog.dismiss() }, 30_000L)
    }

    /** Wywoływane wyłącznie razem z cyklem odświeżania pogody. */
    private fun refreshWarningsInBackground() {
        if (!prefs.imgwEnabled || !prefs.imgwEligibleLocation || prefs.imgwCountyCode.isBlank()) {
            handler.post { updateWarningDisplay(force = true) }
            return
        }
        val url = prefs.imgwApiUrl
        if (url.isBlank()) return
        try {
            val fetched = warningSource.fetch(url, prefs.imgwCountyCode, prefs.allowHttp)
            handler.post {
                warnings = fetched
                prefs.warningJson = WeatherWarningCache.toJson(fetched)
                updateWarningDisplay(force = true)
            }
        } catch (e: Exception) {
            Diag.log("Pobieranie ostrzeżeń ${warningSource.sourceName} nieudane – ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    // ================================================================ pogoda
    private fun currentLocation(): Pair<Double, Double>? = when (prefs.locMode) {
        "auto" -> if (prefs.hasAuto) Pair(prefs.autoLat, prefs.autoLon) else Pair(prefs.cityLat, prefs.cityLon)
        "coords" -> {
            val la = prefs.coordLat; val lo = prefs.coordLon
            if (la != null && lo != null && la in -90.0..90.0 && lo in -180.0..180.0) Pair(la, lo) else null
        }
        else -> Pair(prefs.cityLat, prefs.cityLon)
    }

    private fun requestAutoLocation() {
        LocationHelper.request(this, { lat, lon ->
            val changed = !prefs.hasAuto ||
                Math.abs(prefs.autoLat - lat) > 0.02 || Math.abs(prefs.autoLon - lon) > 0.02
            prefs.saveAuto(lat, lon)
            if (changed) {
                Diag.log(String.format(Locale.US, "Lokalizacja automatyczna: %.4f, %.4f", lat, lon))
                restartRefreshCycle()
            }
        }, { err ->
            Diag.log("Lokalizacja automatyczna: $err")
        })
    }

    private fun fetchWeatherInBackground() {
        if (fetching) return
        val loc = currentLocation()
        if (loc == null) {
            lastError = getString(R.string.no_location)
            updateWeatherTexts()
            return
        }
        fetching = true
        val allowHttp = prefs.allowHttp
        val model = prefs.weatherModel
        Status.location = String.format(Locale.US, "%s %.4f, %.4f (%s)", prefs.locMode, loc.first, loc.second, model)
        executor.execute {
            try {
                val (data, serverDate) = WeatherApi.fetch(loc.first, loc.second, model, allowHttp)
                handler.post {
                    TimeSource.onServerDate(serverDate)
                    val stamped = data.copy(fetchedAt = TimeSource.now())
                    weather = stamped
                    prefs.weatherJson = stamped.toJson()
                    fetching = false
                    lastError = null
                    Status.lastFetch = stamped.fetchedAt
                    Status.lastTransport = stamped.transport
                    bgView.setWeather(stamped)
                    lastMinuteKey = -1L
                    configureEffects()
                    updateWeatherTexts()
                    updateClock()
                }
            } catch (e: Exception) {
                val msg = "${e.javaClass.simpleName}: ${e.message}"
                Diag.log("Pobieranie pogody nieudane – $msg")
                handler.post {
                    fetching = false
                    lastError = msg
                    Status.lastError = msg
                    updateWeatherTexts()
                }
            } finally {
                // IMGW jest odświeżane bezpośrednio po zakończeniu próby pobrania pogody.
                refreshWarningsInBackground()
            }
        }
    }

    private fun plainTemp(v: Double): String {
        val r = v.roundToInt()
        return if (r < 0) "-${-r}" else "${if (r == 0) 0 else r}"
    }

    /** Krótki zapis z myślnikiem zgodnym z Androidem 4.4: 3°, -1°. */
    private fun shortTemp(v: Double): String {
        val r = v.roundToInt()
        return if (r < 0) "-${-r}°" else "$r°"
    }

    private fun buildForecast(w: WeatherData): List<FcItem> {
        val days = prefs.forecastDays
        if (days <= 0) return emptyList()
        val today = isoDay.format(Date(TimeSource.now()))
        val names = resources.getStringArray(R.array.day_short)
        val cal = Calendar.getInstance()
        return w.nextDays(today, days).mapNotNull { d ->
            try {
                cal.time = isoDay.parse(d.date) ?: return@mapNotNull null
                val name = names[(cal.get(Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6)]
                FcItem(name, d.kind, shortTemp(d.tMax) + "/" + shortTemp(d.tMin))
            } catch (e: Exception) { null }
        }
    }

    private fun updateWeatherTexts() {
        val w = weather
        if (w == null) {
            face.kind = null
            face.tempValue = null
            face.forecast = emptyList()
            face.tempText = ""; face.minText = ""; face.maxText = ""
            face.pressureText = ""
            face.updateText = "--:--"
            face.refreshing = fetching
            face.updateWarn = lastError != null
        } else {
            face.kind = w.kind
            face.isDay = w.isDay
            face.tempValue = w.temp
            face.tempText = plainTemp(w.temp)
            face.minText = "↓ ${shortTemp(w.tMin)}"
            face.maxText = "↑ ${shortTemp(w.tMax)}"
            face.forecast = buildForecast(w)
            val staleAfter = 2 * WEATHER_INTERVAL_MS
            val stale = TimeSource.now() - w.fetchedAt > staleAfter
            val hhmm = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(w.fetchedAt))
            face.updateText = hhmm
            face.refreshing = fetching
            face.updateWarn = stale
            face.pressureText = w.pressure?.let { pressure ->
                val p = pressure.roundToInt()
                val d = (w.pressureDelta3h ?: 0.0).roundToInt()
                if (abs(d) >= 2) "$p hPa ${if (d > 0) "↗" else "↘"} (${if (d > 0) "+$d" else "-${abs(d)}"} hPa)"
                else "$p hPa →"
            } ?: ""
        }
        face.invalidate()
    }

    // ================================================================ efekty
    private fun configureEffects() {
        val set = HashSet<Fx>()
        var strength = 1f
        var cover = 60
        if (previewActive) {
            if (prefs.previewFx == "sleet") {
                set += Fx.RAIN; set += Fx.SNOW; set += Fx.CLOUDS; cover = 90; strength = 0.5f
            } else when (Fx.byKey(prefs.previewFx)) {
                Fx.RAIN -> { set += Fx.RAIN; set += Fx.CLOUDS; cover = 90; strength = 0.8f }
                Fx.SNOW -> { set += Fx.SNOW; set += Fx.CLOUDS; cover = 90; strength = 0.8f }
                Fx.STORM -> { set += Fx.STORM; set += Fx.CLOUDS; cover = 100 }
                Fx.CLOUDS -> { set += Fx.CLOUDS; cover = 60 }
                Fx.SUN -> set += Fx.SUN
                Fx.FOG -> set += Fx.FOG
                Fx.STARS -> set += Fx.STARS
                null -> {}
            }
        } else {
            val w = weather
            if (prefs.effectsEnabled && w != null) {
                cover = w.cloudCover
                val p = w.precipitation.toFloat()
                val enabled = prefs.effectTypes
                when (w.kind) {
                    WeatherKind.CLEAR -> set += if (w.isDay) Fx.SUN else Fx.STARS
                    WeatherKind.PARTLY -> {
                        set += Fx.CLOUDS; cover = max(cover, 35)
                        set += if (w.isDay) Fx.SUN else Fx.STARS
                    }
                    WeatherKind.CLOUDY -> { set += Fx.CLOUDS; cover = max(cover, 85) }
                    WeatherKind.FOG -> set += Fx.FOG
                    WeatherKind.DRIZZLE -> { set += Fx.RAIN; set += Fx.CLOUDS; strength = 0.3f; cover = max(cover, 85) }
                    WeatherKind.RAIN -> {
                        set += Fx.RAIN; set += Fx.CLOUDS; cover = max(cover, 85)
                        strength = (0.45f + p / 5f).coerceIn(0.45f, 1f)
                    }
                    WeatherKind.SLEET -> {
                        set += Fx.CLOUDS; cover = max(cover, 85)
                        // deszcz ze śniegiem: krople + płatki, każde słabsze niż osobno
                        if (enabled.contains("sleet")) { set += Fx.RAIN; set += Fx.SNOW }
                        strength = (0.3f + p / 6f).coerceIn(0.3f, 0.6f)
                    }
                    WeatherKind.SNOW -> {
                        set += Fx.SNOW; set += Fx.CLOUDS; cover = max(cover, 85)
                        strength = (0.4f + p / 2f).coerceIn(0.4f, 1f)
                    }
                    WeatherKind.STORM -> { set += Fx.STORM; set += Fx.CLOUDS; cover = 100 }
                }
                if (w.kind != WeatherKind.SLEET) set.retainAll { enabled.contains(it.key) }
                else set.retainAll { it == Fx.RAIN || it == Fx.SNOW || enabled.contains(it.key) }
            }
        }
        val intensity = prefs.intensity
        backFx.setConfig(set, strength, intensity, cover)
        frontFx.setConfig(set, strength, intensity, cover)
        face.showIcon = !(prefs.hideIconWithClouds && Fx.CLOUDS in set)
        face.invalidate()
    }

    private fun onDimChanged(overlay: Float, dark: Boolean) {
        if (dimView.alpha != overlay) dimView.alpha = overlay
        val fxDim = if (dark) 0.55f else 1f
        backFx.dim = fxDim
        frontFx.dim = fxDim
        frontFx.allowFlash = if (dark) prefs.nightFlashes else prefs.dayFlashes
        if (dark != lastDark) {
            lastDark = dark
            Diag.log(if (dark) "Tryb nocny / ciemno" else "Tryb dzienny / jasno")
        }
    }

    // ================================================================ sieć
    private fun readNetworkName(): String {
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val ni = cm.activeNetworkInfo
            if (ni == null || !ni.isConnected) return getString(R.string.no_wifi)
            if (ni.type == ConnectivityManager.TYPE_ETHERNET) return getString(R.string.ethernet)
            if (ni.type != ConnectivityManager.TYPE_WIFI) return ni.typeName ?: ""
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ssid = wm.connectionInfo?.ssid?.trim('"') ?: ""
            if (ssid.isBlank() || ssid == "<unknown ssid>" || ssid == "0x") {
                return if (LocationHelper.hasFinePermission(this)) getString(R.string.wifi_generic) else getString(R.string.wifi_no_perm)
            }
            return ssid
        } catch (e: Exception) {
            return getString(R.string.wifi_generic)
        }
    }

    private fun acquireWifiLock() {
        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DeskClock").apply { setReferenceCounted(false) }
            }
            wifiLock?.acquire()
        } catch (e: Exception) {
            Diag.log("WifiLock: ${e.message}")
        }
    }

    private fun releaseWifiLock() {
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (e: Exception) { }
    }

    // ================================================================ codzienny restart
    private fun checkDailyRestart() {
        if (!prefs.dailyRestart || !TimeSource.valid()) return
        val cal = Calendar.getInstance().apply { timeInMillis = TimeSource.now() }
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val day = cal.get(Calendar.DAY_OF_YEAR)
        if (minute != prefs.dailyRestartTime || day == lastDailyRestartDay) return
        if (SystemClock.elapsedRealtime() - startedAt < 30 * 60_000L) return
        lastDailyRestartDay = day
        Diag.log("Codzienny restart aplikacji", sync = true)
        if (Build.VERSION.SDK_INT >= 29) {
            recreate()
        } else {
            Restarter.scheduleStart(this, 2000)
            finish()
            Process.killProcess(Process.myPid())
            exitProcess(0)
        }
    }
}
