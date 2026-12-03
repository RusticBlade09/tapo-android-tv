package za.munnik.tapoatv

import org.junit.Assert.assertEquals
import org.junit.Test

class ResLabelTest {
    @Test fun words() = assertEquals(listOf("3K", "1440p", "1080p", "720p", "4K", "odd"),
        listOf("2880*1620", "2560*1440", "1920*1080", "1280*720", "3840*2160", "odd").map(::resLabel))
}
