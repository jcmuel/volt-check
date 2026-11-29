package org.github.jcmuel.voltcheck.ble

import org.github.jcmuel.voltcheck.ble.ResponseParser.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponseParserTest {
    // Real-data frame: D155 07 | flag | temp | status | power | volt(4) = 18 hex digits.
    private fun realDataFrame(
        flag: String = "00",
        temp: String = "0A",
        status: String = "02",
        power: String = "01",
        volt: String = "0456",
    ) = "D15507$flag$temp$status$power$volt" + "0000"

    @Test
    fun parsesRealData() {
        val response = ResponseParser.parse(realDataFrame())
        assertTrue(response is Response.RealData)
        val rt = (response as Response.RealData).realtime
        assertEquals(11.1f, rt.voltageV, 0.001f)
        assertEquals(10, rt.temperatureC)
        assertEquals(2, rt.status)
        assertEquals(1, rt.power)
    }

    @Test
    fun parsesNegativeTemperature() {
        val response = ResponseParser.parse(realDataFrame(flag = "01", temp = "0C"))
        val rt = (response as Response.RealData).realtime
        assertEquals(-12, rt.temperatureC)
    }

    @Test
    fun parsesMissingTemperature() {
        val response = ResponseParser.parse(realDataFrame(temp = "FF"))
        val rt = (response as Response.RealData).realtime
        assertNull(rt.temperatureC)
    }

    @Test
    fun acceptsAllReportedVoltages() {
        // A structurally-valid frame is a device report: the parser accepts whatever
        // voltage the device sent (dying battery, zero, or a faulty meter) rather than
        // silently discarding it. Whether a reading is sane is a UI concern.
        val low = ResponseParser.parse(realDataFrame(volt = "02DC")) // 7.32 V
        assertTrue(low is Response.RealData)
        assertEquals(7.32f, (low as Response.RealData).realtime.voltageV, 0.001f)

        val zero = ResponseParser.parse(realDataFrame(volt = "0000"))
        assertTrue(zero is Response.RealData)
        assertEquals(0f, (zero as Response.RealData).realtime.voltageV, 0.001f)

        val aboveWindow = ResponseParser.parse(realDataFrame(volt = "0CB8")) // 3256 = 32.56 V
        assertTrue(aboveWindow is Response.RealData)
        assertEquals(32.56f, (aboveWindow as Response.RealData).realtime.voltageV, 0.001f)
    }

    @Test
    fun parsesVersion() {
        // D15501 + major=01 + minor=7 (0.7) + flag=00
        val response = ResponseParser.parse("D15501010700")
        assertTrue(response is Response.Version)
        val info = (response as Response.Version).info
        assertEquals(1.7f, info.version, 0.001f)
        assertEquals(0, info.flag)
    }

    @Test
    fun parsesVersionBelowOnePointSeven() {
        val response = ResponseParser.parse("D15501010600")
        val info = (response as Response.Version).info
        assertEquals(1.6f, info.version, 0.001f)
    }

    @Test
    fun parsesRealDataAck() {
        // "D15507FF" is the ack the firmware emits when real data is already current.
        // Recognized by shape (sub-command 07 + flag byte 0xFF), not by length: the raw
        // 8-hex form and the on-wire form — the 4-byte ack zero-extends to a full 16-byte
        // AES-CBC block, so it decrypts to 32 hex digits with 24 trailing zero hex digits —
        // are both the ack.
        val onWireAck = "D15507FF" + "00".repeat(12)
        assertTrue(ResponseParser.parse("D15507FF") is Response.RealDataAck)
        assertTrue(ResponseParser.parse(onWireAck) is Response.RealDataAck)
    }

    @Test
    fun realDataWithZeroFlagByteIsNotAnAck() {
        // A real reading's flag byte is 0x00 (positive temp) — it must not be
        // mistaken for the 0xFF flag byte that identifies the ack frame, even with a low voltage.
        val response = ResponseParser.parse(realDataFrame(flag = "00", volt = "01F4")) // 5.00 V
        assertTrue(response is Response.RealData)
        assertEquals(5.00f, (response as Response.RealData).realtime.voltageV, 0.001f)
    }

    @Test
    fun ignoresForeignFrames() {
        assertNull(ResponseParser.parse("AAAA"))
        assertNull(ResponseParser.parse("D155"))
        assertNull(ResponseParser.parse(""))
    }

    @Test
    fun oddLengthTailIsParsedAsTruncatedFrame() {
        // odd-length: last nibble dropped; the voltage field survives intact
        val response = ResponseParser.parse("D15507000A020104561")
        assertTrue(response is Response.RealData)
        assertEquals(11.10f, (response as Response.RealData).realtime.voltageV, 0.001f)
    }

    @Test
    fun acceptsLowercase() {
        val response = ResponseParser.parse(realDataFrame().lowercase())
        assertTrue(response is Response.RealData)
    }
}
