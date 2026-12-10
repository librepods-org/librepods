package me.kavishdevar.librepods.utils

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.widget.ImageView
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "LibrePodsHook"

const val HFP_XAPL_FIX_PREF = "hfp_xapl_fix"
const val ACTION_DISPATCH_MEDIA_KEY = "me.kavishdevar.librepods.DISPATCH_MEDIA_KEY"
const val EXTRA_MEDIA_KEY_CODE = "keyCode"
private const val LIBREPODS_PACKAGE = "me.kavishdevar.librepods"
private val ALLOWED_MEDIA_KEY_CODES = setOf(
    KeyEvent.KEYCODE_MEDIA_PLAY,
    KeyEvent.KEYCODE_MEDIA_PAUSE,
    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    KeyEvent.KEYCODE_MEDIA_NEXT,
    KeyEvent.KEYCODE_MEDIA_PREVIOUS
)
private const val XAPL_RESPONSE_PREFIX = "+XAPL=iPhone,"
private const val XAPL_RESPONSE_NO_FEATURES = "+XAPL=iPhone,0"

@SuppressLint("DiscouragedApi", "PrivateApi")
class KotlinModule: XposedModule() {
    private val mediaKeyBridgeRegistered = AtomicBoolean(false)

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "module initialized at :: ${param.processName}")
        log(Log.INFO, TAG, "framework: $frameworkName($frameworkVersionCode) API $apiVersion")
    }

    @SuppressLint("UnsafeDynamicallyLoadedCode")
    override fun onPackageLoaded(param: PackageLoadedParam) {
        log(Log.INFO, TAG, "onPackageLoaded :: ${param.packageName}")

        if (param.packageName == "com.google.android.bluetooth" || param.packageName == "com.android.bluetooth") {
            if (param.isFirstPackage) {
                hookHfpXaplResponse(param)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) hookMediaKeyBridge(param)
            }
            log(Log.INFO, TAG, "Bluetooth app detected, hooking l2c_fcr_chk_chan_modes")
            try {
                if (param.isFirstPackage) {
                    val abi = android.os.Build.SUPPORTED_ABIS.first()
                    val soName = "libfluoride_hooks.so"

                    val candidates = buildList {
                        add("${moduleApplicationInfo.sourceDir}!/lib/$abi/$soName")

                        moduleApplicationInfo.splitSourceDirs?.forEach { split ->
                            add("$split!/lib/$abi/$soName")
                        }
                    }

                    var loaded = false

                    for (path in candidates) {
                        try {
                            log(Log.INFO, TAG, "Trying to load native lib from $path")
                            System.load(path)
                            log(Log.INFO, TAG, "Loaded native lib from $path")
                            loaded = true
                            break
                        } catch (e: Throwable) {
                            log(Log.WARN, TAG, "Failed to load from $path: ${e.message}")
                        }
                    }

                    if (!loaded) {
                        log(Log.ERROR, TAG, "Could not load $soName from base or splits")
                        return
                    }

                    val remotePrefValue = getRemotePreferences("me.kavishdevar.librepods").getBoolean("vendor_id_hook", false)
                    log(Log.INFO, TAG, "sdp hook enabled (remote pref): $remotePrefValue")
                    NativeBridge.setSdpHook(remotePrefValue)
                    log(Log.INFO, TAG, "Native library loaded successfully")
                }
            } catch (e: Exception) {
                log(Log.ERROR, TAG, "Failed to load native library: ${e.message}")
            }
        }

        if (param.packageName == "com.google.android.settings") {
            hookSettingsController(param, "com.google.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }

        if (param.packageName == "com.android.settings") {
            hookSettingsController(param, "com.android.settings.bluetooth.AdvancedBluetoothDetailsHeaderController")
        }
    }

    /**
     * Android 17 audio hardening: MediaSessionService only gives the target player While-In-Use
     * FGS privileges when the app dispatching KEYCODE_MEDIA_PLAY may start WIU FGS itself. A
     * background LibrePods can't, so players it resumes start their playback FGS without WIU and
     * audioserver silently mutes them (opControlAudio).
     *
     * The persistent Bluetooth process (UID 1002) does pass that check, as it does for AVRCP, so
     * LibrePods sends its media keys here. The sender is verified with
     * BroadcastReceiver.getSentFromPackage() (API 34+), which the system fills in.
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun hookMediaKeyBridge(param: PackageLoadedParam) {
        try {
            val adapterAppClass = Class.forName(
                "com.android.bluetooth.btservice.AdapterApp", false, param.defaultClassLoader
            )
            hook(adapterAppClass.getDeclaredMethod("onCreate")).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application ?: return@intercept result
                if (mediaKeyBridgeRegistered.compareAndSet(false, true)) {
                    app.registerReceiver(
                        MediaKeyBridgeReceiver(),
                        IntentFilter(ACTION_DISPATCH_MEDIA_KEY),
                        Context.RECEIVER_EXPORTED
                    )
                    log(Log.INFO, TAG, "media key bridge registered in ${param.packageName}")
                }
                result
            }
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "media key bridge: failed to hook AdapterApp.onCreate: $e")
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private inner class MediaKeyBridgeReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (sentFromPackage != LIBREPODS_PACKAGE) {
                log(Log.WARN, TAG, "media key bridge rejected sender $sentFromPackage")
                return
            }
            val keyCode = intent.getIntExtra(EXTRA_MEDIA_KEY_CODE, -1)
            if (keyCode !in ALLOWED_MEDIA_KEY_CODES) {
                log(Log.WARN, TAG, "media key bridge rejected keyCode $keyCode")
                return
            }
            val audioManager = context.getSystemService(AudioManager::class.java) ?: return
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            resultCode = Activity.RESULT_OK
        }
    }

    /**
     * AirPods firmware 9A348 and newer answer AOSP's hardcoded `+XAPL=iPhone,2` (bit 1 = "host
     * accepts battery reports") with an `AT+IPHONEACCEV=...` that has no trailing CR. AOSP's AT
     * parser buffers until CR, never replies OK, and the AirPods drop the HFP RFCOMM link ~10 s
     * later and retry forever (librepods-org/librepods#782).
     *
     * Advertising no XAPL features (`+XAPL=iPhone,0`) keeps the AirPods from sending
     * IPHONEACCEV at all. Battery levels still arrive over AACP.
     */
    private fun hookHfpXaplResponse(param: PackageLoadedParam) {
        try {
            val nativeInterface = Class.forName(
                "com.android.bluetooth.hfp.HeadsetNativeInterface", false, param.defaultClassLoader
            )
            // atResponseString(BluetoothDevice, String) and, in case R8 inlined that wrapper into
            // its callers, atResponseStringNative(String, byte[]).
            val candidates = nativeInterface.declaredMethods.filter { method ->
                method.name.startsWith("atResponseString") &&
                    method.parameterTypes.contains(String::class.java)
            }
            val targets = candidates.filter { it.name == "atResponseString" }.ifEmpty { candidates }
            if (targets.isEmpty()) {
                log(
                    Log.ERROR, TAG,
                    "HFP XAPL fix: no atResponseString* in HeadsetNativeInterface, found: " +
                        nativeInterface.declaredMethods.joinToString { it.name }
                )
                return
            }
            val prefs = getRemotePreferences("me.kavishdevar.librepods")
            for (method in targets) {
                val stringIndex = method.parameterTypes.indexOf(String::class.java)
                hook(method).intercept { chain ->
                    val response = chain.args[stringIndex] as? String
                    if (response == null || !response.startsWith(XAPL_RESPONSE_PREFIX) ||
                        response == XAPL_RESPONSE_NO_FEATURES ||
                        !prefs.getBoolean(HFP_XAPL_FIX_PREF, true)
                    ) {
                        return@intercept chain.proceed()
                    }
                    log(Log.INFO, TAG, "HFP XAPL fix: $response -> $XAPL_RESPONSE_NO_FEATURES")
                    val args = chain.args.toTypedArray()
                    args[stringIndex] = XAPL_RESPONSE_NO_FEATURES
                    chain.proceed(args)
                }
                log(Log.INFO, TAG, "HFP XAPL fix: hooked ${method.name}")
            }
        } catch (e: Throwable) {
            log(Log.ERROR, TAG, "HFP XAPL fix: failed to hook: $e")
        }
    }

    private fun hookSettingsController(param: PackageLoadedParam, className: String) {
        log(Log.INFO, TAG, "Settings app detected, hooking Bluetooth icon handling")
        try {
            val headerControllerClass = Class.forName(className, false, param.defaultClassLoader)
            val updateIconMethod = headerControllerClass.getDeclaredMethod(
                "updateIcon",
                ImageView::class.java,
                String::class.java
            )

            hook(updateIconMethod).intercept { chain ->
                try {
                    log(Log.INFO, TAG, "Bluetooth icon hook called with args: ${chain.args.joinToString(", ")}")
                    val imageView = chain.args[0] as? ImageView
                    val iconUri = chain.args[1] as? String

                    if (imageView == null || iconUri == null) {
                        return@intercept chain.proceed()
                    }

                    val uri = iconUri.toUri()
                    if (!uri.toString().startsWith("android.resource://me.kavishdevar.librepods")) {
                        return@intercept chain.proceed()
                    }

                    log(Log.INFO, TAG, "Handling AirPods icon URI: $uri")

                    Handler(Looper.getMainLooper()).post {
                        try {
                            val context = imageView.context
                            val packageName = uri.authority ?: return@post
                            val packageContext = context.createPackageContext(
                                packageName,
                                Context.CONTEXT_IGNORE_SECURITY
                            )

                            val resPath = uri.pathSegments
                            if (resPath.size >= 2 && resPath[0] == "drawable") {
                                val resourceName = resPath[1]
                                val resourceId = packageContext.resources.getIdentifier(
                                    resourceName, "drawable", packageName
                                )

                                if (resourceId != 0) {
                                    val drawable = packageContext.resources.getDrawable(
                                        resourceId, packageContext.theme
                                    )
                                    imageView.setImageDrawable(drawable)
                                    imageView.alpha = 1.0f
                                    log(Log.INFO, TAG, "Successfully loaded icon from resource: $resourceName")
                                } else {
                                    log(Log.ERROR, TAG, "Resource not found: $resourceName")
                                }
                            }
                        } catch (e: Exception) {
                            log(Log.ERROR, TAG, "Error loading resource from URI $uri: ${e.message}")
                        }
                    }
                    null
                } catch (e: Exception) {
                    log(Log.ERROR, TAG, "Error in Bluetooth icon hook: ${e.message}")
                    chain.proceed()
                }
            }

            log(Log.INFO, TAG, "Successfully hooked updateIcon method in Bluetooth settings")
        } catch (e: Exception) {
            log(Log.ERROR, TAG, "Failed to hook Bluetooth icon handler: ${e.message}")
        }
    }
}


object NativeBridge {
    external fun setSdpHook(enabled: Boolean)
}
