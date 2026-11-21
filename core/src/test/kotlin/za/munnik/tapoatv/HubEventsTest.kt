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
        assertEquals(listOf("AA-BB" to listOf(2, 6)), ev.poll())
        assertEquals(emptyList<Any>(), ev.poll()) // the same event is not told twice
    }

    @Test fun words() = assertEquals("Person + Motion", eventWhat(listOf(2, 6)))
}
