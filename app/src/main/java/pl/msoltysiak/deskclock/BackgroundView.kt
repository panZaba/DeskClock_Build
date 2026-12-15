package pl.msoltysiak.deskclock

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.view.View
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Tło: czarne, jednolite, gradient lub obraz z maską (przyciemnienie, ciemniejszy dół, rozmycie). */
class BackgroundView(context: Context) : View(context) {

    private var mode = "gradient"
    private var c1 = 0xFF13284A.toInt()
    private var c2 = 0xFF070D1C.toInt()
    private var dir = "vertical"
    private var fit = "crop"
    private var imgDim = 40
    private var imgGrad = true
    private var blur = 0
    private var ver = 0L
    private var sunrise = 0L
    private var sunset = 0L
    private var dayIntensity = 65
    private var dayMinute = Long.MIN_VALUE

    private var bmp: Bitmap? = null
    private var loadedKey = ""

    // Ramka na zdjęcia: kolejka, bieżący plik, timer zmiany (twarda zmiana, bez przenikania).
    private var intervalMs = 5 * 60_000L
    private var order = "name"
    private var playlist: List<FramePhoto> = emptyList()
    private var playlistKey = ""
    private var position = 0
    private var currentFile: String? = null
    private var frameEmpty = false
    private var generation = 0
    private val uiHandler = Handler(Looper.getMainLooper())
    private val advance = Runnable { showNext() }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }
    private var shader: Shader? = null
    private var maskShader: Shader? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pMask = Paint()
    private val dst = RectF()

    fun configure(p: Prefs, weather: WeatherData? = null) {
        mode = p.bgMode
        c1 = p.bgColor1
        c2 = p.bgColor2
        dir = p.bgDir
        fit = p.bgFit
        imgDim = p.bgImageDim
        imgGrad = p.bgImageGradient
        blur = p.bgImageBlur
        ver = p.bgImageVer
        intervalMs = p.frameIntervalMinutes * 60_000L
        order = p.frameOrder
        dayIntensity = p.dayIntensity
        sunrise = weather?.sunrise ?: sunrise
        sunset = weather?.sunset ?: sunset
        dayMinute = Long.MIN_VALUE
        shader = null
        maskShader = null
        if (mode == "image") ensureFrame() else stopFrame()
        invalidate()
    }

    fun setWeather(weather: WeatherData?) {
        sunrise = weather?.sunrise ?: 0L
        sunset = weather?.sunset ?: 0L
        dayMinute = Long.MIN_VALUE
        if (mode == "daycycle") invalidate()
    }

    private fun freeImage() {
        bmp?.recycle()
        bmp = null
        loadedKey = ""
    }

    private fun stopFrame() {
        uiHandler.removeCallbacks(advance)
        generation++
        playlistKey = ""
        currentFile = null
        frameEmpty = false
        freeImage()
    }

    /** Buduje kolejkę zdjęć po zmianie ustawień lub zbioru; nie przeładowuje obrazu, jeśli nic się nie zmieniło. */
    private fun ensureFrame() {
        val key = "$ver|$blur|$order"
        if (key == playlistKey && (bmp != null || frameEmpty)) {
            scheduleNext()
            return
        }
        playlistKey = key
        val photos = PhotoFrame.list(context)
        frameEmpty = photos.isEmpty()
        if (frameEmpty) {
            playlist = emptyList()
            uiHandler.removeCallbacks(advance)
            generation++
            freeImage()
            return
        }
        playlist = if (order == "random") photos.shuffled() else PhotoFrame.ordered(photos, order)
        val remembered = currentFile ?: savedCurrent()
        position = playlist.indexOfFirst { it.file == remembered }.let { if (it < 0) 0 else it }
        load(playlist[position], forceReload = true)
        scheduleNext()
    }

    private fun scheduleNext() {
        uiHandler.removeCallbacks(advance)
        if (mode == "image" && playlist.size > 1) uiHandler.postDelayed(advance, intervalMs)
    }

    /** Czy tło pracuje jako ramka na zdjęcia. */
    fun isPhotoFrame(): Boolean = mode == "image"

    /** Ręczna zmiana zdjęcia (pilot / WWW). Timer ramki liczy czas od nowa. false = brak ramki lub tylko jedno zdjęcie. */
    fun nextPhoto(): Boolean {
        if (mode != "image" || playlist.size < 2) return false
        showNext()
        return true
    }

    private fun showNext() {
        if (mode != "image" || playlist.size < 2) return
        position++
        if (position >= playlist.size) {
            position = 0
            if (order == "random") {
                val last = playlist.lastOrNull()
                playlist = playlist.shuffled().let { if (it.size > 1 && it.first() == last) it.drop(1) + it.first() else it }
            }
        }
        load(playlist[position], forceReload = false)
        scheduleNext()
    }

    /** Dekodowanie i rozmycie w tle; stary obraz zostaje na ekranie do chwili podmiany. */
    private fun load(photo: FramePhoto, forceReload: Boolean) {
        val key = "${photo.file}|$blur"
        if (!forceReload && key == loadedKey && bmp != null) return
        val gen = ++generation
        val appContext = context.applicationContext
        val blurNow = blur
        val metrics = resources.displayMetrics
        val tw = if (width > 0) width else metrics.widthPixels
        val th = if (height > 0) height else metrics.heightPixels
        DECODER.execute {
            val decoded: Bitmap? = PhotoFrame.decode(appContext, photo, tw, th)
            val b: Bitmap? = if (decoded != null && blurNow > 0) blurred(decoded, blurNow) else decoded
            uiHandler.post {
                if (gen != generation || mode != "image") {
                    b?.recycle()
                    return@post
                }
                if (b != null) {
                    val old = bmp
                    bmp = b
                    loadedKey = key
                    currentFile = photo.file
                    saveCurrent(photo.file)
                    invalidate()
                    if (old != null && old != b) old.recycle()
                }
            }
        }
    }

    private fun blurred(source: Bitmap, amount: Int): Bitmap? = try {
        val factor = 1f + amount * 0.5f
        val w = max(8, (source.width / factor).toInt())
        val h = max(8, (source.height / factor).toInt())
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        if (small != source) source.recycle()
        boxBlur(boxBlur(small, 2), 2)
    } catch (e: Throwable) {
        Diag.log("Tło – rozmycie: ${e.javaClass.simpleName}")
        null
    }

    @Suppress("DEPRECATION")
    private fun savedCurrent(): String? = try {
        android.preference.PreferenceManager.getDefaultSharedPreferences(context).getString("frame_current", null)
    } catch (_: Exception) { null }

    private fun saveCurrent(file: String) {
        try {
            @Suppress("DEPRECATION")
            android.preference.PreferenceManager.getDefaultSharedPreferences(context).edit().putString("frame_current", file).apply()
        } catch (_: Exception) {
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (mode == "image") scheduleNext()
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacks(advance)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        shader = null
        maskShader = null
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        when (mode) {
            "black" -> c.drawColor(Color.BLACK)
            "solid" -> c.drawColor(c1)
            "image" -> {
                val b = bmp
                when {
                    b != null -> drawImage(c, b, w, h)
                    frameEmpty -> drawEmptyFrame(c, w, h)
                    else -> c.drawColor(Color.BLACK)
                }
            }
            "daycycle" -> drawDayCycle(c, w, h)
            else -> drawGradient(c, w, h)
        }
    }

    private fun drawDayCycle(c: Canvas, w: Float, h: Float) {
        val minute = System.currentTimeMillis() / 60_000L
        if (shader == null || minute != dayMinute) {
            dayMinute = minute
            val q = DayCycle.colours(System.currentTimeMillis(), sunrise, sunset, dayIntensity)
            shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(q.top, q.middle, Color.BLACK),
                floatArrayOf(0f, 0.42f, 0.75f),
                Shader.TileMode.CLAMP
            )
        }
        paint.shader = shader
        c.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
        postInvalidateDelayed(60_000L)
    }

    private fun drawGradient(c: Canvas, w: Float, h: Float) {
        if (shader == null) {
            shader = when (dir) {
                "horizontal" -> LinearGradient(0f, 0f, w, 0f, c1, c2, Shader.TileMode.CLAMP)
                "diagonal" -> LinearGradient(0f, 0f, w, h, c1, c2, Shader.TileMode.CLAMP)
                "radial" -> RadialGradient(w / 2f, h / 2f, max(w, h) * 0.7f, c1, c2, Shader.TileMode.CLAMP)
                else -> LinearGradient(0f, 0f, 0f, h, c1, c2, Shader.TileMode.CLAMP)
            }
        }
        paint.shader = shader
        c.drawRect(0f, 0f, w, h, paint)
        paint.shader = null
    }

    private fun drawEmptyFrame(c: Canvas, w: Float, h: Float) {
        c.drawColor(Color.BLACK)
        pText.textSize = min(w, h) * 0.06f
        c.drawText(context.getString(R.string.frame_placeholder), w / 2f, h / 2f, pText)
        pText.textSize = min(w, h) * 0.03f
        c.drawText(context.getString(R.string.frame_placeholder_sub), w / 2f, h / 2f + min(w, h) * 0.07f, pText)
    }

    private fun drawImage(c: Canvas, b: Bitmap, w: Float, h: Float) {
        c.drawColor(Color.BLACK)
        val bw = b.width.toFloat()
        val bh = b.height.toFloat()
        when (fit) {
            "stretch" -> dst.set(0f, 0f, w, h)
            "fit" -> {
                val s = min(w / bw, h / bh)
                val dw = bw * s; val dh = bh * s
                dst.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
            }
            else -> {
                val s = max(w / bw, h / bh)
                val dw = bw * s; val dh = bh * s
                dst.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
            }
        }
        c.drawBitmap(b, null, dst, paint)
        if (imgDim > 0) c.drawColor(Color.argb(imgDim * 255 / 100, 0, 0, 0))
        if (imgGrad) {
            if (maskShader == null) {
                maskShader = LinearGradient(0f, h * 0.45f, 0f, h, 0x00000000, 0xA0000000.toInt(), Shader.TileMode.CLAMP)
            }
            pMask.shader = maskShader
            c.drawRect(0f, h * 0.45f, w, h, pMask)
        }
    }

    companion object {
        /** Jeden wątek dekodujący dla całej aplikacji — nigdy dwa duże obrazy naraz. */
        private val DECODER = Executors.newSingleThreadExecutor { r ->
            Thread(r, "DeskClock-frame-decoder").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        }

        private fun boxBlur(src: Bitmap, r: Int): Bitmap {
            val w = src.width
            val h = src.height
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            val tmp = IntArray(w * h)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    var rs = 0; var gs = 0; var bs = 0; var n = 0
                    for (k in -r..r) {
                        val xx = (x + k).coerceIn(0, w - 1)
                        val p = px[row + xx]
                        rs += (p shr 16) and 0xFF; gs += (p shr 8) and 0xFF; bs += p and 0xFF; n++
                    }
                    tmp[row + x] = (0xFF shl 24) or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
                }
            }
            for (x in 0 until w) {
                for (y in 0 until h) {
                    var rs = 0; var gs = 0; var bs = 0; var n = 0
                    for (k in -r..r) {
                        val yy = (y + k).coerceIn(0, h - 1)
                        val p = tmp[yy * w + x]
                        rs += (p shr 16) and 0xFF; gs += (p shr 8) and 0xFF; bs += p and 0xFF; n++
                    }
                    px[y * w + x] = (0xFF shl 24) or ((rs / n) shl 16) or ((gs / n) shl 8) or (bs / n)
                }
            }
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.setPixels(px, 0, w, 0, 0, w, h)
            src.recycle()
            return out
        }
    }
}
