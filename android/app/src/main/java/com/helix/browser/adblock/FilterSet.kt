package com.helix.browser.adblock

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Arrays

/**
 * Immutable, compiled set of host-anchored filter rules.
 *
 * Hosts are stored as sorted 64-bit hashes so 100k rules cost under 1 MB and a
 * lookup is a handful of binary searches (one per label of the request host)
 * with no allocation — this runs on WebView's IO thread for every request.
 */
class FilterSet internal constructor(
    private val blocked: LongArray,
    private val blockedThirdParty: LongArray,
    private val exceptions: LongArray,
    private val popups: LongArray,
    private val pathRules: Map<Long, Array<PathRule>>
) {

    class PathRule(val prefix: String, val exception: Boolean, val thirdPartyOnly: Boolean)

    val ruleCount: Int
        get() = blocked.size + blockedThirdParty.size + exceptions.size + popups.size +
            pathRules.values.sumOf { it.size }

    /**
     * @param host lower-case request host
     * @param pathAndQuery request path including "?query" when present
     */
    fun matches(host: String, pathAndQuery: String, thirdParty: Boolean): Boolean {
        var block = false
        var start = 0
        while (true) {
            val h = Domains.hash(host, start)
            if (contains(exceptions, h)) return false
            pathRules[h]?.let { rules ->
                for (rule in rules) {
                    if (!pathAndQuery.startsWith(rule.prefix)) continue
                    if (rule.exception) return false
                    if (!rule.thirdPartyOnly || thirdParty) block = true
                }
            }
            if (!block) {
                block = contains(blocked, h) || (thirdParty && contains(blockedThirdParty, h))
            }
            start = nextSuffix(host, start)
            if (start < 0) return block
        }
    }

    /** True when [host] is listed as a pop-up/redirect ad destination. */
    fun matchesPopup(host: String): Boolean {
        var start = 0
        while (true) {
            val h = Domains.hash(host, start)
            if (contains(exceptions, h)) return false
            if (contains(popups, h)) return true
            start = nextSuffix(host, start)
            if (start < 0) return false
        }
    }

    // Index of the next parent domain, or -1 once only the TLD would remain.
    private fun nextSuffix(host: String, start: Int): Int {
        val dot = host.indexOf('.', start)
        if (dot < 0) return -1
        val next = dot + 1
        return if (host.indexOf('.', next) < 0) -1 else next
    }

    private fun contains(array: LongArray, value: Long): Boolean =
        array.isNotEmpty() && Arrays.binarySearch(array, value) >= 0

    @Throws(IOException::class)
    fun writeTo(out: DataOutputStream) {
        out.writeInt(MAGIC)
        out.writeInt(FORMAT_VERSION)
        for (array in arrayOf(blocked, blockedThirdParty, exceptions, popups)) {
            out.writeInt(array.size)
            for (v in array) out.writeLong(v)
        }
        out.writeInt(pathRules.size)
        for ((hash, rules) in pathRules) {
            out.writeLong(hash)
            out.writeInt(rules.size)
            for (rule in rules) {
                out.writeByte((if (rule.exception) 1 else 0) or (if (rule.thirdPartyOnly) 2 else 0))
                out.writeUTF(rule.prefix)
            }
        }
    }

    class Builder {
        private val blocked = LongList()
        private val blockedThirdParty = LongList()
        private val exceptions = LongList()
        private val popups = LongList()
        private val pathRules = HashMap<Long, MutableList<PathRule>>()

        fun block(host: String, thirdPartyOnly: Boolean = false) {
            (if (thirdPartyOnly) blockedThirdParty else blocked).add(Domains.hash(host))
        }

        fun exception(host: String) = exceptions.add(Domains.hash(host))

        fun popup(host: String) = popups.add(Domains.hash(host))

        fun path(host: String, prefix: String, exception: Boolean, thirdPartyOnly: Boolean) {
            pathRules.getOrPut(Domains.hash(host)) { ArrayList(1) }
                .add(PathRule(prefix, exception, thirdPartyOnly))
        }

        fun build(): FilterSet = FilterSet(
            blocked.toSortedUnique(),
            blockedThirdParty.toSortedUnique(),
            exceptions.toSortedUnique(),
            popups.toSortedUnique(),
            pathRules.mapValues { it.value.toTypedArray() }
        )
    }

    private class LongList {
        private var data = LongArray(1024)
        private var size = 0

        fun add(value: Long) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = value
        }

        fun toSortedUnique(): LongArray {
            val sorted = data.copyOf(size).also { it.sort() }
            var n = 0
            for (i in sorted.indices) {
                if (i == 0 || sorted[i] != sorted[i - 1]) sorted[n++] = sorted[i]
            }
            return sorted.copyOf(n)
        }
    }

    companion object {
        private const val MAGIC = 0x484C5846 // "HLXF"
        private const val FORMAT_VERSION = 1
        // Refuse absurd sizes from a corrupt cache file instead of OOM-ing.
        private const val MAX_ENTRIES = 2_000_000

        val EMPTY = Builder().build()

        @Throws(IOException::class)
        fun readFrom(input: DataInputStream): FilterSet {
            if (input.readInt() != MAGIC) throw IOException("Not a Helix filter file")
            if (input.readInt() != FORMAT_VERSION) throw IOException("Unsupported filter format")
            val arrays = Array(4) {
                val n = checkedSize(input.readInt())
                LongArray(n) { input.readLong() }
            }
            val pathCount = checkedSize(input.readInt())
            val paths = HashMap<Long, Array<PathRule>>(pathCount * 2)
            repeat(pathCount) {
                val hash = input.readLong()
                val n = checkedSize(input.readInt())
                paths[hash] = Array(n) {
                    val flags = input.readByte().toInt()
                    PathRule(input.readUTF(), flags and 1 != 0, flags and 2 != 0)
                }
            }
            return FilterSet(arrays[0], arrays[1], arrays[2], arrays[3], paths)
        }

        private fun checkedSize(n: Int): Int {
            if (n < 0 || n > MAX_ENTRIES) throw IOException("Corrupt filter file")
            return n
        }
    }
}
