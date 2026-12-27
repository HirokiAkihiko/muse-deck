package com.musedeck.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FileChooserTest {
    @Test
    fun emptyAcceptAllowsEverything() {
        val (type, extra) = fileChooserMimeSpec(null)
        assertEquals("*/*", type)
        assertArrayEquals(emptyArray<String>(), extra)
        assertEquals("*/*", fileChooserMimeSpec(emptyArray()).first)
        assertEquals(
            "*/*",
            fileChooserMimeSpec(arrayOf("", "  ")).first
        )
    }

    @Test
    fun singleMimeBecomesIntentType() {
        val (type, extra) =
            fileChooserMimeSpec(arrayOf("image/*"))
        assertEquals("image/*", type)
        assertArrayEquals(emptyArray<String>(), extra)
    }

    @Test
    fun extensionsBecomeMimeTypes() {
        val (type, extra) =
            fileChooserMimeSpec(arrayOf(".pdf"))
        assertEquals("application/pdf", type)
        assertArrayEquals(emptyArray<String>(), extra)
    }

    @Test
    fun mixedAcceptUsesMimeTypesExtra() {
        val (type, extra) = fileChooserMimeSpec(
            arrayOf("image/*,.pdf", "video/mp4")
        )
        assertEquals("*/*", type)
        assertArrayEquals(
            arrayOf("image/*", "application/pdf", "video/mp4"),
            extra
        )
    }

    @Test
    fun unknownEntriesFallBackToEverything() {
        // An accept list we cannot map must never produce a
        // picker that matches nothing.
        assertEquals(
            "*/*",
            fileChooserMimeSpec(arrayOf(".xyzunknown")).first
        )
        assertEquals(
            "*/*",
            fileChooserMimeSpec(arrayOf("not a mime")).first
        )
    }

    @Test
    fun wildcardWinsOverSpecific() {
        assertEquals(
            "*/*",
            fileChooserMimeSpec(arrayOf("*/*", "image/png")).first
        )
    }

    @Test
    fun dedupePreservesOrderAndDropsBlanks() {
        assertEquals(
            listOf("content://a", "content://b"),
            dedupeChooserUris(
                listOf(
                    "content://a", null, "", " content://b ",
                    "content://a"
                )
            )
        )
        assertEquals(
            emptyList<String>(),
            dedupeChooserUris(listOf(null, ""))
        )
    }

    @Test
    fun outcomeClassification() {
        assertEquals(
            FileChooserOutcome.SELECTED,
            fileChooserOutcome(resultOk = true, uriCount = 2)
        )
        assertEquals(
            FileChooserOutcome.EMPTY,
            fileChooserOutcome(resultOk = true, uriCount = 0)
        )
        assertEquals(
            FileChooserOutcome.CANCELLED,
            fileChooserOutcome(resultOk = false, uriCount = 0)
        )
        assertEquals(
            FileChooserOutcome.CANCELLED,
            fileChooserOutcome(resultOk = false, uriCount = 1)
        )
    }
}
