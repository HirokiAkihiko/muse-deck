package com.musedeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupTest {
    @Test
    fun roundTrip() {
        val payload = """{"accounts":[{"id":"a1","name":"Manager"}]}"""
        val file = BackupCrypto.encrypt("kata-sandi-kuat".toCharArray(), payload)
        assertTrue(file.contains(BackupCrypto.FORMAT))
        assertTrue(!file.contains("Manager"))
        assertEquals(
            payload,
            BackupCrypto.decrypt("kata-sandi-kuat".toCharArray(), file)
        )
    }

    @Test
    fun wrongPasswordRejected() {
        val file = BackupCrypto.encrypt("kata-sandi-kuat".toCharArray(), "{}")
        assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.decrypt("kata-sandi-salah".toCharArray(), file)
        }
    }

    @Test
    fun validateFormatBeforePassword() {
        val file = BackupCrypto.encrypt("kata-sandi-kuat".toCharArray(), "{}")
        BackupCrypto.validateFormat(file) // tidak throw
        val bukan = assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.validateFormat("""{"data":"AAAA"}""")
        }
        assertTrue(bukan.message!!.contains("bukan backup"))
        val lama = assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.validateFormat(
                """{"magic":"muse-deck-backup","version":1,"kdf":"argon2id","salt":"AA==","nonce":"AA==","ciphertext":"AA=="}"""
            )
        }
        assertTrue(lama.message!!.contains("format PC lama"))
        val rusak = assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.validateFormat(
                """{"format":"timdrama-muse-backup","version":1,"kdf":"PBKDF2WithHmacSHA256"}"""
            )
        }
        assertTrue(rusak.message!!.contains("rusak"))
    }

    @Test
    fun foreignFileRejected() {
        assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.decrypt("kata-sandi-kuat".toCharArray(), """{"hello":1}""")
        }
    }

    @Test
    fun pcPayloadSmallNumbersBecomeLong() {
        // Export PC: episode_updated_at angka JS; 0 bila papan
        // episode belum disentuh. org.json membacanya Integer,
        // dan getLong Android meledak ClassCastException tiap
        // aplikasi dibuka (force close sesudah import).
        val drama = org.json.JSONObject(
            """{"role_assignments":"{}","episode_title":"",""" +
                """"episode_stages":"{}","episode_updated_at":0,""" +
                """"broadcast_history":["satu","dua"],""" +
                """"talk_type":"Telegram"}"""
        )
        val clean = BackupPrefs.sanitize(drama)
        assertEquals(0L, clean["episode_updated_at"])
        assertTrue(clean["episode_updated_at"] is Long)
        assertEquals("satu\ndua", clean["broadcast_history"])
        assertEquals("{}", clean["role_assignments"])

        val musedeck = org.json.JSONObject(
            """{"accounts":"[]","lastUpdateCheckMs":0,""" +
                """"vpnDesiredOn":"true","uiLanguage":"id",""" +
                """"kunciBaru":7}"""
        )
        val cleanMain = BackupPrefs.sanitize(musedeck)
        assertEquals(0L, cleanMain["lastUpdateCheckMs"])
        assertEquals(true, cleanMain["vpnDesiredOn"])
        assertEquals("id", cleanMain["uiLanguage"])
        // Kunci tak dikenal: Int tetap dinaikkan ke Long.
        assertEquals(7L, cleanMain["kunciBaru"])
    }

    @Test
    fun pcPayloadEpochAndGarbageTypes() {
        val drama = org.json.JSONObject(
            """{"episode_updated_at":1798613520000,""" +
                """"episode_title":123,"role_assignments":{"a":"b"},""" +
                """"broadcast_target":null}"""
        )
        val clean = BackupPrefs.sanitize(drama)
        assertEquals(1798613520000L, clean["episode_updated_at"])
        assertEquals("123", clean["episode_title"])
        assertEquals("""{"a":"b"}""", clean["role_assignments"])
        assertTrue(!clean.containsKey("broadcast_target"))
    }
}
