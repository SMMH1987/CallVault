/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.baba.callvault.transcription.TinyAsrEngine
import com.baba.callvault.transcription.TinyAsrModels
import com.baba.callvault.transcription.TinyAsrWorker
import kotlinx.coroutines.launch

/** Names people know; a code not listed shows as the code itself. */
private val LANG_NAMES = mapOf(
    "fa" to "فارسی", "en" to "انگلیسی", "ar" to "عربی", "tr" to "ترکی", "az" to "آذربایجانی",
    "ru" to "روسی", "uk" to "اوکراینی", "de" to "آلمانی", "fr" to "فرانسوی", "zh" to "چینی",
)

private fun langLabel(code: String) = LANG_NAMES[code]?.let { "$it ($code)" } ?: code

/**
 * Settings: on-phone speech models, one model per language (design C, approved by Siax 9 Dec 2026).
 *  - call language: which language calls are in (Persian by default) or automatic;
 *  - one row per language that some model declares, showing its model and last measured speed;
 *  - add a .tzf from the phone's storage (the file declares its languages; nothing is typed);
 *  - test the current choice on the 3 newest calls (nothing stored or sent; numbers appear on the rows).
 */
@Composable
internal fun SpeechModelsSection(expanded: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    var choosingCallLang by remember { mutableStateOf(false) }
    var choosingFor by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val available = remember { TinyAsrEngine.available(context) }
    val models = remember(version) { TinyAsrModels.all(context) }
    val langs = remember(version) { TinyAsrModels.languages(context) }
    val callLang = remember(version) { TinyAsrModels.callLang(context) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val r = TinyAsrModels.import(context, uri)
            busy = false
            version++
            val msg = r.fold(
                { m -> "«${m.name}» اضافه شد؛ زبان‌ها: ${m.langs.joinToString("، ") { langLabel(it) }}" },
                { e -> e.message ?: "افزودن نشد" },
            )
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    SettingsSection(
        title = "مدل‌های گفتار روی گوشی",
        expanded = expanded,
        onToggle = onToggle,
        help = "متن تماس روی خود گوشی و بدون اینترنت ساخته می‌شود، وقتی موتور متن در هاب روی «روی گوشی» یا «اول گوشی» باشد. " +
            "برای هر زبان یک مدل انتخاب کنید. زبان‌های هر مدل را خود فایل مدل اعلام می‌کند. " +
            "«خودکار» یعنی مدل فارسی با همهٔ زبان‌هایش اجرا شود و خود موتور مطمئن‌ترین زبان را برگزیند. " +
            "فقط فایل‌های ‎.tzf‎ (قالب موتور tinyasr) پذیرفته می‌شوند.",
    ) {
        if (!available) {
            NavigationRow(Icons.Filled.RecordVoiceOver, "موتور گفتار روی گوشی", "در این نسخه نیست", showChevron = false)
            return@SettingsSection
        }
        NavigationRow(
            icon = Icons.Filled.Language,
            label = "زبان تماس‌ها",
            value = if (callLang == TinyAsrModels.AUTO) "خودکار" else langLabel(callLang),
            onClick = { choosingCallLang = true },
        )
        langs.forEach { lang ->
            val m = TinyAsrModels.modelFor(context, lang)
            val speed = m?.rtf?.let { " · هر دقیقه ≈${"%.0f".format(it * 60)} ث" } ?: ""
            NavigationRow(
                icon = Icons.Filled.RecordVoiceOver,
                label = langLabel(lang),
                value = (m?.name ?: "بدون مدل") + speed,
                supporting = if (lang == callLang) "زبان تماس‌ها" else null,
                onClick = { choosingFor = lang },
            )
        }
        NavigationRow(
            icon = Icons.Filled.Add,
            label = if (busy) "در حال خواندن فایل…" else "افزودن مدل از فایل",
            value = "${models.size} مدل روی گوشی",
            onClick = if (busy) null else { { picker.launch(arrayOf("*/*")) } },
        )
        NavigationRow(
            icon = Icons.Filled.PlayArrow,
            label = "آزمون روی ۳ تماس اخیر",
            value = "چیزی ذخیره یا ارسال نمی‌شود",
            showChevron = false,
            onClick = {
                scope.launch {
                    val n = TinyAsrWorker.benchLatest(context)
                    Toast.makeText(context, "آزمون $n تماس شروع شد؛ نتیجه چند دقیقهٔ دیگر روی همین فهرست", Toast.LENGTH_LONG).show()
                }
            },
        )
    }

    if (choosingCallLang) {
        PickDialog(
            title = "زبان تماس‌ها",
            options = langs.map { it to langLabel(it) } + (TinyAsrModels.AUTO to "خودکار (خود موتور تشخیص می‌دهد)"),
            selected = callLang,
            onPick = { TinyAsrModels.setCallLang(context, it); choosingCallLang = false; version++ },
            onDismiss = { choosingCallLang = false },
        )
    }
    choosingFor?.let { lang ->
        val current = TinyAsrModels.modelFor(context, lang)
        PickDialog(
            title = "مدل برای ${langLabel(lang)}",
            options = models.filter { lang in it.langs }.map { m ->
                m.id to m.name + (if (m.builtIn) " (همراه اپ)" else "") +
                    " · زبان‌ها: " + m.langs.joinToString("، ") { LANG_NAMES[it] ?: it }
            },
            selected = current?.id,
            onPick = { TinyAsrModels.setModelFor(context, lang, it); choosingFor = null; version++ },
            onDismiss = { choosingFor = null },
            extra = current?.takeUnless { it.builtIn }?.let { m ->
                {
                    TextButton(onClick = { TinyAsrModels.remove(context, m.id); choosingFor = null; version++ }) {
                        Text("حذف «${m.name}» از گوشی")
                    }
                }
            },
        )
    }
}

@Composable
private fun <T> PickDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T?,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
    extra: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onPick(value) }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = value == selected, onClick = { onPick(value) })
                        Text(label)
                    }
                }
                extra?.invoke()
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("بستن") } },
    )
}
