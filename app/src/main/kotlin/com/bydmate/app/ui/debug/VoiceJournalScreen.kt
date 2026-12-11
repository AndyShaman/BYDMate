@file:Suppress("MatchingDeclarationName")

package com.bydmate.app.ui.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.R
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.theme.BydTheme
import com.bydmate.app.voice.VoiceJournal
import com.bydmate.app.voice.VoiceJournalEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

@HiltViewModel
class VoiceJournalViewModel @Inject constructor(
    private val journal: VoiceJournal,
) : ViewModel() {
    val entries: StateFlow<List<VoiceJournalEntry>> = journal.entries
    fun clear() = journal.clear()
}

/** Debug-only screen (RU hardcoded, like AgentChatScreen): the last MAX voice sessions from
 *  VoiceJournal (kept across restarts) — what ASR heard, how it routed, the command or the
 *  refusal code, and the outcome. */
@Composable
fun VoiceJournalScreen(
    onBack: () -> Unit,
    viewModel: VoiceJournalViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val entries by viewModel.entries.collectAsStateWithLifecycle()
    // The journal now spans restarts, so the date matters too.
    val timeFormat = remember { SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BydBackButton(onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Text(
                text = "Журнал голоса",
                color = colors.textPrimary,
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = { viewModel.clear() },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("Очистить", color = colors.textSecondary)
            }
        }
        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = colors.divider)
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(entries) { entry ->
                VoiceJournalRow(entry, timeFormat)
            }
        }
    }
}

@Composable
private fun VoiceJournalRow(entry: VoiceJournalEntry, timeFormat: SimpleDateFormat) {
    val colors = BydTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(timeFormat.format(Date(entry.timestampMs)), fontSize = 12.sp, color = colors.textMuted)
        Text(
            text = stringResource(
                when (entry.route) {
                    VoiceJournalEntry.Route.NLU -> R.string.voice_journal_route_nlu
                    VoiceJournalEntry.Route.AUTOMATION -> R.string.voice_journal_route_automation
                    VoiceJournalEntry.Route.AGENT -> R.string.voice_journal_route_agent
                    VoiceJournalEntry.Route.REFUSED -> R.string.voice_journal_route_refused
                }
            ),
            color = colors.textPrimary,
            fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(entry.transcript, color = colors.textPrimary, fontSize = 14.sp)
            // Raw codes on purpose: the same strings the dump carries, so a screenshot and a
            // dump read alike.
            val codes = listOfNotNull(entry.command, entry.refusal).joinToString(" · ")
            if (codes.isNotEmpty()) Text(codes, fontSize = 12.sp, color = colors.textMuted)
            entry.reason?.let { Text(it, fontSize = 12.sp, color = colors.socRed) }
            val asr = entry.asrMs
            val dispatch = entry.dispatchMs
            if (asr != null && dispatch != null) {
                Text(stringResource(R.string.voice_journal_timing, asr, dispatch), fontSize = 12.sp, color = colors.textMuted)
            }
        }
        Text(
            text = if (entry.outcome == VoiceJournalEntry.Outcome.OK) "✓" else "✗",
            color = if (entry.outcome == VoiceJournalEntry.Outcome.OK) colors.accentGreen else colors.socRed,
            fontSize = 16.sp, fontWeight = FontWeight.Bold,
        )
    }
}
