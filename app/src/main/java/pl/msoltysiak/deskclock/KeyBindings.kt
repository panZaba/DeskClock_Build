@file:Suppress("DEPRECATION")

package pl.msoltysiak.deskclock

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** Akcje dostępne z klawiatury, pilota lub prezentera. Identyfikatory są zapisywane w ustawieniach — nie zmieniać. */
enum class KeyAction(val id: String, val labelRes: Int, val favorite: Int = 0) {
    VOL_UP("vol_up", R.string.key_action_vol_up),
    VOL_DOWN("vol_down", R.string.key_action_vol_down),
    STATION_NEXT("station_next", R.string.key_action_station_next),
    STATION_PREV("station_prev", R.string.key_action_station_prev),
    RADIO_TOGGLE("radio_toggle", R.string.key_action_radio_toggle),
    BT_TOGGLE("bt_toggle", R.string.key_action_bt_toggle),
    FAV_1("fav_1", R.string.key_action_favorite, 1),
    FAV_2("fav_2", R.string.key_action_favorite, 2),
    FAV_3("fav_3", R.string.key_action_favorite, 3),
    FAV_4("fav_4", R.string.key_action_favorite, 4),
    FAV_5("fav_5", R.string.key_action_favorite, 5),
    FAV_6("fav_6", R.string.key_action_favorite, 6),
    FAV_7("fav_7", R.string.key_action_favorite, 7),
    FAV_8("fav_8", R.string.key_action_favorite, 8),
    FAV_9("fav_9", R.string.key_action_favorite, 9),
    PHOTO_NEXT("photo_next", R.string.key_action_photo_next),
    SLEEP("sleep", R.string.key_action_sleep),
    REFRESH("refresh", R.string.key_action_refresh);

    fun label(activity: Activity): String =
        if (favorite > 0) activity.getString(labelRes, favorite) else activity.getString(labelRes)

    companion object {
        fun byId(id: String): KeyAction? = values().firstOrNull { it.id == id }
    }
}

/**
 * Przypisania „klawisz + krótkie/długie naciśnięcie” → akcja, zapisane jako JSON w ustawieniach.
 * Jedna akcja może mieć kilka klawiszy (np. klawiatura i prezenter), jeden klawisz w danym trybie — jedną akcję.
 */
object KeyBindings {
    /** Od tego czasu przytrzymania naciśnięcie jest „długie”. */
    const val LONG_PRESS_MS = 600L

    fun key(keyCode: Int, long: Boolean): String = "$keyCode:${if (long) "L" else "S"}"

    fun load(prefs: Prefs): MutableMap<String, KeyAction> {
        val result = LinkedHashMap<String, KeyAction>()
        val raw = prefs.keyBindingsJson
        if (raw.isBlank()) return result
        try {
            val json = JSONObject(raw)
            val names = json.keys()
            while (names.hasNext()) {
                val name = names.next()
                if (!name.matches(Regex("\\d{1,4}:[SL]"))) continue
                KeyAction.byId(json.optString(name))?.let { result[name] = it }
            }
        } catch (e: Exception) {
            Diag.log("Klawisze — błędny zapis przypisań: ${e.javaClass.simpleName}")
        }
        return result
    }

    fun save(prefs: Prefs, map: Map<String, KeyAction>) {
        val json = JSONObject()
        map.forEach { (name, action) -> json.put(name, action.id) }
        prefs.keyBindingsJson = json.toString()
    }

    /** Czytelny opis przypisania, np. „PAGE_DOWN” albo „PAGE_DOWN (przytrzymanie)”. */
    fun describe(activity: Activity, binding: String): String {
        val code = binding.substringBefore(':').toIntOrNull() ?: return binding
        val long = binding.endsWith(":L")
        val name = keyName(code)
        return if (long) activity.getString(R.string.keys_long_suffix, name) else name
    }

    fun keyName(code: Int): String = try {
        KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
    } catch (_: Exception) {
        code.toString()
    }
}

