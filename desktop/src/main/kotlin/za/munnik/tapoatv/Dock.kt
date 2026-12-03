package za.munnik.tapoatv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.image.BufferedImage
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlinx.coroutines.delay
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber

/** Where the PC keeps screenshots and videos (boss 2026-11-25). shortcut: a Pictures folder moved to OneDrive is not followed. */
val PICS = File(System.getProperty("user.home"), "Pictures/TapoATV")
val VIDS = File(System.getProperty("user.home"), "Videos/TapoATV")
private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
private val SHOWN = DateTimeFormatter.ofPattern("EEE d MMM  HH:mm:ss", Locale.US)
private val PANEL_BG = Color(0xFF202124)
private val TILE = Color(0xFF2E2F32)
private val BLUE_D = Color(0xFF1E88E5)
private val GREY_D = Color(0xFFB0BEC5)

class SideRow(val text: String, val sub: String? = null, val thumb: ImageBitmap? = null)

/** One right-hand list panel (same look as the recordings panel), shared by Neighbours, Positions and Saved. */
class Side {
    val shown = mutableStateOf(false)
    val title = mutableStateOf("")
    val hints = mutableStateOf(listOf<Pair<String, String>>())
    val rows = mutableStateOf(listOf<SideRow>())
    val sel = mutableStateOf(0)
    val typing = mutableStateOf<String?>(null) // a name being typed (Positions); null = no name box
    var hint = "" // grey suggestion in an empty name box; Enter on an empty box uses it
    var pick: (Int) -> Unit = {}
    var hold: (Int) -> Unit = {}
    var done: (String) -> Unit = {}
    var back: () -> Unit = { shown.value = false }

    fun enter() { val t = typing.value; if (t != null) done(t.trim().ifEmpty { hint }.take(30)) else pick(sel.value) }

    /** Every key except Enter (Desktop.kt sorts short / held Enter). */
    fun key(e: KeyEvent): Boolean {
        val t = typing.value
        when (e.key) {
            Key.Escape -> back()
            Key.DirectionUp -> if (t == null) sel.value = maxOf(0, sel.value - 1)
            Key.DirectionDown -> if (t == null) sel.value = minOf(rows.value.size - 1, sel.value + 1)
            Key.Backspace -> if (t != null) typing.value = t.dropLast(1) else back()
            else -> { val ch = e.utf16CodePoint; if (t != null && ch >= 32 && t.length < 30) typing.value = t + ch.toChar() else return false }
        }
        return true
    }

    fun list(title: String, hints: List<Pair<String, String>>, rows: List<SideRow>, back: () -> Unit, hold: (Int) -> Unit = {}, pick: (Int) -> Unit) {
        this.title.value = title; this.hints.value = hints; this.rows.value = rows
        sel.value = 0; typing.value = null; this.back = back; this.hold = hold; this.pick = pick; shown.value = true
    }
}

/** Every dock button, in dock order (keys saved in prefs dock_favs — the same keys as the TV). */
private val ALL = listOf("shot", "rec", "zoom", "quality", "mic", "pos", "saved", "reboot")

/**
 * The dock on a big camera — hold Enter (TV: hold OK) or right-click. It shows the boss's favourites (max 4, per device, prefs
 * dock_favs) + More = a list of every button: Enter / click = do it, hold Enter / right-click = ★ into the dock (boss 2026-12-03).
 * Same buttons and rules as the TV dock (README "Dock", "Saved positions v3", "Saved files gallery", "CHAT 16").
 */
