package za.munnik.tapoatv

import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideIn
import androidx.compose.animation.slideOut
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.delay
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import za.munnik.tapoatv.Zoom.zoomed
import kotlin.math.pow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import androidx.compose.ui.graphics.asComposeImageBitmap
import java.nio.ByteBuffer
import java.util.prefs.Preferences
import javax.swing.JOptionPane
import javax.swing.JPasswordField
import javax.swing.SwingUtilities
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/**
 * Windows version, step 3: the 2x2 grid like the TV (VGA, silent), double-click = that camera full screen in HD,
 * Esc / Backspace / double-click = back, arrow keys = PTZ. FFmpeg (packed in the app) decodes; each frame is drawn by
 * Compose, so our own cards and frames can sit over the video. Full screen plays the camera's sound (grid silent, like the TV).
 * Full screen: Enter / click = the recordings panel (Recordings.kt), like OK on the TV.
 */
private val BG = Color(0xFF111111)
private val CARD = Color(0xFF202124)

private val BLUE = Color(0xFF1E88E5) // the TV's focus frame
private val RED = Color(0xFFE53935) // the TV's event frame
private val YELLOW = Color(0xFFFDD835) // picture stuck / jerked (boss 2026-11-30: yellow, orange is too close to red)

/** Flips every 500 ms: a yellow (stuck picture) frame flashes on and off, like the TV's. */
private val blink = mutableStateOf(true)

/** Our own event icons (hub code → file), most specific code wins. Same drawings as the TV. */
private val EVENT_ICONS = mapOf(6 to "ic_ev_person.xml", 9 to "ic_ev_pet.xml", 8 to "ic_ev_vehicle.xml",
    2 to "ic_ev_motion.xml", 4 to "ic_ev_line.xml", 19 to "ic_ev_tamper.xml")

/** A short message in the status card that goes away by itself after 2.5 s, or [ms] (TV: note()). */
private class Note(val text: String, val icon: String? = null, val ms: Long = 2_500)

/** A clock for gaps between frames (never jumps when Windows sets its time). */
private fun ms() = System.nanoTime() / 1_000_000

private const val NO_PICTURE = "no picture, retrying…" // a failing stream: after 10 s the tile shows the crossed-out camera

/**
 * Digital zoom on the big camera or a recording (boss 2026-12-03; the cameras have no zoom lens): 1× (off) to 4×.
 * Mouse wheel = zoom at the pointer, drag = move; + / − keys; dock "Zoom" = 2×; arrows move (no PTZ while zoomed); Esc = off.
 * The pan is a fraction of the zoomed box from its centre. A screenshot saves only the part on screen ([part], Dock.shot).
 */
object Zoom {
    val z = mutableStateOf(1f)
    private val fx = mutableStateOf(0f)
    private val fy = mutableStateOf(0f)
    internal var box = androidx.compose.ui.unit.IntSize.Zero // the zoomed picture's box (the window: Fit leaves bars beside the picture)
    val on get() = z.value > 1f

    /** The part of a [w] x [h] frame that is on screen now, in frame pixels (the whole frame at 1×). */
    fun part(w: Int, h: Int): java.awt.Rectangle {
        if (!on || box.width == 0) return java.awt.Rectangle(0, 0, w, h)
        val s = minOf(box.width.toFloat() / w, box.height.toFloat() / h) // Fit: frame px → box px
        val left0 = (box.width - w * s) / 2; val top0 = (box.height - h * s) / 2 // the bars
        // what the box shows, in unzoomed box px, then in frame px
        val cx = box.width / 2f - fx.value * box.width / z.value
        val cy = box.height / 2f - fy.value * box.height / z.value
        val x0 = ((cx - box.width / (2 * z.value) - left0) / s).toInt().coerceIn(0, w - 1)
        val y0 = ((cy - box.height / (2 * z.value) - top0) / s).toInt().coerceIn(0, h - 1)
        val x1 = ((cx + box.width / (2 * z.value) - left0) / s).toInt().coerceIn(x0 + 1, w)
        val y1 = ((cy + box.height / (2 * z.value) - top0) / s).toInt().coerceIn(y0 + 1, h)
        return java.awt.Rectangle(x0, y0, x1 - x0, y1 - y0)
    }

    /** Zoom to [to], keeping the spot at ([ux], [uy]) — fractions from the centre, -0.5..0.5 — where it is. */
    fun to(to: Float, ux: Float = 0f, uy: Float = 0f) {
        val old = z.value
        val n = to.coerceIn(1f, 4f).let { if (it < 1.05f) 1f else it }
        z.value = n
        fx.value = clamp(ux - (ux - fx.value) * n / old)
        fy.value = clamp(uy - (uy - fy.value) * n / old)
    }

    fun off() = to(1f)

    /** Arrow keys: four presses go from the middle to the edge (like the TV). */
    fun pan(right: Int, down: Int) = drag(-right * (z.value - 1) / 8, -down * (z.value - 1) / 8)

    fun drag(dx: Float, dy: Float) { fx.value = clamp(fx.value + dx); fy.value = clamp(fy.value + dy) }

    private fun clamp(f: Float) = f.coerceIn(-(z.value - 1) / 2, (z.value - 1) / 2)

    fun text() = "Zoom ${if (z.value % 1f == 0f) z.value.toInt().toString() else String.format(java.util.Locale.US, "%.1f", z.value)}×   ·   wheel or + −   ·   drag or arrows move   ·   Esc off"

    fun Modifier.zoomed() = graphicsLayer {
        box = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt())
        scaleX = z.value; scaleY = z.value
        translationX = fx.value * size.width; translationY = fy.value * size.height
    }
}

