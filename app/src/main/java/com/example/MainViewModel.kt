package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface NativePopupState {
    data class PermissionDenied(
        val title: String,
        val message: String,
        val openNotificationSettings: Boolean = false
    ) : NativePopupState

    data class LoadError(
        val message: String
    ) : NativePopupState

    data object NoInternet : NativePopupState

    data class WebAlert(
        val title: String,
        val message: String,
        val isConfirm: Boolean = false
    ) : NativePopupState
}

data class AppUiState(
    val hasMicPermission: Boolean = false,
    val hasLocationPermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val isInVoiceCall: Boolean = false,
    val isPageLoading: Boolean = true,
    val activePopup: NativePopupState? = null
)

class MainViewModel : ViewModel() {
    private val _uiState = MutableStateFlow(AppUiState())
    val uiState: StateFlow<AppUiState> = _uiState.asStateFlow()

    fun refreshPermissions(context: Context) {
        val mic = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val fineLoc = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseLoc = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val notif = GagehNotificationEngine.hasNotificationPermission(context)

        _uiState.update {
            it.copy(
                hasMicPermission = mic,
                hasLocationPermission = fineLoc || coarseLoc,
                hasNotificationPermission = notif
            )
        }
    }

    fun setInVoiceCall(inCall: Boolean) {
        _uiState.update { it.copy(isInVoiceCall = inCall) }
    }

    fun setPageLoading(loading: Boolean) {
        _uiState.update { it.copy(isPageLoading = loading) }
    }

    fun showPopup(popup: NativePopupState) {
        _uiState.update { it.copy(activePopup = popup) }
    }

    fun dismissPopup() {
        _uiState.update { it.copy(activePopup = null) }
    }
}
