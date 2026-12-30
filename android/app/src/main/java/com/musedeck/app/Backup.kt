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

    /**
     * Cek format file TANPA kata sandi, supaya UI bisa menolak
     * file yang salah sebelum meminta kata sandi. Membedakan:
     * bukan backup, backup format PC lama (impor lewat PC),
     * versi tidak didukung, dan file rusak.
     */
    fun validateFormat(fileText: String) {
        val obj = try {
            JSONObject(fileText.trim())
        } catch (e: Exception) {
            throw BackupException(
                "File ini bukan backup Tim Drama Muse. Tidak ada yang diubah."
            )
        }
        if (obj.optString("magic") == "muse-deck-backup") {
            throw BackupException(
                "File ini backup format PC lama. Impor lewat aplikasi PC " +
                    "(menu Impor Backup), lalu ekspor ulang dari sana " +
                    "supaya bisa dipulihkan di HP. Tidak ada yang diubah."
            )
        }
        if (obj.optString("format") != FORMAT) {
            throw BackupException(
                "File ini bukan backup Tim Drama Muse. Tidak ada yang diubah."
            )
        }
        if (obj.optInt("version", -1) != VERSION) {
            throw BackupException(
                "Versi backup ${obj.optInt("version")} tidak didukung " +
                    "aplikasi ini. Perbarui aplikasi lalu coba lagi."
            )
        }
        if (obj.optString("kdf") != "PBKDF2WithHmacSHA256" ||
            obj.optString("salt").isEmpty() ||
            obj.optString("iv").isEmpty() ||
            obj.optString("data").isEmpty()
        ) {
            throw BackupException(
                "File backup Tim Drama ini rusak (bagian enkripsinya " +
                    "tidak lengkap). Tidak ada yang diubah."
            )
        }
    }

    /** Dekripsi teks file backup -> payload JSON. Throw bila salah. */
    fun decrypt(password: CharArray, fileText: String): String {
        validateFormat(fileText)
        val obj = JSONObject(fileText.trim())
        val iterations = obj.optInt("iterations", 0)
        if (iterations < 50_000 || iterations > 2_000_000) {
            throw BackupException("Parameter enkripsi backup ini tidak wajar, file ditolak. Tidak ada yang diubah.")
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
            throw BackupException("File backup ini rusak (isinya tidak terbaca). Tidak ada yang diubah.")
        }
        if (salt.size < 8 || iv.size != IV_BYTES || body.isEmpty()) {
            throw BackupException("File backup ini rusak (ukuran tidak wajar). Tidak ada yang diubah.")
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
                "Backup tidak bisa dibuka: kata sandi salah atau file rusak. Tidak ada yang diubah."
            )
        }
    }
}

/**
 * Sanitasi prefs dari payload backup sebelum masuk
 * SharedPreferences. JSON tidak membedakan Int dan Long:
 * angka kecil (mis. episode_updated_at = 0 dari export PC yang
 * papan episodenya belum disentuh) terbaca org.json sebagai
 * Integer, lalu getter getLong Android meledak
 * ClassCastException setiap aplikasi dibuka (tab Drama
 * membaca episode_updated_at saat startup) — force close
 * permanen sesudah import. Di sini tipe tiap kunci yang
 * dikenal dipaksa ke tipe yang dibaca aplikasi; kunci tak
 * dikenal dipertahankan apa adanya kecuali Int yang selalu
 * dinaikkan ke Long (tidak ada pembaca getInt di aplikasi)
 * dan array/objek yang dijadikan teks (tidak ada pembaca
 * getStringSet; teks tidak bisa meledakkan getter mana pun).
 * Nilai yang tidak bisa dipaksa dibuang, bukan ditebak.
 */
object BackupPrefs {
    private val LONG_KEYS = setOf(
        "episode_updated_at", "lastUpdateCheckMs"
    )
    private val BOOLEAN_KEYS = setOf(
        "onboardingTourDone", "updateAutoCheck",
        "updateNotifyEnabled", "notifyVpnEvents",
        "notifyDownloads", "notifySound", "notifyAgentEvents",
        "vpnDesiredOn", "rooms_migrated", "monitor_mode"
    )
    private val STRING_KEYS = setOf(
        "accounts", "activeAccountId", "profiles",
        "selectedProfileId", "accountFolders", "projects",
        "uiLanguage", "isolationTzMode", "isolationTzCustom",
        "isolationLangMode", "isolationLangCustom", "hubSort",
        "whatsNewSeenVersion", "skippedUpdateVersion",
        "lastKnownUpdateVersion", "downloadTreeUri",
        "activityLog", "recentDownloads", "autoApproveLog",
        "role_assignments", "episode_title", "episode_stages",
        "broadcast_target", "broadcast_draft",
        "broadcast_history", "series_bible", "talk_type",
        "talk_name", "talk_server", "talk_status", "talk_token"
    )

    /** JSONObject prefs -> peta siap tulis (String/Long/Boolean/Double). */
    fun sanitize(obj: JSONObject): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            if (value == null || value == JSONObject.NULL) continue
            val coerced: Any? = when {
                key in LONG_KEYS -> when (value) {
                    is Number -> value.toLong()
                    is String -> value.trim().toLongOrNull()
                    else -> null
                }
                key in BOOLEAN_KEYS -> when (value) {
                    is Boolean -> value
                    is String -> when (value.trim().lowercase()) {
                        "true" -> true
                        "false" -> false
                        else -> null
                    }
                    is Number -> value.toDouble() != 0.0
                    else -> null
                }
                key in STRING_KEYS -> when (value) {
                    is String -> value
                    is Number, is Boolean -> value.toString()
                    is org.json.JSONArray -> {
                        // broadcast_history gaya lama bisa berupa
                        // array baris; gabung newline seperti
                        // format Android. Array lain: teks JSON.
                        val items = (0 until value.length()).map {
                            value.opt(it)
                        }
                        if (key == "broadcast_history" &&
                            items.all { it is String }
                        ) {
                            items.joinToString("\n")
                        } else {
                            value.toString()
                        }
                    }
                    is JSONObject -> value.toString()
                    else -> null
                }
                else -> when (value) {
                    is String, is Boolean -> value
                    is Int, is Long -> (value as Number).toLong()
                    is Double -> value
                    is org.json.JSONArray -> value.toString()
                    else -> null
                }
            }
            if (coerced != null) out[key] = coerced
        }
        return out
    }
}
