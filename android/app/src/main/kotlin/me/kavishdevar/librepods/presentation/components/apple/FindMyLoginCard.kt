/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.components.apple

import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.debug.PythonFindMyCloudImporter
import me.kavishdevar.librepods.findmy.FindMyAccountManager
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import org.json.JSONArray
import org.json.JSONObject

/** The step the user is currently on; only this step is shown. */
internal enum class FindMyLoginStep { ACCOUNT, TWO_FACTOR, RECOVER_KEYS }

private const val TWO_FACTOR_CODE_LENGTH = 6

/**
 * Three-step iCloud Find My sign-in & BeaconStore key recovery flow:
 * 1. Apple Account sign-in
 * 2. Two-factor authentication (2FA)
 * 3. iCloud Escrow device passcode recovery for BeaconStore keys
 *
 * Passwords, 2FA codes, and device passcodes are cleared immediately after submission
 * and never written to logs.
 */
@Composable
fun FindMyLoginCard(
    backdrop: Backdrop = rememberLayerBackdrop(),
    onKeysRecovered: () -> Unit = {}
) {
    val context = LocalContext.current
    val importer = remember(context) { PythonFindMyCloudImporter(context) }
    val scope = rememberCoroutineScope()
    val debugMode = LocalDebugMode.current

    var methods by remember { mutableStateOf<List<Triple<Int, String, String?>>>(emptyList()) }
    var selectedMethod by remember { mutableStateOf(0) }
    var requestedMethod by remember { mutableStateOf<Int?>(null) }
    var authenticated by remember { mutableStateOf(false) }
    var escrowDevices by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var selectedRecord by remember { mutableStateOf<String?>(null) }

    var busy by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    var log by remember { mutableStateOf<List<String>>(emptyList()) }

    fun addLog(line: String) {
        log = log + line
    }

    fun setStatus(msg: String?, isError: Boolean = false) {
        statusMessage = msg
        statusIsError = isError
    }

    fun setStatus(@StringRes msg: Int, isError: Boolean = false) = setStatus(context.getString(msg), isError)

    fun runStep(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            try {
                block()
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                setStatus(msg, isError = true)
                addLog("Error: $msg")
            } finally {
                busy = false
            }
        }
    }

    suspend fun loadEscrowDevices() {
        setStatus(R.string.find_my_login_loading_devices)
        addLog("Loading Escrow devices…")
        val body = withContext(Dispatchers.IO) { importer.exportBeacons("", null) }
        addLog(redact(body))
        val json = runCatching { JSONObject(body) }.getOrNull()
        escrowDevices = parseArray(json?.optJSONArray("escrowDevices"))
        if (escrowDevices.isNotEmpty()) {
            selectedRecord = escrowDevices.first().optString("label")
            setStatus(null)
        } else {
            setStatus(
                json?.text("message").orEmpty()
                    .ifBlank { context.getString(R.string.find_my_login_no_devices) },
                isError = true
            )
        }
    }

    suspend fun onAuthenticated() {
        authenticated = true
        methods = emptyList()
        requestedMethod = null
        FindMyAccountManager.saveAccountSnapshot(context, importer)
            .onSuccess { addLog("Account snapshot: $it") }
            .onFailure { addLog("Account snapshot failed: ${it.message}") }
        loadEscrowDevices()
    }

    fun signIn(appleId: String, password: String) {
        setStatus(R.string.find_my_login_signing_in)
        addLog("Signing in…")
        runStep {
            val body = withContext(Dispatchers.IO) { importer.login(appleId, password) }
            addLog("-> ${redact(body)}")
            val json = runCatching { JSONObject(body) }.getOrNull()
            android.util.Log.w(
                "FindMyLogin",
                "login ok=${json?.optBoolean("ok")} status=${json?.optString("status")} code=${json?.optString("code")} msg=${json?.optString("message")}"
            )
            if (json?.optBoolean("ok") == true) {
                val status = json.optString("status")
                methods = parseMethods(json.optJSONArray("methods"))
                selectedMethod = methods.firstOrNull()?.first ?: 0
                when {
                    status == "authenticated" -> onAuthenticated()
                    methods.isNotEmpty() -> setStatus(null)
                    else -> setStatus(context.getString(R.string.find_my_login_unexpected_status, status), isError = true)
                }
            } else {
                val rawErr = json?.text("message").orEmpty()
                    .ifBlank { context.getString(R.string.find_my_login_failed) }
                val formatted = if (rawErr.contains("ec=-20970") && rawErr.contains("beforePassword=True")) {
                    context.getString(R.string.find_my_login_account_rejected) + "\n\n" + rawErr
                } else {
                    rawErr
                }
                setStatus(formatted, isError = true)
            }
        }
    }

    fun requestCode() {
        val method = selectedMethod
        setStatus(R.string.find_my_login_requesting_code)
        addLog("Requesting 2FA code for #$method…")
        runStep {
            val body = withContext(Dispatchers.IO) { importer.request2fa(method) }
            addLog(body)
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (json?.optBoolean("ok") == true) {
                requestedMethod = method
                setStatus(null)
            } else {
                setStatus(
                    json?.text("message").orEmpty()
                        .ifBlank { context.getString(R.string.find_my_login_code_request_failed) },
                    isError = true
                )
            }
        }
    }

    fun submitCode(code: String) {
        val method = requestedMethod ?: selectedMethod
        setStatus(R.string.find_my_login_verifying)
        addLog("Submitting 2FA code for #$method…")
        runStep {
            val body = withContext(Dispatchers.IO) { importer.submit2fa(method, code) }
            addLog(redact(body))
            val json = runCatching { JSONObject(body) }.getOrNull()
            when {
                json?.optBoolean("ok") != true -> setStatus(
                    json?.text("message").orEmpty()
                        .ifBlank { context.getString(R.string.find_my_login_code_failed) },
                    isError = true
                )
                json.optString("status") == "authenticated" -> onAuthenticated()
                else -> {
                    parseMethods(json.optJSONArray("methods")).takeIf { it.isNotEmpty() }?.let { methods = it }
                    setStatus(R.string.find_my_login_code_rejected, isError = true)
                }
            }
        }
    }

    fun recoverKeys(passcode: String) {
        val record = selectedRecord ?: escrowDevices.firstOrNull()?.optString("label")
        setStatus(R.string.find_my_login_recovering)
        addLog("Recovering BeaconStore for ${record?.takeLast(10) ?: "(default)"}…")
        runStep {
            val body = withContext(Dispatchers.IO) { importer.exportBeacons(passcode, record) }
            val json = runCatching { JSONObject(body) }.getOrNull()
            val beacons = json?.optJSONArray("beacons")
            if (json?.optBoolean("ok") == true && beacons != null) {
                addLog("BeaconStore: ${beacons.length()} record(s)")
                val result = FindMyAccountManager.saveRecoveredBeacons(context, importer, beacons)
                result.logs.forEach { addLog(it) }
                if (result.savedKeys) {
                    setStatus(null)
                    onKeysRecovered()
                } else {
                    setStatus(result.error ?: context.getString(R.string.find_my_login_save_failed), isError = true)
                }
            } else {
                addLog(redact(body))
                setStatus(
                    json?.text("message").orEmpty()
                        .ifBlank { context.getString(R.string.find_my_login_recover_failed) },
                    isError = true
                )
            }
        }
    }

    fun startOver() {
        methods = emptyList()
        authenticated = false
        escrowDevices = emptyList()
        selectedRecord = null
        requestedMethod = null
        setStatus(null)
        addLog("Resetting session…")
        runStep {
            addLog(withContext(Dispatchers.IO) { importer.resetSession() })
        }
    }

    FindMyLoginContent(
        step = when {
            authenticated -> FindMyLoginStep.RECOVER_KEYS
            methods.isNotEmpty() -> FindMyLoginStep.TWO_FACTOR
            else -> FindMyLoginStep.ACCOUNT
        },
        busy = busy,
        statusMessage = statusMessage,
        statusIsError = statusIsError,
        methods = methods,
        selectedMethod = selectedMethod,
        codeRequested = requestedMethod != null,
        escrowDevices = escrowDevices,
        selectedRecord = selectedRecord,
        backdrop = backdrop,
        onSignIn = ::signIn,
        onSelectMethod = { selectedMethod = it },
        onRequestCode = ::requestCode,
        onSubmitCode = ::submitCode,
        onSelectRecord = { selectedRecord = it },
        onReloadDevices = { runStep { loadEscrowDevices() } },
        onRecoverKeys = ::recoverKeys,
        onStartOver = ::startOver,
        debugLog = log.takeIf { debugMode },
        onClearLog = { log = emptyList() }
    )
}

