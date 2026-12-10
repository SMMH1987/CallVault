/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Settings
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.filled.Call
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import com.baba.callvault.ui.common.CvCard
import com.baba.callvault.ui.common.CvScaffold
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.RecordingPlaybackController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/*
 * Look follows the "calm" version of the approved mockup (artifact F2phcCxrBbznchw3ADoASu#calm, 8 Dec
 * 2026): plain rows of at most two lines, ONE coloured button per page, a blue dot only where work is
 * owed, yellow only for what is missing. Colours are the mockup's: blue #4D7CFF, light blue #9FB6FF,
 * yellow #F2CD5C.
 */
private val Blue = Color(0xFF4D7CFF)
private val LightBlue = Color(0xFF9FB6FF)
private val Warn = Color(0xFFF2CD5C)

/** Dates in the Persian (Jalali) calendar with Persian digits. */
internal object CaseDates {
    private val locale = android.icu.util.ULocale("fa_IR@calendar=persian")
    private fun fmt(pattern: String, ms: Long) = android.icu.text.SimpleDateFormat(pattern, locale).format(java.util.Date(ms))
    fun time(ms: Long): String = fmt("HH:mm", ms)
    fun day(ms: Long): String = fmt("d MMMM", ms)
    fun weekdayDay(ms: Long): String = fmt("EEEE d MMMM", ms)
    fun dayTime(ms: Long): String = fmt("d MMMM، HH:mm", ms)
    fun digits(n: Long): String = android.icu.text.NumberFormat.getInstance(locale).apply { isGroupingUsed = false }.format(n)

    /** Whole days between the calendar days of [ms] and [now] (0 = same day). */
    fun daysAgo(ms: Long, now: Long = System.currentTimeMillis()): Int {
        val a = java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        val b = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        return java.time.temporal.ChronoUnit.DAYS.between(a, b).toInt()
    }

    /** Bands follow Persian months: Azar is one band, not split between Nov and Dec. */
    val jalaliMonth: (Long) -> Triple<Int, Int, Float> = { ms ->
        val cal = android.icu.util.Calendar.getInstance(locale).apply { timeInMillis = ms }
        val max = cal.getActualMaximum(android.icu.util.Calendar.DAY_OF_MONTH)
        Triple(cal.get(android.icu.util.Calendar.YEAR), cal.get(android.icu.util.Calendar.MONTH),
            (cal.get(android.icu.util.Calendar.DAY_OF_MONTH) - 1).toFloat() / (max - 1).coerceAtLeast(1))
    }
}

/** امروز / دیروز / «سه‌شنبه ۱۶ آذر», like the iOS call list headers. */
@Composable
private fun dayHeader(ms: Long): String = when (CaseDates.daysAgo(ms)) {
    0 -> stringResource(R.string.case_today)
    1 -> stringResource(R.string.case_yesterday)
    else -> CaseDates.weekdayDay(ms)
}

/** ↙ incoming, ↗ outgoing, ✕ missed: the shape carries the meaning, not only the colour (WCAG 1.4.1). */
private fun arrow(c: Cases.Call) = when { c.missed -> "✕"; c.incoming -> "↙"; else -> "↗" }

private fun duration(s: Long?) = if (s == null || s <= 0) "" else "%d:%02d".format(s / 60, s % 60)

@Composable
private fun Muted(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) =
    Text(text, modifier = modifier, style = MaterialTheme.typography.bodySmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)

/** The mockup's segmented control: a dark track, the chosen part tinted blue. */
@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        options.forEach { (value, label) ->
            val on = value == selected
            Box(Modifier.weight(1f).background(if (on) Blue.copy(alpha = 0.22f) else Color.Transparent, RoundedCornerShape(9.dp))
                .clickable { onSelect(value) }.padding(vertical = 6.dp), contentAlignment = Alignment.Center) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) LightBlue else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** A plain row with a thin divider: the calm version turned cards into rows. */
@Composable
private fun PlainRow(onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, content = content)
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

// ---------------------------------------------------------------- (1) Cases list

