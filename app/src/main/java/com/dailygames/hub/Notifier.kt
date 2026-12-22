package com.dailygames.hub

import androidx.core.content.edit
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat

/** Abstraction for dispatching game refresh notifications (enables constructor DI in tests). */
fun interface NotificationDispatcher {
    fun notifyGameRefresh(gameId: String, title: String, body: String)

    /** Called once after a refresh pass has dispatched all of its notifications (e.g. to post a group summary). */
    fun onBatchComplete() {}

    /** A game's new puzzle came out (alerts on or off); used to preload its page (1.6.2). */
    fun onCycleStarted(gameId: String) {}
}

/** Shared notification helper used by both the UI bridge and the background worker. */
object Notifier {
    /** 1.0.0/1.0.1 channel. It was created silent, and Android never lets an app change a channel's sound. */
    const val LEGACY_CHANNEL_ID = "daily_game_refresh"
    /** Since 1.1.0: same alerts, created with the phone's default notification sound. */
    const val SOUND_CHANNEL_ID = "reset_alerts"
    /** Dedicated channel for GitHub app update alerts so muting daily reset alerts doesn't hide app updates (or vice versa). */
    const val UPDATE_CHANNEL_ID = "app_updates"
    private const val KEY_CHANNEL = "channel_id"
    const val EXTRA_GAME_ID = "open_game_id"
    const val DEFAULT_REFRESH_BODY = "A new daily puzzle is ready. Tap to play and keep your streak going."
    const val GROUP_KEY = "com.dailygames.hub.RESETS"
    /** App-private secret on notification taps, so other apps can't make the hub open games. */
    const val EXTRA_TOKEN = "dailes_token"
    private const val PREFS = "dailes_notifier"

    /** Stable per-game notification id (sequential, never a hashCode collision). */
    @Synchronized
    fun notificationIdFor(ctx: Context, gameId: String): Int {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "id_$gameId"
        val existing = prefs.getInt(key, 0)
        if (existing != 0) return existing
        val next = prefs.getInt("next_id", 1000) + 1
        prefs.edit(commit = true) { putInt(key, next); putInt("next_id", next) }
        return next
    }

    @Synchronized
    fun intentToken(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString("token", null)?.let { return it }
        val t = java.util.UUID.randomUUID().toString()
        prefs.edit(commit = true) { putString("token", t) }
        return t
    }
    /**
     * Fixed notification ids. Each must be unique across the app (see NotificationIdsTest): until 1.8.2
     * the streak reminder shared COMBINED_ID, so clearing a finished reminder after every reset pass
     * also removed the "several games are ready" alert a moment after it was posted.
     */
    const val SUMMARY_ID = 0x0DA1E5
    /** The single notification used when several games are ready (1.5.0). */
    const val COMBINED_ID = 0x0DA1E6
    const val REMINDER_CHANNEL_ID = ReminderChannel.ID
    private const val EXTRA_READY_ID = "dailes_ready_id"
    private const val EXTRA_READY_NAME = "dailes_ready_name"
    private const val EXTRA_READY_IDS = "dailes_ready_ids"
    private const val EXTRA_READY_NAMES = "dailes_ready_names"

    fun reminderChannelBlocked(ctx: Context): Boolean = ReminderChannel.isBlocked(ctx)

    /**
     * Notifications take the accent colour of the app icon chosen in Settings (Android always shows the
     * status-bar icon as a one-colour silhouette, tinted with it). No large picture of the icon as well
     * (removed in 1.8.3): Android already shows the app's icon, so it appeared twice.
     */
    fun withAppIcon(ctx: Context, b: NotificationCompat.Builder): NotificationCompat.Builder {
        AppIcon.accentColor(ctx)?.let { b.setColor(it) }
        return b
    }

    /** A game whose new puzzle is out, for [postResetNotifications]. */
    data class ReadyGame(val id: String, val name: String, val title: String, val body: String)

