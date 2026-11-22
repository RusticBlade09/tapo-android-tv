package za.munnik.tapoatv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchedTest {
    @Test fun forgottenAfterTenMinutes() {
        assertTrue(stillWatched(1_000, 1_000 + 9 * 60_000))
        assertFalse(stillWatched(1_000, 1_000 + 10 * 60_000))
        assertFalse(stillWatched(0)) // never set (or set by an older version without the time) = nothing remembered
    }
}
