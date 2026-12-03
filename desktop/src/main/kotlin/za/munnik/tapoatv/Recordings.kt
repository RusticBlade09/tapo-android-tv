package za.munnik.tapoatv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import java.util.prefs.Preferences
import javax.swing.SwingUtilities
import kotlin.concurrent.withLock
import kotlin.math.abs
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.javacv.FFmpegFrameGrabber

/** The H500 HomeBase: its IP (media on 8800) + its control session (shared with the event poll; call() is synchronized). */
class Hub(val ip: String, val control: TapoControl)

private val PANEL = Color(0xFF202124) // the TV panel's colours (the box's own Settings panel)
private val CARD2 = Color(0xFF2E2F32)
private val KEYCAP = Color(0xFF3C4043)
private val GREY = Color(0xFFB0BEC5)
private val BLUE_ = Color(0xFF1E88E5)
private val ICONS = mapOf(6 to "ic_ev_person.xml", 9 to "ic_ev_pet.xml", 8 to "ic_ev_vehicle.xml",
    2 to "ic_ev_motion.xml", 4 to "ic_ev_line.xml", 19 to "ic_ev_tamper.xml")
private val HHMMSS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
private val ZONE: ZoneId = ZoneId.systemDefault()

/**
 * The right-hand recordings panel for the camera shown big — the TV's RecordingsPanel on the PC: date row (◀ ▶ = day),
 * sort row (newest / oldest first, remembered), cards with thumbnail + time + length + event icons + "Last watched".
 * Enter / click on a card plays it full screen with the recording bar. Everything comes from the H500 HomeBase.
 * Not on the PC yet (TV has them): hold OK = save the recording to the device, double OK = newest recording.
 */
class Recordings(private val prefs: Preferences, private val creds: Creds, private val busy: (String?) -> Unit) {
    class Item(val clip: Clip, val codes: List<Int>)

