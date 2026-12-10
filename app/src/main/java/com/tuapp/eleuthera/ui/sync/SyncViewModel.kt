package com.tuapp.eleuthera.ui.sync

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tuapp.eleuthera.data.sync.AndroidSyncLibrary
import com.tuapp.eleuthera.data.sync.SyncClient
import com.tuapp.eleuthera.data.sync.SyncInvite
import com.tuapp.eleuthera.data.sync.SyncSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Ajustes > Sincronizar con el PC: leer el QR y sincronizar en los dos sentidos. */
@HiltViewModel
class SyncViewModel @Inject constructor(
    library: AndroidSyncLibrary,
) : ViewModel() {

    sealed interface UiState {
        data object Scanning : UiState
        data class Working(val pc: String, val progress: SyncClient.Progress) : UiState
        data class Done(val pc: String, val summary: SyncSummary) : UiState
        data class Failed(val message: String) : UiState
    }

    private val client = SyncClient(library, deviceName())
    private val _state = MutableStateFlow<UiState>(UiState.Scanning)
    val state: StateFlow<UiState> = _state.asStateFlow()
    private var job: Job? = null

    /** Lo llama el escáner con cada QR leído. Devuelve false si no es un QR de Eleuthera. */
    fun onQr(text: String): Boolean {
        if (_state.value !is UiState.Scanning) return true
        val invite = SyncInvite.parse(text) ?: return false
        _state.value = UiState.Working(invite.deviceName, SyncClient.Progress.Connecting)
        job = viewModelScope.launch {
            _state.value = try {
                val summary = client.run(invite) { p -> _state.value = UiState.Working(invite.deviceName, p) }
                UiState.Done(invite.deviceName, summary)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                UiState.Failed(e.message ?: "No se pudo sincronizar")
            }
        }
        return true
    }

    fun scanAgain() {
        job?.cancel()
        _state.value = UiState.Scanning
    }

    private fun deviceName(): String =
        listOf(Build.MANUFACTURER, Build.MODEL).filter { !it.isNullOrBlank() }.distinct()
            .joinToString(" ").replaceFirstChar { it.uppercase() }.ifBlank { "móvil" }
}
