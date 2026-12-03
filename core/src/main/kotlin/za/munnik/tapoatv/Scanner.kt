package za.munnik.tapoatv

import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Grid tag top-right (boss 2026-11-28): "CAMERA 3" → "C3"; any other name stays as it is. TV and PC. */
fun tagOf(name: String) = Regex("""(?i)^camera\s*(\d+)$""").find(name.trim())?.let { "C" + it.groupValues[1] } ?: name

/** Battery cams (boss 2026-11-28): asleep in the grid, live only when opened or on an event — streaming drains them. */
// shortcut: known Tapo battery/solar models by name; add a model here when the boss gets a new one
val BATTERY_MODELS = setOf("C400", "C402", "C410", "C420", "C425", "C460", "C660", "D230", "D235")

/**
 * An asleep battery cam's info graphic shows ONLY while the app can see the camera (boss 2026-12-03: "so I know when the app
 * can't see C3"): it answered [Scanner.isTapo] — or streamed — within [SEEN_FOR_MS]. Asked every [SEEN_CHECK_MS]. TV and PC.
 */
const val SEEN_FOR_MS = 60_000L
const val SEEN_CHECK_MS = 20_000L

/** A battery cam's charge, shown on its tile (boss 2026-12-03). Read from getDeviceInfo every [BATTERY_EVERY_MS]. */
class Battery(val percent: Int, val charging: Boolean, val low: Boolean)
const val BATTERY_EVERY_MS = 300_000L

/** From TapoControl.info() (basic_info): C660 says battery_percent 96, battery_charging "NO", low_battery false. Null = no battery. */
fun batteryOf(info: org.json.JSONObject?): Battery? {
    val p = info?.optInt("battery_percent", -1)?.takeIf { it in 0..100 } ?: return null
    val ch = info.optString("battery_charging") // shortcut: only "NO" seen so far; anything else counts as charging
    return Battery(p, ch.isNotEmpty() && !ch.equals("NO", true), info.optBoolean("low_battery") || p < 20)
}

/** Finds Tapo cameras: anything on our /24 whose port 8800 answers POST /stream with a Digest challenge. */
object Scanner {
    fun myIp(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    fun scan(): List<String> {
        val base = myIp()?.substringBeforeLast('.') ?: return emptyList()
        val pool = Executors.newFixedThreadPool(48)
        val jobs = (1..254).map { i -> "$base.$i" }.map { ip -> ip to pool.submit<Boolean> { isTapo(ip) } }
        pool.shutdown()
        pool.awaitTermination(20, TimeUnit.SECONDS)
        return jobs.filter { runCatching { it.second.get() }.getOrDefault(false) }.map { it.first }
    }

    /** Port 8800 answers like a Tapo camera (401 + Digest). Also the asleep-cam "can we see it" check. */
    fun isTapo(ip: String): Boolean = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, 8800), 400)
            s.soTimeout = 3000 // a camera that is busy streaming can be slow to answer
            s.getOutputStream().write("POST /stream HTTP/1.1\r\nHost: $ip:8800\r\n\r\n".toByteArray())
            val reply = ByteArray(512).let { b -> String(b, 0, maxOf(0, s.getInputStream().read(b))) }
            reply.contains(" 401") && reply.contains("Digest", ignoreCase = true)
        }
    } catch (e: Exception) {
        false
    }
}
