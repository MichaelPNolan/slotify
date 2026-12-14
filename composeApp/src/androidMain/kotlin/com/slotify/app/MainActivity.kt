package com.slotify.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.slotify.app.data.androidAppContext
import com.slotify.app.data.androidBaseDir
import com.slotify.app.platform.OpenDocumentInMusic
import com.slotify.app.platform.SafMusic
import com.slotify.app.platform.audioFilePicker
import com.slotify.app.platform.directoryPicker
import com.slotify.app.platform.hasSharedMusicWriteAccess
import com.slotify.app.platform.jsonFilePicker
import com.slotify.app.platform.launchStorageAccessRequest
import com.slotify.app.platform.resolvePickedAudioToPath
import com.slotify.app.platform.setClipboardContext
import com.slotify.app.platform.storageAccessRequestor
import com.slotify.app.platform.youtubeCookiesPicker
import android.provider.DocumentsContract
import android.os.Environment
import java.io.File
import com.slotify.app.state.AppCoordinator
import com.slotify.app.ui.App
import com.slotify.app.youtube.initYoutubeRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* result surfaced by scanner errors */ }

    /** WRITE_EXTERNAL_STORAGE on API ≤ 28 (legacy File writes). */
    private val writePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                android.util.Log.w(
                    "SlotifyStorage",
                    "WRITE_EXTERNAL_STORAGE denied — music folder File writes will fail",
                )
            }
        }

    private var pendingJsonPick: CompletableDeferred<String?>? = null
    private var pendingAudioPick: CompletableDeferred<String?>? = null
    private var pendingTreePick: CompletableDeferred<Uri?>? = null
    private var pendingCookiesPick: CompletableDeferred<String?>? = null
    private var pendingDirPick: CompletableDeferred<String?>? = null

    private val jsonPicker =
        registerForActivityResult(OpenDocumentInMusic()) { uri: Uri? ->
            pendingJsonPick?.complete(uri?.toString())
            pendingJsonPick = null
        }

    private val audioPicker =
        registerForActivityResult(OpenDocumentInMusic()) { uri: Uri? ->
            pendingAudioPick?.complete(uri?.toString())
            pendingAudioPick = null
        }

    /** Input = EXTRA_INITIAL_URI (Music tree when known). */
    private val treePicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            pendingTreePick?.complete(uri)
            pendingTreePick = null
        }

    /** Export-playlists folder picker — any tree; resolved to a real path. */
    private val exportDirPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            pendingDirPick?.complete(uri?.let { resolveExportTreeToPath(it) })
            pendingDirPick = null
        }

    /** YouTube cookies.txt — any readable document; copied into filesDir/secrets. */
    private val cookiesPicker =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            pendingCookiesPick?.complete(uri?.toString())
            pendingCookiesPick = null
        }

    private var appCoordinator: AppCoordinator? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // JNA (UniFFI) must find libjnidispatch before any SlotifyDb call.
        // Official jna AAR packages jni/<abi>/libjnidispatch.so; keep this path
        // as a fallback when only jniLibs extraction is available.
        runCatching {
            val jni = File(applicationInfo.nativeLibraryDir, "libjnidispatch.so")
            if (jni.isFile) {
                System.setProperty("jnidispatch.path", jni.absolutePath)
            }
        }
        androidBaseDir = filesDir.absolutePath
        androidAppContext = applicationContext
        setClipboardContext(this)

        jsonFilePicker = { awaitPlaylistJsonPick() }
        audioFilePicker = { awaitAudioFilePick() }
        youtubeCookiesPicker = { awaitYoutubeCookiesPick() }
        directoryPicker = { awaitExportDirPick() }
        // YouTube download / promote need File write under the music folder.
        storageAccessRequestor = {
            runOnUiThread {
                if (Build.VERSION.SDK_INT >= 30) {
                    launchStorageAccessRequest(applicationContext)
                } else if (!hasSharedMusicWriteAccess()) {
                    writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }

        // YouTube runtime starts lazily on first Find-on-YouTube (YtDlp.init /
        // Chaquopy is too slow to block cold start — see initYoutubeRuntime).
        requestAudioPermissionIfMissing()
        requestNotificationPermissionIfMissing()
        // One-shot: if music folder isn’t writable yet, open All files access.
        if (!hasSharedMusicWriteAccess()) {
            storageAccessRequestor?.invoke()
        }

        setContent {
            val state = rememberAppCoordinator()
            // Close icon → confirm → graceful drain → finish (not process kill).
            state.onQuitRequest = {
                state.beginGracefulShutdown { finish() }
            }
            App(state = state)
        }
    }

    override fun onDestroy() {
        pendingJsonPick?.complete(null)
        pendingJsonPick = null
        pendingAudioPick?.complete(null)
        pendingAudioPick = null
        pendingTreePick?.complete(null)
        pendingTreePick = null
        pendingCookiesPick?.complete(null)
        pendingCookiesPick = null
        pendingDirPick?.complete(null)
        pendingDirPick = null
        appCoordinator?.release()
        appCoordinator = null
        jsonFilePicker = null
        audioFilePicker = null
        youtubeCookiesPicker = null
        directoryPicker = null
        storageAccessRequestor = null
        androidAppContext = null
        super.onDestroy()
    }

    private fun rememberAppCoordinator(): AppCoordinator {
        return appCoordinator ?: run {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            AppCoordinator(scope = scope).also { appCoordinator = it }
        }
    }

    /** Opens inside the Music tree when a grant already exists. */
    private fun awaitPlaylistJsonPick(): String? {
        val deferred = CompletableDeferred<String?>()
        runOnUiThread {
            pendingJsonPick = deferred
            jsonPicker.launch(arrayOf("application/json", "text/plain", "text/*", "*/*"))
        }
        return runBlocking {
            withContext(Dispatchers.Default) { deferred.await() }
        }
    }

    /**
     * 1. Ensure persisted Music tree (one-time folder grant).
     * 2. Open document picker with EXTRA_INITIAL_URI = that tree.
     * 3. Persist read access; resolve to a path or keep `content://`.
     */
    private fun awaitAudioFilePick(): String? {
        ensureMusicTreeAccess() ?: return null

        val deferred = CompletableDeferred<String?>()
        runOnUiThread {
            pendingAudioPick = deferred
            audioPicker.launch(arrayOf("audio/*", "*/*"))
        }
        val uriString = runBlocking {
            withContext(Dispatchers.Default) { deferred.await() }
        } ?: return null

        val uri = runCatching { Uri.parse(uriString) }.getOrNull()
        if (uri != null) SafMusic.takeReadPermission(uri)

        return runBlocking {
            withContext(Dispatchers.IO) {
                runCatching { resolvePickedAudioToPath(uriString) }.getOrNull()
            }
        }
    }

    /** Returns tree URI with persisted read, or null if the user cancels. */
    private fun ensureMusicTreeAccess(): Uri? {
        SafMusic.savedTree()?.let { return it }

        val deferred = CompletableDeferred<Uri?>()
        runOnUiThread {
            pendingTreePick = deferred
            treePicker.launch(SafMusic.musicTreeHint())
        }
        val tree = runBlocking {
            withContext(Dispatchers.Default) { deferred.await() }
        } ?: return null
        SafMusic.saveTree(tree)
        return tree
    }

    /** SAF pick for Netscape cookies.txt (`content://` or null). Copy is separate. */
    private fun awaitYoutubeCookiesPick(): String? {
        val deferred = CompletableDeferred<String?>()
        runOnUiThread {
            pendingCookiesPick = deferred
            cookiesPicker.launch(arrayOf("text/plain", "text/*", "*/*"))
        }
        return runBlocking {
            withContext(Dispatchers.Default) { deferred.await() }
        }
    }

    /** Folder picker for Export playlists → absolute path or null. */
    private fun awaitExportDirPick(): String? {
        val deferred = CompletableDeferred<String?>()
        runOnUiThread {
            pendingDirPick = deferred
            exportDirPicker.launch(null)
        }
        return runBlocking {
            withContext(Dispatchers.Default) { deferred.await() }
        }
    }

    /**
     * Persist read+write on the picked tree and resolve `primary:…` document
     * IDs to a real path so `java.io.File` export works. Null if unresolvable.
     */
    private fun resolveExportTreeToPath(uri: Uri): String? {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            if (docId.startsWith("primary:")) {
                val rel = docId.removePrefix("primary:")
                val base = Environment.getExternalStorageDirectory().absolutePath
                val path = if (rel.isEmpty()) base else File(base, rel).absolutePath
                if (File(path).isDirectory) path else null
            } else {
                val colon = docId.indexOf(':')
                if (colon > 0) {
                    val volume = docId.substring(0, colon)
                    val rel = docId.substring(colon + 1)
                    val path = if (rel.isEmpty()) {
                        "/storage/$volume"
                    } else {
                        File("/storage/$volume", rel).absolutePath
                    }
                    if (File(path).isDirectory) path else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun requestAudioPermissionIfMissing() {
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            permissionLauncher.launch(permission)
        }
        // Visualizer metering for the loudness limiter bar (playback session).
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Media notification (lock-screen controls) needs this grant on API 33+. */
    private fun requestNotificationPermissionIfMissing() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
