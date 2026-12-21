package org.thegraveyard.shellock

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import org.thegraveyard.shellock.vault.Authenticator
import org.thegraveyard.shellock.vault.VaultException

/** System prompts for code that outlives the activity. Main thread only. */
class ActivityGateway : Authenticator {
    private var activity: AppCompatActivity? = null
    private var permissionLauncher: ActivityResultLauncher<String>? = null
    private var permissionAnswer: CancellableContinuation<Boolean>? = null
    private var permissionsLauncher: ActivityResultLauncher<Array<String>>? = null
    private var permissionsAnswer: CancellableContinuation<Map<String, Boolean>>? = null
    private var authentication: CancellableContinuation<Cipher>? = null

    /** Call from `onCreate`, before the activity starts. */
    fun attach(activity: AppCompatActivity) {
        this.activity = activity
        permissionLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionAnswer?.resume(granted)
            permissionAnswer = null
        }
        permissionsLauncher = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            permissionsAnswer?.resume(granted)
            permissionsAnswer = null
        }
    }

    fun detach(activity: AppCompatActivity) {
        if (this.activity !== activity) return
        this.activity = null
        permissionLauncher = null
        // Nobody is left to answer.
        permissionAnswer?.resume(false)
        permissionAnswer = null
        permissionsLauncher = null
        permissionsAnswer?.resume(emptyMap())
        permissionsAnswer = null
        authentication?.resumeWithException(VaultException.Cancelled())
        authentication = null
    }

    fun hasPermission(permission: String): Boolean {
        val context = activity ?: return false
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun requestPermission(permission: String): Boolean {
        if (hasPermission(permission)) return true
        val launcher = permissionLauncher ?: return false
        if (permissionAnswer != null) return false
        return suspendCancellableCoroutine {
            permissionAnswer = it
            it.invokeOnCancellation { permissionAnswer = null }
            launcher.launch(permission)
        }
    }

    /**
     * Precise location, which Android requires for the name of the Wi-Fi network. It is asked for
     * together with approximate location, as Android 12 and later want.
     */
    suspend fun requestLocation(): Boolean {
        val precise = Manifest.permission.ACCESS_FINE_LOCATION
        if (hasPermission(precise)) return true
        val launcher = permissionsLauncher ?: return false
        if (permissionsAnswer != null) return false
        val granted = suspendCancellableCoroutine {
            permissionsAnswer = it
            it.invokeOnCancellation { permissionsAnswer = null }
            launcher.launch(arrayOf(precise, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        return granted[precise] == true
    }

    override suspend fun awaitReady() {
        val lifecycle = activity?.lifecycle ?: throw VaultException.Cancelled()
        val state = lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.STARTED) || it == Lifecycle.State.DESTROYED }
        if (state == Lifecycle.State.DESTROYED) throw VaultException.Cancelled()
    }

    override suspend fun authenticate(title: String, cipher: Cipher): Cipher {
        val activity = activity ?: throw VaultException.Cancelled()
        // BiometricPrompt would silently do nothing, and never answer.
        if (activity.supportFragmentManager.isStateSaved) throw VaultException.Cancelled()
        return suspendCancellableCoroutine { continuation ->
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val unlocked = result.cryptoObject?.cipher
                    finish { if (unlocked != null) resume(unlocked) else resumeWithException(VaultException.Cancelled()) }
                }

                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    val error = when (code) {
                        BiometricPrompt.ERROR_USER_CANCELED,
                        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                        BiometricPrompt.ERROR_CANCELED,
                        -> VaultException.Cancelled()

                        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> VaultException.NoScreenLock()

                        else -> VaultException.Failed(message.toString())
                    }
                    finish { resumeWithException(error) }
                }

                private fun finish(answer: CancellableContinuation<Cipher>.() -> Unit) {
                    if (authentication === continuation) authentication = null
                    if (continuation.isActive) continuation.answer()
                }
            }
            val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), callback)
            val info = BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                .setConfirmationRequired(false)
                .build()
            authentication = continuation
            continuation.invokeOnCancellation { prompt.cancelAuthentication() }
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        }
    }
}
