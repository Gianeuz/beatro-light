package com.beatro.bandcontroller

import android.graphics.Color
import java.util.UUID

object BeatroProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("8ec91001-f315-4f60-9fb8-838830daea50")
    val CHAR_LIGHT_UUID: UUID = UUID.fromString("8ec91002-f315-4f60-9fb8-838830daea50")
    val CHAR_MAPPING_UUID: UUID = UUID.fromString("8ec91003-f315-4f60-9fb8-838830daea50")
    val CHAR_EVENT_UUID: UUID = UUID.fromString("8ec91004-f315-4f60-9fb8-838830daea50")
    val CHAR_STATUS_UUID: UUID = UUID.fromString("8ec91005-f315-4f60-9fb8-838830daea50")

    val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val BATTERY_LEVEL_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    // Safety guard: never allow writes to Nordic Secure DFU bootloader UUIDs.
    private val BLOCKED_DFU_UUIDS: Set<String> = setOf(
        "0000fe59-0000-1000-8000-00805f9b34fb",
        "8ec90001-f315-4f60-9fb8-838830daea50",
        "8ec90002-f315-4f60-9fb8-838830daea50",
        "8ec90003-f315-4f60-9fb8-838830daea50",
        "8ec90004-f315-4f60-9fb8-838830daea50"
    )

    const val CMD_STAY = 0x01
    const val CMD_STROBE = 0x02
    const val CMD_DIMMING = 0x03
    const val CMD_FADING = 0x04

    // Experimental native opcodes observed on BEATRO nRF52 firmware
    const val CMD_COLOR_SWEEP = 0x14
    const val CMD_COLOR_FILL = 0x15
    const val CMD_COLOR_CHASE = 0x16
    const val CMD_LOGO_SWEEP = 0x20
    const val CMD_LOGO_TRAIL = 0x21

    const val DEFAULT_COMPANY = 0x00
    const val SM_COMPANY = 0x0F
    const val DEFAULT_ARTIST = 0x00
    const val DEFAULT_P1 = 0x01
    const val DEFAULT_P2 = 0x2C // 44

    fun isBlockedDfuUuid(uuid: UUID): Boolean =
        BLOCKED_DFU_UUIDS.contains(uuid.toString().lowercase())

    fun buildLightPacket(
        cmd: Int,
        r: Int,
        g: Int,
        b: Int,
        company: Int = DEFAULT_COMPANY,
        artist: Int = DEFAULT_ARTIST,
        p1: Int = DEFAULT_P1,
        p2: Int = DEFAULT_P2
    ): ByteArray {
        return byteArrayOf(
            clampByte(cmd),
            clampByte(company),
            clampByte(artist),
            clampByte(r),
            clampByte(g),
            clampByte(b),
            clampByte(p1),
            clampByte(p2)
        )
    }

    fun buildRainbowPacket(speed: Int = 100, brightness: Int = 200): ByteArray {
        val packet = ByteArray(20)
        packet[0] = 0x71.toByte()
        packet[14] = clampByte(speed)
        packet[19] = clampByte(brightness)
        return packet
    }

    fun buildGoodbyePacket(): ByteArray {
        // 0F 00 00 00 00 00 00 00 00 00 + ASCII "BLEGOODBYE"
        val packet = ByteArray(20)
        packet[0] = 0x0F
        val ascii = "BLEGOODBYE".toByteArray(Charsets.US_ASCII)
        System.arraycopy(ascii, 0, packet, 10, ascii.size)
        return packet
    }

    fun scaleRgb(color: Int, brightnessPercent: Int): Triple<Int, Int, Int> {
        val factor = brightnessPercent.coerceIn(0, 100) / 100f
        val r = (Color.red(color) * factor).toInt().coerceIn(0, 255)
        val g = (Color.green(color) * factor).toInt().coerceIn(0, 255)
        val b = (Color.blue(color) * factor).toInt().coerceIn(0, 255)
        return Triple(r, g, b)
    }

    fun parseHex(raw: String): ByteArray? {
        val cleaned = raw
            .replace("0x", "", ignoreCase = true)
            .replace(Regex("[^0-9A-Fa-f]"), "")
        if (cleaned.isEmpty() || cleaned.length % 2 != 0) return null
        return ByteArray(cleaned.length / 2) { i ->
            cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun toHexString(bytes: ByteArray): String =
        bytes.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }

    fun formatMacFromNfcId(raw: String): String? {
        val hex = raw.trim().uppercase().replace(Regex("[^0-9A-F]"), "")
        if (hex.length != 12) return null
        return (0 until 12 step 2).joinToString(":") { hex.substring(it, it + 2) }
    }

    fun isLikelyBeatroDevice(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val upper = name.uppercase()
        return upper.startsWith("BLB") ||
            upper.contains("BEATRO") ||
            upper.contains("BEATLIGHT") ||
            upper.contains("COJ") ||
            upper.contains("OFL")
    }

    private fun clampByte(value: Int): Byte = value.coerceIn(0, 255).toByte()

    data class ColorPreset(val label: String, val color: Int)

    val PRESETS: List<ColorPreset> = listOf(
        ColorPreset("Red", Color.rgb(255, 20, 20)),
        ColorPreset("Coral", Color.rgb(255, 75, 43)),
        ColorPreset("Amber", Color.rgb(255, 145, 0)),
        ColorPreset("Gold", Color.rgb(255, 214, 10)),
        ColorPreset("Lime", Color.rgb(132, 255, 0)),
        ColorPreset("Green", Color.rgb(0, 255, 68)),
        ColorPreset("Mint", Color.rgb(0, 255, 191)),
        ColorPreset("Cyan", Color.rgb(0, 212, 255)),
        ColorPreset("Blue", Color.rgb(20, 90, 255)),
        ColorPreset("Violet", Color.rgb(148, 0, 255)),
        ColorPreset("Pink", Color.rgb(255, 20, 147)),
        ColorPreset("White", Color.rgb(255, 255, 255))
    )
}
