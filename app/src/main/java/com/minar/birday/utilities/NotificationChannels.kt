package com.minar.birday.utilities

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContentResolver
import android.graphics.Color
import android.media.AudioAttributes
import android.net.Uri
import android.provider.Settings
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import com.minar.birday.R

// The id of the channel every Birday notification uses
const val EVENTS_CHANNEL_ID = "events_channel"

// The id of the channel the event day alarm rings through
const val EVENT_ALARM_CHANNEL_ID = "event_alarm_channel"

/**
 * The tone the event day alarm rings with: the one chosen in the settings through the phone's own
 * alarm tone picker, or the phone's default alarm tone when nothing was chosen yet
 */
fun eventAlarmSoundUri(context: Context): Uri {
    val chosen = PreferenceManager.getDefaultSharedPreferences(context)
        .getString(EVENT_ALARM_TONE_URI, null)
    if (chosen != null) return chosen.toUri()
    return Settings.System.DEFAULT_ALARM_ALERT_URI
}

/**
 * Create the notification channel of the events. This code does nothing when it already exists.
 * Called by MainActivity and by the alarm receiver, so the channel is there even when the alarm
 * rings before the app has ever been opened
 */
fun ensureEventsChannel(context: Context) {
    val soundUri =
        (ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + context.packageName + "/" + R.raw.birday_notification).toUri()
    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .build()
    val name = context.getString(R.string.events_notification_channel)
    val descriptionText = context.getString(R.string.events_channel_description)
    val importance = NotificationManager.IMPORTANCE_HIGH
    val channel = NotificationChannel(EVENTS_CHANNEL_ID, name, importance).apply {
        description = descriptionText
    }
    // Additional tuning over sound, vibration and notification light
    channel.setSound(soundUri, attributes)
    channel.enableLights(true)
    channel.lightColor = Color.GREEN
    channel.enableVibration(true)
    // Register the channel with the system
    val notificationManager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    notificationManager.createNotificationChannel(channel)
}

/**
 * Create the channel of the event day alarm: like a clock alarm it plays the alarm sound at the
 * alarm volume, and it asks for the highest visibility. Called by the alarm receiver, so the
 * channel is there even when the alarm rings before the app has ever been opened
 */
fun ensureEventAlarmChannel(context: Context) {
    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    val name = context.getString(R.string.event_alarm_channel)
    val descriptionText = context.getString(R.string.event_alarm_channel_description)
    val channel = NotificationChannel(
        EVENT_ALARM_CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH
    ).apply {
        description = descriptionText
    }
    // The tone chosen in the settings, or the phone's default alarm tone
    channel.setSound(eventAlarmSoundUri(context), attributes)
    channel.enableLights(true)
    channel.lightColor = Color.GREEN
    channel.enableVibration(true)
    val notificationManager: NotificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    notificationManager.createNotificationChannel(channel)
}
