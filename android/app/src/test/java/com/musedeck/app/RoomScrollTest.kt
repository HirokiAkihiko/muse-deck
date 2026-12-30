package com.musedeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regresi bug scroll drama20: masuk room kadang terlempar ke
 * pesan lama, dan rebuild daftar pesan menarik pembaca riwayat.
 */
class RoomScrollTest {

    // Viewport 1000px, isi 10000px, ambang dekat-bawah 160px.
    private val viewport = 1000
    private val content = 10000
    private val threshold = 160

    @Test
    fun `jarak dari bawah dihitung dari posisi scroll`() {
        assertEquals(
            9000,
            chatDistanceFromBottom(0, viewport, content)
        )
        assertEquals(
            0,
            chatDistanceFromBottom(9000, viewport, content)
        )
        // Isi lebih pendek dari viewport: tidak ada jarak.
        assertEquals(
            0,
            chatDistanceFromBottom(0, viewport, 400)
        )
    }

    @Test
    fun `dekat bawah hanya dalam ambang`() {
        assertTrue(
            chatNearBottom(9000, viewport, content, threshold)
        )
        assertTrue(
            chatNearBottom(8840, viewport, content, threshold)
        )
        assertFalse(
            chatNearBottom(8839, viewport, content, threshold)
        )
        assertFalse(
            chatNearBottom(0, viewport, content, threshold)
        )
    }

    @Test
    fun `muat pertama dan pesan sendiri selalu ke bawah`() {
        // Masuk room: posisi awal di atas pun wajib ke terbaru.
        assertTrue(
            chatShouldStickToBottom(
                pendingInitialScroll = true,
                forceBottomOnce = false,
                wasNearBottom = false
            )
        )
        // Pesan sendiri terkirim saat membaca di atas.
        assertTrue(
            chatShouldStickToBottom(
                pendingInitialScroll = false,
                forceBottomOnce = true,
                wasNearBottom = false
            )
        )
    }

    @Test
    fun `pesan baru tidak menarik pembaca riwayat`() {
        assertFalse(
            chatShouldStickToBottom(
                pendingInitialScroll = false,
                forceBottomOnce = false,
                wasNearBottom = false
            )
        )
        // Pembaca yang sudah di bawah ikut turun.
        assertTrue(
            chatShouldStickToBottom(
                pendingInitialScroll = false,
                forceBottomOnce = false,
                wasNearBottom = true
            )
        )
    }

    @Test
    fun `tombol lompat hanya saat jauh dari bawah`() {
        assertTrue(
            chatShowJumpToBottom(0, viewport, content, threshold)
        )
        assertTrue(
            chatShowJumpToBottom(
                4000, viewport, content, threshold
            )
        )
        assertFalse(
            chatShowJumpToBottom(
                9000, viewport, content, threshold
            )
        )
        assertFalse(
            chatShowJumpToBottom(0, viewport, 400, threshold)
        )
    }

    @Test
    fun `posisi sesudah rebuild menempel atau dipulihkan`() {
        // Stick: mendarat persis di pesan terbaru.
        assertEquals(
            9000,
            chatRestoredScrollY(
                previousScrollY = 0,
                viewportHeight = viewport,
                contentHeight = content,
                stickToBottom = true
            )
        )
        // Membaca di atas: posisi dipertahankan apa adanya,
        // walau isi bertambah pesan baru di bawah.
        assertEquals(
            3000,
            chatRestoredScrollY(
                previousScrollY = 3000,
                viewportHeight = viewport,
                contentHeight = content + 500,
                stickToBottom = false
            )
        )
        // Posisi lama di luar rentang dijepit, bukan crash.
        assertEquals(
            9000,
            chatRestoredScrollY(
                previousScrollY = 99999,
                viewportHeight = viewport,
                contentHeight = content,
                stickToBottom = false
            )
        )
        assertEquals(
            0,
            chatRestoredScrollY(
                previousScrollY = 3000,
                viewportHeight = viewport,
                contentHeight = 400,
                stickToBottom = false
            )
        )
    }
}
