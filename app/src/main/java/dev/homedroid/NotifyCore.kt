package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The notification hub's rules, free of Android so they can be tested: which events exist,
 * how repeats are folded into one inbox entry, which channels hear about what, quiet hours,
 * and how a webhook is signed. [Notifier] runs them on the phone.
 */
object NotifyCore {
    enum class Severity(val id: String, val rank: Int) {
        INFO("info", 0), WARN("warn", 1), CRITICAL("critical", 2);
        companion object { fun of(id: String?) = entries.firstOrNull { it.id == id } }
    }

    /**
     * A kind of event. [security] ones can't be muted: you always hear that a device was paired
     * or a token was made. [dedupeMinutes]: repeats of the same event (same subject) within this
     * time count up one inbox entry instead of notifying again.
     */
    class EventType(val id: String, val label: String, val severity: Severity, val security: Boolean = false, val dedupeMinutes: Int = 30)

    val CATALOG: List<EventType> = listOf(
        EventType("service.crashloop", "A service keeps crashing", Severity.WARN, dedupeMinutes = 60),
        EventType("auth.lockout", "Dashboard login locked after wrong passwords", Severity.CRITICAL, security = true, dedupeMinutes = 15),
        EventType("auth.login", "Dashboard login from a new address", Severity.INFO, security = true, dedupeMinutes = 7 * 24 * 60),
        EventType("auth.twofactor", "Two-factor login was turned on or off", Severity.WARN, security = true, dedupeMinutes = 0),
        EventType("auth.passkey", "A passkey was added or removed", Severity.WARN, security = true, dedupeMinutes = 0),
        EventType("token.created", "An API token was made", Severity.WARN, security = true, dedupeMinutes = 0),
        EventType("token.revoked", "An API token was revoked", Severity.INFO, security = true, dedupeMinutes = 0),
        EventType("device.paired", "A computer or phone was paired", Severity.WARN, security = true, dedupeMinutes = 0),
        EventType("secrets.unencrypted", "Secrets can't be encrypted (keystore failure)", Severity.CRITICAL, security = true, dedupeMinutes = 24 * 60),
        EventType("storage.low", "Storage is almost full", Severity.WARN, dedupeMinutes = 6 * 60),
        EventType("battery.hot", "The battery is hot", Severity.WARN, dedupeMinutes = 2 * 60),
        EventType("battery.guard", "The phone isn't charging when Battery guard wants it to", Severity.CRITICAL, dedupeMinutes = 60),
        EventType("update.available", "A Homedroid update is available", Severity.INFO, dedupeMinutes = 7 * 24 * 60),
        EventType("notify.test", "Test notification", Severity.INFO, dedupeMinutes = 0),
    )
    fun type(id: String) = CATALOG.firstOrNull { it.id == id }

    /** Where notifications can go besides the inbox. */
    val CHANNELS = listOf("phone", "ntfy", "telegram", "webhook")

    class Event(val type: String, val title: String, val body: String = "", val subject: String = "", val time: Long)

    data class Item(
        val id: String, val type: String, val severity: Severity, val title: String, val body: String,
        val subject: String, val first: Long, val last: Long, val count: Int = 1, val read: Boolean = false,
        /** Per channel: "sent", "failed: …", "quiet hours", "muted", "below threshold"… */
        val deliveries: Map<String, String> = emptyMap(),
    ) {
        val key get() = "$type:$subject"
        fun toJson(): JSONObject = JSONObject().put("id", id).put("type", type).put("severity", severity.id).put("title", title)
            .put("body", body).put("subject", subject).put("first", first).put("last", last).put("count", count).put("read", read)
            .put("deliveries", JSONObject(deliveries as Map<*, *>))

        companion object {
            fun from(o: JSONObject): Item? {
                val severity = Severity.of(o.optString("severity")) ?: return null
                return try {
                    val d = o.optJSONObject("deliveries")
                    Item(o.getString("id"), o.getString("type"), severity, o.getString("title"),
                        o.optString("body"), o.optString("subject"), o.getLong("first"), o.getLong("last"), o.optInt("count", 1),
                        o.optBoolean("read"), d?.keys()?.asSequence()?.associateWith { d.getString(it) }.orEmpty())
                } catch (_: Exception) { null }
            }
        }
    }