/** Okno przypisywania klawiszy w Ustawieniach. Klawisz przypisuje się, naciskając go. */
class KeyBindingsDialog(
    private val activity: Activity,
    private val onClosed: () -> Unit
) {
    private val prefs = Prefs(activity)
    private val map = KeyBindings.load(prefs)
    private lateinit var list: LinearLayout
    private val density = activity.resources.displayMetrics.density

    fun show() {
        list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(list) }
        fillList()
        AlertDialog.Builder(activity)
            .setTitle(R.string.keys_mapping)
            .setView(scroll)
            .setPositiveButton(R.string.close, null)
            .setOnDismissListener { onClosed() }
            .show()
    }

    private fun dp(value: Int) = (value * density).toInt()

    private fun fillList() {
        list.removeAllViews()
        list.addView(TextView(activity).apply {
            setText(R.string.keys_mapping_hint)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            textSize = 13f
        })
        KeyAction.values().forEach { action ->
            val bound = map.filterValues { it == action }.keys.toList()
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(10), dp(20), dp(10))
                isClickable = true
                isFocusable = true
                setBackgroundResource(android.R.drawable.list_selector_background)
                setOnClickListener { onActionClicked(action, bound) }
            }
            row.addView(TextView(activity).apply {
                text = action.label(activity)
                textSize = 17f
                setTypeface(typeface, Typeface.BOLD)
            })
            row.addView(TextView(activity).apply {
                text = if (bound.isEmpty()) activity.getString(R.string.keys_unassigned)
                else bound.joinToString(", ") { KeyBindings.describe(activity, it) }
                textSize = 14f
                alpha = 0.75f
            })
            list.addView(row)
        }
    }

    private fun onActionClicked(action: KeyAction, bound: List<String>) {
        if (bound.isEmpty()) {
            capture(action)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(action.label(activity))
            .setItems(arrayOf(activity.getString(R.string.keys_assign_another), activity.getString(R.string.keys_clear))) { _, which ->
                if (which == 0) capture(action) else {
                    bound.forEach { map.remove(it) }
                    KeyBindings.save(prefs, map)
                    fillList()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Okno „naciśnij klawisz”: mierzy czas trzymania i rozpoznaje krótkie/długie naciśnięcie. */
    private fun capture(action: KeyAction) {
        val info = TextView(activity).apply {
            setText(R.string.keys_press_now)
            gravity = Gravity.CENTER
            textSize = 18f
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        var downCode = -1
        var downAt = 0L
        lateinit var dialog: AlertDialog
        dialog = AlertDialog.Builder(activity)
            .setTitle(action.label(activity))
            .setView(info)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnKeyListener { _, code, event ->
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    if (event.repeatCount == 0) {
                        downCode = code
                        downAt = event.eventTime
                        info.text = activity.getString(R.string.keys_detected, KeyBindings.keyName(code))
                    } else if (code == downCode && event.eventTime - downAt >= KeyBindings.LONG_PRESS_MS) {
                        info.text = activity.getString(R.string.keys_detected_long, KeyBindings.keyName(code))
                    }
                }
                KeyEvent.ACTION_UP -> if (code == downCode) {
                    val long = event.eventTime - downAt >= KeyBindings.LONG_PRESS_MS
                    downCode = -1
                    dialog.dismiss()
                    assign(action, KeyBindings.key(code, long))
                }
            }
            true
        }
        dialog.show()
    }

    private fun assign(action: KeyAction, binding: String) {
        val existing = map[binding]
        if (existing == null || existing == action) {
            map[binding] = action
            KeyBindings.save(prefs, map)
            fillList()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(KeyBindings.describe(activity, binding))
            .setMessage(activity.getString(R.string.keys_conflict, existing.label(activity), action.label(activity)))
            .setPositiveButton(R.string.keys_replace) { _, _ ->
                map[binding] = action
                KeyBindings.save(prefs, map)
                fillList()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
