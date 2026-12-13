package com.slotify.app.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Startup gate when operational JSON exists but has not been converted to
 * SQLite (hard cutover — SQL-only reads). The user must **Convert now** or
 * **Quit**; there is no “Not now” that would leave an empty database.
 */
@Composable
fun JsonToSqlConvertDialog(
    running: Boolean,
    onConvert: () -> Unit,
    onQuit: () -> Unit,
) {
    AlertDialog(
        // No dismiss path — an explicit Convert or Quit is required.
        onDismissRequest = {},
        title = { Text("Convert to database?") },
        text = {
            if (running) {
                Text("Converting JSON/shards to SQL… this can take a moment.")
            } else {
                Text(
                    "Slotify now stores playlists and library data in a database. " +
                        "Your JSON/shard files from an older version have not been converted yet.\n\n" +
                        "Convert now to continue, or quit and convert later. " +
                        "JSON is archived beside the database — nothing is deleted.",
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
                onClick = onQuit,
                enabled = !running,
            ) {
                Text("Quit")
            }
        },
    )
}