    @Volatile var hub: Hub? = null
    val shown = mutableStateOf(false) // panel on screen
    val title = mutableStateOf("")
    val day = mutableStateOf(LocalDate.now())
    val items = mutableStateOf<List<Item>>(emptyList())
    val sel = mutableStateOf(0) // -2 = date row, -1 = sort row, 0… = card
    val oldestFirst = mutableStateOf(prefs.getBoolean("sort_oldest", false))
    val thumbs = mutableStateMapOf<String, ImageBitmap?>() // shortcut: memory only, reload after a restart (like the TV)
    val playing = mutableStateOf<ClipPlayer?>(null)
    private val pending = HashSet<String>()
    private val bg = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } } // hub lists
    private val media = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } } // the hub allows ONE media session
    private var gen = 0 // bumped on reload / close: late answers and queued thumbnails are dropped
    private var opening = false
    private var camName = ""
    private var camMac = ""
    private var mute: (Boolean) -> Unit = {}

    val isOpen get() = opening || shown.value

    /** Enter in full-screen live: "Loading recordings…" (at least 2.5 s, boss's rule), then the panel slides in. */
    fun open(name: String, mac: String, muteLive: (Boolean) -> Unit) {
        camName = name; camMac = mac; mute = muteLive
        day.value = LocalDate.now()
        opening = true
        val at = System.currentTimeMillis()
        busy("Loading recordings…")
        load(remember = true) {
            val g = gen
            later(2_500 - (System.currentTimeMillis() - at)) {
                if (g == gen && opening) { opening = false; busy(null); shown.value = true }
            }
        }
    }

    fun close() {
        if (!isOpen) return
        gen++
        if (opening) { opening = false; busy(null) }
        shown.value = false
    }

    /** Leaving full screen: panel and recording both go. */
    fun closeAll() { close(); stop() }

    /** Back to live from a recording. */
    fun stop() {
        val p = playing.value ?: return
        p.stop()
        playing.value = null
        busy(null)
        mute(false)
    }

    /** [remember] = just opened: show the day of this camera's last-watched clip instead of today (TV does the same). */
    private fun load(remember: Boolean = false, then: () -> Unit = {}) {
        val g = ++gen
        title.value = "$camName · recordings"
        items.value = emptyList()
        val h = hub ?: run { title.value = "No HomeBase found on the network"; sel.value = -2; then(); return }
        val asked = day.value
        bg.execute {
            val r = runCatching {
                val e = entry(h)
                val dev = e.getString("device_id")
                val mac = e.optString("mac")
                val watched = watchedStart(dev)
                val d = if (remember && watched > 0) dayOf(watched) else asked
                val from = d.atStartOfDay(ZONE).toEpochSecond()
                val to = minOf(from + 86_399, System.currentTimeMillis() / 1000)
                val clips = h.control.clips(dev, mac, from, to)
                val events = runCatching { h.control.detections(dev, mac, from, to) }.onFailure { log("detections: $it") }.getOrDefault(emptyList())
                log("recordings ${d}: ${clips.size} clips, ${events.size} detections")
                // a detection belongs to the clip that starts in the same second (±2 s)
                Triple(d, watched, clips.map { c ->
                    Item(c, events.filter { abs(it.first - c.start) <= 2 }.minByOrNull { abs(it.first - c.start) }?.second.orEmpty())
                })
            }
            SwingUtilities.invokeLater {
                if (g != gen) return@invokeLater
                r.onFailure { title.value = "Recordings: ${it.message}"; sel.value = -2; log("recordings: $it") }
                r.onSuccess { (d, watched, list) ->
                    day.value = d
                    items.value = if (oldestFirst.value) list.reversed() else list // the hub list comes newest first
                    sel.value = if (list.isEmpty()) -2 else items.value.indexOfFirst { it.clip.start == watched }.coerceAtLeast(0)
                    if (list.isEmpty()) title.value = "$camName · no recordings this day"
                }
                then()
            }
        }
    }

    /** The camera in the hub's list: its own MAC finds it; the name is a fallback. */
    private fun entry(h: Hub): org.json.JSONObject {
        val norm = { s: String -> s.uppercase().filter { it.isLetterOrDigit() } }
        return h.control.hubCameras().let { all ->
            all.firstOrNull { norm(it.optString("mac")) == norm(camMac) } ?: all.firstOrNull { it.optString("alias") == camName }
        } ?: throw IOException("this camera does not record to the HomeBase")
    }

    fun changeDay(by: Long) {
        val d = day.value.plusDays(by)
        if (d.isAfter(LocalDate.now())) return
        day.value = d
        load()
    }

    fun flipSort() {
        oldestFirst.value = !oldestFirst.value
        prefs.putBoolean("sort_oldest", oldestFirst.value)
        sync?.changed("sort_oldest", oldestFirst.value.toString())
        items.value = items.value.reversed()
        if (sel.value >= 0) sel.value = items.value.size - 1 - sel.value
    }

    /** Keys while the panel is open (or loading). */
    fun panelKey(k: Key): Boolean {
        if (opening) { if (k == Key.Escape || k == Key.Backspace) close(); return true }
        val s = sel.value
        val n = items.value.size
        when (k) {
            Key.Escape, Key.Backspace -> close()
            Key.DirectionUp -> sel.value = maxOf(-2, s - 1)
            Key.DirectionDown -> if (s < -1 || s + 1 < n) sel.value = s + 1
            Key.DirectionLeft, Key.DirectionRight -> if (s == -1) flipSort() else changeDay(if (k == Key.DirectionLeft) -1 else 1)
            Key.Enter, Key.NumPadEnter, Key.Spacebar -> when {
                s == -1 -> flipSort()
                s >= 0 -> items.value.getOrNull(s)?.let { play(it.clip) }
            }
            else -> return false
        }
        return true
    }

    /** Asked by a card when it shows (only cards on screen ask, like the TV): first picture of the clip's first 2 s. */
    fun thumb(c: Clip) {
        val key = "${c.devId}-${c.start}"
        val ip = hub?.ip ?: return
        if (thumbs.containsKey(key) || !pending.add(key)) return
        val g = gen
        media.execute {
            if (g != gen) { SwingUtilities.invokeLater { pending.remove(key) }; return@execute }
            val img = runCatching {
                firstFrame(TapoStream(ip, creds, true, c.copy(end = c.start + 2)).use { it.connect(); it.readBytes() })
            }.onFailure { log("thumbnail: $it") }.getOrNull()
            SwingUtilities.invokeLater { thumbs[key] = img; pending.remove(key) }
        }
    }

    /** Plays a clip full screen (marks it last watched). Download queued on [media]: waits for a running thumbnail. */
    fun play(c: Clip) {
        val ip = hub?.ip ?: return
        prefs.putLong("watched_${c.devId}", c.start)
        prefs.putLong("watched_at_${c.devId}", System.currentTimeMillis())
        sync?.changed("watched_${c.devId}", c.start.toString())
        sync?.changed("watched_at_${c.devId}", prefs.getLong("watched_at_${c.devId}", 0).toString())
        close()
        stop()
        val data = ClipData()
        media.execute {
            runCatching {
                TapoStream(ip, creds, true, c).use { s ->
                    s.connect()
                    val b = ByteArray(64 shl 10)
                    var total = 0L
                    while (!data.cancelled) { val n = s.read(b, 0, b.size); if (n < 0) break; data.add(b, n); total += n }
                    // the hub can end a download without any video (busy / refused): say what it answered instead of FFmpeg's riddle
                    if (total == 0L && !data.cancelled) throw IOException("the HomeBase sent no video (${s.note.ifEmpty { "no answer" }})")
                }
            }.let { r -> // the H500's video port goes quiet for minutes after a download was cut off (README gotcha)
                data.finish(r.exceptionOrNull()?.let { e -> if (e.message?.contains("no reply") == true) IOException("the HomeBase is not answering — try again in a few minutes") else e })
            }
        }
        show(ClipPlayer(c, camName, data))
    }

    /** A video saved on this PC (dock → Saved): same player and bar. shortcut: Esc goes back to live, not to the saved list. */
    fun playFile(f: java.io.File, c: Clip, cam: String, muteLive: (Boolean) -> Unit) {
        close(); stop(); mute = muteLive
        show(ClipPlayer(c, cam, ClipData().apply { val b = f.readBytes(); add(b, b.size); finish(null) }))
    }

    private fun show(p: ClipPlayer) {
        playing.value = p
        mute(true) // live sound off while a recording plays (hub recordings are silent anyway)
        busy("Loading recording…")
        val at = System.currentTimeMillis()
        p.start()
        // TV rule: the card stays at least 2.5 s, then picture + bar appear together and play starts
        Thread {
            while (playing.value === p && (p.frame.value == null && p.error.value == null || System.currentTimeMillis() - at < 2_500)) Thread.sleep(50)
            SwingUtilities.invokeLater { if (playing.value === p) { busy(null); p.reveal() } }
        }.apply { isDaemon = true }.start()
    }

    /** Keys while a recording plays (TV: OK pause/play/replay, ◀ slower, ▶ normal, ▲ list, BACK live). */
    fun clipKey(k: Key): Boolean {
        val p = playing.value ?: return false
        val hidden = !p.barShown.value
        p.poke()
        when (k) {
            Key.Escape, Key.Backspace -> stop()
            Key.Spacebar, Key.Enter, Key.NumPadEnter -> p.pauseOrReplay()
            Key.DirectionLeft -> p.speed.value = if (p.speed.value == 1.0) 0.5 else 0.25
            Key.DirectionRight -> p.speed.value = 1.0
            Key.DirectionUp -> if (!hidden) open(camName, camMac, mute) // a hidden bar: the first ▲ only brings it back
            else -> return false
        }
        return true
    }

    fun watched(c: Clip) = watchedStart(c.devId) == c.start

    /** The last-watched clip's start, forgotten 10 min after it was watched (core stillWatched; same rule as the TV). */
    private fun watchedStart(dev: String) = if (stillWatched(prefs.getLong("watched_at_$dev", 0))) prefs.getLong("watched_$dev", 0) else 0L

    private fun dayOf(unix: Long): LocalDate = Instant.ofEpochSecond(unix).atZone(ZONE).toLocalDate()
}