/** Stateless layout of the sign-in flow: progress header, status and the current step. */
@Composable
internal fun FindMyLoginContent(
    step: FindMyLoginStep,
    busy: Boolean,
    statusMessage: String?,
    statusIsError: Boolean,
    methods: List<Triple<Int, String, String?>>,
    selectedMethod: Int,
    codeRequested: Boolean,
    escrowDevices: List<JSONObject>,
    selectedRecord: String?,
    backdrop: Backdrop,
    onSignIn: (appleId: String, password: String) -> Unit,
    onSelectMethod: (Int) -> Unit,
    onRequestCode: () -> Unit,
    onSubmitCode: (String) -> Unit,
    onSelectRecord: (String) -> Unit,
    onReloadDevices: () -> Unit,
    onRecoverKeys: (String) -> Unit,
    onStartOver: () -> Unit,
    debugLog: List<String>?,
    onClearLog: () -> Unit
) {
    val content: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            StepHeader(step = step, busy = busy)
            statusMessage?.let { StatusMessage(message = it, isError = statusIsError) }

            when (step) {
                FindMyLoginStep.ACCOUNT -> AccountStep(busy, backdrop, onSignIn)
                FindMyLoginStep.TWO_FACTOR -> TwoFactorStep(
                    busy, methods, selectedMethod, codeRequested, backdrop,
                    onSelectMethod, onRequestCode, onSubmitCode
                )
                FindMyLoginStep.RECOVER_KEYS -> RecoverKeysStep(
                    busy, escrowDevices, selectedRecord, backdrop,
                    onSelectRecord, onReloadDevices, onRecoverKeys
                )
            }

            if (step != FindMyLoginStep.ACCOUNT) {
                StyledButton(
                    onClick = onStartOver,
                    enabled = !busy,
                    backdrop = backdrop,
                    materialButtonStyle = MaterialButtonStyle.Normal,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.find_my_login_start_over),
                        color = appleTextColor(MaterialTheme.colorScheme.onSurface, enabled = !busy)
                    )
                }
            }

            if (debugLog != null) DebugLog(debugLog, backdrop, onClearLog)
        }
    }

    if (LocalDesign.current.system == DesignSystem.Material) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.find_my_login_title),
                style = MaterialTheme.typography.labelMediumEmphasized,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                content()
            }
            Text(
                text = stringResource(R.string.find_my_login_privacy),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }
    } else {
        StyledList(
            title = stringResource(R.string.find_my_login_title),
            description = stringResource(R.string.find_my_login_privacy),
            surfaceColor = Color.Transparent
        ) {
            item { _, _ -> content() }
        }
    }
}

