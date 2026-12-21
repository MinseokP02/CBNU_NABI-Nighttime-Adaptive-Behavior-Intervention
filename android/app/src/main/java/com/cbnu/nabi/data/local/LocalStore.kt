package com.cbnu.nabi.data.local

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * On-device copy of what the backend keeps, used only while the server cannot be reached.
 *
 * - `accounts.json`: email → PBKDF2 password hash, so the same login works offline
 *   (it is refreshed on every successful server login/sign-up on this device).
 * - `user_<sha>.json`: one user's sleep/behavior diaries, walks, missions, cat and chat.
 *   Diaries and walks saved to the server are mirrored here as well, so the on-device
 *   analysis has the same nights to look at when the server is down.
 *
 * Nothing here is sent back to the server (no sync); it is a fallback, not a replica.
 */
class LocalStore(context: Context) {

    private val dir = File(context.filesDir, "nabi_local").apply { mkdirs() }
    private val accountsFile = File(dir, "accounts.json")

    // ---------------- accounts ----------------

    @Synchronized
    fun account(email: String): JSONObject? = readJson(accountsFile).optJSONObject(email.lowercase())

    @Synchronized
    fun saveAccount(email: String, password: String, isiScore: Int?, catName: String?) {
        val all = readJson(accountsFile)
        val key = email.lowercase()
        val acc = all.optJSONObject(key) ?: JSONObject()
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        acc.put("salt", salt.hex()).put("hash", hash(password, salt).hex())
        if (isiScore != null) acc.put("isi_score", isiScore)
        all.put(key, acc)
        writeJson(accountsFile, all)
        if (catName != null) update(email) { it.getJSONObject("cat").put("name", catName) }
    }

    fun checkPassword(email: String, password: String): Boolean {
        val acc = account(email) ?: return false
        val salt = acc.optString("salt").unhex()
        return MessageDigest.isEqual(hash(password, salt), acc.optString("hash").unhex())
    }

    // ---------------- per-user data ----------------

    @Synchronized
    fun user(email: String): JSONObject = readUser(email)

    /** Read-modify-write of one user's file under the store lock. */
    @Synchronized
    fun <T> update(email: String, block: (JSONObject) -> T): T {
        val u = readUser(email)
        val result = block(u)
        writeJson(userFile(email), u)
        return result
    }

    private fun readUser(email: String): JSONObject {
        val u = readJson(userFile(email))
        for (k in listOf("sleep", "behavior", "walks", "assignments", "results", "chat")) if (!u.has(k)) u.put(k, JSONArray())
        if (!u.has("cat")) u.put("cat", JSONObject().put("name", "").put("level", 1).put("exp", 0))
        if (!u.has("next_id")) u.put("next_id", 1)
        return u
    }

    private fun userFile(email: String) = File(dir, "user_" + sha(email.lowercase()).take(24) + ".json")

    private fun readJson(f: File): JSONObject =
        if (f.exists()) runCatching { JSONObject(f.readText(Charsets.UTF_8)) }.getOrElse { JSONObject() } else JSONObject()

    private fun writeJson(f: File, j: JSONObject) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(j.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
    }

    companion object {
        fun nextId(u: JSONObject): Int = u.getInt("next_id").also { u.put("next_id", it + 1) }

        private fun hash(password: String, salt: ByteArray): ByteArray =
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(password.toCharArray(), salt, 60_000, 256)).encoded

        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).hex()
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
        private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