/** Runs [f] on the UI thread after [ms]. */
private fun later(ms: Long, f: () -> Unit) {
    javax.swing.Timer(maxOf(1, ms).toInt()) { f() }.apply { isRepeats = false; start() }
}

/** First picture of a short TS (in memory) as a 320x180 thumbnail. */
private fun firstFrame(ts: ByteArray): ImageBitmap? =
    FFmpegFrameGrabber(ByteArrayInputStream(ts), 0).apply {
        format = "mpegts"; pixelFormat = avutil.AV_PIX_FMT_BGRA; imageWidth = 320; imageHeight = 180
    }.use { g -> g.startUnsafe(); g.grabImage()?.toImage() }

/**
 * A hub recording kept in memory while it downloads: playing starts at once, a pause can last as long as you like
 * (the hub never waits on us), and a replay needs no new download. Clips are a few MB.
 */
class ClipData {
    private val lock = ReentrantLock()
    private val more = lock.newCondition()
    private var buf = ByteArray(1 shl 20)
    private var size = 0
    private var done = false
    private var error: Throwable? = null
    @Volatile var cancelled = false

    fun add(b: ByteArray, n: Int) = lock.withLock {
        if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
        System.arraycopy(b, 0, buf, size, n)
        size += n
        more.signalAll()
    }

