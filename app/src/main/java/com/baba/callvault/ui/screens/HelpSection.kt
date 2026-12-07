package com.baba.callvault.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.baba.callvault.R

/**
 * «راهنما و مشکلات رایج»: every topic's help in one place. Each topic's text is the SAME string the
 * «؟» of its own section shows (one source, so the two can never disagree). New topics: add a pair
 * (title, help string) to [topics].
 */
@Composable
internal fun HelpSection(expanded: Boolean, onToggle: () -> Unit) {
    val topics = listOf(R.string.secl_title to R.string.secl_help)
    SettingsSection(title = stringResource(R.string.help_title), expanded = expanded, onToggle = onToggle) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            topics.forEach { (title, body) ->
                Text(stringResource(title), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                Text(stringResource(body), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