/**
 * One card per customer, in the app's own card style (the recording screen's header card, Siax
 * 9 Dec 2026): a navy circle with a phone and the direction badge, the name with a blue dot when a
 * follow-up is owed, when, a one-line status, the call count. Search on top; a small «بایگانی ›»
 * row at the end leads to the old recordings / transcripts / summaries lists.
 */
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
    var query by rememberSaveable { mutableStateOf("") }
    val shown = remember(cases, query) {
        val q = query.trim()
        if (q.isEmpty()) cases else cases.filter { c ->
            (c.name?.contains(q, ignoreCase = true) == true) || (c.phone?.filter { it.isDigit() }?.contains(q.filter { it.isDigit() }.ifEmpty { "\u0000" }) == true)
        }
    }
    val accent = MaterialTheme.colorScheme.primary
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = stringResource(R.string.cases_title),
        // Ways out stay visible at the top: the case list is the first screen, and a row at the
        // bottom of a long list was the only door to the rest of the app (Siax, 10 Dec 2026).
        actions = {
            RowHelpButton(stringResource(R.string.cases_title), stringResource(R.string.cases_help))
            androidx.compose.material3.IconButton(onClick = onBack) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Apps,
                    contentDescription = stringResource(R.string.cases_all_sections))
            }
            androidx.compose.material3.IconButton(onClick = onOpenSettings) {
                androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.cases_settings))
            }
        },
    ) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                BasicTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(accent),
                    modifier = Modifier.fillMaxWidth(),
                    decorationBox = { inner ->
                        Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(24.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(24.dp))
                            .padding(horizontal = 18.dp, vertical = 14.dp)) {
                            if (query.isEmpty()) Muted("⌕ " + stringResource(R.string.cases_search_hint))
                            inner()
                        }
                    },
                )
            }
            if (hubError) item { Muted(stringResource(R.string.cases_hub_offline), Modifier.padding(4.dp), color = Warn) }
            if (loading && cases.isEmpty()) item {
                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            if (!loading && shown.isEmpty()) item { Muted(stringResource(R.string.cases_empty), Modifier.padding(12.dp)) }
            items(shown, key = { it.key }) { case ->
                val l = case.latest
                CvCard(onClick = { onOpen(case) }, contentPadding = PaddingValues(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(52.dp)) {
                            Box(Modifier.fillMaxSize().background(accent.copy(alpha = 0.15f), CircleShape), contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Call, null, tint = accent, modifier = Modifier.size(24.dp))
                            }
                            Box(Modifier.align(Alignment.BottomStart).size(20.dp).background(MaterialTheme.colorScheme.background, CircleShape)
                                .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape), contentAlignment = Alignment.Center) {
                                Text(arrow(l), style = MaterialTheme.typography.labelSmall, color = if (l.missed) Warn else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (case.pending) { Box(Modifier.size(9.dp).background(accent, CircleShape)); Spacer(Modifier.width(6.dp)) }
                                Text(case.name ?: case.phone ?: stringResource(R.string.case_unknown_number),
                                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Muted(dayHeader(l.startedAtMs) + "، " + CaseDates.time(l.startedAtMs))
                            val status = if (l.missed) stringResource(R.string.case_outcome_missed) else l.summary?.takeIf { it.isNotBlank() }
                            if (status != null) Muted(status, color = if (l.missed) Warn else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(14.dp)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                            Text(CaseDates.digits(case.calls.size.toLong()), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
            item {
                CvCard(onClick = onBack, contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Muted("▤ " + stringResource(R.string.cases_archive_row), Modifier.weight(1f)); Muted("›")
                    }
                }
            }
        }
    }
}

/**
 * Locked variant «پ» (Siax, 9 Dec 2026): at the bottom of the recording screen, only ‹ › round
 * buttons with "2 of 4 · date" and the call's topic between them, and under it how many calls fall
 * in the last 24 hours, the last week and all time. Same card style as the rest of that screen.
 */
@Composable
fun CaseCallsBar(calls: List<Cases.Call>, index: Int, onOpen: (Cases.Call) -> Unit) {
    if (calls.size < 2 || index < 0) return
    val now = System.currentTimeMillis()
    val older = calls.getOrNull(index + 1)
    val newer = calls.getOrNull(index - 1)
    val cur = calls[index]
    val accent = MaterialTheme.colorScheme.primary
    CvCard(contentPadding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoundNav("›", newer != null, accent) { newer?.let(onOpen) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.case_nav_position, CaseDates.digits(calls.size - index.toLong()), CaseDates.digits(calls.size.toLong()))
                    + " · " + dayHeader(cur.startedAtMs) + " " + CaseDates.time(cur.startedAtMs),
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                (older ?: newer)?.let { other ->
                    Muted(stringResource(if (other === older) R.string.case_nav_previous else R.string.case_nav_next,
                        dayHeader(other.startedAtMs) + " " + CaseDates.time(other.startedAtMs)) +
                        (other.summary?.takeIf { it.isNotBlank() }?.let { " · «$it»" } ?: ""))
                }
            }
            RoundNav("‹", older != null, accent) { older?.let(onOpen) }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)) {
            listOf(Cases.Range.DAY to R.string.case_count_day, Cases.Range.WEEK to R.string.case_count_week, Cases.Range.ALL to R.string.case_count_all)
                .forEach { (r, label) ->
                    Box(Modifier.background(accent.copy(alpha = 0.15f), RoundedCornerShape(14.dp)).padding(horizontal = 10.dp, vertical = 4.dp)) {
                        Text(stringResource(label, CaseDates.digits(Cases.within(calls, r, now).size.toLong())),
                            style = MaterialTheme.typography.labelMedium, color = accent)
                    }
                }
        }
    }
}