    fun finish(e: Throwable?) = lock.withLock { error = e; done = true; more.signalAll() }
    fun failure(): Throwable? = lock.withLock { error }

    /** A fresh read from the start (each play / replay has its own). */
    fun reader(): InputStream = object : InputStream() {
        private var pos = 0
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int = lock.withLock {
            while (pos >= size && !done && !cancelled) more.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (pos >= size) { error?.let { throw IOException(it.message, it) }; return -1 }
            val n = minOf(len, size - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            n
        }
    }
}

/**
 * Plays a [ClipData] with FFmpeg, paced by the frames' own time stamps (the hub may send faster than real time).
 * Holds on the first frame until [reveal]. Pause, ½× / ¼× slow-mo, replay at the end. Picture only.
 */
class ClipPlayer(val clip: Clip, val camName: String, private val data: ClipData) {
    val frame = mutableStateOf<ImageBitmap?>(null)
    val error = mutableStateOf<String?>(null)
    val posMs = mutableStateOf(0L)
    val paused = mutableStateOf(false)
    val ended = mutableStateOf(false)
    val speed = mutableStateOf(1.0)
    val revealed = mutableStateOf(false)
    val barShown = mutableStateOf(false)
    private var barAt = 0L
    @Volatile private var run = 0

    fun start() {
        val my = ++run
        ended.value = false
        Thread { decode(my) }.apply { isDaemon = true }.start()
    }

    fun reveal() { revealed.value = true; poke() }

    /** Shows the bar and hides it again 3 s after the last key (TV: pokeClipBar). */
    fun poke() {
        val at = System.currentTimeMillis().also { barAt = it }
        barShown.value = true
        later(3_000) { if (barAt == at && error.value == null) barShown.value = false }
    }

    fun pauseOrReplay() {
        if (ended.value) { paused.value = false; posMs.value = 0; start() } else paused.value = !paused.value
    }

    fun stop() { run++; data.cancelled = true }

