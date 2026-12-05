package com.slotify.app.data

import kotlinx.serialization.json.Json

/**
 * Shared kotlinx JSON config for Slotify stores and portable files.
 * One place to change strictness — stores must not drift apart.
 */
val AppJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
