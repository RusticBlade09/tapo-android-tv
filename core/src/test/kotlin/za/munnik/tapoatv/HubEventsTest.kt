package za.munnik.tapoatv

import org.junit.Assert.assertEquals
import org.junit.Test

class HubEventsTest {
    private var list = listOf(100L to listOf(2))
    private val ev = HubEvents({ listOf("dev1" to "AA-BB") }, { _, _ -> list })

    @Test fun firstPollOnlyLearns() = assertEquals(emptyList<Any>(), ev.poll())

    @Test fun newerStartIsAnEvent() {
        ev.poll()
        list = listOf(100L to listOf(2), 130L to listOf(2, 6))
        assertEquals(listOf(Triple("AA-BB", listOf(2, 6), 130L)), ev.poll())
        assertEquals(emptyList<Any>(), ev.poll()) // the same event is not told twice
    }

    @Test fun networkEventFirstThenOwnPoll() { // the TV told us first: show it once, our own poll must not show it again
        ev.poll()
        assertEquals(true, ev.seen("aa:bb", 130L))
        assertEquals(false, ev.seen("AA-BB", 130L)) // a 2nd copy of the same message
        list = listOf(100L to listOf(2), 130L to listOf(2, 6))
        assertEquals(emptyList<Any>(), ev.poll())
    }

    @Test fun ownPollFirstThenNetwork() {
        ev.poll()
        list = listOf(130L to listOf(6))
        ev.poll()
        assertEquals(false, ev.seen("AA-BB", 130L))
    }

    @Test fun words() = assertEquals("Person + Motion", eventWhat(listOf(2, 6)))
}
