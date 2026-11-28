package com.helix.browser.adblock

/**
 * Parses the subset of Adblock Plus / hosts syntax the engine can evaluate
 * cheaply inside WebView.shouldInterceptRequest:
 *
 *  - hosts lines            `0.0.0.0 ads.example.com`
 *  - plain domain lines     `ads.example.com`
 *  - host rules             `||ads.example.com^`, `…^$third-party`, `…^$popup`
 *  - literal path rules     `||example.com/ads/banner`
 *  - exceptions             `@@||example.com^`, `@@||example.com/path`
 *
 * Everything else (regex, wildcards, `$domain=`, resource-type options,
 * cosmetic `##` rules, scriptlets) is skipped: WebView gives us neither the
 * request initiator nor a reliable resource type, so honouring those rules
 * approximately would over-block and break sites.
 */
object FilterParser {

    private val hostsPrefixes = arrayOf("0.0.0.0 ", "127.0.0.1 ", "0.0.0.0\t", "127.0.0.1\t", ":: ", "::1 ")
    private val localNames = setOf("localhost", "localhost.localdomain", "local", "broadcasthost", "0.0.0.0")

    // Options that do not narrow a rule in a way we need to model.
    private val neutralOptions = setOf("all", "important", "document", "doc")

    // Options that turn a rule into something other than "block this request".
    private val unsupportedOptionPrefixes = arrayOf(
        "domain=", "from=", "to=", "denyallow=", "redirect", "rewrite", "csp", "removeparam",
        "replace", "header", "method=", "permissions", "badfilter", "generichide", "genericblock",
        "elemhide", "ghide", "ehide", "shide", "specifichide", "match-case", "cookie", "urltransform"
    )

    /** @return number of rules accepted from [lines]. */
    fun parse(lines: Sequence<String>, into: FilterSet.Builder): Int {
        var accepted = 0
        for (raw in lines) if (parseLine(raw, into)) accepted++
        return accepted
    }

    fun parseLine(raw: String, into: FilterSet.Builder): Boolean {
        var line = raw.trim()
        if (line.isEmpty() || line[0] == '!' || line[0] == '[' || line[0] == '#') return false
        // Cosmetic and scriptlet rules: example.com##.ad, #@#, #?#, #$#, #%#
        if (line.contains("##") || line.contains("#@#") || line.contains("#?#") ||
            line.contains("#$#") || line.contains("#%#")) return false

        for (prefix in hostsPrefixes) {
            if (line.startsWith(prefix)) {
                val host = Domains.normalize(line.substring(prefix.length).substringBefore('#').trim()
                    .substringBefore(' ').substringBefore('\t'))
                if (host in localNames || !Domains.isValidHost(host)) return false
                into.block(host)
                return true
            }
        }

        val exception = line.startsWith("@@")
        if (exception) line = line.substring(2)

        if (!line.startsWith("||")) {
            // Plain domain list entry.
            val host = Domains.normalize(line)
            if (exception || !Domains.isValidHost(host)) return false
            into.block(host)
            return true
        }
        line = line.substring(2)

        var options = ""
        val dollar = line.lastIndexOf('$')
        if (dollar >= 0) {
            options = line.substring(dollar + 1)
            line = line.substring(0, dollar)
        }

        var thirdParty = false
        var popup = false
        var typed = false
        if (options.isNotEmpty()) {
            for (option in options.split(',')) {
                val o = option.trim().lowercase()
                when {
                    o.isEmpty() || o in neutralOptions -> Unit
                    o == "third-party" || o == "3p" -> thirdParty = true
                    o == "~third-party" || o == "1p" || o == "first-party" -> return false
                    o == "popup" -> popup = true
                    unsupportedOptionPrefixes.any { o.startsWith(it) } -> return false
                    else -> typed = true // script, image, ~stylesheet, xmlhttprequest, …
                }
            }
        }
        // A block rule limited to some resource types cannot be applied
        // safely; an exception limited to some types is applied to all of
        // them, which only ever blocks less.
        if (typed && !exception) return false
        if (popup && exception) return false

        val hostEnd = line.indexOfFirst { it == '^' || it == '/' || it == '*' || it == ':' || it == '?' }
        val host = Domains.normalize(if (hostEnd < 0) line else line.substring(0, hostEnd))
        if (!Domains.isValidHost(host)) return false
        var rest = if (hostEnd < 0) "" else line.substring(hostEnd)

        if (rest.isEmpty() || rest == "^" || rest == "/" || rest == "^*" || rest == "/*" || rest == "^|") {
            when {
                exception -> into.exception(host)
                popup -> into.popup(host)
                else -> into.block(host, thirdParty)
            }
            return true
        }

        // Literal path prefix. A leading "^" separator stands for "/" here.
        if (rest[0] == '^') rest = "/" + rest.substring(1)
        if (rest[0] != '/') return false
        rest = rest.trimEnd('*', '|')
        if (rest.length < 2 || rest.any { it == '*' || it == '^' || it == '|' }) return false
        if (popup && !exception) return false
        into.path(host, rest, exception, thirdParty)
        return true
    }
}
