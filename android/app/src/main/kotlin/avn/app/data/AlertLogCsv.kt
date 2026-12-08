package avn.app.data

import java.io.File

/**
 * WS03-06: the alert log as CSV for field-test analysis. Only these columns are written, all of them
 * labels, enums, numbers and the timestamp (epoch ms); never event ids, utterance ids or any text.
 */
object AlertLogCsv {
    val COLUMNS = listOf("ts", "type", "label", "side", "band", "risk", "level", "decision", "reason")

    fun format(rows: List<AlertLogEntity>): String = buildString {
        appendLine(COLUMNS.joinToString(","))
        rows.forEach { r ->
            val values = listOf(
                r.timestamp.toString(), r.type, r.label, r.side, r.band,
                r.risk?.toString(), r.level, r.decision, r.reason
            )
            appendLine(values.joinToString(",") { cell(it.orEmpty()) })
        }
    }

    /** Writes `alert_log_<now>.csv` under [dir] (app-specific storage) and returns the file. */
    fun write(dir: File, rows: List<AlertLogEntity>, now: Long = System.currentTimeMillis()): File {
        dir.mkdirs()
        return File(dir, "alert_log_$now.csv").apply { writeText(format(rows)) }
    }

    private fun cell(value: String) =
        if (value.any { it == ',' || it == '"' || it == '\n' }) "\"" + value.replace("\"", "\"\"") + "\"" else value
}
