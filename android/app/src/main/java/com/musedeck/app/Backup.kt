package com.musedeck.app

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Backup pindah HP: seluruh konfigurasi aplikasi (akun, peran,
 * room + token, Supabase, series bible, papan episode, ledger
 * Flow, profil VPN, cookie sesi muse.ai) dibungkus satu file
 * terenkripsi kata sandi pengguna.
 *
 * Format file JSON:
 * { format, version, kdf, iterations, salt, iv, data }
 * salt/iv/data base64. Kunci = PBKDF2-HmacSHA256(kata sandi,
 * salt acak 16 byte, 210.000 iterasi) -> AES-256-GCM.
 *
 * File ini setara kunci masuk semua akun: kata sandi yang lemah
 * = backup yang lemah. Tidak pernah diunggah ke mana pun oleh
 * aplikasi; pengguna sendiri yang memilih lokasi simpan/bagi.
 * Fungsi murni JVM supaya bisa di-unit-test tanpa emulator.
 */
object BackupCrypto {
    const val FORMAT = "timdrama-muse-backup"
    const val VERSION = 1
    private const val ITERATIONS = 210_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256

    class BackupException(message: String) : Exception(message)

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int) =
        SecretKeySpec(
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(PBEKeySpec(password, salt, iterations, KEY_BITS))
                .encoded,
            "AES"
        )

    /** Enkripsi payload JSON -> teks file backup. */
    fun encrypt(password: CharArray, payloadJson: String): String {
        require(password.size >= 8) { "Kata sandi backup minimal 8 karakter." }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            deriveKey(password, salt, ITERATIONS),
            GCMParameterSpec(TAG_BITS, iv)
        )
        val body = cipher.doFinal(payloadJson.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("kdf", "PBKDF2WithHmacSHA256")
            .put("iterations", ITERATIONS)
            .put("salt", encoder.encodeToString(salt))
            .put("iv", encoder.encodeToString(iv))
            .put("data", encoder.encodeToString(body))
            .toString(2)
    }

    /** Dekripsi teks file backup -> payload JSON. Throw bila salah. */
    fun decrypt(password: CharArray, fileText: String): String {
        val obj = try {
            JSONObject(fileText.trim())
        } catch (e: Exception) {
            throw BackupException("File ini bukan backup Tim Drama Muse.")
        }
        if (obj.optString("format") != FORMAT) {
            throw BackupException("File ini bukan backup Tim Drama Muse.")
        }
        if (obj.optInt("version", -1) != VERSION) {
            throw BackupException(
                "Versi backup ${obj.optInt("version")} tidak didukung aplikasi ini."
            )
        }
        val iterations = obj.optInt("iterations", 0)
        if (iterations < 50_000 || iterations > 2_000_000) {
            throw BackupException("Parameter backup tidak wajar, file ditolak.")
        }
        val decoder = Base64.getDecoder()
        val salt: ByteArray
        val iv: ByteArray
        val body: ByteArray
        try {
            salt = decoder.decode(obj.optString("salt"))
            iv = decoder.decode(obj.optString("iv"))
            body = decoder.decode(obj.optString("data"))
        } catch (e: Exception) {
            throw BackupException("Isi backup rusak (bukan base64).")
        }
        if (salt.size < 8 || iv.size != IV_BYTES || body.isEmpty()) {
            throw BackupException("Isi backup rusak (ukuran tidak wajar).")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            deriveKey(password, salt, iterations),
            GCMParameterSpec(TAG_BITS, iv)
        )
        return try {
            String(cipher.doFinal(body), Charsets.UTF_8)
        } catch (e: Exception) {
            throw BackupException(
                "Backup tidak bisa dibuka: kata sandi salah atau file rusak."
            )
        }
    }
}
