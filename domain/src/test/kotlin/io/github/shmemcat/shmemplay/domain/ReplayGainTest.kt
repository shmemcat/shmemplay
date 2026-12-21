package io.github.shmemcat.shmemplay.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

class ReplayGainTest {

    @Test
    fun parsesGainAndPeakStrings() {
        assertEquals(-6.42f, ReplayGainParser.parseGainDb("-6.42 dB")!!, 1e-4f)
        assertEquals(2.5f, ReplayGainParser.parseGainDb("+2.5 dB")!!, 1e-4f)
        assertEquals(-3.0f, ReplayGainParser.parseGainDb(" -3 ")!!, 1e-4f)
        assertNull(ReplayGainParser.parseGainDb("invalid"))
        assertEquals(0.987654f, ReplayGainParser.parsePeak("0.987654")!!, 1e-6f)
        assertNull(ReplayGainParser.parsePeak("0"))
        // Opus R128: -1280 / 256 = -5 dB relative to -23 LUFS -> 0.0 dB relative to -18 LUFS
        assertEquals(0.0f, ReplayGainParser.parseR128GainDb("-1280")!!, 1e-4f)
    }

    @Test
    fun readsId3TxxxReplayGainAlongsideArtistsAndGenres() {
        val tpe1 = id3v23Frame("TPE1", byteArrayOf(3) + "Artist One".toByteArray(Charsets.UTF_8))
        val tcon = id3v23Frame("TCON", byteArrayOf(3) + "Electronic".toByteArray(Charsets.UTF_8))
        val rgTrack = id3v23Frame(
            "TXXX",
            byteArrayOf(0) + "REPLAYGAIN_TRACK_GAIN".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + "-7.25 dB".toByteArray(Charsets.ISO_8859_1),
        )
        val rgPeak = id3v23Frame(
            "TXXX",
            byteArrayOf(3) + "replaygain_track_peak".toByteArray(Charsets.UTF_8) + byteArrayOf(0) + "0.9123".toByteArray(Charsets.UTF_8),
        )
        val rgAlbum = id3v23Frame(
            "TXXX",
            byteArrayOf(0) + "REPLAYGAIN_ALBUM_GAIN".toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + "-5.50 dB".toByteArray(Charsets.ISO_8859_1),
        )
        val frames = tpe1 + tcon + rgTrack + rgPeak + rgAlbum
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((frames.size shr 21) and 0x7F).toByte(),
            ((frames.size shr 14) and 0x7F).toByte(),
            ((frames.size shr 7) and 0x7F).toByte(),
            (frames.size and 0x7F).toByte(),
        )
        val parsed = AudioTextTags.read(ByteArrayInputStream(header + frames))
        assertEquals(listOf("Artist One"), parsed.artists)
        assertEquals(listOf("Electronic"), parsed.genres)
        assertNotNull(parsed.replayGain.trackGainDb)
        assertEquals(-7.25f, parsed.replayGain.trackGainDb!!, 1e-4f)
        assertEquals(0.9123f, parsed.replayGain.trackPeak!!, 1e-4f)
        assertEquals(-5.50f, parsed.replayGain.albumGainDb!!, 1e-4f)
    }

    @Test
    fun readsUtf16LeTxxxWithoutSecondBomAndIgnoresMalformedUnrelatedTxxx() {
        val tpe1 = id3v23Frame("TPE1", byteArrayOf(3) + "Radiohead".toByteArray(Charsets.UTF_8))
        val tcon = id3v23Frame("TCON", byteArrayOf(3) + "Alternative".toByteArray(Charsets.UTF_8))
        // Corrupted unrelated TXXX frame with invalid encoding byte 99 must not break tag parsing
        val badTxxx = id3v23Frame("TXXX", byteArrayOf(99, 0x41, 0x00, 0x42))
        // UTF-16LE with BOM on description and NO BOM on value (common in taggers like Mp3tag/foobar2000)
        val descLe = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "REPLAYGAIN_TRACK_GAIN".toByteArray(Charsets.UTF_16LE)
        val valLeNoBom = "-8.15 dB".toByteArray(Charsets.UTF_16LE)
        val utf16Txxx = id3v23Frame("TXXX", byteArrayOf(1) + descLe + byteArrayOf(0, 0) + valLeNoBom)

        val frames = tpe1 + tcon + badTxxx + utf16Txxx
        val header = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
            ((frames.size shr 21) and 0x7F).toByte(),
            ((frames.size shr 14) and 0x7F).toByte(),
            ((frames.size shr 7) and 0x7F).toByte(),
            (frames.size and 0x7F).toByte(),
        )
        val parsed = AudioTextTags.read(ByteArrayInputStream(header + frames))
        assertEquals(listOf("Radiohead"), parsed.artists)
        assertEquals(listOf("Alternative"), parsed.genres)
        assertEquals(-8.15f, parsed.replayGain.trackGainDb!!, 1e-4f)
    }

    @Test
    fun readsFlacVorbisCommentReplayGain() {
        val commentBlock = buildVorbisComment(
            "GENRE=Jazz",
            "ARTIST=Miles Davis",
            "REPLAYGAIN_TRACK_GAIN=-4.10 dB",
            "REPLAYGAIN_TRACK_PEAK=0.85",
            "REPLAYGAIN_ALBUM_GAIN=-3.20 dB",
            "REPLAYGAIN_ALBUM_PEAK=0.95",
        )
        val flac = ByteArrayOutputStream().apply {
            write("fLaC".toByteArray(Charsets.US_ASCII))
            write(0x84) // last block + type 4 (VORBIS_COMMENT)
            write((commentBlock.size shr 16) and 0xFF)
            write((commentBlock.size shr 8) and 0xFF)
            write(commentBlock.size and 0xFF)
            write(commentBlock)
        }.toByteArray()
        val parsed = AudioTextTags.read(ByteArrayInputStream(flac))
        assertEquals(listOf("Miles Davis"), parsed.artists)
        assertEquals(listOf("Jazz"), parsed.genres)
        assertEquals(-4.10f, parsed.replayGain.trackGainDb!!, 1e-4f)
        assertEquals(0.85f, parsed.replayGain.trackPeak!!, 1e-4f)
        assertEquals(-3.20f, parsed.replayGain.albumGainDb!!, 1e-4f)
        assertEquals(0.95f, parsed.replayGain.albumPeak!!, 1e-4f)
    }

    @Test
    fun computesGainWithModesPreampFallbackAndAntiClipping() {
        val rg = ReplayGainData(
            trackGainDb = -6.0f,
            trackPeak = 0.9f,
            albumGainDb = +4.0f,
            albumPeak = 0.9f,
        )
        // Disabled always returns unity
        assertEquals(
            1.0f,
            ReplayGainCalculator.computeLinearGain(false, rg, ReplayGainMode.TRACK, false, 3f, -2f, true),
            1e-5f,
        )
        // Track mode: -6 dB -> ~0.501187
        val trackLinear = ReplayGainCalculator.computeLinearGain(true, rg, ReplayGainMode.TRACK, false, 0f, 0f, true)
        assertEquals(10.0.pow(-6.0 / 20.0).toFloat(), trackLinear, 1e-4f)

        // Album mode with clipping prevention: +4 dB linear is 1.5848, peak 0.9 -> 1.5848 * 0.9 > 1.0 -> capped at 1 / 0.9
        val clippedLinear = ReplayGainCalculator.computeLinearGain(true, rg, ReplayGainMode.ALBUM, false, 0f, 0f, true)
        assertEquals(1.0f / 0.9f, clippedLinear, 1e-4f)

        // Smart mode picks album gain in album context, track gain otherwise
        val smartAlbum = ReplayGainCalculator.computeLinearGain(true, rg, ReplayGainMode.SMART, true, 0f, 0f, false)
        val smartTrack = ReplayGainCalculator.computeLinearGain(true, rg, ReplayGainMode.SMART, false, 0f, 0f, false)
        assertTrue(smartAlbum > smartTrack)

        // Missing tags fall back to fallbackGainDb + preampDb
        val fallback = ReplayGainCalculator.computeLinearGain(true, null, ReplayGainMode.TRACK, false, 2f, -4f, true)
        assertEquals(10.0.pow(-2.0 / 20.0).toFloat(), fallback, 1e-4f)
    }

    private fun id3v23Frame(id: String, payload: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(id.toByteArray(Charsets.US_ASCII))
        write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array())
        write(0)
        write(0)
        write(payload)
    }.toByteArray()

    private fun buildVorbisComment(vararg entries: String): ByteArray = ByteArrayOutputStream().apply {
        val vendor = "test".toByteArray(Charsets.UTF_8)
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(vendor.size).array())
        write(vendor)
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(entries.size).array())
        entries.forEach { entry ->
            val bytes = entry.toByteArray(Charsets.UTF_8)
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bytes.size).array())
            write(bytes)
        }
    }.toByteArray()
}
