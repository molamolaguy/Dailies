package com.dailygames.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class InFlightGameSessionTest {
    private fun tempFile(): File =
        File(Files.createTempDirectory("inflight").toFile(), InFlightGameSession.FILE_NAME)

    @Test
    fun saveThenConsumeRoundTripsAndRemovesFile() {
        val file = tempFile()
        val snap = InFlightGameSession.Snapshot(
            gameId = "wordle",
            openLog = true,
            elapsedMs = 42_500L,
            openedAt = 1_773_540_000_000L,
            shareText = "Wordle 1234 3/6\n🟩🟩🟩🟩🟩",
            shareConfirmed = true,
            earlierJson = """[{"id":"connections","elapsedMs":15000,"openedAt":1773539000000,"share":"","confirmed":false}]""",
            effectiveUrl = "https://www.merriam-webster.com/games/quordle"
        )

        assertTrue(InFlightGameSession.saveToFile(file, snap))
        assertTrue(file.exists())
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())

        val consumed = InFlightGameSession.consumeFromFile(file)
        assertNotNull(consumed)
        assertEquals(snap, consumed)
        assertFalse(file.exists())
        assertNull(InFlightGameSession.consumeFromFile(file))
    }

    @Test
    fun clearRemovesExistingAndTempFiles() {
        val file = tempFile()
        val tmp = File(file.parentFile, file.name + ".tmp")
        val snap = InFlightGameSession.Snapshot("w", false, 1000L, 100L, "", false, "")
        assertTrue(InFlightGameSession.saveToFile(file, snap))
        tmp.writeText("stale")
        InFlightGameSession.clearFile(file)
        assertFalse(file.exists())
        assertFalse(tmp.exists())
        assertNull(InFlightGameSession.consumeFromFile(file))
    }

    @Test
    fun corruptOrBlankSessionFileReturnsNullAndCleansUp() {
        val file = tempFile()
        file.writeText("{not-valid-json")
        assertNull(InFlightGameSession.consumeFromFile(file))
        assertFalse(file.exists())

        // Missing or blank gameId is treated as invalid and cleaned up.
        file.writeText("""{"gameId":"  ","elapsedMs":500}""")
        assertNull(InFlightGameSession.consumeFromFile(file))
        assertFalse(file.exists())

        // Blank gameId refuses to write.
        assertFalse(
            InFlightGameSession.saveToFile(
                file,
                InFlightGameSession.Snapshot("", false, 0L, 0L, "", false, "")
            )
        )
        assertFalse(file.exists())
    }

    @Test
    fun savedAt_roundTripsAndDetectsStaleSessionsBeyondTwelveHours() {
        val file = tempFile()
        val now = 1_790_000_000_000L
        val fresh = InFlightGameSession.Snapshot(
            gameId = "connections",
            openLog = false,
            elapsedMs = 12_000L,
            openedAt = now - 60_000L,
            shareText = "",
            shareConfirmed = false,
            earlierJson = "",
            savedAt = now - 3_600_000L
        )
        assertTrue(InFlightGameSession.saveToFile(file, fresh))
        val loadedFresh = InFlightGameSession.consumeFromFile(file)
        assertNotNull(loadedFresh)
        assertEquals(fresh.savedAt, loadedFresh!!.savedAt)
        assertFalse(loadedFresh.isStale(now))

        val stale = fresh.copy(savedAt = now - InFlightGameSession.MAX_SESSION_AGE_MS - 1L)
        assertTrue(stale.isStale(now))

        // Legacy snapshots with savedAt == 0L are not treated as stale by timestamp alone.
        val legacy = fresh.copy(savedAt = 0L)
        assertFalse(legacy.isStale(now))
    }

    @Test
    fun explicitlyClearedTombstoneBlocksStaleDiskReadUntilNewSave() {
        val file = tempFile()
        val snap = InFlightGameSession.Snapshot("wordle", false, 5_000L, 1_000L, "", false, "", savedAt = System.currentTimeMillis())
        // First consume sets explicitlyCleared = true.
        assertNull(InFlightGameSession.consumeFromState(file))
        // Simulate a late disk write racing after clear/consume without a fresh save() clearing the tombstone.
        assertTrue(InFlightGameSession.saveToFile(file, snap))
        assertNull(InFlightGameSession.consumeFromState(file))
        // Once the disk copy is directly read after tombstone reset via saveToFile cleanup, ensure file stays readable by raw reader.
        assertNotNull(InFlightGameSession.consumeFromFile(file))
    }
}
