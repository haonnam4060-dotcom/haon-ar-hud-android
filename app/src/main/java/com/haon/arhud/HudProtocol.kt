package com.haon.arhud

/**
 * HAON-AR-v2.1 BLE protocol — must match downloads/haon-ar-hud-ble.ino 100%.
 *
 *  Device name : HAON-AR-v2.1
 *  Service UUID: 4fafc201-1fb5-459e-8fcc-c5c9c331914b
 *  RX char UUID: beb5483e-36e1-4688-b7f5-ea07361b26a8  (WRITE | WRITE_NR) phone -> glasses
 *  TX char UUID: beb5483f-36e1-4688-b7f5-ea07361b26a8  (NOTIFY | READ)   glasses -> phone ("FIND")
 *
 *  Protocol A — plain text, <= 120 bytes UTF-8:
 *    NAV|<dir>|<dist>|<line>      dir = U L R UL UR UT ARR
 *    MSG|<tag>|<line1>|<line2>
 *    CLK|<hh:mm>|<yyyy-mm-dd>|<note>
 *    MODE|<0|1|2|3>               0 NAV / 1 MSG / 2 CLK / 3 STAT
 *    MIRROR|<0|1>
 *    BRIGHT|<1..255>
 *
 *  Protocol B — binary 128x64 1-bit frame streaming (for Korean / emoji):
 *    chunk: [0xFE][0x55][0x01][page 0..7][offset 0..127][payload...]  -> frameStage[page*128+offset]
 *    flush: [0xFE][0x55][0x02]                                       -> show frame (mode = FRAME)
 */
object HudProtocol {

    const val DEVICE_NAME = "HAON-AR-v2.1"
    const val DEVICE_NAME_PREFIX = "HAON-AR"
    const val SERVICE_UUID_STR = "4fafc201-1fb5-459e-8fcc-c5c9c331914b"
    const val RX_CHAR_UUID_STR = "beb5483e-36e1-4688-b7f5-ea07361b26a8"
    const val TX_CHAR_UUID_STR = "beb5483f-36e1-4688-b7f5-ea07361b26a8"
    const val CCCD_UUID_STR = "00002902-0000-1000-8000-00805f9b34fb"

    const val MAX_PAYLOAD = 120
    const val FRAME_WIDTH = 128
    const val FRAME_HEIGHT = 64
    const val FRAME_BYTES = 1024

    const val FRAME_MAGIC1: Byte = 0xFE.toByte()
    const val FRAME_MAGIC2: Byte = 0x55
    const val FRAME_SUB_CHUNK: Byte = 0x01
    const val FRAME_SUB_FLUSH: Byte = 0x02

    // Exactly the glyphs the ESP32 3x5 font supports: A-Z 0-9 space . : - ! / ? , + # % * = _ ( ) < >
    private const val ALLOWED = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 .:-!/?,+#%*=_()<>"
    private val SPACES = Regex("\\s+")

    /**
     * Clean an arbitrary string so the ESP32 text screens can draw every character:
     * uppercase, '|' -> '/', supported symbols kept, everything else (Korean, emoji...) dropped.
     */
    fun sanitize(raw: String, maxLen: Int): String {
        val sb = StringBuilder()
        for (ch0 in raw) {
            var ch = ch0
            if (ch in 'a'..'z') ch = ch - 32
            if (ch == '|') { sb.append('/'); continue }
            if (ch == '\n' || ch == '\r' || ch == '\t') { sb.append(' '); continue }
            if (ALLOWED.indexOf(ch) >= 0) { sb.append(ch); continue }
            when (ch) {
                '→' -> sb.append('>')
                '←' -> sb.append('<')
                '·', '…', '•' -> sb.append(' ')
                '–', '—', '~' -> sb.append('-')
                else -> { /* unsupported glyph (Korean, emoji, quotes...) -> skip */ }
            }
        }
        var s = SPACES.replace(sb.toString(), " ").trim()
        if (s.length > maxLen) s = s.substring(0, maxLen).trim()
        return s
    }

    /** Clamp any packet to MAX_PAYLOAD (120) UTF-8 bytes on a character boundary. */
    fun fit(packet: String): String {
        if (packet.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD) return packet
        var end = packet.length
        while (end > 0 && packet.substring(0, end).toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD) end--
        return packet.substring(0, end)
    }

    fun normDir(dir: String): String {
        val d = dir.trim().uppercase()
        return when (d) {
            "U", "L", "R", "UL", "UR", "UT", "ARR" -> d
            "STRAIGHT", "UP" -> "U"
            "LEFT" -> "L"
            "RIGHT" -> "R"
            "U-TURN", "UTURN" -> "UT"
            "ARRIVE" -> "ARR"
            else -> "U"
        }
    }

    fun nav(dir: String, dist: String, line: String): String {
        val d = normDir(dir)
        val ds = sanitize(dist, 15).ifEmpty { "--" }
        val ln = sanitize(line, 30)
        return fit("NAV|$d|$ds|$ln")
    }

    fun msg(tag: String, line1: String, line2: String): String {
        val t = sanitize(tag, 15).ifEmpty { "BLOXY" }
        val l1 = sanitize(line1, 26).ifEmpty { "NEW MESSAGE" }
        val l2 = sanitize(line2, 26)
        return fit("MSG|$t|$l1|$l2")
    }

    fun clk(time: String, date: String, note: String): String {
        val t = sanitize(time, 11).ifEmpty { "--:--" }
        val d = sanitize(date, 15).ifEmpty { "NO DATE" }
        val n = sanitize(note, 30)
        return fit("CLK|$t|$d|$n")
    }

    fun mode(m: Int): String = "MODE|${m.coerceIn(0, 3)}"

    fun mirror(on: Boolean): String = "MIRROR|${if (on) 1 else 0}"

    fun bright(v: Int): String = "BRIGHT|${v.coerceIn(1, 255)}"

    /**
     * Split a 1024-byte SSD1306 frame (byte = page*128 + x, bit = y%8) into BLE packets:
     * chunks of at most 64 payload bytes, sized so the whole packet fits the negotiated MTU
     * (packet = 5-byte header + payload <= mtu - 3), followed by one flush packet.
     * MTU 247 -> 16 chunks + flush; MTU 23 -> 72 chunks + flush (still works!).
     */
    fun buildFramePackets(frame: ByteArray, mtu: Int): List<ByteArray> {
        require(frame.size == FRAME_BYTES) { "frame must be $FRAME_BYTES bytes" }
        val out = ArrayList<ByteArray>()
        val maxPayload = (mtu - 3 - 5).coerceIn(15, 64)
        var page = 0
        while (page < 8) {
            var off = 0
            while (off < 128) {
                val len = minOf(maxPayload, 128 - off)
                val pkt = ByteArray(5 + len)
                pkt[0] = FRAME_MAGIC1
                pkt[1] = FRAME_MAGIC2
                pkt[2] = FRAME_SUB_CHUNK
                pkt[3] = page.toByte()
                pkt[4] = off.toByte()
                System.arraycopy(frame, page * 128 + off, pkt, 5, len)
                out.add(pkt)
                off += len
            }
            page++
        }
        out.add(byteArrayOf(FRAME_MAGIC1, FRAME_MAGIC2, FRAME_SUB_FLUSH))
        return out
    }
}
