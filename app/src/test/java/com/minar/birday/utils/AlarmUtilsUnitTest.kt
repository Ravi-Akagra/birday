package com.minar.birday.utils

import com.minar.birday.model.EventResult
import com.minar.birday.utilities.alarmTriggerMillis
import com.minar.birday.utilities.eventGetsAlarm
import com.minar.birday.utilities.eventTriggerMillis
import com.minar.birday.utilities.eligibleTriggers
import com.minar.birday.utilities.overriddenAlarmTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime


private fun at(zone: String, dateTime: String): ZonedDateTime =
    LocalDateTime.parse(dateTime).atZone(ZoneId.of(zone))

class AlarmUtilsUnitTest {

    @Test
    fun the_alarm_rings_on_the_event_day_at_the_chosen_time() {
        val now = at("Europe/Rome", "2026-05-10T07:00:00")
        val trigger = alarmTriggerMillis(LocalDate.of(2026, 5, 11), 9, 30, now)
        val expected = ZonedDateTime.of(
            LocalDate.of(2026, 5, 11), LocalTime.of(9, 30), ZoneId.of("Europe/Rome")
        ).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun an_event_today_still_rings_when_the_time_is_yet_to_come() {
        val now = at("Europe/Rome", "2026-05-10T07:00:00")
        assertNotNull(alarmTriggerMillis(LocalDate.of(2026, 5, 10), 9, 30, now))
    }

    @Test
    fun a_time_already_passed_sets_no_alarm() {
        val now = at("Europe/Rome", "2026-05-10T10:00:00")
        assertNull(alarmTriggerMillis(LocalDate.of(2026, 5, 10), 9, 30, now))
    }

    @Test
    fun the_day_the_clocks_go_forward_still_rings_at_the_local_time() {
        // Rome, March 29 2026: the clocks go forward at 2, an 8:30 alarm still exists that day
        val now = at("Europe/Rome", "2026-03-28T12:00:00")
        val trigger = alarmTriggerMillis(LocalDate.of(2026, 3, 29), 8, 30, now)
        val expected = ZonedDateTime.parse("2026-03-29T08:30:00+02:00").toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun ignored_events_get_no_alarm() {
        val event = EventResult(id = 1, name = "X", favorite = null, originalDate = LocalDate.of(2000, 1, 1))
        assertFalse(eventGetsAlarm(event, false))
        assertFalse(eventGetsAlarm(event, true))
    }

    @Test
    fun non_favorite_events_follow_the_favorites_rule() {
        val event = EventResult(id = 1, name = "X", favorite = false, originalDate = LocalDate.of(2000, 1, 1))
        assertTrue(eventGetsAlarm(event, false))
        assertFalse(eventGetsAlarm(event, true))
    }

    @Test
    fun favorite_events_always_get_an_alarm() {
        val event = EventResult(id = 1, name = "X", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        assertTrue(eventGetsAlarm(event, false))
        assertTrue(eventGetsAlarm(event, true))
    }

    // The yearly roll: a stopped or missed alarm comes back on its own next year
    @Test
    fun a_stopped_alarm_rings_again_the_same_day_next_year() {
        val now = at("Europe/Rome", "2026-05-10T10:00:00")
        val trigger = eventTriggerMillis(LocalDate.of(2026, 5, 10), 9, 30, now)
        val expected = ZonedDateTime.of(
            LocalDate.of(2027, 5, 10), LocalTime.of(9, 30), ZoneId.of("Europe/Rome")
        ).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun an_event_today_still_rings_today_while_its_time_is_ahead() {
        val now = at("Europe/Rome", "2026-05-10T07:00:00")
        val trigger = eventTriggerMillis(LocalDate.of(2026, 5, 10), 9, 30, now)
        val expected = ZonedDateTime.of(
            LocalDate.of(2026, 5, 10), LocalTime.of(9, 30), ZoneId.of("Europe/Rome")
        ).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun february_29_rolls_to_february_28_next_year() {
        // 2028 is a leap year: an alarm on Feb 29 whose time passed comes back on Feb 28, 2029
        val now = at("Europe/Rome", "2028-02-29T23:00:00")
        val trigger = eventTriggerMillis(LocalDate.of(2028, 2, 29), 20, 0, now)
        val expected = ZonedDateTime.of(
            LocalDate.of(2029, 2, 28), LocalTime.of(20, 0), ZoneId.of("Europe/Rome")
        ).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    @Test
    fun a_future_event_keeps_its_own_date() {
        val now = at("Europe/Rome", "2026-05-10T07:00:00")
        val trigger = eventTriggerMillis(LocalDate.of(2026, 12, 25), 9, 30, now)
        val expected = ZonedDateTime.of(
            LocalDate.of(2026, 12, 25), LocalTime.of(9, 30), ZoneId.of("Europe/Rome")
        ).toInstant().toEpochMilli()
        assertEquals(expected, trigger)
    }

    // Per-event overrides of the global alarm time
    @Test
    fun an_event_with_its_own_time_overrides_the_global_one() {
        val event = EventResult(
            id = 1, name = "X", favorite = false,
            originalDate = LocalDate.of(2000, 1, 1), alarmHour = 9, alarmMinute = 30
        )
        assertEquals(Pair(9, 30), overriddenAlarmTime(event, 8, 0))
    }

    @Test
    fun an_event_without_an_override_keeps_the_global_time() {
        val event = EventResult(id = 1, name = "X", favorite = false, originalDate = LocalDate.of(2000, 1, 1))
        assertEquals(Pair(8, 0), overriddenAlarmTime(event, 8, 0))
    }

    @Test
    fun a_lone_hour_is_not_an_override() {
        val event = EventResult(id = 1, name = "X", favorite = false, originalDate = LocalDate.of(2000, 1, 1), alarmHour = 9)
        assertEquals(Pair(8, 0), overriddenAlarmTime(event, 8, 0))
    }

    // Merge: events sharing an instant ring together in a single alarm
    @Test
    fun events_ringing_at_the_same_instant_share_one_alarm() {
        val alice = EventResult(id = 1, name = "Alice", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        val bob = EventResult(id = 2, name = "Bob", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        val groups = eligibleTriggers(listOf(alice, bob), false) { 1000L }
        assertEquals(1, groups.size)
        assertEquals(listOf(1, 2), groups[1000L]?.map { it.id })
    }

    @Test
    fun events_ringing_at_different_instants_get_separate_alarms() {
        val alice = EventResult(id = 1, name = "Alice", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        val bob = EventResult(id = 2, name = "Bob", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        val groups = eligibleTriggers(listOf(alice, bob), false) { event ->
            if (event.id == 1) 1000L else 2000L
        }
        assertEquals(2, groups.size)
        assertEquals(listOf(1), groups[1000L]?.map { it.id })
        assertEquals(listOf(2), groups[2000L]?.map { it.id })
    }

    @Test
    fun ignored_events_never_ring_even_with_a_trigger() {
        val ignored = EventResult(id = 1, name = "X", favorite = null, originalDate = LocalDate.of(2000, 1, 1))
        val groups = eligibleTriggers(listOf(ignored), false) { 1000L }
        assertTrue(groups.isEmpty())
    }

    @Test
    fun non_favorites_are_dropped_when_only_favorites_ring() {
        val alice = EventResult(id = 1, name = "Alice", favorite = true, originalDate = LocalDate.of(2000, 1, 1))
        val bob = EventResult(id = 2, name = "Bob", favorite = false, originalDate = LocalDate.of(2000, 1, 1))
        val groups = eligibleTriggers(listOf(alice, bob), true) { 1000L }
        assertEquals(listOf(1), groups[1000L]?.map { it.id })
    }
}
