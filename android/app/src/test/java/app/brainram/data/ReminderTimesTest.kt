package app.brainram.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderTimesTest {
    private val zone = ZoneId.of("Europe/Kyiv")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone)

    @Test
    fun morningOffersEveryPreset() {
        // Wednesday 2 Dec 2026, 10:20
        val p = ReminderTimes.presets(at(2026, 12, 2, 10, 20)).associate { it.label to it.at }
        assertEquals(at(2026, 12, 2, 14, 0), p["Later today"])
        assertEquals(at(2026, 12, 2, 19, 0), p["This evening"])
        assertEquals(at(2026, 12, 3, 9, 0), p["Tomorrow morning"])
        assertEquals(at(2026, 12, 5, 9, 0), p["This weekend"])
        assertEquals(at(2026, 12, 7, 9, 0), p["Next week"])
    }

    @Test
    fun fridayNightDropsSameDayPresetsAndTheDuplicateWeekend() {
        val labels = ReminderTimes.presets(at(2026, 12, 4, 21, 30)).map { it.label }
        assertEquals(listOf("Tomorrow morning", "Next week"), labels)
    }

    @Test
    fun weekendOnSaturdayMeansNextSaturday() {
        assertEquals(at(2026, 12, 12, 9, 0), ReminderTimes.weekend(at(2026, 12, 5, 8, 0)))
    }
}
