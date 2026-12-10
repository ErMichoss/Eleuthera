package com.tuapp.eleuthera.data.sync

import com.tuapp.eleuthera.data.db.DownloadDao
import com.tuapp.eleuthera.data.db.PlaylistDao
import com.tuapp.eleuthera.data.library.DesktopLibrary
import com.tuapp.eleuthera.data.playlist.PlaylistStore
import com.tuapp.eleuthera.domain.model.Track
import com.tuapp.eleuthera.platform.DesktopPaths
import com.tuapp.eleuthera.platform.FileUri
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** [SyncLibrary] de escritorio: las canciones están en Música/Eleuthera como archivos normales. */
class DesktopSyncLibrary(
    downloads: DownloadDao,
    playlistDao: PlaylistDao,
    playlists: PlaylistStore,
    private val library: DesktopLibrary,
) : SyncLibrary(downloads, playlistDao, playlists) {

    override suspend fun libraryTracks(): List<Track> = library.tracks.filterNotNull().first()

    override fun isDownload(track: Track): Boolean {
        val file = (track.uri as? FileUri)?.file ?: return false
        return file.absolutePath.startsWith(DesktopPaths.musicDir.absolutePath + File.separator)
    }

    override suspend fun open(track: Track): Pair<InputStream, Long>? = withContext(Dispatchers.IO) {
        val file = (track.uri as? FileUri)?.file?.takeIf { it.isFile } ?: return@withContext null
        file.inputStream() to file.length()
    }

    override fun fileNameOf(track: Track): String = (track.uri as? FileUri)?.file?.name ?: "${track.title}.mp3"

    override suspend fun save(source: InputStream, fileName: String, folder: String?): Long =
        withContext(Dispatchers.IO) {
            val dir = folder?.let { File(DesktopPaths.musicDir, safeName(it)) } ?: DesktopPaths.musicDir
            dir.mkdirs()
            check(dir.isDirectory) { "No se puede crear la carpeta ${dir.path}" }
            val name = safeName(fileName)
            val base = name.substringBeforeLast('.')
            val ext = name.substringAfterLast('.', "mp3")
            var dest = File(dir, name)
            var n = 2
            while (dest.exists()) dest = File(dir, "$base (${n++}).$ext")
            // Primero a un archivo temporal: si se corta la conexión no queda una canción a medias.
            val tmp = File(dir, ".${dest.name}.part")
            try {
                tmp.outputStream().buffered(COPY_BUFFER).use { out -> source.copyTo(out, COPY_BUFFER) }
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } finally {
                tmp.delete()
            }
            DesktopLibrary.idFor(dest.absolutePath)
        }

    override fun refresh() = library.refresh()
}