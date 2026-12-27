package com.minar.birday.utilities

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.minar.birday.activities.MainActivity
import com.minar.birday.model.EventResult
import com.minar.birday.persistence.EventDatabase
import com.minar.birday.receivers.EventAlarmReceiver
import java.time.LocalDate
import java.time.ZonedDateTime

// The keys of the event day alarm. The time is kept like the one of the notifications, by
// TimePickerPreference, in "<key>_hour" and "<key>_minute"
const val EVENT_ALARM_ENABLED = "event_alarm_enabled"
const val EVENT_ALARM_HOUR = "event_alarm_hour"
const val EVENT_ALARM_MINUTE = "event_alarm_minute"

// The alarm tone chosen in the settings, kept as a uri string
const val EVENT_ALARM_TONE_URI = "event_alarm_tone_uri"

// The trigger instants (epoch millis, as strings) of the alarm groups currently scheduled. Kept so
// the next scheduleEventAlarms pass can cancel groups that moved to another instant or vanished:
// recomputing the current triggers alone can't see an alarm that is no longer wanted
const val SCHEDULED_EPOCHS_KEY = "scheduled_alarm_epochs"

/**
 * The hour and minute at which the event day alarm rings. Without a time chosen for the alarm
 * itself it keeps the one of the notifications, like the time picker of the settings does
 */
fun alarmTime(context: Context): Pair<Int, Int> {
    val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    val mainHour = prefs.getString("notification_hour", "8")?.toIntOrNull() ?: 8
    val mainMinute = prefs.getString("notification_minute", "0")?.toIntOrNull() ?: 0
    val hour = prefs.getString(EVENT_ALARM_HOUR, mainHour.toString())?.toIntOrNull() ?: mainHour
    val minute = prefs.getString(EVENT_ALARM_MINUTE, mainMinute.toString())?.toIntOrNull() ?: mainMinute
    return Pair(hour, minute)
}

/**
 * The hour and minute the alarm of this very event rings at: its own override when one was chosen
 * in the event, the global one otherwise
 */
fun effectiveAlarmTime(context: Context, event: EventResult): Pair<Int, Int> {
    val (globalHour, globalMinute) = alarmTime(context)
    return overriddenAlarmTime(event, globalHour, globalMinute)
}

/**
 * The hour and minute the alarm of an event rings at: its own override when both were chosen in
 * the event, the global ones otherwise. A lone hour or minute is not an override, since the time
 * picker always sets both together
 */
fun overriddenAlarmTime(event: EventResult, globalHour: Int, globalMinute: Int): Pair<Int, Int> {
    val hour = event.alarmHour
    val minute = event.alarmMinute
    if (hour != null && minute != null) return Pair(hour, minute)
    return Pair(globalHour, globalMinute)
}

/**
 * The tone the alarm of this very event plays: its own override when one was chosen in the event,
 * the global one otherwise
 */
fun effectiveToneUri(context: Context, event: EventResult): Uri {
    val tone = event.alarmToneUri
    if (!tone.isNullOrBlank()) return Uri.parse(tone)
    return eventAlarmSoundUri(context)
}

/**
 * The instant at which the alarm of an event on [date] rings, at [hour] and [minute] of the local
 * time. Null when that moment has already passed: a real alarm doesn't ring after its time
 */
fun alarmTriggerMillis(
    date: LocalDate,
    hour: Int,
    minute: Int,
    now: ZonedDateTime = ZonedDateTime.now(),
): Long? {
    val trigger = date.atTime(hour, minute).atZone(now.zone)
    return if (trigger.isAfter(now)) trigger.toInstant().toEpochMilli() else null
}

/**
 * The instant the next alarm of [event] rings. When the event is today and its alarm time has
 * already passed, the next ring is the same event next year: that's how a stopped or missed alarm
 * comes back on its own, without anyone having to remember to set it again
 */
fun computeEventTrigger(event: EventResult, context: Context, now: ZonedDateTime): Long? {
    val (hour, minute) = effectiveAlarmTime(context, event)
    val date = event.nextDate ?: return null
    return eventTriggerMillis(date, hour, minute, now)
}

/**
 * The instant the next alarm of an event on [date] rings, at [hour] and [minute] of the local time.
 * When the time of [date] has already passed, the event rings the same date next year: that's how a
 * stopped or missed alarm comes back on its own, without anyone having to set it again
 */
fun eventTriggerMillis(date: LocalDate, hour: Int, minute: Int, now: ZonedDateTime): Long? {
    var trigger = alarmTriggerMillis(date, hour, minute, now)
    if (trigger == null) {
        // Today's time is gone: the event rings again next year (Feb 29 clamps to Feb 28)
        trigger = alarmTriggerMillis(date.plusYears(1), hour, minute, now)
    }
    return trigger
}

// Whether an event deserves an alarm: never the ignored ones, and only the favorites when the
// notifications are restricted to them, exactly like the daily check does
fun eventGetsAlarm(event: EventResult, onlyFavorites: Boolean): Boolean {
    // Null means the event is ignored: it never rings, however the favorites setting is
    val favorite = event.favorite ?: return false
    return !onlyFavorites || favorite
}

