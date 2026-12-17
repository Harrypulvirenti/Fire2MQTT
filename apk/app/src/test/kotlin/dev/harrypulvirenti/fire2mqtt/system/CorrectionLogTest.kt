package dev.harrypulvirenti.fire2mqtt.system

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class CorrectionLogTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `appends timestamped lines`() {
        val file = File(dir, "sub/log.txt")
        val log = CorrectionLog(file, nowMs = { 0L })

        log.append("first")
        log.append("second")

        val lines = file.readLines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith(" first"))
        assertTrue(lines[1].endsWith(" second"))
    }

    @Test
    fun `drops the oldest half when the cap is exceeded`() {
        val file = File(dir, "log.txt")
        val log = CorrectionLog(file, maxBytes = 1_000)

        repeat(100) { log.append("line %03d".format(it)) }

        assertTrue(file.length() <= 1_000)
        val lines = file.readLines()
        assertTrue(lines.last().endsWith("line 099"))
        assertTrue(lines.none { it.endsWith("line 000") })
    }

    @Test
    fun `a missing file location is ignored`() {
        CorrectionLog(null).append("nothing happens")
    }
}
