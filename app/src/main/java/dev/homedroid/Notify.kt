package dev.homedroid

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.time.LocalTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Where anything in Homedroid raises a notification event (see [NotifyCore.CATALOG]). The
 * running [Notifier] takes them; ones raised while it isn't running wait, up to 50.
 */
object Events {
    private val pending = ArrayDeque<NotifyCore.Event>()
    private var sink: ((NotifyCore.Event) -> Unit)? = null

    fun emit(type: String, title: String, body: String = "", subject: String = "") {
        val e = NotifyCore.Event(type, title, body, subject, System.currentTimeMillis())
        val s = synchronized(pending) {
            sink ?: run { if (pending.size >= 50) pending.removeFirst(); pending.addLast(e); null }
        } ?: return
        runCatching { s(e) }
    }

    fun attach(s: (NotifyCore.Event) -> Unit) {
        val queued = synchronized(pending) { sink = s; pending.toList().also { pending.clear() } }
        queued.forEach { runCatching { s(it) } }
    }

    fun detach(s: (NotifyCore.Event) -> Unit) = synchronized(pending) { if (sink === s) sink = null }
}

/**
 * The notification hub: keeps the inbox, sends new entries to the channels the rules pick
 * (retrying failures twice), and watches for things worth telling: a service that keeps
 * crashing, storage running out, a hot battery. Its settings and inbox stay on the phone.
 */
