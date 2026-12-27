package com.bydmate.app.ui.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bydmate.app.ui.components.BydBackButton
import com.bydmate.app.ui.theme.BydTheme

/** Debug-only screen (RU hardcoded). */
@Composable
fun AgentChatScreen(
    onBack: () -> Unit,
    viewModel: AgentChatViewModel = hiltViewModel(),
) {
    val colors = BydTheme.colors
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf(TextFieldValue("")) }
    val listState = rememberLazyListState()

    // Inserts a previous message at the caret (replacing only a selection, if any) so the
    // existing draft stays intact; never sends by itself.
    fun insertAtCursor(text: String) {
        val value = input
        val start = minOf(value.selection.start, value.selection.end).coerceIn(0, value.text.length)
        val end = maxOf(value.selection.start, value.selection.end).coerceIn(start, value.text.length)
        input = TextFieldValue(
            text = value.text.replaceRange(start, end, text),
            selection = TextRange(start + text.length),
        )
    }

    LaunchedEffect(state.lines.size) {
        if (state.lines.isNotEmpty()) listState.animateScrollToItem(state.lines.size - 1)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.navyDark, colors.navyDeep)))
            .imePadding()
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BydBackButton(onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Text(
                "Чат с агентом (debug)",
                color = colors.textPrimary,
                style = MaterialTheme.typography.headlineLarge,
            )
            if (state.busy) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accentGreen)
            }
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(state.lines) { line ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (line.fromUser) Spacer(Modifier.weight(1f))
                    Surface(
                        color = if (line.fromUser) colors.accentGreen.copy(alpha = 0.15f) else colors.cardSurface,
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(
                            line.text,
                            color = colors.textPrimary,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                .widthIn(max = 600.dp),
                        )
                    }
                    if (line.fromUser) {
                        Spacer(Modifier.width(4.dp))
                        IconButton(
                            onClick = { insertAtCursor(line.text) },
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentPaste,
                                contentDescription = "Вставить в поле ввода",
                                tint = colors.accentGreen,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (!line.fromUser) Spacer(Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Вопрос или команда…", color = colors.textMuted) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = colors.textPrimary,
                    unfocusedTextColor = colors.textPrimary,
                    focusedBorderColor = colors.accentGreen,
                    unfocusedBorderColor = colors.cardBorder,
                    cursorColor = colors.accentGreen,
                ),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = { viewModel.send(input.text); input = TextFieldValue("") },
                enabled = !state.busy && input.text.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.accentGreen,
                    contentColor = colors.onAccent,
                ),
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Отправить") }
        }
    }
}
