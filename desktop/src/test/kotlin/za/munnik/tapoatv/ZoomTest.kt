package za.munnik.tapoatv

import androidx.compose.ui.unit.IntSize
import java.awt.Rectangle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** A zoomed screenshot saves only the part on screen (Zoom.part). */
class ZoomTest {
    @After fun reset() { Zoom.off(); Zoom.box = IntSize.Zero }

    @Test fun offIsWholeFrame() {
        Zoom.box = IntSize(1920, 1080)
        assertEquals(Rectangle(0, 0, 1920, 1080), Zoom.part(1920, 1080))
    }

    @Test fun twoTimesInTheMiddle() {
        Zoom.box = IntSize(1920, 1080)
        Zoom.to(2f)
        assertEquals(Rectangle(480, 270, 960, 540), Zoom.part(1920, 1080))
    }

    @Test fun movedToTheLeftEdge() {
        Zoom.box = IntSize(1920, 1080)
        Zoom.to(2f)
        repeat(4) { Zoom.pan(-1, 0) } // four presses = the edge
        assertEquals(Rectangle(0, 270, 960, 540), Zoom.part(1920, 1080))
    }

    @Test fun barsBesideThePicture() { // window wider than 16:9: Fit leaves 40 px bars each side
        Zoom.box = IntSize(2000, 1080)
        Zoom.to(2f)
        assertEquals(Rectangle(460, 270, 1000, 540), Zoom.part(1920, 1080))
    }
}
