package com.music.bitchord.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Paste or edit this track's own lyrics.
 *
 * Accepts TTML (word timing and `tts:color` included), enhanced or plain
 * LRC, or untimed text — whatever is pasted is parsed by the same code the
 * providers' answers go through, and stored raw so editing starts from the
 * document as written.
 */
@Composable
fun CustomLyricsDialog(
    initialText: String?,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember(initialText) { mutableStateOf(initialText.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Custom lyrics") },
        text = {
            Column {
                Text("Paste TTML, LRC, or plain lyrics for this track. They are shown instead of any provider's.")
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 420.dp),
                    placeholder = { Text("[00:00.00]…") },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }) { Text("Save") }
        },
        dismissButton = {
            Column {
                if (!initialText.isNullOrBlank()) {
                    TextButton(onClick = onDelete) { Text("Delete") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
