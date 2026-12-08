package dev.homedroid

import android.content.Context
import org.json.JSONObject
import java.security.SecureRandom

/**
 * The dashboard's passkeys (see [WebAuthnCore]) and the challenges handed out for them. A passkey
 * is public data (an id and a public key), kept in the app's own preferences; a challenge lives in
 * memory for two minutes and works once, for the site and purpose it was made for.
 */
class Passkeys(ctx: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = ctx.applicationContext.getSharedPreferences("passkeys", Context.MODE_PRIVATE)
    private val random = SecureRandom()

    private class Pending(val purpose: String, val origin: String, val rpId: String, val expires: Long)
    private val pending = LinkedHashMap<String, Pending>()

    @Synchronized fun all(): List<WebAuthnCore.Saved> = WebAuthnCore.parseAll(prefs.getString("list", null))
    fun forSite(rpId: String) = all().filter { it.rpId == rpId }

    // Written before the login it allows, so a counter can't go back after a crash.
    @android.annotation.SuppressLint("ApplySharedPref")
    @Synchronized private fun save(list: List<WebAuthnCore.Saved>) { prefs.edit().putString("list", WebAuthnCore.json(list)).commit() }

    @Synchronized fun add(s: WebAuthnCore.Saved) {
        val list = all().filter { !it.cred.id.contentEquals(s.cred.id) }
        check(list.size < MAX) { "There are already $MAX passkeys. Remove one first." }
        save(list + s)
    }

    @Synchronized fun remove(id: String): WebAuthnCore.Saved? {
        val list = all()
        val gone = list.firstOrNull { it.idText == id } ?: return null
        save(list - gone)
        return gone
    }

    /** Records a login: the new signature counter and when. */
    @Synchronized fun used(id: String, count: Long) =
        save(all().map { if (it.idText == id) it.copy(cred = it.cred.copy(signCount = count), lastUsed = clock()) else it })

    /**
     * A fresh challenge for [purpose] ("login", "register", or "enroll": the ticket a full login hands
     * out to add a passkey straight after it) on this site, good for [ttl].
     */
    @Synchronized fun challenge(purpose: String, origin: String, rpId: String, ttl: Long = TTL_MS): ByteArray {
        val now = clock()
        pending.entries.removeAll { it.value.expires <= now }
        while (pending.size >= 64) pending.remove(pending.keys.first())
        val c = ByteArray(32).also(random::nextBytes)
        pending[WebAuthnCore.b64(c)] = Pending(purpose, origin, rpId, now + ttl)
        return c
    }

    /** Uses up an enrollment ticket (see [challenge]): true if this phone gave it out for this site and it is still fresh. */
    @Synchronized fun takeTicket(ticket: String, origin: String): Boolean {
        val p = pending.remove(ticket) ?: return false
        return p.purpose == "enroll" && p.origin == origin && p.expires > clock()
    }

    /**
     * The challenge [clientDataJSON] answers, used up, if this phone made it for [purpose] on this
     * very site and it hasn't expired; null otherwise. The checks against the signed data follow
     * in [WebAuthnCore].
     */
    @Synchronized fun take(purpose: String, origin: String, clientDataJSON: ByteArray): ByteArray? {
        val c = runCatching { JSONObject(String(clientDataJSON, Charsets.UTF_8)).getString("challenge") }.getOrNull() ?: return null
        val p = pending.remove(c) ?: return null
        if (p.purpose != purpose || p.origin != origin || p.expires <= clock()) return null
        return runCatching { WebAuthnCore.unb64(c) }.getOrNull()
    }

    companion object {
        const val TTL_MS = 120_000L
        /** How long after a full login a passkey can be added without typing the password and code again. */
        const val ENROLL_TTL_MS = 5 * 60_000L
        const val MAX = 20
        /** The one dashboard user, as passkeys name it (WebAuthn's user.id). */
        val USER_ID = "homedroid-dashboard".toByteArray()
    }
}
