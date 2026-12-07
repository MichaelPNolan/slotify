// Android actual of the commonMain expect createJsonFileTokenStorage.
// Written fresh for Slotify (no Parachord equivalent — see desktop actual).

package com.slotify.app.spotify

actual fun createJsonFileTokenStorage(directory: String): TokenStorage {
    // TODO(T1.6): persist to SharedPreferences (another workstream wires the
    // real platform storage); until then this is an in-memory fallback, so a
    // reconnect is required per process.
    return InMemoryTokenStorage()
}
