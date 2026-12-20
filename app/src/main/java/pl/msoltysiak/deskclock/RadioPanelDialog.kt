package pl.msoltysiak.deskclock

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.DragEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/** Panel stacji z automatycznym zamknięciem po 20 sekundach bezczynności. */
class RadioPanelDialog(
    private val activity: Activity,
    private val repository: RadioStationRepository,
    private val controller: RadioController,
    private val remoteAddressProvider: () -> String?,
    private val onDismissed: () -> Unit
) {
    // Styl spójny z edytorem WYSIWYG. Dwie pierwsze cyfry po 0x to krycie (C0 = 75%, E6 = 90%).
    private val panelFill = 0xC0182233.toInt()
    private val childFill = 0xF0182233.toInt()
    private val panelStroke = 0x558FDCF8
    private val accent = 0xFF69D8FF.toInt()
    private val infoColor = 0xFFD4D9E2.toInt()
    private val errorColor = 0xFFFF8A80.toInt()
    private val primaryFill = 0xCC1F6FB2.toInt()
    private val dangerFill = 0xCCB3261E.toInt()

    private val handler = Handler(Looper.getMainLooper())
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
            task.run()
        }, "DeskClock-radio-network").apply { isDaemon = true }
    }
    /** Osobny wątek na katalog i Bluetooth, żeby nie czekały w kolejce za ikonami stacji. */
    private val slowExecutor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread({
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Exception) { }
            task.run()
        }, "DeskClock-radio-catalog").apply { isDaemon = true }
    }
    private var btRefresh: (() -> Unit)? = null
    private val stations = repository.load()
    private lateinit var dialog: Dialog
    private lateinit var stationBox: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var remoteAddressText: TextView
    private lateinit var remoteQrImage: ImageView
    private lateinit var stopButton: Button
    private lateinit var volumeSeek: SeekBar
    private lateinit var bassButton: Button
    private lateinit var speechButton: Button
    private var childDialog: Dialog? = null
    private var renderedQrAddress: String? = null
    private var timeoutPauseDepth = 0
    @Volatile private var dismissed = false
    private val timeout = Runnable { if (::dialog.isInitialized && dialog.isShowing && timeoutPauseDepth == 0) dialog.dismiss() }

    fun show() {
        if (dismissed) return
        val shell = FrameLayout(activity).apply {
            background = rounded(panelFill, panelStroke, 1, 20)
        }
        val content = TouchAwareLinearLayout(activity) { resetTimeout() }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(70))
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            setText(R.string.radio_title)
            textSize = 22f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, dp(if (BluetoothAudio.supported) 170 else 54), 0)
            maxLines = 2
        }, LinearLayout.LayoutParams(-1, -2))
        content.addView(header, LinearLayout.LayoutParams(-1, -2))

        val closeButton = TextView(activity).apply {
            text = "×"
            textSize = 30f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = activity.getString(R.string.close)
            isClickable = true
            background = rounded(0x22FFFFFF, 0x00000000, 0, 12)
            setOnClickListener { dialog.dismiss() }
        }

        statusText = TextView(activity).apply {
            textSize = 14f
            setTextColor(accent)
            setPadding(0, dp(2), 0, dp(10))
        }
        content.addView(statusText, LinearLayout.LayoutParams(-1, -2))
        val remoteRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        remoteAddressText = TextView(activity).apply {
            textSize = 11f
            setTextColor(infoColor)
            setPadding(0, 0, 0, dp(8))
        }
        remoteQrImage = ImageView(activity).apply {
            visibility = View.GONE
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = activity.getString(R.string.remote_radio_qr_description)
        }
        remoteRow.addView(remoteAddressText, LinearLayout.LayoutParams(0, -2, 1f))
        remoteRow.addView(remoteQrImage, LinearLayout.LayoutParams(dp(92), dp(92)).apply {
            leftMargin = dp(10)
            bottomMargin = dp(8)
        })
        content.addView(remoteRow, LinearLayout.LayoutParams(-1, -2))
        content.addView(View(activity).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(-1, dp(1)))

        stationBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(stationBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val volumeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        volumeRow.addView(TextView(activity).apply {
            setText(R.string.radio_volume)
            textSize = 14f
            setTextColor(infoColor)
        }, LinearLayout.LayoutParams(-2, -2))
        volumeSeek = SeekBar(activity).apply {
            max = 100
            progress = controller.volumePercent()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        controller.setVolumePercent(progress)
                        resetTimeout()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) { resetTimeout() }
                override fun onStopTrackingTouch(seekBar: SeekBar?) { resetTimeout() }
            })
        }
        volumeRow.addView(volumeSeek, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(volumeRow, LinearLayout.LayoutParams(-1, -2))

        // Korektor: Bass 0 → +3 i Mowa ON/OFF (wykluczają się nawzajem).
        val eqRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        bassButton = pillButton("", 0x26FFFFFF, Color.WHITE).apply {
            textSize = 15f
            setOnClickListener {
                controller.cycleBass()
                resetTimeout()
                refreshEq()
            }
        }
        speechButton = pillButton("", 0x26FFFFFF, Color.WHITE).apply {
            textSize = 15f
            setOnClickListener {
                controller.toggleSpeech()
                resetTimeout()
                refreshEq()
            }
        }
        eqRow.addView(bassButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(8) })
        eqRow.addView(speechButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        content.addView(eqRow, LinearLayout.LayoutParams(-1, -2))
        if (!controller.eqSupported()) {
            content.addView(TextView(activity).apply {
                setText(R.string.eq_unsupported)
                textSize = 13f
                setTextColor(infoColor)
                setPadding(0, 0, 0, dp(8))
            }, LinearLayout.LayoutParams(-1, -2))
        }
        refreshEq()

        stopButton = pillButton(activity.getString(R.string.radio_stop), dangerFill, Color.WHITE).apply {
            textSize = 18f
            setOnClickListener {
                controller.stop()
                resetTimeout()
                refresh()
            }
        }
        content.addView(stopButton, LinearLayout.LayoutParams(-1, dp(54)))

        content.addView(TextView(activity).apply {
            setText(R.string.project_link_label)
            textSize = 14f
            setTextColor(accent)
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(4))
            setOnClickListener {
                resetTimeout()
                openProjectPage()
            }
        }, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
        shell.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        if (BluetoothAudio.supported) {
            val btButton = TextView(activity).apply {
                setText(R.string.bt_button)
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(12), 0, dp(12), 0)
                isClickable = true
                background = rounded(primaryFill, panelStroke, 1, 12)
                setOnClickListener {
                    resetTimeout()
                    showBluetoothDialog()
                }
            }
            shell.addView(btButton, FrameLayout.LayoutParams(-2, dp(46), Gravity.END or Gravity.TOP).apply {
                topMargin = dp(8)
                rightMargin = dp(62)
            })
        }
        shell.addView(closeButton, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.END or Gravity.TOP).apply {
            topMargin = dp(8)
            rightMargin = dp(8)
        })

        dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(shell)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window?.setDimAmount(0.25f)
        }
        dialog.setOnDismissListener {
            if (!dismissed) {
                dismissed = true
                childDialog?.dismiss()
                childDialog = null
                handler.removeCallbacks(timeout)
                executor.shutdownNow()
                slowExecutor.shutdownNow()
                btRefresh = null
                onDismissed()
            }
        }
        dialog.setOnShowListener {
            val metrics = activity.resources.displayMetrics
            dialog.window?.setLayout(
                min((metrics.widthPixels * 0.92f).toInt(), dp(620)),
                (metrics.heightPixels * 0.88f).toInt()
            )
            refresh()
            resetTimeout()
        }
        dialog.show()
    }

    fun dismiss() {
        childDialog?.dismiss()
        childDialog = null
        if (::dialog.isInitialized && dialog.isShowing) dialog.dismiss()
    }

    fun onPlaybackChanged() {
        if (::dialog.isInitialized && dialog.isShowing) activity.runOnUiThread { refresh() }
    }

    fun onStationsChanged() {
        if (::dialog.isInitialized && dialog.isShowing) activity.runOnUiThread {
            reloadStations()
            refresh()
        }
    }

    fun onBluetoothChanged() {
        if (::dialog.isInitialized && dialog.isShowing) activity.runOnUiThread { btRefresh?.invoke() }
    }

    fun onRemoteAddressChanged() {
        if (::dialog.isInitialized && dialog.isShowing) activity.runOnUiThread { updateRemoteAddress() }
    }

    private fun refresh() {
        if (!::stationBox.isInitialized) return
        rebuildStations()
        val station = controller.currentStation()
        val state = controller.currentState()
        statusText.text = when (state) {
            RadioController.State.IDLE -> activity.getString(R.string.radio_idle)
            RadioController.State.CONNECTING -> activity.getString(R.string.radio_connecting, station?.name.orEmpty())
            RadioController.State.PLAYING -> activity.getString(R.string.radio_playing, station?.name.orEmpty())
            RadioController.State.PAUSED -> activity.getString(R.string.radio_paused, station?.name.orEmpty())
            RadioController.State.RECONNECTING -> activity.getString(R.string.radio_reconnecting, station?.name.orEmpty())
            RadioController.State.ERROR -> activity.getString(R.string.radio_error, controller.currentDetail())
        }
        if (::volumeSeek.isInitialized && volumeSeek.progress != controller.volumePercent()) {
            volumeSeek.progress = controller.volumePercent()
        }
        updateRemoteAddress()
        refreshEq()
        stopButton.visibility = if (controller.isActive()) View.VISIBLE else View.GONE
    }

    private fun refreshEq() {
        if (!::bassButton.isInitialized) return
        val supported = controller.eqSupported()
        val bass = controller.bassLevel()
        val speech = controller.speechOn()
        bassButton.text = if (bass > 0) activity.getString(R.string.eq_bass_plus, bass) else activity.getString(R.string.eq_bass_zero)
        speechButton.text = activity.getString(if (speech) R.string.eq_speech_on else R.string.eq_speech_off)
        bassButton.background = rounded(if (bass > 0) primaryFill else 0x26FFFFFF, panelStroke, 1, 14)
        speechButton.background = rounded(if (speech) primaryFill else 0x26FFFFFF, panelStroke, 1, 14)
        bassButton.isEnabled = supported
        speechButton.isEnabled = supported
        bassButton.alpha = if (supported) 1f else 0.45f
        speechButton.alpha = if (supported) 1f else 0.45f
    }

    private fun openProjectPage() {
        val url = activity.getString(R.string.project_url)
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(activity, activity.getString(R.string.project_link_no_browser, url), Toast.LENGTH_LONG).show()
        }
    }

    private fun updateRemoteAddress() {
        if (!::remoteAddressText.isInitialized || !::remoteQrImage.isInitialized) return
        val address = remoteAddressProvider()
        remoteAddressText.visibility = if (address == null) View.GONE else View.VISIBLE
        remoteAddressText.text = if (address == null) "" else activity.getString(R.string.remote_radio_panel_address, address)
        if (address == null) {
            remoteQrImage.visibility = View.GONE
            remoteQrImage.setImageDrawable(null)
            renderedQrAddress = null
        } else {
            if (renderedQrAddress != address) {
                try {
                    remoteQrImage.setImageBitmap(QrCodeGenerator.createBitmap(address, dp(92)))
                    renderedQrAddress = address
                } catch (e: Exception) {
                    remoteQrImage.setImageDrawable(null)
                    renderedQrAddress = null
                    Diag.log("Kod QR sterowania radiem: ${e.javaClass.simpleName}")
                }
            }
            remoteQrImage.visibility = if (renderedQrAddress == address) View.VISIBLE else View.GONE
        }
    }

    private fun reloadStations() {
        stations.clear()
        stations.addAll(repository.load())
    }

    private fun rebuildStations() {
        stationBox.removeAllViews()
        val entries = ArrayList<RadioStation?>().apply {
            addAll(stations)
            add(null)
        }
        entries.chunked(3).forEach { chunk ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (index in 0 until 3) {
                val entry = chunk.getOrNull(index)
                val tile = if (index < chunk.size) {
                    if (entry == null) addTile() else stationTile(entry)
                } else View(activity)
                row.addView(tile, LinearLayout.LayoutParams(0, dp(96), 1f).apply {
                    val margin = dp(4)
                    setMargins(margin, margin, margin, margin)
                })
            }
            stationBox.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun stationTile(station: RadioStation): View {
        val active = controller.currentStation()?.id == station.id && controller.isActive()
        val tile = FrameLayout(activity).apply {
            background = tileBackground(station.name, active)
            isClickable = true
            isFocusable = true
            contentDescription = station.name
        }
        val inner = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(8), dp(5), dp(5))
            isClickable = true
            isFocusable = true
            contentDescription = station.name
            setOnClickListener {
                controller.toggle(station)
                resetTimeout()
                refresh()
            }
            setOnLongClickListener {
                val clip = ClipData.newPlainText("DeskClock station", station.id)
                @Suppress("DEPRECATION")
                if (android.os.Build.VERSION.SDK_INT >= 24) {
                    startDragAndDrop(clip, View.DragShadowBuilder(tile), station.id, 0)
                } else {
                    startDrag(clip, View.DragShadowBuilder(tile), station.id, 0)
                }
                resetTimeout()
                true
            }
        }
        if (station.faviconUrl.isNotBlank()) {
            val icon = ImageView(activity).apply {
                visibility = View.INVISIBLE
                scaleType = ImageView.ScaleType.CENTER_CROP
                tag = station.faviconUrl
            }
            inner.addView(icon, LinearLayout.LayoutParams(dp(38), dp(38)).apply { bottomMargin = dp(3) })
            loadFavicon(icon, station.faviconUrl)
        }
        inner.addView(TextView(activity).apply {
            text = station.name
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            maxLines = 2
            setTypeface(typeface, if (active) Typeface.BOLD else Typeface.NORMAL)
        }, LinearLayout.LayoutParams(-1, -2))
        tile.addView(inner, FrameLayout.LayoutParams(-1, -1))
        tile.addView(TextView(activity).apply {
            text = "×"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(0xFFD4D9E2.toInt())
            contentDescription = activity.getString(R.string.radio_remove)
            background = rounded(0x33000000, 0, 0, 10)
            setOnClickListener {
                resetTimeout()
                confirmRemoval(station)
            }
        }, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.END or Gravity.TOP))
        tile.setOnLongClickListener { inner.performLongClick() }
        tile.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> event.localState is String
                DragEvent.ACTION_DRAG_ENTERED -> {
                    tile.background = rounded(0xCC315C4A.toInt(), accent, 2, 14)
                    true
                }
                DragEvent.ACTION_DRAG_EXITED -> {
                    tile.background = tileBackground(station.name, active)
                    true
                }
                DragEvent.ACTION_DROP -> {
                    val sourceId = event.localState as? String
                    val moved = sourceId != null && repository.moveBefore(sourceId, station.id)
                    if (moved) {
                        reloadStations()
                        rebuildStations()
                    }
                    resetTimeout()
                    moved
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    tile.background = tileBackground(station.name, active)
                    true
                }
                else -> true
            }
        }
        return tile
    }

    private fun addTile(): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(5), dp(5), dp(5), dp(5))
        background = rounded(0x22FFFFFF, 0xAA69D8FF.toInt(), 1, 14)
        isClickable = true
        isFocusable = true
        contentDescription = activity.getString(R.string.radio_add_new)
        addView(TextView(activity).apply {
            text = "+"
            textSize = 34f
            gravity = Gravity.CENTER
            setTextColor(accent)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(TextView(activity).apply {
            setText(R.string.radio_add_new)
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }, LinearLayout.LayoutParams(-1, -2))
        setOnClickListener {
            resetTimeout()
            showAddChoice()
        }
        setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> event.localState is String
                DragEvent.ACTION_DROP -> {
                    val sourceId = event.localState as? String
                    val moved = sourceId != null && repository.moveToEnd(sourceId)
                    if (moved) {
                        reloadStations()
                        rebuildStations()
                    }
                    moved
                }
                else -> true
            }
        }
    }

    private fun confirmRemoval(station: RadioStation) {
        suspendTimeout()
        val body = TextView(activity).apply {
            text = activity.getString(R.string.radio_remove_message, station.name)
            textSize = 15f
            setTextColor(infoColor)
        }
        val confirm = styledChild(
            title = activity.getString(R.string.radio_remove_title),
            body = body,
            positiveText = activity.getString(R.string.radio_remove),
            positiveFill = dangerFill,
            onPositive = { dlg, _ ->
                if (controller.currentStation()?.id == station.id) controller.stop()
                repository.removeById(station.id)
                reloadStations()
                refresh()
                dlg.dismiss()
            },
            negativeText = activity.getString(android.R.string.cancel)
        )
        childDialog = confirm
        confirm.setOnDismissListener {
            if (childDialog === confirm) childDialog = null
            resumeTimeout()
        }
        confirm.show()
    }

    private fun showAddChoice() {
        suspendTimeout()
        val holder = arrayOfNulls<Dialog>(1)
        var nextAction: (() -> Unit)? = null
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val catalogButton = listButton(activity.getString(R.string.radio_search_catalog))
        catalogButton.setOnClickListener {
            nextAction = { showCatalogDialog() }
            holder[0]?.dismiss()
        }
        val manualButton = listButton(activity.getString(R.string.radio_add_manual))
        manualButton.setOnClickListener {
            nextAction = { showManualDialog() }
            holder[0]?.dismiss()
        }
        body.addView(catalogButton, listParams())
        body.addView(manualButton, listParams())
        val choice = styledChild(
            title = activity.getString(R.string.radio_add_new),
            body = body,
            negativeText = activity.getString(android.R.string.cancel)
        )
        holder[0] = choice
        childDialog = choice
        choice.setOnDismissListener {
            if (childDialog === choice) childDialog = null
            resumeTimeout()
            // Na starszych Androidach nie pokazujemy nowego Dialogu nad zamykanym Dialogiem.
            // Najpierw kończymy animację/odpinamy okno wyboru, potem otwieramy właściwy formularz.
            nextAction?.let { action -> handler.post(action) }
        }
        choice.show()
    }

    /**
     * Katalog: po otwarciu lista polskich stacji, filtrowana lokalnie na każdą literę („*wpis*”).
     * Przy 3+ znakach i krótkiej pauzie dochodzi jedno zapytanie o cały świat (zawsze najwyżej jedno naraz).
     */
    private fun showCatalogDialog() {
        suspendTimeout()
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val filter = EditText(activity).apply {
            hint = activity.getString(R.string.radio_catalog_filter_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        styleEdit(filter)
        val info = TextView(activity).apply {
            setTextColor(infoColor)
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
            setText(R.string.radio_catalog_loading)
        }
        val results = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val worldHeader = TextView(activity).apply {
            setText(R.string.radio_catalog_world_header)
            setTextColor(accent)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
            visibility = View.GONE
        }
        val worldInfo = TextView(activity).apply {
            setTextColor(infoColor)
            textSize = 13f
            visibility = View.GONE
        }
        val worldResults = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val listContent = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(results, LinearLayout.LayoutParams(-1, -2))
            addView(worldHeader, LinearLayout.LayoutParams(-1, -2))
            addView(worldInfo, LinearLayout.LayoutParams(-1, -2))
            addView(worldResults, LinearLayout.LayoutParams(-1, -2))
        }
        val worldButton = pillButton(activity.getString(R.string.radio_catalog_world), 0x33FFFFFF, Color.WHITE)
        root.addView(filter, LinearLayout.LayoutParams(-1, -2))
        root.addView(info, LinearLayout.LayoutParams(-1, -2))
        root.addView(ScrollView(activity).apply { addView(listContent) }, LinearLayout.LayoutParams(-1, dp(280)))
        root.addView(worldButton, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8) })
        val catalogDialog = styledChild(
            title = activity.getString(R.string.radio_catalog_title),
            body = root,
            negativeText = activity.getString(R.string.close)
        )
        childDialog = catalogDialog

        var catalog: List<CatalogEntry>? = null
        var worldBusy = false
        var worldPending: String? = null
        var worldShown = ""
        val renderLocal = Runnable {
            val all = catalog ?: return@Runnable
            val matches = RadioCatalog.filter(all, filter.text.toString())
            results.removeAllViews()
            matches.take(LOCAL_LIMIT).forEach { entry -> results.addView(catalogButton(entry, catalogDialog, info), listParams()) }
            info.text = activity.getString(R.string.radio_catalog_count, matches.size, all.size) +
                if (matches.size > LOCAL_LIMIT) "\n" + activity.getString(R.string.radio_catalog_more, matches.size - LOCAL_LIMIT) else ""
        }
        lateinit var runWorld: (String) -> Unit
        runWorld = { query ->
            if (worldBusy) {
                worldPending = query
            } else {
                worldBusy = true
                worldHeader.visibility = View.VISIBLE
                worldInfo.visibility = View.VISIBLE
                worldInfo.setText(R.string.radio_catalog_world_searching)
                slowExecutor.execute {
                    val found = try { Result.success(RadioCatalog.searchWorld(query)) } catch (e: Exception) { Result.failure(e) }
                    runUi {
                        worldBusy = false
                        if (!catalogDialog.isShowing) return@runUi
                        if (RadioCatalog.normalize(filter.text.toString()) == RadioCatalog.normalize(query)) {
                            worldResults.removeAllViews()
                            val list = found.getOrNull()?.filter { it.country != "PL" }
                            if (list == null) {
                                worldInfo.text = activity.getString(R.string.radio_catalog_error,
                                    found.exceptionOrNull()?.message ?: "")
                            } else {
                                worldShown = RadioCatalog.normalize(query)
                                worldInfo.text = if (list.isEmpty()) activity.getString(R.string.radio_catalog_world_none) else ""
                                list.take(WORLD_LIMIT).forEach { entry -> worldResults.addView(catalogButton(entry, catalogDialog, worldInfo), listParams()) }
                            }
                        }
                        val next = worldPending
                        worldPending = null
                        if (next != null && RadioCatalog.normalize(next) != worldShown) runWorld(next)
                    }
                }
            }
        }
        val worldAuto = Runnable {
            val q = filter.text.toString().trim()
            if (RadioCatalog.normalize(q).length >= 3 && RadioCatalog.normalize(q) != worldShown) runWorld(q)
        }
        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(renderLocal)
                handler.postDelayed(renderLocal, 150L)
                handler.removeCallbacks(worldAuto)
                if (RadioCatalog.normalize(s?.toString().orEmpty()).length < 3) {
                    worldResults.removeAllViews()
                    worldHeader.visibility = View.GONE
                    worldInfo.visibility = View.GONE
                    worldShown = ""
                } else handler.postDelayed(worldAuto, 800L)
            }
        })
        worldButton.setOnClickListener {
            val q = filter.text.toString().trim()
            if (RadioCatalog.normalize(q).length < 2) {
                info.setText(R.string.radio_query_too_short)
            } else {
                worldShown = ""
                runWorld(q)
            }
        }
        catalogDialog.setOnDismissListener {
            handler.removeCallbacks(renderLocal)
            handler.removeCallbacks(worldAuto)
            if (childDialog === catalogDialog) childDialog = null
            resumeTimeout()
        }
        catalogDialog.show()
        slowExecutor.execute {
            val loaded = try { Result.success(RadioCatalog.polishStations(activity)) } catch (e: Exception) { Result.failure(e) }
            runUi {
                if (!catalogDialog.isShowing) return@runUi
                val list = loaded.getOrNull()
                if (list == null) {
                    info.text = activity.getString(R.string.radio_catalog_error, loaded.exceptionOrNull()?.message ?: "")
                    catalog = emptyList()
                } else {
                    catalog = list
                    renderLocal.run()
                }
            }
        }
    }

    private fun catalogButton(entry: CatalogEntry, parent: Dialog, info: TextView): Button {
        val country = RadioCatalog.countryName(entry.country)
        val label = buildString {
            append(entry.name)
            if (country.isNotBlank()) append("  ·  ").append(country)
            if (entry.streams.size > 1) append("  (").append(entry.streams.size).append(")")
        }
        return listButton(label).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                resetTimeout()
                if (entry.streams.size == 1) {
                    isEnabled = false
                    info.setText(R.string.radio_validating)
                    validateAndAdd(RadioStation(RadioStation.stableId(entry.name, entry.streams[0]), entry.name, entry.streams[0], entry.favicon),
                        trustedCatalogResult = true) { ok, message ->
                        isEnabled = true
                        if (ok) {
                            parent.dismiss()
                        } else {
                            info.text = message
                        }
                    }
                } else showEntryStreams(entry, parent, info)
            }
        }
    }

    /** Wybór jednego z kilku streamów tej samej stacji — bez dodatkowego zapytania do sieci. */
    private fun showEntryStreams(entry: CatalogEntry, parent: Dialog, parentInfo: TextView) {
        suspendTimeout()
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val info = TextView(activity).apply {
            setText(R.string.radio_choose_stream)
            setTextColor(infoColor)
            textSize = 13f
            setPadding(0, 0, 0, dp(8))
        }
        val streamsBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(info, LinearLayout.LayoutParams(-1, -2))
        root.addView(ScrollView(activity).apply { addView(streamsBox) }, LinearLayout.LayoutParams(-1, dp(280)))
        val streamDialog = styledChild(
            title = activity.getString(R.string.radio_streams_title, entry.name),
            body = root,
            negativeText = activity.getString(android.R.string.cancel)
        )
        childDialog = streamDialog
        streamDialog.setOnDismissListener {
            if (childDialog === streamDialog) childDialog = parent.takeIf { it.isShowing }
            resumeTimeout()
        }
        entry.streams.forEachIndexed { index, url ->
            val button = listButton("${index + 1}. $url").apply { textSize = 11f }
            button.setOnClickListener {
                button.isEnabled = false
                info.setText(R.string.radio_validating)
                validateAndAdd(RadioStation(RadioStation.stableId(entry.name, url), entry.name, url, entry.favicon),
                    trustedCatalogResult = true) { ok, message ->
                    if (ok) {
                        streamDialog.dismiss()
                        parent.dismiss()
                    } else {
                        button.isEnabled = true
                        info.text = message
                        parentInfo.text = message
                    }
                }
            }
            streamsBox.addView(button, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(8) })
        }
        streamDialog.show()
    }

    /** Bluetooth: włącz/wyłącz i wybór sparowanego głośnika (Android do 11). */
    private fun showBluetoothDialog() {
        suspendTimeout()
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val power = CheckBox(activity).apply {
            setText(R.string.bt_power)
            setTextColor(Color.WHITE)
            textSize = 16f
        }
        val info = TextView(activity).apply {
            setTextColor(infoColor)
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
            setText(R.string.bt_working)
        }
        val devices = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(power, LinearLayout.LayoutParams(-1, -2))
        root.addView(info, LinearLayout.LayoutParams(-1, -2))
        root.addView(ScrollView(activity).apply { addView(devices) }, LinearLayout.LayoutParams(-1, dp(240)))
        val btDialog = styledChild(
            title = activity.getString(R.string.bt_title),
            body = root,
            negativeText = activity.getString(R.string.close)
        )
        childDialog = btDialog
        var busy = false
        var updating = false
        lateinit var load: () -> Unit
        fun act(work: () -> Boolean, delayMs: Long) {
            busy = true
            info.setText(R.string.bt_working)
            power.isEnabled = false
            for (i in 0 until devices.childCount) devices.getChildAt(i).isEnabled = false
            slowExecutor.execute {
                val ok = try { work() } catch (_: Exception) { false }
                handler.postDelayed({
                    busy = false
                    if (!btDialog.isShowing) return@postDelayed
                    if (!ok) info.setText(R.string.bt_failed)
                    load()
                }, delayMs)
            }
        }
        load = {
            if (!busy) slowExecutor.execute {
                val st = BluetoothAudio.state(activity)
                runUi {
                    if (!btDialog.isShowing || busy) return@runUi
                    updating = true
                    power.isChecked = st.enabled
                    power.isEnabled = st.supported
                    updating = false
                    devices.removeAllViews()
                    info.text = when {
                        !st.supported -> activity.getString(R.string.bt_unsupported)
                        !st.enabled -> activity.getString(R.string.bt_off_info)
                        st.devices.isEmpty() -> activity.getString(R.string.bt_no_devices)
                        else -> ""
                    }
                    st.devices.forEach { d ->
                        val label = d.name + if (d.connected) "  ✓ " + activity.getString(R.string.bt_connected) else ""
                        val b = listButton(label)
                        if (d.connected) b.background = rounded(0x5539A0D0, accent, 2, 12)
                        b.setOnClickListener {
                            resetTimeout()
                            if (d.connected) act({ BluetoothAudio.disconnect(activity, d.address) }, 1_500L)
                            else act({ BluetoothAudio.connect(activity, d.address) }, 3_000L)
                        }
                        devices.addView(b, listParams())
                    }
                }
            }
        }
        power.setOnCheckedChangeListener { _, checked ->
            if (!updating && !busy) {
                resetTimeout()
                act({ BluetoothAudio.setEnabled(checked) }, 3_000L)
            }
        }
        btRefresh = { if (btDialog.isShowing) load() }
        btDialog.setOnDismissListener {
            btRefresh = null
            if (childDialog === btDialog) childDialog = null
            resumeTimeout()
        }
        btDialog.show()
        load()
    }

    private fun showManualDialog() {
        suspendTimeout()
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val name = EditText(activity).apply {
            hint = activity.getString(R.string.radio_station_name)
            isSingleLine = true
        }
        styleEdit(name)
        val url = EditText(activity).apply {
            hint = activity.getString(R.string.radio_stream_url)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        styleEdit(url)
        val info = TextView(activity).apply {
            setTextColor(errorColor)
            textSize = 13f
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(name, LinearLayout.LayoutParams(-1, -2))
        root.addView(url, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(info, LinearLayout.LayoutParams(-1, -2))
        val manual = styledChild(
            title = activity.getString(R.string.radio_add_manual),
            body = root,
            positiveText = activity.getString(R.string.radio_save),
            positiveFill = primaryFill,
            onPositive = { dlg, save ->
                val stationName = name.text.toString().trim()
                val streamUrl = url.text.toString().trim()
                if (stationName.isBlank() || !RadioNetwork.isHttpUrl(streamUrl)) {
                    info.setTextColor(errorColor)
                    info.setText(R.string.radio_manual_invalid)
                } else {
                    save.isEnabled = false
                    info.setTextColor(infoColor)
                    info.setText(R.string.radio_validating)
                    val candidate = RadioStation(RadioStation.stableId(stationName, streamUrl), stationName.take(80), streamUrl)
                    validateAndAdd(candidate) { ok, message ->
                        if (ok) dlg.dismiss()
                        else {
                            save.isEnabled = true
                            info.setTextColor(errorColor)
                            info.text = message
                        }
                    }
                }
            },
            negativeText = activity.getString(android.R.string.cancel)
        )
        childDialog = manual
        manual.setOnDismissListener {
            if (childDialog === manual) childDialog = null
            resumeTimeout()
        }
        manual.show()
    }

    private fun validateAndAdd(
        candidate: RadioStation,
        trustedCatalogResult: Boolean = false,
        finished: (Boolean, String) -> Unit
    ) {
        executor.execute {
            // Radio Browser zwraca tu wyłącznie lastcheckok=1 i URL po rozwiązaniu
            // przekierowań. Ponowne otwieranie nieskończonego streamu blokowało zapis
            // na części starszych urządzeń; walidację sieciową zachowujemy dla URL ręcznych.
            val validation = if (trustedCatalogResult) {
                RadioNetwork.Validation(true, candidate.streamUrl)
            } else {
                RadioNetwork.validateStream(candidate.streamUrl)
            }
            val addResult = if (validation.ok && !dismissed && !Thread.currentThread().isInterrupted) {
                repository.addIfAbsent(candidate.copy(streamUrl = validation.resolvedUrl))
            } else null
            runUi {
                if (!validation.ok) {
                    finished(false, activity.getString(R.string.radio_validation_failed, validation.detail))
                    return@runUi
                }
                if (addResult == RadioStationRepository.AddResult.DUPLICATE) {
                    finished(false, activity.getString(R.string.radio_already_added)); return@runUi
                }
                if (addResult != RadioStationRepository.AddResult.ADDED) {
                    finished(false, activity.getString(R.string.remote_radio_save_failed)); return@runUi
                }
                reloadStations()
                refresh()
                Toast.makeText(activity, R.string.radio_added, Toast.LENGTH_SHORT).show()
                finished(true, "")
            }
        }
    }

    private fun loadFavicon(view: ImageView, url: String) {
        executor.execute {
            val bitmap = RadioNetwork.loadFavicon(url) ?: return@execute
            runUi {
                if (view.tag == url && !bitmap.isRecycled) {
                    view.setImageBitmap(bitmap)
                    view.visibility = View.VISIBLE
                }
            }
        }
    }

    /** Okno pomocnicze w tym samym stylu co panel: ciemne, zaokrąglone, z własnymi przyciskami. */
    private fun styledChild(
        title: String,
        body: View?,
        positiveText: String? = null,
        positiveFill: Int = primaryFill,
        onPositive: ((Dialog, Button) -> Unit)? = null,
        negativeText: String? = null
    ): Dialog {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = rounded(childFill, panelStroke, 1, 18)
        }
        card.addView(TextView(activity).apply {
            text = title
            textSize = 19f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        }, LinearLayout.LayoutParams(-1, -2))
        if (body != null) card.addView(body, LinearLayout.LayoutParams(-1, -2))

        val dlg = Dialog(activity)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val buttons = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        if (negativeText != null) {
            val negative = pillButton(negativeText, 0x33FFFFFF, Color.WHITE)
            negative.setOnClickListener { dlg.dismiss() }
            buttons.addView(negative, LinearLayout.LayoutParams(-2, dp(44)).apply { rightMargin = dp(8) })
        }
        if (positiveText != null) {
            val positive = pillButton(positiveText, positiveFill, Color.WHITE)
            positive.setOnClickListener { onPositive?.invoke(dlg, positive) }
            buttons.addView(positive, LinearLayout.LayoutParams(-2, dp(44)))
        }
        card.addView(buttons, LinearLayout.LayoutParams(-1, -2))

        dlg.setContentView(card)
        dlg.setCanceledOnTouchOutside(true)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dlg.window?.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        dlg.window?.setDimAmount(0.45f)
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.setOnShowListener {
            val metrics = activity.resources.displayMetrics
            dlg.window?.setLayout(
                min((metrics.widthPixels * 0.86f).toInt(), dp(480)),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        return dlg
    }

    private fun pillButton(label: String, fill: Int, textColor: Int): Button = Button(activity).apply {
        text = label
        isAllCaps = false
        setTextColor(textColor)
        background = rounded(fill, panelStroke, 1, 14)
        setPadding(dp(14), 0, dp(14), 0)
    }

    private fun listButton(label: String): Button = Button(activity).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setTextColor(Color.WHITE)
        background = rounded(0x26FFFFFF, panelStroke, 1, 12)
        setPadding(dp(14), 0, dp(14), 0)
    }

    private fun listParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, dp(48)).apply { bottomMargin = dp(8) }

    private fun styleEdit(edit: EditText) {
        edit.setTextColor(Color.WHITE)
        edit.setHintTextColor(0xFF8A97A8.toInt())
        edit.background = rounded(0x33FFFFFF, panelStroke, 1, 10)
        edit.setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun tileBackground(name: String, active: Boolean): GradientDrawable {
        val colors = intArrayOf(0x24496B, 0x5A356F, 0x315C4A, 0x6B4430, 0x3E4D70, 0x6A3546)
        val index = abs(name.hashCode() % colors.size)
        val fill = withAlpha(colors[index], if (active) 0xE6 else 0x99)
        return rounded(fill, if (active) 0xFFFFD54F.toInt() else panelStroke, if (active) 3 else 1, 14)
    }

    private fun withAlpha(rgb: Int, alpha: Int): Int = (rgb and 0x00FFFFFF) or (alpha shl 24)

    private fun rounded(fill: Int, stroke: Int, strokeDp: Int, radiusDp: Int = 10): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

    private fun suspendTimeout() {
        timeoutPauseDepth++
        handler.removeCallbacks(timeout)
    }

    private fun resumeTimeout() {
        if (timeoutPauseDepth > 0) timeoutPauseDepth--
        resetTimeout()
    }

    private fun resetTimeout() {
        handler.removeCallbacks(timeout)
        if (!dismissed && timeoutPauseDepth == 0 && ::dialog.isInitialized && dialog.isShowing) {
            handler.postDelayed(timeout, 20_000L)
        }
    }

    private fun runUi(block: () -> Unit) {
        if (!dismissed && !activity.isFinishing) activity.runOnUiThread(block)
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density + 0.5f).toInt()
}

private const val LOCAL_LIMIT = 60
private const val WORLD_LIMIT = 40

private class TouchAwareLinearLayout(context: Context, private val touched: () -> Unit) : LinearLayout(context) {
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) touched()
        return super.dispatchTouchEvent(event)
    }
}
