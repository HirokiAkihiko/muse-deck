package com.musedeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoleAssignmentTest {
    @Test
    fun choosingAccountFromAnotherRoleMovesIt() {
        val (next, movedFrom) = moveRoleAssignment(
            mapOf("manager" to "acc1", "naskah" to "acc2"),
            "naskah", "acc1"
        )
        assertEquals(mapOf("naskah" to "acc1"), next)
        assertEquals("manager", movedFrom)
    }

    @Test
    fun clearAssignmentAndFreshAssign() {
        val (cleared, movedClear) = moveRoleAssignment(
            mapOf("manager" to "acc1"), "manager", null
        )
        assertEquals(emptyMap<String, String>(), cleared)
        assertNull(movedClear)
        val (assigned, movedAssign) = moveRoleAssignment(
            mapOf("manager" to "acc1"), "audio", "acc3"
        )
        assertEquals(
            mapOf("manager" to "acc1", "audio" to "acc3"), assigned
        )
        assertNull(movedAssign)
    }

    @Test
    fun activationBoundToAccountThatGotSetup() {
        assertTrue(
            aiActivationBelongsToAccount("acc1", false, "acc1")
        )
        // Ganti akun peran: setup akun lama tidak membuat
        // akun baru tampil Aktif.
        assertFalse(
            aiActivationBelongsToAccount("acc1", false, "acc2")
        )
        assertFalse(
            aiActivationBelongsToAccount("acc1", false, null)
        )
        // Nilai lama tanpa ikatan akun: dihitung sekali untuk
        // akun yang sedang ditugaskan, lalu ditingkatkan.
        assertTrue(
            aiActivationBelongsToAccount(null, true, "acc1")
        )
        assertFalse(
            aiActivationBelongsToAccount(null, false, "acc1")
        )
    }
}
