package org.github.jcmuel.voltcheck.ble

/**
 * Decoder for the device's GATT notification payloads.
 *
 * The notification carries the payload AES-encrypted (see [CommandCipher]); the
 * manager decrypts it and the result is the ASCII-hex frame text (e.g. "D15507...")
 * whose odd-length tails are dropped by the firmware. Every frame starts with the
 * protocol header; the two-byte sub-command id at offset 6 selects the response kind.
 */
object ResponseParser {
    /** A single live measurement. [temperatureC] is null when the device reports no sensor. */
    data class RealTime(
        val voltageV: Float,
        val temperatureC: Int?,
        val status: Int,
        val power: Int,
    )

    data class VersionInfo(
        val version: Float,
        val flag: Int,
    )

    sealed interface Response {
        data class RealData(
            val realtime: RealTime,
        ) : Response

        data class Version(
            val info: VersionInfo,
        ) : Response

        /** A real-data acknowledge frame (e.g. "D15507FF") carrying no measurements. */
        data object RealDataAck : Response

        data class Unknown(
            val hex: String,
        ) : Response
    }

    fun parse(hex: String): Response? {
        val s = hex.trim().uppercase()
        if (s.length < MIN_FRAME_HEX_DIGITS || !s.startsWith(HEADER)) return null
        return when (s.substring(SUBCOMMAND_HEX_OFFSET, SUBCOMMAND_HEX_OFFSET + SUBCOMMAND_HEX_LENGTH)) {
            "01" -> parseVersion(s)
            "07" -> parseRealData(s)
            else -> Response.Unknown(s)
        }
    }

    /**
     * "D15507" + flag + temp[2] + status[2] + power[2] + voltage[4] (+ optional extras).
     * Voltage is in centivolts; a temperature of 0xFF means "no sensor".
     *
     * Every structurally-valid, decrypted frame is a genuine device report, so the
     * voltage is accepted as-is (the field is an unsigned 16-bit value and cannot be
     * negative). Whether a reading is sane — a dying battery, or a faulty meter
     * spitting out of-range numbers — is a presentation concern, not a parsing one
     * (see the readout UI).
     *
     * The real-data ack is distinguished by its shape, not its length: the device
     * sends "D155 07" with the flag byte set to 0xFF (a real reading's flag byte is
     * 0x00 or 0x01, never 0xFF). A frame is ack if the sub-command is 07 and the flag
     * byte is 0xFF. The 4-byte ack zero-extends to a full cipher block, so on the wire
     * it decrypts to "D15507FF" + 24 zero hex digits; the shape match keeps that from
     * being read as an all-zero real-data frame.
     */
    private fun parseRealData(s: String): Response {
        if (isRealDataAck(s)) return Response.RealDataAck
        if (s.length < MIN_REALDATA_HEX_DIGITS) return Response.Unknown(s)
        val voltage =
            s.substring(REALDATA_VOLTAGE_OFFSET, REALDATA_VOLTAGE_END).toLongOrNull(HEX_RADIX) ?: 0L
        return Response.RealData(
            RealTime(
                voltageV = voltage / VOLTAGE_UNITS_PER_VOLT,
                temperatureC = parseTemperature(s),
                status = hexToInt(s, REALDATA_STATUS_OFFSET, REALDATA_STATUS_END),
                power = hexToInt(s, REALDATA_POWER_OFFSET, REALDATA_POWER_END),
            ),
        )
    }

    /** Sub-command 07 with the ack flag byte (0xFF); real readings use 0x00/0x01. */
    private fun isRealDataAck(s: String): Boolean =
        s.length >= REALDATA_FLAG_END &&
            s.substring(SUBCOMMAND_HEX_OFFSET, SUBCOMMAND_HEX_OFFSET + SUBCOMMAND_HEX_LENGTH) == "07" &&
            s.substring(REALDATA_FLAG_OFFSET, REALDATA_FLAG_END) == "FF"

    private fun parseTemperature(s: String): Int? {
        val raw = hexToInt(s, REALDATA_TEMP_OFFSET, REALDATA_TEMP_END)
        if (raw == NO_TEMP_SENTINEL || raw > MAX_ABS_TEMP_C) return null
        return if (hexToInt(s, REALDATA_FLAG_OFFSET, REALDATA_FLAG_END) == NEGATIVE_TEMP_FLAG) -raw else raw
    }

    /** "D15501" + major + minor (tenth) + flag. */
    private fun parseVersion(s: String): Response? {
        if (s.length < MIN_VERSION_HEX_DIGITS) return null
        val major = hexToInt(s, VERSION_MAJOR_OFFSET, VERSION_MAJOR_END)
        val minor = hexToInt(s, VERSION_MINOR_OFFSET, VERSION_MINOR_END)
        val flag = hexToInt(s, VERSION_FLAG_OFFSET, VERSION_FLAG_END)
        val version = major + minor / MINOR_VERSION_DIVISOR
        if (version <= 0f) return null
        return Response.Version(VersionInfo(version = version, flag = flag))
    }

    // A malformed slice (non-hex digits) yields 0. The field is an unsigned 16-bit
    // value, so 0 is a legitimate value and not a parse error; a corrupt frame is
    // caught downstream by the structural length/flag checks before this is reached.
    private fun hexToInt(
        s: String,
        start: Int,
        end: Int,
    ): Int = s.substring(start, end).toIntOrNull(HEX_RADIX) ?: 0

    // Frame header: every payload starts with D155; the two-byte sub-command id
    // immediately after it selects the response kind.
    private const val HEADER = "D155"
    private const val MIN_FRAME_HEX_DIGITS = 8
    private const val SUBCOMMAND_HEX_OFFSET = 4
    private const val SUBCOMMAND_HEX_LENGTH = 2

    // "D15507" real-data frame, field offsets in hex-digit indices:
    // D155 07 | flag(2) | temp(2) | status(2) | power(2) | volt(4)
    private const val MIN_REALDATA_HEX_DIGITS = 16
    private const val REALDATA_FLAG_OFFSET = 6
    private const val REALDATA_FLAG_END = 8
    private const val REALDATA_TEMP_OFFSET = 8
    private const val REALDATA_TEMP_END = 10
    private const val REALDATA_STATUS_OFFSET = 10
    private const val REALDATA_STATUS_END = 12
    private const val REALDATA_POWER_OFFSET = 12
    private const val REALDATA_POWER_END = 14
    private const val REALDATA_VOLTAGE_OFFSET = 14
    private const val REALDATA_VOLTAGE_END = 18

    // "D15501" version frame: D155 01 | major(2) | minor(2, tenths) | flag(2)
    private const val MIN_VERSION_HEX_DIGITS = 12
    private const val VERSION_MAJOR_OFFSET = 6
    private const val VERSION_MAJOR_END = 8
    private const val VERSION_MINOR_OFFSET = 8
    private const val VERSION_MINOR_END = 10
    private const val VERSION_FLAG_OFFSET = 10
    private const val VERSION_FLAG_END = 12

    // Value conversions. Voltage arrives in centivolts (value / 100.0f);
    // a temperature of 0xFF means "no sensor" and 0x01 in the flag byte means negative.
    private const val VOLTAGE_UNITS_PER_VOLT = 100.0f
    private const val MINOR_VERSION_DIVISOR = 10.0f
    private const val NO_TEMP_SENTINEL = 0xFF
    private const val NEGATIVE_TEMP_FLAG = 1
    private const val MAX_ABS_TEMP_C = 100
    private const val HEX_RADIX = 16
}
