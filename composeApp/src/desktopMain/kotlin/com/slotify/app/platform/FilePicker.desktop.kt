package com.slotify.app.platform

import com.slotify.app.library.AUDIO_EXTENSIONS
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Desktop native picker (AWT FileDialog). Blocks the calling thread until
 * the user chooses a file or cancels. Filename filter matches Slotify's
 * audio extension whitelist.
 */
actual fun pickAudioFile(initialDir: String?): String? {
    var chosen: String? = null
    val runnable = Runnable {
        val dialog = FileDialog(null as Frame?, "Link audio file", FileDialog.LOAD)
        dialog.isMultipleMode = false
        initialDir?.takeIf { File(it).isDirectory }?.let { dialog.directory = it }
        dialog.setFilenameFilter { _, name ->
            name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS
        }
        dialog.isVisible = true
        val file = dialog.file ?: return@Runnable
        val dir = dialog.directory ?: return@Runnable
        chosen = File(dir, file).absolutePath
    }
    if (SwingUtilities.isEventDispatchThread()) {
        runnable.run()
    } else {
        SwingUtilities.invokeAndWait(runnable)
    }
    return chosen
}

actual fun pickPlaylistJsonFile(): String? {
    var chosen: String? = null
    val runnable = Runnable {
        val dialog = FileDialog(null as Frame?, "Import playlist JSON", FileDialog.LOAD)
        dialog.isMultipleMode = false
        dialog.setFilenameFilter { _, name ->
            name.endsWith(".json", ignoreCase = true)
        }
        dialog.isVisible = true
        val file = dialog.file ?: return@Runnable
        val dir = dialog.directory ?: return@Runnable
        chosen = File(dir, file).absolutePath
    }
    if (SwingUtilities.isEventDispatchThread()) {
        runnable.run()
    } else {
        SwingUtilities.invokeAndWait(runnable)
    }
    return chosen
}

actual fun pickPlaylistZipFile(): String? {
    var chosen: String? = null
    val runnable = Runnable {
        val dialog = FileDialog(null as Frame?, "Import playlist backup zip", FileDialog.LOAD)
        dialog.isMultipleMode = false
        dialog.setFilenameFilter { _, name ->
            name.endsWith(".zip", ignoreCase = true)
        }
        dialog.isVisible = true
        val file = dialog.file ?: return@Runnable
        val dir = dialog.directory ?: return@Runnable
        chosen = File(dir, file).absolutePath
    }
    if (SwingUtilities.isEventDispatchThread()) {
        runnable.run()
    } else {
        SwingUtilities.invokeAndWait(runnable)
    }
    return chosen
}

/** Directory-only chooser for Export playlists destination. */
actual fun pickDirectory(initialDir: String?): String? {
    var chosen: String? = null
    val runnable = Runnable {
        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        chooser.dialogTitle = "Choose export folder"
        chooser.isAcceptAllFileFilterUsed = false
        initialDir?.takeIf { File(it).isDirectory }?.let { chooser.currentDirectory = File(it) }
        val result = chooser.showOpenDialog(null)
        if (result == JFileChooser.APPROVE_OPTION) {
            chosen = chooser.selectedFile?.absolutePath
        }
    }
    if (SwingUtilities.isEventDispatchThread()) {
        runnable.run()
    } else {
        SwingUtilities.invokeAndWait(runnable)
    }
    return chosen
}