@Composable
private fun RoundNav(label: String, enabled: Boolean, accent: Color, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).background(if (enabled) accent.copy(alpha = 0.15f) else MaterialTheme.colorScheme.surfaceVariant, CircleShape)
        .clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Text(label, style = MaterialTheme.typography.titleLarge, color = if (enabled) accent else MaterialTheme.colorScheme.outline)
    }
}

// ---------------------------------------------------------------- (2) Case page

/** Case summary line + one round call button; week | month | all; day-grouped rows, newest first (ب). */
@Composable
fun CaseScreen(
    modifier: Modifier,
    case: Cases.Case,
    onOpenCall: (Cases.Call) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var range by rememberSaveable { mutableStateOf(Cases.Range.MONTH) }
    val shown = remember(case, range) { Cases.within(case.calls, range, System.currentTimeMillis()) }
    val caseSummary = case.calls.firstNotNullOfOrNull { it.summary?.takeIf { s -> s.isNotBlank() } }
    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = case.name ?: case.phone ?: stringResource(R.string.case_unknown_number),
        onBack = onBack,
        actions = { RowHelpButton(stringResource(R.string.case_title), stringResource(R.string.case_help)) },
    ) { pad ->
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(),
            bottom = pad.calculateBottomPadding() + 24.dp)) {
            item {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("✦ " + (caseSummary ?: stringResource(R.string.case_overview_short, CaseDates.digits(case.calls.size.toLong()))),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (case.phone != null) {
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.size(44.dp).background(Blue, CircleShape).clickable { context.dial(case.phone) },
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Call, stringResource(R.string.case_call_back), tint = Color.White)
                        }
                    }
                }
                Segmented(listOf(Cases.Range.WEEK to stringResource(R.string.case_range_week),
                    Cases.Range.MONTH to stringResource(R.string.case_range_month),
                    Cases.Range.ALL to stringResource(R.string.case_range_all)), range, { range = it })
            }
            if (shown.isEmpty()) item { Muted(stringResource(R.string.case_range_empty), Modifier.padding(12.dp)) }
            var lastDay: Int? = null
            shown.forEachIndexed { i, call ->
                val ago = CaseDates.daysAgo(call.startedAtMs)
                if (ago != lastDay) {
                    val gap = if (lastDay == null) 0 else ago - lastDay!! - 1
                    item(key = "h" + call.key) {
                        Column {
                            if (gap > 0) Muted("─ " + stringResource(R.string.case_gap_days, CaseDates.digits(gap.toLong())) + " ─",
                                Modifier.fillMaxWidth().padding(top = 6.dp), )
                            Text(dayHeader(call.startedAtMs), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
                        }
                    }
                    lastDay = ago
                }
                item(key = call.key) {
                    PlainRow(onClick = { onOpenCall(call) }) {
                        Column(Modifier.weight(1f)) {
                            Text(arrow(call) + " " + CaseDates.time(call.startedAtMs), style = MaterialTheme.typography.bodyMedium,
                                color = if (call.missed) Warn else MaterialTheme.colorScheme.onSurface)
                            val line = call.summary?.takeIf { it.isNotBlank() }
                                ?: if (call.missed) stringResource(R.string.case_outcome_missed) else null
                            if (line != null) Muted(line)
                        }
                        Muted(duration(call.talkSeconds), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- (3) Call page B

private enum class TranscriptMode { PHONE, ONLINE, SIDE }

/**
 * Call page B, calm version: sticky player (▶ + wave + time), a 22 dp line of the case's calls with no
 * labels (tap = date), one summary card with the single coloured button «کار پیگیری», then
 * «متن کامل ›» and «یادداشت ›». Everything else is behind ⋯.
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
    var detail by remember(call.key) { mutableStateOf<JSONObject?>(null) }
    var loading by remember(call.key) { mutableStateOf(call.hubCallId != null) }
    var transcript by remember(call.key) { mutableStateOf<TranscriptMode?>(null) }
    var menu by remember { mutableStateOf(false) }
    LaunchedEffect(call.key) {
        val id = call.hubCallId ?: return@LaunchedEffect
        detail = withContext(Dispatchers.IO) { runCatching { Hub.client(context)?.callDetail(id) }.getOrNull() }
        loading = false
    }
    val summary = detail?.optJSONObject("summary")
    val (older, newer) = remember(case, call.key) { Cases.neighbours(case, call.key) }

    transcript?.let { start ->
        BackHandler { transcript = null }
        TranscriptLayers(call, detail, start, onBack = { transcript = null })
        return
    }

    CvScaffold(
        modifier = modifier.fillMaxSize(),
        title = dayHeader(call.startedAtMs) + " " + CaseDates.time(call.startedAtMs) + " " + arrow(call),
        subtitle = case.name ?: case.phone,
        onBack = onBack,
        actions = {
            RowHelpButton(stringResource(R.string.call_page_title), stringResource(R.string.call_page_help))
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.call_more)) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.call_transcript_online)) }, onClick = { menu = false; transcript = TranscriptMode.ONLINE })
                    DropdownMenuItem(text = { Text(stringResource(R.string.call_transcript_side)) }, onClick = { menu = false; transcript = TranscriptMode.SIDE })
                    case.phone?.let { p ->
                        DropdownMenuItem(text = { Text(stringResource(R.string.case_call_back)) }, onClick = { menu = false; context.dial(p) })
                        DropdownMenuItem(text = { Text(stringResource(R.string.call_sms)) }, onClick = {
                            menu = false
                            context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$p")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        })
                    }
                    if (older != null) DropdownMenuItem(text = { Text(stringResource(R.string.call_previous)) }, onClick = { menu = false; onOpenCall(older) })
                    if (newer != null) DropdownMenuItem(text = { Text(stringResource(R.string.call_next)) }, onClick = { menu = false; onOpenCall(newer) })
                }
            }
        },
    ) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding())) {
            // Sticky: outside the scrolling column, so it never scrolls away.
            if (call.recordingName != null) WavePlayer(playback, isThisPlaying, call.talkSeconds, onPlay, onPause, onSeek)
            else Muted(stringResource(R.string.call_no_audio), Modifier.padding(horizontal = 20.dp, vertical = 8.dp))

            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                CallLine(case, call, onOpenCall)
                Column(Modifier.fillMaxWidth().padding(top = 6.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(16.dp)).padding(12.dp)) {
                    Text("✦ " + stringResource(R.string.call_summary_title), style = MaterialTheme.typography.titleSmall)
                    when {
                        loading -> CircularProgressIndicator(Modifier.padding(10.dp).size(22.dp), color = Blue)
                        call.hubCallId == null -> Muted(stringResource(R.string.call_not_on_hub), Modifier.padding(vertical = 6.dp))
                        summary == null -> Muted(stringResource(R.string.hub_card_waiting), Modifier.padding(vertical = 6.dp))
                        else -> SummaryBullets(summary)
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { context.addFollowUp(case, summary?.optString("next_step")?.takeIf { it.isNotBlank() && it != "null" }) },
                        colors = ButtonDefaults.buttonColors(containerColor = Blue, contentColor = Color.White),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("＋ " + stringResource(R.string.call_follow_up)) }
                }
                PlainRow(onClick = { transcript = TranscriptMode.PHONE }) {
                    Text(stringResource(R.string.call_transcript_open), Modifier.weight(1f)); Muted("›")
                }
                if (onOpenFullPlayer != null) PlainRow(onClick = onOpenFullPlayer) {
                    Text(stringResource(R.string.call_note), Modifier.weight(1f)); Muted("›")
                }
            }
        }
    }
}

/** Values as bullets; every field the conversation did not give goes on one yellow «ناقص: …» line. */
@Composable
private fun SummaryBullets(summary: JSONObject) {
    fun value(k: String): String? = when (val v = summary.opt(k)) {
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            val e = v.opt(i); if (e is JSONObject) e.optString("title").ifBlank { null } else e?.toString()
        }.joinToString("، ").ifBlank { null }
        null, JSONObject.NULL -> null
        else -> v.toString().takeIf { it.isNotBlank() && it != "null" }
    }
    val bullets = mutableListOf<String>()
    (summary.optString("overview").ifBlank { summary.optString("text") }).takeIf { it.isNotBlank() && it != "null" }?.let { bullets += it }
    val missing = mutableListOf<String>()
    Cases.SUMMARY_FIELDS.forEach { k ->
        val v = value(k)
        if (v == null) missing += fieldLabel(k) else bullets += fieldLabel(k) + ": " + v
    }
    Column(Modifier.padding(top = 6.dp)) {
        bullets.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 1.dp)) }
        if (missing.isNotEmpty()) Text("• " + stringResource(R.string.call_missing_line, missing.joinToString("، ")),
            style = MaterialTheme.typography.bodyMedium, color = Warn)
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

/** ▶ in a blue circle, a bar wave that fills as it plays (tap to seek), and the time. */
@Composable
private fun WavePlayer(
    p: RecordingPlaybackController.PlaybackState,
    mine: Boolean,
    talkSeconds: Long?,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSeek: (Int) -> Unit,
) {
    val playing = mine && p.phase == RecordingPlaybackController.Phase.PLAYING
    val progress = if (mine && p.durationMs > 0) p.positionMs.toFloat() / p.durationMs else 0f
    val dim = MaterialTheme.colorScheme.outlineVariant
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).background(Blue, CircleShape).clickable { if (playing) onPause() else onPlay() },
            contentAlignment = Alignment.Center) {
            Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                stringResource(if (playing) R.string.call_pause else R.string.call_play), tint = Color.White)
        }
        Spacer(Modifier.width(10.dp))
        Canvas(Modifier.weight(1f).height(30.dp).pointerInput(mine, p.durationMs) {
            detectTapGestures { o ->
                if (mine && p.durationMs > 0) {
                    val f = if (rtl) 1f - o.x / size.width else o.x / size.width
                    onSeek((f.coerceIn(0f, 1f) * p.durationMs).toInt())
                }
            }
        }) {
            val step = 5.dp.toPx(); val bar = 2.dp.toPx()
            val n = (size.width / step).toInt()
            for (i in 0 until n) {
                // A fixed pseudo-wave: the same shape every time, so it reads as a texture, not as data.
                val h = size.height * (0.3f + 0.7f * kotlin.math.abs(kotlin.math.sin(i * 0.7f) * kotlin.math.cos(i * 0.23f)))
                val frac = i.toFloat() / n
                val done = if (rtl) frac >= 1f - progress else frac <= progress
                drawRect(if (done) Blue else dim, topLeft = Offset(i * step, (size.height - h) / 2), size = Size(bar, h))
            }
        }
        Spacer(Modifier.width(10.dp))
        Muted(if (mine && p.durationMs > 0) duration(p.positionMs / 1000L).ifEmpty { "0:00" } else duration(talkSeconds))
    }
}

