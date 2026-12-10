package com.tuapp.eleuthera.data.sync

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.tuapp.eleuthera.platform.DesktopPaths
import java.io.File
import java.time.LocalTime
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * Servidor de sincronización del PC: se abre al entrar en Ajustes > Sincronizar con el móvil y
 * se cierra al salir. Escucha en la red local y solo atiende a quien traiga la clave del QR.
 *
 * Peticiones (todas con la cabecera [SYNC_KEY_HEADER]):
 * - GET  /manifest            Lo que tiene el PC ([SyncManifest]).
 * - GET  /track?k=CLAVE       El archivo de esa canción.
 * - POST /track?k=…&v=…       Una canción que manda el móvil (el cuerpo es el archivo):
 *        &name=…&folder=…     clave, vídeo (si se sabe), nombre y carpeta; title, artist y
 *        &title=…             ms solo para mostrarla.
 * - POST /playlists           La lista del móvil ([SyncManifest]), para combinar playlists.
 * - POST /done                Resumen final ([SyncSummary]).
 */
class SyncServer(
    private val library: SyncLibrary,
    private val deviceName: String,
) {
    sealed interface State {
        data object Stopped : State
        /** Esperando a que el móvil lea el QR. */
        data class Waiting(val invite: SyncInvite) : State
        /** Conectado y trabajando: [detail] dice qué está pasando. */
        data class Busy(val invite: SyncInvite, val device: String, val detail: String) : State
        data class Done(val invite: SyncInvite, val device: String, val summary: SyncSummary) : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private var server: HttpServer? = null
    private var invite: SyncInvite? = null
    private var remoteDevice = "móvil"
    private var watchdog: ScheduledExecutorService? = null
    @Volatile private var lastActivity = 0L
    /** Si ya se ha volcado el estado de los hilos en este atasco (para no repetirlo cada 15 s). */
    @Volatile private var dumped = false
    /** Canciones que se están recibiendo ahora mismo y cuánto ha llegado de cada una. */
    private val uploads = ConcurrentHashMap<String, CountingStream>()
    private val received = AtomicInteger(0)
    private val sent = AtomicInteger(0)

    /** Abre el servidor con una clave nueva. Si ya estaba abierto, no hace nada. */
    @Synchronized
    fun start() {
        if (server != null) return
        runCatching {
            val hosts = localAddresses()
            check(hosts.isNotEmpty()) { "Este ordenador no está conectado a ninguna red local." }
            // Que ninguna petición pueda quedarse colgada para siempre (en segundos). Se leen al
            // crear el primer servidor, así que van antes.
            System.setProperty("sun.net.httpserver.maxReqTime", "300")
            System.setProperty("sun.net.httpserver.maxRspTime", "300")
            val http = HttpServer.create(InetSocketAddress(0), 0)   // puerto libre cualquiera
            val key = newKey()
            val inv = SyncInvite(hosts, http.address.port, key, deviceName)
            http.createContext("/") { exchange -> handle(exchange, key) }
            http.executor = Executors.newFixedThreadPool(6)   // varias transferencias a la vez
            http.start()
            server = http
            invite = inv
            received.set(0)
            sent.set(0)
            _state.value = State.Waiting(inv)
            // Si el móvil deja de hablar a mitad (se apagó la pantalla, se fue de la wifi…), no
            // dejar el "Sincronizando" para siempre.
            watchdog = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sync-watchdog").apply { isDaemon = true } }
                .also { it.scheduleWithFixedDelay(::checkStalled, 15, 15, TimeUnit.SECONDS) }
        }.onFailure { _state.value = State.Failed(it.message ?: "No se pudo abrir la sincronización") }
    }

    @Synchronized
    fun stop() {
        watchdog?.shutdownNow()
        watchdog = null
        server?.stop(0)
        server = null
        invite = null
        _state.value = State.Stopped
    }

    /** Vuelve a mostrar el QR (con otra clave) para sincronizar otra vez. */
    fun restart() {
        stop()
        start()
    }

    private fun checkStalled() {
        val s = _state.value
        if (s !is State.Busy) return
        // Cada 15 s, cuánto lleva cada canción que se está recibiendo: así se ve en el registro
        // si el móvil deja de mandar datos o si ya llegó todo y el PC se atasca al guardarla.
        uploads.forEach { (name, stream) -> log("  … $name: ${stream.count} bytes${if (stream.ended) " (completa, guardando)" else ""}") }
        val idle = System.currentTimeMillis() - lastActivity
        if (idle > DUMP_MS && !dumped) {
            dumped = true
            log("SIN ACTIVIDAD ${idle / 1000}s. Volcado de hilos:")
            dumpThreads()
        }
        if (idle > STALL_MS) {
            _state.value = State.Failed(
                "Se ha perdido la conexión con ${s.device}. Lo que ya se pasó se queda; vuelve a " +
                        "sincronizar para terminar (solo se pasará lo que falte).",
            )
        }
    }

    private fun dumpThreads() {
        Thread.getAllStackTraces().forEach { (thread, stack) ->
            if (stack.isNotEmpty()) log("  [${thread.name}] ${thread.state}\n" + stack.take(30).joinToString("\n") { "      at $it" })
        }
    }

    private fun touch() {
        lastActivity = System.currentTimeMillis()
        dumped = false
    }

    private fun handle(exchange: HttpExchange, key: String) {
        touch()
        try {
            val given = exchange.requestHeaders.getFirst(SYNC_KEY_HEADER).orEmpty()
            if (!MessageDigest.isEqual(given.toByteArray(), key.toByteArray())) {
                exchange.respond(403, "Clave incorrecta")
                return
            }
            val params = query(exchange.requestURI.rawQuery)
            when ("${exchange.requestMethod} ${exchange.requestURI.path}") {
                "GET /manifest" -> {
                    remoteDevice = params["device"]?.takeIf { it.isNotBlank() } ?: remoteDevice
                    library.begin()
                    log("Conectado: $remoteDevice")
                    busy("Comparando bibliotecas…")
                    val manifest = runBlocking { library.manifest(deviceName) }
                    exchange.respond(200, json.encodeToString(SyncManifest.serializer(), manifest), JSON)
                }
                "GET /track" -> {
                    val key = params["k"].orEmpty()
                    val opened = runBlocking { library.openByKey(key) }
                    if (opened == null) {
                        exchange.respond(404, "No está")
                        return
                    }
                    val (input, length) = opened
                    busy("Enviando al ${remoteDevice}: ${params["title"] ?: key} (${sent.incrementAndGet()})")
                    exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                    exchange.sendResponseHeaders(200, if (length >= 0) length else 0)
                    input.buffered(SyncLibrary.COPY_BUFFER).use { inp ->
                        exchange.responseBody.buffered(SyncLibrary.COPY_BUFFER).use { inp.copyTo(it, SyncLibrary.COPY_BUFFER) }
                    }
                }
                "POST /track" -> {
                    log("POST /track ${params["name"]} (${exchange.requestHeaders.getFirst("Transfer-Encoding") ?: exchange.requestHeaders.getFirst("Content-Length") + " bytes"})")
                    val track = SyncTrack(
                        key = params["k"].orEmpty(),
                        videoId = params["v"]?.takeIf { it.isNotBlank() },
                        title = params["title"].orEmpty(),
                        artist = params["artist"].orEmpty(),
                        durationMs = params["ms"]?.toLongOrNull() ?: 0,
                        fileName = params["name"].orEmpty().ifBlank { "cancion.mp3" },
                        folder = params["folder"]?.takeIf { it.isNotBlank() },
                    )
                    require(track.key.isNotBlank()) { "Falta la clave de la canción" }
                    busy("Recibiendo del ${remoteDevice}: ${track.title.ifBlank { track.fileName }} (${received.incrementAndGet()})")
                    val started = System.currentTimeMillis()
                    // Cada trozo que llega cuenta como actividad: una canción grande con wifi
                    // lenta no es un atasco.
                    val counted = CountingStream(exchange.requestBody, ::touch)
                    val tag = "${track.fileName} #${received.get()}"
                    uploads[tag] = counted
                    val id = try {
                        runBlocking { counted.buffered(SyncLibrary.COPY_BUFFER).use { library.receive(track, it) } }
                    } finally {
                        uploads.remove(tag)
                    }
                    log("  guardada ${track.fileName}: ${counted.count} bytes en ${System.currentTimeMillis() - started} ms, id $id")
                    exchange.respond(200, "ok")
                    touch()
                }
                "POST /playlists" -> {
                    val body = exchange.requestBody.use { it.readBytes().decodeToString() }
                    val remote = json.decodeFromString(SyncManifest.serializer(), body)
                    log("POST /playlists: ${remote.playlists.size} playlists")
                    library.refresh()
                    busy("Combinando playlists…")
                    val changed = runBlocking { library.mergePlaylists(remote) }
                    exchange.respond(200, changed.toString())
                }
                "POST /done" -> {
                    val body = exchange.requestBody.use { it.readBytes().decodeToString() }
                    val summary = runCatching { json.decodeFromString(SyncSummary.serializer(), body) }
                        .getOrElse { SyncSummary(received = sent.get(), sent = received.get(), playlistsChanged = 0) }
                    library.refresh()
                    // El resumen llega desde el punto de vista del móvil: se da la vuelta.
                    val mine = SyncSummary(
                        received = summary.sent,
                        sent = summary.received,
                        playlistsChanged = summary.playlistsChanged,
                        failed = summary.failed,
                    )
                    invite?.let { inv -> _state.value = State.Done(inv, remoteDevice, mine) }
                    exchange.respond(200, "ok")
                }
                else -> exchange.respond(404, "No existe")
            }
        } catch (e: Throwable) {
            // Throwable y no Exception: con un Error (falta una clase, sin memoria…) la petición
            // se quedaba sin respuesta y el móvil esperando.
            log("ERROR en ${exchange.requestMethod} ${exchange.requestURI.path}: $e\n" + e.stackTrace.take(15).joinToString("\n") { "      at $it" })
            runCatching { exchange.respond(500, e.message ?: e.toString()) }
        } finally {
            exchange.close()
        }
    }

    /** Cuenta lo leído del cuerpo de la petición (para el registro) y avisa de cada trozo. */
    private class CountingStream(
        private val inner: java.io.InputStream,
        private val onData: () -> Unit,
    ) : java.io.InputStream() {
        @Volatile var count = 0L
        /** Si ya ha llegado el final del cuerpo. */
        @Volatile var ended = false
        override fun read(): Int = inner.read().also { if (it >= 0) { count++; onData() } else { ended = true } }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            inner.read(b, off, len).also { if (it > 0) { count += it; onData() } else if (it < 0) { ended = true } }
        override fun close() = inner.close()
    }

    private fun log(message: String) = syncLog(message)

    private fun busy(detail: String) {
        lastActivity = System.currentTimeMillis()
        dumped = false
        val inv = invite ?: return
        _state.update { State.Busy(inv, remoteDevice, detail) }
    }

    private fun HttpExchange.respond(code: Int, text: String, type: String = "text/plain; charset=utf-8") {
        val bytes = text.toByteArray()
        responseHeaders.add("Content-Type", type)
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun query(raw: String?): Map<String, String> =
        raw.orEmpty().split('&').mapNotNull {
            val i = it.indexOf('=')
            if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
        }.toMap()

    private companion object {
        const val JSON = "application/json; charset=utf-8"
        /** Sin ninguna petición durante este tiempo, se da la sincronización por perdida. */
        const val STALL_MS = 180_000L
        /** Sin actividad durante este tiempo se apunta en el registro dónde está cada hilo. */
        const val DUMP_MS = 40_000L

        fun newKey(): String {
            val bytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        /**
         * Direcciones IPv4 de este equipo en redes locales (192.168.x, 10.x, 172.16–31.x),
         * primero las de interfaces que parecen wifi o ethernet de verdad (no las virtuales).
         */
        fun localAddresses(): List<String> {
            val (virtual, real) = NetworkInterface.getNetworkInterfaces().toList()
                .filter { runCatching { it.isUp && !it.isLoopback && !it.isPointToPoint }.getOrDefault(false) }
                .partition { iface ->
                    val name = (iface.displayName + " " + iface.name).lowercase()
                    VIRTUAL.any { it in name }
                }
            fun List<NetworkInterface>.ipv4() = flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .filter { it.isSiteLocalAddress }
                .map { it.hostAddress }
                .distinct()
            // Los adaptadores virtuales (WSL, Hyper-V, VPN…) solo si no hay otra cosa: el móvil
            // nunca llega por ellos y cada dirección de más hace el QR más denso y difícil de leer.
            return real.ipv4().ifEmpty { virtual.ipv4() }
        }

        val VIRTUAL = listOf("virtual", "vmware", "vbox", "hyper-v", "vethernet", "docker", "wsl", "tailscale", "zerotier")
    }
}

/** Registro en <datos>/sync.log (y en la consola), para ver dónde se atasca. */
internal fun syncLog(message: String) {
    val line = "${LocalTime.now().withNano(0)} $message"
    println("[sync] $line")
    synchronized(SyncServer::class.java) {
        runCatching { File(DesktopPaths.dataDir, "sync.log").appendText(line + "\n") }
    }
}