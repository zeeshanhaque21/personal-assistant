package app.notebuddy.core.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Regression for the reviewer's round-two range bug (item 5): a 64-bit JSON integer must not wrap through
 * `Long.toInt()`. 4294967296 became 0 and 4294967297 became 1, which would launder an out-of-range or forged
 * version into a plausible small integer. This is the narrow helper whose behaviour every caller relies on
 * (`NoteCodec.acceptedContextVersion`, `CorrectionMemory` version reads).
 */
class JsonStrictIntTest {

    private fun v(raw: String) = JSONObject("""{"v":$raw}""").strictIntOrNull("v")

    /** Absent, null, a string, a boolean and a fractional number are not integers. */
    @Test
    fun nonIntegersAreNull() {
        assertNull(JSONObject("{}").strictIntOrNull("v"))
        assertNull(JSONObject("""{"v":null}""").strictIntOrNull("v"))
        assertNull(JSONObject("""{"v":"1"}""").strictIntOrNull("v"))
        assertNull(JSONObject("""{"v":true}""").strictIntOrNull("v"))
        assertNull(JSONObject("""{"v":1.5}""").strictIntOrNull("v"))
    }

    /** Int-range values are returned unchanged, including the exact boundaries. */
    @Test
    fun intRangeValuesAreReturned() {
        assertEquals(0, v("0"))
        assertEquals(1, v("1"))
        assertEquals(-1, v("-1"))
        assertEquals(Int.MAX_VALUE, v("2147483647"))
        assertEquals(Int.MIN_VALUE, v("-2147483648"))
    }

    /** Out-of-Int-range 64-bit values are rejected, never truncated. */
    @Test
    fun outOfIntRangeValuesAreRejected() {
        assertNull("2147483648 overflows Int and must not wrap", v("2147483648"))
        assertNull("4294967296 would wrap to 0 and must be rejected", v("4294967296"))
        assertNull("4294967297 would wrap to 1 and must be rejected", v("4294967297"))
        assertNull("-2147483649 underflows Int and must be rejected", v("-2147483649"))
        assertNull("Long.MAX_VALUE must be rejected", v("9223372036854775807"))
        assertNull("Long.MIN_VALUE must be rejected", v("-9223372036854775808"))
    }
}