/** Mouse on the big picture: wheel = zoom at the pointer, drag = move the zoomed picture. [allowed] false = a panel is open. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
private fun Modifier.zoomMouse(allowed: () -> Boolean, changed: () -> Unit) = onPointerEvent(PointerEventType.Scroll) { e ->
    val ch = e.changes.firstOrNull() ?: return@onPointerEvent
    if (!allowed() || size.width == 0) return@onPointerEvent
    Zoom.to(Zoom.z.value * 1.25f.pow(-ch.scrollDelta.y), ch.position.x / size.width - 0.5f, ch.position.y / size.height - 0.5f)
    changed()
}.pointerInput(Unit) {
    detectDragGestures { change, amount -> if (Zoom.on && allowed()) { change.consume(); Zoom.drag(amount.x / size.width, amount.y / size.height) } }
}

/**
 * One copy only. The HomeBase keeps ONE login per device: a 2nd TapoATV on this PC logs the 1st out, and events arrive late
 * (proven 2026-11-25). The TV and the PC do NOT clash. Held in a top-level val so it stays open as long as the app runs.
 */
private val oneCopy = runCatching { java.net.ServerSocket(47321, 1, java.net.InetAddress.getLoopbackAddress()) }.getOrNull()

fun main() {
    if (oneCopy == null) {
        JOptionPane.showMessageDialog(null, "TapoATV is already open.", "TapoATV", JOptionPane.INFORMATION_MESSAGE)
        return
    }
    val prefs = Preferences.userRoot().node("za/munnik/tapoatv") // same idea as the TV: only the hashes are kept
    val creds = savedCreds(prefs) ?: askPassword(prefs) ?: return
    avutil.av_log_set_level(avutil.AV_LOG_ERROR) // FFmpeg is chatty about the Tapo stream's unknown sound track
    val cams = mutableStateListOf<Cam>()
    val full = mutableStateOf<Cam?>(null)
    val status = mutableStateOf<String?>("Searching for cameras…") // start-up line; a Note shows over it
    val note = mutableStateOf<Note?>(null)
    val focus = mutableStateOf(0) // grid tile with the blue frame
    val wake = mutableStateOf(0) // +1 on every key / click: the blue frame shows, then fades after 5 s
    // Non-null = our own full screen: a window WITHOUT border covering that monitor. Not Compose's Fullscreen: on Windows that
    // is Java's exclusive full screen, which minimizes itself as soon as another window gets the focus.
    val fullScreen = mutableStateOf<java.awt.Rectangle?>(null)
    var awtWindow: androidx.compose.ui.awt.ComposeWindow? = null

    val rec = Recordings(prefs, creds) { status.value = it } // the recordings panel + recording player (full screen)
    // Settings shared with the TV over the home network (core SettingsSync): neighbours, sort order, last watched.
    sync = SettingsSync(creds.sha256u, { prefs.get("sync", "") }, { prefs.put("sync", it) }) { k, v ->
        when {
            k == "sort_oldest" -> { prefs.putBoolean(k, v == "true"); SwingUtilities.invokeLater { rec.oldestFirst.value = v == "true" } }
            k.startsWith("watched_") -> prefs.putLong(k, v.toLongOrNull() ?: 0L)
            else -> prefs.put(k, v)
        }
        log("setting from another device: $k = $v")
    }.apply { prefs.keys().forEach { k -> seed(k, prefs.get(k, "")) }; start() }
    // the dock on a big camera (hold Enter / right-click): screenshot, record, mic, neighbours, positions, saved — Dock.kt
    val dock = Dock(prefs, { status.value = it }, { t, ms -> note.value = Note(t, ms = ms) }, { Zoom.to(2f); note.value = Note(Zoom.text()) }) { file, clip, cam ->
        full.value?.let { c -> rec.playFile(file, clip, cam) { muted -> c.sound = !muted } }
    }
    var enterDown = false // Enter acts on release (short) or on its first key repeat (held = the TV's "hold OK")
    var enterHeld = false
    // Battery cams (C660…) sleep in the grid — black with their tag, no stream — and are live only when opened big or during
    // their event (boss 2026-11-28: streaming drains the battery). Every other camera always streams.
    fun settle() = cams.toList().forEach { c -> if (c.battery && c.markAt.value == 0L && full.value !== c) c.sleep() else c.wake() }
    fun open(c: Cam) { full.value = c; c.sound = true; settle() }
    fun close(c: Cam) {
        if (c.recAt.value != 0L) dock.stopRec(c) // TV: leaving full screen stops a recording
        dock.shown.value = false; dock.side.shown.value = false
        rec.closeAll(); full.value = null; c.sound = false; Zoom.off()
        settle()
    }
    fun recordings(c: Cam) = rec.open(c.name, c.mac) { muted -> c.sound = !muted }
    fun touched() { wake.value++; cams.forEach { it.markAt.value = 0L }; settle() } // like the TV: any key = the boss took over

    fun shortEnter(f: Cam?) {
        when {
            f == null -> cams.getOrNull(focus.value)?.let(::open)
            dock.photo.value != null -> {}
            dock.side.shown.value -> dock.side.enter()
            dock.shown.value -> dock.doIt()
            rec.isOpen -> rec.panelKey(Key.Enter)
            rec.playing.value != null -> rec.clipKey(Key.Enter)
            else -> recordings(f)
        }
    }
    fun holdEnter(f: Cam?) {
        when {
            f == null || dock.photo.value != null || rec.isOpen || rec.playing.value != null || dock.shown.value -> {}
            dock.side.shown.value -> dock.side.hold(dock.side.sel.value)
            else -> dock.open(f)
        }
    }
    fun otherKey(e: androidx.compose.ui.input.key.KeyEvent, f: Cam?): Boolean = when {
        e.key == Key.F11 || (e.key == Key.Escape && f == null) -> {
            // the monitor the window is on now (AWT units = Compose dp on desktop)
            fullScreen.value = if (e.key == Key.F11 && fullScreen.value == null) awtWindow?.graphicsConfiguration?.bounds else null
            true
        }
        f == null -> { // grid: arrows move the blue frame (2x2); Enter (shortEnter) = that camera big
            val i = focus.value
            val n = cams.size
            when (e.key) {
                Key.DirectionLeft -> { if (i % 2 == 1) focus.value = i - 1; true }
                Key.DirectionRight -> { if (i % 2 == 0 && i + 1 < n) focus.value = i + 1; true }
                Key.DirectionUp -> { if (i >= 2) focus.value = i - 2; true }
                Key.DirectionDown -> { if (i + 2 < n) focus.value = i + 2; true }
                else -> false
            }
        }
        dock.photo.value != null -> { if (e.key == Key.Escape || e.key == Key.Backspace) dock.photo.value = null; true }
        dock.side.shown.value -> dock.side.key(e)
        dock.shown.value -> dock.key(e.key)
        rec.isOpen -> rec.panelKey(e.key)
        // zoom (live or recording): + / − step at the centre; zoomed, the arrows move the picture and Esc = zoom off first
        e.key in listOf(Key.Plus, Key.Equals, Key.NumPadAdd) -> { Zoom.to(Zoom.z.value.toInt() + 1f); note.value = Note(Zoom.text()); true }
        e.key in listOf(Key.Minus, Key.NumPadSubtract) -> { Zoom.to(kotlin.math.ceil(Zoom.z.value) - 1f); if (Zoom.on) note.value = Note(Zoom.text()); true }
        Zoom.on && (e.key == Key.Escape || e.key == Key.Backspace) -> { Zoom.off(); true }
        Zoom.on && e.key == Key.DirectionLeft -> { Zoom.pan(-1, 0); true }
        Zoom.on && e.key == Key.DirectionRight -> { Zoom.pan(1, 0); true }
        Zoom.on && e.key == Key.DirectionUp -> { Zoom.pan(0, -1); true }
        Zoom.on && e.key == Key.DirectionDown -> { Zoom.pan(0, 1); true }
        rec.playing.value != null -> rec.clipKey(e.key)
        else -> when (e.key) {
            Key.Escape, Key.Backspace -> { close(f); true }
            // shortcut: step 10 = the TV's guess, never calibrated on the C530WS
            Key.DirectionLeft -> f.move(-10, 0)
            Key.DirectionRight -> f.move(10, 0)
            Key.DirectionUp -> f.move(0, 10)
            Key.DirectionDown -> f.move(0, -10)
            else -> false
        }
    }

    // An event: NO camera goes big by itself (boss 2026-11-28: "ons sal self kliek"). In the grid that camera gets a red frame
    // (a sleeping battery cam wakes in its tile) until 30 s after its last event or a key, + the card. A camera the boss has
    // open big: only the card, his view is left alone (TV chat 10).
    fun onEvent(mac: String, codes: List<Int>) {
        val norm = { s: String -> s.uppercase().filter { it.isLetterOrDigit() } }
        val c = cams.firstOrNull { norm(it.mac) == norm(mac) } ?: return
        if (full.value == null) {
            val at = System.currentTimeMillis()
            c.markAt.value = at
            settle()
            Thread {
                Thread.sleep(30_000)
                SwingUtilities.invokeLater { if (c.markAt.value == at) { c.markAt.value = 0L; settle() } }
            }.apply { isDaemon = true }.start()
        }
        val icon = codes.sortedDescending().firstNotNullOfOrNull { EVENT_ICONS[it] }
        note.value = Note((if (icon == null) "●  " else "") + "${eventWhat(codes)}  ·  ${c.name}", icon)
        log("event ${eventWhat(codes)} on ${c.name}")
    }

    // An event the TV (or another device) saw first: show it now, unless our own poll already did (HubEvents.seen).
    sync?.onEvent = { mac, start, codes ->
        if (hubEvents?.seen(mac, start) != false) {
            log("event from another device, ${System.currentTimeMillis() / 1000 - start} s after it started")
            SwingUtilities.invokeLater { onEvent(mac, codes) }
        }
    }
    Thread { findCameras(prefs, creds, cams, status, { rec.hub = it }, ::onEvent, ::settle) }.start()

    // Stuck picture (boss 2026-11-30, TV chat 11): no new frame SHOWN for 3 s → flashing yellow frame (grid and full screen) +
    // the stream is opened again; the 3rd time within a minute → the status card. A jerk (Cam.show) flashes yellow only.
    // The yellow stays at least 3 s and goes once frames flow again. shortcut: only watches after a stream's first frame;
    // one that never starts is left to Cam.play()'s own retry (its error text shows).
    fun stall(c: Cam, now: Long) {
        log("stall ${c.name}: no new picture for ${now - c.lastFrame} ms — reconnecting")
        c.stalled.value = true
        c.stalledAt = now
        while (c.stalls.isNotEmpty() && now - c.stalls.first() > 60_000) c.stalls.removeFirst()
        c.stalls.addLast(now)
        if (c.stalls.size >= 3) {
            c.stalls.clear()
            note.value = Note("⚠  ${tagOf(c.name)} keeps freezing — weak Wi-Fi? Try Reboot", ms = 8_000)
        }
        c.play() // a new stream; lastFrame waits for its first frame
    }
    Thread {
        while (true) {
            Thread.sleep(500)
            SwingUtilities.invokeLater {
                val now = ms()
                blink.value = !blink.value
                cams.toList().forEach { c ->
                    if (c.on && c.error.value == null && c.lastFrame > 0 && now - c.lastFrame > 3_000) stall(c, now)
                    // can't reach it: a stream failing for 10 s (short hiccups stay the yellow frame), or an asleep battery cam
                    // that stopped answering (boss 2026-12-03: "Camera disconnected / Not found" on any tile that doesn't work)
                    val d = (c.on && c.downSince != 0L && now - c.downSince >= 10_000) || (c.battery && !c.on && c.seen.value == false)
                    if (d != c.down.value) { c.down.value = d; log("${c.name} ${if (d) "DOWN" else "back"}") }
                    if (c.stalled.value && (c.error.value != null ||
                            (c.lastFrame > 0 && now - c.lastFrame < 1_000 && now - c.stalledAt > 3_000))) c.stalled.value = false
                }
            }
        }
    }.apply { isDaemon = true }.start()

    // Asleep battery cams: does the camera still answer? Only then its tile shows the info graphic (boss 2026-12-03: "so I know
    // when the app can't see C3"). A tiny port-8800 knock, no login, no stream.
    Thread {
        Thread.sleep(1_000)
        while (true) {
            cams.toList().filter { it.battery && !it.on }.forEach { c ->
                if (Scanner.isTapo(c.ip)) { c.seenAt = ms(); c.everOk = true }
                val s = c.seenAt != 0L && ms() - c.seenAt < SEEN_FOR_MS
                if (s != c.seen.value) log("${c.name} ${if (s) "seen" else "NOT seen"} (asleep)")
                SwingUtilities.invokeLater { c.seen.value = s }
            }
            // battery cams, asleep or live: their charge on the tile, every 5 min (one login, no stream)
            cams.toList().filter { it.battery && (it.battAt == 0L || ms() - it.battAt > BATTERY_EVERY_MS) }.forEach { c ->
                c.battAt = ms()
                val b = batteryOf(c.control.info())
                if (b == null) { c.battAt = ms() - BATTERY_EVERY_MS + 60_000; log("${c.name} battery: no answer, again in 1 min") }
                else {
                    log("${c.name} battery ${b.percent}%${if (b.charging) " charging" else ""}${if (b.low) " LOW" else ""}")
                    SwingUtilities.invokeLater { c.batt.value = b }
                }
            }
            Thread.sleep(SEEN_CHECK_MS)
        }
    }.apply { isDaemon = true }.start()

    application {
        // Opens as a (maximized) window; F11 = full screen like the TV, no title bar. F11 again, or Esc in the grid = window.
        // A border can't be added/removed on a shown window → key() builds a new window for each mode (the cameras keep playing).
        val ws = rememberWindowState(placement = WindowPlacement.Maximized, size = DpSize(1280.dp, 760.dp))
        val fs = fullScreen.value
        key(fs) { Window(
            onCloseRequest = { cams.forEach { if (it.recAt.value != 0L) dock.stopRec(it); it.release() }; exitApplication() },
            state = if (fs == null) ws else rememberWindowState(position = WindowPosition(fs.x.dp, fs.y.dp), size = DpSize(fs.width.dp, fs.height.dp)),
            undecorated = fs != null,
            title = "TapoATV",
            onKeyEvent = { e ->
                val f = full.value
                val enter = e.key == Key.Enter || e.key == Key.NumPadEnter
                when {
                    enter && e.type == KeyEventType.KeyUp -> { if (enterDown && !enterHeld) shortEnter(f); enterDown = false; true }
                    e.type != KeyEventType.KeyDown -> false
                    enter -> { touched(); if (!enterDown) { enterDown = true; enterHeld = false } else if (!enterHeld) { enterHeld = true; holdEnter(f) }; true }
                    else -> { touched(); otherKey(e, f) }
                }
            },
        ) {
            awtWindow = window
            var frameOn by remember { mutableStateOf(true) }
            LaunchedEffect(wake.value) { frameOn = true; delay(5_000); frameOn = false } // TV: grid frame fades after 5 s
            val frameAlpha by animateFloatAsState(if (frameOn) 1f else 0f, tween(800))
            LaunchedEffect(note.value) { val n = note.value ?: return@LaunchedEffect; delay(n.ms); if (note.value === n) note.value = null }

            Box(Modifier.fillMaxSize().background(BG)) {
                val f = full.value
                // full screen: no blue frame; red only during an event (boss 2026-11-21, like the TV)
                // click = recordings panel open / shut (or pause a recording); double-click = back (recording → live → grid)
                // right-click = the dock (TV: hold OK)
                LaunchedEffect(rec.playing.value) { Zoom.off() } // live <-> recording starts unzoomed
                if (f != null) Tile(f, Modifier.fillMaxSize().rightClick { if (!rec.isOpen && rec.playing.value == null) dock.open(f) }
                    .zoomMouse({ !rec.isOpen && !dock.shown.value && !dock.side.shown.value }) { note.value = Note(Zoom.text()) }, ContentScale.Fit, null, false, {
                    touched()
                    val p = rec.playing.value
                    when {
                        dock.shown.value -> dock.shown.value = false
                        dock.side.shown.value -> dock.side.back()
                        rec.isOpen -> rec.close()
                        p != null -> { p.poke(); p.pauseOrReplay() }
                        else -> recordings(f)
                    }
                }) { touched(); if (rec.playing.value != null) rec.stop() else close(f) }
                val p = rec.playing.value
                if (f != null && p != null && p.revealed.value) { // a recording covers the live picture
                    Box(Modifier.fillMaxSize().clipToBounds().background(Color.Black)) { p.frame.value?.let { Image(it, null, Modifier.fillMaxSize().zoomed(), contentScale = ContentScale.Fit) } }
                    RecordingBar(p, Modifier.align(Alignment.BottomCenter))
                }
                if (f != null) {
                    SidePanel(dock.side, Modifier.align(Alignment.CenterEnd))
                    if (f.recAt.value != 0L) RecPill(f, Modifier.align(Alignment.TopEnd))
                    DockBar(dock, f, Modifier.align(Alignment.BottomCenter))
                }
                if (f != null) RecordingsPanel(rec, Modifier.align(Alignment.CenterEnd))
                // The grid fills the whole screen, 2dp equal gaps. Pictures fill their tiles (Crop): on a 16:9 screen that cuts
                // nothing; on a wider screen a strip top + bottom. Full screen (one camera) always shows the whole picture.
                else Column(Modifier.fillMaxSize().padding(1.dp)) {
                    for (row in 0..1) Row(Modifier.weight(1f)) {
                        for (col in 0..1) {
                            val i = row * 2 + col
                            val c = cams.getOrNull(i)
                            val m = Modifier.weight(1f).fillMaxHeight().padding(1.dp)
                            if (c == null) Box(m)
                            else Tile(c, m, ContentScale.Crop, if (i == focus.value) BLUE.copy(alpha = frameAlpha) else null, true,
                                { touched(); focus.value = i }) { touched(); focus.value = i; open(c) }
                        }
                    }
                }
                dock.photo.value?.let { PhotoView(it) }
                StatusCard(note.value?.let { it.text to it.icon } ?: status.value?.let { it to null }, Modifier.align(Alignment.BottomEnd))
            }
        } } // Window, key
    }
}

