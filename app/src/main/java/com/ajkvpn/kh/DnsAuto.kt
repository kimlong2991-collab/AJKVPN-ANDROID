package com.ajkvpn.kh

import com.ajkvpn.kh.core.Profile

/**
 * Auto DNS: picks a resolver that matches the server's country, so the DNS location agrees with the exit IP.
 * The country comes from the server (flag emoji or country word in its name, or a country domain in its address).
 * Add a country by adding one line to [table]; unknown countries use the default resolvers.
 */
object DnsAuto {
    class Result(val code: String, val flag: String, val label: String, val servers: List<String>)

    val DEFAULT = Result("", "\uD83C\uDF10", "Default DNS", listOf("1.1.1.1", "8.8.8.8"))

    private val table: Map<String, Result> = mapOf(
        "VN" to Result("VN", "\uD83C\uDDFB\uD83C\uDDF3", "Vietnam DNS", listOf("203.113.131.1", "203.113.131.2"))
    )

    private val words: Map<String, String> = mapOf(
        "vn" to "VN", "vietnam" to "VN", "viet nam" to "VN", "viettel" to "VN", "vnpt" to "VN"
    )

    private fun flagCode(s: String): String? {
        var i = 0
        while (i < s.length) {
            val a = s.codePointAt(i)
            i += Character.charCount(a)
            if (a in 0x1F1E6..0x1F1FF && i < s.length) {
                val b = s.codePointAt(i)
                if (b in 0x1F1E6..0x1F1FF) {
                    return "" + ('A' + (a - 0x1F1E6)) + ('A' + (b - 0x1F1E6))
                }
            }
        }
        return null
    }

    fun country(p: Profile): String? {
        flagCode(p.name)?.let { return it }
        val n = p.name.lowercase()
        for ((w, c) in words) {
            if (Regex("(^|[^a-z])" + Regex.escape(w) + "($|[^a-z])").containsMatchIn(n)) return c
        }
        val host = p.address.lowercase().trim()
        if (host.endsWith(".vn")) return "VN"
        return null
    }

    /** The resolvers to use for [p] (null = no server picked yet). */
    fun forProfile(p: Profile?): Result {
        if (p == null) return DEFAULT
        val c = country(p) ?: return DEFAULT
        return table[c] ?: DEFAULT
    }
}
