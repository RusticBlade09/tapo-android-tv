package za.munnik.tapoatv

import org.junit.Assert.assertEquals
import org.junit.Test

class TagTest {
    @Test fun gridTag() = assertEquals(listOf("C1", "C3", "Gate"), listOf("CAMERA 1", "Camera3", "Gate").map(::tagOf))
}