/** The ONE status card, bottom-right, slides in and out like the TV's (text 26sp, icon 34dp). */
@androidx.compose.runtime.Composable
private fun StatusCard(shown: Pair<String, String?>?, m: Modifier) {
    var last by remember { mutableStateOf(shown) }
    if (shown != null) last = shown // keep the words on the card while it slides out
    val from = { s: IntSize -> IntOffset(s.width / 2, s.height * 2) }
    AnimatedVisibility(shown != null, m.padding(24.dp),
        enter = slideIn(tween(350), from) + fadeIn(tween(350)), exit = slideOut(tween(250), from) + fadeOut(tween(250))) {
        last?.let { (text, icon) ->
            Row(Modifier.background(CARD, RoundedCornerShape(16.dp)).padding(horizontal = 24.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Image(painterResource(icon), null, Modifier.size(34.dp))
                    Spacer(Modifier.width(17.dp))
                }
                BasicText(text, style = TextStyle(color = Color.White, fontSize = 26.sp))
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun Tile(c: Cam, m: Modifier, scale: ContentScale, focusFrame: Color?, tag: Boolean, onClick: () -> Unit, onDoubleClick: () -> Unit) {
    val border = when {
        c.markAt.value != 0L -> Modifier.border(4.dp, RED) // event: red, never fades, wins over yellow
        c.stalled.value -> if (blink.value) Modifier.border(4.dp, YELLOW) else Modifier // picture stuck / jerked: flashes
        focusFrame != null -> Modifier.border(3.dp, focusFrame)
        else -> Modifier
    }
    Box(m.clipToBounds().background(Color.Black).pointerInput(c) { detectTapGestures(onTap = { onClick() }, onDoubleTap = { onDoubleClick() }) }) {
        // Crop cuts only the BOTTOM: in a window the title bar makes tiles wider than 16:9, and a centred crop cut off the
        // camera's date stamp at the top (boss 2026-11-22: "skuif die feeds af om te compensate vir die balk").
        // Full screen (Fit) follows the digital zoom.
        c.frame.value?.let { Image(it, null, if (scale == ContentScale.Fit) Modifier.fillMaxSize().zoomed() else Modifier.fillMaxSize(),
            if (scale == ContentScale.Crop) Alignment.TopCenter else Alignment.Center, scale) }
        // Asleep battery cam in the grid: say why it is black (boss 2026-12-03). shortcut: says "solar" for every BATTERY_MODELS
        // camera (the boss's C3 = C660 solar); a battery-only model would need its own words.
        if (tag && c.battery && !c.on && c.seen.value == true && c.frame.value == null && c.error.value == null)
            Column(Modifier.align(Alignment.Center).padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Image(painterResource("ic_tile_solar.xml"), null, Modifier.size(102.dp, 78.dp))
                Spacer(Modifier.height(16.dp))
                BasicText("${c.name} is solar powered and will wake when an event is detected.\nDouble-click to open the camera feed manually.",
                    style = TextStyle(color = Color(0xFFE8EAED), fontSize = 22.sp, textAlign = TextAlign.Center, lineHeight = 32.sp))
            }
        if (c.down.value) Box(Modifier.fillMaxSize().background(Color(0xD9000000))) { // veil: an old picture must not look live
            Column(Modifier.align(Alignment.Center).padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Image(painterResource("ic_tile_off.xml"), null, Modifier.size(102.dp, 78.dp))
                Spacer(Modifier.height(16.dp))
                BasicText("${c.name} ${if (c.everOk) "disconnected" else "not found"}",
                    style = TextStyle(color = Color.White, fontSize = 26.sp, textAlign = TextAlign.Center))
                Spacer(Modifier.height(8.dp))
                BasicText("Retrying… check its power and Wi-Fi.",
                    style = TextStyle(color = Color(0xFFBDC1C6), fontSize = 20.sp, textAlign = TextAlign.Center))
            }
        }
        Box(Modifier.fillMaxSize().then(border))
        // grid: short tag top-right (boss 2026-11-28: "CAMERA 3" → "C3"); full screen clean; an error shows the whole name + why
        // battery cams: "96%" pill just LEFT of the tag (boss 2026-12-03: "langsaan die etiket"), grid AND full screen;
        // GREEN with a bolt while charging, amber when low (red = events, yellow = stall)
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (c.battery) c.batt.value?.let { b ->
                Row(Modifier.background(CARD, RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(if (b.charging) "ic_tile_battery_charging.xml" else "ic_tile_battery.xml"), null, Modifier.size(22.dp))
                    Spacer(Modifier.width(6.dp))
                    BasicText("${b.percent}%", style = TextStyle(color = when { b.charging -> Color(0xFF66BB6A); b.low -> Color(0xFFFFB300); else -> Color.White }, fontSize = 18.sp))
                }
                Spacer(Modifier.width(6.dp))
            }
            (c.error.value?.takeIf { it != NO_PICTURE }?.let { "${c.name} — $it" } ?: tagOf(c.name).takeIf { tag })?.let { // "no picture" = the graphic
                BasicText(it, Modifier.background(CARD, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 6.dp),
                    style = TextStyle(color = Color.White, fontSize = 18.sp))
            }
        }
    }
}

/**
 * Like the TV: cameras seen before start playing AT ONCE (name + MAC remembered); the scan runs meanwhile and only adds new
 * ones. Up to 4. The hub (model "H…") is not a tile: its event list is polled every second → [onEvent].
 */
private fun findCameras(prefs: Preferences, creds: Creds, cams: MutableList<Cam>, status: MutableState<String?>,
                        onHub: (Hub) -> Unit, onEvent: (String, List<Int>) -> Unit, settle: () -> Unit) {
    val known = prefs.get("cams", "").split(',').filter { it.isNotBlank() }
    SwingUtilities.invokeLater {
        add(cams, known.map { Cam(it, prefs.get("name_$it", it), prefs.get("mac_$it", ""), creds, prefs.get("model_$it", "") in BATTERY_MODELS) })
        settle()
    }
    if (known.isNotEmpty()) SwingUtilities.invokeLater { status.value = null }
    // First scan on Wi-Fi can find nothing (cold ARP cache vs the 400 ms connect) → once more.
    val savedHub = listOfNotNull(prefs.get("hub", null)) // remembered: a scan can miss it (Wi-Fi), the panel needs it
    val ips = (known + savedHub + Scanner.scan().ifEmpty { Scanner.scan() }).distinct().sortedBy { it.substringAfterLast('.').toInt() }
    log("scan done: ${ips.size}")
    val all = ips.parallelStream().map { ip -> TapoControl(ip, creds).let { tc -> tc.info()?.let { Triple(ip, tc, it) } } }
        .toList().filterNotNull() // all logins at once, not one after the other
    val isHub = { t: Triple<String, TapoControl, org.json.JSONObject> -> t.third.optString("device_model").startsWith("H") }
    val hub = all.firstOrNull(isHub)
    // grid order = camera name (boss 2026-11-28: C1, C2, C3), not IP. shortcut: plain text order, "CAMERA 10" would come before 2
    // shortcut: one page of 4, the TV's Dashboards for more cameras come later
    val found = all.filterNot(isHub).sortedBy { it.third.optString("device_alias", it.first) }.take(4)
    log("logins done: ${found.size} camera(s), hub ${if (hub != null) "found" else "NOT found"}")
    // A known IP that doesn't answer while its MAC answers at another IP = the camera moved (router reset 2026-11-30): forget it,
    // or it stays as a dead "ghost" tile next to the real one (TV chat 10).
    val liveMacs = all.map { it.third.optString("mac").uppercase() }.filter { it.isNotEmpty() }.toSet()
    val moved = known.filter { ip -> all.none { it.first == ip } && prefs.get("mac_$ip", "").uppercase() in liveMacs }.toSet()
    moved.forEach { ip -> log("$ip moved to a new IP: forgotten"); listOf("name_", "mac_", "model_").forEach { prefs.remove(it + ip) } }
    // A known camera that missed this scan stays remembered, like the TV (boss 2026-12-03: C3 = battery cam, often asleep at
    // start-up, then had no PC tile at all); only a camera seen at a new IP is forgotten.
    val asleep = known.filter { ip -> ip !in moved && all.none { it.first == ip } && prefs.get("mac_$ip", "").isNotEmpty() }
    prefs.put("cams", (found.map { it.first } + asleep).distinct().take(4).joinToString(","))
    found.forEach { (ip, _, info) ->
        prefs.put("name_$ip", info.optString("device_alias", ip)); prefs.put("mac_$ip", info.optString("mac"))
        prefs.put("model_$ip", info.optString("device_model"))
    }
    SwingUtilities.invokeLater {
        cams.filter { it.ip in moved }.forEach { it.release(); cams.remove(it) }
        found.forEach { (ip, _, info) ->
            cams.firstOrNull { it.ip == ip }?.let { c -> c.mac = info.optString("mac"); c.battery = info.optString("device_model") in BATTERY_MODELS }
        }
        add(cams, found.map { (ip, _, info) -> Cam(ip, info.optString("device_alias", ip), info.optString("mac"), creds, info.optString("device_model") in BATTERY_MODELS) })
        settle()
        status.value = if (cams.isEmpty()) "No camera found" else null
    }
    val camIps = found.map { it.first }.toSet()
    fun findHub(ips: List<String>) = ips.firstNotNullOfOrNull { ip ->
        TapoControl(ip, creds).let { tc -> tc.info()?.takeIf { it.optString("device_model").startsWith("H") }?.let { ip to tc } }
    }
    var h = hub?.let { it.first to it.second }
    while (h == null) { // HomeBase off or missed: look again every minute (saved IP, else a new scan), no restart needed
        Thread.sleep(60_000)
        h = findHub(savedHub.ifEmpty { Scanner.scan() - camIps })
        if (h != null) log("hub found later")
    }
    prefs.put("hub", h.first)
    onHub(Hub(h.first, h.second))
    var events = HubEvents(h.second).also { hubEvents = it }
    var fails = 0
    while (true) { // 1 s like the TV; the hub itself adds ~4 s
        // The HomeBase changes its IP now and then (seen 2026-11-22: .215 → .216 → .217): 5 failed polls in a row = look for it again.
        if (fails >= 5) {
            fails = 0
            findHub(Scanner.scan() - camIps)?.let { n ->
                log("hub moved to ${n.first}")
                prefs.put("hub", n.first)
                onHub(Hub(n.first, n.second))
                events = HubEvents(n.second).also { hubEvents = it }
            }
        }
        val t = System.currentTimeMillis()
        runCatching { events.poll() }.also { r ->
            val ms = System.currentTimeMillis() - t
            if (ms > 1_500 || r.getOrNull()?.isNotEmpty() == true) log("event poll ${ms} ms, hits ${r.getOrNull()}")
        }
            .onSuccess { hits ->
                fails = 0
                if (hits.isNotEmpty()) {
                    log("event ${System.currentTimeMillis() / 1000 - events.newest()} s after it started (hub writes it ~4 s late)")
                    hits.forEach { (mac, codes, start) -> sync?.event(mac, start, codes) } // we saw it first: tell the TV
                    SwingUtilities.invokeLater { hits.forEach { (mac, codes) -> onEvent(mac, codes) } }
                }
            }
            // Only an UNREACHABLE hub counts toward a re-scan (a scan takes up to 20 s with no events meanwhile). "login keeps
            // expiring" = another app on the same account (TV, a 2nd PC app) logged us out: the hub is right there, try again.
            .onFailure { if (it is java.net.SocketException || it is java.net.SocketTimeoutException) fails++; log("events: ${it.message}") }
        Thread.sleep(1_000)
    }
}

/** Adds the cameras not shown yet (by IP), up to 4 tiles, in name order. settle() starts them (battery cams stay asleep). */
private fun add(cams: MutableList<Cam>, new: List<Cam>) {
    new.filter { n -> cams.none { it.ip == n.ip } }.take(4 - cams.size).forEach { cams += it }
    val sorted = cams.sortedBy { it.name }
    if (sorted != cams.toList()) { cams.clear(); cams.addAll(sorted) }
}

/** Settings shared with the other devices (set in main). */
internal var sync: SettingsSync? = null

/** The hub poller now running (null until the HomeBase is found) — the network's events check it so none shows twice. */
@Volatile internal var hubEvents: HubEvents? = null

private val t0 = System.currentTimeMillis()
internal fun log(s: String) = println("tapo +${System.currentTimeMillis() - t0} ms: $s")

/**
 * One camera: a decode thread (TapoStream → FFmpeg → Compose frames). On the PC always the HD stream, also in the grid
 * (boss 2026-11-21; the TV uses VGA there), so full screen is instant: it only switches [sound] on.
 */
class Cam(val ip: String, val name: String, @Volatile var mac: String, private val creds: Creds,
          @Volatile var battery: Boolean = false) { // battery = sleeps in the grid (BATTERY_MODELS)
    val frame = mutableStateOf<ImageBitmap?>(null)
    val markAt = mutableStateOf(0L) // ≠ 0 = event: red frame (time it was set, so an older 30 s timer can't clear a newer one)
    val error = mutableStateOf<String?>(null)
    val control = TapoControl(ip, creds)
    val recAt = mutableStateOf(0L) // ≠ 0 = this camera is being recorded to a file (dock → Record), since then
    @Volatile private var gen = 0
    @Volatile var on = false // streaming (a sleeping battery cam is not)
    @Volatile var lastFrame = 0L // ms() of this stream's newest SHOWN frame (after the jitter buffer); 0 = none yet
    @Volatile private var firstFrame = 0L // a new stream pauses now and then in its first seconds
    val stalled = mutableStateOf(false) // flashing yellow frame: stuck 3 s (reconnected) or jerked > 1 s
    @Volatile var stalledAt = 0L
    val stalls = ArrayDeque<Long>() // when it got stuck, for "keeps freezing" (UI thread only)

    @Volatile var sound = false // full screen = this camera's sound; the grid stays silent, like the TV
    @Volatile var seenAt = 0L // ms() it last answered (battery cams asleep: Scanner.isTapo every SEEN_CHECK_MS)
    val seen = mutableStateOf<Boolean?>(null) // asleep battery cam: can the app see it? null = not asked yet
    @Volatile var everOk = false // had a picture / answered since the app started: "disconnected", else "not found"
    @Volatile var downSince = 0L // ms() of the first failure of this outage; 0 = working
    val down = mutableStateOf(false) // the app can't reach it (10 s) → crossed-out camera graphic (boss 2026-12-03)
    val batt = mutableStateOf<Battery?>(null) // battery cams: charge on the tile (boss 2026-12-03)
    @Volatile var battAt = 0L // ms() it was last read; every BATTERY_EVERY_MS

    fun wake() { if (!on) play() }

    /** Battery cam asleep in the grid: no stream, no old picture (it would look live), just its tag on black. */
    fun sleep() {
        if (!on) return
        if (lastFrame > 0) { seenAt = ms(); seen.value = true } // it just streamed = we can see it
        downSince = 0L
        release()
        frame.value = null; error.value = null; stalled.value = false
    }

    fun play() {
        on = true
        lastFrame = 0L
        val my = ++gen
        Thread {
            while (my == gen) {
                try {
                    decode { my == gen }
                } catch (e: Exception) {
                    if (my != gen) break
                    lastFrame = 0L // the watchdog waits for the next stream's first frame
                    // a refused password waits (the camera locks us out after a few); anything else (FFmpeg found no stream
                    // in its first bytes, a Wi-Fi hiccup) tries again at once — 30 s of frozen picture was too long (chat 8)
                    val wait = if (e.message?.contains("password refused") == true) 30 else 2
                    log("$name: ${e.message} → retry in $wait s")
                    error.value = NO_PICTURE
                    if (downSince == 0L) downSince = ms()
                    repeat(wait) { if (my == gen) Thread.sleep(1000) }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun decode(alive: () -> Boolean) {
        val speaker = runCatching { AlawSpeaker() }.getOrNull() // no sound device = picture only
        val ended = java.util.concurrent.atomic.AtomicBoolean() // this stream failed: its show thread stops too (was left running)
        try {
            TapoStream(ip, creds, hd = true).use { s ->
                s.connect()
                FFmpegFrameGrabber(AudioTap(s, speaker?.let { sp -> TsAudio { b, off, len -> if (sound) sp.play(b, off, len) } }), 0).apply {
                    format = "mpegts"
                    pixelFormat = avutil.AV_PIX_FMT_BGRA
                    // live: start fast. The unknown 0x90 sound track makes FFmpeg read up to probesize (5 MB = minutes at VGA).
                    // Don't let FFmpeg study the stream first: Tapo's unknown 0x90 sound track keeps it reading to probesize,
                    // and a quiet camera sends only ~13 kB/s (200 kB took 15 s). The decoder learns the size from the first frame.
                    setOption("analyzeduration", "0")
                    setOption("probesize", "32")
                    setOption("fflags", "nobuffer")
                    setVideoOption("thread_type", "slice") // frame threads hold back one frame per thread = live picture lags
                }.use { g ->
                    log("$name connected")
                    g.startUnsafe() // start() holds one lock for ALL grabbers → cameras would come up one after the other
                    log("$name probe done ${g.imageWidth}x${g.imageHeight} ${g.frameRate} fps")
                    val q = java.util.concurrent.LinkedBlockingDeque<Pair<ImageBitmap, Long>>()
                    Thread { show(q) { alive() && !ended.get() } }.apply { isDaemon = true }.start()
                    var first = true
                    var n = 0; var maxGap = 0L; var prev = System.nanoTime(); var since = prev; var slow = 0
                    while (alive()) {
                        val f = g.grabImage() ?: throw java.io.IOException("stream ended")
                        val now = System.nanoTime() // shortcut: timing log while we hunt the choppy picture (chat 8)
                        val gap = (now - prev) / 1_000_000; prev = now; n++; maxGap = maxOf(maxGap, gap); if (gap > 80) slow++
                        if (now - since > 10_000_000_000) { log("$name ${n / 10} fps, max gap $maxGap ms, $slow gaps > 80 ms"); n = 0; maxGap = 0; slow = 0; since = now }
                        if (q.size > 25) q.pollFirst() // more than 1 s behind: drop the oldest, live must stay live
                        q.offer(f.toImage() to f.timestamp)
                        error.value = null
                        if (first) { downSince = 0L; everOk = true }
                        if (first) { first = false; log("$name first frame ${f.imageWidth}x${f.imageHeight}") }
                    }
                }
            }
        } finally {
            ended.set(true)
            speaker?.close()
        }
    }

    /**
     * Shows the decoded frames at an even pace (their own time stamps), with ~6 frames (~¼ s) in hand. Wi-Fi delivers them in clumps
     * (gaps up to 124 ms on CAMERA 2, 300–500 ms on CAMERA 1, measured chat 8); showing each one the moment it was decoded made the picture choppy.
     */
    private fun show(q: java.util.concurrent.LinkedBlockingDeque<Pair<ImageBitmap, Long>>, alive: () -> Boolean) {
        var prevTs = -1L
        var due = System.nanoTime()
        while (alive()) {
            if (q.isEmpty()) { // ran dry: wait until 6 frames (~¼ s) are in hand (max 600 ms), then go on smoothly from now
                val t = System.nanoTime()
                while (alive() && q.size < 6 && System.nanoTime() - t < 600_000_000) Thread.sleep(5)
                due = System.nanoTime()
            }
            val (img, ts) = q.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            var step = if (prevTs < 0) 0L else ((ts - prevTs) * 1000).let { if (it in 10_000_000..200_000_000) it else 40_000_000L }
            if (q.size > 10) step = step * 3 / 4 // fallen behind: catch up a little so live stays live
            prevTs = ts
            due += step
            val wait = due - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) else if (wait < -200_000_000) due = System.nanoTime()
            if (!alive()) break // a newer stream owns lastFrame now
            frame.value = img
            val t = ms()
            if (lastFrame > 0) {
                val gap = t - lastFrame
                if (gap > 300) log("gap ${tagOf(name)} $gap") // measuring, like the TV's `gap` log: pauses where frames are SHOWN
                // the picture stood still > 1 s and moves again = it jerked: 3 s yellow flash, no reconnect, not counted
                // (boss 2026-11-30); a new stream pauses now and then in its first 6 s
                if (gap > 1_000 && t - firstFrame > 6_000 && !stalled.value) { log("jerk $name"); stalledAt = t; stalled.value = true }
            } else firstFrame = t
            lastFrame = t
            val now = System.nanoTime() // shortcut: timing log (chat 8) — remove once the boss says it's smooth
            val gap = (now - shownAt) / 1_000_000; shownAt = now; shown++; if (gap > 60) late++
            if (now - shownSince > 10_000_000_000) { log("$name SHOWN ${shown / 10} fps, $late gaps > 60 ms"); shown = 0; late = 0; shownSince = now }
        }
    }
    private var shownAt = 0L; private var shown = 0; private var late = 0; private var shownSince = System.nanoTime()

    fun move(x: Int, y: Int): Boolean {
        Thread { runCatching { control.move(x, y) }.onFailure { e -> error.value = "PTZ: ${e.message}" } }.start()
        return true
    }

    fun release() { on = false; gen++ }
}

/** An FFmpeg BGRA frame → a Compose picture (copied: FFmpeg reuses its buffer for the next frame). */
internal fun org.bytedeco.javacv.Frame.toImage(): ImageBitmap {
    val bytes = ByteArray(imageStride * imageHeight)
    (image[0] as ByteBuffer).duplicate().apply { rewind() }.let { it.get(bytes, 0, minOf(bytes.size, it.remaining())) }
    return Bitmap().apply {
        installPixels(ImageInfo(imageWidth, imageHeight, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), bytes, imageStride)
    }.asComposeImageBitmap()
}

private fun savedCreds(p: Preferences): Creds? {
    val md5 = p.get("md5u", null) ?: return null
    val sha = p.get("sha256u", null) ?: return null
    return Creds(md5, sha)
}

private fun askPassword(p: Preferences): Creds? {
    val field = JPasswordField(24)
    val ok = JOptionPane.showConfirmDialog(null, arrayOf("Tapo account password:", field), "TapoATV",
        JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
    val pw = String(field.password)
    if (ok != JOptionPane.OK_OPTION || pw.isEmpty()) return null
    val c = Creds(TapoCrypto.md5u(pw), TapoCrypto.sha256u(pw))
    p.put("md5u", c.md5u)
    p.put("sha256u", c.sha256u)
    return c
}
