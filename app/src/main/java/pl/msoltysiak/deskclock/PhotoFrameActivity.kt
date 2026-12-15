package pl.msoltysiak.deskclock

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Zarządzanie zbiorem zdjęć ramki: dodawanie wielu naraz, zaznaczanie i usuwanie. */
class PhotoFrameActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DeskClock-frame-ui").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }
    private val thumbs = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private var photos: List<FramePhoto> = emptyList()
    private val selected = HashSet<String>()
    private lateinit var grid: GridView
    private lateinit var info: TextView
    private lateinit var addButton: Button
    private lateinit var removeButton: Button
    private lateinit var selectButton: Button
    private val adapter = ThumbAdapter()
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.frame_title)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addButton = Button(this).apply {
            text = getString(R.string.frame_add)
            isAllCaps = false
            setOnClickListener { pick() }
        }
        selectButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener {
                if (selected.size == photos.size) selected.clear() else { selected.clear(); photos.forEach { selected += it.file } }
                updateButtons()
                adapter.notifyDataSetChanged()
            }
        }
        removeButton = Button(this).apply {
            isAllCaps = false
            setOnClickListener { confirmRemove() }
        }
        buttons.addView(addButton, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(selectButton, LinearLayout.LayoutParams(0, -2, 1f))
        buttons.addView(removeButton, LinearLayout.LayoutParams(0, -2, 1f))
        info = TextView(this).apply {
            textSize = 14f
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(120)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(6)
            verticalSpacing = dp(6)
            adapter = this@PhotoFrameActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                val p = photos.getOrNull(position) ?: return@setOnItemClickListener
                if (!selected.remove(p.file)) selected += p.file
                updateButtons()
                this@PhotoFrameActivity.adapter.notifyDataSetChanged()
            }
        }
        root.addView(buttons, LinearLayout.LayoutParams(-1, -2))
        root.addView(info, LinearLayout.LayoutParams(-1, -2))
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        reload()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        thumbs.evictAll()
        super.onDestroy()
    }

    private fun reload() {
        worker.execute {
            val list = PhotoFrame.ordered(PhotoFrame.list(this), "name")
            handler.post {
                if (isFinishing) return@post
                photos = list
                selected.retainAll(list.map { it.file }.toSet())
                updateButtons()
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun updateButtons() {
        addButton.isEnabled = !busy && photos.size < PhotoFrame.MAX_PHOTOS
        removeButton.isEnabled = !busy && selected.isNotEmpty()
        removeButton.text = getString(R.string.frame_remove_selected, selected.size)
        selectButton.isEnabled = !busy && photos.isNotEmpty()
        selectButton.text = getString(if (photos.isNotEmpty() && selected.size == photos.size) R.string.frame_select_none else R.string.frame_select_all)
        if (!busy) {
            info.text = if (photos.isEmpty()) getString(R.string.frame_empty_hint) else getString(R.string.p_frame_count, photos.size)
        }
    }

    private fun pick() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        try {
            startActivityForResult(Intent.createChooser(i, getString(R.string.frame_add)), REQ_PICK)
        } catch (_: Exception) {
            Toast.makeText(this, R.string.img_error, Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let(uris::add) }
        if (uris.isEmpty()) data.data?.let(uris::add)
        if (uris.isEmpty()) return
        busy = true
        updateButtons()
        worker.execute {
            var ok = 0
            var failed = 0
            var limited = false
            uris.forEachIndexed { index, uri ->
                if (Thread.currentThread().isInterrupted) return@forEachIndexed
                handler.post { if (!isFinishing) info.text = getString(R.string.frame_importing, index + 1, uris.size) }
                if (PhotoFrame.count(this) >= PhotoFrame.MAX_PHOTOS) { limited = true; return@forEachIndexed }
                if (PhotoFrame.importPhoto(this, uri)) ok++ else failed++
            }
            if (ok > 0) Prefs(this).bumpBackgroundImage()
            handler.post {
                if (isFinishing) return@post
                busy = false
                val msg = when {
                    limited -> getString(R.string.frame_limit, PhotoFrame.MAX_PHOTOS)
                    failed > 0 -> getString(R.string.frame_import_failed, failed)
                    else -> getString(R.string.frame_imported, ok)
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                Diag.log("Ramka – dodano $ok, błędy $failed")
                reload()
            }
        }
    }

    private fun confirmRemove() {
        val files = selected.toSet()
        if (files.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.frame_remove_title)
            .setMessage(getString(R.string.frame_remove_message, files.size))
            .setPositiveButton(R.string.radio_remove) { _, _ ->
                busy = true
                updateButtons()
                worker.execute {
                    PhotoFrame.remove(this, files)
                    Prefs(this).bumpBackgroundImage()
                    handler.post {
                        if (isFinishing) return@post
                        busy = false
                        selected.clear()
                        files.forEach { thumbs.remove(it) }
                        reload()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private inner class ThumbAdapter : BaseAdapter() {
        override fun getCount(): Int = photos.size
        override fun getItem(position: Int): Any = photos[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val cell = (convertView as? FrameLayout) ?: FrameLayout(this@PhotoFrameActivity).apply {
                layoutParams = AbsListView.LayoutParams(-1, dp(100))
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF202020.toInt()) },
                    FrameLayout.LayoutParams(-1, -1))
                addView(TextView(context).apply {
                    gravity = Gravity.CENTER
                    textSize = 20f
                    setTextColor(Color.WHITE)
                }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.END or Gravity.TOP).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            }
            val photo = photos[position]
            val image = cell.getChildAt(0) as ImageView
            val mark = cell.getChildAt(1) as TextView
            val isSelected = photo.file in selected
            mark.text = if (isSelected) "✓" else ""
            mark.background = if (isSelected) GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF1F6FB2.toInt())
            } else null
            cell.foreground = if (isSelected) GradientDrawable().apply {
                setColor(0x00000000)
                setStroke(dp(3), 0xFF69D8FF.toInt())
            } else null
            image.tag = photo.file
            val cached = thumbs.get(photo.file)
            if (cached != null) image.setImageBitmap(cached) else {
                image.setImageDrawable(null)
                val size = dp(120)
                try {
                    worker.execute {
                        val bmp = PhotoFrame.decode(this@PhotoFrameActivity, photo, size, size, Bitmap.Config.RGB_565)
                        handler.post {
                            if (bmp == null || isFinishing) return@post
                            thumbs.put(photo.file, bmp)
                            if (image.tag == photo.file) image.setImageBitmap(bmp)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return cell
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val REQ_PICK = 41
    }
}
