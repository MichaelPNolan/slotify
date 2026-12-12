package com.slotify.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.slotify.app.data.AlbumMeta
import com.slotify.app.state.AppCoordinator

/**
 * Album notes + structured credits (date, personnel, companies).
 * Separate from per-track TrackInfoPanel — album-scoped only.
 */
@Composable
fun AlbumMetaDialog(
    state: AppCoordinator,
    artist: String,
    album: String,
    onDismiss: () -> Unit,
) {
    val revision by state.albumMetaRevision.collectAsState()
    @Suppress("UNUSED_EXPRESSION") revision
    val status by state.albumMetaStatus.collectAsState()
    val meta = state.albumMetaFor(artist, album)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Album notes & credits") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "$album — $artist",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                status?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (meta == null && status == null) {
                    Text(
                        text = "No album meta yet. Fetch pulls release date, liner notes, " +
                            "and personnel from MusicBrainz and Discogs.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                meta?.let { m -> AlbumMetaBody(m) }
                if (meta?.emptyResult == true) {
                    Text(
                        text = "Fetch found nothing for this album.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { state.fetchAlbumMeta(artist, album) }) {
                Text(if (meta == null) "Fetch" else "Refetch")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun AlbumMetaBody(meta: AlbumMeta) {
    if (meta.released.isNotBlank()) {
        Label("Released")
        Text(meta.released, style = MaterialTheme.typography.bodyMedium)
    }
    if (meta.notes.isNotBlank()) {
        Label("Notes")
        Text(
            text = meta.notes,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (meta.companies.isNotEmpty()) {
        Label("Studios & companies")
        meta.companies.forEach { c ->
            Text(
                text = "${c.role.ifBlank { "·" }} — ${c.name}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    if (meta.credits.isNotEmpty()) {
        Label("Credits")
        meta.credits.forEach { c -> CreditLine(c) }
    }
}

@Composable
private fun Label(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
private fun CreditLine(c: com.slotify.app.data.AlbumCredit) {
    Text(
        text = buildString {
            append(c.name)
            append(" — ")
            append(c.role)
            c.instrument?.takeIf { it.isNotBlank() }?.let {
                append(" (")
                append(it)
                append(")")
            }
        },
        style = MaterialTheme.typography.bodySmall,
    )
}