/**
 * T2-ب, calm: one 22 dp strip. Persian months are faint bands behind it, each call a dot (filled =
 * incoming, ring = outgoing, yellow = missed, blue ring = this call). No labels until a dot is
 * tapped; a second tap opens that call.
 */
@Composable
private fun CallLine(case: Cases.Case, current: Cases.Call, onOpenCall: (Cases.Call) -> Unit) {
    val bands = remember(case) { Cases.monthBands(case.calls, CaseDates.jalaliMonth).takeLast(4) }
    var picked by remember(current.key) { mutableStateOf<Cases.Call?>(null) }
    val track = MaterialTheme.colorScheme.outlineVariant
    val bg = MaterialTheme.colorScheme.background
    Column(Modifier.padding(vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth().height(22.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            bands.forEachIndexed { i, band ->
                BoxWithConstraints(Modifier.weight(1f).fillMaxSize()
                    .background(if (i % 2 == 0) Blue.copy(alpha = 0.08f) else Color.Transparent, RoundedCornerShape(8.dp))) {
                    Box(Modifier.align(Alignment.CenterStart).fillMaxWidth().height(2.dp).background(track))
                    val w = maxWidth - 14.dp
                    band.dots.forEach { (c, x) ->
                        val me = c.key == current.key
                        val incomingFill = c.incoming && !c.missed
                        Box(Modifier.offset(x = w * x, y = 4.dp).size(14.dp)
                            .background(when { me -> bg; c.missed -> Warn; incomingFill -> LightBlue; else -> bg }, CircleShape)
                            .border(2.dp, when { me -> Blue; c.missed -> Warn; else -> LightBlue }, CircleShape)
                            .clickable { if (picked?.key == c.key && !me) onOpenCall(c) else picked = c })
                    }
                }
            }
        }
        picked?.let { c ->
            Muted(CaseDates.dayTime(c.startedAtMs) + " " + arrow(c) + "  " + duration(c.talkSeconds) +
                (if (c.key != current.key) "  · " + stringResource(R.string.call_timeline_open) else ""), Modifier.padding(top = 4.dp))
        }
    }
}

/** One tap deeper, like Google Recorder: phone | online | side by side. */
@Composable
private fun TranscriptLayers(call: Cases.Call, detail: JSONObject?, start: TranscriptMode, onBack: () -> Unit) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(start) }
    var phoneText by remember(call.key) { mutableStateOf<String?>(null) }
    LaunchedEffect(call.key) {
        phoneText = call.recordingName?.let { n -> runCatching { LibraryText.transcriptText(context, n, null) }.getOrNull() }
    }
    val customerLabel = stringResource(R.string.call_side_customer)
    val staffLabel = stringResource(R.string.call_side_staff)
    val online = remember(detail) {
        val turns = detail?.optJSONArray("turns") ?: return@remember null
        (0 until turns.length()).joinToString("\n") { i ->
            val t = turns.getJSONObject(i)
            val who = if (t.optString("side") == "customer") customerLabel else staffLabel
            "$who: " + t.optString("text_clean").ifBlank { t.optString("text") }
        }.ifBlank { null }
    }
    CvScaffold(title = stringResource(R.string.call_transcript_title), onBack = onBack) { pad ->
        Column(Modifier.padding(top = pad.calculateTopPadding()).padding(horizontal = 16.dp)) {
            Segmented(listOf(TranscriptMode.PHONE to stringResource(R.string.call_transcript_phone),
                TranscriptMode.ONLINE to stringResource(R.string.call_transcript_online),
                TranscriptMode.SIDE to stringResource(R.string.call_transcript_side)), mode, { mode = it })
            val none = stringResource(R.string.call_transcript_none)
            if (mode == TranscriptMode.SIDE) {
                Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp)) {
                    Text(phoneText ?: none, Modifier.weight(1f).padding(end = 6.dp), style = MaterialTheme.typography.bodySmall)
                    Text(online ?: none, Modifier.weight(1f).padding(start = 6.dp), style = MaterialTheme.typography.bodySmall)
                }
            } else {
                Text((if (mode == TranscriptMode.PHONE) phoneText else online) ?: none,
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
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
