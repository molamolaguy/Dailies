package com.dailygames.hub

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Constructor-injected processor that evaluates all tracked games against their reset schedules
 * and dispatches per-game notifications when a new daily cycle starts.
 * Streak and missed-day history are owned exclusively by the JS hub state (K9).
 */
class DailyRefreshProcessor(
    private val repository: GameRepository,
    private val dispatcher: NotificationDispatcher,
    private val localTimeZone: TimeZone = TimeZone.getDefault(),
    private val isNotificationSuppressed: (org.json.JSONObject) -> Boolean = { false }
) {
    /**
     * Checks all stored games at [nowMs] and returns the number of notifications dispatched.
     */
    fun processRefresh(nowMs: Long = System.currentTimeMillis()): Int = synchronized(ScheduleLock) {
        processLocked(nowMs)
    }

    private fun processLocked(nowMs: Long): Int {
        val games = repository.load()
        val anchorUpdates = LinkedHashMap<String, String>()
        var notifiedCount = 0

        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty() || g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) continue

            val resetTime = g.optString("resetTime", "00:00")
            val resetZone = g.optString("resetZone", "local")
            val currentKey = GameStore.cycleKey(
                resetTime,
                resetZone,
                nowMs,
                localTimeZone
            )
            val lastKey = repository.lastNotifiedKey(id)

            if (lastKey == null || !CYCLE_KEY_RE.matches(lastKey)) {
                anchorUpdates[id] = currentKey
                continue
            }
            // Only a cycle that is *newer* than the last notified one is a new puzzle. The key moves
            // backwards when the user travels west or sets the clock back; that must neither notify nor
            // rewind the anchor, or the same puzzle would be announced again when the clock catches up.
            // (Schedule edits re-anchor in GameRepository.sync instead.) ISO dates compare as strings.
            if (currentKey > lastKey) {
                dispatcher.onCycleStarted(id)
                if (g.optBoolean("notifyEnabled", true) &&
                    !GameStore.isAlreadyDoneInCycle(g, currentKey) &&
                    !isNotificationSuppressed(g)
                ) {
                    val (title, body) = Notifier.formatRefreshNotification(
                        g.optString("icon", ""),
                        g.optString("name", "Your daily game")
                    )
                    dispatcher.notifyGameRefresh(id, title, body)
                    notifiedCount++
                }
                anchorUpdates[id] = currentKey
            }
        }
        if (anchorUpdates.isNotEmpty()) repository.setNotifiedKeys(anchorUpdates)
        if (notifiedCount > 0) dispatcher.onBatchComplete()
        return notifiedCount
    }

    private companion object {
        val CYCLE_KEY_RE = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}

/**
 * Backup trigger for the next upcoming reset across all enabled games (P12). The primary trigger is
 * [ResetAlarms]; this OneTimeWorkRequest fires a few minutes later in case the alarm was dropped.
 */
class DailyRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        runRefresh(applicationContext)
        Result.success()
    }

    companion object {
        const val NEXT_RESET_WORK_NAME = "daily_game_next_reset"
        const val LEGACY_PERIODIC_WORK_NAME = "daily_game_refresh_check"
        private const val BACKUP_DELAY_MS = 5 * 60_000L
        private val REFRESH_LOCK = Any()
        @Volatile private var lastScheduledTargetAtMs = 0L
        @Volatile private var lastScheduledAllowExact = false

        private fun isResetChannelBlocked(ctx: Context): Boolean {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return false
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return false
            return nm.getNotificationChannel(Notifier.channelId(ctx))?.importance == android.app.NotificationManager.IMPORTANCE_NONE
        }

        /** Posts notifications for every game whose cycle has rolled over, then arms the next reset. */
        fun runRefresh(ctx: Context) {
            synchronized(REFRESH_LOCK) {
                runRefreshLocked(ctx)
            }
        }

        private fun runRefreshLocked(ctx: Context, preloadInitialDelayMs: Long = 0L) {
            // Collected for the whole pass: one game gets its own alert, several share one (1.5.0).
            val names = GameStore.load(ctx).let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.associate { it.optString("id") to it.optString("name") }
            }
            val ready = ArrayList<Notifier.ReadyGame>()
            val started = ArrayList<String>()
            val dispatcher = object : NotificationDispatcher {
                override fun onCycleStarted(gameId: String) { started += gameId }

                override fun notifyGameRefresh(gameId: String, title: String, body: String) {
                    val name = names[gameId]?.trim()?.takeIf { it.isNotEmpty() } ?: title.removeSuffix(" has refreshed")
                    ready += Notifier.ReadyGame(gameId, name, title, body)
                }

                override fun onBatchComplete() {
                    runCatching { Notifier.postResetNotifications(ctx, ready) }
                        .onFailure { runCatching { CrashLog.append(ctx, "Reset alert couldn't be posted: ${it.javaClass.simpleName}") } }
                }
            }
            val muteNyt = NytGamesSync.muteAlertsWithNytApp(ctx) && NytGamesSync.isNytAppInstalled(ctx)
            val processor = DailyRefreshProcessor(
                repository = GameStore.repository(ctx),
                dispatcher = dispatcher,
                isNotificationSuppressed = { g -> muteNyt && NytGamesSync.isAnyNytGameUrl(g.optString("url")) }
            )
            try {
                processor.processRefresh()
                // New puzzles: fetch their pages' files on Wi-Fi so they open faster.
                runCatching { PageCache.enqueue(ctx, started, initialDelayMs = preloadInitialDelayMs) }
                runCatching { PageCache.ensureReadyGamesCached(ctx, initialDelayMs = preloadInitialDelayMs) }
            } finally {
                // Always arm the next reset, even if posting this pass's alert failed: otherwise one
                // error would silence every later alert until the app was opened again.
                lastScheduledTargetAtMs = 0L
                scheduleNextResetLocked(ctx, System.currentTimeMillis())
            }
        }

        /**
         * Re-arms the next reset after the games list changes or the app starts, but first posts any
         * reset that has already happened and not been announced. Re-arming replaces the pending alarm,
         * so without this a save at a reset (the hub rolls the day over the moment its countdown hits
         * zero, just before the alarm) would push the alarm to the following reset and that alert was
         * never posted.
         */
        fun refreshAndSchedule(ctx: Context, preloadInitialDelayMs: Long = 0L) {
            // The hub runs this off the main thread at start-up (1.8.0) and again when it syncs games:
            // one at a time, so a missed reset is never announced twice.
            synchronized(REFRESH_LOCK) {
                val preloadOn = PageCache.enabled(ctx)
                if (GameStore.hasUnprocessedReset(ctx, includeMutedPreload = preloadOn)) {
                    runRefreshLocked(ctx, preloadInitialDelayMs = preloadInitialDelayMs)
                } else {
                    scheduleNextResetLocked(ctx, System.currentTimeMillis())
                    if (preloadOn) runCatching { PageCache.ensureReadyGamesCached(ctx, initialDelayMs = preloadInitialDelayMs) }
                }
            }
        }

        /**
         * Re-anchors forward and re-arms schedules after a device clock or time zone change without
         * firing alerts for the travel/clock shift.
         */
        fun rescheduleAfterClockOrZoneChange(ctx: Context, nowMs: Long = System.currentTimeMillis(), onlyLocalZones: Boolean = false) {
            synchronized(REFRESH_LOCK) {
                GameStore.reanchorForward(ctx, nowMs, onlyLocalZones = onlyLocalZones)
                lastScheduledTargetAtMs = 0L
                scheduleNextResetLocked(ctx, nowMs)
            }
        }

        fun scheduleNextReset(ctx: Context, nowMs: Long = System.currentTimeMillis()) {
            synchronized(REFRESH_LOCK) {
                scheduleNextResetLocked(ctx, nowMs)
            }
        }

        private fun scheduleNextResetLocked(ctx: Context, nowMs: Long) {
            // Streak reminders follow the same games list (and the same reboot / clock-change hooks).
            runCatching { StreakReminders.schedule(ctx, nowMs) }
            val wm = WorkManager.getInstance(ctx)
            wm.cancelUniqueWork(LEGACY_PERIODIC_WORK_NAME)

            val games = GameStore.load(ctx)
            val preloadOn = PageCache.enabled(ctx)
            val notificationsAllowed = androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled() &&
                (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU ||
                    ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) &&
                !isResetChannelBlocked(ctx)
            if (!notificationsAllowed && !preloadOn) {
                lastScheduledTargetAtMs = 0L
                wm.cancelUniqueWork(NEXT_RESET_WORK_NAME)
                ResetAlarms.cancel(ctx)
                return
            }
            val minDelayMs = GameStore.nextScheduleDelayMs(
                games,
                includeMutedPreload = preloadOn,
                nowMs = nowMs
            )
            if (minDelayMs == null) {
                lastScheduledTargetAtMs = 0L
                wm.cancelUniqueWork(NEXT_RESET_WORK_NAME)
                ResetAlarms.cancel(ctx)
                return
            }

            val muteNyt = NytGamesSync.muteAlertsWithNytApp(ctx) && NytGamesSync.isNytAppInstalled(ctx)
            val notifyDelayMs = if (notificationsAllowed) {
                GameStore.nextActiveAlertDelayMs(
                    games,
                    nowMs = nowMs,
                    isNotificationSuppressed = { g -> muteNyt && NytGamesSync.isAnyNytGameUrl(g.optString("url")) }
                )
            } else {
                null
            }
            // Only burn an exact Doze wakeup when an active user-visible alert is due at (or within 30 min of) this wakeup.
            val allowExact = notifyDelayMs != null && notifyDelayMs <= minDelayMs + 30 * 60_000L
            val targetAtMs = nowMs + minDelayMs + 1_500L
            if (lastScheduledTargetAtMs > 0L &&
                kotlin.math.abs(targetAtMs - lastScheduledTargetAtMs) <= 2_000L &&
                allowExact == lastScheduledAllowExact
            ) {
                return
            }
            lastScheduledTargetAtMs = targetAtMs
            lastScheduledAllowExact = allowExact

            // Primary, close-to-on-time trigger.
            ResetAlarms.schedule(ctx, targetAtMs, nowMs, allowExact = allowExact)

            // Backup in case the alarm is dropped; a few minutes later so it normally finds nothing to do.
            val oneTimeReq = OneTimeWorkRequestBuilder<DailyRefreshWorker>()
                .setInitialDelay(minDelayMs + BACKUP_DELAY_MS, TimeUnit.MILLISECONDS)
                .addTag(NEXT_RESET_WORK_NAME)
                .build()
            wm.enqueueUniqueWork(
                NEXT_RESET_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                oneTimeReq
            )
        }
    }
}
