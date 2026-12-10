package com.tuapp.eleuthera.data.sync

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * El lado que lee el QR (el móvil): se conecta al [SyncServer] del PC y hace toda la
 * sincronización en los dos sentidos. Está en el código común por si algún día el PC también
 * puede leer QR; hoy lo usa Android.
 */
class SyncClient(
    private val library: SyncLibrary,
    private val deviceName: String,
) {
    sealed interface Progress {
        data object Connecting : Progress
        /** [done] de [total] en el paso actual; [current] es la canción en curso. */
        data class Working(val step: String, val done: Int, val total: Int, val current: String) : Progress
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Primer error de la sincronización en curso, para enseñarlo en el resumen. */
    private val firstError = java.util.concurrent.atomic.AtomicReference<String?>(null)

    private companion object {
        /** Canciones que se pasan a la vez. */
        const val PARALLEL = 3

        /**
         * Sin mover ni un byte durante este tiempo, la transferencia se corta y se pasa a la
         * siguiente. HttpURLConnection no tiene tiempo límite al enviar: sin esto, si el PC
         * deja de leer, el móvil se queda esperando para siempre.
         */
        const val STALL_MS = 60_000L
    }

    /**
     * Sincroniza con el PC de [invite]. Va avisando por [onProgress] y devuelve el resumen.
     * Lanza una excepción con un mensaje para el usuario si no puede conectar.
     */
    suspend fun run(invite: SyncInvite, onProgress: (Progress) -> Unit): SyncSummary = withContext(Dispatchers.IO) {
        onProgress(Progress.Connecting)
        val (base, remote) = connect(invite)
        if (remote.protocol != SYNC_PROTOCOL) error("La app del PC es de otra versión: actualiza las dos.")

        library.begin()
        firstError.set(null)
        val local = library.manifest(deviceName)

        // 1. Del PC a este dispositivo, varias canciones a la vez.
        val toReceive = library.missing(remote, local)
        val receiveFailed = transferAll(toReceive, "Recibiendo del ${invite.deviceName}", onProgress) { track, report ->
            val conn = open(base, "/track", invite.key, "k" to track.key, "title" to track.title)
            guarded(conn, track, report) { meter ->
                conn.check()
                meter.wrap(conn.inputStream).buffered(SyncLibrary.COPY_BUFFER).use { library.receive(track, it) }
            }
        }
        library.refresh()

        // 2. De este dispositivo al PC.
        val toSend = library.missing(local, remote)
        val sendFailed = transferAll(toSend, "Enviando al ${invite.deviceName}", onProgress) { track, report ->
            val (input, _) = library.openByKey(track.key) ?: error("No se puede abrir")
            val conn = open(
                base, "/track", invite.key,
                "k" to track.key, "v" to track.videoId.orEmpty(), "name" to track.fileName, "folder" to track.folder.orEmpty(),
                "title" to track.title, "artist" to track.artist, "ms" to track.durationMs.toString(),
                method = "POST",
            )
            guarded(conn, track, report) { meter ->
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/octet-stream")
                // Siempre por trozos: el tamaño que da Android puede estar desfasado (canciones
                // recortadas o editadas) y, si no cuadra, el PC se quedaba esperando bytes que no llegan.
                conn.setChunkedStreamingMode(SyncLibrary.COPY_BUFFER)
                meter.wrap(input).use { inp -> conn.outputStream.use { inp.copyTo(it, SyncLibrary.COPY_BUFFER) } }
                meter.bodyDone = true
                conn.check()
                // Leer la respuesta ("ok") deja la conexión libre; si no, queda abierta sin usar.
                runCatching { conn.inputStream.use { it.readBytes() } }
            }
        }

        // 3. Playlists: las del PC aquí, y las de aquí (ya con las canciones nuevas) allí.
        onProgress(Progress.Working("Combinando playlists", 0, 1, ""))
        val changedHere = library.mergePlaylists(remote)
        // Releer la biblioteca una vez, para que las canciones recién recibidas cuenten.
        library.invalidate()
        val mine = library.manifest(deviceName)
        val changedThere = post(base, "/playlists", invite.key, json.encodeToString(SyncManifest.serializer(), mine))
            .toIntOrNull() ?: 0

        val summary = SyncSummary(
            received = toReceive.size - receiveFailed,
            sent = toSend.size - sendFailed,
            playlistsChanged = changedHere + changedThere,
            failed = receiveFailed + sendFailed,
            firstError = firstError.get(),
        )
        runCatching { post(base, "/done", invite.key, json.encodeToString(SyncSummary.serializer(), summary)) }
        library.refresh()
        summary
    }

    /**
     * Pasa [tracks] con [PARALLEL] transferencias a la vez (una sola conexión desaprovecha la
     * wifi, sobre todo con canciones pequeñas). Devuelve cuántas han fallado.
     */
    private suspend fun transferAll(
        tracks: List<SyncTrack>,
        step: String,
        onProgress: (Progress) -> Unit,
        transfer: suspend (SyncTrack, report: (String) -> Unit) -> Unit,
    ): Int = coroutineScope {
        if (tracks.isEmpty()) return@coroutineScope 0
        val done = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val limit = Semaphore(PARALLEL)
        onProgress(Progress.Working(step, 0, tracks.size, tracks.first().title))
        tracks.map { track ->
            launch {
                limit.withPermit {
                    ensureActive()
                    try {
                        transfer(track) { detail -> onProgress(Progress.Working(step, done.get(), tracks.size, detail)) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed.incrementAndGet()
                        firstError.compareAndSet(null, "${track.title}: ${e.message ?: e.javaClass.simpleName}")
                    }
                    onProgress(Progress.Working(step, done.incrementAndGet(), tracks.size, track.title))
                }
            }
        }.joinAll()
        failed.get()
    }

    /** Cuenta los bytes de una transferencia y cuándo se movió el último. */
    private class Meter {
        @Volatile var bytes = 0L
        @Volatile var lastData = System.currentTimeMillis()
        /** Si ya se mandó o recibió el archivo entero (y solo falta la respuesta). */
        @Volatile var bodyDone = false
        @Volatile var stalled = false

        fun wrap(inner: InputStream): InputStream = object : InputStream() {
            override fun read(): Int = inner.read().also { if (it >= 0) moved(1) else bodyDone = true }
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, len).also { if (it > 0) moved(it.toLong()) else if (it < 0) bodyDone = true }
            override fun close() = inner.close()
        }

        private fun moved(n: Long) {
            bytes += n
            lastData = System.currentTimeMillis()
        }
    }

    /**
     * Ejecuta una transferencia por [conn] vigilando que avance: enseña cuánto lleva en la
     * pantalla y, si se queda [STALL_MS] sin mover datos, corta la conexión con un error que
     * dice dónde se paró. Siempre cierra la conexión al terminar.
     */
    private suspend fun guarded(
        conn: HttpURLConnection,
        track: SyncTrack,
        report: (String) -> Unit,
        block: suspend (Meter) -> Unit,
    ) = coroutineScope {
        val meter = Meter()
        val watcher = launch {
            var shown = -1L
            while (isActive) {
                delay(500)
                if (meter.bytes != shown) {
                    shown = meter.bytes
                    report("${track.title} · ${mb(shown)}")
                }
                if (System.currentTimeMillis() - meter.lastData > STALL_MS) {
                    meter.stalled = true
                    conn.disconnect()   // hace fallar la lectura o escritura que está esperando
                    break
                }
            }
        }
        try {
            block(meter)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Con dónde se paró: sin eso, "timeout" o "Broken pipe" no dicen nada.
            val where =
                if (meter.bodyDone) "la canción pasó entera (${mb(meter.bytes)}) pero el PC no contestó"
                else "se paró a los ${mb(meter.bytes)}"
            val why = if (meter.stalled) "${STALL_MS / 1000} s sin moverse nada" else (e.message ?: e.javaClass.simpleName)
            throw IOException("$why; $where", e)
        } finally {
            watcher.cancel()
            conn.disconnect()
        }
    }

    private fun mb(bytes: Long) = "%.1f MB".format(bytes / 1_048_576.0)

    /** Prueba las direcciones del QR hasta dar con una que responda; devuelve esa y la lista del PC. */
    private fun connect(invite: SyncInvite): Pair<String, SyncManifest> {
        var lastError: Exception? = null
        for (host in invite.hosts) {
            val base = "http://$host:${invite.port}"
            try {
                val conn = open(base, "/manifest", invite.key, "device" to deviceName, connectTimeout = 4_000)
                try {
                    conn.check()
                    val text = conn.inputStream.use { it.readBytes().decodeToString() }
                    return base to json.decodeFromString(SyncManifest.serializer(), text)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException(
            "No se puede conectar con ${invite.deviceName}. Comprueba que los dos estáis en la misma " +
                    "wifi y que el PC sigue mostrando el código." +
                    (lastError?.message?.let { " ($it)" } ?: ""),
        )
    }

    private fun post(base: String, path: String, key: String, body: String): String {
        val conn = open(base, path, key, method = "POST")
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray()) }
            conn.check()
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(
        base: String,
        path: String,
        key: String,
        vararg params: Pair<String, String>,
        method: String = "GET",
        connectTimeout: Int = 10_000,
    ): HttpURLConnection {
        val query = params.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val url = URI(base + path + if (query.isEmpty()) "" else "?$query").toURL()
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            this.connectTimeout = connectTimeout
            readTimeout = 120_000
            setRequestProperty(SYNC_KEY_HEADER, key)
        }
    }

    private fun HttpURLConnection.check() {
        val code = responseCode
        if (code !in 200..299) {
            val detail = errorStream?.use { it.readBytes().decodeToString() }.orEmpty()
            throw IOException(if (code == 403) "El código ha caducado: vuelve a escanearlo." else "Error $code. $detail")
        }
    }
}