@Composable
private fun StepHeader(step: FindMyLoginStep, busy: Boolean) {
    val total = FindMyLoginStep.entries.size
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.find_my_login_step, step.ordinal + 1, total),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary
        )
        if (isAppleDesign()) {
            AppleStepIndicator(current = step.ordinal, total = total, busy = busy)
        } else if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else {
            val progress by animateFloatAsState((step.ordinal + 1f) / total, label = "loginProgress")
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
        Text(
            text = stringResource(
                when (step) {
                    FindMyLoginStep.ACCOUNT -> R.string.find_my_login_account_title
                    FindMyLoginStep.TWO_FACTOR -> R.string.find_my_login_2fa_title
                    FindMyLoginStep.RECOVER_KEYS -> R.string.find_my_login_recover_title
                }
            ),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = stringResource(
                when (step) {
                    FindMyLoginStep.ACCOUNT -> R.string.find_my_login_account_description
                    FindMyLoginStep.TWO_FACTOR -> R.string.find_my_login_2fa_description
                    FindMyLoginStep.RECOVER_KEYS -> R.string.find_my_login_recover_description
                }
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatusMessage(message: String, isError: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (isError) scheme.errorContainer else scheme.secondaryContainer,
        contentColor = if (isError) scheme.onErrorContainer else scheme.onSecondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite }
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
        )
    }
}

@Composable
private fun AccountStep(
    busy: Boolean,
    backdrop: Backdrop,
    onSignIn: (appleId: String, password: String) -> Unit
) {
    var appleId by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val canSubmit = !busy && appleId.isNotBlank() && password.isNotEmpty()
    val submit = {
        val secret = password
        password = ""
        onSignIn(appleId.trim().lowercase(java.util.Locale.ROOT), secret)
    }

    LoginField(
        value = appleId,
        onValueChange = { appleId = it },
        label = stringResource(R.string.find_my_login_account_field),
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.Username + ContentType.EmailAddress }
    )
    SecretField(
        value = password,
        onValueChange = { password = it },
        label = stringResource(R.string.find_my_login_password_field),
        enabled = !busy,
        onDone = { if (canSubmit) submit() },
        modifier = Modifier.semantics { contentType = ContentType.Password }
    )
    PrimaryButton(
        text = stringResource(R.string.find_my_login_sign_in),
        enabled = canSubmit,
        backdrop = backdrop,
        onClick = submit
    )
}

