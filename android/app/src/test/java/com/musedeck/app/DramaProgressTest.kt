package com.musedeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DramaProgressTest {

    @Test
    fun `progress counts done and picks current stage`() {
        val p = episodeProgress(
            mapOf("Brief" to 2, "Naskah" to 2, "Adegan" to 1)
        )
        assertEquals(2, p.done)
        assertEquals(8, p.total)
        assertEquals(25, p.percent)
        assertEquals("Adegan", p.currentStage)
    }

    @Test
    fun `progress all done has no current stage`() {
        val p = episodeProgress(EPISODE_STAGES.associateWith { 2 })
        assertEquals(100, p.percent)
        assertNull(p.currentStage)
    }

    @Test
    fun `progress empty starts at Brief`() {
        val p = episodeProgress(emptyMap())
        assertEquals(0, p.percent)
        assertEquals("Brief", p.currentStage)
    }

    @Test
    fun `room tasks override local board per stage`() {
        val merged = mergedStageStates(
            local = mapOf("Brief" to 2, "Naskah" to 0),
            taskTitlesStatuses = listOf(
                episodeTaskTitle("Naskah") to "done",
                episodeTaskTitle("Adegan") to "doing",
                "Tugas biasa" to "done"
            )
        )
        assertEquals(2, merged["Brief"])
        assertEquals(2, merged["Naskah"])
        assertEquals(1, merged["Adegan"])
    }

    @Test
    fun `stage and task status round-trip`() {
        for (state in 0..2) {
            assertEquals(state, taskStatusToStage(stageToTaskStatus(state)))
        }
        assertEquals(1, taskStatusToStage("blocked"))
        assertEquals("Naskah", stageFromTaskTitle(episodeTaskTitle("Naskah")))
        assertNull(stageFromTaskTitle("🎬 Episode · BukanTahap"))
        assertNull(stageFromTaskTitle("Naskah"))
    }

    @Test
    fun `role work working then late then replied`() {
        val now = 1_000_000_000L
        assertEquals(
            RoleWork.WORKING,
            roleWorkStatus(now - 60_000, null, MemberPresence.READY, true, now)
        )
        assertEquals(
            RoleWork.LATE,
            roleWorkStatus(
                now - ROLE_LATE_AFTER_MS, null,
                MemberPresence.READY, true, now
            )
        )
        // Balasan sesudah panggilan: tidak lagi bekerja.
        assertEquals(
            RoleWork.REPLIED,
            roleWorkStatus(now - 60_000, now - 1_000, null, true, now)
        )
        // Balasan lama sebelum panggilan tidak membersihkan pending.
        assertEquals(
            RoleWork.WORKING,
            roleWorkStatus(now - 60_000, now - 120_000, null, true, now)
        )
    }

    @Test
    fun `role work standby offline and not member`() {
        val now = 1_000_000_000L
        assertEquals(
            RoleWork.READY,
            roleWorkStatus(null, null, MemberPresence.READY, true, now)
        )
        assertEquals(
            RoleWork.POLLING,
            roleWorkStatus(null, null, MemberPresence.POLLING, true, now)
        )
        assertEquals(
            RoleWork.OFFLINE,
            roleWorkStatus(null, null, MemberPresence.OFFLINE, true, now)
        )
        assertEquals(
            RoleWork.NOT_MEMBER,
            roleWorkStatus(null, null, null, false, now)
        )
    }

    @Test
    fun `pending work survives json round-trip`() {
        val map = mapOf(
            pendingWorkKey("drama-abc", "Manager") to
                PendingWork(123_456L, 42L),
            pendingWorkKey("drama-abc", "Audio") to
                PendingWork(999L, 7L)
        )
        val back = pendingWorkFromJson(pendingWorkToJson(map))
        assertEquals(map, back)
        assertTrue(pendingWorkFromJson(null).isEmpty())
        assertTrue(pendingWorkFromJson("bukan json").isEmpty())
        assertTrue(pendingWorkFromJson("{\"x\":{}}").isEmpty())
    }

    @Test
    fun `jalankan tim calls manager and every role`() {
        val text = jalankanTimText()
        assertTrue(text.startsWith("@Manager jalankan tim"))
        for (s in listOf("@Naskah", "@Produksi", "@Audio",
            "@Branding", "@Channel")) {
            assertTrue(text.contains(s))
        }
        assertTrue(text.contains("Jangan menunggu @all"))
    }

    @Test
    fun `ping only after ten silent minutes`() {
        val now = 1_000_000_000L
        assertTrue(pingRoleText("Channel").startsWith("@Channel ping"))
        assertTrue(shouldPingRole(now - ROLE_LATE_AFTER_MS, null, now))
        assertTrue(!shouldPingRole(now - 60_000, null, now))
        assertTrue(!shouldPingRole(
            now - ROLE_LATE_AFTER_MS, now - 60_000, now))
        assertTrue(!shouldPingRole(null, null, now))
    }
}
