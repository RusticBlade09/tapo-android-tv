package za.munnik.tapoatv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSyncTest {
    private class Dev(secret: String = "hash") {
        var saved = ""
        val got = HashMap<String, String>()
        val sync = SettingsSync(secret, { saved }, { saved = it }) { k, v -> got[k] = v }
    }

    @Test fun aChangeReachesTheOtherDevice() {
        val tv = Dev(); val pc = Dev()
        pc.sync.changed("near_1", "2")
        assertFalse(tv.sync.receive(pc.sync.message())) // the TV took it and knows nothing newer
        assertEquals("2", tv.got["near_1"])
    }

    @Test fun newestWinsAndTheOlderSideIsAnswered() {
        val tv = Dev(); val pc = Dev()
        pc.sync.changed("sort_oldest", "false")
        Thread.sleep(5)
        tv.sync.changed("sort_oldest", "true")
        assertTrue(tv.sync.receive(pc.sync.message())) // the TV's is newer: it answers…
        assertEquals(null, tv.got["sort_oldest"])
        pc.sync.receive(tv.sync.message()) // …and the PC takes it
        assertEquals("true", pc.got["sort_oldest"])
    }

    @Test fun oldSettingsSeedButLose() {
        val tv = Dev(); val pc = Dev()
        tv.sync.seed("near_1", "2") // set on the TV before sync existed
        pc.sync.receive(tv.sync.message())
        assertEquals("2", pc.got["near_1"])
        pc.sync.changed("near_1", "")
        tv.sync.receive(pc.sync.message())
        assertEquals("", tv.got["near_1"]) // a real change beats the seed
    }

    @Test fun anEventReachesTheOtherDeviceOnlyWithTheSamePassword() {
        val tv = Dev(); val pc = Dev(); val stranger = Dev("other hash")
        var got: Triple<String, Long, List<Int>>? = null
        pc.sync.onEvent = { mac, start, codes -> got = Triple(mac, start, codes) }
        assertFalse(pc.sync.receive(stranger.sync.eventMessage("AA-BB", 130L, listOf(4))))
        assertEquals(null, got)
        pc.sync.receive(tv.sync.eventMessage("AA-BB", 130L, listOf(4, 2)))
        assertEquals(Triple("AA-BB", 130L, listOf(4, 2)), got)
        assertTrue(pc.got.isEmpty()) // an event is not a setting
    }

    @Test fun otherPasswordAndPrivateKeysAreIgnored() {
        val tv = Dev(); val stranger = Dev("other hash")
        stranger.sync.changed("near_1", "2")
        tv.sync.receive(stranger.sync.message())
        assertTrue(tv.got.isEmpty())
        assertFalse(SettingsSync.shared("md5u")) // the password hash never travels
    }
}