    private fun decode(my: Int) {
        try {
            fun grabber(quick: Boolean) = FFmpegFrameGrabber(data.reader(), 0).apply {
                format = "mpegts"; pixelFormat = avutil.AV_PIX_FMT_BGRA
                // Quick start, same reason as live (the 0x90 sound track). Sometimes FFmpeg then finds NO stream in its first
                // bytes ("Did not find a video or audio stream", boss saw it 2026-11-22) → the clip is in memory anyway, so a
                // second try reads from the start with a normal look (up to 1 MB; a few seconds more while it downloads).
                if (quick) { setOption("analyzeduration", "0"); setOption("probesize", "32") }
                else { setOption("analyzeduration", "2000000"); setOption("probesize", "1000000") }
            }
            val quick = grabber(true)
            val started = try { quick.startUnsafe(); quick } catch (e: Exception) {
                log("clip quick start failed (${e.message?.take(60)}) → normal start")
                quick.close()
                grabber(false).also { it.startUnsafe() }
            }
            started.use { g ->
                var prevTs = Long.MIN_VALUE
                var at = 0L // µs into the clip
                var n = 0
                var last = System.nanoTime()
                while (run == my) {
                    if (paused.value || !revealed.value && frame.value != null) { Thread.sleep(30); last = System.nanoTime(); continue }
                    val f = g.grabImage() ?: break
                    // The first time stamps of a hub clip jump wildly (FFmpeg starts without studying the stream; seen 2026-11-22:
                    // the picture froze, clock "-1125:-52") → a step outside 0–1 s counts as one frame at 25 fps.
                    val step = if (prevTs == Long.MIN_VALUE) 0L else (f.timestamp - prevTs).let { if (it in 1..1_000_000) it else 40_000L }
                    if (n++ < 4) log("clip frame ts ${f.timestamp} step $step")
                    prevTs = f.timestamp
                    at += step
                    val wait = (step / speed.value * 1000).toLong() - (System.nanoTime() - last)
                    if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
                    frame.value = f.toImage()
                    posMs.value = at / 1000
                    last = System.nanoTime()
                }
            }
            if (run == my) { ended.value = true; poke() }
        } catch (e: Exception) {
            if (run == my) { log("recording: $e"); error.value = "Recording failed: ${(data.failure() ?: e).message}"; revealed.value = true; barShown.value = true }
        }
    }
}

/** The panel, docked right, slides in like the TV's (500dp, #202124). */
@Composable
fun RecordingsPanel(r: Recordings, m: Modifier) {
    AnimatedVisibility(r.shown.value, m.fillMaxHeight(),
        enter = slideInHorizontally { it } + fadeIn(), exit = slideOutHorizontally { it } + fadeOut()) {
        Column(Modifier.width(500.dp).fillMaxHeight().background(PANEL).padding(24.dp)) {
            BasicText(r.title.value, style = TextStyle(Color.White, 28.sp))
            Spacer(Modifier.height(8.dp))
            Hints("Enter" to "play", "◀ ▶" to "day", "Esc" to "close")
            Spacer(Modifier.height(12.dp))
            val dayText = r.day.value.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US))
            Row(Modifier.fillMaxWidth().rowLook(r.sel.value == -2), verticalAlignment = Alignment.CenterVertically) {
                BasicText("  ◀  ", Modifier.clickable { r.sel.value = -2; r.changeDay(-1) }, TextStyle(Color.White, 24.sp))
                BasicText(dayText, Modifier.weight(1f), TextStyle(Color.White, 24.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center))
                BasicText("  ▶  ", Modifier.clickable { r.sel.value = -2; r.changeDay(1) }, TextStyle(Color.White, 24.sp))
            }
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().rowLook(r.sel.value == -1).clickable { r.sel.value = -1; r.flipSort() }) {
                BasicText("◀   ${if (r.oldestFirst.value) "Oldest first" else "Newest first"}   ▶", Modifier.align(Alignment.Center),
                    TextStyle(Color.White, 24.sp))
            }
            Spacer(Modifier.height(12.dp))
            val state = rememberLazyListState()
            LaunchedEffect(r.sel.value, r.items.value) { // keep the chosen card on screen
                val s = r.sel.value
                val vis = state.layoutInfo.visibleItemsInfo
                if (s >= 0 && vis.isNotEmpty() && (s <= vis.first().index || s >= vis.last().index)) state.animateScrollToItem(maxOf(0, s - 1))
            }
            LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(r.items.value, key = { _, it -> it.clip.start }) { i, it -> ClipCard(r, it, i == r.sel.value) { r.sel.value = i; r.play(it.clip) } }
            }
        }
    }
}

private fun Modifier.rowLook(chosen: Boolean) =
    background(CARD2, RoundedCornerShape(12.dp)).then(if (chosen) Modifier.border(3.dp, BLUE_, RoundedCornerShape(12.dp)) else Modifier)
        .padding(vertical = 10.dp)

