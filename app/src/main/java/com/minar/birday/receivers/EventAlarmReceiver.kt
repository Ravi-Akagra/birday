package com.minar.birday.receivers

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.preference.PreferenceManager
import com.minar.birday.R
import com.minar.birday.activities.MainActivity
import com.minar.birday.activities.AlarmRingingActivity
import com.minar.birday.model.EventResult
import com.minar.birday.persistence.EventDatabase
import com.minar.birday.utilities.EVENT_ALARM_CHANNEL_ID
import com.minar.birday.utilities.ensureEventAlarmChannel
import com.minar.birday.utilities.effectiveToneUri
import com.minar.birday.utilities.eventAlarmSoundUri
import com.minar.birday.utilities.formatEventList
import com.minar.birday.utilities.scheduleEventAlarms
import com.minar.birday.utilities.snoozeEventGroup

/**
 * Fires when the alarm clock of an event rings, on the day of the event, at the time chosen in the
 * settings or in the event itself. Events sharing the very same instant ring together, in one alarm
 * naming all of them. The alarm rings like a clock alarm: the alarm screen with the looping sound
 * appears over the lock screen, and a loud notification with the snooze and stop buttons covers the
 * cases where the screen is on. It's posted directly, not through WorkManager: that's the whole
 * point, since WorkManager jobs are what gets dropped by Doze, standby and OEM battery killers
 */
class EventAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val eventIds = intent.getIntArrayExtra(EXTRA_EVENT_IDS) ?: intArrayOf()
        if (eventIds.isEmpty()) return
        val epoch = intent.getLongExtra(EXTRA_TRIGGER_EPOCH, 0L)

        when (intent.action) {
            ACTION_EVENT_SNOOZE -> {
                // The snooze button: the notification goes away and the alarm rings again later
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_BASE + minId(eventIds))
                snoozeEventGroup(context, eventIds.toList(), epoch)
            }
            ACTION_EVENT_STOP -> {
                // The stop button: the notification goes away and every event's alarm is set again
                // for its next instant, so a stopped alarm comes back on its own next year
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_BASE + minId(eventIds))
                val pendingResult = goAsync()
                Thread {
                    try {
                        scheduleEventAlarms(context)
                    } finally {
                        pendingResult.finish()
                    }
                }.start()
            }
            ACTION_EVENT_ALARM -> {
                // The database query and the notification go off the main thread
                val pendingResult = goAsync()
                Thread {
                    try {
                        notifyEventDay(context, eventIds, epoch)
                    } finally {
                        pendingResult.finish()
                    }
                }.start()
            }
        }
    }

    private fun notifyEventDay(context: Context, eventIds: IntArray, epoch: Long) {
        try {
            val dao = EventDatabase.getBirdayDatabase(context).eventDao()
            // Load every event of the group, dropping the ones deleted or changed since the alarm
            // was set: the alarm rings for what's still there
            val events = mutableListOf<EventResult>()
            for (id in eventIds) {
                val event = dao.getEventById(id)
                if (event != null) events.add(event)
            }
            if (events.isEmpty()) return
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val surnameFirst = prefs.getBoolean("surname_first", false)
            val text = formatEventList(events, surnameFirst, context)
            // The channel might not exist yet, if the alarm rings before the app was ever opened
            ensureEventAlarmChannel(context)

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            val pendingIntent: PendingIntent =
                PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)

            val notificationText =
                context.getString(R.string.notification_description_part_1) + ": " + text + ". " +
                        context.getString(R.string.notification_description_part_2)

            // The alarm screen plays the tone of the group, computed here since the screen is shown
            // before it can query the database. When the screen is on and only the notification
            // shows, it uses the channel's sound, the global tone: a channel can't change its sound.
            // The representative of the group is its lowest id, so the tone is deterministic
            val toneUri = events.minByOrNull { it.id }
                ?.let { effectiveToneUri(context, it) }
                ?: eventAlarmSoundUri(context)

            val builder = NotificationCompat.Builder(context, EVENT_ALARM_CHANNEL_ID)
                .setSmallIcon(R.drawable.icon_birday_normal)
                .setContentTitle(context.getString(R.string.notification_title))
                .setContentText(notificationText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notificationText))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                // An alarm, not a regular notification: alarm category, top priority, and the
                // alarm screen full screen over the lock screen when the screen is off
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setFullScreenIntent(alarmScreenPendingIntent(context, eventIds, epoch, toneUri), true)
                // The buttons of the alarm, for when the screen is on and only the notification shows
                .addAction(
                    android.R.drawable.ic_lock_idle_alarm,
                    context.getString(R.string.alarm_snooze),
                    snoozePendingIntent(context, eventIds, epoch)
                )
                .addAction(
                    R.drawable.ic_close_24dp,
                    context.getString(R.string.alarm_stop),
                    stopPendingIntent(context, eventIds, epoch)
                )

            // The permission only exists from Android 13: below that notifications are granted at
            // install time, and asking for an unknown permission would wrongly report "denied"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ActivityCompat.checkSelfPermission(
                    context, Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) return
            with(NotificationManagerCompat.from(context)) {
                // Apart from the ids the worker uses, so the two never replace each other. The whole
                // group shares one notification, keyed by its lowest id
                notify(NOTIFICATION_ID_BASE + minId(eventIds), builder.build())
            }
        } catch (_: Exception) {
            // The receiver must never crash the process delivering the alarm
        }
    }

    // The lowest id of the group: it keys the one notification the whole group shares
    private fun minId(eventIds: IntArray): Int = eventIds.minOrNull() ?: 0

    // The alarm screen: the system shows it full screen over the lock screen when the alarm rings
    private fun alarmScreenPendingIntent(
        context: Context,
        eventIds: IntArray,
        epoch: Long,
        toneUri: Uri,
    ): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, AlarmRingingActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                // The data uri keeps each group's screen PendingIntent apart
                data = Uri.parse("birday-event-alarm://screen/$epoch")
                putExtra(EXTRA_EVENT_IDS, eventIds)
                putExtra(EXTRA_TRIGGER_EPOCH, epoch)
                putExtra(EXTRA_TONE_URI, toneUri.toString())
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // The snooze button of the notification: the alarm rings again after the snooze minutes
    private fun snoozePendingIntent(context: Context, eventIds: IntArray, epoch: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, EventAlarmReceiver::class.java).apply {
                action = ACTION_EVENT_SNOOZE
                data = Uri.parse("birday-event-alarm://snooze-button/$epoch")
                putExtra(EXTRA_EVENT_IDS, eventIds)
                putExtra(EXTRA_TRIGGER_EPOCH, epoch)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // The stop button of the notification: it makes the notification go away and sets the alarm
    // again for the event's next instant
    private fun stopPendingIntent(context: Context, eventIds: IntArray, epoch: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, EventAlarmReceiver::class.java).apply {
                action = ACTION_EVENT_STOP
                data = Uri.parse("birday-event-alarm://stop-button/$epoch")
                putExtra(EXTRA_EVENT_IDS, eventIds)
                putExtra(EXTRA_TRIGGER_EPOCH, epoch)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    companion object {
        const val ACTION_EVENT_ALARM = "com.minar.birday.action.EVENT_ALARM"
        const val ACTION_EVENT_SNOOZE = "com.minar.birday.action.EVENT_ALARM_SNOOZE"
        const val ACTION_EVENT_STOP = "com.minar.birday.action.EVENT_ALARM_STOP"
        const val EXTRA_EVENT_IDS = "event_ids"
        const val EXTRA_TRIGGER_EPOCH = "trigger_epoch"
        const val EXTRA_TONE_URI = "tone_uri"
        const val NOTIFICATION_ID_BASE = 100_000
    }
}