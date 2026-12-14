package com.slotify.app.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.slotify.app.state.AppCoordinator

/**
 * Quit ✕ for the **existing** screen title bar (left of Playlists / Library /
 * Settings). Opens the confirm dialog via [AppCoordinator.openQuitConfirm].
 */
@Composable
fun QuitCloseIcon(
    state: AppCoordinator,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = { state.openQuitConfirm() },
        modifier = modifier,
    ) {
        Icon(
            Icons.Default.Close,
            contentDescription = "Quit",
        )
    }
}
