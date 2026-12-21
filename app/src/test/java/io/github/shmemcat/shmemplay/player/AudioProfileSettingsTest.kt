package io.github.shmemcat.shmemplay.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class AudioProfileSettingsTest {
    @Test
    fun allBuiltInPresetsHaveTenValidHalfDbBandsAndSafePreamp() {
        assertTrue(EqProfile.SOUND_PRESETS.isNotEmpty())
        assertTrue(EqProfile.DEVICE_PRESETS.any { it.name == "Sony WH-1000XM5" })
        assertTrue(EqProfile.DEVICE_PRESETS.any { it.name == "AirPods Pro 2" })
        assertTrue(EqProfile.DEVICE_PRESETS.any { it.name == "Tribit XSound Go" })

        EqProfile.PRESET_LIST.forEach { preset ->
            assertEquals("${preset.name} band count", 10, preset.bandGainsDb.size)
            assertTrue(
                "${preset.name} preamp in bounds",
                preset.preGainDb in EqProfile.MIN_BAND_DB..EqProfile.MAX_BAND_DB,
            )
            assertEquals(
                "${preset.name} preamp in 0.5 dB steps",
                (preset.preGainDb * 2f).roundToInt() / 2f,
                preset.preGainDb,
                0.001f,
            )
            val maxBoost = preset.bandGainsDb.maxOrNull()?.coerceAtLeast(0f) ?: 0f
            assertTrue(
                "${preset.name} preamp (${preset.preGainDb}) should offset max boost (+$maxBoost)",
                preset.preGainDb <= -maxBoost + 0.001f,
            )
            preset.bandGainsDb.forEach { gain ->
                assertTrue(gain in EqProfile.MIN_BAND_DB..EqProfile.MAX_BAND_DB)
                assertEquals((gain * 2f).roundToInt() / 2f, gain, 0.001f)
            }
        }
    }

    @Test
    fun suggestedPresetForBluetoothNameMatchesKnownDevices() {
        assertEquals("Sony WH-1000XM5", EqProfile.suggestedPresetForBluetoothName("WH-1000XM5")?.name)
        assertEquals("Sony WH-1000XM5", EqProfile.suggestedPresetForBluetoothName("LE_WH-1000XM5")?.name)
        assertEquals("AirPods Pro 2", EqProfile.suggestedPresetForBluetoothName("Emily's AirPods Pro")?.name)
        assertEquals("Tribit XSound Go", EqProfile.suggestedPresetForBluetoothName("Tribit XSound Go")?.name)
        assertNull(EqProfile.suggestedPresetForBluetoothName("AirPods"))
        assertNull(EqProfile.suggestedPresetForBluetoothName("Living Room Speaker"))
    }
}
