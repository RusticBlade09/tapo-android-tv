package za.munnik.tapoatv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.TextureView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.ui.PlayerView
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** 2x2 grid of cameras. OK = full screen (HD + PTZ on the arrows), Back = grid. MENU = new password / rescan. */
@OptIn(UnstableApi::class)
/** Settings shared with the other devices (started once the password hash is known). */
var sync: SettingsSync? = null

class MainActivity : Activity() {
    private class Cam(val ip: String, val tile: FrameLayout, val view: PlayerView, val label: TextView, val asleep: TextView, val down: TextView, val batt: TextView) {
        var player: ExoPlayer? = null
        var control: TapoControl? = null
        var name = ip
        var mac = ""
        var clip: Clip? = null // a hub recording is playing instead of live
        var live = false // first frame shown (or gave up) — the start-up spinner waits for every camera
        var battery = false // sleeps in the grid (BATTERY_MODELS)
        var seenAt = 0L // uptime it last answered while asleep (Scanner.isTapo) or last streamed; 0 = never
        var checked = false // asleep: asked at least once whether it answers
        var battAt = 0L // uptime its battery was last read (battery cams, every BATTERY_EVERY_MS)
        @Volatile var lastFrame = 0L // uptime of the newest live frame of this player; 0 = none yet
        @Volatile var firstFrame = 0L // uptime of this player's first frame (a new stream jerks for a few seconds)
        var stalled = false // picture stood still > 3 s, or jerked > 1 s: flashing yellow frame until the new stream shows frames (min 3 s)
        var stalledAt = 0L
        val stalls = ArrayDeque<Long>() // when it stalled, for "keeps freezing"
    }

    private var scanning = false // network scan still running
    private var startup = false  // the "Searching…" card is up and waits for the scan + every first frame
    private var startupAt = 0L
    private val SEARCHING = "Searching for cameras on the network…"

