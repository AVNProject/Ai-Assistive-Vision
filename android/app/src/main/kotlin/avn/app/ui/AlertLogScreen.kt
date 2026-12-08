package avn.app.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import avn.app.data.AlertLogCsv
import avn.app.data.AlertLogEntity
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** WS03-06 filter row. [decision] is the stored lowercase engine decision; null shows everything. */
enum class AlertFilter(val title: String, val decision: String?) {
    ALL("All", null),
    SPOKEN("Spoken", "spoken"),
    SUPPRESSED("Suppressed", "suppressed")
}

// High contrast for a projector: white and yellow on black, all above 15:1 except green (about 14:1).
private val BACKGROUND = Color.Black
private val FOREGROUND = Color.White
private val ACCENT = Color(0xFFFFD600)
private val SPOKEN = Color(0xFF69F0AE)
private val BODY = 22.sp
private val TITLE = 28.sp
private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * The Alert log tab: engine decisions, newest first, filtered by All / Spoken / Suppressed, with an
 * Export CSV action. Stateless apart from the filter, so tests drive it with seeded rows.
 */
@Composable
fun AlertLogContent(rows: List<AlertLogEntity>, onExport: () -> Unit, zone: ZoneId = ZoneId.systemDefault()) {
    var filter by rememberSaveable { mutableStateOf(AlertFilter.ALL) }
    val shown = filter.decision?.let { wanted -> rows.filter { it.decision == wanted } } ?: rows

    Column(Modifier.fillMaxSize().background(BACKGROUND).padding(8.dp)) {
        Text("Alert log", color = FOREGROUND, fontSize = TITLE, fontWeight = FontWeight.Bold)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            AlertFilter.entries.forEach { option ->
                val selected = option == filter
                FilterChip(
                    selected = selected,
                    onClick = { filter = option },
                    label = { Text(option.title, fontSize = BODY) },
                    modifier = Modifier.semantics {
                        contentDescription =
                            "Show ${option.title.lowercase()} alerts" + if (selected) ", selected" else ""
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = BACKGROUND,
                        labelColor = FOREGROUND,
                        selectedContainerColor = ACCENT,
                        selectedLabelColor = BACKGROUND
                    ),
                    border = FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = FOREGROUND,
                        selectedBorderColor = ACCENT,
                        borderWidth = 2.dp
                    )
                )
            }
            Button(
                onClick = onExport,
                modifier = Modifier.semantics { contentDescription = "Export the alert log as a CSV file" },
                colors = ButtonDefaults.buttonColors(containerColor = FOREGROUND, contentColor = BACKGROUND)
            ) { Text("Export CSV", fontSize = BODY) }
        }
        val count = "${shown.size} ${if (shown.size == 1) "entry" else "entries"}"
        Text(count, color = FOREGROUND, fontSize = BODY, modifier = Modifier.testTag("alert_count"))
        if (shown.isEmpty()) {
            Text(
                "No decisions yet. Inject an event from the Debug tab, or use Read text or See objects.",
                color = FOREGROUND,
                fontSize = BODY
            )
        }
        LazyColumn(Modifier.testTag("alert_list")) {
            items(shown, key = { it.id }) { AlertRow(it, zone) }
        }
    }
}

@Composable
private fun AlertRow(r: AlertLogEntity, zone: ZoneId) {
    val spoken = r.decision == "spoken"
    // One TalkBack sentence per row; the chips inside are not read separately.
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .border(2.dp, if (spoken) SPOKEN else ACCENT, RoundedCornerShape(8.dp))
            .padding(10.dp)
            .clearAndSetSemantics { contentDescription = alertSummary(r, zone) }
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                r.decision.uppercase(),
                color = if (spoken) SPOKEN else ACCENT,
                fontSize = BODY,
                fontWeight = FontWeight.Bold
            )
            Text(time(r.timestamp, zone), color = FOREGROUND, fontSize = BODY)
            Text(r.level.uppercase(), color = FOREGROUND, fontSize = BODY)
        }
        Text(
            listOfNotNull(r.label.ifEmpty { r.type }, r.side, r.band).joinToString(" · ") +
                (r.risk?.let { " · risk $it" } ?: ""),
            color = FOREGROUND,
            fontSize = TITLE,
            fontWeight = FontWeight.Bold
        )
        r.reason?.let { reason ->
            Text(
                reason.replace('_', ' '),
                color = BACKGROUND,
                fontSize = BODY,
                modifier = Modifier.background(ACCENT, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp)
            )
        }
    }
}

/** e.g. "Suppressed: person, center, near, warning, reason cooldown, 13:05". Labels and enums only. */
fun alertSummary(r: AlertLogEntity, zone: ZoneId = ZoneId.systemDefault()): String {
    val parts = listOfNotNull(
        r.label.ifEmpty { r.type.replace('_', ' ') },
        r.side,
        r.band,
        r.level,
        r.reason?.let { "reason ${it.replace('_', ' ')}" },
        time(r.timestamp, zone)
    )
    return r.decision.replaceFirstChar { it.uppercase() } + ": " + parts.joinToString(", ")
}

private fun time(ms: Long, zone: ZoneId) = TIME.format(Instant.ofEpochMilli(ms).atZone(zone))

/** Writes the CSV to app-specific storage and opens the share sheet. Returns false if that failed. */
suspend fun shareAlertLogCsv(context: Context, rows: List<AlertLogEntity>): Boolean = runCatching {
    val file = withContext(Dispatchers.IO) { AlertLogCsv.write(File(context.filesDir, "exports"), rows) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/csv")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "Share alert log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}.isSuccess
