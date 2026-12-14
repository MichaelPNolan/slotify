package com.slotify.app.metadata

import java.io.File

/** Android-only pass for now — desktop leaves browse_art untouched. */
actual fun compressBrowseArtImage(file: File, maxBytes: Long): Boolean = false