/**
 * The events that deserve an alarm, grouped by the instant one of them rings: events sharing the
 * very same instant share a single alarm naming all of them. [triggerOf] gives the instant of an
 * event, or null when it has none, so an event whose time is gone doesn't ring
 */
fun eligibleTriggers(
    events: List<EventResult>,
    onlyFavorites: Boolean,
    triggerOf: (EventResult) -> Long?,
): Map<Long, List<EventResult>> {
    val groups = mutableMapOf<Long, MutableList<EventResult>>()
    for (event in events) {
        if (!eventGetsAlarm(event, onlyFavorites)) continue
        val trigger = triggerOf(event) ?: continue
        groups.getOrPut(trigger) { mutableListOf() }.add(event)
    }
    return groups
}

/**
 * (Re)sets a real alarm clock for every event that deserves one, and cancels the rest. Events whose
 * alarm rings at the very same instant share a single alarm naming all of them, so two people
 * celebrating at the same time don't get two alarms. An alarm clock rings even in Doze idle and
 * shows in the status bar, which is what the WorkManager daily check can't promise
 */
fun scheduleEventAlarms(context: Context) {
    val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    val enabled = prefs.getBoolean(EVENT_ALARM_ENABLED, true)
    val onlyFavorites = prefs.getBoolean("notification_only_favorites", false)
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val events = EventDatabase.getBirdayDatabase(context).eventDao().getOrderedEventsStatic()

    // Cancel every group scheduled before: deleted, changed or no longer eligible events must not
    // ring, and a group that moved to another instant would otherwise leave its old alarm behind
    val previouslyScheduled = prefs.getStringSet(SCHEDULED_EPOCHS_KEY, emptySet()) ?: emptySet()
    for (epoch in previouslyScheduled) {
        epoch.toLongOrNull()?.let { alarmManager.cancel(groupAlarmPendingIntent(context, it)) }
    }

    val scheduledEpochs = mutableSetOf<String>()
    if (enabled) {
        val now = ZonedDateTime.now()
        // Group the eligible events by the instant their alarm rings
        val groups = eligibleTriggers(events, onlyFavorites) { event ->
            computeEventTrigger(event, context, now)
        }
        for ((trigger, groupEvents) in groups) {
            val ids = groupEvents.map { it.id }.sorted()
            setGroupAlarm(alarmManager, context, trigger, ids)
            scheduledEpochs.add(trigger.toString())
        }
    }
    prefs.edit { putStringSet(SCHEDULED_EPOCHS_KEY, scheduledEpochs) }
}

// How many minutes the alarm waits before ringing again after the snooze button
const val SNOOZE_MINUTES = 10L

/**
 * Rings again for a whole group after the snooze button: the alarm is simply set for now plus the
 * snooze minutes, with the same ring and the same screen as the one that just rang. Its PendingIntent
 * lives under its own scheme, so a reschedule on app open doesn't cancel a snooze still waiting
 */
fun snoozeEventGroup(context: Context, eventIds: List<Int>, epoch: Long) {
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    setGroupAlarm(
        alarmManager, context, epoch, eventIds,
        trigger = System.currentTimeMillis() + SNOOZE_MINUTES * 60_000L,
        snooze = true
    )
}

private fun setGroupAlarm(
    alarmManager: AlarmManager,
    context: Context,
    epoch: Long,
    eventIds: List<Int>,
    trigger: Long = epoch,
    snooze: Boolean = false,
) {
    val operation = groupAlarmPendingIntent(context, epoch, eventIds, snooze)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
        // No exact alarm permission (API 31-32): a Doze-exempt inexact alarm, still far more
        // reliable than the WorkManager check alone
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, operation)
    } else {
        // A real alarm clock: it rings even in Doze, shows the alarm icon in the status bar, and
        // tapping that icon opens the app
        val showIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(trigger, showIntent), operation)
    }
}

/**
 * The broadcast a group's alarm fires, carrying every id of the group so the receiver can name them
 * all in the one notification. The data uri keeps each group's PendingIntent apart: a snooze lives
 * under its own scheme, so it isn't cancelled by a reschedule of the regular alarm
 */
fun groupAlarmPendingIntent(
    context: Context,
    epoch: Long,
    eventIds: List<Int> = emptyList(),
    snooze: Boolean = false,
): PendingIntent {
    val scheme = if (snooze) "snooze" else "alarm"
    val intent = Intent(context, EventAlarmReceiver::class.java).apply {
        action = EventAlarmReceiver.ACTION_EVENT_ALARM
        data = Uri.parse("birday-event-alarm://$scheme/$epoch")
        putExtra(EventAlarmReceiver.EXTRA_EVENT_IDS, eventIds.toIntArray())
        putExtra(EventAlarmReceiver.EXTRA_TRIGGER_EPOCH, epoch)
    }
    return PendingIntent.getBroadcast(
        context,
        0,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}
