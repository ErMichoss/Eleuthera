package com.tuapp.eleuthera.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.tuapp.eleuthera.data.sync.SyncServer
import com.tuapp.eleuthera.ui.settings.SettingsHint
import com.tuapp.eleuthera.ui.settings.SettingsPageScaffold

/**
 * Ajustes > Sincronizar con el móvil. Al entrar se abre el servidor y se muestra el QR; al
 * salir se cierra. El móvil lo lee desde Ajustes > Sincronizar con el PC y, a partir de ahí,
 * los dos se pasan lo que le falte al otro.
 */
@Composable
fun SyncPage(onBack: () -> Unit, modifier: Modifier) {
    val server = AppGraph.syncServer
    DisposableEffect(Unit) {
        server.start()
        onDispose { server.stop() }
    }
    val state by server.state.collectAsState()

    SettingsPageScaffold("Sincronizar con el móvil", onBack, modifier) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (val s = state) {
                SyncServer.State.Stopped -> CircularProgressIndicator()
                is SyncServer.State.Waiting -> {
                    QrCode(s.invite.toQrText(), Modifier.size(320.dp))
                    Text("Escanea este código con el móvil", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "En la app del móvil: Ajustes > Sincronizar con el PC.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Para comprobar la conexión a mano si algo falla.
                    Text(
                        s.invite.hosts.joinToString("  ·  ") { "$it:${s.invite.port}" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is SyncServer.State.Busy -> {
                    CircularProgressIndicator()
                    Text("Sincronizando con ${s.device}", style = MaterialTheme.typography.titleMedium)
                    Text(s.detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("No cierres esta página hasta que termine.", style = MaterialTheme.typography.bodySmall)
                }
                is SyncServer.State.Done -> {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(56.dp),
                    )
                    Text("Sincronizado con ${s.device}", style = MaterialTheme.typography.titleMedium)
                    Text(s.summary.toString(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = server::restart) {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Sincronizar otra vez")
                    }
                }
                is SyncServer.State.Failed -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = server::restart) { Text("Reintentar") }
                }
            }
        }
        SettingsHint(
            "El PC y el móvil tienen que estar en la misma wifi. Cada uno recibe las canciones " +
                    "descargadas con Eleuthera que le falten (el archivo tal cual, sin volver a " +
                    "bajarlo de YouTube) y las playlists se juntan. No se borra nada."
        )
        SettingsHint(
            "La primera vez, Windows puede preguntar si permites que la app use la red: " +
                    "acepta para redes privadas."
        )
    }
}

/** Un QR en negro sobre blanco (con su margen), para que cualquier cámara lo lea bien. */
@Composable
private fun QrCode(text: String, modifier: Modifier) {
    val matrix: BitMatrix = remember(text) {
        QRCodeWriter().encode(
            text,
            BarcodeFormat.QR_CODE,
            0,
            0,
            // Corrección L: menos módulos, cuadros más grandes y más fácil de leer desde una
            // pantalla (no hay manchas ni roturas que corregir). Margen de 4, el que pide el estándar.
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 4),
        )
    }
    Box(modifier.background(Color.White, RoundedCornerShape(12.dp))) {
        Canvas(Modifier.fillMaxWidth().height(320.dp)) {
            // Cada módulo con un número entero de píxeles: con tamaños fraccionarios unos cuadros
            // salen más gordos que otros y a la cámara le cuesta más.
            val cell = minOf(size.width / matrix.width, size.height / matrix.height).toInt().coerceAtLeast(1).toFloat()
            val ox = ((size.width - cell * matrix.width) / 2).toInt().toFloat()
            val oy = ((size.height - cell * matrix.height) / 2).toInt().toFloat()
            for (y in 0 until matrix.height) {
                for (x in 0 until matrix.width) {
                    if (matrix[x, y]) {
                        drawRect(Color.Black, Offset(ox + x * cell, oy + y * cell), Size(cell, cell))
                    }
                }
            }
        }
    }
}