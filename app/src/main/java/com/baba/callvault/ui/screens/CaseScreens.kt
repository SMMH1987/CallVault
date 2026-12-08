/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.cases.Cases
import com.baba.callvault.data.transcripts.LibraryText
import com.baba.callvault.integrations.hub.Hub
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Dates in the Persian (Jalali) calendar, with Persian digits, e.g. «۱۷ آذر ۱۴۰۵، ۱۴:۳۰». */
internal object CaseDates {
    private val locale = android.icu.util.ULocale("fa_IR@calendar=persian")
    fun dayTime(ms: Long): String =
        android.icu.text.DateFormat.getDateTimeInstance(android.icu.text.DateFormat.MEDIUM, android.icu.text.DateFormat.SHORT, locale)
            .format(java.util.Date(ms))
    fun day(ms: Long): String =
        android.icu.text.DateFormat.getDateInstance(android.icu.text.DateFormat.MEDIUM, locale).format(java.util.Date(ms))
    fun monthName(year: Int, month: Int): String {
        val cal = android.icu.util.Calendar.getInstance(locale)
        cal.clear(); cal.set(year, month, 1)
        return android.icu.text.SimpleDateFormat("MMM yy", locale).format(cal.time)
    }
    /** Bands follow Persian months: Azar is one band, not split between Nov and Dec. */
    val jalaliMonth: (Long) -> Triple<Int, Int, Float> = { ms ->
        val cal = android.icu.util.Calendar.getInstance(locale).apply { timeInMillis = ms }
        val max = cal.getActualMaximum(android.icu.util.Calendar.DAY_OF_MONTH)
        Triple(cal.get(android.icu.util.Calendar.YEAR), cal.get(android.icu.util.Calendar.MONTH),
            (cal.get(android.icu.util.Calendar.DAY_OF_MONTH) - 1).toFloat() / (max - 1).coerceAtLeast(1))
    }
}

@Composable
private fun outcomeLabel(c: Cases.Call): String = when {
    c.missed -> stringResource(R.string.case_outcome_missed)
    c.incoming -> stringResource(R.string.case_outcome_in)
    else -> stringResource(R.string.case_outcome_out)
}

@Composable
private fun PendingDot(show: Boolean) {
    Box(Modifier.size(10.dp).background(if (show) LocalCvBrand.current.info else Color.Transparent, CircleShape))
}

// ---------------------------------------------------------------- (1) Cases list

