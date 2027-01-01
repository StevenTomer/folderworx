package org.folderworx.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import org.folderworx.link.CodeQuestion

@Composable
fun CodeDialog(q: CodeQuestion) {
    var waiting by remember(q) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {}, title = { Text("Connect to “${q.name}”?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Check that both devices show this code:")
                Text(q.code, Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace)
                Text(if (waiting) "Waiting for the other device…" else "Each device can then open, change and delete the files of the other. You only do this once.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton({ waiting = true; q.answer.complete(true) }, enabled = !waiting) { Text("The codes match") } },
        dismissButton = { TextButton({ q.answer.complete(false) }, enabled = !waiting) { Text("No") } },
    )
}
