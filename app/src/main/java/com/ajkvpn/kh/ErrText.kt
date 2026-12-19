package com.ajkvpn.kh

/**
 * Turns a raw connection error into a short message that never shows a server address:
 * no host name, domain, SNI, IP (v4 / v6), port or URL ever reaches a toast or the status line.
 *
 *   "Server did not answer in time (Unable to resolve host "www.example.com": No address associated with hostname)"
 *   -> "Server did not answer in time (cannot find the server, DNS lookup failed)"
 */
object ErrText {

    private val ci = setOf(RegexOption.IGNORE_CASE)

    /** Known low-level causes -> plain words (checked in this order). */
    private val known: List<Pair<Regex, String>> = listOf(
        Regex("unable to resolve host|no address associated|unknownhost|name or service not known|nodename nor servname|EAI_NODATA|EAI_NONAME", ci)
            to "cannot find the server, DNS lookup failed",
        Regex("network is unreachable|ENETUNREACH|no route to host|EHOSTUNREACH", ci) to "no network route to the server",
        Regex("connection refused|ECONNREFUSED|failed to connect", ci) to "server refused the connection",
        Regex("connection reset|ECONNRESET|broken pipe|EPIPE", ci) to "connection was reset",
        Regex("handshake|certificate|SSLException|trust anchor|CertPath|hostname .* not verified", ci) to "secure (TLS) handshake failed",
        Regex("timed out|timeout|ETIMEDOUT", ci) to "timed out",
        Regex("permission denied|EACCES", ci) to "network permission denied"
    )

    private val url = Regex("""\b[a-z][a-z0-9+.\-]*://\S+""", ci)
    private val quoted = Regex("\"[^\"]*\"|'[^']*'|`[^`]*`")
    private val ipv6 = Regex("""\[?\b(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}\b\]?(?::\d{1,5})?""", ci)
    private val ipv4 = Regex("""/?\b(?:\d{1,3}\.){3}\d{1,3}\b(?::\d{1,5})?""")
    private val host = Regex("""/?\b(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z]{2,24}\b(?::\d{1,5})?""", ci)
    private val port = Regex("""\b(?:port|on port)\s*\d{1,5}\b""", ci)

    fun clean(raw: String?): String? {
        if (raw.isNullOrBlank()) return raw
        // "Reason · tunnel refused, protected refused, net0 refused": the route words after " · " carry no address; keep them
        val dot = raw.indexOf(" · ")
        if (dot > 0 && raw.substring(dot + 3).none { it == '.' || it == '/' || it == ':' }) {
            return clean(raw.substring(0, dot)) + raw.substring(dot)
        }
        // "Prefix (detail)": keep the app's own prefix, translate the detail
        val m = Regex("""^(.*?)\s*\((.*)\)\s*$""", setOf(RegexOption.DOT_MATCHES_ALL)).find(raw)
        if (m != null) {
            val prefix = strip(m.groupValues[1]).replaceFirstChar { it.uppercase() }
            val detail = describe(m.groupValues[2])
            return when {
                prefix.isEmpty() -> detail.replaceFirstChar { it.uppercase() }
                detail.isEmpty() -> prefix
                else -> "$prefix ($detail)"
            }
        }
        return describe(raw).replaceFirstChar { it.uppercase() }
    }

    private fun describe(s: String): String {
        for ((re, text) in known) if (re.containsMatchIn(s)) return text
        return strip(s)
    }

    /** Removes anything that looks like an address; keeps the rest of the sentence readable. */
    private fun strip(s: String): String {
        var t = s
        t = url.replace(t, "server")
        t = quoted.replace(t, "server")
        t = ipv6.replace(t) { if (it.value.count { c -> c == ':' } >= 2) "server" else it.value }
        t = ipv4.replace(t, "server")
        t = host.replace(t, "server")
        t = port.replace(t, "")
        t = t.replace(Regex("""\bserver(?:\W+server\b)+""", ci), "server")
            .replace(Regex("""\(\s*\)"""), "")
            .replace(Regex("""\s*:\s*$"""), "")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return t
    }
}
