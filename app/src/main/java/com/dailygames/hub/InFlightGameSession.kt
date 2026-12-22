package com.dailygames.hub

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Persists an in-progress [GameActivity] session atomically so play time, captured results, and
 * earlier switched games survive if a notification tap clears [GameActivity] via `CLEAR_TOP`
 * before `setResult` is delivered back to [HubActivity].
 */
object InFlightGameSession {
    const val FILE_NAME = "inflight_game_session.json"
    const val MAX_SESSION_AGE_MS = 12 * 60 * 60 * 1000L
    private const val MAX_JSON_BYTES = 1024 * 1024L
    private val lock = Any()
    private val fileLock = Any()
    private var latestPending: Snapshot? = null
    private var explicitlyCleared: Boolean = false
    private var stateGeneration: Long = 0L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "inflight-session-io").apply { isDaemon = true }
    }

    data class Snapshot(
        val gameId: String,
        val openLog: Boolean,
        val elapsedMs: Long,
        val openedAt: Long,
        val shareText: String,
        val shareConfirmed: Boolean,
        val earlierJson: String,
        val effectiveUrl: String = "",
        val savedAt: Long = 0L
    ) {
        fun isStale(nowMs: Long = System.currentTimeMillis()): Boolean =
            savedAt > 0L && (nowMs - savedAt) > MAX_SESSION_AGE_MS

        fun toJson(): String = JSONObject()
            .put("gameId", gameId)
            .put("openLog", openLog)
            .put("elapsedMs", elapsedMs)
            .put("openedAt", openedAt)
            .put("shareText", shareText)
            .put("shareConfirmed", shareConfirmed)
            .put("earlierJson", earlierJson)
            .put("effectiveUrl", effectiveUrl)
            .put("savedAt", savedAt)
            .toString()

        companion object {
            fun fromJson(raw: String?): Snapshot? {
                if (raw.isNullOrBlank()) return null
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
                val id = obj.optString("gameId").trim()
                if (id.isEmpty()) return null
                return Snapshot(
                    gameId = id,
                    openLog = obj.optBoolean("openLog", false),
                    elapsedMs = obj.optLong("elapsedMs", 0L).coerceAtLeast(0L),
                    openedAt = obj.optLong("openedAt", 0L).coerceAtLeast(0L),
                    shareText = obj.optString("shareText", ""),
                    shareConfirmed = obj.optBoolean("shareConfirmed", false),
                    earlierJson = obj.optString("earlierJson", ""),
                    effectiveUrl = obj.optString("effectiveUrl", ""),
                    savedAt = obj.optLong("savedAt", 0L).coerceAtLeast(0L)
                )
            }
        }
    }

    private fun sessionFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    fun save(ctx: Context, snapshot: Snapshot): Boolean {
        synchronized(lock) {
            latestPending = null
            explicitlyCleared = false
            stateGeneration++
        }
        return saveToFile(sessionFile(ctx), snapshot)
    }

    /**
     * Queues an atomic snapshot write on a background daemon thread so `out.fd.sync()` never blocks
     * the Android UI thread during game transitions, result capture, or `onPause()`.
     */
    fun saveAsync(ctx: Context, snapshot: Snapshot) {
        if (snapshot.gameId.isBlank()) return
        val file = sessionFile(ctx.applicationContext)
        val gen: Long
        synchronized(lock) {
            latestPending = snapshot
            explicitlyCleared = false
            gen = ++stateGeneration
        }
        ioExecutor.execute {
            synchronized(fileLock) {
                val shouldWrite = synchronized(lock) {
                    stateGeneration == gen && latestPending != null
                }
                if (!shouldWrite) return@execute
                saveToFile(file, snapshot)
                val clearedWhileWriting = synchronized(lock) {
                    if (stateGeneration == gen) {
                        latestPending = null
                        false
                    } else {
                        latestPending == null
                    }
                }
                if (clearedWhileWriting) {
                    clearFile(file)
                }
            }
        }
    }

    fun consume(ctx: Context): Snapshot? = consumeFromState(sessionFile(ctx.applicationContext))

    internal fun consumeFromState(file: File): Snapshot? {
        val pending: Snapshot?
        val skipDisk: Boolean
        synchronized(lock) {
            pending = latestPending
            skipDisk = pending == null && explicitlyCleared
            latestPending = null
            explicitlyCleared = true
            stateGeneration++
        }
        if (pending != null) {
            ioExecutor.execute { clearFile(file) }
            return pending.takeIf { !it.isStale() }
        }
        if (skipDisk) return null
        return consumeFromFile(file)?.takeIf { !it.isStale() }
    }

    fun consumeAsync(ctx: Context, onFound: (Snapshot) -> Unit) {
        val appCtx = ctx.applicationContext
        val pending: Snapshot?
        val skipDisk: Boolean
        synchronized(lock) {
            pending = latestPending
            skipDisk = pending == null && explicitlyCleared
            latestPending = null
            explicitlyCleared = true
            stateGeneration++
        }
        val file = sessionFile(appCtx)
        if (pending != null) {
            ioExecutor.execute { clearFile(file) }
            pending.takeIf { !it.isStale() }?.let(onFound)
            return
        }
        if (skipDisk) return
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        ioExecutor.execute {
            val snap = consumeFromFile(file)?.takeIf { !it.isStale() } ?: return@execute
            mainHandler.post { onFound(snap) }
        }
    }

    fun clear(ctx: Context) {
        synchronized(lock) {
            latestPending = null
            explicitlyCleared = true
            stateGeneration++
        }
        clearFile(sessionFile(ctx))
    }

    fun clearAsync(ctx: Context) {
        val file = sessionFile(ctx.applicationContext)
        synchronized(lock) {
            latestPending = null
            explicitlyCleared = true
            stateGeneration++
        }
        ioExecutor.execute { clearFile(file) }
    }

    internal fun saveToFile(file: File, snapshot: Snapshot): Boolean = synchronized(fileLock) {
        if (snapshot.gameId.isBlank()) return false
        val dir = file.parentFile ?: return false
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        return try {
            val bytes = snapshot.toJson().toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (tmp.renameTo(file)) return true
            val posixReplaced = runCatching {
                android.system.Os.rename(tmp.path, file.path)
                true
            }.getOrDefault(false)
            if (posixReplaced) return true
            if (file.exists() && !file.delete()) return false
            tmp.renameTo(file)
        } catch (_: Throwable) {
            false
        } finally {
            if (tmp.exists() && file.exists()) runCatching { tmp.delete() }
        }
    }

    internal fun consumeFromFile(file: File): Snapshot? = synchronized(fileLock) {
        if (!file.exists() || !file.isFile) return null
        val snap = try {
            if (file.length() in 1L..MAX_JSON_BYTES) {
                Snapshot.fromJson(file.readText(Charsets.UTF_8))
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { file.delete() }
            runCatching { File(file.parentFile, file.name + ".tmp").delete() }
        }
        snap
    }

    internal fun clearFile(file: File) = synchronized(fileLock) {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
        Unit
    }
}
