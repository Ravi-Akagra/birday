package com.minar.birday.activities

import android.content.ContentResolver
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.minar.birday.R
import com.minar.birday.databinding.ActivityAlarmRingingBinding
import com.minar.birday.model.EventResult
import com.minar.birday.persistence.EventDatabase
import com.minar.birday.receivers.EventAlarmReceiver
import com.minar.birday.utilities.eventAlarmSoundUri
import com.minar.birday.utilities.formatEventList
import com.minar.birday.utilities.scheduleEventAlarms
import com.minar.birday.utilities.snoozeEventGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * The screen of the event day alarm: when the alarm rings it appears over the lock screen, the
 * alarm sound loops until it's stopped, and the stop and snooze buttons end the ringing or make it
 * ring again after a while. Events ringing at the very same instant share this screen, with their
 * names together and the tone of the group. A third party app can't join the list of the clock app,
 * so this is Birday's own alarm screen, doing what a clock alarm does
 */
class AlarmRingingActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAlarmRingingBinding
    private var eventIds: IntArray = intArrayOf()
    private var epoch: Long = 0L
    private var toneUri: Uri? = null
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAlarmRingingBinding.inflate(layoutInflater)
        setContentView(binding.root)

        eventIds = intent.getIntArrayExtra(EventAlarmReceiver.EXTRA_EVENT_IDS) ?: intArrayOf()
        epoch = intent.getLongExtra(EventAlarmReceiver.EXTRA_TRIGGER_EPOCH, 0L)
        // The tone of the group, computed by the receiver: the screen is shown before it can query
        // the database, so the tone comes with the alarm rather than being read here
        toneUri = intent.getStringExtra(EventAlarmReceiver.EXTRA_TONE_URI)
            ?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }

        // The screen stays on and the alarm shows over the lock screen while it rings
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.alarmStopButton.setOnClickListener { dismissAndRearm() }
        binding.alarmSnoozeButton.setOnClickListener {
            stopRinging()
            cancelNotification()
            // The alarm rings again after the snooze, like a clock alarm
            snoozeEventGroup(this, eventIds.toList(), epoch)
            finish()
        }
        // The back button stops the alarm instead of leaving the sound behind
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                dismissAndRearm()
            }
        })

        startRinging()
        showEvent()
    }

    // Stops the ringing and sets every event's alarm again for its next instant, so a stopped alarm
    // comes back on its own next year
    private fun dismissAndRearm() {
        stopRinging()
        cancelNotification()
        // Off the main thread and not in lifecycleScope: finish() would cancel the coroutine
        Thread { scheduleEventAlarms(applicationContext) }.start()
        finish()
    }

    private fun showEvent() {
        lifecycleScope.launch {
            val events = withContext(Dispatchers.IO) {
                val dao = EventDatabase.getBirdayDatabase(this@AlarmRingingActivity).eventDao()
                val list = mutableListOf<EventResult>()
                for (id in eventIds) {
                    val event = dao.getEventById(id)
                    if (event != null) list.add(event)
                }
                list
            }
            // The events were deleted while the alarm was on its way: nothing to show
            if (events.isEmpty()) {
                stopRinging()
                cancelNotification()
                finish()
                return@launch
            }
            val prefs = PreferenceManager.getDefaultSharedPreferences(this@AlarmRingingActivity)
            val surnameFirst = prefs.getBoolean("surname_first", false)
            binding.alarmEventName.text =
                formatEventList(events, surnameFirst, this@AlarmRingingActivity)
            events.first().nextDate?.let {
                binding.alarmEventDate.text =
                    it.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL))
            }
        }
    }

    // The alarm sound, looping like a clock alarm, until it's stopped or snoozed
    private fun startRinging() {
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 500, 500), 0))
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        player = MediaPlayer().apply {
            setAudioAttributes(attributes)
            // The tone of the group, or the one chosen in the settings, or the phone's default
            val tone = toneUri ?: eventAlarmSoundUri(this@AlarmRingingActivity)
            val systemSoundOpened = runCatching {
                setDataSource(this@AlarmRingingActivity, tone)
            }.isSuccess
            if (!systemSoundOpened) {
                // Birday's own notification sound, as the last fallback
                setDataSource(
                    this@AlarmRingingActivity,
                    (ContentResolver.SCHEME_ANDROID_RESOURCE + "://" + packageName +
                            "/" + R.raw.birday_notification).toUri()
                )
            }
            isLooping = true
            setOnPreparedListener { it.start() }
            prepareAsync()
        }
    }

    private fun stopRinging() {
        player?.let {
            it.stop()
            it.release()
        }
        player = null
        vibrator?.cancel()
        vibrator = null
    }

    private fun cancelNotification() {
        NotificationManagerCompat.from(this)
            .cancel(EventAlarmReceiver.NOTIFICATION_ID_BASE + (eventIds.minOrNull() ?: 0))
    }

    override fun onDestroy() {
        // The sound must not outlive the screen it rings for
        stopRinging()
        super.onDestroy()
    }
}