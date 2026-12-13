package com.slotify.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * One-shot offer: convert JSON/shard stores to the SQLite database.
 * Shown only when JSON exists and the user has neither converted nor
 * chosen “Not now” — never auto-migrates on every launch.
 */
@Composable
fun JsonToSqlConvertDialog(
    running: Boolean,
    onConvert: () -> Unit,
    onNotNow: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!running) onNotNow() },
        title = { Text("Convert to database?") },
        text = {
            if (running) {
                Text("Converting JSON/shards to SQL… this can take a moment.")
            } else {
                Text(
                    "You still have JSON/shard data from an older version. " +
                        "Convert it to the new database now?\n\n" +
                        "Your JSON files are backed up beside the database — " +
                        "nothing is deleted. You can also do this later from Settings.",
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConvert,
                enabled = !running,
            ) {
                if (running) {
                    CircularProgressIndicator(modifier = Modifier)
                } else {
                    Text("Convert now")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onNotNow,
                enabled = !running,
            ) {
                Text("Not now")
            }
        },
    )
}
