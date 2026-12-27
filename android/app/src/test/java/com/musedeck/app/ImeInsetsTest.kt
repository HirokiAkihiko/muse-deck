package com.musedeck.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeInsetsTest {
    @Test
    fun keyboardInsetWinsOverNavigationBar() {
        // Keyboard up: composer must sit above the keyboard,
        // not above the (smaller) navigation bar inset.
        assertEquals(900, imeAwareBottomPadding(120, 900))
    }

    @Test
    fun navigationBarInsetKeptWhenKeyboardHidden() {
        assertEquals(120, imeAwareBottomPadding(120, 0))
        assertEquals(0, imeAwareBottomPadding(0, 0))
    }

    @Test
    fun keyboardShownOnlyWithImeInset() {
        assertTrue(keyboardShown(900))
        assertFalse(keyboardShown(0))
    }
}
