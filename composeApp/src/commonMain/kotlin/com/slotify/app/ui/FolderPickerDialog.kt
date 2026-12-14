package com.slotify.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.file.Files

/** One directory entry in the in-app folder picker. */
private data class FolderEntry(
    val path: String,
    val name: String,
    val isSymlink: Boolean,
)

/**
 * Material in-app folder chooser (replaces Swing JFileChooser).
 * Lists child directories including soft links; confirm selects [currentPath].
 */
@Composable
fun FolderPickerDialog(
    initialPath: String,
    title: String = "Choose folder",
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var currentPath by remember(initialPath) {
        mutableStateOf(initialPath.trim().ifBlank { defaultPickerPath() })
    }
    var entries by remember(currentPath) { mutableStateOf<List<FolderEntry>>(emptyList()) }
    var loadError by remember(currentPath) { mutableStateOf<String?>(null) }

    LaunchedEffect(currentPath) {
        loadError = null
        entries = runCatching {
            val dir = File(currentPath)
            if (!dir.isDirectory) {
                loadError = "Not a folder: $currentPath"
                return@LaunchedEffect
            }
            dir.listFiles()
                ?.filter { it.isDirectory }
                ?.map { f ->
                    val symlink = runCatching {
                        Files.isSymbolicLink(f.toPath())
                    }.getOrDefault(false)
                    FolderEntry(
                        path = f.absolutePath.replace('\\', '/'),
                        name = f.name,
                        isSymlink = symlink,
                    )
                }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        }.getOrElse { e ->
            loadError = e.message ?: "Cannot list folder"
            emptyList()
        }
    }

    val parentPath = remember(currentPath) {
        val n = currentPath.replace('\\', '/').trimEnd('/')
        when {
            n.isEmpty() || n == "/" -> null
            else -> {
                // "/sdcard" → "/" (not null) so the picker can climb to
                // /storage/<uuid> secondary volumes (SD cards).
                val p = n.substringBeforeLast('/', "")
                if (p.isEmpty()) "/" else p
            }
        }
    }
    val canGoUp = parentPath != null && parentPath != currentPath

    // Android secondary volumes live under /storage/<uuid> — offer shortcuts
    // so the SD card is one tap away from /sdcard (internal).
    val storageVolumes = remember(currentPath) {
        runCatching {
            val storage = File("/storage")
            if (!storage.isDirectory) return@runCatching emptyList()
            storage.listFiles()
                ?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" }
                ?.map { FolderEntry(it.absolutePath, "SD · ${it.name}", false) }
                ?.sortedBy { it.name.lowercase() }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }
    val showVolumeShortcuts = storageVolumes.isNotEmpty() &&
        !currentPath.startsWith("/storage/")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(title, style = MaterialTheme.typography.titleMedium)
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IconButton(
                        onClick = { parentPath?.let { currentPath = it } },
                        enabled = canGoUp,
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Up one level",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = currentPath,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${entries.size} folder(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (showVolumeShortcuts) {
                        TextButton(onClick = { currentPath = "/storage" }) {
                            Text("Volumes", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                loadError?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (entries.isEmpty()) {
                        Text(
                            text = "If this is a music folder, grant Slotify “All files access” " +
                                "in Android Settings, then reopen.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                if (showVolumeShortcuts && storageVolumes.isNotEmpty()) {
                    Text(
                        text = "Storage volumes",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                    storageVolumes.forEach { vol ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { currentPath = vol.path }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = vol.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                if (entries.isEmpty() && loadError == null) {
                    Text(
                        text = "No subfolders",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(280.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(entries, key = { it.path }) { entry ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { currentPath = entry.path }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.Folder,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = entry.name,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (entry.isSymlink) {
                                Icon(
                                    Icons.Default.Link,
                                    contentDescription = "Shortcut",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onPick(currentPath.trim().trimEnd('/'))
                    onDismiss()
                },
            ) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text("Use this folder")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Start folder: platform library root (Android `/storage/…/Music`, desktop
 * `~/Music`). Never `user.home` — on Android that is `/`.
 */
private fun defaultPickerPath(): String = runCatching {
    com.slotify.app.data.defaultLibraryRoots().firstOrNull()?.trim()?.trimEnd('/')
        ?: com.slotify.app.data.defaultSlotifyMusicDir().trimEnd('/')
}.getOrDefault("/")
