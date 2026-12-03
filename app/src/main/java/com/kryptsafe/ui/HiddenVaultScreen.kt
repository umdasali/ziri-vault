package com.kryptsafe.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.kryptsafe.crypto.CredentialKind
import com.kryptsafe.crypto.CredentialRules
import com.kryptsafe.ui.theme.Canvas
import com.kryptsafe.vault.CredentialClashException
import com.kryptsafe.vault.VaultStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Creates the second vault. It uses the same unlock type as the main vault so both open from the same lock screen:
 * whichever credential is typed decides which vault opens. The two must differ.
 */
@Composable
fun HiddenVaultScreen(store: VaultStore, kind: CredentialKind, onClose: () -> Unit, onCreated: () -> Unit) {
    BackHandler(onBack = onClose)
    var first by remember { mutableStateOf<CharArray?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { first?.fill('0') } }

    Box(Modifier.fillMaxSize().background(Canvas)) {
        AuthScreen(
            mode = if (first == null) AuthMode.CHANGE_NEW else AuthMode.CHANGE_CONFIRM,
            kind = kind, error = error, biometricAvailable = false, busy = busy, showBrand = false, onBack = onClose, onBiometric = {},
            onPin = { pin ->
                error = null
                if (first == null) {
                    val reason = CredentialRules.validate(kind, pin)
                    if (reason != null) error = reason else first = pin.copyOf()
                    pin.fill('0')
                } else if (!pin.contentEquals(first)) {
                    error = "They didn't match. Choose again."; first?.fill('0'); first = null; pin.fill('0')
                } else {
                    busy = true
                    scope.launch {
                        val r = withContext(Dispatchers.Default) { runCatching { store.createHiddenVault(pin) } }
                        busy = false; pin.fill('0')
                        r.onSuccess { onCreated() }.onFailure {
                            error = if (it is CredentialClashException) "That is already used by your main vault. Choose a different one." else "Something went wrong. Nothing was created."
                            first?.fill('0'); first = null
                        }
                    }
                }
            },
        )
    }
}
