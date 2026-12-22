package com.dailygames.hub

import androidx.core.content.edit
import android.content.Context
import org.json.JSONArray
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Serialises everything that reads or writes the notification anchors: the JS sync of the games list
 * and the reset processor (alarm receiver + WorkManager backup), so neither overwrites the other.
 */
object ScheduleLock

/** Batch editor for atomic multi-key mutations on [GameStorage]. */
interface GameStorageEditor {
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/** Abstraction over key-value persistence for constructor-injected testing. */
interface GameStorage {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun contains(key: String): Boolean
    fun remove(key: String)
    fun keys(): Set<String>

    /** Applies multiple puts/removes atomically in a single transaction when supported. */
    fun edit(block: GameStorageEditor.() -> Unit) {
        val delegate = this
        val editor = object : GameStorageEditor {
            override fun putString(key: String, value: String) = delegate.putString(key, value)
            override fun remove(key: String) = delegate.remove(key)
        }
        editor.block()
    }
}

/** Android SharedPreferences implementation of [GameStorage]. */
class SharedPrefsGameStorage(context: Context) : GameStorage {
    private val prefs = context.getSharedPreferences(GameStore.PREFS, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit(commit = true) { putString(key, value) }
    }

    override fun contains(key: String): Boolean = prefs.contains(key)

    override fun remove(key: String) {
        prefs.edit(commit = true) { remove(key) }
    }

    override fun keys(): Set<String> = prefs.all.keys.toSet()

    override fun edit(block: GameStorageEditor.() -> Unit) {
        val puts = LinkedHashMap<String, String>()
        val removes = LinkedHashSet<String>()
        val batchEditor = object : GameStorageEditor {
            override fun putString(key: String, value: String) {
                removes.remove(key)
                puts[key] = value
            }

            override fun remove(key: String) {
                puts.remove(key)
                removes.add(key)
            }
        }
        batchEditor.block()
        if (puts.isEmpty() && removes.isEmpty()) return
        prefs.edit(commit = true) {
            removes.forEach { remove(it) }
            puts.forEach { (k, v) -> putString(k, v) }
        }
    }
}

/** Pure in-memory implementation of [GameStorage] for unit testing and preview states. */
class InMemoryGameStorage(initial: Map<String, String> = emptyMap()) : GameStorage {
    private val map = initial.toMutableMap()

    override fun getString(key: String): String? = map[key]

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun contains(key: String): Boolean = map.containsKey(key)

    override fun remove(key: String) {
        map.remove(key)
    }

