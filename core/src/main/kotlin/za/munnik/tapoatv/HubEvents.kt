package za.munnik.tapoatv

/** Hub event codes → words (recording cards + the event status card, TV and PC). */
val EVENT_NAMES = mapOf(22 to "unknown face", 20 to "face", 19 to "camera tampering", 17 to "doorbell",
    10 to "missed doorbell", 9 to "pet", 8 to "vehicle", 6 to "person", 4 to "line crossing", 2 to "motion")

/** "Person + Motion": what set the event off, most specific first (higher hub codes are the specific ones). */
fun eventWhat(codes: List<Int>) =
    codes.distinct().sortedDescending().joinToString(" + ") { (EVENT_NAMES[it] ?: "event $it").replaceFirstChar { c -> c.uppercase() } }
        .ifEmpty { "Event" }

/**
 * New events from the H500's detection list (the same list behind the recording cards' icons). Call [poll] every second;
 * the first poll only learns what is already there, after that a newer start time = a new event.
 * shortcut: polling, so an event shows a few seconds late (the hub itself adds ~4 s); push would need the cloud.
 * Events are also shared between our devices (SettingsSync.event): whichever device sees one first tells the others, and
 * [seen] makes sure each device shows an event only once, whether its own poll or the network brought it.
 */
class HubEvents(
    private val cameras: () -> List<Pair<String, String>>, // hub device id to camera MAC
    private val detections: (dev: String, mac: String) -> List<Pair<Long, List<Int>>>,
) {
    constructor(hub: TapoControl) : this(
        { hub.hubCameras().map { it.getString("device_id") to it.optString("mac") } },
        { dev, mac -> val now = System.currentTimeMillis() / 1000; hub.detections(dev, mac, now - 120, now + 60) },
    )

    private val last = HashMap<String, Long>() // camera MAC (letters + digits only) -> newest event start already seen
    private fun norm(mac: String) = mac.uppercase().filter { it.isLetterOrDigit() }

    /** Start (unix s) of the newest event seen on any camera — to log how late an event reached us. */
    @Synchronized fun newest(): Long = last.values.maxOrNull() ?: 0L
    private var list: List<Pair<String, String>>? = null

    /** An event another device told us about: true = new here (show it), false = already shown. */
    @Synchronized fun seen(mac: String, start: Long): Boolean {
        val before = last[norm(mac)] ?: 0L
        if (start > before) last[norm(mac)] = start
        return start > before
    }

    /** (camera MAC, event codes, event start) for each camera with a new event since the last poll. */
    fun poll(): List<Triple<String, List<Int>, Long>> = (list ?: cameras().also { list = it }).mapNotNull { (dev, mac) ->
        val newest = detections(dev, mac).maxByOrNull { it.first } ?: return@mapNotNull null
        val before = synchronized(this) { last.put(norm(mac), maxOf(newest.first, last[norm(mac)] ?: 0L)) }
        if (before != null && newest.first > before) Triple(mac, newest.second, newest.first) else null
    }
}