/** One two-line row per contact; blue dot = a follow-up is still owed (see [Cases.Case.pending]). */
@Composable
fun CasesListScreen(
    modifier: Modifier,
    cases: List<Cases.Case>,
    loading: Boolean,
    hubError: Boolean,
    onOpen: (Cases.Case) -> Unit,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = stringResource(R.string.cases_title),
        onBack = onBack,
        actions = { RowHelpButton(stringResource(R.string.cases_title), stringResource(R.string.cases_help)) },
    ) { pad ->
        LazyColumn(contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp)) {
            if (hubError) item {
                Text(stringResource(R.string.cases_hub_offline), color = LocalCvBrand.current.warning,
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
            }
            if (loading && cases.isEmpty()) item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            if (!loading && cases.isEmpty()) item {
                Text(stringResource(R.string.cases_empty), modifier = Modifier.padding(20.dp))
            }
            items(cases, key = { it.key }) { case ->
                Row(
                    Modifier.fillMaxWidth().clickable { onOpen(case) }.padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PendingDot(case.pending)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(case.name ?: case.phone ?: stringResource(R.string.case_unknown_number),
                                style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f))
                            Text(CaseDates.day(case.latest.startedAtMs), style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            case.latest.summary?.takeIf { it.isNotBlank() }
                                ?: (outcomeLabel(case.latest) + " · " + stringResource(R.string.case_calls_count, case.calls.size)),
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider(Modifier.padding(start = 40.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- (2) Case page

/** Whole-case summary on top, then a compact vertical timeline (version ب), newest first. */
@Composable
fun CaseScreen(
    modifier: Modifier,
    case: Cases.Case,
    onOpenCall: (Cases.Call) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var range by remember { mutableStateOf(Cases.Range.MONTH) }
    val shown = remember(case, range) { Cases.within(case.calls, range, System.currentTimeMillis()) }
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = case.name ?: case.phone ?: stringResource(R.string.case_unknown_number),
        subtitle = if (case.name != null) case.phone else null,
        onBack = onBack,
        actions = { RowHelpButton(stringResource(R.string.case_title), stringResource(R.string.case_help)) },
    ) { pad ->
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = pad.calculateTopPadding(),
            bottom = pad.calculateBottomPadding() + 24.dp)) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PendingDot(case.pending); Spacer(Modifier.width(6.dp))
                            Text(stringResource(if (case.pending) R.string.case_pending else R.string.case_clear),
                                style = MaterialTheme.typography.labelLarge)
                        }
                        Text(stringResource(R.string.case_overview, case.calls.size,
                            CaseDates.day(case.calls.last().startedAtMs), CaseDates.day(case.latest.startedAtMs)),
                            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
                        case.calls.firstNotNullOfOrNull { it.summary?.takeIf { s -> s.isNotBlank() } }?.let {
                            Text(stringResource(R.string.case_last_summary, it), style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 6.dp))
                        }
                        if (case.phone != null) Row(Modifier.padding(top = 8.dp)) {
                            Button(onClick = { context.dial(case.phone) }) { Text(stringResource(R.string.case_call_back)) }
                        }
                    }
                }
            }
            item {
                Row(Modifier.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Cases.Range.entries.forEach { r ->
                        FilterChip(selected = r == range, onClick = { range = r }, label = {
                            Text(stringResource(when (r) {
                                Cases.Range.WEEK -> R.string.case_range_week
                                Cases.Range.MONTH -> R.string.case_range_month
                                Cases.Range.ALL -> R.string.case_range_all
                            }))
                        })
                    }
                }
            }
            if (shown.isEmpty()) item { Text(stringResource(R.string.case_range_empty)) }
            items(shown, key = { it.key }) { call -> TimelineRow(call, onClick = { onOpenCall(call) }) }
        }
    }
}