    override fun keys(): Set<String> = map.keys.toSet()
}

/**
 * Constructor-injected repository managing tracked games and per-game notification cycle keys.
 */
class GameRepository(
    private val storage: GameStorage,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val localTimeZone: TimeZone = TimeZone.getDefault()
) {
    fun load(): JSONArray {
        val raw = storage.getString(GameStore.KEY_GAMES) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /**
     * Syncs the tracked games list from JS.
     * Newly added games or games whose resetTime/resetZone changed are re-anchored to the
     * current cycle key so editing a game's schedule never triggers a false reset notification (K8).
     */
    fun sync(json: String) {
        synchronized(ScheduleLock) { syncLocked(json) }
    }

    internal fun syncWithScheduleChanges(json: String): Set<String> =
        synchronized(ScheduleLock) { syncLocked(json) }

    private fun syncLocked(json: String): Set<String> {
        val games = try {
            JSONArray(json)
        } catch (e: Exception) {
            return emptySet()
        }

        val previousSchedules = mutableMapOf<String, Pair<String, String>>()
        val previouslyEnabled = mutableMapOf<String, Boolean>()
        val existingGames = load()
        for (i in 0 until existingGames.length()) {
            val eg = existingGames.optJSONObject(i) ?: continue
            val eid = eg.optString("id")
            if (eid.isNotEmpty()) {
                previousSchedules[eid] = eg.optString("resetTime", "00:00") to eg.optString("resetZone", "local")
                previouslyEnabled[eid] = eg.optBoolean("notifyEnabled", true)
            }
        }

        val existingKeys = storage.keys()
        val knownAnchors = HashSet(existingKeys)
        val now = clock()
        val currentIds = HashSet<String>()
        val changedScheduleIds = HashSet<String>()
        val puts = LinkedHashMap<String, String>()
        puts[GameStore.KEY_GAMES] = games.toString()

        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty()) continue
            currentIds += id

            val resetTime = g.optString("resetTime", "00:00")
            val resetZone = g.optString("resetZone", "local")
            val prevSchedule = previousSchedules[id]
            val scheduleChanged = prevSchedule != null &&
                (prevSchedule.first != resetTime || !prevSchedule.second.equals(resetZone, ignoreCase = true))
            if (scheduleChanged) changedScheduleIds += id
            // While alerts were off the anchor may not have moved for days; turning them back on must
            // not announce a puzzle that came out before that.
            val alertsReEnabled = previouslyEnabled[id] == false && g.optBoolean("notifyEnabled", true)
            val anchorKey = GameStore.NOTIFIED_PREFIX + id

            if (anchorKey !in knownAnchors || scheduleChanged || alertsReEnabled) {
                puts[anchorKey] = GameStore.cycleKey(resetTime, resetZone, now, localTimeZone)
                knownAnchors += anchorKey
            }
        }
        // Forget the anchors of removed games, so re-adding one (often under the same id) starts fresh
        // instead of inheriting a stale anchor that would fire a "has refreshed" for an old cycle.
        val staleKeys = existingKeys.filter {
            it.startsWith(GameStore.NOTIFIED_PREFIX) && it.removePrefix(GameStore.NOTIFIED_PREFIX) !in currentIds
        }

        storage.edit {
            puts.forEach { (k, v) -> putString(k, v) }
            staleKeys.forEach { remove(it) }
        }
        return changedScheduleIds
    }

    /**
     * Re-anchors `notified_<id>` forward to `currentKey` (when `currentKey > lastKey` or corrupt/missing)
     * without firing alerts. Used when device clock or time zone changes so suppressed travel resets
     * don't fire later when the hub opens.
     */
    fun reanchorForward(nowMs: Long = clock(), onlyLocalZones: Boolean = false) = synchronized(ScheduleLock) {
        val games = load()
        val updates = LinkedHashMap<String, String>()
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty()) continue
            val resetZone = g.optString("resetZone", "local")
            if (onlyLocalZones && resetZone.isNotBlank() && !resetZone.equals("local", ignoreCase = true)) continue
            val currentKey = GameStore.cycleKey(
                g.optString("resetTime", "00:00"),
                resetZone,
                nowMs,
                localTimeZone
            )
            val lastKey = lastNotifiedKey(id)
            if (lastKey == null || !CYCLE_KEY_RE.matches(lastKey) || currentKey > lastKey) {
                updates[GameStore.NOTIFIED_PREFIX + id] = currentKey
            }
        }
        if (updates.isNotEmpty()) {
            storage.edit {
                updates.forEach { (k, v) -> putString(k, v) }
            }
        }
    }

    fun lastNotifiedKey(id: String): String? =
        storage.getString(GameStore.NOTIFIED_PREFIX + id)

    /** Whether a game with alerts on has reached a newer cycle than the one last announced. */
    fun hasUnannouncedReset(nowMs: Long = clock()): Boolean =
        hasUnprocessedReset(includeMutedPreload = false, nowMs = nowMs)

    /**
     * Whether a tracked game has reached a newer cycle than [lastNotifiedKey]. When [includeMutedPreload]
     * is true, active games with alerts muted still count if they have a web URL to preload.
     */
    fun hasUnprocessedReset(includeMutedPreload: Boolean = false, nowMs: Long = clock()): Boolean {
        val games = load()
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty() || g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) continue
            val eligible = g.optBoolean("notifyEnabled", true) ||
                (includeMutedPreload && GameStore.hasPreloadableUrl(g))
            if (!eligible) continue
            val last = lastNotifiedKey(id) ?: continue
            if (!CYCLE_KEY_RE.matches(last)) continue
            val current = GameStore.cycleKey(g.optString("resetTime", "00:00"), g.optString("resetZone", "local"), nowMs, localTimeZone)
            if (current > last && (!GameStore.isAlreadyDoneInCycle(g, current) || (includeMutedPreload && GameStore.hasPreloadableUrl(g)))) return true
        }
        return false
    }

    fun setNotifiedKey(id: String, key: String) {
        storage.putString(GameStore.NOTIFIED_PREFIX + id, key)
    }

    fun setNotifiedKeys(updates: Map<String, String>) {
        if (updates.isEmpty()) return
        storage.edit {
            updates.forEach { (id, key) -> putString(GameStore.NOTIFIED_PREFIX + id, key) }
        }
    }

    fun saveGames(games: JSONArray) {
        storage.putString(GameStore.KEY_GAMES, games.toString())
    }

    private companion object {
        val CYCLE_KEY_RE = Regex("""\d{4}-\d{2}-\d{2}""")
    }
}

