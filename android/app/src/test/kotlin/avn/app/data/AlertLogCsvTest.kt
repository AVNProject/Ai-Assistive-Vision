package avn.app.data

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** WS03-06: the export has exactly the agreed columns and nothing else (no ids, no text). */
class AlertLogCsvTest {
    private val row = AlertLogEntity(
        id = 7,
        timestamp = 1_765_000_000_000,
        eventId = "evt_secret_id",
        source = "camera",
        type = "person_close",
        label = "person",
        level = "warning",
        decision = "suppressed",
        reason = "cooldown",
        side = "center",
        band = "near",
        risk = 55,
        utteranceId = "utt_secret_id"
    )

    @Test
    fun headerIsExactlyTheAgreedColumns() {
        val lines = AlertLogCsv.format(listOf(row)).lines()
        assertEquals("ts,type,label,side,band,risk,level,decision,reason", lines[0])
        assertEquals("1765000000000,person_close,person,center,near,55,warning,suppressed,cooldown", lines[1])
    }

    @Test
    fun everyRowHasTheSameNineColumnsAndNoIdsOrSource() {
        val spokenNoSide = row.copy(id = 8, decision = "spoken", reason = null, side = null, band = null, risk = null)
        val csv = AlertLogCsv.format(listOf(row, spokenNoSide))
        csv.lines().filter { it.isNotEmpty() }.forEach { assertEquals(9, it.split(",").size) }
        assertFalse(csv.contains("evt_secret_id"))
        assertFalse(csv.contains("utt_secret_id"))
        assertFalse(csv.contains("camera"))
    }

    @Test
    fun writeGoesToTheGivenAppSpecificFolder() {
        val dir = Files.createTempDirectory("exports").toFile()
        val file = AlertLogCsv.write(dir, listOf(row), now = 42)
        assertEquals("alert_log_42.csv", file.name)
        assertEquals(dir, file.parentFile)
        assertEquals(AlertLogCsv.format(listOf(row)), file.readText())
    }
}
