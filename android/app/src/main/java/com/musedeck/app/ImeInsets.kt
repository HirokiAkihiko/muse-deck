package com.musedeck.app

/**
 * Bottom padding for the root shell under edge-to-edge
 * (targetSdk 35): adjustResize no longer shrinks the window on
 * Android 15+, so the IME inset must be applied by hand or the
 * keyboard covers the chat composer. The larger of the system
 * navigation bar and the keyboard wins; they never stack.
 */
fun imeAwareBottomPadding(systemBarBottom: Int, imeBottom: Int): Int =
    maxOf(systemBarBottom, imeBottom)

/** Keyboard counts as shown only with a real IME inset. */
fun keyboardShown(imeBottom: Int): Boolean = imeBottom > 0