@Composable
private fun TwoFactorStep(
    busy: Boolean,
    methods: List<Triple<Int, String, String?>>,
    selectedMethod: Int,
    codeRequested: Boolean,
    backdrop: Backdrop,
    onSelectMethod: (Int) -> Unit,
    onRequestCode: () -> Unit,
    onSubmitCode: (String) -> Unit
) {
    var code by remember { mutableStateOf("") }

    Column(modifier = Modifier.selectableGroup()) {
        methods.forEach { (index, type, label) ->
            ChoiceRow(
                title = twoFactorMethodName(type),
                subtitle = label,
                selected = selectedMethod == index,
                enabled = !busy,
                onClick = { onSelectMethod(index) }
            )
        }
    }
    StyledButton(
        onClick = onRequestCode,
        enabled = !busy,
        backdrop = backdrop,
        surfaceColor = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = stringResource(
                if (codeRequested) R.string.find_my_login_resend_code else R.string.find_my_login_send_code
            ),
            color = appleTextColor(MaterialTheme.colorScheme.onSecondaryContainer, enabled = !busy)
        )
    }
    LoginField(
        value = code,
        onValueChange = { input ->
            code = input.filter(Char::isDigit).take(TWO_FACTOR_CODE_LENGTH)
            // The code has a fixed length, so there is nothing left to confirm.
            if (code.length == TWO_FACTOR_CODE_LENGTH && !busy) {
                onSubmitCode(code)
                code = ""
            }
        },
        label = stringResource(R.string.find_my_login_code_field),
        supportingText = stringResource(R.string.find_my_login_code_hint),
        enabled = !busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentType = ContentType.SmsOtpCode }
    )
}

@Composable
private fun RecoverKeysStep(
    busy: Boolean,
    escrowDevices: List<JSONObject>,
    selectedRecord: String?,
    backdrop: Backdrop,
    onSelectRecord: (String) -> Unit,
    onReloadDevices: () -> Unit,
    onRecoverKeys: (String) -> Unit
) {
    if (escrowDevices.isEmpty()) {
        if (!busy) {
            PrimaryButton(
                text = stringResource(R.string.find_my_login_retry_devices),
                enabled = true,
                backdrop = backdrop,
                onClick = onReloadDevices
            )
        }
        return
    }

    var passcode by remember(selectedRecord) { mutableStateOf("") }
    val fallbackName = stringResource(R.string.find_my_login_apple_device)
    val canSubmit = !busy && passcode.isNotBlank()
    val submit = {
        val secret = passcode.trim()
        passcode = ""
        onRecoverKeys(secret)
    }

    Column(modifier = Modifier.selectableGroup()) {
        escrowDevices.forEach { device ->
            val record = device.optString("label")
            ChoiceRow(
                title = device.text("deviceName").ifBlank { fallbackName },
                subtitle = listOf(device.text("deviceModel"), device.text("serial"))
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                    .ifBlank { record.takeLast(12) },
                selected = selectedRecord == record,
                enabled = !busy,
                onClick = { onSelectRecord(record) }
            )
        }
    }
    val selectedName = escrowDevices.firstOrNull { it.optString("label") == selectedRecord }
        ?.text("deviceName").orEmpty().ifBlank { fallbackName }
    SecretField(
        value = passcode,
        onValueChange = { passcode = it },
        label = stringResource(R.string.find_my_login_passcode_field, selectedName),
        enabled = !busy,
        onDone = { if (canSubmit) submit() }
    )
    PrimaryButton(
        text = stringResource(R.string.find_my_login_recover),
        enabled = canSubmit,
        backdrop = backdrop,
        onClick = submit
    )
}

@Composable
private fun twoFactorMethodName(type: String): String = when {
    type.contains("sms", ignoreCase = true) -> stringResource(R.string.find_my_login_method_sms)
    type.contains("trusted", ignoreCase = true) -> stringResource(R.string.find_my_login_method_trusted_device)
    else -> type
}

