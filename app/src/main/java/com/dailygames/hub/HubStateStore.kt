package com.dailygames.hub

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Durable, size-unbounded storage for the hub's full JSON state (games, every day of history and
 * every logged result). Replaces WebView localStorage, which is capped at roughly 5 MB per origin.
 *
 * Safety rules:
 *  - Writes are atomic: new JSON goes to a temp file (fsync), the current file is copied to `.bak.tmp`
 *    (fsync) and renamed to `.bak`, then the temp file is renamed directly over `hub_state.json`
 *    so `hub_state.json` stays continuously present on disk. The previous good copy always survives a
 *    failed write.
 *  - Reads fall back to `.bak` when the main file can't be read or fails JSON validation. If neither
 *    can be read, [read] returns [READ_ERROR] (not ""), so the hub knows data exists and refuses to
 *    overwrite it with an empty state.
 *  - A failed write is re-queued and retried on the next save; [onWriteResult] reports failures
 *    (false) and the first success after them (true) so the hub can tell the user.
 */
class HubStateStore(
    private val file: File,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hub-state-writer").apply { isDaemon = false }
    },
    private val onWriteResult: ((Boolean) -> Unit)? = null
) {
    private val pending = AtomicReference<String?>(null)
    /** True while a flush task is queued on [executor] and hasn't started yet. */
    private val flushScheduled = AtomicBoolean(false)
    private val writeInProgress = AtomicBoolean(false)
    @Volatile private var lastWriteFailed = false
    private val lock = Any()
    private val backup get() = File(file.parentFile, file.name + ".bak")
    private val backupTemp get() = File(file.parentFile, file.name + ".bak.tmp")
    private val temp get() = File(file.parentFile, file.name + ".tmp")

    /** The stored JSON; "" when nothing has ever been saved; [READ_ERROR] when data exists but can't be read. */
    fun read(): String = synchronized(lock) {
        pending.get()?.let { return it }
        return readSnapshot(file)
    }

    /** Queues [json] to be written; returns immediately. Blank input is ignored (never wipes data). */
    fun write(json: String) {
        if (json.isBlank()) return
        pending.set(json)
        // One queued task picks up the newest JSON. Tracked separately from `pending`, which also
        // holds a failed write waiting for its retry: that must not stop this save from scheduling one.
        if (!flushScheduled.compareAndSet(false, true)) return
        try {
            executor.execute {
                flushScheduled.set(false)
                flush()
            }
        } catch (e: Exception) {
            flushScheduled.set(false)
            flush() // executor shut down (activity finishing): write synchronously
        }
    }

    /** Writes any queued JSON now on the calling thread. */
    fun flush() {
        synchronized(lock) {
            val json = pending.getAndSet(null) ?: return
            writeInProgress.set(true)
            try {
                if (!writeAtomically(json)) {
                    // Keep it queued (unless something newer arrived) so the next save retries.
                    pending.compareAndSet(null, json)
                    lastWriteFailed = true
                    runCatching { onWriteResult?.invoke(false) }
                } else if (lastWriteFailed) {
                    lastWriteFailed = false
                    runCatching { onWriteResult?.invoke(true) }
                }
            } finally {
                writeInProgress.set(false)
            }
        }
    }

    /** Flushes on the store's own writer thread (e.g. from onPause) without blocking the caller. */
    fun flushAsync() {
        try {
            executor.execute { flush() }
        } catch (e: Exception) {
            flush()
        }
    }

    /**
     * Flushes any pending or in-flight write on the non-daemon writer thread and waits up to
     * [timeoutMs] (e.g. in `onStop()` before Android's cached-app freezer can freeze the process).
     * Returns immediately in 0ms when nothing is pending or writing.
     */
    fun flushBlocking(timeoutMs: Long = 500L) {
        if (pending.get() == null && !writeInProgress.get() && !flushScheduled.get()) return
        val latch = java.util.concurrent.CountDownLatch(1)
        try {
            executor.execute {
                try {
                    flush()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS) }
        } catch (_: Exception) {
            flush()
        }
    }

    /**
     * Moves an unreadable state aside (`hub_state.unreadable-<time>.json`) so the hub can start fresh
     * without ever deleting the user's data.
     */
    fun quarantine(): Boolean = synchronized(lock) {
        pending.set(null)
        lastWriteFailed = false
        synchronized(fileLock) {
            var ok = true
            val stamp = System.currentTimeMillis()
            listOf(file, backup).forEach { f ->
                if (f.exists()) {
                    val dest = File(f.parentFile, "${file.nameWithoutExtension}.unreadable-$stamp-${f.extension}.json")
                    ok = f.renameTo(dest) && ok
                }
            }
            if (verifiedPath == file.path) {
                verifiedPath = null
                verifiedLength = -1L
                verifiedMtime = -1L
            }
            ok
        }
    }

    /** Stops the writer thread after flushing, waiting briefly for an in-flight write. */
    fun close() {
        flush()
        executor.shutdown()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
    }

    private fun writeAtomically(json: String): Boolean = synchronized(fileLock) {
        val dir = file.parentFile ?: return false
        if (!dir.exists()) dir.mkdirs()
        val tmp = temp
        val bak = backup
        val bakTmp = backupTemp
        val newIsComplete = looksComplete(json)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // Keep `file` continuously present: hard-link (or copy) `file` -> `.bak.tmp` -> rename to `.bak`,
            // then atomically rename `tmp` directly over `file`.
            if (file.exists()) {
                if (!file.isFile) return false
                val alreadyVerified = verifiedPath == file.path &&
                    verifiedLength > 0L &&
                    file.length() == verifiedLength &&
                    file.lastModified() == verifiedMtime
                val backupExisting = if (alreadyVerified) {
                    true
                } else {
                    val existing = readFile(file)
                    existing != null && looksComplete(existing)
                }
                if (backupExisting) {
                    if (bakTmp.exists() && !bakTmp.delete()) return false
                    val hardLinked = runCatching {
                        android.system.Os.link(file.path, bakTmp.path)
                        bakTmp.isFile
                    }.getOrDefault(false)
                    if (!hardLinked) {
                        if (bakTmp.exists()) runCatching { bakTmp.delete() }
                        FileInputStream(file).use { input ->
                            FileOutputStream(bakTmp).use { out ->
                                input.copyTo(out)
                                out.flush()
                                out.fd.sync()
                            }
                        }
                    }
                    if (!replaceFile(bakTmp, bak)) {
                        runCatching { bakTmp.delete() }
                        return false
                    }
                }
            }
            if (!replaceFile(tmp, file)) {
                if (verifiedPath == file.path) {
                    verifiedPath = null
                    verifiedLength = -1L
                    verifiedMtime = -1L
                }
                return false
            }
            syncDirectory(dir)
            if (newIsComplete && file.isFile) {
                verifiedPath = file.path
                verifiedLength = file.length()
                verifiedMtime = file.lastModified()
            } else if (verifiedPath == file.path) {
                verifiedPath = null
                verifiedLength = -1L
                verifiedMtime = -1L
            }
            return true
        } catch (e: Throwable) {
            return false
        } finally {
            if (bakTmp.exists()) runCatching { bakTmp.delete() }
            if (tmp.exists() && file.exists()) runCatching { tmp.delete() }
        }
    }

    /** Replaces [dest] with [src], using POSIX atomic rename and falling back if rename-over-existing fails. */
    private fun replaceFile(src: File, dest: File): Boolean {
        if (src.renameTo(dest)) return true
        // POSIX rename(2) atomically overwrites an existing destination file.
        val posixReplaced = runCatching {
            android.system.Os.rename(src.path, dest.path)
            true
        }.getOrDefault(false)
        if (posixReplaced) return true
        if (dest.exists() && !dest.delete()) return false
        return src.renameTo(dest)
    }

    /** fsync the directory so the rename itself survives a power loss (best effort). */
    private fun syncDirectory(dir: File) {
        runCatching {
            val fd = android.system.Os.open(dir.path, android.system.OsConstants.O_RDONLY, 0)
            try {
                android.system.Os.fsync(fd)
            } finally {
                android.system.Os.close(fd)
            }
        }
    }

    internal data class RootInspection(
        val valid: Boolean,
        val hasGamesArray: Boolean,
        val hasBackupHeaderKey: Boolean,
        val openBraceIndex: Int
    )

    companion object {
        const val FILE_NAME = "hub_state.json"
        const val READ_ERROR = "__DAILES_READ_ERROR__"
        /** Refuse to load anything absurd (a corrupt file would otherwise exhaust memory). */
        private const val MAX_STATE_BYTES = 200L * 1024 * 1024
        private const val MAX_JSON_DEPTH = 512
        /** Coordinates reads (including AutoBackup snapshots) and atomic swaps across threads/instances. */
        private val fileLock = Any()
        @Volatile private var verifiedPath: String? = null
        @Volatile private var verifiedLength: Long = -1L
        @Volatile private var verifiedMtime: Long = -1L

        private const val ST_OBJ_KEY_OR_END = 0
        private const val ST_OBJ_KEY = 1
        private const val ST_OBJ_COLON = 2
        private const val ST_VALUE = 3
        private const val ST_ARR_VAL_OR_END = 4
        private const val ST_AFTER_VALUE = 5

        /** Reads persisted state (falling back to `.bak`) without creating a writer executor. */
        fun readSnapshot(file: File): String = synchronized(fileLock) {
            val backup = File(file.parentFile, file.name + ".bak")
            val main = readFile(file)
            if (main != null && looksComplete(main)) {
                if (file.isFile) {
                    verifiedPath = file.path
                    verifiedLength = file.length()
                    verifiedMtime = file.lastModified()
                }
                return main
            }
            val bak = readFile(backup)
            if (bak != null && looksComplete(bak)) return bak
            // Neither looks whole: hand over whatever there is and let the hub decide (it shows the
            // "couldn't be read" banner instead of overwriting it).
            if (main != null && main.isNotBlank()) return main
            if (bak != null && bak.isNotBlank()) return bak
            val anyExists = (file.exists() && file.length() > 0) || (backup.exists() && backup.length() > 0)
            return if (anyExists) READ_ERROR else ""
        }

        /**
         * Fast zero-DOM streaming JSON structural & grammar check (O(N) single char scan, zero
         * `JSONObject` / `String` heap allocations on multi-MB snapshots).
         *
         * Rejects truncated/corrupt JSON, NUL bytes, trailing garbage, empty `{}` shells, and non-array
         * top-level `"games"` values, while still accepting minimal valid JSON objects in unit tests.
         */
        internal fun looksComplete(text: String): Boolean = inspectRoot(text).valid

        internal fun inspectRoot(text: String): RootInspection {
            val invalid = RootInspection(valid = false, hasGamesArray = false, hasBackupHeaderKey = false, openBraceIndex = -1)
            if (text.indexOf('\u0000') >= 0) return invalid
            val len = text.length
            var start = 0
            while (start < len && text[start].isWhitespace()) start++
            var end = len
            while (end > start && text[end - 1].isWhitespace()) end--
            if (end - start < 2 || text[start] != '{' || text[end - 1] != '}') return invalid

            var stack = BooleanArray(64)
            stack[0] = true // true = object, false = array
            var depth = 1
            var state = ST_OBJ_KEY_OR_END
            var topLevelKeys = 0
            var expectingRootGamesArray = false
            var hasGamesArray = false
            var hasBackupHeaderKey = false
            var i = start + 1

            while (i < end) {
                val ch = text[i]
                if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t' || ch.isWhitespace()) {
                    i++
                    continue
                }
                when (state) {
                    ST_OBJ_KEY_OR_END, ST_OBJ_KEY -> {
                        if (ch == '}' && state == ST_OBJ_KEY_OR_END) {
                            depth--
                            i++
                            if (depth == 0) {
                                val ok = i == end && topLevelKeys > 0
                                return RootInspection(ok, ok && hasGamesArray, hasBackupHeaderKey, start)
                            }
                            state = ST_AFTER_VALUE
                        } else if (ch == '"') {
                            val keyEnd = scanJsonString(text, i, end)
                            if (keyEnd < 0) return invalid
                            if (depth == 1) {
                                topLevelKeys++
                                expectingRootGamesArray = isGamesKeyLiteral(text, i + 1, keyEnd - 1)
                                if (!hasBackupHeaderKey && isBackupHeaderKeyLiteral(text, i + 1, keyEnd - 1)) {
                                    hasBackupHeaderKey = true
                                }
                            }
                            i = keyEnd
                            state = ST_OBJ_COLON
                        } else {
                            return invalid
                        }
                    }

                    ST_OBJ_COLON -> {
                        if (ch != ':') return invalid
                        i++
                        state = ST_VALUE
                    }

                    ST_ARR_VAL_OR_END, ST_VALUE -> {
                        if (ch == ']' && state == ST_ARR_VAL_OR_END) {
                            depth--
                            i++
                            state = ST_AFTER_VALUE
                            continue
                        }
                        if (depth == 1 && expectingRootGamesArray) {
                            if (ch != '[') return invalid
                            hasGamesArray = true
                            expectingRootGamesArray = false
                        }
                        when (ch) {
                            '{' -> {
                                if (depth >= MAX_JSON_DEPTH) return invalid
                                if (depth >= stack.size) stack = stack.copyOf(stack.size * 2)
                                stack[depth++] = true
                                i++
                                state = ST_OBJ_KEY_OR_END
                            }
                            '[' -> {
                                if (depth >= MAX_JSON_DEPTH) return invalid
                                if (depth >= stack.size) stack = stack.copyOf(stack.size * 2)
                                stack[depth++] = false
                                i++
                                state = ST_ARR_VAL_OR_END
                            }
                            '"' -> {
                                val strEnd = scanJsonString(text, i, end)
                                if (strEnd < 0) return invalid
                                i = strEnd
                                state = ST_AFTER_VALUE
                            }
                            't' -> {
                                if (i + 4 > end || !text.regionMatches(i, "true", 0, 4)) return invalid
                                i += 4
                                if (i < end && !isValueDelimiter(text[i])) return invalid
                                state = ST_AFTER_VALUE
                            }
                            'f' -> {
                                if (i + 5 > end || !text.regionMatches(i, "false", 0, 5)) return invalid
                                i += 5
                                if (i < end && !isValueDelimiter(text[i])) return invalid
                                state = ST_AFTER_VALUE
                            }
                            'n' -> {
                                if (i + 4 > end || !text.regionMatches(i, "null", 0, 4)) return invalid
                                i += 4
                                if (i < end && !isValueDelimiter(text[i])) return invalid
                                state = ST_AFTER_VALUE
                            }
                            '-', in '0'..'9' -> {
                                val numEnd = scanJsonNumber(text, i, end)
                                if (numEnd < 0) return invalid
                                i = numEnd
                                state = ST_AFTER_VALUE
                            }
                            else -> return invalid
                        }
                    }

                    ST_AFTER_VALUE -> {
                        val inObject = stack[depth - 1]
                        when (ch) {
                            ',' -> {
                                i++
                                state = if (inObject) ST_OBJ_KEY else ST_VALUE
                            }
                            '}' -> {
                                if (!inObject) return invalid
                                depth--
                                i++
                                if (depth == 0) {
                                    val ok = i == end && topLevelKeys > 0
                                    return RootInspection(ok, ok && hasGamesArray, hasBackupHeaderKey, start)
                                }
                            }
                            ']' -> {
                                if (inObject) return invalid
                                depth--
                                i++
                            }
                            else -> return invalid
                        }
                    }
                }
            }
            return invalid
        }

        private fun isValueDelimiter(c: Char): Boolean =
            c == ',' || c == '}' || c == ']' || c == ' ' || c == '\n' || c == '\r' || c == '\t' || c.isWhitespace()

        private fun isHexDigit(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        /** Scans a JSON string starting at opening quote [quoteIdx]; returns index after closing quote or -1. */
        private fun scanJsonString(text: String, quoteIdx: Int, end: Int): Int {
            var i = quoteIdx + 1
            while (i < end) {
                val c = text[i]
                if (c == '"') return i + 1
                if (c < '\u0020') return -1
                if (c == '\\') {
                    if (i + 1 >= end) return -1
                    when (text[i + 1]) {
                        '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> i += 2
                        'u' -> {
                            if (i + 5 >= end) return -1
                            if (!isHexDigit(text[i + 2]) || !isHexDigit(text[i + 3]) ||
                                !isHexDigit(text[i + 4]) || !isHexDigit(text[i + 5])
                            ) return -1
                            i += 6
                        }
                        else -> return -1
                    }
                } else {
                    i++
                }
            }
            return -1
        }

        /** Scans an RFC 8259 JSON number starting at [startIdx]; returns index after the number or -1. */
        private fun scanJsonNumber(text: String, startIdx: Int, end: Int): Int {
            var i = startIdx
            if (text[i] == '-') {
                i++
                if (i >= end) return -1
            }
            when (text[i]) {
                '0' -> {
                    i++
                    if (i < end && text[i] in '0'..'9') return -1
                }
                in '1'..'9' -> {
                    i++
                    while (i < end && text[i] in '0'..'9') i++
                }
                else -> return -1
            }
            if (i < end && text[i] == '.') {
                i++
                if (i >= end || text[i] !in '0'..'9') return -1
                while (i < end && text[i] in '0'..'9') i++
            }
            if (i < end && (text[i] == 'e' || text[i] == 'E')) {
                i++
                if (i < end && (text[i] == '+' || text[i] == '-')) i++
                if (i >= end || text[i] !in '0'..'9') return -1
                while (i < end && text[i] in '0'..'9') i++
            }
            if (i < end && !isValueDelimiter(text[i])) return -1
            return i
        }

        private fun isBackupHeaderKeyLiteral(text: String, contentStart: Int, contentEnd: Int): Boolean {
            val len = contentEnd - contentStart
            return (len == 3 && text.regionMatches(contentStart, "app", 0, 3)) ||
                (len == 7 && text.regionMatches(contentStart, "version", 0, 7)) ||
                (len == 10 && text.regionMatches(contentStart, "exportedAt", 0, 10)) ||
                (len == 15 && text.regionMatches(contentStart, "exportedAtLocal", 0, 15)) ||
                (len == 9 && text.regionMatches(contentStart, "automatic", 0, 9))
        }

        private fun isGamesKeyLiteral(text: String, contentStart: Int, contentEnd: Int): Boolean {
            val len = contentEnd - contentStart
            if (len == 5 && text.regionMatches(contentStart, "games", 0, 5)) return true
            if (len !in 6..30) return false
            // Handle escaped unicode characters in top-level key if ever present.
            var pos = contentStart
            var matchIdx = 0
            val target = "games"
            while (pos < contentEnd) {
                if (matchIdx >= target.length) return false
                val ch = if (text[pos] == '\\' && pos + 5 < contentEnd && text[pos + 1] == 'u') {
                    val code = text.substring(pos + 2, pos + 6).toIntOrNull(16) ?: return false
                    pos += 6
                    code.toChar()
                } else if (text[pos] == '\\') {
                    return false
                } else {
                    text[pos++]
                }
                if (ch != target[matchIdx++]) return false
            }
            return matchIdx == target.length
        }

        private fun readFile(f: File): String? {
            if (!f.exists() || !f.isFile) return null
            if (f.length() > MAX_STATE_BYTES) return null
            return try {
                f.readText(Charsets.UTF_8)
            } catch (e: Throwable) {
                // IOException, or OutOfMemoryError on a huge/corrupt file: report "unreadable", never crash.
                null
            }
        }
    }
}