@Composable
private fun TimelineRow(call: Cases.Call, onClick: () -> Unit) {
    val brand = LocalCvBrand.current
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(16.dp)) {
            Box(Modifier.size(10.dp).background(if (call.missed) brand.warning else MaterialTheme.colorScheme.primary, CircleShape))
            Box(Modifier.width(2.dp).height(36.dp).background(MaterialTheme.colorScheme.outlineVariant))
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(CaseDates.dayTime(call.startedAtMs) + " · " + outcomeLabel(call)
                + (call.talkSeconds?.takeIf { it > 0 }?.let { " · " + formatDuration(it) } ?: ""),
                style = MaterialTheme.typography.labelMedium)
            Text(call.summary?.takeIf { it.isNotBlank() } ?: stringResource(R.string.case_no_summary),
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun formatDuration(s: Long) = "%d:%02d".format(s / 60, s % 60)

// ---------------------------------------------------------------- (3) Call page B

private enum class TranscriptMode { PHONE, ONLINE, SIDE }

/**
 * Call page, version B: fixed player, 22 px month-band dot timeline (T2-ب), structured summary with
 * missing fields in the warning colour, ONE primary button «کار پیگیری», the rest behind ⋯, the
 * transcript one tap deeper (phone | online | side by side), previous / next call in the case.
 */
@Composable
fun CallPageScreen(
    modifier: Modifier,
    case: Cases.Case,
    call: Cases.Call,
    playback: RecordingPlaybackController.PlaybackState,
    isThisPlaying: Boolean,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSeek: (Int) -> Unit,
    onOpenCall: (Cases.Call) -> Unit,
    onOpenFullPlayer: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val brand = LocalCvBrand.current
    var detail by remember(call.key) { mutableStateOf<JSONObject?>(null) }
    var loading by remember(call.key) { mutableStateOf(call.hubCallId != null) }
    var transcriptOpen by remember(call.key) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(call.key) {
        val id = call.hubCallId ?: return@LaunchedEffect
        detail = withContext(Dispatchers.IO) { runCatching { Hub.client(context)?.callDetail(id) }.getOrNull() }
        loading = false
    }
    val summary = detail?.optJSONObject("summary")
    val (older, newer) = remember(case, call.key) { Cases.neighbours(case, call.key) }

    if (transcriptOpen) {
        TranscriptLayers(call, detail, onBack = { transcriptOpen = false })
        return
    }

    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = case.name ?: case.phone ?: stringResource(R.string.case_unknown_number),
        subtitle = CaseDates.dayTime(call.startedAtMs) + " · " + outcomeLabel(call),
        onBack = onBack,
        actions = {
            RowHelpButton(stringResource(R.string.call_page_title), stringResource(R.string.call_page_help))
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.call_more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    case.phone?.let { p ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.case_call_back)) }, onClick = { menu = false; context.dial(p) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.call_sms)) }, onClick = {
                            menu = false
                            context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$p")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        })
                    }
                    onOpenFullPlayer?.let { open ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.call_full_player)) }, onClick = { menu = false; open() })
                    }
                }
            }
        },
        bottomBar = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                TextButton(enabled = older != null, onClick = { older?.let(onOpenCall) }) { Text(stringResource(R.string.call_previous)) }
                Spacer(Modifier.weight(1f))
                TextButton(enabled = newer != null, onClick = { newer?.let(onOpenCall) }) { Text(stringResource(R.string.call_next)) }
            }
        },
    ) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding())) {
            // Fixed player: outside the scrolling column, so it never scrolls away.
            if (call.recordingName != null) FixedPlayer(playback, isThisPlaying, onPlay, onPause, onSeek)
            else Text(stringResource(R.string.call_no_audio), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
                BandTimeline(case, call, onOpenCall)
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.call_summary_title), style = MaterialTheme.typography.titleSmall)
                when {
                    loading -> CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp))
                    call.hubCallId == null -> Text(stringResource(R.string.call_not_on_hub), style = MaterialTheme.typography.bodySmall)
                    summary == null -> Text(stringResource(R.string.hub_card_waiting), style = MaterialTheme.typography.bodySmall)
                    else -> {
                        fun value(k: String): String? = when (val v = summary.opt(k)) {
                            is JSONArray -> (0 until v.length()).mapNotNull { i ->
                                val e = v.opt(i); if (e is JSONObject) e.optString("title").ifBlank { null } else e?.toString()
                            }.joinToString("، ").ifBlank { null }
                            null, JSONObject.NULL -> null
                            else -> v.toString().ifBlank { null }
                        }
                        (summary.optString("overview").ifBlank { summary.optString("text") }).takeIf { it.isNotBlank() && it != "null" }?.let {
                            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        Cases.SUMMARY_FIELDS.forEach { k ->
                            val v = value(k)
                            Row(Modifier.padding(vertical = 3.dp)) {
                                Text(fieldLabel(k) + ": ", style = MaterialTheme.typography.labelLarge)
                                Text(v ?: stringResource(R.string.call_field_missing),
                                    color = if (v == null) brand.warning else MaterialTheme.colorScheme.onSurface,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { context.addFollowUp(case, summary?.optString("next_step")?.takeIf { it.isNotBlank() && it != "null" }) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.call_follow_up)) }
                TextButton(onClick = { transcriptOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.call_transcript_open))
                }
            }
        }
    }
}

@Composable
private fun fieldLabel(k: String): String = stringResource(when (k) {
    "result" -> R.string.call_field_result
    "intent" -> R.string.call_field_intent
    "next_step" -> R.string.call_field_next
    "objections" -> R.string.call_field_objections
    else -> R.string.call_field_tasks
})

@Composable
private fun FixedPlayer(
    p: RecordingPlaybackController.PlaybackState,
    mine: Boolean,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSeek: (Int) -> Unit,
) {
    val playing = mine && p.phase == RecordingPlaybackController.Phase.PLAYING
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = if (playing) onPause else onPlay) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                stringResource(if (playing) R.string.call_pause else R.string.call_play))
        }
        Slider(
            value = if (mine && p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else 0f,
            onValueChange = { f -> if (mine && p.durationMs > 0) onSeek((f * p.durationMs).toInt()) },
            enabled = mine && p.durationMs > 0,
            modifier = Modifier.weight(1f),
        )
        Text(if (mine) formatDuration(p.positionMs / 1000L) else "", style = MaterialTheme.typography.labelSmall)
    }
}

