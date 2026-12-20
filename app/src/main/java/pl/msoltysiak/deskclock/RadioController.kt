package pl.msoltysiak.deskclock

import android.app.Activity
import android.content.Context
import android.media.audiofx.AudioEffect
import android.media.audiofx.Equalizer
import android.os.Handler
import android.os.Looper
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.ExoPlayer
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackException
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.audio.AudioAttributes
import com.google.android.exoplayer2.metadata.Metadata
import com.google.android.exoplayer2.metadata.icy.IcyInfo
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Odtwarzacz żyje wyłącznie razem z MainActivity; nie ma usługi ani autowznawiania. */
class RadioController(
    context: Context,
    private val onChanged: (State, RadioStation?, String) -> Unit
) {
    enum class State { IDLE, CONNECTING, PLAYING, PAUSED, RECONNECTING, ERROR }

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = Prefs(appContext).sp
    private var player: ExoPlayer? = null
    private var retryCount = 0
    private var released = false
    private var state = State.IDLE
    private var detail = ""
    private var station: RadioStation? = null
    private val retryRunnable = Runnable { reconnectNow() }
    /** Tytuł utworu z metadanych ICY strumienia („RDS”); pusty, gdy stacja go nie podaje. */
    private var trackTitle = ""
    /** Wyłącznik czasowy: 0 = wyłączony, inaczej 30/60/90 minut od ostatniego ustawienia. */
    private var sleepMinutes = 0
    private val sleepRunnable = Runnable {
        Diag.log("Wyłącznik czasowy radia: koniec")
        stop()
    }

    /** Korektor (EQ) podpięty pod sesję audio bieżącego odtwarzacza; null = brak lub nieobsługiwany. */
    private var equalizer: Equalizer? = null
    private var equalizerSession = C.AUDIO_SESSION_ID_UNSET

    init {
        RadioTls.installForLegacyIfNeeded()
        publish()
    }

    private fun createPlayer(): ExoPlayer = ExoPlayer.Builder(appContext).build().apply {
            val attributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build()
            setAudioAttributes(attributes, true)
            volume = savedVolume()
            addListener(object : Player.Listener {
                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    if (!released) attachEqualizer(audioSessionId)
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (released || station == null) return
                    when (playbackState) {
                        Player.STATE_BUFFERING -> setState(if (retryCount > 0) State.RECONNECTING else State.CONNECTING)
                        Player.STATE_READY -> updateReadyState()
                        Player.STATE_ENDED -> scheduleReconnect("Strumień został zakończony")
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (released || station == null) return
                    if (isPlaying) {
                        retryCount = 0
                        setState(State.PLAYING)
                    } else if (player?.playbackState == Player.STATE_READY && state != State.ERROR) {
                        setState(State.PAUSED)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!released && station != null) scheduleReconnect(error.message ?: "Błąd odtwarzania")
                }

                override fun onMetadata(metadata: Metadata) {
                    if (released || station == null) return
                    for (index in 0 until metadata.length()) {
                        val entry = metadata.get(index)
                        if (entry is IcyInfo) {
                            val title = cleanTitle(entry.title)
                            if (title != trackTitle) {
                                trackTitle = title
                                publish()
                            }
                        }
                    }
                }
            })
    }

    fun currentStation(): RadioStation? = station
    fun currentState(): State = state
    fun currentDetail(): String = detail
    fun currentTrackTitle(): String = trackTitle
    fun currentSleepMinutes(): Int = sleepMinutes
    fun volumePercent(): Int = Math.round((player?.volume ?: savedVolume()) * 100f).coerceIn(0, 100)
    fun lastStationId(): String? = try { prefs.getString(LAST_STATION_KEY, null) } catch (_: ClassCastException) { null }
    fun isActive(): Boolean = station != null && state != State.IDLE

    fun toggle(station: RadioStation) {
        val sameActive = this.station?.id == station.id && state in setOf(
            State.CONNECTING, State.PLAYING, State.PAUSED, State.RECONNECTING
        )
        if (sameActive) stop() else play(station)
    }

    fun play(station: RadioStation) {
        if (released) return
        handler.removeCallbacks(retryRunnable)
        this.station = station
        retryCount = 0
        detail = ""
        trackTitle = ""
        prefs.edit().putString(LAST_STATION_KEY, station.id).apply()
        try {
            releasePlayer()
            val activePlayer = createPlayer().also { player = it }
            attachEqualizer(activePlayer.audioSessionId)
            activePlayer.setMediaItem(MediaItem.fromUri(station.streamUrl))
            activePlayer.prepare()
            activePlayer.playWhenReady = true
            setState(State.CONNECTING)
        } catch (e: Exception) {
            scheduleReconnect(e.message ?: e.javaClass.simpleName)
        }
    }

    fun stop() {
        if (released) return
        handler.removeCallbacks(retryRunnable)
        retryCount = 0
        station = null
        detail = ""
        trackTitle = ""
        cancelSleep()
        releasePlayer()
        setState(State.IDLE)
    }

    /**
     * Kolejne wywołania: 30 → 60 → 90 → wyłączony. Każde ustawienie liczy czas od nowa.
     * Gdy radio nie gra, timer nie startuje i zwracane jest null.
     */
    fun cycleSleep(): Int? {
        if (released) return null
        if (!isActive()) {
            cancelSleep()
            return null
        }
        val next = when (sleepMinutes) {
            0 -> 30
            30 -> 60
            60 -> 90
            else -> 0
        }
        handler.removeCallbacks(sleepRunnable)
        sleepMinutes = next
        if (next > 0) handler.postDelayed(sleepRunnable, next * 60_000L)
        Diag.log("Wyłącznik czasowy radia: ${if (next > 0) "$next min" else "wyłączony"}")
        return next
    }

    private fun cancelSleep() {
        handler.removeCallbacks(sleepRunnable)
        sleepMinutes = 0
    }

    fun setVolumePercent(value: Int) {
        if (released) return
        val normalized = value.coerceIn(0, 100) / 100f
        player?.volume = normalized
        prefs.edit().putFloat(VOLUME_KEY, normalized).apply()
    }

    fun release() {
        if (released) return
        stop()
        released = true
        handler.removeCallbacksAndMessages(null)
    }

    private fun updateReadyState() {
        setState(if (player?.isPlaying == true) State.PLAYING else State.PAUSED)
    }

    private fun scheduleReconnect(reason: String) {
        if (released || station == null) return
        handler.removeCallbacks(retryRunnable)
        detail = reason
        if (retryCount >= RETRY_DELAYS_MS.size) {
            setState(State.ERROR, reason)
            return
        }
        val delay = RETRY_DELAYS_MS[retryCount]
        retryCount++
        setState(State.RECONNECTING, reason)
        handler.postDelayed(retryRunnable, delay)
    }

    private fun reconnectNow() {
        val current = station ?: return
        if (released) return
        try {
            releasePlayer()
            val activePlayer = createPlayer().also { player = it }
            attachEqualizer(activePlayer.audioSessionId)
            activePlayer.setMediaItem(MediaItem.fromUri(current.streamUrl))
            activePlayer.prepare()
            activePlayer.playWhenReady = true
            setState(State.RECONNECTING, detail)
        } catch (e: Exception) {
            scheduleReconnect(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun setState(value: State, message: String = detail) {
        val changed = state != value || detail != message
        state = value
        detail = message
        if (changed) publish()
    }

    private fun publish() {
        onChanged(state, station, detail)
    }

    private fun savedVolume(): Float = try {
        prefs.getFloat(VOLUME_KEY, 1f).coerceIn(0f, 1f)
    } catch (_: ClassCastException) {
        1f
    }

    // ------------------------------------------------------------------ korektor (EQ)
    /** Tryb: off, bass1, bass2, bass3, speech. Bass i Mowa wykluczają się nawzajem. */
    fun eqMode(): String = try {
        prefs.getString(EQ_KEY, EQ_OFF)?.takeIf { it in EQ_MODES } ?: EQ_OFF
    } catch (_: ClassCastException) { EQ_OFF }

    /** Poziom basu 0–3 (0 także przy włączonej Mowie). */
    fun bassLevel(): Int = when (eqMode()) { EQ_BASS1 -> 1; EQ_BASS2 -> 2; EQ_BASS3 -> 3; else -> 0 }
    fun speechOn(): Boolean = eqMode() == EQ_SPEECH

    /** Bass 0 → +1 → +2 → +3 → 0. Włączenie basu wyłącza Mowę. */
    fun cycleBass(): Int {
        val next = when (eqMode()) { EQ_BASS1 -> EQ_BASS2; EQ_BASS2 -> EQ_BASS3; EQ_BASS3 -> EQ_OFF; else -> EQ_BASS1 }
        setEqMode(next)
        return bassLevel()
    }

    /** Mowa ON/OFF. Włączenie Mowy zeruje bas. */
    fun toggleSpeech(): Boolean {
        setEqMode(if (speechOn()) EQ_OFF else EQ_SPEECH)
        return speechOn()
    }

    private fun setEqMode(mode: String) {
        if (released) return
        prefs.edit().putString(EQ_KEY, mode).apply()
        applyEqualizer()
        Diag.log("Korektor: $mode")
        publish()
    }

    /** Czy urządzenie ma systemowy korektor (sprawdzane bez odtwarzania). */
    fun eqSupported(): Boolean = equalizerAvailable

    private fun attachEqualizer(sessionId: Int) {
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == equalizerSession && equalizer != null) {
            if (sessionId != C.AUDIO_SESSION_ID_UNSET) applyEqualizer()
            return
        }
        releaseEqualizer()
        if (!equalizerAvailable) return
        try {
            equalizer = Equalizer(0, sessionId)
            equalizerSession = sessionId
            applyEqualizer()
        } catch (e: Throwable) {
            Diag.log("Korektor niedostępny: ${e.javaClass.simpleName}: ${e.message}")
            releaseEqualizer()
        }
    }

    private fun applyEqualizer() {
        val eq = equalizer ?: return
        try {
            val mode = eqMode()
            if (mode == EQ_OFF) {
                eq.enabled = false
                return
            }
            val curve = EQ_CURVES[mode] ?: return
            val range = eq.bandLevelRange
            val minLevel = range[0].toInt()
            val maxLevel = range[1].toInt()
            for (band in 0 until eq.numberOfBands.toInt()) {
                val hz = eq.getCenterFreq(band.toShort()) / 1000.0
                val millibels = (gainDbAt(curve, hz) * 100.0).toInt().coerceIn(minLevel, maxLevel)
                eq.setBandLevel(band.toShort(), millibels.toShort())
            }
            eq.enabled = true
        } catch (e: Throwable) {
            Diag.log("Korektor — błąd ustawienia: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun releaseEqualizer() {
        try { equalizer?.release() } catch (_: Throwable) { }
        equalizer = null
        equalizerSession = C.AUDIO_SESSION_ID_UNSET
    }

    private fun releasePlayer() {
        releaseEqualizer()
        val old = player ?: return
        player = null
        try {
            old.stop()
            old.clearMediaItems()
            old.release()
        } catch (e: Exception) {
            Diag.log("Zwalnianie radia: ${e.message}")
        }
    }

    companion object {
        private const val VOLUME_KEY = "radio_volume"
        private const val LAST_STATION_KEY = "radio_last_station"
        private const val EQ_KEY = "radio_eq"
        const val EQ_OFF = "off"
        const val EQ_BASS1 = "bass1"
        const val EQ_BASS2 = "bass2"
        const val EQ_BASS3 = "bass3"
        const val EQ_SPEECH = "speech"
        private val EQ_MODES = setOf(EQ_OFF, EQ_BASS1, EQ_BASS2, EQ_BASS3, EQ_SPEECH)

        /**
         * Krzywe korektora w dB dla częstotliwości 60 / 230 / 910 / 3600 / 14000 Hz.
         * Pasma urządzenia dostają wartość interpolowaną (skala logarytmiczna) i przyciętą do jego zakresu.
         */
        private val EQ_POINTS_HZ = doubleArrayOf(60.0, 230.0, 910.0, 3600.0, 14000.0)
        private val EQ_CURVES = mapOf(
            EQ_BASS1 to doubleArrayOf(3.0, 1.5, 0.0, 0.0, 0.0),
            EQ_BASS2 to doubleArrayOf(6.0, 3.0, 0.0, 0.0, 0.0),
            EQ_BASS3 to doubleArrayOf(9.0, 4.5, 0.0, 0.0, 0.0),
            EQ_SPEECH to doubleArrayOf(-6.0, -2.0, 2.0, 4.0, -1.0)
        )

        private fun gainDbAt(curve: DoubleArray, hz: Double): Double {
            if (hz <= EQ_POINTS_HZ.first()) return curve.first()
            if (hz >= EQ_POINTS_HZ.last()) return curve.last()
            for (i in 0 until EQ_POINTS_HZ.size - 1) {
                val a = EQ_POINTS_HZ[i]
                val b = EQ_POINTS_HZ[i + 1]
                if (hz <= b) {
                    val t = (Math.log(hz) - Math.log(a)) / (Math.log(b) - Math.log(a))
                    return curve[i] + (curve[i + 1] - curve[i]) * t
                }
            }
            return 0.0
        }

        /** Systemowy korektor jest dostępny (bez tworzenia efektu). */
        private val equalizerAvailable: Boolean by lazy {
            try {
                AudioEffect.queryEffects().orEmpty().any { it.type == AudioEffect.EFFECT_TYPE_EQUALIZER }
            } catch (_: Throwable) { false }
        }

        /** Usuwa znaki sterujące i nadmiarowe odstępy; ogranicza długość do rozsądnej. */
        fun cleanTitle(raw: String?): String = raw.orEmpty()
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('-', ' ')
            .take(200)
        private val RETRY_DELAYS_MS = longArrayOf(2_000L, 5_000L, 12_000L, 30_000L, 60_000L)
    }
}

/** Funkcje ekranu głównego potrzebne pilotowi i stronie WWW (odświeżanie, ramka na zdjęcia). */
class RadioHooks(
    val refresh: () -> Unit = {},
    val nextPhoto: () -> Boolean = { false },
    val isPhotoFrame: () -> Boolean = { false }
)

/** Łączy odtwarzacz, panel i ikonę bez rozlewania logiki radia po MainActivity. */
class RadioCoordinator(
    private val activity: Activity,
    private val face: ClockFaceView,
    private val hooks: RadioHooks = RadioHooks()
) : RemoteRadioControl {
    private val repository = RadioStationRepository(activity)
    private val prefs = Prefs(activity)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var panel: RadioPanelDialog? = null
    @Volatile private var remoteServer: RemoteRadioServer? = null
    @Volatile private var remoteAddress: String? = null
    private var remoteRequestedPort = 0
    // RadioController woła callback już w swoim init, zanim pole `controller` zostanie przypisane —
    // dlatego tytuł czytamy przez referencję, która do końca konstrukcji jest null.
    private var controllerRef: RadioController? = null
    private val controller = RadioController(activity) { state, station, _ ->
        face.radioPlaying = state == RadioController.State.PLAYING
        face.invalidate()
        panel?.onPlaybackChanged()
        applyRdsText(state, station, controllerRef?.currentTrackTitle().orEmpty())
    }.also { controllerRef = it }

    // ------------------------------------------------------------ RDS (tytuł utworu w polu daty)
    /** Wywoływane po każdej zmianie stanu radia, tytułu oraz ustawienia RDS. */
    fun updateRdsText() {
        applyRdsText(controller.currentState(), controller.currentStation(), controller.currentTrackTitle())
    }

    private fun applyRdsText(state: RadioController.State, current: RadioStation?, title: String) {
        val playing = state == RadioController.State.PLAYING
        face.rdsText = if (prefs.rdsEnabled && current != null && playing) {
            "\u266A " + title.ifBlank { current.name }
        } else ""
    }

    fun rdsEnabled(): Boolean = prefs.rdsEnabled

    fun setRdsEnabled(on: Boolean) {
        prefs.setRdsEnabled(on)
        updateRdsText()
    }

    // ------------------------------------------------------------ akcje pilota / klawiatury
    /** Zmienia głośność o [delta] punktów procentowych, z wyrównaniem do wielokrotności 5. Zwraca nowy poziom. */
    fun stepVolume(delta: Int): Int {
        val current = controller.volumePercent()
        val aligned = ((current + 2) / 5) * 5
        val next = (aligned + delta).coerceIn(0, 100)
        controller.setVolumePercent(next)
        panel?.onPlaybackChanged()
        return next
    }

    /** Następna (+1) lub poprzednia (-1) stacja z listy, liczona od grającej albo ostatnio granej. */
    fun stepStation(direction: Int): Boolean {
        val stations = repository.load()
        if (stations.isEmpty()) return false
        val referenceId = controller.currentStation()?.id ?: controller.lastStationId()
        val index = stations.indexOfFirst { it.id == referenceId }
        val next = if (index < 0) {
            if (direction > 0) 0 else stations.size - 1
        } else {
            ((index + direction) % stations.size + stations.size) % stations.size
        }
        controller.play(stations[next])
        return true
    }

    /** Włącza ostatnio graną stację albo wyłącza radio. true = włączone, false = wyłączone, null = brak stacji. */
    fun toggleRadio(): Boolean? {
        if (controller.isActive()) {
            controller.stop()
            return false
        }
        val stations = repository.load()
        if (stations.isEmpty()) return null
        val last = controller.lastStationId()
        controller.play(stations.firstOrNull { it.id == last } ?: stations[0])
        return true
    }

    /** Ulubiona stacja = pozycja 1–9 na liście stacji. Już grająca stacja nie jest restartowana. */
    fun playFavorite(number: Int): Boolean {
        val station = repository.load().getOrNull(number - 1) ?: return false
        val sameActive = controller.currentStation()?.id == station.id && controller.isActive()
        if (!sameActive) controller.play(station)
        return true
    }

    /** Przełącza Bluetooth. Zwraca nowy stan albo null, gdy urządzenie na to nie pozwala. */
    fun toggleBluetooth(): Boolean? {
        val state = BluetoothAudio.state(activity)
        if (!state.supported) return null
        val target = !state.enabled
        if (!BluetoothAudio.setEnabled(target)) return null
        mainHandler.postDelayed({ panel?.onBluetoothChanged() }, 2_500L)
        return target
    }

    /** 30 → 60 → 90 → wyłączony; null, gdy radio nie gra. */
    fun cycleSleepTimer(): Int? = controller.cycleSleep()

    fun openPanel() {
        BluetoothAudio.prepare(activity)
        panel?.dismiss()
        panel = RadioPanelDialog(activity, repository, controller, { remoteAddress }) { panel = null }.also { it.show() }
    }

    /** Start po onResume; sam ServerSocket wiąże port poza wątkiem UI. */
    fun startForForeground(enabled: Boolean, port: Int) {
        if (!enabled) {
            stopRemoteControl()
            return
        }
        BluetoothAudio.prepare(activity)
        if (remoteServer != null && remoteRequestedPort == port) return
        stopRemoteControl()
        remoteRequestedPort = port
        lateinit var server: RemoteRadioServer
        server = RemoteRadioServer(
            activity,
            port,
            this,
            onStarted = { actualPort ->
                mainHandler.post {
                    if (remoteServer === server) {
                        Prefs(activity).rememberRemoteRadioPort(actualPort)
                        remoteAddress = RemoteNetworkAddress.controlUrl(activity, actualPort)
                        panel?.onRemoteAddressChanged()
                        Diag.log("Sterowanie radiem z sieci: port $actualPort")
                    }
                }
            },
            onFailed = { message ->
                mainHandler.post {
                    if (remoteServer === server) {
                        remoteAddress = null
                        remoteServer = null
                        remoteRequestedPort = 0
                        Prefs(activity).rememberRemoteRadioPort(null)
                        panel?.onRemoteAddressChanged()
                        Diag.log("Sterowanie radiem z sieci: $message")
                    }
                }
            }
        )
        remoteServer = server
        server.start()
    }

    /** Wyjście z widocznej aktywności oznacza ciszę — radio nie działa w tle. */
    fun stopForBackground() {
        stopRemoteControl()
        panel?.dismiss()
        panel = null
        controller.stop()
    }

    fun release() {
        stopRemoteControl()
        panel?.dismiss()
        panel = null
        controller.release()
    }

    override fun snapshot(): RemoteRadioSnapshot = onMain {
        RemoteRadioSnapshot(
            stations = repository.load(),
            currentStationId = controller.currentStation()?.id,
            state = controller.currentState(),
            detail = controller.currentDetail(),
            volumePercent = controller.volumePercent(),
            sleepMinutes = controller.currentSleepMinutes(),
            rdsEnabled = prefs.rdsEnabled,
            photoFrame = hooks.isPhotoFrame(),
            eqSupported = controller.eqSupported(),
            bassLevel = controller.bassLevel(),
            speechOn = controller.speechOn(),
            appVersion = BuildConfig.VERSION_NAME,
            updateChannel = UpdateManager.channel(activity),
            updateAvailable = UpdateManager.cachedUpdate(activity)?.versionName,
            updateStatus = updateStatus,
            updateBusy = updateBusy
        )
    }

    // ------------------------------------------------------------ korektor z WWW
    override fun eqCycleBass(): Int? = onMain { if (controller.eqSupported()) controller.cycleBass() else null }
    override fun eqToggleSpeech(): Boolean? = onMain { if (controller.eqSupported()) controller.toggleSpeech() else null }

    // ------------------------------------------------------------ aktualizacja z WWW
    @Volatile private var updateStatus = ""
    @Volatile private var updateBusy = false

    override fun updateCheck() {
        onMain {
            if (!updateBusy) {
                updateBusy = true
                updateStatus = activity.getString(R.string.web_update_checking)
                UpdateManager.check(activity) { result ->
                    updateBusy = false
                    updateStatus = when (result) {
                        is UpdateCheckResult.Available -> activity.getString(R.string.web_update_available, result.info.versionName)
                        UpdateCheckResult.UpToDate -> activity.getString(R.string.web_update_up_to_date)
                        UpdateCheckResult.Skipped -> ""
                        is UpdateCheckResult.Error -> activity.getString(R.string.web_update_error, result.message)
                    }
                }
            }
            Unit
        }
    }

    override fun updateInstall(): String? = onMain {
        val info = UpdateManager.cachedUpdate(activity)
        when {
            updateBusy -> activity.getString(R.string.web_update_busy)
            info == null -> activity.getString(R.string.web_update_none)
            !UpdateManager.installationAllowed(activity) -> activity.getString(R.string.web_update_not_allowed)
            else -> {
                updateBusy = true
                updateStatus = activity.getString(R.string.web_update_downloading, 0)
                Diag.log("Aktualizacja z WWW: ${info.versionName}")
                UpdateManager.downloadAndInstall(activity, info, { percent ->
                    if (percent >= 100) {
                        updateBusy = false
                        updateStatus = activity.getString(R.string.web_update_confirm_on_tablet)
                    } else if (percent >= 0) {
                        updateStatus = activity.getString(R.string.web_update_downloading, percent)
                    }
                }, { error ->
                    updateBusy = false
                    updateStatus = activity.getString(R.string.web_update_error, error)
                })
                null
            }
        }
    }

    override fun cycleSleep(): Int? = onMain { controller.cycleSleep() }

    override fun refreshNow() {
        onMain {
            hooks.refresh()
            Unit
        }
    }

    override fun nextPhoto(): Boolean = onMain { hooks.nextPhoto() }

    override fun setRds(on: Boolean) {
        onMain {
            setRdsEnabled(on)
            Unit
        }
    }

    override fun toggleStation(id: String): Boolean = onMain {
        val station = repository.load().firstOrNull { it.id == id }
        if (station == null) false else {
            controller.toggle(station)
            true
        }
    }

    override fun stopPlayback() {
        onMain {
            controller.stop()
            Unit
        }
    }

    override fun setVolume(percent: Int) {
        onMain {
            controller.setVolumePercent(percent)
            panel?.onPlaybackChanged()
            Unit
        }
    }

    override fun addValidatedStation(station: RadioStation): RadioStationRepository.AddResult {
        val result = repository.addIfAbsent(station)
        if (result == RadioStationRepository.AddResult.ADDED) {
            mainHandler.post { panel?.onStationsChanged() }
        }
        return result
    }

    override fun reorderStations(ids: List<String>): Boolean {
        val result = repository.reorder(ids)
        if (result) mainHandler.post { panel?.onStationsChanged() }
        return result
    }

    /** Usunięcie z WWW: grająca stacja jest najpierw zatrzymywana, panel na tablecie się odświeża. */
    override fun removeStation(id: String): Boolean {
        onMain {
            if (controller.currentStation()?.id == id) controller.stop()
            Unit
        }
        val removed = repository.removeById(id)
        if (removed) mainHandler.post { panel?.onStationsChanged() }
        return removed
    }

    override fun bluetoothState(): BtState = BluetoothAudio.state(activity)

    override fun bluetoothPower(on: Boolean): Boolean {
        val result = BluetoothAudio.setEnabled(on)
        mainHandler.postDelayed({ panel?.onBluetoothChanged() }, 2_500L)
        return result
    }

    override fun bluetoothConnect(address: String): Boolean {
        val result = BluetoothAudio.connect(activity, address)
        mainHandler.postDelayed({ panel?.onBluetoothChanged() }, 2_500L)
        return result
    }

    override fun bluetoothDisconnect(address: String): Boolean {
        val result = BluetoothAudio.disconnect(activity, address)
        mainHandler.postDelayed({ panel?.onBluetoothChanged() }, 1_500L)
        return result
    }

    private fun stopRemoteControl() {
        remoteServer?.stop()
        remoteServer = null
        remoteAddress = null
        remoteRequestedPort = 0
        panel?.onRemoteAddressChanged()
    }

    /** Wszystkie odwołania serwera do RadioController przechodzą przez główny Looper. */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val result = AtomicReference<T?>()
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        if (!mainHandler.post {
                try { result.set(block()) } catch (e: Throwable) { failure.set(e) } finally { latch.countDown() }
            }) throw IOException("Główny wątek aplikacji jest niedostępny")
        if (!latch.await(4, TimeUnit.SECONDS)) throw IOException("Główny wątek aplikacji nie odpowiedział")
        failure.get()?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result.get() as T
    }
}
