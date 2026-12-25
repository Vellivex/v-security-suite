package com.vellivex.messenger

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** One prompt owner per Activity. An in-flight unlock is never restored after recreation. */
internal class MessengerBiometricUnlock(private val activity: FragmentActivity, namespace: String = "primary") {
    private val store = MessengerAppLockStore(activity.applicationContext, namespace)
    private val keyAlias = store.biometricKeyAlias
    private val manager = BiometricManager.from(activity)
    private var pending: Request? = null

    private class Request(
        val cipher: Cipher,
        val success: () -> Unit,
        val error: (String) -> Unit,
    )

    private val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                val request = pending ?: return
                val cipher = result.cryptoObject?.cipher ?: return
                if (cipher !== request.cipher) return
                pending = null
                if (!activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) ||
                    !store.enabled || !store.biometricEnabled) return

                // The KeyStore authorizes this exact cipher once for this biometric match.
                // Performing the operation ensures a prompt callback alone cannot unlock chats.
                val authorized = keyOperation { cipher.doFinal("Vellivex Messenger app unlock".toByteArray()) }
                if (authorized != null) request.success() else request.error(USE_PIN)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                val request = pending ?: return
                pending = null
                request.error(USE_PIN)
            }
        })

    fun available(): Boolean = try {
        manager.canAuthenticate(STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: RuntimeException) {
        false
    }

    /** Called only in settings after confirming the Messenger PIN. Never provision keys on unlock. */
    fun prepareAfterPinVerification(): Boolean {
        if (!available()) return false
        return keyOperation {
            val spec = KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true)
            if (Build.VERSION.SDK_INT >= 30) {
                spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            }
            // On API 26–29 the default is per-use biometric authentication.
            // Prefer stronger isolation for this infrequent, per-use key.
            // Do not change any existing data key or use StrongBox for bulk files.
            if (Build.VERSION.SDK_INT >= 28 && activity.packageManager.hasSystemFeature(
                    android.content.pm.PackageManager.FEATURE_STRONGBOX_KEYSTORE)) {
                generateWithStrongBox(spec)
            } else generate(spec)
        } != null
    }

    private fun generate(spec: KeyGenParameterSpec.Builder): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(spec.build())
        return generator.generateKey()
    }

    @androidx.annotation.RequiresApi(28)
    private fun generateWithStrongBox(spec: KeyGenParameterSpec.Builder): SecretKey = try {
        generate(spec.setIsStrongBoxBacked(true))
    } catch (_: android.security.keystore.StrongBoxUnavailableException) {
        // Only availability can trigger fallback. Retain every biometric constraint.
        generate(spec.setIsStrongBoxBacked(false))
    }

    fun unlock(onSuccess: () -> Unit, onError: (String) -> Unit) {
        if (pending != null) return
        if (!store.enabled || !store.biometricEnabled || !available()) {
            onError(USE_PIN)
            return
        }
        val cipher = keyOperation {
            val key = keyStore().getKey(keyAlias, null) as? SecretKey ?: return@keyOperation null
            Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        }
        if (cipher == null) {
            onError("Enter your Messenger PIN. To restore biometric unlock, turn it off and on in App Lock.")
            return
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Vellivex Messenger")
            .setAllowedAuthenticators(STRONG)
            .setNegativeButtonText("Use Messenger PIN")
            .build()
        pending = Request(cipher, onSuccess, onError)
        try {
            prompt.authenticate(info, BiometricPrompt.CryptoObject(cipher))
        } catch (_: RuntimeException) {
            pending = null
            onError(USE_PIN)
        }
    }

    fun cancel() {
        if (pending == null) return
        pending = null
        prompt.cancelAuthentication()
    }

    fun clear() {
        keyOperation { keyStore().deleteEntry(keyAlias) }
    }

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private inline fun <T> keyOperation(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        // All provider failures leave the Messenger PIN gate in place.
        null
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val STRONG = BiometricManager.Authenticators.BIOMETRIC_STRONG
        const val USE_PIN = "Enter your Messenger PIN to unlock."
    }
}
