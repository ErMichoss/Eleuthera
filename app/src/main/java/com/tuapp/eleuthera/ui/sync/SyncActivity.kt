package com.tuapp.eleuthera.ui.sync

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import com.tuapp.eleuthera.data.sync.SyncClient
import com.tuapp.eleuthera.ui.settings.ThemeViewModel
import com.tuapp.eleuthera.ui.theme.AppButton
import com.tuapp.eleuthera.ui.theme.AppTheme
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.Executors

/**
 * Ajustes > Sincronizar con el PC. Se lee el QR que muestra el PC (Ajustes > Sincronizar con
 * el móvil) y, ya conectados por la wifi, cada uno recibe lo que le falta del otro.
 */
@AndroidEntryPoint
class SyncActivity : ComponentActivity() {
    private val viewModel: SyncViewModel by viewModels()
    private val themeViewModel: ThemeViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Que no se apague la pantalla a mitad de sincronizar.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            val theme by themeViewModel.config.collectAsState()
            AppTheme(config = theme) {
                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("Sincronizar con el PC") },
                            navigationIcon = {
                                IconButton(onClick = ::finish) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Volver")
                                }
                            },
                        )
                    },
                ) { padding ->
                    SyncContent(viewModel, Modifier.padding(padding).fillMaxSize())
                }
            }
        }
    }
}

@Composable
private fun SyncContent(vm: SyncViewModel, modifier: Modifier) {
    val state by vm.state.collectAsState()
    Column(
        modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        when (val s = state) {
            SyncViewModel.UiState.Scanning -> {
                Text(
                    "En el PC, abre Ajustes > Sincronizar con el móvil y apunta la cámara al código.",
                    textAlign = TextAlign.Center,
                )
                CameraPermission {
                    QrScanner(
                        onQr = vm::onQr,
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)),
                    )
                }
                Text(
                    "Los dos tenéis que estar en la misma wifi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is SyncViewModel.UiState.Working -> {
                Spacer(Modifier.height(32.dp))
                when (val p = s.progress) {
                    SyncClient.Progress.Connecting -> {
                        CircularProgressIndicator()
                        Text("Conectando con ${s.pc}…")
                    }
                    is SyncClient.Progress.Working -> {
                        Text(p.step, style = MaterialTheme.typography.titleMedium)
                        if (p.total > 1) {
                            LinearProgressIndicator(
                                progress = { p.done.toFloat() / p.total },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Text("${p.done} de ${p.total}")
                        } else {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        if (p.current.isNotBlank()) {
                            Text(p.current, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                        }
                    }
                }
                Text(
                    "Deja esta pantalla abierta hasta que termine.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is SyncViewModel.UiState.Done -> {
                Spacer(Modifier.height(32.dp))
                Icon(
                    Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(64.dp),
                )
                Text("Sincronizado con ${s.pc}", style = MaterialTheme.typography.titleMedium)
                Text(s.summary.toString(), textAlign = TextAlign.Center)
                AppButton(onClick = vm::scanAgain) { Text("Sincronizar otra vez") }
            }
            is SyncViewModel.UiState.Failed -> {
                Spacer(Modifier.height(32.dp))
                Text(s.message, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
                AppButton(onClick = vm::scanAgain) { Text("Volver a escanear") }
            }
        }
    }
}

/** Pide el permiso de cámara y, cuando lo hay, muestra [content]. */
@Composable
private fun CameraPermission(content: @Composable () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }

    if (granted) {
        content()
    } else {
        Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Hace falta la cámara para leer el código.", textAlign = TextAlign.Center)
                AppButton(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Permitir cámara") }
            }
        }
    }
}

/**
 * Vista de la cámara trasera que busca códigos QR con ZXing. [onQr] recibe el texto de cada
 * código; si devuelve true se deja de analizar.
 */
@Composable
private fun QrScanner(onQr: (String) -> Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { executor.shutdown() } }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            val previewView = PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
            val providerFuture = ProcessCameraProvider.getInstance(ctx)
            providerFuture.addListener({
                val provider = providerFuture.get()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    // Por defecto analiza a 640x480: poco para un QR denso fotografiado de una
                    // pantalla. A 1280x720 cada cuadro del código tiene píxeles de sobra.
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    android.util.Size(1280, 720),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                                ),
                            )
                            .build(),
                    )
                    .build()
                val reader = MultiFormatReader().apply {
                    setHints(
                        mapOf(
                            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                            DecodeHintType.TRY_HARDER to true,
                        ),
                    )
                }
                var finished = false
                analysis.setAnalyzer(executor) { image ->
                    if (!finished) {
                        decode(reader, image)?.let { text ->
                            previewView.post { if (!finished && onQr(text)) finished = true }
                        }
                    }
                    image.close()
                }
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            }, ContextCompat.getMainExecutor(context))
            previewView
        },
    )
}

/** Busca un QR en el canal de luminancia (Y) de la imagen de la cámara. */
private fun decode(reader: MultiFormatReader, image: ImageProxy): String? {
    val plane = image.planes[0]
    val buffer = plane.buffer.apply { rewind() }
    val data = ByteArray(buffer.remaining()).also { buffer.get(it) }
    val source = PlanarYUVLuminanceSource(
        data, plane.rowStride, image.height, 0, 0, image.width, image.height, false,
    )
    // Primero el binarizador normal; si no, el global, que va mejor con el brillo de un
    // monitor y el moiré. Y por último en negativo (por si el tema invierte los colores).
    val attempts = listOf(
        { BinaryBitmap(HybridBinarizer(source)) },
        { BinaryBitmap(GlobalHistogramBinarizer(source)) },
        { BinaryBitmap(HybridBinarizer(source.invert())) },
    )
    for (bitmap in attempts) {
        try {
            return reader.decodeWithState(bitmap()).text
        } catch (e: NotFoundException) {
            // probar el siguiente
        } catch (e: Exception) {
            // probar el siguiente
        } finally {
            reader.reset()
        }
    }
    return null
}