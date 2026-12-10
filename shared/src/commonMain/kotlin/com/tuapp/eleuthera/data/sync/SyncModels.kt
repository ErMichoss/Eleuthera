package com.tuapp.eleuthera.data.sync

import java.net.URLDecoder
import java.net.URLEncoder
import kotlinx.serialization.Serializable

/*
 * Sincronizar la biblioteca entre el PC y el móvil por la wifi.
 *
 *  1. El PC abre un pequeño servidor HTTP en la red local y muestra un QR con su dirección y
 *     una clave de un solo uso ([SyncInvite]).
 *  2. El móvil lee el QR, se conecta y pide la lista del PC ([SyncManifest]).
 *  3. Cada uno recibe del otro las canciones que le faltan (el archivo tal cual, sin volver a
 *     descargarlo de YouTube) y las playlists se combinan. Nunca se borra nada.
 *
 * Entran las canciones de la carpeta de descargas de Eleuthera (Música/Eleuthera). Cada una se
 * reconoce por su [SyncTrack.key]: el id del vídeo de YouTube si se sabe y, si no (descargas de
 * versiones antiguas), el nombre del archivo.
 */

/** Versión del protocolo: si cambia, los dos lados tienen que tener una app compatible. */
const val SYNC_PROTOCOL = 2

/** Cabecera con la clave del QR, obligatoria en todas las peticiones. */
const val SYNC_KEY_HEADER = "X-Eleuthera-Key"

/** Una canción que se puede pasar al otro dispositivo. */
@Serializable
data class SyncTrack(
    /** Lo que identifica la canción en los dos dispositivos ("yt:ID" o "f:nombre"). */
    val key: String,
    /** Vídeo de YouTube del que vino, si se sabe. */
    val videoId: String? = null,
    val title: String,
    val artist: String,
    val durationMs: Long,
    /** Nombre del archivo (con extensión), para guardarlo igual en el otro lado. */
    val fileName: String,
    /** Subcarpeta dentro de Eleuthera (la playlist de YouTube de la que vino), o null. */
    val folder: String? = null,
)

/** Una playlist, con sus canciones en orden (por [SyncTrack.key]). */
@Serializable
data class SyncPlaylist(
    val name: String,
    val keys: List<String>,
)

/** Todo lo que un dispositivo tiene para sincronizar. */
@Serializable
data class SyncManifest(
    val protocol: Int = SYNC_PROTOCOL,
    val device: String,
    val tracks: List<SyncTrack>,
    val playlists: List<SyncPlaylist>,
)

/** Resumen final, para mostrarlo en los dos lados. */
@Serializable
data class SyncSummary(
    val received: Int,
    val sent: Int,
    val playlistsChanged: Int,
    val failed: Int = 0,
    /** El primer error, si hubo alguno (para saber qué ha pasado). */
    val firstError: String? = null,
) {
    override fun toString(): String = buildString {
        append("Recibidas: $received · Enviadas: $sent · Playlists actualizadas: $playlistsChanged")
        if (failed > 0) append(" · Con error: $failed")
        firstError?.let { append("\n\nPrimer error: $it") }
    }
}

/**
 * Lo que va en el QR: direcciones del PC (puede tener varias redes), puerto, clave y nombre.
 * Formato: eleuthera://sync?v=1&h=192.168.1.20,10.0.0.5&p=47321&k=CLAVE&n=Nombre
 */
data class SyncInvite(
    val hosts: List<String>,
    val port: Int,
    val key: String,
    val deviceName: String,
) {
    fun toQrText(): String =
        "$SCHEME?v=$SYNC_PROTOCOL&h=${hosts.joinToString(",")}&p=$port&k=$key&n=${enc(deviceName)}"

    companion object {
        private const val SCHEME = "eleuthera://sync"

        /** null si el texto no es un QR de Eleuthera (o es de una versión incompatible). */
        fun parse(text: String): SyncInvite? {
            if (!text.startsWith("$SCHEME?")) return null
            val params = text.substringAfter('?').split('&').mapNotNull {
                val i = it.indexOf('=')
                if (i <= 0) null else it.substring(0, i) to URLDecoder.decode(it.substring(i + 1), "UTF-8")
            }.toMap()
            if (params["v"]?.toIntOrNull() != SYNC_PROTOCOL) return null
            val hosts = params["h"]?.split(',')?.filter { it.isNotBlank() }.orEmpty()
            val port = params["p"]?.toIntOrNull() ?: return null
            val key = params["k"]?.takeIf { it.isNotBlank() } ?: return null
            if (hosts.isEmpty()) return null
            return SyncInvite(hosts, port, key, params["n"].orEmpty().ifBlank { "PC" })
        }

        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    }
}