    fun parseInbox(text: String?): List<Item> = try {
        JSONArray(text?.ifBlank { null } ?: "[]").let { a -> (0 until a.length()).mapNotNull { Item.from(a.getJSONObject(it)) } }
    } catch (_: Exception) { emptyList() }

    fun serializeInbox(items: List<Item>) = JSONArray().apply { items.forEach { put(it.toJson()) } }.toString()

    // --- settings ---------------------------------------------------------------------------------

    class Channel(val enabled: Boolean, val min: Severity)

    class Settings(
        val channels: Map<String, Channel>,
        val muted: Set<String> = emptySet(),
        /** Minutes after midnight; null = no quiet hours. Only critical events are pushed then. */
        val quietStart: Int? = null,
        val quietEnd: Int? = null,
        val webhookUrl: String = "",
    ) {
        fun channel(id: String) = channels[id] ?: DEFAULTS.channels.getValue(id)

        fun toJson(): JSONObject = JSONObject()
            .put("channels", JSONObject().apply { CHANNELS.forEach { put(it, JSONObject().put("enabled", channel(it).enabled).put("min", channel(it).min.id)) } })
            .put("muted", JSONArray(muted.sorted())).put("quietStart", quietStart ?: JSONObject.NULL).put("quietEnd", quietEnd ?: JSONObject.NULL)
            .put("webhookUrl", webhookUrl)
    }

    /** Out of the box: the phone notifies for warnings; pushes need setting up and are off. */
    val DEFAULTS = Settings(mapOf(
        "phone" to Channel(true, Severity.WARN),
        "ntfy" to Channel(false, Severity.WARN),
        "telegram" to Channel(false, Severity.WARN),
        "webhook" to Channel(false, Severity.INFO),
    ))

    fun parseSettings(text: String?): Settings = try { settings(JSONObject(text ?: "{}"), DEFAULTS).getOrDefault(DEFAULTS) } catch (_: Exception) { DEFAULTS }

    /** [o] applied over [base]; a message for the user when something is wrong. */
    fun settings(o: JSONObject, base: Settings): Result<Settings> {
        fun fail(m: String) = Result.failure<Settings>(IllegalArgumentException(m))
        val channels = base.channels.toMutableMap()
        o.optJSONObject("channels")?.let { c ->
            for (id in c.keys()) {
                if (id !in CHANNELS) return fail("Unknown channel \"${id.take(20)}\"")
                val v = c.getJSONObject(id)
                val min = if (v.has("min")) Severity.of(v.optString("min")) ?: return fail("Choose info, warn or critical") else base.channel(id).min
                channels[id] = Channel(v.optBoolean("enabled", base.channel(id).enabled), min)
            }
        }
        val muted = if (o.has("muted")) {
            val a = o.getJSONArray("muted")
            val ids = (0 until a.length()).map { a.getString(it) }.toSet()
            if (ids.any { type(it) == null }) return fail("Unknown event type")
            if (ids.any { type(it)!!.security }) return fail("Security notifications can't be muted")
            ids
        } else base.muted
        fun minute(k: String, old: Int?): Int? = if (!o.has(k)) old else if (o.isNull(k)) null else o.getInt(k).also {
            require(it in 0 until 24 * 60) { "Quiet hours are times of day" }
        }
        val qs: Int?; val qe: Int?
        try { qs = minute("quietStart", base.quietStart); qe = minute("quietEnd", base.quietEnd) } catch (e: IllegalArgumentException) { return fail(e.message!!) }
        if ((qs == null) != (qe == null)) return fail("Set both ends of the quiet hours, or neither")
        if (qs != null && qs == qe) return fail("Quiet hours need a start and an end that differ")
        val url = if (o.has("webhookUrl")) o.optString("webhookUrl").trim() else base.webhookUrl
        if (url.isNotEmpty() && (!Regex("https?://[^\\s/]+(/\\S*)?").matches(url) || url.length > 500)) return fail("The webhook address must start with http:// or https://")
        if (channels.getValue("webhook").enabled && url.isEmpty()) return fail("Enter the webhook address first")
        return Result.success(Settings(channels, muted, qs, qe, url))
    }

