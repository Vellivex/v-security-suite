package com.vellivex.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion

internal data class StoredMessengerSession(
    val session: Session,
    val storeId: String,
    val storeKey: ByteArray,
    val recoveryConfirmed: Boolean = false,
    val recoveredWithKey: Boolean = false,
    val conversationStart: Long = minOf(System.currentTimeMillis() - 86_400_000L, 1_798_047_480_000L),
)

internal enum class SessionKeyProtection { StrongBox, TrustedEnvironment, Hardware, Software, Unknown }

internal class MessengerSessionStore(context: Context, private val namespace: String) {
    private val app = context.applicationContext
    private val directory = File(context.noBackupFilesDir, "messenger/$namespace")
    private val record = AtomicFile(File(directory, "session.gcm"))
    private val keyAlias = "com.vellivex.messenger.session.$namespace"
    private val keyStore: KeyStore get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    init {
        require(NAMESPACE.matches(namespace))
    }

    fun exists(): Boolean = record.baseFile.exists() || File(record.baseFile.path + ".bak").exists()

    // Inspect the existing wrapping key only. A capability flag alone cannot
    // tell us how a previously created key is actually protected.
    @Suppress("DEPRECATION")
    fun keyProtection(): SessionKeyProtection {
        if (!exists()) return SessionKeyProtection.Unknown
        return try {
            val key = keyStore.getKey(keyAlias, null) as? SecretKey ?: return SessionKeyProtection.Unknown
            val factory = javax.crypto.SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            val info = factory.getKeySpec(key, android.security.keystore.KeyInfo::class.java)
                as android.security.keystore.KeyInfo
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> SessionKeyProtection.StrongBox
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> SessionKeyProtection.TrustedEnvironment
                    KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> SessionKeyProtection.Hardware
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> SessionKeyProtection.Software
                    else -> SessionKeyProtection.Unknown
                }
            } else if (info.isInsideSecureHardware) SessionKeyProtection.Hardware
            else SessionKeyProtection.Software
        } catch (_: Exception) {
            SessionKeyProtection.Unknown
        }
    }

    fun newSession(session: Session): StoredMessengerSession = StoredMessengerSession(
        session = session,
        storeId = UUID.randomUUID().toString(),
        storeKey = ByteArray(32).also(SecureRandom()::nextBytes),
    )

    fun sdkDirectory(value: StoredMessengerSession): File =
        File(directory, value.storeId).apply { check(isDirectory || mkdirs()) }

    fun groupLinks(storeId: String) = GroupLinkStore(File(directory, storeId))

    fun viewOnceReceipts(storeId: String) = ViewOnceReceipts(File(directory, storeId))

    fun hasSdkStore(value: StoredMessengerSession): Boolean =
        File(File(directory, value.storeId), "matrix-sdk-crypto.sqlite3").let { it.isFile && it.length() > 0L }

    fun read(): StoredMessengerSession? {
        if (!exists()) return null
        val encoded = record.readFully()
        check(encoded.size in 30..16_384)
        check(encoded[0] == FORMAT_VERSION)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            requireNotNull(keyStore.getKey(keyAlias, null) as? SecretKey),
            GCMParameterSpec(128, encoded.copyOfRange(1, 13)),
        )
        cipher.updateAAD(keyAlias.encodeToByteArray())
        val clear = cipher.doFinal(encoded, 13, encoded.size - 13)
        try {
            val json = JSONObject(clear.decodeToString())
            val storeId = json.getString("storeId")
            check(UUID.fromString(storeId).toString() == storeId)
            val session = Session(
                accessToken = json.getString("accessToken"),
                refreshToken = json.nullableString("refreshToken"),
                userId = json.getString("userId"),
                deviceId = json.getString("deviceId"),
                homeserverUrl = json.getString("homeserverUrl"),
                oauthData = null,
                slidingSyncVersion = SlidingSyncVersion.NATIVE,
            )
            val storeKey = Base64.decode(json.getString("sdkKey"), Base64.NO_WRAP)
            check(storeKey.size == 32)
            return StoredMessengerSession(session, storeId, storeKey,
                recoveryConfirmed = json.optBoolean("recoveryConfirmed", false),
                recoveredWithKey = json.optBoolean("recoveredWithKey", false),
                conversationStart = if (json.has("conversationStart")) json.getLong("conversationStart").also {
                    require(it > 0)
                } else 0L)
        } finally {
            clear.fill(0)
        }
    }

    fun write(value: StoredMessengerSession) {
        check(directory.isDirectory || directory.mkdirs())
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingOrNewKey())
        check(cipher.iv.size == 12)
        cipher.updateAAD(keyAlias.encodeToByteArray())
        val session = value.session
        val clear = JSONObject()
            .put("accessToken", session.accessToken)
            .put("refreshToken", session.refreshToken ?: JSONObject.NULL)
            .put("userId", session.userId)
            .put("deviceId", session.deviceId)
            .put("homeserverUrl", session.homeserverUrl)
            .put("storeId", value.storeId)
            .put("sdkKey", Base64.encodeToString(value.storeKey, Base64.NO_WRAP))
            .put("recoveryConfirmed", value.recoveryConfirmed)
            .put("recoveredWithKey", value.recoveredWithKey)
            .apply { if (value.conversationStart>0) put("conversationStart",value.conversationStart) }
            .toString().encodeToByteArray()
        val encoded = try {
            byteArrayOf(FORMAT_VERSION) + cipher.iv + cipher.doFinal(clear)
        } finally {
            clear.fill(0)
        }
        val output = record.startWrite()
        try {
            output.write(encoded)
            record.finishWrite(output)
        } catch (error: Exception) {
            record.failWrite(output)
            throw error
        }
    }

    fun updateRecoveryConfirmation(storeId: String, confirmed: Boolean, recoveredWithKey: Boolean = false) {
        val saved = requireNotNull(read())
        try {
            check(saved.storeId == storeId)
            val recovered = confirmed && (saved.recoveredWithKey || recoveredWithKey)
            if (saved.recoveryConfirmed != confirmed || saved.recoveredWithKey != recovered) {
                write(saved.copy(recoveryConfirmed = confirmed, recoveredWithKey = recovered))
            }
        } finally {
            saved.storeKey.fill(0)
        }
    }

    // Account-specific local preferences share the existing Keystore lifecycle. The separate
    // authenticated domain prevents exchanging the session record with the inbox record.
    private fun localRecord(storeId: String, kind: String): AtomicFile {
        require(UUID.fromString(storeId).toString() == storeId)
        return AtomicFile(File(File(directory, storeId), "$kind-v1.gcm"))
    }

    // Separate from scheduled backups, ratchet state and external backup files.
    // The session key and authenticated path bind this choice to this sign-in.
    fun hasHistoryResume(storeId: String): Boolean {
        val file = localRecord(storeId, "history-resume").baseFile
        return file.exists() || File(file.path + ".bak").exists()
    }

    fun readHistoryResume(storeId: String): HistoryResumePlan? =
        readRecord(storeId, "history-resume") { HistoryResumePlan.decode(it) }

    fun writeHistoryResume(storeId: String, plan: HistoryResumePlan, beforeCommit: () -> Unit = {}) {
        check(File(directory, storeId).isDirectory && plan.store == storeId)
        writeRecord(storeId, "history-resume", plan.encode(), beforeCommit)
        val loaded = checkNotNull(readHistoryResume(storeId))
        check(loaded.sameGrant(plan))
    }

    fun forgetHistoryResume(storeId: String) {
        val file = localRecord(storeId, "history-resume")
        file.delete()
        check(!hasHistoryResume(storeId) && !File(file.baseFile.path + ".new").exists())
    }

    fun loadStickers(storeId: String): StickerBook =
        readRecord(storeId, "stickers") { StickerBook.decode(it) } ?: StickerBook()

    fun saveStickers(storeId: String, value: StickerBook) =
        writeRecord(storeId, "stickers", value.encode())

    fun loadComparisons(storeId: String): ComparedContactCodes =
        readRecord(storeId, "contact-comparisons") { ComparedContactCodes.decode(it) } ?: ComparedContactCodes()

    fun saveComparisons(storeId: String, records: ComparedContactCodes) {
        writeRecord(storeId, "contact-comparisons", records.encode())
        check(records.sameRecords(loadComparisons(storeId)))
    }

    // The account, contact holds, identity and block rules survive the reset.
    // Version the chat index independently so no earlier draft or folder is imported.
    fun establishConversationStart(saved: StoredMessengerSession): Long {
        if (saved.conversationStart > 0) return saved.conversationStart
        val now = System.currentTimeMillis()
        require(now > 0)
        write(saved.copy(conversationStart = now))
        return now
    }

    // Separate authenticated record so a stale profile/folder save can never
    // overwrite a privacy choice or send markers to a subsequent account.
    fun loadInboxMarks(storeId: String): InboxMarks =
        readRecord(storeId, "inbox-marks") { InboxMarks.decode(it) } ?: InboxMarks()

    fun saveInboxMarks(storeId: String, value: InboxMarks) {
        writeRecord(storeId, "inbox-marks", value.encode())
        check(value.sameSettings(loadInboxMarks(storeId)))
    }

    fun worldState(storeId: String): WorldState =
        readRecord(storeId, "world", WorldState::decode) ?: WorldState()

    fun saveWorld(storeId: String, state: WorldState) {
        check(File(directory, storeId).isDirectory)
        writeRecord(storeId, "world", state.encode())
        check(worldState(storeId) == state)
    }

    fun lifeModules(storeId: String): LifeOptions =
        readRecord(storeId, "life") { LifeOptions.decode(it) } ?: LifeOptions()

    fun saveLife(storeId: String, options: LifeOptions) {
        check(File(directory, storeId).isDirectory)
        writeRecord(storeId, "life", options.encode())
        check(lifeModules(storeId) == options)
    }

    internal fun loadOffice(storeId: String): OfficeBook =
        readRecord(storeId, "office") { OfficeBook.decode(it) } ?: OfficeBook()

    internal fun saveOffice(storeId: String, book: OfficeBook) {
        check(File(directory, storeId).isDirectory)
        writeRecord(storeId, "office", book.encode())
        check(loadOffice(storeId) == book)
    }

    fun loadDay(storeId: String): DayBook =
        readRecord(storeId, "my-day") { DayBook.decode(it) } ?: DayBook()

    fun saveDay(storeId: String, value: DayBook) {
        writeRecord(storeId, "my-day", value.encode())
        check(loadDay(storeId) == value)
    }

    fun loadInbox(storeId: String): PersonalInbox =
        readRecord(storeId, "inbox45") { PersonalInbox.parse(it) } ?: PersonalInbox()

    fun saveInbox(storeId: String, value: PersonalInbox) = writeRecord(storeId, "inbox45", value.serialize())

    // The initial name stays in the account's encrypted no-backup store until the first
    // joined, verified recipient is available and the encrypted event pointer has synced.
    fun groupDrafts(storeId: String): Map<String, String> = readRecord(storeId, "group-drafts45") { clear ->
        val json = JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
        json.keys().asSequence().associateWith { key -> json.getString(key).also { require(validPrivateGroupName(it)) } }
    }.orEmpty()

    fun saveGroupDrafts(storeId: String, names: Map<String, String>) {
        if (names.isEmpty()) return localRecord(storeId, "group-drafts45").delete()
        val json = JSONObject()
        names.forEach { (id, name) -> require(validPrivateGroupName(name)); json.put(id, name) }
        writeRecord(storeId, "group-drafts45", json.toString().encodeToByteArray())
    }

    fun keyLog(storeId: String): KeyLogRecord? =
        readRecord(storeId, "transparency") { KeyLogRecord.decode(it) }

    fun saveKeyLog(storeId: String, value: KeyLogRecord) {
        writeRecord(storeId, "transparency", value.bytes())
        val saved = checkNotNull(keyLog(storeId))
        check(saved.checkpoint == value.checkpoint && saved.conflict == value.conflict)
    }

    private fun <T> readRecord(storeId: String, kind: String, decode: (ByteArray) -> T): T? {
        val file = localRecord(storeId, kind)
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
        val record = file.readFully()
        require(record.size in 29..(1024 * 1024 + 28))
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, requireNotNull(keyStore.getKey(keyAlias, null) as? SecretKey),
            GCMParameterSpec(128, record.copyOfRange(0, 12)))
        cipher.updateAAD("$keyAlias/$kind/v1/$storeId".encodeToByteArray())
        val clear = cipher.doFinal(record, 12, record.size - 12)
        return try { decode(clear) } finally { clear.fill(0) }
    }

    private fun writeRecord(storeId: String, kind: String, clear: ByteArray, beforeCommit: () -> Unit = {}) {
        val file = localRecord(storeId, kind)
        val bytes = try {
            require(clear.size in 1..1024 * 1024)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, requireNotNull(keyStore.getKey(keyAlias, null) as? SecretKey))
            check(cipher.iv.size == 12)
            cipher.updateAAD("$keyAlias/$kind/v1/$storeId".encodeToByteArray())
            cipher.iv + cipher.doFinal(clear)
        } finally { clear.fill(0) }
        val out = file.startWrite()
        try {
            out.write(bytes)
            beforeCommit()
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    fun protectedStore(store: String, room: String): MessengerProtectedStore {
        require(UUID.fromString(store).toString()==store)
        return MessengerProtectedStore(File(directory,store),namespace,store,room)
    }

    // Same account key and erasure lock as the local history receipts, but
    // a separate authenticated path. Neither the SDK nor backup exporters
    // enumerate these files. Never create a new key or session on a late write.
    fun sealedArchive(storeId: String, roomId: String): SealedArchive {
        require(UUID.fromString(storeId).toString() == storeId && roomId.startsWith('!') && roomId.length in 2..512)
        val home = File(directory,storeId)
        return SealedArchive(storeId,roomId,namespace = namespace,
            load = { name ->
                readRecord(storeId,name) { clear ->
                    JSONArray(clear.decodeToString(throwOnInvalidSequence = true))
                }
            },
            write = { name, clear ->
                check(home.isDirectory)
                val file = localRecord(storeId,name)
                if (sealedArchiveFits(file.baseFile,clear.size + 28)) {
                    writeRecord(storeId,name,clear)
                    true
                } else false
            },
            delete = { name ->
                val file = localRecord(storeId,name)
                file.delete()
                check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() &&
                    !File(file.baseFile.path + ".new").exists())
            })
    }

    fun automaticReceipts(storeId: String, roomId: String): AutomaticHistoryReceipts {
        require(UUID.fromString(storeId).toString() == storeId && roomId.startsWith('!') && roomId.length in 2..512)
        val home = File(directory,storeId)
        return AutomaticHistoryReceipts(home,storeId,roomId,
            load = { name ->
                readRecord(storeId,name) { clear ->
                    require(clear.size <= 30_000)
                    JSONObject(clear.decodeToString(throwOnInvalidSequence = true))
                }
            },
            write = { name, clear ->
                // Never create a new session directory or key after sign-out.
                check(home.isDirectory)
                writeRecord(storeId,name,clear)
            },
            delete = { name ->
                val file = localRecord(storeId,name)
                file.delete()
                check(!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists() &&
                    !File(file.baseFile.path + ".new").exists())
            })
    }

    fun clear() {
        synchronized(automaticReceiptLock) {
            SealedArchive.revoke(namespace)
            if (namespace == "default") {
                runCatching { dismissDayNotifications(app) }
                runCatching { retireOfficeAlerts(app) }
                runCatching { retireWorldAlerts(app) }
            }
            record.delete()
            keyStore.deleteEntry(keyAlias)
            check(!directory.exists() || directory.deleteRecursively())
        }
        MessengerProtectedStore.clear(keyStore,namespace)
        check(!directory.exists() && !keyStore.containsAlias(keyAlias))
        if (namespace == "default") {
            VGuardMaximum.resetAfterSignOut()
            MessengerGuardGate.clear(app)
        }
    }

    private fun existingOrNewKey(): SecretKey {
        val keys = keyStore
        (keys.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        // An unreadable alias must never cause replacement of an existing
        // session key, even if a provider transiently returns null.
        check(!exists() && !keys.containsAlias(keyAlias))
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    private fun JSONObject.nullableString(name: String): String? =
        if (isNull(name)) null else getString(name)

    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val NAMESPACE = Regex("[A-Za-z0-9_-]{1,48}")
    }
}
