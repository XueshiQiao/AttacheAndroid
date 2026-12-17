package org.attache.tailscale

/**
 * Masks what the Tailscale page would otherwise show in full: public
 * addresses, the account's email and the tailnet's own domain. The owner's
 * call (2026-12-17): a screen that is shown or photographed should not carry
 * them by default; a tap shows them. Tailscale addresses (100.64.0.0/10,
 * fd7a:115c:a1e0::/48) are left as they are — they mean nothing outside the
 * tailnet and are what a person copies.
 */
object Redact {
    private const val DOT = "•"

    /** "203.0.113.45:40000" → "203.•.•.45:40000"; IPv6 keeps its first and
     * last groups. Anything that is not an address comes back unchanged. */
    fun address(text: String, reveal: Boolean = false): String {
        if (reveal || text.isBlank()) return text
        val (host, port) = splitPort(text.trim())
        if (isTailscale(host)) return text
        val masked = when {
            IPV4.matches(host) -> host.split('.').let { "${it[0]}.$DOT.$DOT.${it[3]}" }
            host.contains(':') -> {
                val groups = host.split(':').filter { it.isNotEmpty() }
                if (groups.size < 2) host else "${groups.first()}:$DOT:${groups.last()}"
            }
            else -> return text
        }
        return when {
            port == null -> masked
            host.contains(':') -> "[$masked]:$port"
            else -> "$masked:$port"
        }
    }

    /** Masks every address inside a longer line ("wlan0 · 192.0.2.4/24 · …"). */
    fun addresses(text: String, reveal: Boolean = false): String {
        if (reveal) return text
        return ADDRESS_IN_TEXT.replace(text) { m -> address(m.value) }
    }

    /** "someone@example.com" → "so•••@example.com". */
    fun email(text: String, reveal: Boolean = false): String {
        if (reveal) return text
        val at = text.indexOf('@')
        if (at <= 0) return text
        val user = text.substring(0, at)
        return user.take(minOf(2, user.length - 1).coerceAtLeast(1)) + DOT.repeat(3) + text.substring(at)
    }

    /** The tailnet's own label in a MagicDNS name: "phone.tail1a2b3c.ts.net"
     * → "phone.tail•••.ts.net". It identifies the account. */
    fun magicDns(text: String, reveal: Boolean = false): String {
        if (reveal) return text
        return TAILNET_LABEL.replace(text) { "${it.groupValues[1]}tail$DOT$DOT$DOT.ts.net" }
    }

    /** A tailnet's name is the owner's email for a personal tailnet, or a
     * domain; either way it is masked like an email or a MagicDNS name. */
    fun tailnetName(text: String, reveal: Boolean = false): String =
        if (text.contains('@')) email(text, reveal) else magicDns(text, reveal)

    private fun splitPort(text: String): Pair<String, String?> {
        if (text.startsWith("[")) {
            val end = text.indexOf(']')
            if (end > 0) return text.substring(1, end) to text.substring(end + 1).removePrefix(":").ifEmpty { null }
        }
        val colons = text.count { it == ':' }
        if (colons == 1) return text.substringBefore(':') to text.substringAfter(':')
        return text to null
    }

    private fun isTailscale(host: String): Boolean {
        if (IPV4.matches(host)) {
            val (a, b) = host.split('.').map { it.toInt() }
            return a == 100 && b in 64..127
        }
        return host.lowercase().startsWith("fd7a:115c:a1e0:")
    }

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
    private val ADDRESS_IN_TEXT = Regex("""\[?[0-9a-fA-F]{0,4}(:[0-9a-fA-F]{0,4}){2,7}]?(:\d+)?|\d{1,3}(\.\d{1,3}){3}(:\d+)?""")
    private val TAILNET_LABEL = Regex("""(^|\.)tail[0-9a-z]+\.ts\.net""")
}
