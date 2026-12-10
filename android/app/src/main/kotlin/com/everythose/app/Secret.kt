package com.everythose.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The secret folder: a folder inside this app's private storage (/data/data/…/files/secret).
 * Android lets no other app read it, not even file managers with "All files access",
 * and it is never part of the search index. Opening it needs a 6-digit PIN.
 *
 * The PIN is stored only as a salted PBKDF2 hash. Wrong PINs cause growing waits.
 * Files are not encrypted: the protection is Android's app sandbox (and the PIN inside this app).
 */
object Secret {
    private const val ITERATIONS = 120_000
    private const val FREE_TRIES = 5

    sealed class Check {
        object Ok : Check()
        class Wrong(val triesBeforeWait: Int) : Check()
        class Wait(val seconds: Long) : Check()
    }

    /** True while the folder is open; locked again when the user leaves it or the app goes to the background. */
    @Volatile var unlocked = false

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("secret", Context.MODE_PRIVATE)

    fun dir(c: Context): File = File(c.filesDir, "secret").apply { mkdirs() }

    fun contains(c: Context, path: String?): Boolean {
        if (path == null) return false
        val d = dir(c).path
        return path == d || path.startsWith("$d/")
    }

    fun hasPin(c: Context) = prefs(c).contains("hash")

    fun isValidPin(pin: String) = pin.length == 6 && pin.all { it in '0'..'9' }

    fun setPin(c: Context, pin: String) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        prefs(c).edit()
            .putString("salt", b64(salt))
            .putString("hash", b64(hash(pin, salt)))
            .putInt("fails", 0)
            .putLong("waitUntil", 0)
            .commit()
    }

    /** Checks a PIN. Slow on purpose (about a tenth of a second); call it off the main thread. */
    fun check(c: Context, pin: String): Check {
        val p = prefs(c)
        val now = System.currentTimeMillis()
        val waitUntil = p.getLong("waitUntil", 0)
        if (waitUntil > now) return Check.Wait((waitUntil - now + 999) / 1000)

        val salt = unb64(p.getString("salt", null) ?: return Check.Wrong(0))
        val stored = unb64(p.getString("hash", null) ?: return Check.Wrong(0))
        if (MessageDigest.isEqual(stored, hash(pin, salt))) {
            p.edit().putInt("fails", 0).putLong("waitUntil", 0).apply()
            unlocked = true
            return Check.Ok
        }
        val fails = p.getInt("fails", 0) + 1
        val edit = p.edit().putInt("fails", fails)
        return if (fails < FREE_TRIES) {
            edit.apply()
            Check.Wrong(FREE_TRIES - fails)
        } else {
            // 30 s after the 5th wrong PIN, doubling each time, at most an hour.
            val seconds = minOf(3600L, 30L shl minOf(fails - FREE_TRIES, 7))
            edit.putLong("waitUntil", now + seconds * 1000).apply()
            Check.Wait(seconds)
        }
    }

    /** Forgot the PIN: deletes everything in the secret folder and the PIN. */
    fun reset(c: Context) {
        dir(c).deleteRecursively()
        prefs(c).edit().clear().commit()
        unlocked = false
    }

    fun itemCount(c: Context) = dir(c).list()?.size ?: 0

    private fun hash(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ITERATIONS, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)
}
