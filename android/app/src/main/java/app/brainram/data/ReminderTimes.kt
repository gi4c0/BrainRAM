package app.brainram.data

import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** A named reminder time, such as "Tomorrow morning". */
data class ReminderPreset(val label: String, val at: ZonedDateTime)

/** The PRD's reminder presets, worked out from [now] in its zone. */
object ReminderTimes {
    private val MORNING = LocalTime.of(9, 0)
    private val EVENING = LocalTime.of(19, 0)

    /**
     * Presets that are still ahead of [now]; ones that make no sense now, or that
     * land on the same time as an earlier one (Friday's weekend is tomorrow morning),
     * are left out.
     */
    fun presets(now: ZonedDateTime): List<ReminderPreset> = buildList {
        val later = laterToday(now)
        if (later.toLocalDate() == now.toLocalDate() && later.toLocalTime() < EVENING) add(ReminderPreset("Later today", later))
        if (now.toLocalTime() < EVENING.minusHours(1)) add(ReminderPreset("This evening", now.with(EVENING).truncatedTo(ChronoUnit.MINUTES)))
        add(ReminderPreset("Tomorrow morning", tomorrowMorning(now)))
        add(ReminderPreset("This weekend", weekend(now)))
        add(ReminderPreset("Next week", nextWeek(now)))
    }.distinctBy { it.at }

    /** Three hours on, rounded up to the hour. */
    fun laterToday(now: ZonedDateTime): ZonedDateTime =
        now.plusHours(3).truncatedTo(ChronoUnit.HOURS).plusHours(1)

    fun tomorrowMorning(now: ZonedDateTime): ZonedDateTime =
        now.plusDays(1).with(MORNING).truncatedTo(ChronoUnit.MINUTES)

    /** The coming Saturday morning; on a weekend, the next one. */
    fun weekend(now: ZonedDateTime): ZonedDateTime =
        now.with(TemporalAdjusters.next(DayOfWeek.SATURDAY)).with(MORNING).truncatedTo(ChronoUnit.MINUTES)

    /** Next Monday morning. */
    fun nextWeek(now: ZonedDateTime): ZonedDateTime =
        now.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).with(MORNING).truncatedTo(ChronoUnit.MINUTES)
}
