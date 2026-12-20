package io.github.shmemcat.shmemplay.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaylistNamesTest {
    @Test fun `adds m3u extension once`() {
        assertEquals("Road trip.m3u", PlaylistNames.fileName(" Road trip "))
        assertEquals("Road trip.m3u8", PlaylistNames.fileName("Road trip.m3u8"))
    }

    @Test fun `rejects separators reserved names control chars and dot stems`() {
        for (bad in listOf(
            "a/b",
            "CON",
            "CON.extra.m3u",
            "nul.txt.m3u8",
            "..m3u",
            "...m3u",
            "Mix .m3u",
            "Mix..m3u",
            "Bad\tName",
            "Bad\u0000Name",
        )) {
            assertThrows("Expected rejection for '$bad'", IllegalArgumentException::class.java) {
                PlaylistNames.fileName(bad)
            }
        }
    }
}
