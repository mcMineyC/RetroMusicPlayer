package code.name.monkey.retromusic.repository

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.util.Log
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import code.name.monkey.retromusic.SPOTIFY_OGG_DUMP_DIR
import code.name.monkey.retromusic.db.PlaylistEntity
import code.name.monkey.retromusic.db.toSongEntity
import code.name.monkey.retromusic.model.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Imports RetroPlayer folders (`<spotify id>.ogg` files plus `<playlist name>.m3u`): the chosen
 * saved tracks folder, and any `RetroPlayer` folder in shared storage, Music or Download.
 *
 * Oggs Android hasn't indexed yet are handed to the media scanner, so their tags show up in the
 * library. `.m3u` entries are matched by file name only, in the `.m3u`'s own folder; any path in
 * an entry is ignored.
 *
 * Only playlists this class created are updated, so a user's own playlist with the same name
 * is never overwritten.
 */
class OfflinePlaylistImporter(
    private val context: Context,
    private val songRepository: SongRepository,
    private val roomRepository: RoomRepository,
) {
    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    private val lock = Mutex()

    /** Files already handed to the scanner, so ones it rejects aren't rescanned every time. */
    private val scanned = HashSet<String>()

    suspend fun sync() = withContext(Dispatchers.IO) {
        lock.withLock {
            val owned = ownedPlaylists()
            val seenNames = HashSet<String>()
            for (dir in folders()) {
                try {
                    import(dir, owned, seenNames)
                } catch (e: SecurityException) {
                    Log.w(TAG, "No access to ${dir.path}: ${e.message}")
                }
            }
            saveOwnedPlaylists(owned)
        }
    }

    @Suppress("DEPRECATION")
    private fun folders(): List<File> {
        val chosen = prefs.getString(SPOTIFY_OGG_DUMP_DIR, null)?.ifBlank { null }?.let(::File)
        val shared = listOf(
            Environment.getExternalStorageDirectory(),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        ).map { File(it, FOLDER_NAME) }
        return (listOfNotNull(chosen) + shared).filter { it.isDirectory }.distinctBy { it.path }
    }

    private suspend fun import(dir: File, owned: MutableMap<String, Long>, seenNames: MutableSet<String>) {
        val files = dir.listFiles { f -> f.isFile && !f.name.startsWith(".") }.orEmpty()
        val oggs = files.filter { it.name.endsWith(".ogg", ignoreCase = true) }

        var songs = songsIn(dir)
        val unindexed = oggs.filter {
            it.name.lowercase() !in songs && scanned.add("${it.path}:${it.lastModified()}")
        }
        if (unindexed.isNotEmpty()) {
            scan(unindexed)
            songs = songsIn(dir)
        }

        val m3us = files.filter { it.name.endsWith(".m3u", ignoreCase = true) }
        if (m3us.isEmpty()) return
        val existing = roomRepository.playlistWithSongs().associateBy { it.playlistEntity.playListId }

        for (m3u in m3us) {
            val name = m3u.nameWithoutExtension
            // The same name in two folders: the first folder wins.
            if (!seenNames.add(name)) continue
            try {
                val entries = parse(m3u).mapNotNull { songs[it] }
                if (entries.isEmpty()) continue
                val current = owned[name]?.let { existing[it] }
                if (current == null) {
                    val id = roomRepository.createPlaylist(PlaylistEntity(playlistName = name))
                    roomRepository.insertSongs(entries.map { it.toSongEntity(id) })
                    owned[name] = id
                } else {
                    val currentIds = current.songs.sortedBy { it.songPrimaryKey }.map { it.id }
                    if (currentIds == entries.map { it.id }) continue
                    roomRepository.deletePlaylistSongs(listOf(current.playlistEntity))
                    roomRepository.insertSongs(entries.map { it.toSongEntity(current.playlistEntity.playListId) })
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not import ${m3u.name}: ${e.message}")
            }
        }
    }

    /** Indexed songs directly inside [dir], by lower-case file name. */
    private fun songsIn(dir: File): Map<String, Song> =
        songRepository.songsUnderFolder(dir.path)
            .filter { File(it.data).parent == dir.path }
            .associateBy { File(it.data).name.lowercase() }

    /** Indexes [files] and waits (bounded) for the media scanner to finish. */
    private suspend fun scan(files: List<File>) {
        withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val left = AtomicInteger(files.size)
                MediaScannerConnection.scanFile(
                    context, files.map { it.path }.toTypedArray(), null
                ) { _, _ ->
                    if (left.decrementAndGet() == 0 && continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    /** Lower-case file names of the entries, in order. */
    private fun parse(m3u: File): List<String> =
        m3u.readLines()
            .map { it.removePrefix("\uFEFF").trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { it.replace('\\', '/').substringAfterLast('/').lowercase() }

    /** M3U name → id of the Retro playlist this importer made for it. */
    private fun ownedPlaylists(): MutableMap<String, Long> {
        val json = prefs.getString(PREF_OWNED, null) ?: return mutableMapOf()
        return try {
            val o = JSONObject(json)
            o.keys().asSequence().associateWithTo(mutableMapOf()) { o.getLong(it) }
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun saveOwnedPlaylists(owned: Map<String, Long>) {
        prefs.edit { putString(PREF_OWNED, JSONObject(owned as Map<*, *>).toString()) }
    }

    companion object {
        private const val TAG = "OfflinePlaylistImporter"
        private const val PREF_OWNED = "offline_m3u_playlists"
        private const val FOLDER_NAME = "RetroPlayer"
        private const val SCAN_TIMEOUT_MS = 60_000L
    }
}
