package me.kavishdevar.librepods.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.billing.BillingManager
import me.kavishdevar.librepods.database.app.AppSettingsEntity
import me.kavishdevar.librepods.database.app.AppStateEntity
import me.kavishdevar.librepods.findmy.CaseChargingSoundsController
import me.kavishdevar.librepods.repository.AppDataRepository
import me.kavishdevar.librepods.services.LibrePodsAccessibilityService
import me.kavishdevar.librepods.utils.XposedState

data class AppUiState(
    val state: AppStateEntity = AppStateEntity(),
    val settings: AppSettingsEntity = AppSettingsEntity(),

    val accessibilityServiceAvailable: Boolean = false,
    val vendorIdHook: Boolean = false,
    val isPremium: Boolean = false,

    val showResetDialog: Boolean = false,
)

class AppSettingsViewModel(
    private val appDataRepository: AppDataRepository,
) : ViewModel() {

    init {
        XposedState.refreshRemotePrefs()
    }

    private var _showResetDialog = MutableStateFlow(false)

    private val appData = combine(
        appDataRepository.state,
        appDataRepository.settings
    ) { appState, appSettings ->
        Pair(appState, appSettings)
    }

    private val extras = combine(
        XposedState.vendorIdHookFlow,
        LibrePodsAccessibilityService.instance,
    ) { vendorIdHookEnabled, accessibilityService ->
        Pair(vendorIdHookEnabled, accessibilityService)
    }

    val uiState = combine(
        appData,
        BillingManager.provider.isPremium,
        extras,
        _showResetDialog
    ) { (state, settings), isPremium, (vendorIdHookEnabled, accessibilityService), _showResetDialog ->
        AppUiState(
            state = state,
            settings = settings,
            isPremium = isPremium,
            vendorIdHook = vendorIdHookEnabled,
            accessibilityServiceAvailable = accessibilityService != null,
            showResetDialog = _showResetDialog
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        AppUiState(
            state = appDataRepository.state.value,
            settings = appDataRepository.settings.value,
            isPremium = BillingManager.provider.isPremium.value,
            vendorIdHook = XposedState.isVendorIdHookEnabled,
            accessibilityServiceAvailable = LibrePodsAccessibilityService.instance.value != null,
            showResetDialog = _showResetDialog.value
        )
    )

    fun updateSettings(
        transform: (AppSettingsEntity) -> AppSettingsEntity
    ) = appDataRepository.updateSettings(transform)

    fun updateState(
        transform: (AppStateEntity) -> AppStateEntity
    ) = appDataRepository.updateState(transform)

    fun setVendorIdHook(enabled: Boolean) {
        XposedState.setVendorIdHook(enabled)
        LibrePodsApplication.instance?.let { app ->
            app.ownerKeepAliveManager.refreshPrerequisites()
            CaseChargingSoundsController.getInstance(app).refreshPrerequisites()
        }
    }

    fun showResetDialog() {
        _showResetDialog.value = true
    }

    fun resetDialogDismissed() {
        _showResetDialog.value = false
    }

    fun resetAppSettings(onComplete: () -> Unit = {}) {
        appDataRepository.resetAppSettings()
        _showResetDialog.value = false
        onComplete()
    }
}
