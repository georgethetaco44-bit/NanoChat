package dev.nanochat.security

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private fun resolveAllowedAuthenticators(manager: BiometricManager): Int? {
    val candidates = intArrayOf(
        BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
        BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL,
        BiometricManager.Authenticators.DEVICE_CREDENTIAL,
    )
    for (authenticators in candidates) {
        if (manager.canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS) {
            return authenticators
        }
    }
    return null
}

fun canAuthenticate(context: Context): Boolean {
    val manager = context.getSystemService(BiometricManager::class.java) ?: return false
    return resolveAllowedAuthenticators(manager) != null
}

fun authenticate(
    context: Context,
    title: String = "Unlock NanoChat",
    subtitle: String = "Verify your identity to access your private chats",
    onSuccess: () -> Unit,
    onFailure: (String) -> Unit,
) {
    val manager = context.getSystemService(BiometricManager::class.java)
    val authenticators = manager?.let(::resolveAllowedAuthenticators)
    if (authenticators == null) {
        onFailure("No device lock or biometrics configured.")
        return
    }
    try {
        // DEVICE_CREDENTIAL is always included above, so negative button must NOT be set.
        val prompt = BiometricPrompt.Builder(context)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(authenticators)
            .build()
        val cancellationSignal = CancellationSignal()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                onSuccess()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                val msg = errString?.toString()?.takeIf { it.isNotBlank() }
                    ?: "Authentication canceled or failed."
                onFailure(msg)
            }
        }
        prompt.authenticate(cancellationSignal, context.mainExecutor, callback)
    } catch (e: Exception) {
        onFailure(e.message?.takeIf { it.isNotBlank() } ?: "Biometric authentication unavailable.")
    }
}

/**
 * Tracks foreground session authentication state and handles transient lock suppression
 * (e.g. while launching system file pickers or camera capture intents).
 */
class BiometricLockController {
    private val _isLocked = MutableStateFlow(false)
    val isLocked: StateFlow<Boolean> = _isLocked.asStateFlow()

    private var sessionAuthenticated = false
    private var suppressOnce = false

    fun suppressNextLock() {
        suppressOnce = true
    }

    fun onAppStarted(enabled: Boolean) {
        val suppressed = suppressOnce
        suppressOnce = false
        if (!enabled) {
            sessionAuthenticated = false
            _isLocked.value = false
            return
        }
        if (!suppressed && !sessionAuthenticated) {
            _isLocked.value = true
        }
    }

    fun onAppStopped(enabled: Boolean, isChangingConfigurations: Boolean) {
        if (enabled && !isChangingConfigurations && !suppressOnce) {
            sessionAuthenticated = false
            _isLocked.value = true
        }
    }

    fun onSettingChanged(enabled: Boolean) {
        if (!enabled) {
            suppressOnce = false
            sessionAuthenticated = false
            _isLocked.value = false
        } else if (!_isLocked.value) {
            sessionAuthenticated = true
        }
    }

    fun unlock() {
        sessionAuthenticated = true
        _isLocked.value = false
    }
}

@Composable
fun BiometricLockScreen(
    onUnlockClick: () -> Unit,
    errorMessage: String? = null,
    modifier: Modifier = Modifier,
    autoPrompt: Boolean = false,
) {
    val latestOnUnlock by rememberUpdatedState(onUnlockClick)
    LaunchedEffect(autoPrompt) {
        if (autoPrompt) latestOnUnlock()
    }

    Surface(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            },
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.Lock,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = "NanoChat is locked",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Verify your identity to access your private chats.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!errorMessage.isNullOrBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center,
                )
            }
            Spacer(Modifier.height(24.dp))
            FilledTonalButton(onClick = onUnlockClick) {
                Text("Unlock")
            }
        }
    }
}