class Dock(
    private val prefs: java.util.prefs.Preferences,
    private val busy: (String?) -> Unit,
    private val sayFor: (String, Long) -> Unit, // a note in the status card for that many ms
    private val zoom: () -> Unit, // the big picture to 2× (Desktop.kt Zoom)
    private val playFile: (File, Clip, String) -> Unit,
) {
    private val favs = mutableStateOf(prefs.get("dock_favs", null)?.split(',')?.filter { it in ALL } ?: listOf("shot", "rec", "zoom", "pos"))

    /** What the dock shows: the favourites, then More. */
    fun row() = favs.value + "more"

    /** A button's icon file + words. */
    fun look(k: String, c: Cam): Pair<String, String> = when (k) {
        "shot" -> "ic_dock_shot.xml" to "Screenshot"
        "rec" -> "ic_dock_rec.xml" to if (c.recAt.value != 0L) "Stop" else "Record"
        "zoom" -> "ic_dock_zoom.xml" to "Zoom"
        "quality" -> "ic_dock_quality.xml" to "Quality ${quality.value?.let(::resLabel) ?: "…"}"
        "mic" -> (if (micMuted.value == true) "ic_dock_mic_off.xml" else "ic_dock_mic.xml") to when (micMuted.value) { true -> "Mic off"; false -> "Mic on"; null -> "Mic …" }
        "pos" -> "ic_dock_pos.xml" to "Positions"
        "saved" -> "ic_dock_saved.xml" to "Saved"
        "reboot" -> "ic_dock_reboot.xml" to "Reboot"
        else -> "ic_dock_more.xml" to "More"
    }
    val shown = mutableStateOf(false)
    val sel = mutableStateOf(0)
    val asking = mutableStateOf(false) // the dock shows "Reboot C1?  [Cancel] [Yes, reboot]" instead of its buttons
    val askSel = mutableStateOf(0) // 0 = Cancel (first: a reboot can't be undone), 1 = Yes
    val side = Side()
    val photo = mutableStateOf<Pair<ImageBitmap, String>?>(null) // a saved photo filling the screen
    val micMuted = mutableStateOf<Boolean?>(null)
    val quality = mutableStateOf<String?>(null) // the camera's HD resolution, "1920*1080"; null = not known (yet)
    var cam: Cam? = null

    private fun say(s: String, ms: Long = 2_500) = sayFor(s, ms)

    fun open(c: Cam) {
        cam = c; sel.value = 0; asking.value = false; shown.value = true; micMuted.value = null; quality.value = null
        bg { val m = runCatching { c.control.micMuted() }.getOrNull(); ui { micMuted.value = m } } // the camera's own setting, asked fresh
        bg { val q = runCatching { c.control.resolutions().first }.getOrNull(); ui { quality.value = q } }
    }

    fun key(k: Key): Boolean {
        val s = if (asking.value) askSel else sel
        when (k) {
            Key.DirectionLeft -> s.value = maxOf(0, s.value - 1)
            Key.DirectionRight -> s.value = minOf(if (asking.value) 1 else row().size - 1, s.value + 1)
            Key.Escape, Key.Backspace -> { asking.value = false; shown.value = false } // TV: Back = cancel + close
            else -> return false
        }
        return true
    }

    fun doIt(i: Int = sel.value) {
        val c = cam ?: return
        if (asking.value) return answer(askSel.value == 1)
        val k = row().getOrNull(i) ?: return
        // "Are you sure?" IN the dock, never a pop-up over the picture (boss 2026-11-30); Cancel chosen first
        if (k == "reboot") { asking.value = true; askSel.value = 0; return }
        shown.value = false
        if (k == "more") more(c) else run(k, c)
    }

    private fun run(k: String, c: Cam) = when (k) {
        "shot" -> shot(c)
        "rec" -> if (c.recAt.value == 0L) startRec(c) else stopRec(c)
        "zoom" -> zoom()
        "quality" -> quality(c)
        "mic" -> mic(c)
        "pos" -> positions(c)
        else -> saved()
    }

    /** More: every button. Enter = do it (Reboot asks in the dock), hold = ★ in / out of the dock (max 4); Esc = back to the dock. */
    private fun more(c: Cam, at: Int = 0) {
        side.list("More", listOf("Enter" to "do it", "hold Enter" to "★ dock", "Esc" to "back"),
            ALL.map { SideRow((if (it in favs.value) "★   " else "☆   ") + look(it, c).second) },
            { side.shown.value = false; sel.value = row().lastIndex; shown.value = true },
            hold = { i -> star(ALL[i]); more(c, i) }) { i ->
            side.shown.value = false
            if (ALL[i] == "reboot") { shown.value = true; asking.value = true; askSel.value = 0 } else run(ALL[i], c)
        }
        side.sel.value = at
    }

    private fun star(k: String) {
        val f = favs.value
        favs.value = when {
            k in f -> f - k
            f.size >= 4 -> { say("The dock is full — hold Enter on a ★ to take one out first"); return }
            else -> ALL.filter { it in f || it == k } // keep dock order
        }
        prefs.put("dock_favs", favs.value.joinToString(","))
    }

    fun answer(yes: Boolean) {
        asking.value = false
        if (!yes) { sel.value = row().indexOf("reboot").takeIf { it >= 0 } ?: row().lastIndex; return } // back on Reboot (or More)
        shown.value = false
        cam?.let(::reboot)
    }

    /** Restarts the camera itself (TapoControl.reboot): its stream drops and the usual retry brings it back in about a minute. */
    private fun reboot(c: Cam) {
        val tag = tagOf(c.name)
        slow("Rebooting $tag…", { runCatching { c.control.reboot() }.exceptionOrNull() }) { err ->
            log("reboot $tag: ${err?.message ?: "ok"}")
            say(err?.let { "⚠  Reboot $tag: ${it.message}" } ?: "✓  $tag is restarting — back in about a minute", 6_000)
        }
    }

    private fun shot(c: Cam) {
        val img = c.frame.value ?: return say("⚠  No picture yet")
        bg {
            val r = runCatching {
                val a = img.toAwtImage()
                val p = Zoom.part(a.width, a.height) // zoomed: only the part on screen (boss 2026-12-03)
                val rgb = BufferedImage(p.width, p.height, BufferedImage.TYPE_INT_RGB).apply { graphics.drawImage(a, -p.x, -p.y, null) } // JPEG has no alpha
                PICS.mkdirs()
                ImageIO.write(rgb, "jpg", File(PICS, "${c.name}_${LocalDateTime.now().format(STAMP)}.jpg"))
            }
            ui { say(r.exceptionOrNull()?.let { "⚠  Screenshot: ${it.message}" } ?: "✓  Screenshot saved") }
        }
    }

    /** The camera's live TS is copied into the file as it arrives (TapoStream.tee, from the next key frame on), like the TV. */
    private fun startRec(c: Cam) {
        VIDS.mkdirs()
        TapoStream.tee[c.ip] = BufferedOutputStream(FileOutputStream(File(VIDS, "${c.name}_${LocalDateTime.now().format(STAMP)}.ts")))
        c.recAt.value = System.currentTimeMillis()
    }

    fun stopRec(c: Cam) {
        val o = TapoStream.tee.remove(c.ip) ?: return
        runCatching { synchronized(o) { o.close() } }
        val s = (System.currentTimeMillis() - c.recAt.value) / 1000
        c.recAt.value = 0L
        say("✓  Video saved  (%d:%02d)".format(s / 60, s % 60))
    }

    private fun mic(c: Cam) {
        val m = micMuted.value ?: return say("⚠  Mic: the camera did not answer")
        bg {
            val r = runCatching { c.control.setMicMuted(!m) }
            ui { say(r.exceptionOrNull()?.let { "⚠  Mic: ${it.message}" } ?: if (!m) "Mic off  ·  ${c.name}" else "Mic on  ·  ${c.name}") }
        }
    }

    // Neighbours button REMOVED (boss 2026-12-01: "steek weg"): events never enlarge any more, so it did nothing. The old
    // code (tick list, prefs near_<ip> both ways + sync) is in git before this change, in Dock.kt neighbours().

    // ---------- Quality (boss 2026-12-03, resolution only): the CAMERA's own HD resolution ----------
    // List = what this camera can do, ✓ on the one it uses now. Changes the camera itself (Tapo app + hub recordings too);
    // our stream is then opened again so the new size shows.
    private fun quality(c: Cam) {
        val tag = tagOf(c.name)
        slow("Loading $tag quality…", { c.control.resolutions() }) { (now, can) ->
            side.list("$tag · quality", listOf("Enter" to "choose", "Esc" to "back"),
                can.map { SideRow((if (it == now) "✓   " else "      ") + resLabel(it)) }, { side.shown.value = false; shown.value = true }) { i ->
                side.shown.value = false
                if (can[i] == now) say("$tag is already ${resLabel(now)}")
                else slow("Setting $tag to ${resLabel(can[i])}…", { c.control.setResolution(can[i]) }) {
                    log("quality $tag ${resLabel(can[i])}: ok")
                    quality.value = can[i]
                    say("✓  $tag is now ${resLabel(can[i])}")
                    c.play()
                }
            }
            side.sel.value = maxOf(0, can.indexOf(now))
        }
    }

    // ---------- Positions: PTZ presets stored ON the camera (the Tapo app shows the same list) ----------
    private fun positions(c: Cam) = slow("Loading positions…", { c.control.presets() }) { list -> posList(c, list) }

    private fun posList(c: Cam, list: List<Pair<String, String>>) {
        side.list("${c.name} · positions", listOf("Enter" to "go there", "hold Enter" to "change", "Esc" to "close"),
            listOf(SideRow("+  Save this view as a new position")) + list.map { SideRow(it.second) }, { side.shown.value = false },
            hold = { i -> list.getOrNull(i - 1)?.let { edit(c, it, list) } }) { i ->
            if (i == 0) askName("Position ${list.size + 1}", { posList(c, list) }) { n -> work(c, "Saving position…") { c.control.savePreset(n) } }
            else list.getOrNull(i - 1)?.let { goTo(c, it) }
        }
    }

    /** TV v3: the panel closes, "Going to …" card, then the camera turns. shortcut: 5 s = a guess at a turn (no "arrived" signal). */
    private fun goTo(c: Cam, p: Pair<String, String>) {
        side.shown.value = false
        busy("Going to ${p.second}…")
        bg {
            val r = runCatching { c.control.gotoPreset(p.first) }
            Thread.sleep(5_000)
            ui { busy(null); r.onFailure { say("⚠  ${p.second}: ${it.message}") } }
        }
    }

    private fun edit(c: Cam, p: Pair<String, String>, list: List<Pair<String, String>>) {
        side.list(p.second, listOf("Enter" to "do it", "Esc" to "back"),
            listOf("Rename", "Move it to where the camera points now", "Delete").map { SideRow(it) }, { posList(c, list) }) { i ->
            when (i) {
                // no rename call exists: turn to the old spot (fixed 8 s, no "arrived" signal), save under the new name, delete the old
                0 -> askName(p.second, { edit(c, p, list) }) { n ->
                    work(c, "Renaming…") { c.control.gotoPreset(p.first); Thread.sleep(8_000); c.control.savePreset(n); c.control.deletePreset(p.first) }
                }
                1 -> work(c, "Saving position…") { c.control.savePreset(p.second); c.control.deletePreset(p.first) }
                2 -> side.list("Delete ${p.second}?", listOf("Enter" to "do it", "Esc" to "back"), // Cancel first: a stray Enter deletes nothing
                    listOf(SideRow("Cancel"), SideRow("Delete it  (the Tapo app loses it too)")), { edit(c, p, list) }) { j ->
                    if (j == 1) work(c, "Deleting…") { c.control.deletePreset(p.first) } else edit(c, p, list)
                }
            }
        }
    }

    private fun askName(suggest: String, back: () -> Unit, done: (String) -> Unit) {
        side.list("Name", listOf("type" to "a name", "Enter" to "save", "Esc" to "back"), emptyList(), back) {}
        side.hint = suggest
        side.typing.value = ""
        side.done = done
    }

    /** Camera work with the spinner card (min 2.5 s), then a note and the fresh positions list. */
    private fun work(c: Cam, msg: String, job: () -> Unit) {
        side.typing.value = null
        side.shown.value = false
        slow(msg, job) { say("✓  Done"); positions(c) }
    }

    // ---------- Saved: screenshots + videos on this PC, newest first ----------
    fun saved() = slow<List<Pair<File, Look>>>("Loading saved files…", {
        (PICS.listFiles().orEmpty().toList() + VIDS.listFiles().orEmpty().toList()).filter { f: File -> f.extension == "jpg" || f.extension == "ts" }
            .sortedByDescending { f: File -> f.lastModified() }.map { f: File -> f to look(f) }
    }) { files -> savedList(files) }

    private class Look(val thumb: ImageBitmap?, val seconds: Long)

    /** Thumbnail (+ length for a video). shortcut: all at once — fine for tens of files, slow for hundreds. */
    private fun look(f: File): Look = runCatching {
        if (f.extension == "jpg") Look(ImageIO.read(f)?.let { scaled(it) }, 0)
        else FFmpegFrameGrabber(f).apply { pixelFormat = avutil.AV_PIX_FMT_BGRA; imageWidth = 320; imageHeight = 180 }.use { g ->
            g.start()
            Look(g.grabImage()?.toImage(), g.lengthInTime / 1_000_000)
        }
    }.getOrDefault(Look(null, 0))

    private fun scaled(i: BufferedImage) = BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB).apply {
        createGraphics().apply { setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(i, 0, 0, 320, 180, null); dispose() }
    }.toComposeImageBitmap()

    /** "CAMERA 1_2026-11-25_19-30-00.jpg" → ("CAMERA 1", filmed time); the file time if the name is not ours. */
    private fun named(f: File): Pair<String, LocalDateTime> {
        val cam = f.nameWithoutExtension.substringBeforeLast('_').substringBeforeLast('_')
        val t = runCatching { LocalDateTime.parse(f.nameWithoutExtension.removePrefix("${cam}_"), STAMP) }
            .getOrElse { LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(f.lastModified()), java.time.ZoneId.systemDefault()) }
        return cam to t
    }

    private fun savedList(files: List<Pair<File, Look>>, at: Int = 0) {
        val mb = files.sumOf { it.first.length() } / 1048576.0
        side.list("Saved · ${files.size} · %.1f MB".format(mb), listOf("Enter" to "open", "hold Enter" to "delete", "Esc" to "close"),
            files.map { (f, l) ->
                val (cam, t) = named(f)
                val what = if (f.extension == "jpg") "photo" else "video · %d:%02d".format(l.seconds / 60, l.seconds % 60)
                SideRow("$cam  ·  ${t.format(SHOWN)}", "$what  ·  %.1f MB".format(f.length() / 1048576.0), l.thumb)
            }.ifEmpty { listOf(SideRow("Nothing saved yet")) }, { side.shown.value = false },
            hold = { i -> files.getOrNull(i)?.let { (f, _) -> askDelete(f, files, i) } }) { i ->
            val (f, l) = files.getOrNull(i) ?: return@list
            val (cam, t) = named(f)
            if (f.extension == "jpg") bg { val img = runCatching { ImageIO.read(f).toComposeImageBitmap() }.getOrNull(); ui { if (img != null) photo.value = img to "$cam  ·  ${t.format(SHOWN)}" } }
            else {
                side.shown.value = false
                val start = t.atZone(java.time.ZoneId.systemDefault()).toEpochSecond()
                playFile(f, Clip("", "", start, start + maxOf(1, l.seconds)), cam)
            }
        }
        side.sel.value = at.coerceIn(0, maxOf(0, files.size - 1))
    }

    private fun askDelete(f: File, files: List<Pair<File, Look>>, i: Int) {
        val (cam, t) = named(f)
        side.list(if (f.extension == "jpg") "Delete this photo?" else "Delete this video?", listOf("Enter" to "do it", "Esc" to "back"),
            listOf(SideRow("Cancel"), SideRow("Delete it  ($cam, ${t.format(SHOWN)})")), { savedList(files, i) }) { j ->
            if (j == 1) { f.delete(); savedList(files.filterNot { it.first == f }, i) } else savedList(files, i)
        }
    }

    /** Spinner card at least 2.5 s (boss's rule), [job] on a background thread, then [then] on the UI thread. */
    private fun <T> slow(msg: String, job: () -> T, then: (T) -> Unit) {
        busy(msg)
        val at = System.currentTimeMillis()
        bg {
            val r = runCatching(job)
            Thread.sleep(maxOf(0, 2_500 - (System.currentTimeMillis() - at)))
            ui { busy(null); r.onFailure { say("⚠  ${it.message}") }.onSuccess(then) }
        }
    }
}