@Composable
private fun ClipCard(r: Recordings, it: Recordings.Item, chosen: Boolean, onClick: () -> Unit) {
    val c = it.clip
    val key = "${c.devId}-${c.start}"
    LaunchedEffect(key) { r.thumb(c) }
    Row(Modifier.fillMaxWidth().background(CARD2, RoundedCornerShape(14.dp))
        .then(if (chosen) Modifier.border(3.dp, BLUE_, RoundedCornerShape(14.dp)) else Modifier)
        .clickable(onClick = onClick).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(192.dp, 108.dp).background(Color(0xFF222222))) {
            r.thumbs[key]?.let { img -> Image(img, null, Modifier.size(192.dp, 108.dp), contentScale = ContentScale.Crop) }
        }
        Spacer(Modifier.width(16.dp))
        Column {
            BasicText(HHMMSS.format(Instant.ofEpochSecond(c.start).atZone(ZONE)), style = TextStyle(Color.White, 26.sp))
            val icons = it.codes.sortedDescending().mapNotNull { code -> ICONS[code] }
            if (icons.isNotEmpty()) Row(Modifier.padding(top = 6.dp)) {
                icons.forEach { f -> Image(painterResource(f), null, Modifier.size(30.dp)); Spacer(Modifier.width(10.dp)) }
            }
            // words only for events without an icon (the icons say the rest)
            val words = it.codes.filter { code -> code !in ICONS }.sortedDescending().joinToString(" + ") { code -> EVENT_NAMES[code] ?: "type $code" }
            BasicText("${c.end - c.start} s" + if (words.isEmpty()) "" else "  ·  $words", Modifier.padding(top = 4.dp), TextStyle(GREY, 20.sp))
            if (r.watched(c)) BasicText("Last watched", Modifier.padding(top = 6.dp).background(BLUE_, RoundedCornerShape(50))
                .padding(horizontal = 10.dp, vertical = 2.dp), TextStyle(Color.White, 20.sp))
        }
    }
}

/** The recording bar: floating card bottom-centre, hides 3 s after the last key (TV: clipBar v3). */
@Composable
fun RecordingBar(p: ClipPlayer, m: Modifier) {
    AnimatedVisibility(p.revealed.value && p.barShown.value, m.padding(bottom = 24.dp), enter = fadeIn(), exit = fadeOut()) {
        Column(Modifier.background(PANEL.copy(alpha = 0.95f), RoundedCornerShape(16.dp)).border(1.dp, BLUE_.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(horizontal = 28.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val state = when {
                p.error.value != null -> "⚠  ${p.error.value}"
                p.ended.value -> "■  Ended"
                p.paused.value -> "⏸  Paused"
                else -> "▶  Playing"
            }
            val speed = when (p.speed.value) { 0.5 -> "   ·   ½× slow-mo"; 0.25 -> "   ·   ¼× slow-mo"; else -> "" }
            val time = DateTimeFormatter.ofPattern("EEE d MMM  HH:mm:ss", Locale.US).format(Instant.ofEpochSecond(p.clip.start).atZone(ZONE))
            BasicText("$state   ·   ${p.camName}   ·   $time$speed", style = TextStyle(Color.White, 26.sp))
            // the hub's length: the clip is still downloading, so that's the only total we know
            val len = maxOf(1L, (p.clip.end - p.clip.start) * 1000)
            val pos = if (p.ended.value) len else minOf(p.posMs.value, len)
            Row(Modifier.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(520.dp).height(6.dp).background(KEYCAP, RoundedCornerShape(3.dp))) {
                    Box(Modifier.fillMaxWidth(pos.toFloat() / len).height(6.dp).background(BLUE_, RoundedCornerShape(3.dp)))
                }
                Spacer(Modifier.width(16.dp))
                BasicText("${mmss(pos)} / ${mmss(len)}", style = TextStyle(GREY, 20.sp))
            }
            Hints(if (p.ended.value) "Space" to "replay" else "Space" to "play / pause",
                "◀" to "slower", "▶" to "normal speed", "▲" to "recordings", "wheel" to "zoom", "Esc" to "live")
        }
    }
}

private fun mmss(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

/** Key-cap hints like the TV's: [Enter] play  [Esc] close. */
@Composable
fun Hints(vararg h: Pair<String, String>, size: Int = 20) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        h.forEach { (k, what) ->
            BasicText(k, Modifier.background(KEYCAP, RoundedCornerShape(6.dp)).padding(horizontal = (size / 2.5).dp, vertical = 1.dp), TextStyle(Color.White, size.sp))
            BasicText(" $what   ", style = TextStyle(GREY, size.sp))
        }
    }
}