    /** Names from the shade (still unread) followed by this pass's, each once, in that order. */
    fun mergeReadyNames(inShade: List<String>, fresh: List<String>): List<String> =
        LinkedHashSet<String>().apply { (inShade + fresh).forEach { n -> n.trim().takeIf { it.isNotEmpty() }?.let { add(it) } } }.toList()

    /**
     * Merges unread shade entries and fresh ready games keyed by game ID so two distinct custom
     * games sharing the same display name do not collapse into one. Falls back cleanly when a
     * legacy shade entry has no stored ID.
     */
    internal fun mergeReadyEntries(
        inShade: List<Pair<String, String>>,
        fresh: List<Pair<String, String>>
    ): List<Pair<String, String>> {
        val byKey = LinkedHashMap<String, Pair<String, String>>()
        (inShade + fresh).forEach { (rawId, rawName) ->
            val name = rawName.trim()
            if (name.isEmpty()) return@forEach
            val id = rawId.trim()
            val key = if (id.isNotEmpty()) "id:$id" else "name:$name"
            byKey[key] = id to name
        }
        return byKey.values.toList()
    }

    /** Title and text of the one notification for several ready games. */
    fun combinedText(names: List<String>): Pair<String, String> {
        val title = "${names.size} daily games are ready"
        val shown = names.take(4)
        val list = when {
            names.size <= 1 -> shown.joinToString()
            names.size <= 4 -> shown.dropLast(1).joinToString(", ") + " and " + shown.last()
            else -> shown.joinToString(", ") + " and ${names.size - 4} more"
        }
        return title to "$list ${if (names.size == 1) "has" else "have"} refreshed. Tap to open your hub."
    }

    /**
     * Pure helper that formats the notification title and body for a refreshed game. No emoji: the
     * notification already carries the app's monochrome status-bar icon.
     */
    @Suppress("UNUSED_PARAMETER")
    fun formatRefreshNotification(rawIcon: String?, rawName: String?): Pair<String, String> {
        val cleanName = rawName?.trim().takeUnless { it.isNullOrEmpty() } ?: "Your daily game"
        return "$cleanName has refreshed" to DEFAULT_REFRESH_BODY
    }

    /** What to do with the old silent channel on first run of 1.1.0. */
    enum class ChannelMigration { KEEP_LEGACY, REPLACE_LEGACY, CREATE_NEW }

    /**
     * Keep the old channel if the user has already made a choice on it (blocked it, or turned sound
     * on); otherwise replace it with the new channel that has sound, so upgraders get the default too.
     */
    fun channelMigration(legacyExists: Boolean, legacyBlocked: Boolean, legacyHasSound: Boolean): ChannelMigration = when {
        !legacyExists -> ChannelMigration.CREATE_NEW
        legacyBlocked || legacyHasSound -> ChannelMigration.KEEP_LEGACY
        else -> ChannelMigration.REPLACE_LEGACY
    }