/**
 * Native mirror of the tracked games (schedule + alert flag + lastCycleKey). The WebView UI pushes the
 * list here when games or schedules change so the background worker can notify right when the next reset occurs.
 */
object GameStore {
    const val PREFS = "daily_deck_games"
    const val KEY_GAMES = "games_json"
    const val NOTIFIED_PREFIX = "notified_"

    fun repository(ctx: Context): GameRepository =
        GameRepository(SharedPrefsGameStorage(ctx))

    fun hasStoredGames(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_GAMES)

    fun load(ctx: Context): JSONArray = synchronized(ScheduleLock) { repository(ctx).load() }

    /** Saves the list. Newly seen games or schedule changes are anchored to the current cycle. */
    fun sync(ctx: Context, json: String) {
        val changedScheduleIds = repository(ctx).syncWithScheduleChanges(json)
        runCatching {
            val arr = JSONArray(json)
            val activeIds = HashSet<String>()
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)?.optString("id").orEmpty()
                if (id.isNotEmpty()) activeIds += id
            }
            if (changedScheduleIds.isNotEmpty()) StreakReminders.clearReminded(ctx, changedScheduleIds)
            StreakReminders.prune(ctx, activeIds)
        }
    }

    fun reanchorForward(ctx: Context, nowMs: Long = System.currentTimeMillis(), onlyLocalZones: Boolean = false) {
        repository(ctx).reanchorForward(nowMs, onlyLocalZones = onlyLocalZones)
    }

    fun lastNotifiedKey(ctx: Context, id: String): String? =
        synchronized(ScheduleLock) { repository(ctx).lastNotifiedKey(id) }

    fun hasPreloadableUrl(g: org.json.JSONObject): Boolean {
        if (g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) return false
        val u = g.optString("url").trim()
        return u.startsWith("https://", ignoreCase = true) || u.startsWith("http://", ignoreCase = true)
    }

    fun isAlreadyDoneInCycle(g: org.json.JSONObject, cycleKey: String): Boolean {
        if (g.optString("loggedCycle") == cycleKey) return true
        val status = g.optString("status")
        return (status == "completed" || status == "failed" || status == "missed") &&
            g.optString("lastCycleKey") == cycleKey
    }

    fun hasUnannouncedReset(ctx: Context): Boolean = synchronized(ScheduleLock) { repository(ctx).hasUnannouncedReset() }

    fun hasUnprocessedReset(ctx: Context, includeMutedPreload: Boolean = false): Boolean =
        synchronized(ScheduleLock) { repository(ctx).hasUnprocessedReset(includeMutedPreload = includeMutedPreload) }

    fun setNotifiedKey(ctx: Context, id: String, key: String) {
        synchronized(ScheduleLock) { repository(ctx).setNotifiedKey(id, key) }
    }

    fun setNotifiedKeys(ctx: Context, updates: Map<String, String>) {
        synchronized(ScheduleLock) { repository(ctx).setNotifiedKeys(updates) }
    }

    /**
     * Null when [gameId] is not present in the synced store; otherwise true when the game is
     * marked completed (with a logged result) or failed for its current cycle.
     */
    fun completedWithLoggedResultOrNull(
        ctx: Context,
        gameId: String,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): Boolean? = synchronized(ScheduleLock) {
        if (gameId.isEmpty()) return null
        val games = repository(ctx).load()
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            if (g.optString("id") != gameId) continue
            val currentCycle = cycleKey(
                g.optString("resetTime", "00:00"),
                g.optString("resetZone", "local"),
                nowMs,
                localTimeZone
            )
            val status = g.optString("status")
            if (status == "failed" && g.optString("lastCycleKey") == currentCycle) return true
            return (status == "completed" || status == "failed") &&
                g.optString("loggedResultCycle") == currentCycle
        }
        null
    }

    /**
     * True when the synced game entry is marked completed for its current cycle AND already has a
     * logged result recorded in the hub (`loggedResultCycle == currentCycle`).
     */
    fun isCompletedWithLoggedResult(
        ctx: Context,
        gameId: String,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): Boolean = completedWithLoggedResultOrNull(ctx, gameId, nowMs, localTimeZone) == true

    /**
     * Same definition of "which daily cycle are we in" as the JS side (getCycleDateKey):
     * uses calendar math in UTC or local time so DST transitions never shift the cycle date.
     */
    fun cycleKey(
        resetTime: String,
        resetZone: String,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): String {
        val parts = resetTime.split(":")
        val h = (parts.getOrNull(0)?.toIntOrNull() ?: 0).coerceIn(0, 23)
        val m = (parts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 59)
        val tz = resolveZone(resetZone, localTimeZone)
        val nowCal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val resetTodayCal = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (nowCal.timeInMillis < resetTodayCal.timeInMillis) {
            nowCal.add(Calendar.DAY_OF_MONTH, -1)
        }
        return String.format(
            Locale.US, "%04d-%02d-%02d",
            nowCal.get(Calendar.YEAR), nowCal.get(Calendar.MONTH) + 1, nowCal.get(Calendar.DAY_OF_MONTH)
        )
    }

    /**
     * Calculates milliseconds until the next daily puzzle reset for a game.
     */
    fun msUntilNextReset(
        resetTime: String,
        resetZone: String,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val parts = resetTime.split(":")
        val h = (parts.getOrNull(0)?.toIntOrNull() ?: 0).coerceIn(0, 23)
        val m = (parts.getOrNull(1)?.toIntOrNull() ?: 0).coerceIn(0, 59)
        val tz = resolveZone(resetZone, localTimeZone)
        // Pick the calendar day first, then set the wall-clock time on it. (Adding a day after setting
        // the time would carry a DST-adjusted time, e.g. 02:30 -> 03:30 on spring-forward day, into
        // every following day.)
        fun resetOn(dayOffset: Int): Long = Calendar.getInstance(tz).apply {
            timeInMillis = nowMs
            if (dayOffset != 0) add(Calendar.DAY_OF_MONTH, dayOffset)
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val today = resetOn(0)
        val target = if (today > nowMs) today else resetOn(1)
        return (target - nowMs).coerceAtLeast(1_000L)
    }

    /**
     * Finds the shortest delay (in ms) until the next reset across all games that have notifications enabled (P12).
     * Returns null if no game has notifications enabled.
     */
    fun nextResetDelayMs(
        games: JSONArray,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): Long? = nextScheduleDelayMs(games, includeMutedPreload = false, nowMs = nowMs, localTimeZone = localTimeZone)

    /**
     * Shortest delay (in ms) until the next reset that will actually post a user-visible notification
     * (excluding muted games and games suppressed by [isNotificationSuppressed]).
     */
    fun nextActiveAlertDelayMs(
        games: JSONArray,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault(),
        isNotificationSuppressed: (org.json.JSONObject) -> Boolean = { false }
    ): Long? {
        var minDelay: Long? = null
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty() || g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) continue
            if (!g.optBoolean("notifyEnabled", true) || isNotificationSuppressed(g)) continue
            val delay = msUntilNextReset(
                g.optString("resetTime", "00:00"),
                g.optString("resetZone", "local"),
                nowMs,
                localTimeZone
            )
            if (minDelay == null || delay < minDelay) {
                minDelay = delay
            }
        }
        return minDelay
    }

    /**
     * Shortest delay (in ms) until the next reset across alert-enabled games, plus active preloadable
     * games when [includeMutedPreload] is true (so Preload Games After Reset runs even with alerts off).
     */
    fun nextScheduleDelayMs(
        games: JSONArray,
        includeMutedPreload: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        localTimeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        var minDelay: Long? = null
        for (i in 0 until games.length()) {
            val g = games.optJSONObject(i) ?: continue
            val id = g.optString("id")
            if (id.isEmpty() || g.optBoolean("archived", false) || g.optBoolean("nonDaily", false)) continue
            val eligible = g.optBoolean("notifyEnabled", true) ||
                (includeMutedPreload && hasPreloadableUrl(g))
            if (!eligible) continue
            val delay = msUntilNextReset(
                g.optString("resetTime", "00:00"),
                g.optString("resetZone", "local"),
                nowMs,
                localTimeZone
            )
            if (minDelay == null || delay < minDelay) {
                minDelay = delay
            }
        }
        return minDelay
    }

    /**
     * Zone a schedule is evaluated in: "local" = the device zone, "utc", or an IANA id such as
     * "America/New_York" (the zone the reset time was published in). Unknown ids fall back to local.
     * Mirrors normalizeZone() in assets/hub-core.js.
     */
    fun resolveZone(resetZone: String?, localTimeZone: TimeZone = TimeZone.getDefault()): TimeZone {
        val raw = resetZone?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("local", ignoreCase = true)) return localTimeZone
        val lower = raw.lowercase(Locale.US)
        if (lower in UTC_ALIASES) return TimeZone.getTimeZone("UTC")
        LEGACY_ZONE_ALIASES[lower]?.let { return TimeZone.getTimeZone(it) }
        if (!raw.contains('/')) return localTimeZone
        val tz = TimeZone.getTimeZone(raw)
        // getTimeZone() silently returns GMT for ids it doesn't know.
        if (tz.id == raw) return tz
        val canonicalId = AVAILABLE_ZONES_BY_LOWER[lower]
        return if (canonicalId != null) TimeZone.getTimeZone(canonicalId) else localTimeZone
    }

    private val AVAILABLE_ZONES_BY_LOWER: Map<String, String> by lazy {
        TimeZone.getAvailableIDs().associateBy { it.lowercase(Locale.US) }
    }

    private val LEGACY_ZONE_ALIASES = mapOf(
        "us/eastern" to "America/New_York",
        "us/central" to "America/Chicago",
        "us/mountain" to "America/Denver",
        "us/pacific" to "America/Los_Angeles",
        "us/alaska" to "America/Anchorage",
        "us/hawaii" to "Pacific/Honolulu",
        "est5edt" to "America/New_York",
        "cst6cdt" to "America/Chicago",
        "mst7mdt" to "America/Denver",
        "pst8pdt" to "America/Los_Angeles",
        "asia/calcutta" to "Asia/Kolkata",
        "europe/kiev" to "Europe/Kyiv",
        "america/buenos_aires" to "America/Argentina/Buenos_Aires",
        "pacific/ponape" to "Pacific/Pohnpei"
    )

    private val UTC_ALIASES = setOf("utc", "gmt", "z", "zulu", "etc/utc", "etc/gmt", "etc/uct", "uct", "etc/zulu", "universal", "etc/universal")

    /**
     * Formats a game's next reset in the device's local time zone (e.g. "7:00 PM"), whatever zone
     * the schedule itself is stored in.
     */
    fun formatLocalResetTime(
        resetTime: String,
        resetZone: String,
        localTimeZone: TimeZone = TimeZone.getDefault(),
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val next = nowMs + msUntilNextReset(resetTime, resetZone, nowMs, localTimeZone)
        val localCal = Calendar.getInstance(localTimeZone).apply { timeInMillis = next }
        val localH = localCal.get(Calendar.HOUR_OF_DAY)
        val localM = localCal.get(Calendar.MINUTE)
        val period = if (localH >= 12) "PM" else "AM"
        val h12 = if (localH % 12 == 0) 12 else localH % 12
        return String.format(Locale.US, "%d:%02d %s", h12, localM, period)
    }
}
