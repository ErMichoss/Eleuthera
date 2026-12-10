package com.tuapp.eleuthera.data.sync

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.tuapp.eleuthera.data.db.DownloadDao
import com.tuapp.eleuthera.data.db.PlaylistDao
import com.tuapp.eleuthera.data.library.MediaLibrary
import com.tuapp.eleuthera.data.playlist.PlaylistRepository
import com.tuapp.eleuthera.domain.model.Track
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * [SyncLibrary] de Android: lee las canciones de MediaStore y guarda las recibidas en
 * Música/Eleuthera con [MediaLibrary.publish], igual que una descarga normal.
 */
@Singleton
class AndroidSyncLibrary @Inject constructor(
    @ApplicationContext private val ctx: Context,
    downloads: DownloadDao,
    playlistDao: PlaylistDao,
    playlists: PlaylistRepository,
    private val library: MediaLibrary,
) : SyncLibrary(downloads, playlistDao, playlists) {

    override suspend fun libraryTracks(): List<Track> = library.observe().first()

    // Las de Música/Eleuthera vienen de MediaStore (id positivo); las de otras carpetas, no.
    override fun isDownload(track: Track): Boolean = track.id > 0

    /** Todos los nombres de Música/Eleuthera en una sola consulta (una por canción era lento). */
    override suspend fun fileNames(tracks: List<Track>): Map<Long, String> = withContext(Dispatchers.IO) {
        val names = HashMap<Long, String>()
        runCatching {
            ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME),
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("${MediaLibrary.BASE_PATH}/%"),
                null,
            )?.use { c -> while (c.moveToNext()) c.getString(1)?.let { names[c.getLong(0)] = it } }
        }
        // Las que no estén ahí (canciones de otras carpetas con vídeo conocido), una a una.
        tracks.associate { it.id to (names[it.id] ?: fileNameOf(it)) }
    }

    override suspend fun open(track: Track): Pair<InputStream, Long>? = withContext(Dispatchers.IO) {
        val input = runCatching { ctx.contentResolver.openInputStream(track.uri) }.getOrNull()
            ?: return@withContext null
        input to querySize(track)
    }

    override fun fileNameOf(track: Track): String =
        runCatching {
            ctx.contentResolver.query(track.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: "${safeName(track.title)}.mp3"

    // Directamente a Música, sin archivo temporal intermedio.
    override suspend fun save(source: InputStream, fileName: String, folder: String?): Long =
        ContentUris.parseId(library.publish(source, safeName(fileName), folder))

    private fun querySize(track: Track): Long =
        runCatching {
            ctx.contentResolver.query(track.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
            }
        }.getOrNull() ?: -1L
}