    /** The channel reset alerts are posted on (creating or migrating it if needed). */
    fun channelId(ctx: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return SOUND_CHANNEL_ID
        ensureChannel(ctx)
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CHANNEL, null) ?: SOUND_CHANNEL_ID
    }

    /** Dedicated channel for app update notifications so muting reset alerts does not hide updates. */
    fun updateChannelId(ctx: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return UPDATE_CHANNEL_ID
        ensureChannel(ctx)
        return UPDATE_CHANNEL_ID
    }

    @Synchronized
    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var chosen = prefs.getString(KEY_CHANNEL, null)
        if (chosen == null) {
            val legacy = nm.getNotificationChannel(LEGACY_CHANNEL_ID)
            val decision = channelMigration(
                legacyExists = legacy != null,
                legacyBlocked = legacy?.importance == NotificationManager.IMPORTANCE_NONE,
                legacyHasSound = legacy?.sound != null
            )
            chosen = if (decision == ChannelMigration.KEEP_LEGACY) LEGACY_CHANNEL_ID else SOUND_CHANNEL_ID
            if (decision == ChannelMigration.REPLACE_LEGACY) nm.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            prefs.edit(commit = true) { putString(KEY_CHANNEL, chosen) }
        }
        // Re-creating an existing channel only refreshes its name and description; user settings stay.
        val channel = NotificationChannel(chosen, "Reset Alerts", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Notifies you when a daily game you track resets and a new puzzle is out."
        }
        nm.createNotificationChannel(channel)
        val updateChannel = NotificationChannel(UPDATE_CHANNEL_ID, "App Updates", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "Notifies you when a new version of Dailies is available on GitHub."
        }
        nm.createNotificationChannel(updateChannel)
        ReminderChannel.ensure(ctx, nm)
    }

    /**
     * Returns `(readyIds, readyNames)` for active daily games in [games] that haven't been logged yet
     * in their current cycle, used to prune stale shade items before merging or reconciling.
     */
    internal fun activeReadySets(
        games: org.json.JSONArray,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<Set<String>, Set<String>> {
        val ids = HashSet<String>()
        val names = HashSet<String>()
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id").trim()
            if (id.isEmpty() || g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) continue
            val cycle = GameStore.cycleKey(
                g.optString("resetTime", "00:00"),
                g.optString("resetZone", "local"),
                nowMs
            )
            val status = g.optString("status")
            val done = g.optString("loggedCycle") == cycle ||
                ((status == "completed" || status == "failed" || status == "missed") && g.optString("lastCycleKey") == cycle)
            if (done) continue
            ids += id
            g.optString("name").trim().takeIf { it.isNotEmpty() }?.let { names += it }
        }
        return ids to names
    }

    private fun filterStillReadyShade(
        inShade: List<Pair<String, String>>,
        games: org.json.JSONArray,
        excludeId: String? = null
    ): List<Pair<String, String>> {
        if (inShade.isEmpty()) return emptyList()
        if (games.length() == 0) {
            return if (excludeId.isNullOrEmpty()) emptyList() else inShade.filter { it.first != excludeId }
        }
        val (readyIds, readyNames) = activeReadySets(games)
        return inShade.filter { (rawId, rawName) ->
            val id = rawId.trim()
            val name = rawName.trim()
            if (!excludeId.isNullOrEmpty() && id == excludeId) return@filter false
            if (id.isNotEmpty()) id in readyIds else name in readyNames
        }
    }

    /**
     * Posts one notification per game; tapping it opens that game inside Dailies. Returns the
     * notification id it was posted under, or null if notifications are off. With [updateSummary]
     * false the caller posts the group summary itself once the whole batch is out
     * ([postGroupSummary]), so the count never depends on the system having registered each post yet.
     */
    fun postGameNotification(
        ctx: Context, gameId: String, title: String, body: String, updateSummary: Boolean = true,
        readyName: String? = null, grouped: Boolean = true
    ): Int? {
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return null

        val notificationId = notificationIdFor(ctx, gameId)
        val launch = Intent(ctx, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_GAME_ID, gameId)
            putExtra(EXTRA_TOKEN, intentToken(ctx))
        }
        val pending = PendingIntent.getActivity(
            ctx,
            notificationId,
            launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(ctx, channelId(ctx))
            .setSmallIcon(R.drawable.ic_stat_dailes)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            // Not silent: the channel decides (default sound; the user can change it in Android
            // settings). Only the children alert, never the summary as well.
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .addExtras(android.os.Bundle().apply {
                putString(EXTRA_READY_ID, gameId)
                putString(EXTRA_READY_NAME, readyName ?: title)
            })
            .apply { if (grouped) setGroup(GROUP_KEY) }
            .let { withAppIcon(ctx, it) }
            .build()

        return try {
            nm.notify(notificationId, notification)
            if (updateSummary) postGroupSummary(ctx, mapOf(notificationId to title))
            notificationId
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS revoked between the check and the call; nothing to do.
            null
        }
    }

    /**
     * The games a group summary lists: the ones already in the shade plus [justPosted] (id -> title),
     * which the system may not report as active yet. Each id counts once; the summary itself is excluded.
     */
    fun summaryEntries(active: List<Pair<Int, CharSequence?>>, justPosted: Map<Int, String>): List<String> {
        val byId = LinkedHashMap<Int, String>()
        active.forEach { (id, title) -> if (id != SUMMARY_ID) byId[id] = title?.toString().orEmpty() }
        justPosted.forEach { (id, title) -> if (id != SUMMARY_ID) byId[id] = title }
        return byId.values.toList()
    }

    /**
     * When several games are ready at once, bundle them under one summary instead of a wall of
     * separate alerts. [justPosted] (id -> title) are the notifications this pass has just posted.
     */
    fun postGroupSummary(ctx: Context, justPosted: Map<Int, String>) {
        val nm = NotificationManagerCompat.from(ctx)
        val systemNm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val active = runCatching { systemNm.activeNotifications.toList() }.getOrDefault(emptyList())
            .filter { it.notification.group == GROUP_KEY }
            .map { it.id to it.notification.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE) }
        val entries = summaryEntries(active, justPosted)
        if (entries.size < 2) return

        val style = NotificationCompat.InboxStyle()
        entries.take(6).forEach { title -> if (title.isNotBlank()) style.addLine(title) }
        val summaryText = "${entries.size} daily games are ready"
        style.setSummaryText(summaryText)

        val launch = Intent(ctx, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            ctx, SUMMARY_ID, launch,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val summary = NotificationCompat.Builder(ctx, channelId(ctx))
            .setSmallIcon(R.drawable.ic_stat_dailes)
            .setContentTitle(summaryText)
            .setContentText("Tap to open your hub")
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setSilent(true)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setGroup(GROUP_KEY)
            .setGroupSummary(true)
            .let { withAppIcon(ctx, it) }
            .build()
        try {
            nm.notify(SUMMARY_ID, summary)
        } catch (e: SecurityException) {
            // Permission revoked between the check in postGameNotification and now.
        }
    }

    /**
     * Reset alerts for one refresh pass. One game (and nothing else waiting in the shade): its own
     * notification, as before. Several, counting games whose alert is still unread: a single
     * notification that lists them, replacing the separate ones. Tapping it opens the hub.
     */
    fun postResetNotifications(ctx: Context, ready: List<ReadyGame>) {
        if (ready.isEmpty()) return
        val nm = NotificationManagerCompat.from(ctx)
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val systemNm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val active = runCatching { systemNm?.activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        // Alerts still in the shade: an earlier combined one, single-game ones, and 1.4.0's grouped ones.
        val rawInShade = ArrayList<Pair<String, String>>()
        val toCancel = ArrayList<Int>()
        active.forEach { sbn ->
            val extras = sbn.notification.extras
            when {
                sbn.id == COMBINED_ID -> {
                    val readyNames = extras?.getStringArray(EXTRA_READY_NAMES)
                    val readyIds = extras?.getStringArray(EXTRA_READY_IDS)
                    if (readyNames != null) {
                        for (i in readyNames.indices) {
                            val id = readyIds?.getOrNull(i).orEmpty()
                            rawInShade += id to readyNames[i]
                        }
                    }
                    toCancel += sbn.id
                }
                sbn.id == SUMMARY_ID -> toCancel += sbn.id
                extras?.getString(EXTRA_READY_NAME) != null -> {
                    rawInShade += extras.getString(EXTRA_READY_ID).orEmpty() to extras.getString(EXTRA_READY_NAME)!!
                    toCancel += sbn.id
                }
                sbn.notification.group == GROUP_KEY -> {
                    extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()
                        ?.removeSuffix(" has refreshed")?.let { rawInShade += "" to it }
                    toCancel += sbn.id
                }
            }
        }
        val storedGames = runCatching { GameStore.load(ctx) }.getOrDefault(org.json.JSONArray())
        val inShade = filterStillReadyShade(rawInShade, storedGames)
        val freshEntries = ready.map { it.id to it.name }
        val entries = mergeReadyEntries(inShade, freshEntries)
        val names = entries.map { it.second }
        if (entries.size <= 1) {
            val g = ready.first()
            val singleId = notificationIdFor(ctx, g.id)
            toCancel.filter { it != singleId }.forEach { runCatching { nm.cancel(it) } }
            postGameNotification(ctx, g.id, g.title, g.body, updateSummary = false, readyName = g.name, grouped = false)
            return
        }
        postCombinedNotification(ctx, nm, entries, toCancel, silent = false)
    }

    /**
     * Clears [gameId]'s per-game reset alert and prunes completed/removed games from an active
     * [COMBINED_ID] notification so the shade never continues listing a puzzle the user just finished.
     */
    fun reconcileFinishedGame(ctx: Context, gameId: String) {
        if (gameId.isBlank()) return
        val nm = NotificationManagerCompat.from(ctx)
        runCatching { nm.cancel(notificationIdFor(ctx, gameId)) }
        val systemNm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val active = runCatching { systemNm.activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        val groupedRemaining = active.count { it.id != SUMMARY_ID && it.notification.group == GROUP_KEY }
        if (groupedRemaining == 0 && active.any { it.id == SUMMARY_ID }) {
            runCatching { nm.cancel(SUMMARY_ID) }
        }
        val combinedSbn = active.firstOrNull { it.id == COMBINED_ID } ?: return
        val extras = combinedSbn.notification.extras
        val readyNames = extras?.getStringArray(EXTRA_READY_NAMES) ?: return
        val readyIds = extras.getStringArray(EXTRA_READY_IDS)
        val current = ArrayList<Pair<String, String>>(readyNames.size)
        for (i in readyNames.indices) {
            current += readyIds?.getOrNull(i).orEmpty() to readyNames[i]
        }
        val storedGames = runCatching { GameStore.load(ctx) }.getOrDefault(org.json.JSONArray())
        val remaining = mergeReadyEntries(filterStillReadyShade(current, storedGames, excludeId = gameId), emptyList())
        if (remaining.size == current.size) return
        if (remaining.isEmpty()) {
            runCatching { nm.cancel(COMBINED_ID) }
            return
        }
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        postCombinedNotification(ctx, nm, remaining, emptyList(), silent = true)
    }

    private fun postCombinedNotification(
        ctx: Context,
        nm: NotificationManagerCompat,
        entries: List<Pair<String, String>>,
        toCancel: List<Int>,
        silent: Boolean
    ) {
        val ids = entries.map { it.first }
        val names = entries.map { it.second }
        val (title, text) = if (names.size == 1) {
            formatRefreshNotification("", names.first())
        } else {
            combinedText(names)
        }
        val style = NotificationCompat.InboxStyle().setBigContentTitle(title)
        names.take(6).forEach { style.addLine("$it has refreshed") }
        if (names.size > 6) style.setSummaryText("and ${names.size - 6} more")
        val launch = Intent(ctx, HubActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (ids.size == 1 && ids.first().isNotEmpty()) {
                putExtra(EXTRA_GAME_ID, ids.first())
                putExtra(EXTRA_TOKEN, intentToken(ctx))
            }
        }
        val pending = PendingIntent.getActivity(
            ctx, COMBINED_ID, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val combined = NotificationCompat.Builder(ctx, channelId(ctx))
            .setSmallIcon(R.drawable.ic_stat_dailes)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(style)
            .setNumber(names.size)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setOnlyAlertOnce(silent)
            .setSilent(silent)
            .setContentIntent(pending)
            .addExtras(android.os.Bundle().apply {
                putStringArray(EXTRA_READY_IDS, ids.toTypedArray())
                putStringArray(EXTRA_READY_NAMES, names.toTypedArray())
            })
            .let { withAppIcon(ctx, it) }
            .build()
        try {
            toCancel.filter { it != COMBINED_ID }.forEach { nm.cancel(it) }
            nm.notify(COMBINED_ID, combined)
        } catch (e: SecurityException) {
            // Permission revoked between the check and the call.
        }
    }
}
