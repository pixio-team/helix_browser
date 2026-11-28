package com.helix.browser.adblock

/**
 * Host helpers shared by the filter engine. Pure Kotlin (no android.*) so the
 * engine can be unit-tested on the JVM.
 */
object Domains {

    // Second-level labels that act as public suffixes under two-letter
    // country TLDs (com.vn, co.uk, com.au…). A heuristic rather than the full
    // Public Suffix List: it only has to decide first-party vs third-party.
    private val secondLevelSuffixes = setOf(
        "co", "com", "net", "org", "gov", "edu", "ac", "or", "ne", "go",
        "mil", "gob", "nom", "info", "biz", "int", "name", "pro", "health"
    )

    fun normalize(host: String): String = host.trim().trimEnd('.').lowercase()

    /** eTLD+1 approximation: "a.b.example.com.vn" -> "example.com.vn". */
    fun registrableDomain(host: String): String {
        val h = normalize(host)
        if (h.isEmpty() || isIpAddress(h)) return h
        val labels = h.split('.')
        if (labels.size <= 2) return h
        val tld = labels[labels.size - 1]
        val sld = labels[labels.size - 2]
        val take = if (tld.length == 2 && sld in secondLevelSuffixes) 3 else 2
        return labels.takeLast(take).joinToString(".")
    }

    fun isThirdParty(requestHost: String, pageHost: String?): Boolean {
        if (pageHost.isNullOrEmpty()) return false
        return registrableDomain(requestHost) != registrableDomain(pageHost)
    }

    fun isIpAddress(host: String): Boolean =
        host.contains(':') || host.all { it.isDigit() || it == '.' }

    /** True for strings that can be a DNS host name with at least one dot. */
    fun isValidHost(host: String): Boolean {
        if (host.length < 4 || host.length > 253 || !host.contains('.')) return false
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        return host.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' || it == '_' }
    }

    /** 64-bit FNV-1a over [host] from [start] to the end. Allocation-free. */
    fun hash(host: String, start: Int = 0): Long {
        var h = -0x340d631b7bdddcdbL // FNV offset basis
        for (i in start until host.length) {
            h = h xor host[i].code.toLong()
            h *= 0x100000001b3L
        }
        return h
    }
}
