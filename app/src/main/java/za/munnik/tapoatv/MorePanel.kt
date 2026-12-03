package za.munnik.tapoatv

import android.app.Activity
import android.view.KeyEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.TextView

/**
 * Dock "More" (boss 2026-12-03): the dock shows only his favourite buttons (max [MAX]) + More. This right-hand panel lists
 * EVERY dock button: OK = do it, hold OK = star / unstar it for the dock. Favourites are per device (prefs dock_favs, not synced).
 * The same panel also shows a plain pick list ([choose]), e.g. the camera's resolutions for Quality.
 */
class MorePanel(
    private val act: Activity,
    private val buttons: List<Pair<String, Int>>, // (key saved in prefs, dock button view id), in dock order
    private val note: (String) -> Unit,
    private val changed: () -> Unit, // favourites changed: redraw the dock
    private val back: () -> Unit,    // BACK: return to the dock
    private val run: (Int) -> Unit,  // OK on a row: the panel is closed, do that dock button's job
) {
    private val panel = act.findViewById<View>(R.id.morePanel)
    private val title = act.findViewById<TextView>(R.id.moreTitle)
    private val hintLine = act.findViewById<TextView>(R.id.moreHints)
    private val list = act.findViewById<ListView>(R.id.moreList)
    private val prefs = act.getSharedPreferences("tapo", Activity.MODE_PRIVATE)
    private val width get() = 500 * act.resources.displayMetrics.density
    private var held = false
    private var pick: (Int) -> Unit = {}
    private var starring = false // the More list (hold OK = star); false = a plain pick list

    var isOpen = false
        private set

    init {
        list.setOnItemClickListener { _, _, i, _ -> close(); pick(i) }
    }

    /** The keys of the buttons that show in the dock. */
    fun favs(): List<String> = prefs.getString("dock_favs", null)?.split(',')?.filter { k -> buttons.any { it.first == k } }
        ?: listOf("shot", "rec", "zoom", "pos") // boss 2026-12-03 default

    fun open() {
        starring = true
        pick = { run(buttons[it].second) }
        title.text = "More"
        hintLine.text = hints("OK" to "do it", "hold OK" to "★ dock", "BACK" to "back")
        fill(0)
        slideIn()
    }

    /** A plain list: OK on row i = close + [then] (i); BACK = back to the dock. */
    fun choose(head: String, rows: List<String>, select: Int, then: (Int) -> Unit) {
        starring = false
        pick = then
        title.text = head
        hintLine.text = hints("OK" to "choose", "BACK" to "back")
        list.adapter = ArrayAdapter(act, R.layout.pos_row, rows)
        list.setSelection(select.coerceIn(0, maxOf(0, rows.size - 1)))
        slideIn()
    }

    private fun slideIn() {
        isOpen = true
        panel.translationX = width
        panel.visibility = View.VISIBLE
        panel.animate().translationX(0f).setDuration(200).start()
        list.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        panel.animate().translationX(width).setDuration(200).withEndAction { panel.visibility = View.GONE }.start()
    }

    fun hideNow() { isOpen = false; panel.visibility = View.GONE }

    /** Every key while the panel is open comes here first. True = handled. */
    fun key(e: KeyEvent): Boolean {
        val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER
        if (ok && held) { if (e.action == KeyEvent.ACTION_UP) held = false; return true } // swallow the rest of a hold
        if (ok && starring && e.action == KeyEvent.ACTION_DOWN && e.repeatCount > 0 && list.hasFocus()) { // hold OK, like the dock
            held = true
            list.isPressed = false // the press became a hold: no click on release
            star(list.selectedItemPosition)
            return true
        }
        if (e.keyCode == KeyEvent.KEYCODE_BACK) { if (e.action == KeyEvent.ACTION_DOWN) { close(); back() }; return true }
        return false
    }

    private fun star(i: Int) {
        val key = buttons.getOrNull(i)?.first ?: return
        val f = favs()
        val now = when {
            key in f -> f - key
            f.size >= MAX -> { note("The dock is full — hold OK on a ★ to take one out first"); return }
            else -> buttons.map { it.first }.filter { it in f || it == key } // keep dock order
        }
        prefs.edit().putString("dock_favs", now.joinToString(",")).apply()
        changed()
        fill(i)
    }

    private fun fill(select: Int) {
        val f = favs()
        // the dock button's own text: "Stop" while recording, "Mic off" / "Mic on", "1080p"
        val rows = buttons.map { (k, id) -> (if (k in f) "★   " else "☆   ") + act.findViewById<TextView>(id).text }
        list.adapter = ArrayAdapter(act, R.layout.pos_row, rows)
        list.setSelection(select.coerceIn(0, rows.size - 1))
    }

    companion object { const val MAX = 4 }
}