    private val main = Handler(Looper.getMainLooper())
    private val bg = Executors.newCachedThreadPool()
    private val cams = mutableListOf<Cam>()
    private var full: Cam? = null
    private var creds: Creds? = null
    private var hub: Pair<String, TapoControl>? = null // the H500 HomeBase that keeps the recordings
    private val pos by lazy {
        PositionsPanel(this, { msg, busy -> status(msg, busy) }, { note(it) }) { msg ->
            if (findViewById<TextView>(R.id.status).text.toString() == msg) status(null)
        }
    }
    private val panel by lazy {
        RecordingsPanel(this, { creds }, { busy -> status(if (busy) "Loading recordings…" else null, busy) }, { clip ->
            full?.let { play(it, hd = true, clip) } ?: status(null) // Back was pressed while the clip was found
        }) { msg, finished -> if (finished) { note(msg); bg.execute { trim() } } else status(msg, busy = true) }
    }
    private val gal by lazy {
        GalleryPanel(this, { msg, busy -> status(msg, busy) }, { note(it) }) { on ->
            full?.let { c -> if (on) play(c, hd = true) else { c.player?.release(); c.player = null } }
        }
    }
    // every dock button (key in prefs dock_favs → view), in dock order; Neighbours stays hidden on the TV
    private val dockButtons = listOf("shot" to R.id.dockShot, "rec" to R.id.dockRec, "zoom" to R.id.dockZoom, "quality" to R.id.dockQuality, "mic" to R.id.dockMic,
        "pos" to R.id.dockPos, "saved" to R.id.dockSaved, "reboot" to R.id.dockReboot)
    private val more by lazy {
        MorePanel(this, dockButtons, { note(it) }, { dockFavs() }, { showDock(R.id.dockMore) }) { id ->
            full?.tile?.requestFocus()
            if (id == R.id.dockReboot) showDock() // its "Are you sure?" row lives in the dock
            findViewById<View>(id).performClick()
        }
    }
    private val clipTime = SimpleDateFormat("EEE HH:mm:ss", Locale.US)
    private var clipLoadStart = 0L // when the "Loading recording…" spinner appeared
    private var okHeld = false // OK went down in full-screen live: release = recordings, hold = dock
    private var longOk = false // the dock opened on this press: swallow the rest of it

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.main)
        findViewById<View>(R.id.dockShot).setOnClickListener { hideDock(); full?.let { screenshot(it) } }
        findViewById<View>(R.id.dockRec).setOnClickListener { hideDock(); if (rec != null) stopRec() else full?.let { startRec(it) } }
        findViewById<View>(R.id.dockMic).setOnClickListener { hideDock(); full?.let { toggleMic(it) } }
        findViewById<View>(R.id.dockLink).setOnClickListener { hideDock(); full?.let { pickNeighbours(it) } }
        findViewById<View>(R.id.dockPos).setOnClickListener {
            hideDock()
            full?.let { c -> c.control?.let { pos.open(c.name, it) } ?: note("⚠  No connection to ${c.name}") }
        }
        findViewById<View>(R.id.dockSaved).setOnClickListener { hideDock(); gal.open() }
        findViewById<View>(R.id.dockReboot).setOnClickListener { full?.let { askReboot(it) } }
        findViewById<View>(R.id.dockZoom).setOnClickListener { hideDock(); full?.let { zoomTo(it, 2f) } }
        findViewById<View>(R.id.dockMore).setOnClickListener { hideDock(); more.open() }
        findViewById<View>(R.id.dockQuality).setOnClickListener { hideDock(); full?.let { quality(it) } }
        findViewById<View>(R.id.dockNo).setOnClickListener {
            dockAsk(false)
            findViewById<View>(R.id.dockReboot).let { if (it.visibility == View.VISIBLE) it else findViewById(R.id.dockMore) }.requestFocus()
        }
        findViewById<View>(R.id.dockYes).setOnClickListener { hideDock(); full?.let { reboot(it) } }
        bg.execute { trim() }
        // the tag changes size (C3 → an error text) or shows again: keep the battery pill just left of it
        listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).forEach { id ->
            findViewById<FrameLayout>(id).getChildAt(1).addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                cams.firstOrNull { it.label === v }?.let { c -> v.post { placeBattery(c) } }
            }
        }
        findViewById<TextView>(R.id.dockHints).text = hints("◀ ▶" to "choose", "OK" to "do it", "BACK" to "close")
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        val md5 = prefs.getString("md5u", null)
        val sha = prefs.getString("sha256u", null)
        if (md5 == null || sha == null) askPassword() else { creds = Creds(md5, sha); startSync(creds!!); findCameras() }
    }

    /** Settings shared with the PC over the home network (core SettingsSync): neighbours, sort order, last watched. */
    private fun startSync(c: Creds) {
        if (sync != null) return
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        // some Wi-Fi chips drop broadcasts in power save without this lock
        runCatching { (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).createMulticastLock("sync").apply { setReferenceCounted(false); acquire() } }
        sync = SettingsSync(c.sha256u, { prefs.getString("sync", "") ?: "" }, { prefs.edit().putString("sync", it).apply() }) { k, v ->
            val e = prefs.edit()
            when {
                k == "sort_oldest" -> e.putBoolean(k, v == "true")
                k.startsWith("watched_") -> e.putLong(k, v.toLongOrNull() ?: 0L)
                else -> e.putStringSet(k, v.split(',').filter { it.isNotBlank() }.toSet()) // near_<ip>
            }
            e.apply()
            android.util.Log.d("sync", "from another device: $k = $v")
        }.apply {
            prefs.all.forEach { (k, v) -> seed(k, if (v is Set<*>) v.joinToString(",") else v.toString()) }
            // an event the PC saw first: show it now, unless our own poll already did (HubEvents.seen)
            onEvent = { mac, start, codes ->
                if (events?.second?.seen(mac, start) != false) {
                    android.util.Log.d("events", "from another device: $mac start=$start now=${System.currentTimeMillis() / 1000} codes=$codes")
                    main.post { if (inFront) eventFor(mac, codes) } // hidden app: no camera may start playing
                }
            }
            start()
        }
    }

    private fun askPassword() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        AlertDialog.Builder(this)
            .setTitle("Tapo password")
            .setMessage("Type your Tapo account password. Only a hash of it is stored, never the password itself.")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("OK") { _, _ ->
                val pw = input.text.toString()
                val c = Creds(TapoCrypto.md5u(pw), TapoCrypto.sha256u(pw))
                getSharedPreferences("tapo", MODE_PRIVATE).edit().putString("md5u", c.md5u).putString("sha256u", c.sha256u).apply()
                creds = c
                startSync(c)
                findCameras()
            }
            .show()
    }

    private fun findCameras() {
        status(SEARCHING, busy = true)
        startupAt = SystemClock.uptimeMillis()
        releaseAll()
        val c = creds ?: return
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        // A busy camera can miss the scan, so cameras seen before are always kept — and started right away,
        // so their pictures come up while the scan runs. The one card spinner stays until all of it is done.
        // A camera that moved to a new IP (router reset, 2026-11-30) is recognised by its MAC and its old IP is dropped.
        val known = prefs.getStringSet("cams", emptySet())!!
        scanning = true
        startup = true
        // grid order = camera name (boss 2026-11-28: C1, C2, C3), not IP; shortcut: plain text order, "CAMERA 10" would come before 2
        showGrid(known.sortedBy { prefs.getString("name_$it", it) }.map { ip -> Triple(ip, TapoControl(ip, c), null) })
        bg.execute {
            val all = (Scanner.scan() + known).distinct().sortedBy { it.substringAfterLast('.').toInt() }
                .map { ip -> TapoControl(ip, c).let { ctl -> Triple(ip, ctl, bg.submit<org.json.JSONObject?> { ctl.info() }) } }
                .map { (ip, ctl, info) -> Triple(ip, ctl, info.get()) }
                .sortedBy { (ip, _, info) -> info?.optString("device_alias")?.takeIf { it.isNotEmpty() } ?: prefs.getString("name_$ip", ip) }
            // shortcut: a Tapo hub (H500 etc.) is spotted by its model name starting with "H"; it has no live video
            val isHub = { t: Triple<String, TapoControl, org.json.JSONObject?> -> t.third?.optString("device_model")?.startsWith("H") == true }
            // old IPs that don't answer while the same MAC answers somewhere else = the camera moved: forget them
            val liveMacs = all.mapNotNull { (_, _, info) -> info?.optString("mac")?.uppercase()?.takeIf { it.isNotEmpty() } }.toSet()
            val moved = all.filter { (ip, _, info) -> info == null && prefs.getString("mac_$ip", "")!!.uppercase() in liveMacs }.map { it.first }.toSet()
            val found = all.filterNot(isHub).filterNot { it.first in moved }
            val hubIp = all.firstOrNull(isHub)?.first ?: prefs.getString("hub", null)
            hub = hubIp?.let { ip -> ip to (all.firstOrNull { it.first == ip }?.second ?: TapoControl(ip, c)) }
            val edit = prefs.edit().putStringSet("cams", known - moved + found.filter { it.third != null }.map { it.first }).putString("hub", hubIp)
            moved.forEach { ip -> listOf("name_", "mac_", "model_").forEach { edit.remove(it + ip) } }
            found.forEach { (ip, _, info) -> // remembered so the next start can label the tiles before the scan is done
                info?.optString("device_alias")?.takeIf { it.isNotEmpty() }?.let { edit.putString("name_$ip", it) }
                info?.optString("mac")?.takeIf { it.isNotEmpty() }?.let { edit.putString("mac_$ip", it) }
                info?.optString("device_model")?.takeIf { it.isNotEmpty() }?.let { edit.putString("model_$ip", it) }
            }
            edit.apply()
            main.post {
                scanning = false
                if (found.map { it.first } == roster.map { it.first }) found.forEach { (ip, ctl, info) ->
                    // same cameras as already playing: keep the pictures, just take the fresh names/controls
                    roster = found
                    val cam = cams.firstOrNull { it.ip == ip } ?: return@forEach // on another dashboard page
                    cam.control = ctl
                    info?.optString("device_alias")?.takeIf { it.isNotEmpty() }?.let { cam.name = it; if (cam !== full) cam.label.text = tagOf(it) }
                    info?.optString("mac")?.takeIf { it.isNotEmpty() }?.let { cam.mac = it }
                    if (cam.battery) batteryOf(info)?.let { cam.battAt = SystemClock.uptimeMillis(); showBattery(cam, it) } // the scan just read it
                } else { releaseAll(); showGrid(found) }
                liveCheck()
            }
        }
    }

    /** Hide the start-up spinner once the scan is done and every camera shows a picture (or gave up) — never before 2.5 s. */
    private fun liveCheck() {
        if (!startup || scanning || !cams.all { it.live }) return
        startup = false
        val empty = cams.isEmpty()
        main.postDelayed({
            // only replace our own card: meanwhile the boss may have opened recordings ("Loading recordings…")
            if (findViewById<TextView>(R.id.status).text.toString() == SEARCHING) status(if (empty) "No cameras found. Press MENU to search again." else null)
        }, maxOf(0L, 2_500L - (SystemClock.uptimeMillis() - startupAt)))
    }

    // Dashboards: every camera is in the roster; the grid shows one page of 4 (only that page streams — weak box).
    private var roster = listOf<Triple<String, TapoControl, org.json.JSONObject?>>()
    private var page = 0
    private fun pages() = maxOf(1, (roster.size + 3) / 4)

    private fun showGrid(found: List<Triple<String, TapoControl, org.json.JSONObject?>>) {
        roster = found
        page = page.coerceIn(0, pages() - 1)
        showPage()
    }

    /** Next / previous dashboard (wraps around). */
    private fun flip(by: Int) {
        cams.forEach { it.player?.release(); it.player = null }
        cams.clear()
        listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).forEach {
            // clear the old page's last frame, which keep_content_on_player_reset would otherwise leave up
            val v = findViewById<FrameLayout>(it).getChildAt(0) as PlayerView
            v.player = null; v.setKeepContentOnPlayerReset(false); v.setKeepContentOnPlayerReset(true)
        }
        page = (page + by + pages()) % pages()
        showPage()
    }

    private fun pageLabel() {
        findViewById<TextView>(R.id.pagePill).apply {
            text = "◀    Dashboard ${page + 1} / ${pages()}    ▶"
            visibility = if (pages() > 1 && full == null) View.VISIBLE else View.GONE
        }
    }

    private fun showPage() {
        val tiles = listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).map { findViewById<FrameLayout>(it) }
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        val shown = roster.drop(page * 4).take(4)
        shown.forEachIndexed { i, (ip, ctl, info) ->
            val t = tiles[i]
            val cam = Cam(ip, t, t.getChildAt(0) as PlayerView, t.getChildAt(1) as TextView, t.getChildAt(2) as TextView, t.getChildAt(3) as TextView, t.getChildAt(4) as TextView)
            showDown(cam, false) // the tile views stay, the Cam is new: no graphic left over from another camera
            cam.control = ctl
            cam.name = info?.optString("device_alias")?.takeIf { it.isNotEmpty() } ?: prefs.getString("name_$ip", null) ?: ip
            cam.mac = info?.optString("mac")?.takeIf { it.isNotEmpty() } ?: prefs.getString("mac_$ip", "")!!
            cam.battery = (info?.optString("device_model")?.takeIf { it.isNotEmpty() } ?: prefs.getString("model_$ip", "")) in BATTERY_MODELS
            cam.batt.visibility = View.GONE // the tile may have shown another camera's battery
            if (cam.battery) batteryOf(info)?.let { cam.battAt = SystemClock.uptimeMillis(); showBattery(cam, it) } // the scan just read it
            cams += cam
            t.foreground = frameOf(cam) // a new page: no yellow left over from the old one
            t.isFocusable = true
            t.setOnClickListener { if (full == null) openFull(cam) }
            gridPlay(cam)
        }
        tiles.drop(shown.size).forEach { it.isFocusable = false; it.getChildAt(1).visibility = View.GONE; it.getChildAt(2).visibility = View.GONE; it.getChildAt(3).visibility = View.GONE; it.getChildAt(4).visibility = View.GONE; it.foreground = getDrawable(R.drawable.focus) }
        tiles[0].requestFocus()
        pageLabel()
    }

    /** Small live picture in the grid — except a battery cam without an event: it stays asleep, just its tag on black. */
    private fun gridPlay(cam: Cam) {
        if (!cam.battery || cam.ip in marked) return play(cam, hd = false)
        if (cam.lastFrame > 0) { cam.seenAt = SystemClock.uptimeMillis(); cam.lastFrame = 0L } // it just streamed = we can see it
        cam.player?.release(); cam.player = null
        unstall(cam) // asleep: nothing to watch
        // drop its last frame (keep_content_on_player_reset would leave an old picture that looks live)
        cam.view.player = null; cam.view.setKeepContentOnPlayerReset(false); cam.view.setKeepContentOnPlayerReset(true)
        cam.label.text = tagOf(cam.name); cam.label.visibility = View.VISIBLE
        cam.live = true; liveCheck()
        showAsleep(cam)
    }

    /** The asleep battery cam's info graphic — ONLY while the app can see the camera (boss 2026-12-03: "so I know when the app
     *  can't see C3"). shortcut: says "solar" for every BATTERY_MODELS camera (the boss's C3 = C660). */
    private fun showAsleep(cam: Cam) {
        val seen = cam.seenAt != 0L && SystemClock.uptimeMillis() - cam.seenAt < SEEN_FOR_MS
        cam.asleep.text = "${cam.name} is solar powered and will wake when an event is detected.\nPress OK to open the camera feed manually."
        cam.asleep.visibility = if (cam.battery && cam.player == null && cam !== full && seen) View.VISIBLE else View.GONE
        if (cam.battery && cam.player == null && cam !== full) showDown(cam, cam.checked && !seen) // asleep and not answering
    }

    /** The battery pill sits just left of the tag (boss 2026-12-03: "langsaan die etiket"); no tag (full screen) = top-right. */
    private fun placeBattery(cam: Cam) {
        val d = resources.displayMetrics.density
        val lp = cam.batt.layoutParams as FrameLayout.LayoutParams
        if (cam.label.visibility == View.VISIBLE && cam.label.width == 0) { cam.label.post { placeBattery(cam) }; return } // not measured yet
        val end = if (cam.label.visibility == View.VISIBLE) cam.label.width + (16 * d).toInt() else (10 * d).toInt() // tag margin 10dp + 6dp gap
        // rightMargin, not marginEnd: the style's layout_margin wins over marginEnd (seen on the box). The app is left-to-right.
        if (lp.rightMargin != end) { lp.rightMargin = end; cam.batt.layoutParams = lp }
    }

    // Cameras that gave a picture or answered since the app started: "disconnected" when lost, else "not found".
    private val everOk = mutableSetOf<String>()

    /** The app can't reach this camera (boss 2026-12-03): crossed-out camera + "CAMERA 2 disconnected / not found" over a dimmed
     *  old picture, in the grid and full screen. Replaces the "no picture, retrying…" label; the tag stays in the grid. */
    private fun showDown(cam: Cam, on: Boolean) {
        if (on) {
            val title = "${cam.name} ${if (cam.ip in everOk) "disconnected" else "not found"}"
            cam.down.text = android.text.SpannableString("$title\nRetrying… check its power and Wi-Fi.").apply {
                setSpan(android.text.style.RelativeSizeSpan(0.77f), title.length + 1, length, 0) // 20sp under the 26sp title
                setSpan(android.text.style.ForegroundColorSpan(0xFFBDC1C6.toInt()), title.length + 1, length, 0)
            }
            cam.label.text = tagOf(cam.name)
            cam.label.visibility = if (cam === full) View.GONE else View.VISIBLE
        }
        cam.down.visibility = if (on) View.VISIBLE else View.GONE
        if (cam.clip == null) cam.view.alpha = if (on) 0.2f else 1f // veil: an old picture must not look live
    }

    // Every SEEN_CHECK_MS: does each asleep battery cam still answer? (a tiny port-8800 knock, no login, no stream)
    private val seenCheck = object : Runnable {
        override fun run() {
            val asleep = cams.filter { it.battery && it.player == null }
            if (asleep.isNotEmpty()) Thread {
                val ok = asleep.filter { Scanner.isTapo(it.ip) }
                main.post {
                    val now = SystemClock.uptimeMillis()
                    asleep.forEach { c ->
                        val was = c.asleep.visibility == View.VISIBLE
                        c.checked = true
                        if (c in ok) { c.seenAt = now; everOk += c.ip }
                        showAsleep(c)
                        if (was != (c.asleep.visibility == View.VISIBLE)) android.util.Log.i("events", "${c.name} ${if (was) "NOT seen" else "seen"} (asleep)")
                    }
                }
            }.start()
            // battery cams, asleep or live: their charge on the tile (boss 2026-12-03), read every 5 min (one login, no stream)
            val now = SystemClock.uptimeMillis()
            // not while the start-up scan logs in to the same camera (seen: the two logins clash, "No value for start_seq" / -40210)
            val due = if (scanning) emptyList() else cams.filter { it.battery && it.control != null && (it.battAt == 0L || now - it.battAt > BATTERY_EVERY_MS) }
            due.forEach { it.battAt = now }
            if (due.isNotEmpty()) Thread {
                val read = due.map { c -> c to batteryOf(runCatching { c.control?.basicInfo() }.onFailure { e -> android.util.Log.w("events", "${c.name} battery read: $e") }.getOrNull()) }
                main.post {
                    read.forEach { (c, b) ->
                        if (b != null) showBattery(c, b)
                        else { c.battAt = SystemClock.uptimeMillis() - BATTERY_EVERY_MS + 60_000; android.util.Log.i("events", "${c.name} battery: no answer, again in 1 min") }
                    }
                }
            }.start()
            main.postDelayed(this, SEEN_CHECK_MS)
        }
    }

    /** "96%" pill top-right, left of the tag; GREEN with a bolt while charging, amber when low. Grid and full screen. */
    private fun showBattery(cam: Cam, b: Battery) {
        cam.batt.text = "${b.percent}%"
        // boss 2026-12-03: charging = green + bolt; amber = low (red = events, yellow = stall)
        cam.batt.setTextColor(when { b.charging -> 0xFF66BB6A.toInt(); b.low -> 0xFFFFB300.toInt(); else -> 0xFFFFFFFF.toInt() })
        cam.batt.setCompoundDrawablesRelativeWithIntrinsicBounds(if (b.charging) R.drawable.ic_tile_battery_charging else R.drawable.ic_tile_battery, 0, 0, 0)
        cam.batt.visibility = View.VISIBLE
        placeBattery(cam)
        android.util.Log.i("events", "${cam.name} battery ${b.percent}%${if (b.charging) " charging" else ""}${if (b.low) " LOW" else ""}")
    }

    private fun play(cam: Cam, hd: Boolean, clip: Clip? = null) {
        val c = creds ?: return
        val old = cam.player // released only after the new player owns the view, so the last frame stays up
        // a recording to the box only follows the HD live picture (a reconnect keeps it going)
        if (rec?.ip == cam.ip && (clip != null || !hd)) stopRec()
        if (clip != null) hideDock()
        if (cam === full && clip != cam.clip) zoomTo(cam, 1f) // live <-> recording starts unzoomed; a reconnect keeps the zoom
        cam.clip = clip
        cam.label.text = tagOf(cam.name)
        cam.asleep.visibility = View.GONE // playing: no "asleep" graphic
        // short tag in the grid (boss 2026-11-28: "c1"/"c2"/"c3"); full screen stays clean; errors reuse the label
        cam.label.visibility = if (hd) View.GONE else View.VISIBLE
        placeBattery(cam) // full screen has no tag
        // A recording: hidden + paused behind the spinner card until its first frame (and at least 2.5 s),
        // then picture, bar and playback start together (showClipBar).
        cam.view.alpha = if (clip != null) 0f else if (cam.down.visibility == View.VISIBLE) 0.2f else 1f // a retry keeps the veil
        if (hd) {
            findViewById<View>(R.id.clipBar).visibility = View.GONE
            if (clip != null) status("Loading recording…", busy = true) else status(null)
        }
        clipLoadStart = SystemClock.uptimeMillis()
        // Live: small buffers = close to live. Recording: room for the whole clip (up to 3 min), so a long pause
        // doesn't leave the hub waiting on an idle connection.
        val load = if (clip != null) DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 180_000, 1_000, 2_000).build()
        else DefaultLoadControl.Builder().setBufferDurationsMs(500, 2000, 250, 250).build()
        val p = ExoPlayer.Builder(this).setLoadControl(load).build()
        // Sound only in full screen (live + recordings); the grid stays silent and lighter on the CPU.
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !hd).build()
        val source = ProgressiveMediaSource.Factory({ TapoDataSource(c) }, ExtractorsFactory { arrayOf(TapoTs.extractor()) })
            .createMediaSource(MediaItem.fromUri(
                if (clip != null) TapoDataSource.clipUri(hub!!.first, clip) else Uri.parse("tapo://${cam.ip}/${if (hd) "hd" else "vga"}")))
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) { if (clip != null && cam.player === p) clipLabel(cam) }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (clip != null && cam.player === p) clipLabel(cam) }
            override fun onRenderedFirstFrame() {
                if (cam.player !== p) return
                if (clip != null) showClipBar(cam, p) else { cam.live = true; liveCheck(); everOk += cam.ip; showDown(cam, false) }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (clip != null) {
                    if (cam.player !== p) return
                    showClipBar(cam, p)
                    findViewById<TextView>(R.id.clipTitle).text = "⚠  Recording failed: ${error.cause?.message ?: error.message}"
                    return
                }
                if (cam.player === p) unstall(cam) // the error label + its own retry take over from the yellow frame
                cam.live = true // gave up for now: don't keep the start-up spinner waiting on this camera
                liveCheck()
                // A refused password counts toward the camera's lockout: wait long before trying again.
                val refused = error.cause?.message?.contains("password refused") == true
                if (refused) {
                    cam.label.text = "${cam.name} — password refused (is Third-Party Compatibility on?)"
                    cam.label.visibility = View.VISIBLE
                } else showDown(cam, true) // the stream failed (ExoPlayer gave up) — the TV retries only every 30 s
                main.postDelayed({ if (cam.player === p) { if (cam === full) play(cam, hd = true) else gridPlay(cam) } }, if (refused) 600_000L else 30_000L)
            }
        })
        // every live frame about to be shown (playback thread): the stall watchdog compares against it
        if (clip == null) p.setVideoFrameMetadataListener { _, _, _, _ ->
            if (cam.player !== p) return@setVideoFrameMetadataListener
            val now = SystemClock.uptimeMillis()
            // measuring (boss 2026-11-30 "meet eers"): every pause > 300 ms between two frames, to pick a "picture jerks" limit
            if (cam.lastFrame > 0 && now - cam.lastFrame > 300) android.util.Log.d("gap", "${tagOf(cam.name)} ${if (cam === full) "full" else "grid"} ${now - cam.lastFrame}")
            // the picture stood still > 1 s and moves again = it jerked: short yellow flash, no reconnect (boss 2026-11-30;
            // measured: a healthy stream never pauses > 0.5 s after its first 6 s)
            if (cam.lastFrame > 0 && now - cam.lastFrame > 1_000 && now - cam.firstFrame > 6_000) main.post { jerk(cam, p) }
            if (cam.lastFrame == 0L) cam.firstFrame = now
            cam.lastFrame = now
        }
        p.addAnalyticsListener(androidx.media3.exoplayer.util.EventLogger("cam-${cam.ip}"))
        p.setMediaSource(source)
        p.playWhenReady = clip == null // a recording starts paused; showClipBar() presses play
        p.prepare()
        cam.view.player = p
        cam.player = p
        // only now: until cam.player = p the old player's frames still counted (seen: a needless 2nd reconnect)
        cam.lastFrame = 0L // the watchdog waits for this player's first frame
        old?.release()
        if (clip != null) clipLabel(cam)
    }

    /** Reveal a loaded recording: after the spinner had at least 2.5 s, show picture + bar and start playing. */
    private fun showClipBar(cam: Cam, p: ExoPlayer) {
        val wait = maxOf(0L, 2_500L - (SystemClock.uptimeMillis() - clipLoadStart))
        main.postDelayed({
            if (cam.player !== p) return@postDelayed // Back was pressed meanwhile
            status(null)
            cam.view.alpha = 1f
            p.play()
            clipLabel(cam)
            pokeClipBar()
        }, wait)
    }

    /** Recording bar text while a recording plays: state, speed and the keys. */
    private fun clipLabel(cam: Cam) {
        val p = cam.player ?: return
        val clip = cam.clip ?: return
        val state = when {
            p.playbackState == Player.STATE_ENDED -> "■  Ended"
            !p.playWhenReady -> "⏸  Paused"
            else -> "▶  Playing"
        }
        val speed = when (p.playbackParameters.speed) { 0.5f -> "   ·   ½× slow-mo"; 0.25f -> "   ·   ¼× slow-mo"; else -> "" }
        findViewById<TextView>(R.id.clipTitle).text = "$state   ·   ${cam.name}   ·   ${clipTime.format(Date(clip.start * 1000))}$speed"
        findViewById<TextView>(R.id.clipHints).text = hints(
            "OK" to if (p.playbackState == Player.STATE_ENDED) "replay" else "play / pause",
            "◀" to "slower", "▶" to "normal speed", "▲" to "recordings", "▼" to "zoom", "BACK" to "live")
        clipProgress(cam)
    }

    /** The line under the recording bar's title: how far the clip has played, and "0:07 / 0:23". */
    private fun clipProgress(cam: Cam) {
        val p = cam.player ?: return
        val clip = cam.clip ?: return
        val len = maxOf(1L, (clip.end - clip.start) * 1000) // the hub's length: the player only learns it once fully downloaded
        val pos = p.currentPosition.coerceIn(0, len)
        findViewById<android.widget.ProgressBar>(R.id.clipProgress).progress = (pos * 1000 / len).toInt()
        findViewById<TextView>(R.id.clipTime).text = "%d:%02d / %d:%02d".format(pos / 60_000, pos / 1000 % 60, len / 60_000, len / 1000 % 60)
    }

    private val clipTick = object : Runnable { // twice a second while the recording bar is up; stops by itself
        override fun run() {
            val cam = full ?: return
            if (cam.clip == null || findViewById<View>(R.id.clipBar).visibility != View.VISIBLE) return
            clipProgress(cam)
            main.postDelayed(this, 500)
        }
    }

    // The recording bar hides 3 s after the last key (boss); any key shows it again — ▲ on a hidden bar only shows it.
    private val clipBar by lazy { findViewById<View>(R.id.clipBar) }
    private val hideClipBar = Runnable {
        if (full?.player?.playerError != null) return@Runnable // keep "Recording failed" on screen
        clipBar.animate().alpha(0f).setDuration(300).withEndAction { clipBar.visibility = View.GONE; clipBar.alpha = 1f }.start()
    }

    private fun pokeClipBar() {
        clipBar.animate().cancel()
        clipBar.alpha = 1f
        clipBar.visibility = View.VISIBLE
        main.removeCallbacks(clipTick)
        main.post(clipTick)
        main.removeCallbacks(hideClipBar)
        main.postDelayed(hideClipBar, 3_000)
    }

    /** Keys while a recording plays. True = handled. */
    private fun clipKey(cam: Cam, code: Int): Boolean {
        val p = cam.player ?: return false
        val hidden = clipBar.visibility != View.VISIBLE
        pokeClipBar()
        if (hidden && code == KeyEvent.KEYCODE_DPAD_UP) return true // first ▲ just brings the bar back
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ->
                if (p.playbackState == Player.STATE_ENDED) { p.seekTo(0); p.play() } else p.playWhenReady = !p.playWhenReady
            KeyEvent.KEYCODE_DPAD_LEFT -> p.setPlaybackSpeed(if (p.playbackParameters.speed > 0.5f) 0.5f else 0.25f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> p.setPlaybackSpeed(1f)
            KeyEvent.KEYCODE_DPAD_UP -> panel.open(hub, cam.name, cam.mac)
            KeyEvent.KEYCODE_DPAD_DOWN -> { clipBar.visibility = View.GONE; zoomTo(cam, 2f); return true } // a clean picture to zoom in on
            else -> return false
        }
        clipLabel(cam)
        return true
    }

    private fun openFull(cam: Cam) {
        full = cam
        cams.filter { it !== cam }.forEach { it.player?.release(); it.player = null; unstall(it) }
        listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).map { findViewById<View>(it) }
            .forEach { it.visibility = if (it === cam.tile) View.VISIBLE else View.GONE }
        findViewById<View>(if (cam.tile.parent === findViewById<View>(R.id.row0)) R.id.row1 else R.id.row0).visibility = View.GONE
        cam.tile.foreground = frameOf(cam) // no blue focus frame in full screen (red / yellow still show)
        pageLabel()
        play(cam, hd = true)
    }

    private fun closeFull() {
        val cam = full ?: return
        panel.hideNow()
        pos.hideNow()
        gal.hideNow()
        more.hideNow()
        hideDock()
        zoomTo(cam, 1f)
        stopRec()
        findViewById<View>(R.id.clipBar).visibility = View.GONE
        full = null
        pageLabel()
        cam.tile.foreground = frameOf(cam)
        wakeFrame()
        listOf(R.id.row0, R.id.row1, R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).forEach { findViewById<View>(it).visibility = View.VISIBLE }
        cams.forEach { gridPlay(it) }
        cam.tile.requestFocus()
    }

    // The blue frame on the grid fades out after 5 s without a key press; any key brings it straight back.
    private var frameAnim: android.animation.ValueAnimator? = null
    private fun frame(alpha: Int) = listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).forEach { id ->
        if (cams.any { it.tile.id == id && (it.ip in marked || it.stalled) }) return@forEach // red / yellow frames never fade
        findViewById<View>(id).apply { foreground?.mutate()?.alpha = alpha; invalidate() }
    }
    private val fadeFrame = Runnable {
        frameAnim = android.animation.ValueAnimator.ofInt(255, 0).setDuration(800).apply {
            addUpdateListener { frame(it.animatedValue as Int) }
            start()
        }
    }
    private fun wakeFrame() {
        frameAnim?.cancel()
        frame(255)
        main.removeCallbacks(fadeFrame)
        main.postDelayed(fadeFrame, 5_000)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) wakeFrame()
        if (e.action == KeyEvent.ACTION_DOWN && eventIp != null) endEventMode() // the boss took over: stay until Back
        val cam = full
        val ok = e.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || e.keyCode == KeyEvent.KEYCODE_ENTER
        // OK in full-screen live: a short press opens the recordings, holding it opens the dock
        if (ok && (okHeld || longOk)) {
            if (e.action == KeyEvent.ACTION_UP) {
                if (okHeld && cam != null) {
                    if (zoom > 1f) zoomStep(cam) // zoomed: a short OK zooms further, a hold still opens the dock
                    else firstTap { if (full === cam && cam.clip == null) panel.open(hub, cam.name, cam.mac) }
                }
                okHeld = false; longOk = false
            } else if (okHeld && e.repeatCount > 0) { okHeld = false; longOk = true; if (cam != null) showDock() }
            return true
        }
        if (cam != null && pos.isOpen) { // before the DOWN-only filter: a hold needs the OK release too
            if (pos.key(e)) { if (!pos.isOpen) cam.tile.requestFocus(); return true }
            return super.dispatchKeyEvent(e) // the list and the name box handle the arrows and OK
        }
        if (cam != null && more.isOpen) { // same: hold OK = star needs the release
            if (more.key(e)) { if (!more.isOpen && dock.visibility != View.VISIBLE) cam.tile.requestFocus(); return true }
            return super.dispatchKeyEvent(e)
        }
        if (cam != null && panel.isOpen && panel.key(e)) return true // hold OK = save needs the release too
        if (cam != null && gal.isOpen) { // same: hold OK = delete needs the release
            if (gal.key(e)) { if (!gal.isOpen) cam.tile.requestFocus(); return true }
            return super.dispatchKeyEvent(e)
        }
        if (e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        if (e.keyCode == KeyEvent.KEYCODE_MENU) { askPassword(); return true }
        if (dock.visibility == View.VISIBLE) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { hideDock(); return true }
            return super.dispatchKeyEvent(e) // Left/Right between the buttons, OK clicks
        }
        if (cam != null && panel.isOpen) {
            if (e.keyCode == KeyEvent.KEYCODE_BACK) { panel.close(); cam.tile.requestFocus(); return true }
            return super.dispatchKeyEvent(e) // the date and the list handle the arrows and OK
        }
        if (cam != null && zoom > 1f) { // zoomed (live or recording): arrows move the picture, not the camera
            when (e.keyCode) {
                KeyEvent.KEYCODE_BACK -> zoomTo(cam, 1f)
                KeyEvent.KEYCODE_DPAD_LEFT -> pan(cam, -1, 0)
                KeyEvent.KEYCODE_DPAD_RIGHT -> pan(cam, 1, 0)
                KeyEvent.KEYCODE_DPAD_UP -> pan(cam, 0, -1)
                KeyEvent.KEYCODE_DPAD_DOWN -> pan(cam, 0, 1)
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> if (cam.clip != null) zoomStep(cam) else okHeld = true
                else -> if (cam.clip != null) clipKey(cam, e.keyCode) else return super.dispatchKeyEvent(e) // Play/Pause still works
            }
            return true
        }
        if (cam != null) when (e.keyCode) {
            // Back: recording -> live, live -> grid
            KeyEvent.KEYCODE_BACK -> { if (cam.clip != null) play(cam, hd = true) else closeFull(); return true }
            else -> if (cam.clip != null) { clipKey(cam, e.keyCode); return true } // no PTZ while a recording plays
        }
        if (cam != null && ok) {
            if (secondTap()) playNewest(cam) else okHeld = true // decided on release or on the first key repeat (above)
            return true
        }
        if (cam == null && ok) cams.firstOrNull { it.tile === currentFocus }?.let { c ->
            longOk = true // we decide here, not the tile's click: swallow the rest of this press
            if (secondTap()) { openFull(c); playNewest(c) } else firstTap { if (full == null && c in cams) openFull(c) }
            return true
        }
        if (cam == null && pages() > 1) {
            // grid: ▶ past the right column = next dashboard, ◀ past the left column = previous; CH+/CH- too
            val i = listOf(R.id.tile0, R.id.tile1, R.id.tile2, R.id.tile3).indexOf(currentFocus?.id)
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (i >= 0 && (i % 2 == 1 || i + 1 >= cams.size)) { flip(1); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (i >= 0 && i % 2 == 0) { flip(-1); return true }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_DOWN -> { flip(1); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_UP -> { flip(-1); return true }
            }
        }
        if (cam != null && cam.clip == null) {
            // shortcut: step size 10 and up = +y are guesses, calibrate on the real C530WS
            val step = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -10 to 0
                KeyEvent.KEYCODE_DPAD_RIGHT -> 10 to 0
                KeyEvent.KEYCODE_DPAD_UP -> 0 to 10
                KeyEvent.KEYCODE_DPAD_DOWN -> 0 to -10
                else -> null
            }
            if (step != null) {
                bg.execute {
                    val err = runCatching { cam.control?.move(step.first, step.second) }.exceptionOrNull()
                    if (err != null) main.post { cam.label.text = "${cam.name} — PTZ: ${err.message}"; cam.label.visibility = View.VISIBLE }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    // Double OK (grid or full-screen live) = play that camera's newest recording. So a single OK waits 400 ms first.
    private var tapWait: Runnable? = null
    private fun firstTap(once: () -> Unit) { tapWait = Runnable { tapWait = null; once() }.also { main.postDelayed(it, 400) } }
    private fun secondTap(): Boolean {
        val t = tapWait ?: return false
        main.removeCallbacks(t); tapWait = null; longOk = true // swallow the rest of the second press
        return true
    }

    private fun playNewest(cam: Cam) {
        status("Loading recording…", busy = true)
        panel.playNewest(hub, cam.name, cam.mac) { msg -> note("⚠  $msg") }
    }

    private fun status(msg: String?, busy: Boolean = false, icon: Int = 0) {
        val box = findViewById<View>(R.id.statusBox)
        val off = 120 * resources.displayMetrics.density // slide distance, from the bottom-right corner
        if (msg == null) {
            if (box.visibility == View.VISIBLE) box.animate().translationX(off).translationY(off).alpha(0f).setDuration(250)
                .withEndAction { box.visibility = View.GONE }.start()
            return
        }
        findViewById<TextView>(R.id.status).apply {
            text = msg
            val px = (34 * resources.displayMetrics.density).toInt() // the 24dp icons, sized to the 26sp text
            setCompoundDrawablesRelative(if (icon != 0) getDrawable(icon)!!.apply { setBounds(0, 0, px, px) } else null, null, null, null)
            compoundDrawablePadding = px / 2
        }
        findViewById<View>(R.id.statusSpin).visibility = if (busy) View.VISIBLE else View.GONE
        if (box.visibility != View.VISIBLE) {
            box.translationX = off; box.translationY = off; box.alpha = 0f
            box.visibility = View.VISIBLE
        }
        box.animate().translationX(0f).translationY(0f).alpha(1f).setDuration(350)
            .setInterpolator(android.view.animation.DecelerateInterpolator()).withEndAction(null).start()
    }

    /** A short message in the status card (no spinner) that goes away by itself after 2.5 s (or [ms]). */
    private fun note(msg: String, icon: Int = 0, ms: Long = 2_500) {
        status(msg, icon = icon)
        main.postDelayed({ if (findViewById<TextView>(R.id.status).text.toString() == msg) status(null) }, ms)
    }

    // ---------- dock: screenshot + record (long-press OK in full-screen live) ----------
    private val dock by lazy { findViewById<View>(R.id.dock) }

    private fun showDock(focus: Int = 0) {
        findViewById<TextView>(R.id.dockRec).text = if (rec == null) "Record" else "Stop"
        dockAsk(false)
        dockFavs()
        dock.visibility = View.VISIBLE
        findViewById<View>(if (focus != 0) focus else dockButtons.map { it.second }.firstOrNull { findViewById<View>(it).visibility == View.VISIBLE } ?: R.id.dockMore).requestFocus()
        val cam = full ?: return
        micLabel(null) // asked fresh each time: the Tapo app may have changed it
        findViewById<TextView>(R.id.dockQuality).text = "Quality"
        bg.execute {
            val m = runCatching { cam.control?.micMuted() }.getOrNull()
            val r = runCatching { cam.control?.resolutions()?.first }.getOrNull()
            main.post { if (full === cam) { micLabel(m); if (r != null) findViewById<TextView>(R.id.dockQuality).text = "Quality ${resLabel(r)}" } }
        }
    }

    private var micMuted: Boolean? = null // the full-screen camera's microphone; null = not known (yet)

    private fun micLabel(muted: Boolean?) {
        micMuted = muted
        findViewById<TextView>(R.id.dockMic).apply {
            text = when (muted) { true -> "Mic off"; false -> "Mic on"; null -> "Mic …" }
            setCompoundDrawablesRelativeWithIntrinsicBounds(if (muted == true) R.drawable.ic_dock_mic_off else R.drawable.ic_dock_mic, 0, 0, 0)
        }
    }

    /** Turns the CAMERA's microphone off/on (camera setting: recordings on the hub go silent too). */
    private fun toggleMic(cam: Cam) {
        val muted = micMuted ?: run { note("⚠  Can't reach the camera's microphone"); return }
        bg.execute {
            val err = runCatching { (cam.control ?: throw IOException("no connection")).setMicMuted(!muted) }.exceptionOrNull()
            main.post {
                if (err == null) micMuted = !muted
                note(err?.let { "⚠  Microphone: ${it.message}" } ?: if (!muted) "Camera microphone OFF" else "Camera microphone ON")
            }
        }
    }

    // ---------- Quality (boss 2026-12-03, resolution only): the CAMERA's own HD resolution ----------
    // List = what this camera can do (getVideoCapability), ✓ on the one it uses now. Changing it changes the camera itself
    // (the Tapo app and the hub's recordings too); the full-screen stream is then opened again.
    private fun quality(cam: Cam) {
        val ctl = cam.control ?: run { note("⚠  No connection to ${cam.name}"); return }
        val tag = tagOf(cam.name)
        status("Loading $tag quality…", busy = true)
        val t0 = SystemClock.uptimeMillis()
        bg.execute {
            val r = runCatching { ctl.resolutions() }
            main.postDelayed({ // the spinner card stays at least 2.5 s
                status(null)
                if (full !== cam) return@postDelayed
                r.onFailure { note("⚠  Quality: ${it.message}") }.onSuccess { (now, can) ->
                    more.choose("$tag · quality", can.map { (if (it == now) "✓   " else "      ") + resLabel(it) }, can.indexOf(now)) { i ->
                        if (can[i] != now) setQuality(cam, ctl, can[i]) else note("$tag is already ${resLabel(now)}")
                    }
                }
            }, maxOf(0L, 2_500L - (SystemClock.uptimeMillis() - t0)))
        }
    }

    private fun setQuality(cam: Cam, ctl: TapoControl, res: String) {
        val tag = tagOf(cam.name)
        status("Setting $tag to ${resLabel(res)}…", busy = true)
        val t0 = SystemClock.uptimeMillis()
        bg.execute {
            val err = runCatching { ctl.setResolution(res) }.exceptionOrNull()
            android.util.Log.d("events", "quality $tag ${resLabel(res)}: ${err?.message ?: "ok"}")
            main.postDelayed({
                note(err?.let { "⚠  Quality $tag: ${it.message}" } ?: "✓  $tag is now ${resLabel(res)}")
                if (err == null && full === cam && cam.clip == null) play(cam, hd = true) // the new size from the next key frame
            }, maxOf(0L, 2_500L - (SystemClock.uptimeMillis() - t0)))
        }
    }

    // ---------- neighbour cameras (dock "Neighbours") ----------
    // prefs near_<ip> = the cameras next to it, kept both ways. An event on one shows the group side by side in the grid.
    private fun neighbours(ip: String): Set<String> = getSharedPreferences("tapo", MODE_PRIVATE).getStringSet("near_$ip", emptySet())!!

    private fun pickNeighbours(cam: Cam) {
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        val others = roster.map { it.first }.filter { it != cam.ip }
        if (others.isEmpty()) { note("⚠  No other cameras"); return }
        val near = neighbours(cam.ip)
        val checked = others.map { it in near }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Cameras next to ${cam.name}")
            .setMultiChoiceItems(others.map { prefs.getString("name_$it", null) ?: it }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("OK") { _, _ ->
                val edit = prefs.edit()
                val mine = HashSet<String>()
                others.forEachIndexed { i, ip ->
                    val theirs = HashSet(neighbours(ip)) // never change the set prefs handed out
                    if (checked[i]) { mine += ip; theirs += cam.ip } else theirs -= cam.ip
                    edit.putStringSet("near_$ip", theirs)
                    sync?.changed("near_$ip", theirs.joinToString(","))
                }
                edit.putStringSet("near_${cam.ip}", mine).apply()
                sync?.changed("near_${cam.ip}", mine.joinToString(","))
                note(if (mine.isEmpty()) "No neighbours" else "✓  Neighbours saved")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // cameras with a fresh event while neighbours are shown side by side: their tile frame turns red (boss 2026-11-19)
    private val marked = HashSet<String>()
    private fun mark(ip: String?) {
        val was = marked.toSet()
        if (ip == null) marked.clear() else marked += ip
        // a battery cam in the grid wakes for its event and goes back to sleep when the event is over
        cams.filter { it.battery && it !== full && (it.ip in was) != (it.ip in marked) }.forEach { gridPlay(it) }
        cams.forEach { it.tile.foreground = frameOf(it) }
        if (ip == null) wakeFrame() // the blue frames are back: let them fade again
    }

    /** A tile's frame: red = event (wins), yellow = picture stuck, blue focus in the grid, none in full screen (boss 2026-11-21). */
    private fun frameOf(c: Cam) = when {
        c.ip in marked -> getDrawable(R.drawable.event_frame)
        c.stalled -> getDrawable(R.drawable.stall_frame)
        c === full -> null
        else -> getDrawable(R.drawable.focus)
    }

    private fun unstall(c: Cam) {
        if (!c.stalled) return
        c.stalled = false
        c.tile.foreground = frameOf(c)
    }

    // ---------- stall warning (boss 2026-11-30) ----------
    // No new live frame for 3 s → flashing YELLOW frame (grid and full screen) + the stream is opened again.
    // The 3rd time within a minute → the status card says so. A sleeping battery cam has no player, so it never counts.
    // shortcut: only watches after a player's first frame; a stream that never starts is left to onPlayerError's retry.
    private var blink = false
    private val watchdog = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            blink = !blink
            cams.toList().forEach { cam ->
                val p = cam.player
                // 3 s (boss 2026-11-30: 5 s was too long)
                if (p != null && cam.clip == null && p.playerError == null && cam.lastFrame > 0 && now - cam.lastFrame > 3_000) stall(cam, now)
                // back: frames flow again — the yellow stays at least 3 s, a quick reconnect would hide it (seen: 0.6 s)
                if (cam.stalled && cam.lastFrame > 0 && now - cam.lastFrame < 1_000 && now - cam.stalledAt > 3_000) unstall(cam)
                if (cam.stalled && cam.ip !in marked) cam.tile.foreground?.mutate()?.alpha = if (blink) 255 else 0
                if (p != null && cam.clip == null && p.playerError == null && cam.lastFrame > 0) catchUp(cam, p)
            }
            main.postDelayed(this, 500)
        }
    }

    // Catch-up (boss 2026-12-03: "the grid falls 1–4 s behind my phone", worst on 2.4 GHz Wi-Fi): after every hiccup the player
    // went on from where it was, so the delay only grew. Picture waiting in the buffer = how far behind live we are →
    // play 1.2x while more than 0.8 s waits, back to 1x under 0.4 s.
    private fun catchUp(cam: Cam, p: ExoPlayer) {
        val behind = p.bufferedPosition - p.currentPosition
        val fast = p.playbackParameters.speed > 1f
        if (!fast && behind > 800) p.setPlaybackSpeed(1.2f) else if (fast && behind < 400) p.setPlaybackSpeed(1f) else return
        android.util.Log.d("gap", "catch-up ${tagOf(cam.name)} ${if (fast) "off" else "on"}, $behind ms behind")
    }

    /** A jerk (pause 1–3 s, the picture moved on by itself): the same flashing yellow for 3 s, no reconnect, not counted. */
    private fun jerk(cam: Cam, p: ExoPlayer) {
        if (cam.player !== p || cam.stalled) return
        android.util.Log.d("events", "jerk ${cam.name}")
        cam.stalled = true
        cam.stalledAt = SystemClock.uptimeMillis()
        cam.tile.foreground = frameOf(cam)
    }

    private fun stall(cam: Cam, now: Long) {
        android.util.Log.d("events", "stall ${cam.name}: no new picture for ${now - cam.lastFrame} ms — reconnecting")
        cam.stalled = true
        cam.stalledAt = now
        cam.tile.foreground = frameOf(cam)
        while (cam.stalls.isNotEmpty() && now - cam.stalls.first() > 60_000) cam.stalls.removeFirst()
        cam.stalls.addLast(now)
        if (cam.stalls.size >= 3) {
            cam.stalls.clear()
            note("⚠  ${tagOf(cam.name)} keeps freezing — weak Wi-Fi? Try Reboot", ms = 8_000)
        }
        if (cam === full) play(cam, hd = true) else gridPlay(cam) // play() resets lastFrame: the next 5 s start at its first frame
    }

    /** Only the boss's favourite buttons show in the dock (More lists them all). */
    private fun dockFavs() {
        val f = more.favs()
        dockButtons.forEach { (k, id) -> findViewById<View>(id).visibility = if (k in f) View.VISIBLE else View.GONE }
    }

    // ---------- digital zoom (boss 2026-12-03): the cameras have no zoom lens, so we enlarge the picture ----------
    // Dock "Zoom" (live) or ▼ (recording) = 2×. Then OK = 3×, 4×, back to 1×; arrows move the picture; BACK = off.
    // A screenshot saves only the zoomed part (boss 2026-12-03; screenshot() crops — getBitmap itself ignores the view's scale).
    private var zoom = 1f

    private fun zoomTo(cam: Cam, z: Float) {
        val v = cam.view.videoSurfaceView ?: return
        val old = zoom
        zoom = z
        v.scaleX = z
        v.scaleY = z
        // keep the same spot in the middle while zooming further in
        v.translationX = panClamp(v.translationX * z / old, v.width)
        v.translationY = panClamp(v.translationY * z / old, v.height)
        if (z > 1f) note("Zoom ${z.toInt()}×   ·   ◀ ▲ ▼ ▶ move   ·   OK more   ·   BACK off")
    }

    private fun panClamp(t: Float, size: Int) = t.coerceIn(-(zoom - 1) * size / 2, (zoom - 1) * size / 2)

    /** [right] / [down] = -1, 0 or 1. Four presses go from the middle to the edge. */
    private fun pan(cam: Cam, right: Int, down: Int) {
        val v = cam.view.videoSurfaceView ?: return
        v.translationX = panClamp(v.translationX - right * (zoom - 1) * v.width / 8, v.width)
        v.translationY = panClamp(v.translationY - down * (zoom - 1) * v.height / 8, v.height)
    }

    private fun zoomStep(cam: Cam) = zoomTo(cam, if (zoom >= 4f) 1f else zoom + 1f)

    private fun hideDock() {
        if (dock.visibility != View.VISIBLE) return
        dock.visibility = View.GONE
        dockAsk(false)
        full?.tile?.requestFocus()
    }

    /** The dock's "Are you sure?" row (instead of its buttons) — in the dock, never a pop-up over the picture (boss 2026-11-30). */
    private fun dockAsk(on: Boolean) {
        findViewById<View>(R.id.dockRow).visibility = if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.dockAsk).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.dockHints).text = hints("◀ ▶" to "choose", "OK" to "do it", "BACK" to if (on) "cancel" else "close")
    }

    private fun askReboot(cam: Cam) {
        findViewById<TextView>(R.id.dockQ).text = "Reboot ${tagOf(cam.name)}?  The picture is gone for about a minute."
        dockAsk(true)
        findViewById<View>(R.id.dockNo).requestFocus() // Cancel first: a reboot can't be undone
    }

    /** Restarts the camera itself (TapoControl.reboot); the stream drops and the usual retry brings it back. */
    private fun reboot(cam: Cam) {
        val ctl = cam.control ?: run { note("⚠  No connection to ${cam.name}"); return }
        val tag = tagOf(cam.name)
        status("Rebooting $tag…", busy = true)
        val t0 = SystemClock.uptimeMillis()
        bg.execute {
            val err = runCatching { ctl.reboot() }.exceptionOrNull()
            android.util.Log.d("events", "reboot $tag: ${err?.message ?: "ok"}")
            main.postDelayed({ // the spinner card stays at least 2.5 s
                note(err?.let { "⚠  Reboot $tag: ${it.message}" } ?: "✓  $tag is restarting — back in about a minute", ms = 6_000)
            }, maxOf(0L, 2_500L - (SystemClock.uptimeMillis() - t0)))
        }
    }

    private val stamp = SavedFiles.stamp()

    /** A new file in Pictures/TapoATV or Movies/TapoATV on the box (MediaStore: no permission needed on Android 10). */
    private fun newFile(name: String, mime: String, dir: String): Pair<Uri, OutputStream> {
        val uri = SavedFiles.create(contentResolver, name, mime, dir)
        return uri to (contentResolver.openOutputStream(uri) ?: throw IOException("can't open the file"))
    }

    private fun fileDone(uri: Uri) = SavedFiles.done(contentResolver, uri)

    /** Saves the picture as it is now (full camera resolution) to Pictures/TapoATV. */
    private fun screenshot(cam: Cam) {
        val tv = cam.view.videoSurfaceView as? TextureView
        val size = cam.player?.videoSize
        val whole = if (size != null && size.width > 0) tv?.getBitmap(size.width, size.height) else tv?.bitmap
        if (whole == null || tv == null) { note("⚠  No picture yet"); return }
        // zoomed: save only the part on screen (boss 2026-12-03). The TextureView is the picture itself (resize fit),
        // so its scale + translation map straight onto the frame.
        val bmp = if (zoom <= 1f || tv.width == 0) whole else {
            val w = (whole.width / zoom).toInt()
            val h = (whole.height / zoom).toInt()
            val x = ((0.5f - tv.translationX / (tv.width * zoom)) * whole.width - w / 2f).toInt().coerceIn(0, whole.width - w)
            val y = ((0.5f - tv.translationY / (tv.height * zoom)) * whole.height - h / 2f).toInt().coerceIn(0, whole.height - h)
            Bitmap.createBitmap(whole, x, y, w, h)
        }
        val name = "${cam.name}_${stamp.format(Date())}.jpg"
        bg.execute { // JPEG of a 1080p frame is slow on this box: off the main thread
            val r = runCatching {
                val (uri, out) = newFile(name, "image/jpeg", Environment.DIRECTORY_PICTURES)
                out.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                fileDone(uri)
            }
            main.post { note(r.exceptionOrNull()?.let { "⚠  Screenshot failed: ${it.message}" } ?: "✓  Screenshot saved") }
            trim()
        }
    }

    /** Auto-delete (boss 2026-11-17): oldest saved files go when ours pass 500 MB or the box has < 300 MB free. Run on bg. */
    private fun trim() {
        val n = runCatching { SavedFiles.trim(contentResolver) }.onFailure { android.util.Log.w("saved", "trim", it) }.getOrDefault(0)
        if (n > 0) main.postDelayed({ note("Box space: the $n oldest saved file${if (n > 1) "s were" else " was"} deleted") }, 2_600)
    }

    private class Rec(val ip: String, val uri: Uri, val out: OutputStream, val started: Long)
    private var rec: Rec? = null

    /** Copies the live HD stream as it arrives (TapoStream.tee) into Movies/TapoATV/<camera>_<time>.ts. */
    private fun startRec(cam: Cam) {
        val (uri, out) = runCatching { newFile("${cam.name}_${stamp.format(Date())}.ts", "video/mp2t", Environment.DIRECTORY_MOVIES) }
            .getOrElse { note("⚠  Can't record: ${it.message}"); return }
        val r = Rec(cam.ip, uri, out, SystemClock.uptimeMillis())
        rec = r
        TapoStream.tee[cam.ip] = out
        recTick(r)
    }

    private fun recTick(r: Rec) {
        if (rec !== r) return
        val s = (SystemClock.uptimeMillis() - r.started) / 1000
        // a full box would break the file: stop in time (the auto-delete runs after the save)
        if (s % 30 == 29L && runCatching { SavedFiles.free() }.getOrDefault(Long.MAX_VALUE) < (100L shl 20)) {
            stopRec(); main.postDelayed({ note("⚠  Box almost full — recording stopped") }, 2_600); return
        }
        findViewById<TextView>(R.id.recPill).apply { text = "●  REC   %d:%02d".format(s / 60, s % 60); visibility = View.VISIBLE }
        main.postDelayed({ recTick(r) }, 1_000)
    }

    private fun stopRec() {
        val r = rec ?: return
        rec = null
        TapoStream.tee.remove(r.ip)
        findViewById<View>(R.id.recPill).visibility = View.GONE
        bg.execute { runCatching { synchronized(r.out) { r.out.close() }; fileDone(r.uri) }; trim() }
        val s = (SystemClock.uptimeMillis() - r.started) / 1000
        note("✓  Video saved  (%d:%02d)".format(s / 60, s % 60))
    }

    // ---------- event → that camera full screen ----------
    // The hub's detection list (the same one behind the event icons on the recording cards) is asked every 5 s.
    // shortcut: polling, so an event shows a few seconds late; fine for a TV wall, push would need the cloud.
    // core HubEvents (same as the PC); it also knows which events the PC already told us about (HubEvents.seen)
    @Volatile private var events: Pair<TapoControl, HubEvents>? = null
    private var polling = false
    private var inFront = false // between onStart and onStop
    private val eventPoll = object : Runnable {
        override fun run() { pollEvents(); main.postDelayed(this, 1_000) } // 1 s: the hub itself adds ~4 s
    }
    // a camera opened by an event goes back to the grid page we came from, 30 s after its last event — unless a key was pressed
    private var eventIp: String? = null
    private var eventFromPage = 0
    private val eventBack = Runnable {
        eventIp = null
        mark(null)
        if (page != eventFromPage) flip(eventFromPage - page)
    }
    private fun endEventMode() { eventIp = null; main.removeCallbacks(eventBack); mark(null) }

    private fun pollEvents() {
        val h = hub ?: return
        if (polling) return
        polling = true
        bg.execute {
            val hits = runCatching {
                val ev = events?.takeIf { it.first === h.second }?.second ?: HubEvents(h.second).also { events = h.second to it }
                ev.poll() // the first poll only learns what is already there; after that a newer start = a new event
            }.onFailure { android.util.Log.w("events", "poll: ${it.message}") }.getOrDefault(emptyList())
            hits.forEach { (mac, codes, start) ->
                android.util.Log.d("events", "$mac start=$start now=${System.currentTimeMillis() / 1000} codes=$codes") // delay check
                sync?.event(mac, start, codes) // we saw it first: tell the PC
            }
            main.post { polling = false; hits.forEach { (mac, codes) -> eventFor(mac, codes) } }
        }
    }

    /** "Person + Motion": what set the event off, most specific first (higher hub codes are the specific ones). */
    private fun eventWhat(codes: List<Int>) =
        codes.distinct().sortedDescending().joinToString(" + ") { (EVENT_NAMES[it] ?: "event $it").replaceFirstChar { c -> c.uppercase() } }
            .ifEmpty { "Event" }

    /** Status card for an event: the icon of the most specific type that has one (else "●"), the words, the camera. */
    private fun eventNote(codes: List<Int>, name: String) {
        val icon = codes.sortedDescending().firstNotNullOfOrNull { EVENT_ICONS[it] } ?: 0
        note((if (icon == 0) "●  " else "") + "${eventWhat(codes)}  ·  $name", icon)
    }

    private fun eventFor(mac: String, codes: List<Int>) {
        val norm = { s: String -> s.uppercase().filter { it.isLetterOrDigit() } }
        val prefs = getSharedPreferences("tapo", MODE_PRIVATE)
        val i = roster.indexOfFirst { norm(prefs.getString("mac_${it.first}", "")!!) == norm(mac) }
        if (i < 0) return
        val f = full
        // never interrupt a recording playing, the recordings list, the dock or a video being saved
        if (f?.clip != null || panel.isOpen || pos.isOpen || gal.isOpen || dock.visibility == View.VISIBLE || rec != null) return
        val ip = roster[i].first
        val from = if (eventIp != null) eventFromPage else page
        val name = cams.firstOrNull { it.ip == ip }?.name ?: prefs.getString("name_$ip", ip)!!
        // No camera goes big by itself any more (boss 2026-11-28: "ons sal self kliek"): the event camera gets a red frame
        // in the grid (a sleeping battery cam wakes in its tile) + the event card; a camera the boss opened is left alone.
        if (f != null) { eventNote(codes, name); return }
        if (i / 4 != page) flip(i / 4 - page)
        mark(ip)
        eventNote(codes, name)
        eventIp = ip; eventFromPage = from
        main.removeCallbacks(eventBack); main.postDelayed(eventBack, 30_000)
    }

    private fun releaseAll() {
        if (full != null) closeFull()
        cams.forEach { it.player?.release(); it.player = null }
        cams.clear()
    }

    // Live video: drop the streams when the app is hidden, start fresh when it comes back.
    override fun onStop() {
        super.onStop()
        inFront = false
        main.removeCallbacks(eventPoll)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(seenCheck)
        endEventMode()
        stopRec()
        gal.hideNow()
        cams.forEach { it.player?.release(); it.player = null; unstall(it) }
    }

    override fun onStart() {
        super.onStart()
        inFront = true
        main.removeCallbacks(eventPoll)
        main.postDelayed(eventPoll, 5_000)
        main.removeCallbacks(watchdog)
        main.post(watchdog)
        main.removeCallbacks(seenCheck)
        main.postDelayed(seenCheck, 3_000)
        wakeFrame()
        val f = full
        if (f != null) play(f, hd = true) else cams.forEach { gridPlay(it) }
    }

    override fun onDestroy() {
        releaseAll()
        bg.shutdownNow()
        super.onDestroy()
    }
}

// Shared by MainActivity's bars and the panels.
/** Key hints with each remote key drawn as a small grey key-cap: [OK] do it. */
fun hints(vararg h: Pair<String, String>) = android.text.SpannableStringBuilder().apply {
    h.forEachIndexed { i, (key, what) ->
        if (i > 0) append("      ")
        val at = length
        append(key)
        setSpan(KeyCap(), at, length, 0)
        append(" $what")
    }
}

private class KeyCap : android.text.style.ReplacementSpan() {
    override fun getSize(p: android.graphics.Paint, t: CharSequence, s: Int, e: Int, fm: android.graphics.Paint.FontMetricsInt?) =
        (p.measureText(t, s, e) + p.textSize * 0.9f).toInt() // cap padding + a little gap after it

    override fun draw(c: android.graphics.Canvas, t: CharSequence, s: Int, e: Int, x: Float, top: Int, y: Int, bottom: Int, p: android.graphics.Paint) {
        val pad = p.textSize * 0.35f
        val old = p.color
        p.color = 0xFF3C4043.toInt()
        c.drawRoundRect(x, top.toFloat(), x + p.measureText(t, s, e) + 2 * pad, bottom.toFloat(), pad, pad, p)
        p.color = 0xFFFFFFFF.toInt()
        c.drawText(t, s, e, x + pad, y.toFloat(), p)
        p.color = old
    }
}
