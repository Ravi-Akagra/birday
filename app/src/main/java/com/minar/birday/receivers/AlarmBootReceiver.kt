package com.minar.birday.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.minar.birday.utilities.scheduleEventAlarms

/**
 * Alarms don't survive a reboot or an app update, which clear them: they're set again here.
 * Same pattern as the midnight widget alarm
 */
class AlarmBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                // The scheduling reads the database, which must not happen on the main thread:
                // goAsync keeps the process alive while the work runs in the background
                scheduleEventAlarmsInBackground(context)
        }
    }

    private fun scheduleEventAlarmsInBackground(context: Context) {
        val pendingResult = goAsync()
        Thread {
            try {
                scheduleEventAlarms(context)
            } catch (_: Exception) {
                // Never crash the process: the next launch of the app sets the alarms again
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