    /** Whether [minute] (after midnight) is in quiet hours, which may run past midnight. */
    fun quiet(minute: Int, start: Int?, end: Int?): Boolean = when {
        start == null || end == null -> false
        start < end -> minute in start until end
        else -> minute >= start || minute < end
    }

    // --- the inbox ----------------------------------------------------------------------------------

    class Admitted(val items: List<Item>, val item: Item, val repeat: Boolean)

    /**
     * Adds [e] to [items], newest first: a repeat of the same event within its type's dedupe time
     * counts up that entry (marked unread again, nothing new pushed); anything else is a new entry.
     * Keeps [max] entries and none older than [maxAgeMs].
     */
    fun admit(items: List<Item>, e: Event, id: String, max: Int = 200, maxAgeMs: Long = 30L * 24 * 3600_000): Admitted {
        val t = type(e.type) ?: error("unknown event type ${e.type}")
        val key = "${e.type}:${e.subject}"
        val windowMs = t.dedupeMinutes * 60_000L
        val prev = items.firstOrNull { it.key == key && windowMs > 0 && e.time - it.last < windowMs }
        val (item, repeat) = if (prev != null) {
            prev.copy(title = e.title, body = e.body, last = e.time, count = prev.count + 1, read = false) to true
        } else {
            Item(id, e.type, t.severity, e.title.take(200), e.body.take(2000), e.subject.take(200), e.time, e.time) to false
        }
        val rest = items.filter { it !== prev && e.time - it.last < maxAgeMs }
        return Admitted((listOf(item) + rest).take(max), item, repeat)
    }

    /** What each channel does with a new entry: "send", or why not. */
    fun route(item: Item, s: Settings, minuteOfDay: Int, configured: (String) -> Boolean): Map<String, String> {
        val t = type(item.type)
        return CHANNELS.associateWith { ch ->
            val c = s.channel(ch)
            when {
                !c.enabled -> "off"
                !configured(ch) -> "not set up"
                item.type in s.muted && t?.security != true -> "muted"
                item.severity.rank < c.min.rank -> "below threshold"
                item.severity != Severity.CRITICAL && quiet(minuteOfDay, s.quietStart, s.quietEnd) -> "quiet hours"
                else -> "send"
            }
        }
    }

    /** At most [perHour] pushes per channel an hour: [sent] are the earlier ones' times. */
    fun underRate(sent: List<Long>, now: Long, perHour: Int = 30) = sent.count { now - it < 3600_000 } < perHour

    // --- what goes out ------------------------------------------------------------------------------

    fun pushTitle(i: Item) = (if (i.severity == Severity.CRITICAL) "⚠ " else "") + i.title
    fun pushText(i: Item) = i.body.ifEmpty { i.title }

    /** The JSON a webhook receives. */
    fun webhookBody(i: Item, phone: String): String = JSONObject().put("event", i.type).put("severity", i.severity.id)
        .put("title", i.title).put("body", i.body).put("subject", i.subject).put("time", i.last).put("count", i.count)
        .put("phone", phone).put("id", i.id).toString()

    /** Header value proving the webhook came from this phone: "sha256=" + HMAC-SHA256(secret, body), hex. */
    fun signature(secret: String, body: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        return "sha256=" + mac.doFinal(body.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** ntfy's priorities: critical is urgent, warnings high. */
    fun ntfyPriority(s: Severity) = when (s) { Severity.CRITICAL -> "urgent"; Severity.WARN -> "high"; Severity.INFO -> "default" }
}
