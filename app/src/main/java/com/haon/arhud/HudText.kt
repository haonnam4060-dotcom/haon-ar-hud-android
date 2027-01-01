package com.haon.arhud

/**
 * Korean -> ASCII helpers for the ESP32 TEXT protocol (Protocol A).
 * The 3x5 OLED font only has A-Z, 0-9 and a few symbols, so Korean is translated
 * word-by-word into short English keywords and anything unknown is dropped.
 * (For real Korean text the app uses the 128x64 bitmap FRAME protocol instead.)
 */
object HudText {

    private val PHRASES: List<Pair<String, String>> = listOf(
        "블럭시" to " BLOXY ", "블록시" to " BLOXY ", "블록키" to " BLOXY ", "블럭키" to " BLOXY ",
        "픽클" to " PICKLE ", "피클" to " PICKLE ",
        "좌회전" to " LEFT ", "우회전" to " RIGHT ", "직진" to " STRAIGHT ", "유턴" to " U-TURN ",
        "도착" to " ARRIVE ", "출발" to " START ", "목적지" to " DEST ",
        "미터" to "M ", "킬로미터" to "KM ",
        "새 메시지" to " NEW MSG ", "메시지" to " MSG ", "알림" to " ALERT ",
        "배터리" to " BATTERY ", "충전" to " CHARGE ", "부족" to " LOW ",
        "전화" to " CALL ", "부재중" to " MISSED ", "문자" to " SMS ",
        "엄마" to " MOM ", "아빠" to " DAD ",
        "학교" to " SCHOOL ", "도와줘" to " HELP ", "도움" to " HELP ",
        "위험" to " DANGER ", "긴급" to " URGENT ",
        "완료" to " DONE ", "실패" to " FAIL ", "성공" to " SUCCESS ",
        "오케이" to " OK ", "확인" to " CHECK ",
        "안녕하세요" to " HELLO ", "안녕" to " HI ",
        "숙제" to " HOMEWORK ", "게임" to " GAME ", "보물선" to " TREASURE ",
        "안경" to " GLASSES ", "지금" to " NOW ", "잠깐" to " WAIT ",
        "빨리" to " FAST ", "조심" to " CAREFUL ",
        "왼쪽" to " LEFT ", "오른쪽" to " RIGHT ", "위쪽" to " UP ", "아래쪽" to " DOWN "
    )

    private val SORTED: List<Pair<String, String>> = PHRASES.sortedByDescending { it.first.length }

    /** Replace known Korean keywords with ASCII words, then sanitize for the 3x5 font. */
    fun translate(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder()
        var i = 0
        while (i < raw.length) {
            var matched = false
            for ((k, v) in SORTED) {
                if (raw.startsWith(k, i)) {
                    sb.append(v)
                    i += k.length
                    matched = true
                    break
                }
            }
            if (!matched) {
                sb.append(raw[i])
                i++
            }
        }
        return HudProtocol.sanitize(sb.toString(), 80)
    }
}

/** App categories / tags used for notification filtering and the MSG banner tag. */
object AppTags {

    /** Naver Map, KakaoMap, Tmap, Google Maps */
    val MAP_PACKAGES: Set<String> = setOf(
        "com.nhn.android.nmap",
        "net.daum.android.map",
        "com.skt.tmap.ku",
        "com.google.android.apps.maps"
    )

    fun isMap(pkg: String): Boolean = pkg in MAP_PACKAGES

    fun isKakao(pkg: String): Boolean = pkg.startsWith("com.kakao")

    fun isPickle(pkg: String, label: String?): Boolean {
        val l = (label ?: "").lowercase()
        val p = pkg.lowercase()
        return p.contains("pickle") || l.contains("pickle") || l.contains("피클") || l.contains("블럭시")
    }

    fun tagFor(pkg: String, label: String?): String = when {
        isPickle(pkg, label) -> "PICKLE"
        pkg == "com.kakao.talk" -> "KAKAO"
        pkg == "com.nhn.android.nmap" -> "NAVERMAP"
        pkg == "net.daum.android.map" -> "KAKAOMAP"
        pkg == "com.skt.tmap.ku" -> "TMAP"
        pkg == "com.google.android.apps.maps" -> "GMAPS"
        isKakao(pkg) -> "KAKAO"
        else -> {
            val fromLabel = HudText.translate(label ?: "").replace(" ", "")
            if (fromLabel.isNotEmpty() && fromLabel.any { it.isLetterOrDigit() }) fromLabel.take(12) else "ALERT"
        }
    }
}

/** Detect turn-by-turn navigation cues in Korean map notifications. */
object NavParser {

    data class NavInfo(val dir: String, val dist: String)

    private val DIST_REGEX = Regex("(\\d+(?:\\.\\d+)?)\\s*(km|KM|Km|킬로미터|m|M|미터)")

    private val DIRS: List<Pair<String, String>> = listOf(
        "도착" to "ARR",
        "유턴" to "UT",
        "좌회전" to "L", "왼쪽" to "L", "좌측" to "L",
        "우회전" to "R", "오른쪽" to "R", "우측" to "R",
        "직진" to "U"
    )

    /** Returns dir + dist when the text looks like navigation guidance, else null. */
    fun detect(text: String): NavInfo? {
        var bestDir: String? = null
        var bestIdx = Int.MAX_VALUE
        for ((k, d) in DIRS) {
            val idx = text.indexOf(k)
            if (idx >= 0 && idx < bestIdx) {
                bestIdx = idx
                bestDir = d
            }
        }
        if (bestDir == null) return null
        return NavInfo(bestDir, extractDist(text))
    }

    private fun extractDist(text: String): String {
        val m = DIST_REGEX.find(text) ?: return "--"
        val num = m.groupValues[1]
        val unit = m.groupValues[2]
        val v = num.toDoubleOrNull() ?: return "--"
        val isKm = unit.equals("km", ignoreCase = true) || unit == "킬로미터"
        return if (isKm) {
            if (v < 1.0) "${Math.round(v * 1000.0)}M" else "${trimNum(v)}KM"
        } else {
            "${trimNum(v)}M"
        }
    }

    private fun trimNum(v: Double): String =
        if (v == Math.floor(v)) v.toLong().toString() else v.toString()

    fun dirPhrase(dir: String): String = when (dir) {
        "L" -> "TURN LEFT"
        "R" -> "TURN RIGHT"
        "UL" -> "BEAR LEFT"
        "UR" -> "BEAR RIGHT"
        "UT" -> "U-TURN"
        "ARR" -> "ARRIVE"
        else -> "STRAIGHT"
    }
}