private fun bg(f: () -> Unit) = Thread(f).apply { isDaemon = true }.start()
private fun ui(f: () -> Unit) = SwingUtilities.invokeLater(f)

/** The dock bar: floating card bottom-centre, same look as the recording bar; the chosen button is filled blue (TV v3). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DockBar(d: Dock, c: Cam, m: Modifier) {
    AnimatedVisibility(d.shown.value, m.padding(bottom = 24.dp), enter = fadeIn(), exit = fadeOut()) {
        Column(Modifier.background(PANEL_BG.copy(alpha = 0.95f), RoundedCornerShape(16.dp)).border(1.dp, BLUE_D.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(horizontal = 20.dp, vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val asking = d.asking.value
            val buttons = if (asking) listOf(null to "Cancel", null to "Yes, reboot") else d.row().map { d.look(it, c) }
            val chosen = if (asking) d.askSel.value else d.sel.value
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) { // PC: smaller than the TV (boss 2026-11-25: mouse)
                if (asking) BasicText("Reboot ${tagOf(c.name)}?  The picture is gone for about a minute.   ", style = TextStyle(Color.White, 18.sp))
                buttons.forEachIndexed { i, (icon, text) ->
                    Row(Modifier.background(if (i == chosen) BLUE_D else TILE, RoundedCornerShape(10.dp))
                        .combinedClickable { if (asking) { d.askSel.value = i; d.answer(i == 1) } else { d.sel.value = i; d.doIt(i) } }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (icon != null) {
                            Image(painterResource(icon), null, Modifier.size(24.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        BasicText(text, style = TextStyle(Color.White, 18.sp))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Hints("◀ ▶" to "choose", "Enter" to "do it", "Esc" to if (asking) "cancel" else "close", size = 15) // in step with the smaller PC buttons
        }
    }
}

/** The shared right-hand panel (500dp, #202124) — rows like the recording cards; right-click = hold Enter. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SidePanel(s: Side, m: Modifier) {
    AnimatedVisibility(s.shown.value, m.fillMaxHeight(), enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut()) {
        Column(Modifier.width(500.dp).fillMaxHeight().background(PANEL_BG).padding(24.dp)) {
            BasicText(s.title.value, style = TextStyle(Color.White, 28.sp))
            Spacer(Modifier.height(8.dp))
            Hints(*s.hints.value.toTypedArray())
            Spacer(Modifier.height(12.dp))
            s.typing.value?.let { t ->
                Box(Modifier.fillMaxWidth().background(TILE, RoundedCornerShape(12.dp)).border(3.dp, BLUE_D, RoundedCornerShape(12.dp)).padding(14.dp)) {
                    BasicText(if (t.isEmpty()) s.hint else "$t|", style = TextStyle(if (t.isEmpty()) GREY_D else Color.White, 26.sp))
                }
            }
            val state = rememberLazyListState()
            LaunchedEffect(s.sel.value, s.rows.value) {
                val i = s.sel.value
                val vis = state.layoutInfo.visibleItemsInfo
                if (vis.isNotEmpty() && (i <= vis.first().index || i >= vis.last().index)) state.animateScrollToItem(maxOf(0, i - 1))
            }
            LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(s.rows.value) { i, r ->
                    val shape = RoundedCornerShape(14.dp)
                    Row(Modifier.fillMaxWidth().background(TILE, shape).then(if (i == s.sel.value && s.typing.value == null) Modifier.border(3.dp, BLUE_D, shape) else Modifier)
                        .combinedClickable(onLongClick = { s.sel.value = i; s.hold(i) }) { s.sel.value = i; s.pick(i) }
                        .rightClick { s.sel.value = i; s.hold(i) }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (r.thumb != null || r.sub != null) {
                            Box(Modifier.size(160.dp, 90.dp).background(Color(0xFF222222))) { r.thumb?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
                            Spacer(Modifier.width(14.dp))
                        }
                        Column {
                            BasicText(r.text, style = TextStyle(Color.White, 24.sp))
                            r.sub?.let { BasicText(it, Modifier.padding(top = 4.dp), TextStyle(GREY_D, 20.sp)) }
                        }
                    }
                }
            }
        }
    }
}

/** A saved photo over the whole window; Esc = back to the list. */
@Composable
fun PhotoView(p: Pair<ImageBitmap, String>) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Image(p.first, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp).background(PANEL_BG.copy(alpha = 0.95f), RoundedCornerShape(16.dp))
            .padding(horizontal = 24.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText("${p.second}     ", style = TextStyle(Color.White, 26.sp))
            Hints("Esc" to "saved files")
        }
    }
}

/** Red "● REC m:ss" pill top-right while a camera is being recorded (TV). */
@Composable
fun RecPill(c: Cam, m: Modifier) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(c.recAt.value) { while (true) { now = System.currentTimeMillis(); delay(500) } }
    val s = maxOf(0, (now - c.recAt.value) / 1000)
    BasicText("●  REC  %d:%02d".format(s / 60, s % 60), m.padding(16.dp).background(Color(0xFFE53935), RoundedCornerShape(50))
        .padding(horizontal = 16.dp, vertical = 6.dp), TextStyle(Color.White, 22.sp))
}

/** Right mouse button = the TV's "hold OK". */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
fun Modifier.rightClick(f: () -> Unit) = onPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press) { e ->
    if (e.buttons.isSecondaryPressed) f()
}
