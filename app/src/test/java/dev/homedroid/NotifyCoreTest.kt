package dev.homedroid

import dev.homedroid.NotifyCore.Severity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifyCoreTest {
    private val t0 = 1_800_000_000_000L
    private val min = 60_000L
    private fun ev(type: String, subject: String = "", at: Long = t0, title: String = "t") = NotifyCore.Event(type, title, "body", subject, at)

    @Test fun catalogIsConsistent() {
        val ids = NotifyCore.CATALOG.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (id in listOf("auth.lockout", "auth.login", "auth.twofactor", "auth.passkey", "device.paired")) assertTrue(id, NotifyCore.type(id)!!.security)
        assertEquals(Severity.CRITICAL, NotifyCore.type("auth.lockout")!!.severity)
    }

    @Test fun repeatsCountUpOneEntryWithinTheirWindow() {
        val a = NotifyCore.admit(emptyList(), ev("storage.low", "/sd"), "1")
        assertFalse(a.repeat)
        val b = NotifyCore.admit(a.items.map { it.copy(read = true) }, ev("storage.low", "/sd", t0 + 10 * min, "still full"), "2")
        assertTrue(b.repeat)
        assertEquals(1, b.items.size)
        assertEquals(2, b.item.count)
        assertEquals("1", b.item.id)
        assertEquals("still full", b.item.title)
        assertFalse("a repeat is news again", b.item.read)
        val other = NotifyCore.admit(b.items, ev("storage.low", "/usb", t0 + 11 * min), "3")
        assertFalse("another subject is another entry", other.repeat)
        val late = NotifyCore.admit(b.items, ev("storage.low", "/sd", t0 + 7 * 60 * min), "4")
        assertFalse("after the window it notifies again", late.repeat)
        // Types with no window always make a new entry.
        val tok = NotifyCore.admit(NotifyCore.admit(emptyList(), ev("auth.passkey", "x"), "5").items, ev("auth.passkey", "x", t0 + 1), "6")
        assertFalse(tok.repeat)
        assertEquals(listOf("6", "5"), tok.items.map { it.id })
    }

    @Test fun inboxKeepsTheNewestAndForgetsOldOnes() {
        var items = emptyList<NotifyCore.Item>()
        repeat(205) { items = NotifyCore.admit(items, ev("notify.test", at = t0 + it), "$it").items }
        assertEquals(200, items.size)
        assertEquals("204", items.first().id)
        val month = NotifyCore.admit(items, ev("notify.test", at = t0 + 31L * 24 * 60 * min), "new").items
        assertEquals(listOf("new"), month.map { it.id })
        assertEquals(items, NotifyCore.parseInbox(NotifyCore.serializeInbox(items)))
        assertEquals(emptyList<NotifyCore.Item>(), NotifyCore.parseInbox("garbage"))
    }

    @Test fun quietHoursMayRunPastMidnight() {
        assertTrue(NotifyCore.quiet(23 * 60, 22 * 60, 7 * 60))
        assertTrue(NotifyCore.quiet(3 * 60, 22 * 60, 7 * 60))
        assertFalse(NotifyCore.quiet(7 * 60, 22 * 60, 7 * 60))
        assertFalse(NotifyCore.quiet(12 * 60, 22 * 60, 7 * 60))
        assertTrue(NotifyCore.quiet(13 * 60, 12 * 60, 14 * 60))
        assertFalse(NotifyCore.quiet(3 * 60, null, null))
    }

    @Test fun routing() {
        val s = NotifyCore.settings(JSONObject("""{"channels":{"ntfy":{"enabled":true,"min":"info"},"telegram":{"enabled":true,"min":"critical"}},
            "muted":["storage.low"],"quietStart":1320,"quietEnd":420}"""), NotifyCore.DEFAULTS).getOrThrow()
        val configured = { ch: String -> ch != "webhook" }
        fun item(type: String) = NotifyCore.admit(emptyList(), ev(type), "1").item
        val noon = 12 * 60; val night = 23 * 60
        assertEquals(mapOf("phone" to "send", "ntfy" to "send", "telegram" to "below threshold", "webhook" to "off"),
            NotifyCore.route(item("battery.hot"), s, noon, configured))
        assertEquals("muted types stay in the inbox only", "muted", NotifyCore.route(item("storage.low"), s, noon, configured)["ntfy"])
        assertEquals("quiet hours", NotifyCore.route(item("battery.hot"), s, night, configured)["phone"])
        assertEquals("critical breaks through quiet hours", "send", NotifyCore.route(item("auth.lockout"), s, night, configured)["telegram"])
        assertEquals("below threshold", NotifyCore.route(item("update.available"), s, noon, configured)["phone"])
        val noTopic = { ch: String -> ch != "ntfy" }
        assertEquals("not set up", NotifyCore.route(item("battery.hot"), s, noon, noTopic)["ntfy"])
    }

    @Test fun settingsAreValidated() {
        val bad = listOf("""{"channels":{"sms":{"enabled":true}}}""", """{"channels":{"ntfy":{"min":"loud"}}}""",
            """{"muted":["device.paired"]}""", """{"muted":["nope"]}""", """{"quietStart":60}""", """{"quietStart":60,"quietEnd":60}""",
            """{"quietStart":1440,"quietEnd":0}""", """{"webhookUrl":"ftp://x"}""", """{"channels":{"webhook":{"enabled":true}}}""")
        for (b in bad) assertTrue(b, NotifyCore.settings(JSONObject(b), NotifyCore.DEFAULTS).isFailure)
        val ok = NotifyCore.settings(JSONObject("""{"channels":{"webhook":{"enabled":true}},"webhookUrl":"https://hooks.example/x"}"""), NotifyCore.DEFAULTS).getOrThrow()
        assertTrue(ok.channel("webhook").enabled)
        val back = NotifyCore.parseSettings(ok.toJson().toString())
        assertEquals("https://hooks.example/x", back.webhookUrl)
        assertTrue(back.channel("phone").enabled)
        assertEquals(Severity.WARN, NotifyCore.parseSettings("not json").channel("ntfy").min)
        val cleared = NotifyCore.settings(JSONObject("""{"quietStart":null,"quietEnd":null}"""),
            NotifyCore.settings(JSONObject("""{"quietStart":60,"quietEnd":120}"""), NotifyCore.DEFAULTS).getOrThrow()).getOrThrow()
        assertEquals(null, cleared.quietStart)
        assertEquals("nothing is muted out of the box", 0, NotifyCore.DEFAULTS.toJson().getJSONArray("muted").length())
        assertEquals(JSONArray(listOf("battery.hot")).toString(),
            NotifyCore.settings(JSONObject("""{"muted":["battery.hot"]}"""), NotifyCore.DEFAULTS).getOrThrow().toJson().getJSONArray("muted").toString())
    }

    @Test fun webhooksAreSignedAndRateLimited() {
        // Known HMAC-SHA256 test vector (RFC 4231 case 2).
        assertEquals("sha256=5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            NotifyCore.signature("Jefe", "what do ya want for nothing?"))
        val item = NotifyCore.admit(emptyList(), ev("device.paired", "laptop"), "9").item
        val body = JSONObject(NotifyCore.webhookBody(item, "Pixel"))
        assertEquals("device.paired", body.getString("event")); assertEquals("warn", body.getString("severity")); assertEquals("Pixel", body.getString("phone"))
        assertTrue(NotifyCore.underRate(List(29) { t0 }, t0 + 1))
        assertFalse(NotifyCore.underRate(List(30) { t0 }, t0 + 1))
        assertTrue("an hour later it may send again", NotifyCore.underRate(List(30) { t0 }, t0 + 3600_001))
        assertEquals("urgent", NotifyCore.ntfyPriority(Severity.CRITICAL))
    }
}
