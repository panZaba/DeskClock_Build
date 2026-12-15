package pl.msoltysiak.deskclock

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max

/** Jedno zdjęcie ramki zapisane w pamięci aplikacji (kopia pomniejszona, oryginał zostaje w galerii). */
data class FramePhoto(
    val file: String,
    val name: String,
    val takenAt: Long,
    val addedAt: Long
)

/**
 * Zbiór zdjęć cyfrowej ramki: pliki w filesDir/frame oraz mały indeks JSON.
 * Wszystkie metody są synchronizowane; import i dekodowanie wywoływać poza wątkiem UI.
 */
object PhotoFrame {
    const val MAX_PHOTOS = 300
    private const val MAX_SIDE = 1920
    private const val MAX_SOURCE_BYTES = 60L * 1024 * 1024
    private val LOCK = Any()

    fun dir(context: Context): File = File(context.filesDir, "frame").apply { if (!exists()) mkdirs() }
    private fun indexFile(context: Context) = File(dir(context), "index.json")
    fun fileOf(context: Context, photo: FramePhoto) = File(dir(context), photo.file)

    fun list(context: Context): List<FramePhoto> = synchronized(LOCK) {
        migrateLegacy(context)
        readIndex(context)
    }

    fun count(context: Context): Int = list(context).size

    /** Kolejność wyświetlania: nazwa, data EXIF (bez daty na końcu) albo losowo (tasowanie robi widok). */
    fun ordered(photos: List<FramePhoto>, order: String): List<FramePhoto> = when (order) {
        "exif" -> photos.sortedWith(compareBy<FramePhoto>({ if (it.takenAt > 0) 0 else 1 }, { it.takenAt }, { it.addedAt }))
        "random" -> photos.sortedBy { it.file }
        else -> photos.sortedWith(compareBy<FramePhoto>({ it.name.lowercase(Locale.ROOT) }, { it.addedAt }))
    }

    fun remove(context: Context, files: Set<String>): Int = synchronized(LOCK) {
        val all = readIndex(context)
        val keep = all.filter { it.file !in files }
        all.filter { it.file in files }.forEach { fileOf(context, it).delete() }
        writeIndex(context, keep)
        all.size - keep.size
    }

    /** Importuje jedno zdjęcie: obrót wg EXIF, pomniejszenie do 1920 px, zapis daty wykonania. */
    fun importPhoto(context: Context, uri: Uri): Boolean {
        val tmp = File(context.cacheDir, "frame_import.tmp")
        return try {
            synchronized(LOCK) { if (readIndex(context).size >= MAX_PHOTOS) return false }
            val name = displayName(context, uri)
            // Kopia lokalna: ExifInterface(String) działa także na Androidzie 4.4.
            var copied = 0L
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > MAX_SOURCE_BYTES) throw IllegalStateException("Plik jest zbyt duży")
                        out.write(buf, 0, n)
                    }
                }
            } ?: return false
            var rotation = 0
            var takenAt = 0L
            try {
                val exif = ExifInterface(tmp.absolutePath)
                rotation = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
                takenAt = parseExifDate(exif.getAttribute("DateTimeOriginal"))
                    ?: parseExifDate(exif.getAttribute("DateTime")) ?: 0L
            } catch (_: Exception) {
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
            val src = BitmapFactory.decodeFile(tmp.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return false
            val longest = max(src.width, src.height)
            val scale = if (longest > MAX_SIDE) MAX_SIDE.toFloat() / longest else 1f
            val out = if (scale < 1f || rotation != 0) {
                val m = Matrix()
                if (scale < 1f) m.postScale(scale, scale)
                if (rotation != 0) m.postRotate(rotation.toFloat())
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
            } else src
            val fileName = "p" + System.currentTimeMillis().toString(36) + "_" + (Math.random() * 1_000_000).toInt().toString(36) + ".jpg"
            val target = File(dir(context), fileName)
            FileOutputStream(target).use { out.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            if (out != src) out.recycle()
            src.recycle()
            synchronized(LOCK) {
                val all = readIndex(context).toMutableList()
                if (all.size >= MAX_PHOTOS) { target.delete(); return false }
                all += FramePhoto(fileName, name, takenAt, System.currentTimeMillis())
                writeIndex(context, all)
            }
            true
        } catch (e: Throwable) {
            Diag.log("Ramka – import zdjęcia: ${e.javaClass.simpleName}: ${e.message}")
            false
        } finally {
            tmp.delete()
        }
    }

    /** Dekoduje zdjęcie z próbkowaniem dopasowanym do ekranu (oszczędność RAM na starych tabletach). */
    fun decode(context: Context, photo: FramePhoto, targetW: Int, targetH: Int, config: Bitmap.Config = Bitmap.Config.ARGB_8888): Bitmap? = try {
        val f = fileOf(context, photo)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        var sample = 1
        if (targetW > 0 && targetH > 0) {
            while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) sample *= 2
        }
        BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = config
        })
    } catch (e: Throwable) {
        Diag.log("Ramka – wczytanie zdjęcia: ${e.javaClass.simpleName}")
        null
    }

    private fun parseExifDate(value: String?): Long? {
        if (value.isNullOrBlank() || value.startsWith("0000")) return null
        return try { SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(value.trim())?.time } catch (_: Exception) { null }
    }

    private fun displayName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val v = c.getString(0)
                    if (!v.isNullOrBlank()) return v
                }
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "zdjecie"
    }

    /** Dotychczasowe pojedyncze tło (background.jpg) staje się pierwszym zdjęciem ramki. */
    private fun migrateLegacy(context: Context) {
        val legacy = File(context.filesDir, "background.jpg")
        if (!legacy.exists()) return
        val all = readIndex(context).toMutableList()
        val fileName = "legacy_background.jpg"
        val target = File(dir(context), fileName)
        if (legacy.renameTo(target) || (legacy.copyTo(target, overwrite = true).exists() && legacy.delete())) {
            if (all.none { it.file == fileName }) all.add(0, FramePhoto(fileName, "background.jpg", 0L, 0L))
            writeIndex(context, all)
            Diag.log("Ramka – przeniesiono dotychczasowe tło do zbioru")
        }
    }

    private fun readIndex(context: Context): List<FramePhoto> {
        val f = indexFile(context)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val result = ArrayList<FramePhoto>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val p = FramePhoto(o.optString("file"), o.optString("name"), o.optLong("taken", 0L), o.optLong("added", 0L))
                if (p.file.isNotBlank() && fileOf(context, p).exists()) result += p
            }
            result
        } catch (e: Exception) {
            Diag.log("Ramka – indeks uszkodzony: ${e.message}")
            emptyList()
        }
    }

    private fun writeIndex(context: Context, photos: List<FramePhoto>) {
        val arr = JSONArray()
        photos.forEach {
            arr.put(JSONObject().put("file", it.file).put("name", it.name).put("taken", it.takenAt).put("added", it.addedAt))
        }
        val tmp = File(dir(context), "index.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        val target = indexFile(context)
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }
}
