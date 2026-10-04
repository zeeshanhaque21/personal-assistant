package app.notebuddy.core.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * `strictBoolOrNull` must accept only a genuine JSON boolean. `org.json`'s `optBoolean` coerces a string
 * `"true"`/`"false"` and a number `1`/`0`, which would launder a damaged or forged field into a trusted flag.
 * Callers apply their own safe default when this returns null.
 */
class JsonStrictBoolTest {

    private fun v(raw: String) = JSONObject("{\"v\":$raw}").strictBoolOrNull("v")

    @Test
    fun onlyRealBooleansAreReturned() {
        assertEquals(true, v("true"))
        assertEquals(false, v("false"))
    }

    @Test
    fun coercedOrMissingValuesAreNull() {
        assertNull("a string must not be coerced", v("\"true\""))
        assertNull("a number must not be coerced", v("1"))
        assertNull("a zero must not be coerced", v("0"))
        assertNull("null is not a boolean", v("null"))
        assertNull("an object is not a boolean", v("{}"))
        assertNull("a missing key is not a boolean", JSONObject("{}").strictBoolOrNull("v"))
    }
}
