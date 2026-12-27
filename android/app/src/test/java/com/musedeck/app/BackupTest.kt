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
    fun foreignFileRejected() {
        assertThrows(BackupCrypto.BackupException::class.java) {
            BackupCrypto.decrypt("kata-sandi-kuat".toCharArray(), """{"hello":1}""")
        }
    }
}
