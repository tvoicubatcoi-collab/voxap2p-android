package org.voxap2p.android

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object RoomCrypto {
    private val rng = SecureRandom()
    private var cachedSeed = ""
    private var cachedKey: SecretKeySpec? = null

    fun topicForRoom(roomId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("voxap2p-v2:${roomId.trim()}".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "voxap2p/v2/room/${hex.take(32)}"
    }

    private fun deriveKey(roomId: String, password: String): SecretKeySpec? {
        if (password.isEmpty()) return null
        val seed = "$roomId:$password"
        if (seed == cachedSeed && cachedKey != null) return cachedKey
        val spec = PBEKeySpec(
            password.toCharArray(),
            "voxap2p-salt-v2:$roomId".toByteArray(Charsets.UTF_8),
            100_000,
            256
        )
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        cachedKey = SecretKeySpec(raw, "AES")
        cachedSeed = seed
        return cachedKey
    }

    fun encode(payload: JSONObject, roomId: String, password: String): String {
        val plain = payload.toString()
        val key = deriveKey(roomId, password) ?: return plain
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("enc", 1)
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("data", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .toString()
    }

    fun decode(raw: String, roomId: String, password: String): JSONObject? {
        return try {
            val obj = JSONObject(raw)
            if (obj.optInt("enc", 0) == 1) {
                val key = deriveKey(roomId, password) ?: return null
                val iv = Base64.decode(obj.getString("iv"), Base64.DEFAULT)
                val data = Base64.decode(obj.getString("data"), Base64.DEFAULT)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(data).toString(Charsets.UTF_8)
                JSONObject(plain)
            } else {
                obj
            }
        } catch (_: Exception) {
            null
        }
    }
}
