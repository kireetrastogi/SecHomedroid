package dev.homedroid

import android.content.Context
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Pushes to ntfy, Telegram and webhooks. ntfy and Telegram are set up once (under Routines'
 * settings, where they started) and used by both Routines' briefs and the notification hub.
 * Tokens live in [SecretStore].
 */
class Push(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("routines", Context.MODE_PRIVATE)
    private val secrets = SecretStore(prefs)
    private fun secret(name: String) = secrets.get(name).orEmpty()

    val ntfyReady get() = prefs.getString("ntfy_topic", "").orEmpty().isNotEmpty()
    val telegramReady get() = prefs.getString("telegram_chat", "").orEmpty().isNotEmpty() && secret("telegram_token").isNotEmpty()

    /** [priority]: ntfy's min, low, default, high or urgent. */
    fun ntfy(title: String, text: String, priority: String? = null) {
        val server = prefs.getString("ntfy_server", "https://ntfy.sh")!!.trimEnd('/')
        val topic = prefs.getString("ntfy_topic", "").orEmpty().ifEmpty { throw IOException("set up ntfy first") }
        post("$server/${URLEncoder.encode(topic, "UTF-8")}", text.take(4000).toByteArray(), "text/plain", buildMap {
            put("Title", title.filter { it.code in 32..126 }.ifEmpty { "Homedroid" })
            priority?.let { put("Priority", it) }
            secret("ntfy_token").takeIf { it.isNotEmpty() }?.let { put("Authorization", "Bearer $it") }
        })
    }

    fun telegram(title: String, text: String) {
        val token = secret("telegram_token").ifEmpty { throw IOException("set up Telegram first") }
        val body = org.json.JSONObject().put("chat_id", prefs.getString("telegram_chat", "")).put("text", "$title\n\n$text".take(4000))
        post("https://api.telegram.org/bot$token/sendMessage", body.toString().toByteArray(), "application/json")
    }

    companion object {
        /** A JSON POST to [url], signed with [secret] when there is one (see [NotifyCore.signature]). */
        fun webhook(url: String, secret: String, event: String, body: String) = post(url, body.toByteArray(), "application/json", buildMap {
            put("X-Homedroid-Event", event)
            if (secret.isNotEmpty()) put("X-Homedroid-Signature", NotifyCore.signature(secret, body))
        })

        fun post(url: String, body: ByteArray, type: String, headers: Map<String, String> = emptyMap()) {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; connectTimeout = 10_000; readTimeout = 20_000; doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", type)
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                setFixedLengthStreamingMode(body.size)
                outputStream.use { it.write(body) }
            }
            try {
                val status = conn.responseCode
                if (status !in 200..299) {
                    val err = conn.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                    throw IOException("HTTP $status ${AiCore.errorMessage(err).take(150)}")
                }
            } finally { conn.disconnect() }
        }
    }
}
