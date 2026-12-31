package me.kavishdevar.librepods.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider

object XposedState {
    const val VENDOR_ID_HOOK_KEY = "vendor_id_hook"

    var isAvailable: Boolean = false
    var bluetoothScopeEnabled: Boolean = false

    private val _vendorIdHook = MutableStateFlow(false)
    val vendorIdHookFlow: StateFlow<Boolean> = _vendorIdHook.asStateFlow()

    @Volatile
    private var initialized: Boolean = false

    val isVendorIdHookEnabled: Boolean
        get() {
            if (!initialized) refreshRemotePrefs()
            return _vendorIdHook.value
        }

    fun refreshRemotePrefs() {
        runCatching {
            val pref = XposedRemotePrefProvider.create()
            _vendorIdHook.value = pref.getBoolean(VENDOR_ID_HOOK_KEY, false)
            initialized = true
        }
    }

    fun setVendorIdHook(enabled: Boolean) {
        runCatching {
            XposedRemotePrefProvider.create().putBoolean(VENDOR_ID_HOOK_KEY, enabled)
        }
        initialized = true
        _vendorIdHook.value = enabled
    }
}
