package com.helix.browser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

class FilterEngineTest {

    private fun filters(vararg rules: String): FilterSet {
        val builder = FilterSet.Builder()
        FilterParser.parse(rules.asSequence(), builder)
        return builder.build()
    }

    @Test fun `host rule blocks the domain and its subdomains`() {
        val set = filters("||doubleclick.net^")
        assertTrue(set.matches("doubleclick.net", "/", false))
        assertTrue(set.matches("ad.g.doubleclick.net", "/pagead/id", true))
    }

    @Test fun `host rule does not block look-alike hosts`() {
        val set = filters("||doubleclick.net^")
        assertFalse(set.matches("notdoubleclick.net", "/", true))
        assertFalse(set.matches("doubleclick.net.example.com", "/", true))
        assertFalse(set.matches("example.com", "/doubleclick.net", true))
    }

    @Test fun `third-party rule only blocks cross-site requests`() {
        val set = filters("||hotjar.com^\$third-party")
        assertTrue(set.matches("static.hotjar.com", "/c/hotjar.js", true))
        assertFalse(set.matches("static.hotjar.com", "/c/hotjar.js", false))
    }

    @Test fun `exception wins over a block rule on a parent domain`() {
        val set = filters("||example.com^", "@@||cdn.example.com^")
        assertTrue(set.matches("ads.example.com", "/", true))
        assertFalse(set.matches("cdn.example.com", "/lib.js", true))
        assertFalse(set.matches("a.cdn.example.com", "/lib.js", true))
    }

    @Test fun `path rule matches only its literal prefix`() {
        val set = filters("||facebook.com/tr?", "||example.com/ads/")
        assertTrue(set.matches("www.facebook.com", "/tr?id=1&ev=PageView", true))
        assertFalse(set.matches("www.facebook.com", "/travel", true))
        assertFalse(set.matches("www.facebook.com", "/", true))
        assertTrue(set.matches("example.com", "/ads/banner.js", false))
        assertFalse(set.matches("example.com", "/downloads/", false))
    }

    @Test fun `path exception re-allows one resource on a blocked host`() {
        val set = filters("||tracker.test^", "@@||tracker.test/consent.js")
        assertTrue(set.matches("tracker.test", "/pixel.gif", true))
        assertFalse(set.matches("tracker.test", "/consent.js", true))
    }

    @Test fun `hosts file lines and plain domains are accepted`() {
        val set = filters("0.0.0.0 ads.hosts.test", "127.0.0.1 localhost", "127.0.0.1 more.hosts.test # note", "plain.test")
        assertTrue(set.matches("ads.hosts.test", "/", true))
        assertTrue(set.matches("more.hosts.test", "/", true))
        assertTrue(set.matches("sub.plain.test", "/", true))
        assertFalse(set.matches("localhost", "/", true))
    }

    @Test fun `rules the engine cannot evaluate are skipped, not over-applied`() {
        val builder = FilterSet.Builder()
        val skipped = listOf(
            "! comment",
            "[Adblock Plus 2.0]",
            "example.com##.ad-banner",
            "##.sponsored",
            "||cdn.test^\$script",
            "||cdn.test^\$domain=example.com",
            "||cdn.test^\$~third-party",
            "/ads/*",
            "||ads*.wild.test^",
            "||cdn.test/path/*/more",
            "@@||cdn.test^\$popup"
        )
        skipped.forEach { assertFalse("should skip: $it", FilterParser.parseLine(it, builder)) }
        assertEquals(0, builder.build().ruleCount)
    }

    @Test fun `popup rules only affect pop-up matching`() {
        val set = filters("||popads.test^\$popup")
        assertTrue(set.matchesPopup("serve.popads.test"))
        assertFalse(set.matches("serve.popads.test", "/", true))
        assertFalse(set.matchesPopup("example.com"))
    }

    @Test fun `a bare top-level domain never matches`() {
        val set = filters("||ads.example.com^")
        assertFalse(set.matches("com", "/", true))
        assertFalse(set.matches("example.com", "/", true))
    }

    @Test fun `compiled set survives a write and read round trip`() {
        val original = filters(
            "||a.test^", "||b.test^\$third-party", "@@||ok.a.test^", "||p.test^\$popup", "||c.test/ads/"
        )
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { original.writeTo(it) }
        val restored = FilterSet.readFrom(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))

        assertEquals(original.ruleCount, restored.ruleCount)
        assertTrue(restored.matches("x.a.test", "/", false))
        assertFalse(restored.matches("ok.a.test", "/", false))
        assertTrue(restored.matches("b.test", "/", true))
        assertFalse(restored.matches("b.test", "/", false))
        assertTrue(restored.matchesPopup("p.test"))
        assertTrue(restored.matches("c.test", "/ads/x", false))
    }

    @Test(expected = java.io.IOException::class)
    fun `corrupt cache is rejected`() {
        FilterSet.readFrom(DataInputStream(ByteArrayInputStream(ByteArray(64))))
    }

    @Test fun `registrable domain handles country second-level suffixes`() {
        assertEquals("example.com", Domains.registrableDomain("a.b.example.com"))
        assertEquals("example.com.vn", Domains.registrableDomain("m.example.com.vn"))
        assertEquals("bbc.co.uk", Domains.registrableDomain("www.bbc.co.uk"))
        assertEquals("192.168.1.10", Domains.registrableDomain("192.168.1.10"))
        assertTrue(Domains.isThirdParty("cdn.other.com", "www.example.com"))
        assertFalse(Domains.isThirdParty("static.example.com", "www.example.com"))
        assertFalse(Domains.isThirdParty("cdn.other.com", null))
    }

    // The old engine blocked any URL whose path contained "/sponsor", "/popup"
    // or "/ads/" on every site. The bundled seed lists must never do that.
    @Test fun `seed lists leave ordinary first-party pages alone`() {
        val ads = FilterSet.Builder()
        val trackers = FilterSet.Builder()
        val adRules = FilterParser.parse(File("src/main/assets/adblock/seed_ads.txt").readLines().asSequence(), ads)
        val trackerRules = FilterParser.parse(File("src/main/assets/adblock/seed_trackers.txt").readLines().asSequence(), trackers)
        assertTrue("seed ads list parsed", adRules > 80)
        assertTrue("seed tracker list parsed", trackerRules > 40)
        val adSet = ads.build()
        val trackerSet = trackers.build()

        assertFalse(adSet.matches("github.com", "/sponsors/octocat", false))
        assertFalse(adSet.matches("example.com", "/popup/login", false))
        assertFalse(adSet.matches("shop.example.com", "/ads/2026/summer", false))
        assertFalse(adSet.matches("www.cookiebot.com", "/uc.js", true))
        assertFalse(trackerSet.matches("connect.facebook.net", "/en_US/sdk.js", true))

        assertTrue(adSet.matches("securepubads.g.doubleclick.net", "/tag/js/gpt.js", true))
        assertTrue(adSet.matches("pagead2.googlesyndication.com", "/pagead/js/adsbygoogle.js", true))
        assertTrue(trackerSet.matches("www.google-analytics.com", "/analytics.js", true))
        assertTrue(trackerSet.matches("connect.facebook.net", "/en_US/fbevents.js", true))
        assertTrue(adSet.matchesPopup("popads.net"))
    }
}
