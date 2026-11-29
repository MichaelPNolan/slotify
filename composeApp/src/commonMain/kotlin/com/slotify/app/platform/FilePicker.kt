package com.slotify.app.platform

/**
 * Open a native file picker filtered to accepted audio extensions.
 * Returns the absolute path, or null when the user cancels.
 *
 * Android: SAF (`content://…` URI, resolved/copied to a real path before return).
 * Desktop: absolute filesystem path.
 */
expect fun pickAudioFile(initialDir: String? = null): String?

/**
 * Pick a playlist JSON file via the system picker.
 * Android: SAF (`content://…` URI string). Desktop: absolute filesystem path.
 * Null when cancelled.
 */
expect fun pickPlaylistJsonFile(): String?

/**
 * Pick a playlist backup zip via the system picker.
 * Android: SAF (`content://…` URI string). Desktop: absolute filesystem path.
 * Null when cancelled.
 */
expect fun pickPlaylistZipFile(): String?

/**
 * Pick a directory/folder. Returns an absolute filesystem path, or null on cancel.
 * Android: SAF `OpenDocumentTree` resolved to a real path when possible.
 * Desktop: directory-only file chooser.
 */
expect fun pickDirectory(initialDir: String? = null): String?