@Composable
private fun ChoiceRow(
    title: String,
    subtitle: String?,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(MaterialTheme.shapes.medium)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val isApple = isAppleDesign()
        if (!isApple) RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (isApple && selected) {
            Icon(
                imageVector = LocalIcons.current.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun SecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    var visible by remember { mutableStateOf(false) }
    LoginField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        enabled = enabled,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingContent = {
            TextButton(onClick = { visible = !visible }, enabled = enabled) {
                Text(stringResource(if (visible) R.string.find_my_login_hide else R.string.find_my_login_show))
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        modifier = modifier.fillMaxWidth()
    )
}

/** Text field that follows the design system, with the masking and autofill that sign-in needs. */
@Composable
private fun LoginField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    keyboardOptions: KeyboardOptions,
    modifier: Modifier = Modifier,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    supportingText: String? = null,
    trailingContent: (@Composable () -> Unit)? = null
) {
    if (!isAppleDesign()) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            supportingText = supportingText?.let { { Text(it) } },
            singleLine = true,
            enabled = enabled,
            visualTransformation = visualTransformation,
            trailingIcon = trailingContent,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            modifier = modifier
        )
        return
    }

    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyLarge.copy(
                color = scheme.onSurface.copy(alpha = if (enabled) 1f else 0.4f)
            ),
            cursorBrush = SolidColor(scheme.primary),
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            decorationBox = { innerTextField ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .background(scheme.onSurface.copy(alpha = 0.07f), RoundedCornerShape(20.dp))
                        .padding(start = 16.dp, end = if (trailingContent == null) 16.dp else 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        if (value.isNotEmpty()) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Box {
                            if (value.isEmpty()) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            innerTextField()
                        }
                    }
                    trailingContent?.invoke()
                }
            },
            modifier = modifier
        )
        supportingText?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }
    }
}

/** One capsule per step; the current one pulses while a request is running. */
@Composable
private fun AppleStepIndicator(current: Int, total: Int, busy: Boolean) {
    val pulse = if (busy) {
        rememberInfiniteTransition(label = "loginBusy").animateFloat(
            initialValue = 1f,
            targetValue = 0.3f,
            animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
            label = "loginBusyAlpha"
        ).value
    } else {
        1f
    }
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                if (busy) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
            },
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        repeat(total) { index ->
            val color = when {
                index < current -> scheme.primary
                index == current -> scheme.primary.copy(alpha = pulse)
                else -> scheme.onSurface.copy(alpha = 0.12f)
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .background(color, CircleShape)
            )
        }
    }
}

/** The glass button sets no text color, and drops its tint while disabled. */
@Composable
private fun appleTextColor(color: Color, enabled: Boolean): Color = when {
    !isAppleDesign() -> Color.Unspecified
    enabled -> color
    else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
}

@Composable
private fun isAppleDesign(): Boolean = LocalDesign.current.system == DesignSystem.Apple

@Composable
private fun PrimaryButton(text: String, enabled: Boolean, backdrop: Backdrop, onClick: () -> Unit) {
    val design = LocalDesign.current.system
    StyledButton(
        onClick = onClick,
        enabled = enabled,
        backdrop = backdrop,
        surfaceColor = MaterialTheme.colorScheme.primary,
        materialButtonStyle = MaterialButtonStyle.Filled,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            // The Material button picks its own content color, including the disabled one.
            color = when (design) {
                DesignSystem.Material -> Color.Unspecified
                DesignSystem.Apple -> appleTextColor(MaterialTheme.colorScheme.onPrimary, enabled)
                else -> MaterialTheme.colorScheme.onPrimary
            }
        )
    }
}

@Composable
private fun DebugLog(log: List<String>, backdrop: Backdrop, onClear: () -> Unit) {
    StyledButton(
        onClick = onClear,
        backdrop = backdrop,
        materialButtonStyle = MaterialButtonStyle.Outlined,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("Clear Debug Log", style = MaterialTheme.typography.labelSmall)
    }
    SelectionContainer {
        Text(
            text = if (log.isEmpty()) "No steps run yet." else log.joinToString("\n"),
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                lineHeight = 15.sp
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                .padding(8.dp)
                .verticalScroll(rememberScrollState())
        )
    }
}

/** Like optString, but treats JSON null as empty instead of the text "null". */
private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

internal fun parseMethods(array: JSONArray?): List<Triple<Int, String, String?>> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val item = array.optJSONObject(index) ?: return@mapNotNull null
        Triple(
            item.optInt("index", index),
            item.optString("type", "?"),
            item.text("label").takeIf { it.isNotEmpty() }
        )
    }
}

internal fun parseArray(array: JSONArray?): List<JSONObject> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
}

private fun redact(body: String): String = if (body.length <= 400) body else body.take(400) + " …"
