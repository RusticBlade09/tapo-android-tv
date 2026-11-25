package za.munnik.tapoatv

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Settings shared by this app's devices on the home network (TV, PC, later the phone) — boss 2026-11-25: "bou dit".
 * Each setting keeps the time it was changed; the newest wins. A change is broadcast at once (UDP [PORT]); every device also
 * says hello at start and every 2 min, and answers when it knows something newer — so a device that was off catches up.
 * Signed with the Tapo password hash: only devices with the same password take part. The hash itself is never sent.
 * Values travel as text: a neighbour list = IPs joined by ",", sort = "true"/"false", last watched = numbers.
 */
class SettingsSync(
    private val secret: String,
    private val load: () -> String, // the saved state ("" = nothing yet)
    private val save: (String) -> Unit,
    private val apply: (key: String, value: String) -> Unit, // a setting that changed on another device
) {
    companion object {
        const val PORT = 47322

        /** Settings that travel. Everything else (password hash, camera list, names, hub IP) stays on its own device. */
        fun shared(key: String) = key.startsWith("near_") || key == "sort_oldest" || key.startsWith("watched_")
    }

    private val me = UUID.randomUUID().toString()
    private val state = runCatching { JSONObject(load()) }.getOrDefault(JSONObject())
    @Volatile private var sock: DatagramSocket? = null

    /** A hub event another device saw first (camera MAC, event start unix s, codes). Set by the app; runs on the network thread. */
    @Volatile var onEvent: ((mac: String, start: Long, codes: List<Int>) -> Unit)? = null

    /** This device saw a new hub event: tell the others at once (boss 2026-11-25: TV and PC showed it at different times). */
    fun event(mac: String, start: Long, codes: List<Int>) {
        val b = eventMessage(mac, start, codes)
        repeat(2) { send(b) } // Wi-Fi broadcasts get no ack: send twice, the receiver shows it only once (HubEvents.seen)
    }

    fun eventMessage(mac: String, start: Long, codes: List<Int>): String {
        val e = JSONObject().put("mac", mac).put("start", start).put("codes", org.json.JSONArray(codes)).toString()
        return JSONObject().put("app", "tapoatv").put("id", me).put("ev", e).put("sig", sign(e)).toString()
    }

    /** This device changed [key]: keep it with the time, tell the others. */
    fun changed(key: String, value: String) {
        synchronized(this) { state.put(key, JSONObject().put("v", value).put("t", System.currentTimeMillis())); save(state.toString()) }
        send()
    }

    /** A setting from before sync existed: shared, but as "very old", so any real change on another device wins. */
    fun seed(key: String, value: String) = synchronized(this) {
        if (shared(key) && value.isNotEmpty() && !state.has(key)) { state.put(key, JSONObject().put("v", value).put("t", 1L)); save(state.toString()) }
    }

    /** Our signed message. */
    fun message(): String = synchronized(this) {
        val s = state.toString()
        JSONObject().put("app", "tapoatv").put("id", me).put("s", s).put("sig", sign(s)).toString()
    }

    /** A message from the network. True = we know something newer than the sender, so answer it. */
    fun receive(text: String): Boolean {
        val m = runCatching { JSONObject(text) }.getOrNull() ?: return false
        if (m.optString("app") != "tapoatv" || m.optString("id") == me) return false
        if (m.has("ev")) {
            val e = m.optString("ev")
            if (sign(e) != m.optString("sig")) return false
            val j = runCatching { JSONObject(e) }.getOrNull() ?: return false
            val codes = j.optJSONArray("codes")?.let { a -> List(a.length()) { a.optInt(it) } } ?: emptyList()
            onEvent?.invoke(j.optString("mac"), j.optLong("start"), codes)
            return false
        }
        val s = m.optString("s")
        if (sign(s) != m.optString("sig")) return false // another password, or tampered with
        val theirs = runCatching { JSONObject(s) }.getOrNull() ?: return false
        val got = ArrayList<Pair<String, String>>()
        var newer = false
        synchronized(this) {
            for (k in theirs.keys().asSequence().toList()) {
                val t = theirs.optJSONObject(k) ?: continue
                if (!shared(k)) continue
                val mine = state.optJSONObject(k)
                if (mine == null || t.optLong("t") > mine.optLong("t")) { state.put(k, t); got += k to t.optString("v") }
            }
            for (k in state.keys().asSequence().toList()) {
                val t = theirs.optJSONObject(k)
                if (t == null || state.getJSONObject(k).optLong("t") > t.optLong("t")) newer = true
            }
            if (got.isNotEmpty()) save(state.toString())
        }
        got.forEach { (k, v) -> apply(k, v) }
        return newer
    }

    private fun sign(s: String): String =
        TapoCrypto.hex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }.doFinal(s.toByteArray()))

    /** Listen + hello every 2 min. No network (or the port is taken) = the app just works on its own. */
    fun start() {
        Thread {
            runCatching {
                val so = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(PORT)) }
                sock = so
                Thread { while (true) { send(); Thread.sleep(120_000) } }.apply { isDaemon = true }.start()
                val buf = ByteArray(65_000)
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    so.receive(p)
                    if (receive(String(p.data, 0, p.length))) send()
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun send(text: String? = null) {
        val so = sock ?: return
        Thread { // never on Android's main thread
            runCatching { val b = (text ?: message()).toByteArray(); so.send(DatagramPacket(b, b.size, InetAddress.getByName("255.255.255.255"), PORT)) }
        }.apply { isDaemon = true }.start()
    }
}
