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
}
