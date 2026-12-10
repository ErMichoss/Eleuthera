package com.tuapp.eleuthera.data.sync

import com.tuapp.eleuthera.data.db.DownloadDao
import com.tuapp.eleuthera.data.db.PlaylistDao
import com.tuapp.eleuthera.data.db.VideoTrackEntity
import com.tuapp.eleuthera.data.playlist.PlaylistStore
import com.tuapp.eleuthera.domain.model.Track
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first

/**
 * La parte de la sincronización que es igual en las dos plataformas: qué tengo
 * ([manifest]), qué me falta ([missing]), guardar lo recibido ([receive]) y combinar
 * playlists ([mergePlaylists]). Cada plataforma pone solo cómo se leen y guardan los archivos.
 *
 * Qué canciones entran: las de la carpeta de descargas de Eleuthera ([isDownload]) y cualquier
 * otra que se sepa de qué vídeo de YouTube viene. Cada una se identifica por su clave
 * ([keyOf]): "yt:ID" si se conoce el vídeo y, si no (descargas de versiones antiguas, que no
 * lo apuntaban), "f:nombre del archivo". Así una canción pasada al otro lado se reconoce la
 * próxima vez y no se vuelve a enviar.
 */
abstract class SyncLibrary(
    private val downloads: DownloadDao,
    private val playlistDao: PlaylistDao,
    private val playlists: PlaylistStore,
) {
    /** Canciones de la biblioteca ahora mismo. */
    protected abstract suspend fun libraryTracks(): List<Track>

    /** Si [track] está en la carpeta de descargas de Eleuthera (Música/Eleuthera). */
    protected abstract fun isDownload(track: Track): Boolean

    /** Abre el archivo de [track] para enviarlo. Devuelve el contenido y su tamaño (-1 si no se sabe). */
    abstract suspend fun open(track: Track): Pair<InputStream, Long>?

    /**
     * Nombres de archivo (con extensión) de [tracks], por id. Por defecto uno a uno con
     * [fileNameOf]; una plataforma puede hacerlo de una vez si le sale más barato.
     */
    protected open suspend fun fileNames(tracks: List<Track>): Map<Long, String> =
        tracks.associate { it.id to fileNameOf(it) }

    /** Nombre del archivo de [track] tal como está guardado (con extensión). */
    protected abstract fun fileNameOf(track: Track): String

    /**
     * Guarda en la biblioteca lo que llega por [source] como [fileName] dentro de [folder]
     * (subcarpeta de Eleuthera, o la raíz si es null). Devuelve el id de la canción nueva.
     */
    protected abstract suspend fun save(source: InputStream, fileName: String, folder: String?): Long

    /** Para que la biblioteca vuelva a leerse después de recibir canciones. */
    open fun refresh() {}

    /** Una canción sincronizable de este dispositivo. */
    private class Entry(val key: String, val videoId: String?, val track: Track, val fileName: String)

    /**
     * Índice clave → canción, leído una vez y reutilizado durante la sincronización: en
     * Android leer la biblioteca es caro (MediaStore + carpetas).
     */
    private val cache = AtomicReference<Pair<Long, Map<String, Entry>>?>(null)

    /** Canciones recibidas en esta sincronización (clave → id), aunque la biblioteca aún no las vea. */
    private val received = ConcurrentHashMap<String, Long>()

    private suspend fun index(): Map<String, Entry> {
        val now = System.currentTimeMillis()
        cache.get()?.let { (at, entries) -> if (now - at < CACHE_MS) return entries }

        val tracks = libraryTracks()
        val videoOf = HashMap<Long, String>()
        downloads.allTracks().forEach { videoOf[it.trackId] = it.videoId }
        val wanted = tracks.filter { it.id in videoOf || isDownload(it) }
        val names = fileNames(wanted)
        val entries = LinkedHashMap<String, Entry>()
        for (track in wanted) {
            val name = names[track.id] ?: continue
            val videoId = videoOf[track.id]
            val key = keyOf(videoId, name)
            entries.putIfAbsent(key, Entry(key, videoId, track, name))
        }
        cache.set(now to entries)
        return entries
    }

    /** Olvida el índice (después de recibir canciones, para que salgan las nuevas). */
    fun invalidate() = cache.set(null)

    /** Empieza una sincronización nueva: índice fresco y sin recibidas pendientes. */
    fun begin() {
        invalidate()
        received.clear()
    }

    /** Lo que este dispositivo tiene para sincronizar. */
    suspend fun manifest(deviceName: String): SyncManifest {
        val entries = index()
        val keyOfTrack = HashMap<Long, String>()
        entries.values.forEach { keyOfTrack[it.track.id] = it.key }
        received.forEach { (key, id) -> keyOfTrack.putIfAbsent(id, key) }

        val syncTracks = entries.values.map { e ->
            SyncTrack(
                key = e.key,
                videoId = e.videoId,
                title = e.track.title,
                artist = e.track.artist,
                durationMs = e.track.durationMs,
                fileName = e.fileName,
                folder = e.track.folder.takeIf { isDownload(e.track) && it.isNotBlank() && it != ROOT_FOLDER && '/' !in it },
            )
        }
        val syncPlaylists = playlistDao.observePlaylists().first().map { p ->
            SyncPlaylist(p.name, playlistDao.trackIds(p.id).mapNotNull { keyOfTrack[it] })
        }.filter { it.keys.isNotEmpty() }

        return SyncManifest(device = deviceName, tracks = syncTracks, playlists = syncPlaylists)
    }

    /** Canciones de [remote] que [local] no tiene. */
    fun missing(remote: SyncManifest, local: SyncManifest): List<SyncTrack> {
        val have = local.tracks.mapTo(HashSet()) { it.key }
        // Una canción con vídeo conocido aquí también se reconoce por el nombre en el otro lado.
        local.tracks.forEach { have += keyOf(null, it.fileName) }
        return remote.tracks
            .filter { it.key !in have && keyOf(null, it.fileName) !in have }
            .distinctBy { it.key }
    }

    /** Abre el archivo de la canción con esa [key], si existe. */
    suspend fun openByKey(key: String): Pair<InputStream, Long>? = index()[key]?.let { open(it.track) }

    /** Guarda una canción recibida y, si se sabe su vídeo, lo apunta. */
    suspend fun receive(track: SyncTrack, source: InputStream): Long {
        val trackId = save(source, track.fileName, track.folder)
        track.videoId?.let { downloads.setTrack(VideoTrackEntity(it, trackId)) }
        received[track.key] = trackId
        return trackId
    }

    /**
     * Añade a cada playlist local las canciones de su homónima en [remote] que le falten (al
     * final, en el orden de la remota). Las playlists que no existen se crean. No quita nada.
     * Devuelve cuántas playlists han cambiado.
     */
    suspend fun mergePlaylists(remote: SyncManifest): Int {
        // Si un lado conoce el vídeo y el otro no, la canción se reconoce por el nombre del archivo.
        val remoteFileKey = remote.tracks.associate { it.key to keyOf(null, it.fileName) }
        val idOf = HashMap<String, Long>()
        index().values.forEach { e ->
            idOf[e.key] = e.track.id
            idOf.putIfAbsent(keyOf(null, e.fileName), e.track.id)
        }
        idOf.putAll(received)
        var changed = 0
        for (playlist in remote.playlists) {
            val id = playlistDao.findIdByName(playlist.name)
            val present = id?.let { playlistDao.trackIds(it).toHashSet() } ?: hashSetOf()
            var added = 0
            for (key in playlist.keys) {
                val trackId = idOf[key] ?: remoteFileKey[key]?.let { idOf[it] } ?: continue   // no está aquí
                if (present.add(trackId)) {
                    playlists.addDownloaded(playlist.name, trackId, PlaylistStore.APPEND)
                    added++
                }
            }
            if (added > 0) changed++
        }
        return changed
    }

    companion object {
        private const val CACHE_MS = 5 * 60_000L

        /** Búfer para copiar archivos: con el de 8 KB por defecto la wifi va más lenta. */
        const val COPY_BUFFER = 256 * 1024

        /** Carpeta de las canciones sueltas (las que no vienen de una playlist de YouTube). */
        const val ROOT_FOLDER = "Eleuthera"

        /**
         * Clave de una canción: su vídeo si se sabe; si no, el nombre del archivo en minúsculas
         * y sin el " (2)" que se añade al guardar dos con el mismo nombre.
         */
        fun keyOf(videoId: String?, fileName: String): String =
            if (videoId != null) "yt:$videoId"
            else "f:" + fileName.lowercase().replace(Regex("""\s\(\d+\)(?=\.[^.]+$)"""), "").trim()

        /** Quita de un nombre de archivo o carpeta los caracteres que no valen en Windows. */
        fun safeName(name: String): String =
            name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().trimEnd('.').ifEmpty { "cancion" }
    }
}