class Notifier(private val ctx: Context, paths: Paths) {
    private val dir = File(paths.root, "notify").also { it.mkdirs() }
    private val inboxFile = File(dir, "inbox.json")
    private val prefs = ctx.getSharedPreferences("notify", Context.MODE_PRIVATE)
    private val secrets = SecretStore(prefs)
    private val push = Push(ctx)
    private val lock = Any()
    private var items: List<NotifyCore.Item> = NotifyCore.parseInbox(runCatching { inboxFile.readText() }.getOrNull())
    private val sent = HashMap<String, MutableList<Long>>() // per channel, for the hourly limit
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "notify").apply { isDaemon = true } }
    private val random = SecureRandom()
    private val sink: (NotifyCore.Event) -> Unit = { e -> worker.execute { runCatching { take(e) } } }

    var settings: NotifyCore.Settings
        get() = NotifyCore.parseSettings(prefs.getString("settings", null))
        private set(v) { prefs.edit().putString("settings", v.toJson().toString()).apply() }

    private val webhookSecret get() = secrets.get("webhook_secret").orEmpty()

    fun start() {
        Events.attach(sink)
        worker.scheduleWithFixedDelay({ runCatching { watch() } }, 60, 60, TimeUnit.SECONDS)
    }

    fun stop() {
        Events.detach(sink)
        worker.shutdownNow()
    }

    // --- taking an event ----------------------------------------------------------------------------

    private fun newId() = ByteArray(6).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    private fun take(e: NotifyCore.Event) {
        if (NotifyCore.type(e.type) == null) return
        val admitted = synchronized(lock) {
            NotifyCore.admit(items, e, newId()).also { items = it.items; save() }
        }
        if (admitted.repeat) return
        val s = settings
        val route = NotifyCore.route(admitted.item, s, LocalTime.now().let { it.hour * 60 + it.minute }, ::configured)
        for ((ch, what) in route) {
            if (what != "send") record(admitted.item.id, ch, what)
            else if (!rateOk(ch)) record(admitted.item.id, ch, "held: over 30 an hour")
            else deliver(ch, admitted.item, 1)
        }
    }

    private fun rateOk(ch: String): Boolean = synchronized(sent) {
        val now = System.currentTimeMillis()
        val l = sent.getOrPut(ch) { mutableListOf() }
        l.removeAll { now - it >= 3600_000 }
        NotifyCore.underRate(l, now).also { if (it) l.add(now) }
    }

    /** Sends, or tries again in 30 s and then 2 min; the inbox shows how it went. */
    private fun deliver(ch: String, item: NotifyCore.Item, attempt: Int) {
        try {
            send(ch, item)
            record(item.id, ch, "sent")
        } catch (e: Exception) {
            val why = e.message ?: e.javaClass.simpleName
            if (attempt < 3) {
                record(item.id, ch, "retrying: $why")
                worker.schedule({ runCatching { deliver(ch, item, attempt + 1) } }, if (attempt == 1) 30L else 120L, TimeUnit.SECONDS)
            } else record(item.id, ch, "failed: $why")
        }
    }

    private fun send(ch: String, item: NotifyCore.Item) = when (ch) {
        "phone" -> phoneNotification(item)
        "ntfy" -> push.ntfy(NotifyCore.pushTitle(item), NotifyCore.pushText(item), NotifyCore.ntfyPriority(item.severity))
        "telegram" -> push.telegram(NotifyCore.pushTitle(item), NotifyCore.pushText(item))
        "webhook" -> Push.webhook(settings.webhookUrl, webhookSecret, item.type, NotifyCore.webhookBody(item, Build.MODEL))
        else -> Unit
    }

    fun configured(ch: String): Boolean = when (ch) {
        "phone" -> ctx.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        "ntfy" -> push.ntfyReady
        "telegram" -> push.telegramReady
        "webhook" -> settings.webhookUrl.isNotEmpty()
        else -> false
    }

    private fun record(id: String, ch: String, status: String) = synchronized(lock) {
        items = items.map { if (it.id == id) it.copy(deliveries = it.deliveries + (ch to status.take(200))) else it }
        save()
    }

    private fun save() {
        writeDurably(inboxFile, NotifyCore.serializeInbox(items).toByteArray())
    }

    private fun phoneNotification(item: NotifyCore.Item) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val critical = item.severity == NotifyCore.Severity.CRITICAL
        val channel = if (critical) "alerts-critical" else "alerts"
        nm.createNotificationChannel(NotificationChannel(channel, ctx.getString(if (critical) R.string.notify_channel_critical else R.string.notify_channel_alerts),
            if (critical) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_DEFAULT))
        val open = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)?.let {
            PendingIntent.getActivity(ctx, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val n = android.app.Notification.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(item.title)
            .setContentText(NotifyCore.pushText(item))
            .setStyle(android.app.Notification.BigTextStyle().bigText(NotifyCore.pushText(item)))
            .setAutoCancel(true)
            .apply { open?.let(::setContentIntent) }
            .build()
        nm.notify("homedroid-alert", item.id.hashCode(), n)
    }

    // --- watching ------------------------------------------------------------------------------------

    private val restartsSeen = HashMap<String, ArrayDeque<Pair<Long, Int>>>()

    /** Once a minute: services restarting over and over, volumes filling up, a hot battery. */
    private fun watch() {
        val now = System.currentTimeMillis()
        ServerService.supervisor?.daemons?.forEach { d ->
            val h = restartsSeen.getOrPut(d.spec.name) { ArrayDeque() }
            h.addLast(now to d.restarts)
            while (h.isNotEmpty() && now - h.first().first > 10 * 60_000) h.removeFirst()
            val n = d.restarts - h.first().second
            if (n >= 3) Events.emit("service.crashloop", "${d.spec.name} keeps crashing",
                "It restarted $n times in the last 10 minutes. Its log is under Services in the dashboard.", d.spec.name)
        }
        for (v in runCatching { Storage.volumes(ctx) }.getOrDefault(emptyList())) {
            val total = v.root.totalSpace.takeIf { it > 0 } ?: continue
            val free = v.root.usableSpace
            if (free < 1L shl 30 || free * 20 < total) Events.emit("storage.low", "${v.label} is almost full",
                "%.1f GB free of %.0f GB.".format(free / 1e9, total / 1e9), v.root.path)
        }
        val d = Device(ctx)
        if (d.hot) Events.emit("battery.hot", "The battery is at %.0f °C".format(d.batteryTempC),
            "Phones slow down and age faster when hot. Check it isn't in the sun or under covers, or charge it more slowly.", "battery")
    }

    // --- the dashboard -------------------------------------------------------------------------------

    fun handle(r: Request, seg: List<String>): Response {
        val body = if (r.method == "POST") r.json() else JSONObject()
        return when {
            r.method == "GET" && seg.isEmpty() -> Response.json(json())
            r.method == "POST" && seg == listOf("read") -> {
                val ids = body.optJSONArray("ids")?.let { a -> (0 until a.length()).map(a::getString).toSet() }
                synchronized(lock) { items = items.map { if (ids == null || it.id in ids) it.copy(read = true) else it }; save() }
                Response.json(json())
            }
            r.method == "POST" && seg == listOf("clear") -> { synchronized(lock) { items = emptyList(); save() }; Response.json(json()) }
            r.method == "POST" && seg == listOf("settings") -> {
                val s = NotifyCore.settings(body, settings).getOrElse { return Response.error(400, it.message ?: "Invalid settings") }
                if (body.has("webhookSecret")) {
                    val secret = body.optString("webhookSecret")
                    if (secret.length > 200) return Response.error(400, "The webhook secret is too long")
                    if (secret.isEmpty()) secrets.remove("webhook_secret") else secrets.put("webhook_secret", secret, mustEncrypt = true)
                }
                settings = s
                Response.json(json())
            }
            // Sends one test message on one channel now, whatever the rules say, and says how it went.
            r.method == "POST" && seg == listOf("test") -> {
                val ch = body.optString("channel")
                if (ch !in NotifyCore.CHANNELS) return Response.error(400, "Choose a channel")
                if (!configured(ch)) return Response.error(409, "Set up this channel first")
                val now = System.currentTimeMillis()
                val item = NotifyCore.Item(newId(), "notify.test", NotifyCore.Severity.INFO, "Test notification from Homedroid",
                    "If you can read this, $ch works.", ch, now, now)
                try { send(ch, item) } catch (e: Exception) { return Response.error(502, "Couldn't send: ${e.message ?: e.javaClass.simpleName}") }
                Response.ok()
            }
            else -> Response.error(404, "No such notifications endpoint")
        }
    }

    fun unread(): Int = synchronized(lock) { items.count { !it.read } }

    private fun json(): JSONObject {
        val list = synchronized(lock) { items }
        return JSONObject()
            .put("items", JSONArray().apply { list.forEach { put(it.toJson()) } })
            .put("unread", list.count { !it.read })
            .put("settings", settings.toJson().put("hasWebhookSecret", webhookSecret.isNotEmpty()))
            .put("configured", JSONObject().apply { NotifyCore.CHANNELS.forEach { put(it, configured(it)) } })
            .put("types", JSONArray().apply {
                NotifyCore.CATALOG.filter { it.id != "notify.test" }.forEach {
                    put(JSONObject().put("id", it.id).put("label", it.label).put("severity", it.severity.id).put("security", it.security))
                }
            })
    }
}
