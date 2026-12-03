package za.munnik.tapoatv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BatteryTest {
    private fun b(json: String) = batteryOf(JSONObject(json))?.let { "${it.percent} ${it.charging} ${it.low}" }

    @Test fun c660() = assertEquals("96 false false", b("""{"battery_percent":96,"battery_charging":"NO","low_battery":false}"""))
    @Test fun charging() = assertEquals("50 true false", b("""{"battery_percent":50,"battery_charging":"YES"}"""))
    @Test fun low() = assertEquals("15 false true", b("""{"battery_percent":15,"battery_charging":"NO"}"""))
    @Test fun mainsCamera() = assertNull(b("""{"device_model":"C530WS"}"""))
}
