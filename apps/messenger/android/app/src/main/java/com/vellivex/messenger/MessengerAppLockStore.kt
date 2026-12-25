package com.vellivex.messenger

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal enum class MessengerUnlockResult { Unlocked, Emergency, Decoy, Denied }

/** Per-installation screen lock. The Matrix service can still sync while the UI is locked. */
internal class MessengerAppLockStore(context: Context, namespace: String = "primary") {
    init { require(Regex("[A-Za-z0-9_-]{1,64}").matches(namespace)) }
    private val primaryLock = namespace == "primary"
    private val context = context.applicationContext
    private val record = AtomicFile(File(context.noBackupFilesDir, "messenger-app-lock-$namespace"))
    private val keyAlias = "com.vellivex.messenger.app-lock.$namespace"
    internal val biometricKeyAlias = if (namespace == "primary") BIOMETRIC_KEY else "$BIOMETRIC_KEY.$namespace"

    val enabled: Boolean get() = guarded(onError = true) { read() != null }
    // A changed PIN or a fresh enrolment must not inherit remembered backup access.
    // Only a normally enrolled, authenticated record can identify this lock.
    internal val historyEnrolment: String? get() = guarded<String?>(null) {
        read()?.takeUnless { it.pending }?.let {
            java.util.Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(it.salt))
        }
    }
    val relayAllowed: Boolean get() = guarded(false) { read()?.pending == false }
    val biometricEnabled: Boolean get() = guarded(false) { read()?.let { it.biometric && !it.pending && !it.quiet } == true }
    val allowCallAnswer: Boolean get() = (!primaryLock || !VGuardMaximum.selected(context)) && guarded(false) { read()?.let { it.allowCallAnswer && !it.pending && !it.quiet } == true }
    val emergencyEnabled: Boolean get() = guarded(false) { read()?.emergency != null }
    // Only an authenticated, committed record can start the emergency operation.
    val emergencyPending: Boolean get() = guarded(false) { read()?.pending == true }

    val decoyEnabled: Boolean get() = guarded(false) { read()?.decoy != null }
    val lockOnPause: Boolean get() = (primaryLock && VGuardMaximum.selected(context)) || guarded(true) { read()?.immediate == true }
    internal val silenceEvents: kotlinx.coroutines.flow.StateFlow<Long> get() = events
    val quietUntilPin: Boolean get() = guarded(true) { read()?.quiet == true }

    fun setLockOnPause(currentPin: String, enabled: Boolean): Boolean =
        authenticate(currentPin) { state, _ -> state.copy(immediate = enabled) }

    /** Only the regular PIN can enrol or replace the isolated, local cover. */
    fun setCoverPin(currentPin: String, coverPin: String, confirmation: String): Boolean =
        validPin(coverPin) && coverPin == confirmation && authenticate(currentPin) { state, secret ->
            require(currentPin != coverPin && !matchesEmergency(state, secret, coverPin))
            val salt = ByteArray(SALT_SIZE).also(SecureRandom()::nextBytes)
            state.copy(decoy = EmergencyCredential(salt, pinVerifier(secret, COVER_DOMAIN, salt, coverPin)))
        }

    fun removeCoverPin(currentPin: String): Boolean =
        authenticate(currentPin) { state, _ -> state.copy(decoy = null) }

    fun lockdown(): Boolean = guarded(false) {
        val state = read()?.takeUnless { it.pending } ?: return@guarded false
        write(state.copy(quiet = true), checkNotNull(key()))
        true
    }

    fun enroll(pin: String): Boolean = guarded(false) {
        if (!validPin(pin) || read() != null) return@guarded false
        val existing = key()
        val secret = existing ?: newKey()
        try {
            write(freshState(secret, pin), secret)
        } catch (error: Exception) {
            // Roll back a failed first enrollment only; never replace an existing lock key.
            if (existing == null && !record.baseFile.exists()) keyStore().deleteEntry(keyAlias)
            throw error
        }
        true
    }

    fun verify(pin: String): Boolean = authenticate(pin) { state, _ -> state }
    /** Only called by the unlock screen. Settings PIN fields must use ordinary authentication. */
    fun unlock(pin: String, acceptEmergency: Boolean = true): MessengerUnlockResult =
        checkPin(pin, acceptEmergency = acceptEmergency, fromLockScreen = true) { state, _ -> state.copy(quiet = false) }

    fun disable(currentPin: String): Boolean = authenticate(currentPin) { state, _ ->
        require(state.emergency == null && (!primaryLock || !VGuardMaximum.selected(context)))
        if (primaryLock) check(MessengerRelayStore(context).clear())
        null
    }
    fun changePin(currentPin: String, newPin: String): Boolean =
        validPin(newPin) && authenticate(currentPin) { state, secret ->
            require(!matchesEmergency(state, secret, newPin) && !matchesCover(state, secret, newPin))
            freshState(secret, newPin).copy(biometric = state.biometric, emergency = state.emergency,
                allowCallAnswer = state.allowCallAnswer, decoy = state.decoy, immediate = state.immediate, quiet = state.quiet)
        }

    fun setEmergencyPin(currentPin: String, emergencyPin: String, confirmation: String): Boolean =
        validPin(emergencyPin) && emergencyPin == confirmation && authenticate(currentPin) { state, secret ->
            require(currentPin != emergencyPin && !matchesCover(state, secret, emergencyPin))
            val salt = ByteArray(SALT_SIZE).also(SecureRandom()::nextBytes)
            state.copy(emergency = EmergencyCredential(salt, pinVerifier(secret, EMERGENCY_DOMAIN, salt, emergencyPin)))
        }

    fun removeEmergencyPin(currentPin: String): Boolean =
        authenticate(currentPin) { state, _ -> state.copy(emergency = null) }

    /** The account erasure coordinator must durably own the request before calling this,
     * including on retries after the pending App Lock record has been removed. */
    fun clearAfterEmergencyHandoff(): Boolean = guarded(false) {
        val keys = keyStore()
        keys.deleteEntry(biometricKeyAlias)
        check(!keys.containsAlias(biometricKeyAlias))
        // Removing the record before the lock key makes a partial cleanup fail closed.
        record.delete()
        check(!record.baseFile.exists() && !File(record.baseFile.path + ".bak").exists() &&
            !File(record.baseFile.path + ".new").exists())
        keys.deleteEntry(keyAlias)
        !keys.containsAlias(keyAlias)
    }

    fun setBiometricEnabled(currentPin: String, enabled: Boolean): Boolean =
        authenticate(currentPin) { state, _ -> state.copy(biometric = enabled) }

    fun setAllowCallAnswer(currentPin: String, enabled: Boolean): Boolean =
        authenticate(currentPin) { state, _ ->
            require(!enabled || !primaryLock || !VGuardMaximum.selected(context))
            state.copy(allowCallAnswer = enabled)
        }

    fun retryAfterMillis(): Long = guarded(0L) { read()?.let(::remainingDelay) ?: 0L }

    private fun authenticate(pin: String, update: (State, SecretKey) -> State?): Boolean =
        checkPin(pin, acceptEmergency = false, fromLockScreen = false, update = update) == MessengerUnlockResult.Unlocked

    private fun checkPin(pin: String, acceptEmergency: Boolean, fromLockScreen: Boolean,
                         update: (State, SecretKey) -> State?): MessengerUnlockResult = guarded(MessengerUnlockResult.Denied) {
        val state = read() ?: return@guarded MessengerUnlockResult.Denied
        if (state.pending || !validPin(pin) || remainingDelay(state) > 0L) return@guarded MessengerUnlockResult.Denied
        val secret = checkNotNull(key())
        val normal = MessageDigest.isEqual(state.verifier, pinVerifier(secret, PIN_DOMAIN, state.salt, pin))
        val emergency = acceptEmergency && matchesEmergency(state, secret, pin)
        val cover = fromLockScreen && matchesCover(state, secret, pin)
        if ((normal && emergency) || (cover && (normal || emergency))) return@guarded MessengerUnlockResult.Denied
        if (cover) {
            // Never clear real-PIN guesses, grant archive access or start erasure for a cover PIN.
            write(state.copy(quiet = true), secret)
            return@guarded MessengerUnlockResult.Decoy
        }
        if (!normal && !emergency) {
            write(state.copy(
                failures = (state.failures + 1).coerceAtMost(MAX_FAILURES),
                boot = bootCount(), elapsed = SystemClock.elapsedRealtime(),
            ), secret)
            return@guarded MessengerUnlockResult.Denied
        }
        val cleared = state.copy(failures = 0, boot = -1, elapsed = 0L)
        if (emergency) {
            write(cleared.copy(pending = true, allowCallAnswer = false), secret)
            return@guarded MessengerUnlockResult.Emergency
        }
        val next = update(cleared, secret)
        // An authenticated tombstone distinguishes an intentionally disabled lock from a lost file.
        write(next, secret)
        MessengerUnlockResult.Unlocked
    }

    private fun matchesEmergency(state: State, secret: SecretKey, pin: String): Boolean =
        state.emergency?.let { MessageDigest.isEqual(it.verifier, pinVerifier(secret, EMERGENCY_DOMAIN, it.salt, pin)) } == true

    private fun matchesCover(state: State, secret: SecretKey, pin: String): Boolean =
        state.decoy?.let { MessageDigest.isEqual(it.verifier, pinVerifier(secret, COVER_DOMAIN, it.salt, pin)) } == true

    private fun remainingDelay(state: State): Long {
        if (state.failures < 5) return 0L
        val delay = (30_000L shl (state.failures - 5)).coerceAtMost(3_600_000L)
        val boot = bootCount()
        val elapsed = SystemClock.elapsedRealtime()
        // After a reboot require at most one full cooldown from boot. Using uptime
        // prevents a clock adjustment from disabling the throttle.
        val rebooted = (boot >= 0 && state.boot >= 0 && boot != state.boot) || elapsed < state.elapsed
        val passed = if (rebooted) elapsed else elapsed - state.elapsed
        return delay - passed.coerceIn(0L, delay)
    }

    private fun bootCount(): Int = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    } catch (_: SecurityException) {
        -1
    }

    private fun freshState(secret: SecretKey, pin: String): State {
        val salt = ByteArray(SALT_SIZE).also(SecureRandom()::nextBytes)
        return State(salt, pinVerifier(secret, PIN_DOMAIN, salt, pin))
    }

    private fun pinVerifier(secret: SecretKey, domain: Byte, salt: ByteArray, pin: String): ByteArray {
        val digits = pin.toByteArray(Charsets.US_ASCII)
        try {
            return mac(secret, domain).apply { update(salt) }.doFinal(digits)
        } finally {
            digits.fill(0)
        }
    }

    private fun read(): State? {
        val bytes = try {
            record.openRead().use { input ->
                val length = input.channel.size()
                check(length == (1 + TAG_SIZE).toLong() || length == (STATE_SIZE + TAG_SIZE).toLong() ||
                    length == (EMERGENCY_STATE_SIZE + TAG_SIZE).toLong() || length == (EXTENDED_SIZE + TAG_SIZE).toLong())
                DataInputStream(input).let { stream -> ByteArray(length.toInt()).also(stream::readFully) }
            }
        } catch (error: FileNotFoundException) {
            // A missing verifier with a surviving device key must never turn the lock off.
            check(key() == null && !record.baseFile.exists())
            return null
        }
        val size = bytes.size - TAG_SIZE
        val expected = mac(checkNotNull(key()), RECORD_DOMAIN).apply { update(bytes, 0, size) }.doFinal()
        check(MessageDigest.isEqual(expected, bytes.copyOfRange(size, bytes.size)))
        val data = ByteBuffer.wrap(bytes, 0, size)
        val format = data.get()
        check(when (size) {
            EXTENDED_SIZE -> format == EXTENDED_FORMAT
            1 -> format == FORMAT
            STATE_SIZE -> format == FORMAT || format == CALL_FORMAT
            EMERGENCY_STATE_SIZE -> format == EMERGENCY_FORMAT || format == EMERGENCY_CALL_FORMAT
            else -> false
        })
        if (size == 1) return null
        val salt = ByteArray(SALT_SIZE).also { data.get(it) }
        val verifier = ByteArray(TAG_SIZE).also { data.get(it) }
        val biometric = data.get()
        check(biometric == 0.toByte() || biometric == 1.toByte())
        val state = State(salt, verifier, biometric == 1.toByte(), data.int, data.int, data.long,
            allowCallAnswer = format == CALL_FORMAT || format == EMERGENCY_CALL_FORMAT)
            .also { check(it.failures in 0..MAX_FAILURES) }
        if (size == STATE_SIZE) return state
        if (size == EXTENDED_SIZE) {
            val flags = data.get().toInt()
            check(flags in 0..31)
            fun credential(flag: Int): EmergencyCredential? {
                val item = EmergencyCredential(ByteArray(SALT_SIZE).also { data.get(it) },
                    ByteArray(TAG_SIZE).also { data.get(it) })
                return item.takeIf { flags and flag != 0 }
            }
            val emergency = credential(1)
            val decoy = credential(2)
            val pending = data.get()
            check(pending.toInt() in 0..1 && (pending.toInt() == 0 || emergency != null && flags and 4 == 0))
            return state.copy(emergency = emergency, decoy = decoy, pending = pending.toInt() == 1,
                allowCallAnswer = flags and 4 != 0, immediate = flags and 8 != 0, quiet = flags and 16 != 0)
        }
        val emergency = EmergencyCredential(ByteArray(SALT_SIZE).also { data.get(it) },
            ByteArray(TAG_SIZE).also { data.get(it) })
        val pending = data.get()
        check(pending == 0.toByte() || pending == 1.toByte())
        check(pending == 0.toByte() || !state.allowCallAnswer)
        return state.copy(emergency = emergency, pending = pending == 1.toByte())
    }

    private fun write(state: State?, secret: SecretKey) {
        val size = if (state != null && (state.decoy != null || state.immediate || state.quiet)) EXTENDED_SIZE
            else if (state?.emergency != null) EMERGENCY_STATE_SIZE else STATE_SIZE
        val payload = if (state == null) byteArrayOf(FORMAT) else ByteBuffer.allocate(size).apply {
            check(!state.pending || (state.emergency != null && !state.allowCallAnswer))
            put(when {
                size == EXTENDED_SIZE -> EXTENDED_FORMAT
                state.emergency != null && state.allowCallAnswer -> EMERGENCY_CALL_FORMAT
                state.emergency != null -> EMERGENCY_FORMAT
                state.allowCallAnswer -> CALL_FORMAT
                else -> FORMAT
            })
            put(state.salt)
            put(state.verifier)
            put(if (state.biometric) 1.toByte() else 0.toByte())
            putInt(state.failures)
            putInt(state.boot)
            putLong(state.elapsed)
            if (size == EXTENDED_SIZE) {
                val flags = (if (state.emergency != null) 1 else 0) or (if (state.decoy != null) 2 else 0) or
                    (if (state.allowCallAnswer) 4 else 0) or (if (state.immediate) 8 else 0) or (if (state.quiet) 16 else 0)
                put(flags.toByte())
                for (credential in listOf(state.emergency, state.decoy)) {
                    put(credential?.salt ?: ByteArray(SALT_SIZE))
                    put(credential?.verifier ?: ByteArray(TAG_SIZE))
                }
                put(if (state.pending) 1.toByte() else 0.toByte())
            } else state.emergency?.let {
                put(it.salt)
                put(it.verifier)
                put(if (state.pending) 1.toByte() else 0.toByte())
            }
            check(!hasRemaining())
        }.array()
        val sealed = payload + mac(secret, RECORD_DOMAIN).doFinal(payload)
        val output = record.startWrite()
        try {
            output.write(sealed)
            output.fd.sync()
            record.finishWrite(output)
            if (primaryLock && state?.quiet == true) events.value += 1L
        } catch (error: Exception) {
            record.failWrite(output)
            throw error
        }
        // AtomicFile can log a failed rename without throwing. Confirm the committed version
        // before allowing the UI to claim the PIN or privacy settings were changed.
        record.openRead().use { input ->
            check(input.channel.size() == sealed.size.toLong())
            val committed = ByteArray(sealed.size)
            DataInputStream(input).readFully(committed)
            check(MessageDigest.isEqual(sealed, committed))
        }
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(): SecretKey? = keyStore().getKey(keyAlias, null) as? SecretKey
    private fun newKey(): SecretKey =
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(256).setDigests(KeyProperties.DIGEST_SHA256).build())
        }.generateKey()

    // Different domains separate PIN verification from authentication of the persisted settings.
    private fun mac(secret: SecretKey, domain: Byte): Mac = Mac.getInstance("HmacSHA256").apply {
        init(secret)
        update(domain)
    }

    private inline fun <T> guarded(onError: T, action: () -> T): T = synchronized(mutex) {
        try { action() } catch (_: Exception) { onError }
    }

    private data class EmergencyCredential(val salt: ByteArray, val verifier: ByteArray)

    private data class State(
        val salt: ByteArray, val verifier: ByteArray, val biometric: Boolean = false,
        val failures: Int = 0, val boot: Int = -1, val elapsed: Long = 0,
        val emergency: EmergencyCredential? = null, val pending: Boolean = false,
        val allowCallAnswer: Boolean = false,
        val decoy: EmergencyCredential? = null, val immediate: Boolean = false, val quiet: Boolean = false,
    )

    private companion object {
        val mutex = Any()
        val events = kotlinx.coroutines.flow.MutableStateFlow(0L)
        const val FORMAT: Byte = 1
        const val EMERGENCY_FORMAT: Byte = 2
        // The format byte is part of the authenticated payload. Existing records and
        // disabled tombstones never grant the call exception. Only opt-in changes it.
        const val CALL_FORMAT: Byte = 3
        const val EMERGENCY_CALL_FORMAT: Byte = 4
        const val EXTENDED_FORMAT: Byte = 5
        const val COVER_DOMAIN: Byte = 4
        const val PIN_DOMAIN: Byte = 1
        const val RECORD_DOMAIN: Byte = 2
        const val EMERGENCY_DOMAIN: Byte = 3
        const val BIOMETRIC_KEY = "vellivex.messenger.app-lock.biometric.v1"
        const val SALT_SIZE = 16
        const val TAG_SIZE = 32
        const val STATE_SIZE = 1 + SALT_SIZE + TAG_SIZE + 1 + 4 + 4 + 8
        const val EMERGENCY_STATE_SIZE = STATE_SIZE + SALT_SIZE + TAG_SIZE + 1
        const val EXTENDED_SIZE = STATE_SIZE + 2 + 2 * (SALT_SIZE + TAG_SIZE)
        const val MAX_FAILURES = 12
        fun validPin(pin: String) = pin.length == 6 && pin.all { it in '0'..'9' }
    }
}
