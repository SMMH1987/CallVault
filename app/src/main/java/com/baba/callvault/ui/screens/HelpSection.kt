package com.baba.callvault.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.baba.callvault.R

/**
 * «راهنما و مشکلات رایج»: every topic's help in one place, one row per problem that opens on tap.
 * Each topic's text is the SAME string the «؟» of its own section shows (one source, so the two can
 * never disagree). In that string a problem is a block separated by a blank line; its first line is
 * the title. New topics: add a pair (title, help string) to [topics].
 */
@Composable
internal fun HelpSection(expanded: Boolean, onToggle: () -> Unit) {
    val topics = listOf(R.string.secl_title to R.string.secl_help)
    SettingsSection(title = stringResource(R.string.help_title), expanded = expanded, onToggle = onToggle) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            topics.forEach { (title, body) ->
                Text(stringResource(title), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                // The first block is the heading of the «؟» dialog («مشکلات رایج و راه‌حل»); rows start after it.
                stringResource(body).split("\n\n").drop(1).forEach { block -> Problem(block) }
            }
        }
    }
}

@Composable
private fun Problem(block: String) {
    var open by remember { mutableStateOf(false) }
    val title = block.substringBefore('\n')
    val text = block.substringAfter('\n', "")
    Column(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 8.dp)) {
        Text((if (open) "▾ " else "▸ ") + title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        AnimatedVisibility(open) {
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp))
        }
    }
    HorizontalDivider()
}
