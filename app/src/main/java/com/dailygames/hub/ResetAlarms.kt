package com.dailygames.hub

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Wakes the app at the next reset so the "new puzzle" notification is on time.
 *
 * - Preferred: an exact "allow while idle" alarm (USE_EXACT_ALARM on Android 13+, SCHEDULE_EXACT_ALARM
 *   on 12/12L; both are granted at install for sideloaded apps).
 * - Fallback when exact alarms aren't allowed: inexact alarms may fire up to 75% of their delay late,
 *   so the app re-arms at half the remaining time until the last 10 minutes. Each stage then always
 *   fires before the reset, and the final one is at most a few minutes late.
 * WorkManager stays scheduled as a further backup.
 */
object ResetAlarms {
    private const val REQUEST_CODE = 4101
    const val ACTION_RESET_ALARM = "com.dailygames.hub.action.RESET_ALARM"
    private const val FINAL_STAGE_MS = 15 * 60_000L
    private const val MIN_HEADROOM_MS = 12 * 60_000L

    fun canScheduleExact(ctx: Context): Boolean {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    /**
     * When to fire next for a reset at [resetAtMs]: the reset itself, or a staging point before it.
     * Avoids landing intermediate inexact `setAndAllowWhileIdle` alarms inside Android Doze's ~9-minute
     * cooldown before [resetAtMs].
     */
    fun nextTrigger(resetAtMs: Long, nowMs: Long, exact: Boolean): Long {
        val remaining = resetAtMs - nowMs
        if (exact || remaining <= FINAL_STAGE_MS) return resetAtMs
        val halfRemaining = remaining / 2
        val targetRemaining = maxOf(halfRemaining, MIN_HEADROOM_MS)
        return resetAtMs - targetRemaining
    }

    fun schedule(
        ctx: Context,
        resetAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        allowExact: Boolean = true
    ) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val exact = allowExact && canScheduleExact(ctx)
        val at = nextTrigger(resetAtMs, nowMs, exact)
        try {
            if (exact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(ctx))
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(ctx))
        } catch (e: Exception) {
            // SecurityException if exact alarms were revoked between the check and the call.
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextTrigger(resetAtMs, nowMs, false), pendingIntent(ctx)) }
        }
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        runCatching { am.cancel(pendingIntent(ctx)) }
    }

    private fun pendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, ResetAlarmReceiver::class.java).setAction(ACTION_RESET_ALARM)
        return PendingIntent.getBroadcast(
            ctx, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/** Fires at (or just after) the next reset: posts the due notifications and arms the following one. */
class ResetAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                DailyRefreshWorker.runRefresh(app)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/**
 * Re-arms the reset schedule after events that invalidate it: reboot (alarms are cleared), app update,
 * exact-alarm permission changes, time-zone change (travel / DST rules) and manual clock changes.
 */
class ScheduleChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val mode = modeFor(intent.action) ?: return
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                when (mode) {
                    Mode.PROCESS_MISSED -> {
                        // The phone was off (or the app was being replaced) and its alarms were cleared:
                        // post any reset that happened meanwhile, then arm the next one. (Arming alone
                        // would also REPLACE the overdue WorkManager backup, so the alert would be lost.)
                        DailyRefreshWorker.runRefresh(app)
                        runCatching { UpdateCheck.scheduleHourlyIfEnabled(app) }
                    }
                    Mode.CATCH_UP_AND_SCHEDULE -> {
                        // Exact-alarm permission changed: catch up any unannounced reset without
                        // dropping it, then arm the next exact/inexact alarm.
                        DailyRefreshWorker.refreshAndSchedule(app)
                    }
                    Mode.RESCHEDULE_ONLY -> {
                        // Clock / zone changes: don't notify, re-anchor forward to current cycle so
                        // suppressed travel resets don't fire later (only local-zone on timezone changes).
                        val onlyLocal = intent.action == Intent.ACTION_TIMEZONE_CHANGED
                        DailyRefreshWorker.rescheduleAfterClockOrZoneChange(app, onlyLocalZones = onlyLocal)
                    }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    enum class Mode { PROCESS_MISSED, CATCH_UP_AND_SCHEDULE, RESCHEDULE_ONLY }

    companion object {
        /** Exact-alarm permission granted / changed (API 31+; a literal so it compiles for minSdk 24). */
        const val ACTION_EXACT_ALARM_PERMISSION_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

        fun modeFor(action: String?): Mode? = when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> Mode.PROCESS_MISSED
            ACTION_EXACT_ALARM_PERMISSION_CHANGED -> Mode.CATCH_UP_AND_SCHEDULE
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED -> Mode.RESCHEDULE_ONLY
            else -> null
        }
    }
}
