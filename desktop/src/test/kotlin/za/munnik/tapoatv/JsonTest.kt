package za.munnik.tapoatv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class JsonTest {
    /** The H500 sends "alarm_type" twice in a detection entry; the desktop's JSON must accept it like Android does. */
    @Test fun duplicateKeyIsAccepted() {
        assertEquals("2", JSONObject("""{"alarm_type":"1","alarm_type":"2"}""").getString("alarm_type"))
    }
}