/** T2-ب: one 22 px band per Persian month, a dot per call; tap a dot to show its date, tap again to open it. */
@Composable
private fun BandTimeline(case: Cases.Case, current: Cases.Call, onOpenCall: (Cases.Call) -> Unit) {
    val bands = remember(case) { Cases.monthBands(case.calls, CaseDates.jalaliMonth) }
    var shownDate by remember(current.key) { mutableStateOf<Cases.Call?>(null) }
    val brand = LocalCvBrand.current
    Column(Modifier.padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.call_timeline_title), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text(shownDate?.let { CaseDates.dayTime(it.startedAtMs) } ?: stringResource(R.string.call_timeline_hint),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            bands.takeLast(6).forEach { band ->
                Column(Modifier.weight(1f)) {
                    BoxWithConstraints(Modifier.fillMaxWidth().height(22.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(11.dp))) {
                        val w = maxWidth - 12.dp
                        band.dots.forEach { (c, x) ->
                            val isCurrent = c.key == current.key
                            Box(Modifier.offset(x = w * x, y = 5.dp).size(12.dp)
                                .background(if (c.missed) brand.warning else MaterialTheme.colorScheme.primary, CircleShape)
                                .then(if (isCurrent) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape) else Modifier)
                                .clickable { if (shownDate?.key == c.key && !isCurrent) onOpenCall(c) else shownDate = c })
                        }
                    }
                    Text(CaseDates.monthName(band.year, band.month), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** One tap deeper, like Google Recorder: phone text | online text | side by side. */
@Composable
private fun TranscriptLayers(call: Cases.Call, detail: JSONObject?, onBack: () -> Unit) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(TranscriptMode.ONLINE) }
    var phoneText by remember(call.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(call.key) {
        phoneText = call.recordingName?.let { n -> runCatching { LibraryText.transcriptText(context, n, null) }.getOrNull() }
    }
    val online = remember(detail) {
        val turns = detail?.optJSONArray("turns") ?: return@remember null
        (0 until turns.length()).joinToString("\n") { i ->
            val t = turns.getJSONObject(i)
            val who = if (t.optString("side") == "agent" || t.optString("side") == "staff") "👤" else "☎"
            who + " " + t.optString("text_clean").ifBlank { t.optString("text") }
        }.ifBlank { null }
    }
    CvScaffold(title = stringResource(R.string.call_transcript_title), onBack = onBack) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).padding(horizontal = 20.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TranscriptMode.entries.forEach { m ->
                    FilterChip(selected = m == mode, onClick = { mode = m }, label = {
                        Text(stringResource(when (m) {
                            TranscriptMode.PHONE -> R.string.call_transcript_phone
                            TranscriptMode.ONLINE -> R.string.call_transcript_online
                            TranscriptMode.SIDE -> R.string.call_transcript_side
                        }))
                    })
                }
            }
            val none = stringResource(R.string.call_transcript_none)
            if (mode == TranscriptMode.SIDE) {
                Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Text(phoneText ?: none, Modifier.weight(1f).padding(end = 6.dp), style = MaterialTheme.typography.bodySmall)
                    Text(online ?: none, Modifier.weight(1f).padding(start = 6.dp), style = MaterialTheme.typography.bodySmall)
                }
            } else {
                Text((if (mode == TranscriptMode.PHONE) phoneText else online) ?: none,
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp))
            }
        }
    }
}

private fun Context.dial(phone: String) =
    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

/** «کار پیگیری»: a reminder in the phone's own calendar, prefilled with the hub's next step. */
private fun Context.addFollowUp(case: Cases.Case, nextStep: String?) {
    val title = getString(R.string.call_follow_up_event, case.name ?: case.phone ?: "")
    val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
        .putExtra(CalendarContract.Events.TITLE, title)
        .putExtra(CalendarContract.Events.DESCRIPTION, listOfNotNull(nextStep, case.phone).joinToString("\n"))
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, System.currentTimeMillis() + 24L * 3600 * 1000)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { startActivity(i) }
}
