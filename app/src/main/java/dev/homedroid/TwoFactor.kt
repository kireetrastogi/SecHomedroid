package dev.homedroid

import android.content.Context

/**
 * Two-factor login (see [TwoFactorCore]). The secret is encrypted with the Android Keystore; the
 * on/off state, the last code's step and the recovery code hashes sit beside it. Turning it off
 * needs a code in the dashboard, or the phone itself (Settings in the app): someone who has the
 * phone in hand can always get back in.
 */
class TwoFactor(ctx: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val prefs = ctx.applicationContext.getSharedPreferences("twofactor", Context.MODE_PRIVATE)
    private val secrets = SecretStore(prefs)

    data class Setup(val secret: String, val uri: String)

    private fun state() = TwoFactorCore.State.parse(prefs.getString("state", null))
    // Written before the login it allows: a used code or recovery code must not work again after a crash.
    @android.annotation.SuppressLint("ApplySharedPref")
    private fun save(s: TwoFactorCore.State) { prefs.edit().putString("state", s.json()).commit() }

    val enabled: Boolean @Synchronized get() = state().enabled
    val recoveryLeft: Int @Synchronized get() = state().recovery.size

    /** A new secret to scan; it is only used once [confirm] gets a code from it. */
    @Synchronized fun start(account: String): Setup {
        check(!state().enabled) { "Two-factor login is already on" }
        val secret = TwoFactorCore.newSecret()
        secrets.put("pending", TwoFactorCore.base32(secret), mustEncrypt = true)
        return Setup(TwoFactorCore.base32(secret), TwoFactorCore.uri(secret, account))
    }

    /** On, if [code] comes from the secret being set up: the recovery codes to show once. Null if the code is wrong. */
    @Synchronized fun confirm(code: String): List<String>? {
        check(!state().enabled) { "Two-factor login is already on" }
        val pending = secrets.get("pending")?.let(TwoFactorCore::base32Decode) ?: throw IllegalStateException("Start setting up two-factor login first")
        val step = TwoFactorCore.verifyTotp(pending, code, clock(), -1) ?: return null
        secrets.put("secret", TwoFactorCore.base32(pending), mustEncrypt = true)
        secrets.remove("pending")
        val codes = TwoFactorCore.newRecoveryCodes()
        save(TwoFactorCore.State(enabled = true, lastStep = step, recovery = codes.map(TwoFactorCore::recoveryHash)))
        return codes
    }

    /** Whether [code] is a fresh authenticator code or an unused recovery code; using one uses it up. */
    @Synchronized fun check(code: String): Boolean {
        val st = state()
        if (!st.enabled) return true
        // A secret the keystore can't read any more still leaves the recovery codes.
        val secret = secrets.get("secret")?.let(TwoFactorCore::base32Decode)
        val m = if (secret != null) TwoFactorCore.check(secret, st, code, clock())
            else TwoFactorCore.useRecovery(st.recovery, code)?.let { TwoFactorCore.Match.Recovery(it) } ?: TwoFactorCore.Match.None
        return when (m) {
            is TwoFactorCore.Match.Totp -> { save(st.copy(lastStep = m.step)); true }
            is TwoFactorCore.Match.Recovery -> { save(st.copy(recovery = m.remaining)); true }
            TwoFactorCore.Match.None -> false
        }
    }

    /** New recovery codes in place of the old ones. */
    @Synchronized fun newRecoveryCodes(): List<String> {
        val st = state()
        check(st.enabled) { "Two-factor login is off" }
        val codes = TwoFactorCore.newRecoveryCodes()
        save(st.copy(recovery = codes.map(TwoFactorCore::recoveryHash)))
        return codes
    }

    @Synchronized fun disable() {
        secrets.remove("secret")
        secrets.remove("pending")
        save(TwoFactorCore.State())
    }
}
