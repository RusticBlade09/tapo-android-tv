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
 * The TV (MainActivity.pollEvents) still has its own copy of this logic — move it here when the TV is next touched.
 */
class HubEvents(
    private val cameras: () -> List<Pair<String, String>>, // hub device id to camera MAC
    private val detections: (dev: String, mac: String) -> List<Pair<Long, List<Int>>>,
) {
    constructor(hub: TapoControl) : this(
        { hub.hubCameras().map { it.getString("device_id") to it.optString("mac") } },
        { dev, mac -> val now = System.currentTimeMillis() / 1000; hub.detections(dev, mac, now - 120, now + 60) },
    )

    private val last = HashMap<String, Long>() // device id -> newest event start already seen

    /** Start (unix s) of the newest event seen on any camera — to log how late an event reached us. */
    fun newest(): Long = last.values.maxOrNull() ?: 0L
    private var list: List<Pair<String, String>>? = null

    /** (camera MAC, event codes) for each camera with a new event since the last poll. */
    fun poll(): List<Pair<String, List<Int>>> = (list ?: cameras().also { list = it }).mapNotNull { (dev, mac) ->
        val newest = detections(dev, mac).maxByOrNull { it.first } ?: return@mapNotNull null
        val before = last.put(dev, maxOf(newest.first, last[dev] ?: 0L))
        if (before != null && newest.first > before) mac to newest.second else null
    }
}
