package com.vellivex.messenger

import java.net.HttpURLConnection
import java.net.URI
import java.util.Base64
import java.util.Locale
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Session

private const val CONTACT_PATH = "https://www.vellivex.com/invite#/contact/"
private const val DIRECTORY_PATH = "/_synapse/client/vellivex/contacts/"
private const val MAX_CONTACT_RESPONSE = 4096
private const val MAX_REVISION = 9_007_199_254_740_991L
private val serviceLocalpart = Regex("@vx_[0-9a-f]{32}")
private val contactEncoder = Base64.getUrlEncoder().withoutPadding()
private val contactName = Regex("[a-zA-Z][a-zA-Z0-9_]{2,31}")
private val contactToken = Regex("[A-Za-z0-9_-]{43}")

internal fun contactUsername(input: String): String? = input.trim().removePrefix("@")
    .takeIf { contactName.matches(it) && !it.startsWith("vx_", ignoreCase = true) }?.lowercase(Locale.ROOT)

private fun checkedOrigin(value: String): Boolean {
    if (value.length !in 9..255 || value != value.lowercase(Locale.ROOT)) return false
    val uri = runCatching { URI(value) }.getOrNull() ?: return false
    if (uri.scheme != "https" && !(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "[::1]"))) return false
    return uri.host != null && uri.userInfo == null && uri.path.isEmpty() && uri.query == null && uri.fragment == null &&
        uri.port in -1..65535 && uri.port != 0 && URI(uri.scheme, null, uri.host, uri.port, null, null, null).toASCIIString() == value
}

private fun canonicalToken(value: String): Boolean {
    if (!contactToken.matches(value)) return false
    val bytes = Base64.getUrlDecoder().decode(value)
    return try { bytes.size == 32 && contactEncoder.encodeToString(bytes) == value } finally { bytes.fill(0) }
}

// The encoded origin only binds an invitation to a service. It must never become a request destination.
// The account ID, name and access credentials are absent from the link.
internal class ContactInvite(val origin: String, private val token: String) {
    init { require(checkedOrigin(origin) && canonicalToken(token)) }
    fun url() = CONTACT_PATH + contactEncoder.encodeToString(origin.encodeToByteArray()) + "/" + token
    fun resolveBody(connected: String): JSONObject {
        if (origin != connected) throw DirectoryFailure(DirectoryProblem.OtherService)
        return JSONObject().put("token", token)
    }
    override fun toString() = "ContactInvite(private)"

    companion object {
        fun parse(input: String): ContactInvite? {
            if (input.length > 448 || !input.startsWith(CONTACT_PATH)) return null
            val parts = input.removePrefix(CONTACT_PATH).split('/')
            if (parts.size != 2) return null
            return runCatching {
                val origin = Base64.getUrlDecoder().decode(parts[0]).decodeToString(throwOnInvalidSequence = true)
                ContactInvite(origin, parts[1]).takeIf { it.url() == input }
            }.getOrNull()
        }
    }
}

internal class ContactLookup private constructor(val username: String?, val link: ContactInvite?) {
    fun body(connected: String): JSONObject = link?.resolveBody(connected)
        ?: JSONObject().put("username", requireNotNull(username))
    override fun toString() = "ContactLookup(private)"

    companion object {
        fun parse(input: String): ContactLookup? {
            val value = input.trim()
            return ContactInvite.parse(value)?.let { ContactLookup(null, it) }
                ?: contactUsername(value)?.let { ContactLookup(it, null) }
        }
    }
}

internal class ReviewedContact(val owner: String, val device: String, val query: ContactLookup, val peer: String,
    val existingRoom: String?) {
    override fun toString() = "ReviewedContact(private)"
}

internal class ContactSettings(val owner: String, val username: String?, val linkActive: Boolean, val revision: Long,
    val created: ContactInvite? = null) {
    override fun toString() = "ContactSettings(private)"
}

internal enum class ContactEdit { SetName, RemoveName, Reset, Revoke }

internal class ContactChange(val edit: ContactEdit, val before: ContactSettings, val name: String? = null) {
    init {
        require(before.revision in 0 until MAX_REVISION)
        require(if (edit == ContactEdit.SetName) name != null && contactUsername(name) == name else name == null)
    }
    val route get() = if (edit in setOf(ContactEdit.SetName, ContactEdit.RemoveName)) "username" else "link"
    fun body(): JSONObject = JSONObject().put("revision", before.revision).also {
        if (route == "username") it.put("username", name ?: JSONObject.NULL)
        else it.put("action", if (edit == ContactEdit.Reset) "reset" else "revoke")
    }
    override fun toString() = "ContactChange(private)"
}

internal enum class DirectoryProblem(val explanation: String) {
    Unsupported("This service doesn’t support usernames and revocable invitations yet. You can still use a full Vellivex ID or the original invitation link."),
    OtherService("This link belongs to a different messaging service. Ask for a link from your service."),
    Missing("No contact found. Check the username or ask for a new link."),
    Taken("That username is unavailable. Choose another."),
    Invalid("Check the username or invitation link."),
    Changed("Details changed. Refresh and review them again."),
    Self("This is your own account."),
    Blocked("This contact is blocked. Review your blocked contacts before starting a conversation."),
    Busy("Too many attempts. Wait before trying again."),
    Offline("Reconnect to your messaging service and try again."),
    Unconfirmed("The service could not confirm this request. Refresh before trying again."),
}

internal class DirectoryFailure(val reason: DirectoryProblem) : Exception()
internal sealed interface DirectoryResult<out T> {
    class Ready<T>(val value: T) : DirectoryResult<T>
    class Failed(val reason: DirectoryProblem) : DirectoryResult<Nothing>
}

internal fun directoryProblem(code: Int, route: String, json: JSONObject?): DirectoryProblem {
    val error = json?.opt("errcode") as? String
    return when {
        code == 429 -> DirectoryProblem.Busy
        error == "M_UNRECOGNIZED" || code == 404 && route != "resolve" -> DirectoryProblem.Unsupported
        code == 404 && route == "resolve" -> DirectoryProblem.Missing
        code == 409 && error == "M_USER_IN_USE" -> DirectoryProblem.Taken
        code == 409 -> DirectoryProblem.Changed
        code == 400 -> DirectoryProblem.Invalid
        else -> DirectoryProblem.Unconfirmed
    }
}

internal fun readContactSettings(json: JSONObject, owner: String, origin: String, change: ContactChange?): ContactSettings {
    require(json.opt("user_id") == owner && serviceLocalpart.matches(owner.substringBefore(':')) && matrixUserId(owner) == owner)
    val raw = json.get("username")
    val name = if (raw === JSONObject.NULL) null else (raw as String).also { require(contactUsername(it) == it) }
    val active = json.get("link_active") as Boolean
    val revision = json.get("revision").also { require(it is Int || it is Long) }.let { (it as Number).toLong() }
    require(revision in 0 until MAX_REVISION)
    val link = if (change?.edit == ContactEdit.Reset) {
        require(active)
        ContactInvite(origin, json.get("token") as String)
    } else {
        require(!json.has("token"))
        null
    }
    if (change != null) {
        require(change.before.owner == owner && revision == change.before.revision + 1)
        when (change.edit) {
            ContactEdit.SetName, ContactEdit.RemoveName -> require(name == change.name && active == change.before.linkActive)
            ContactEdit.Reset, ContactEdit.Revoke -> require(name == change.before.username && active == (change.edit == ContactEdit.Reset))
        }
    }
    return ContactSettings(owner, name, active, revision, link)
}

internal fun readContactIdentity(json: JSONObject, owner: String): String {
    val id = json.get("user_id") as String
    require(serviceLocalpart.matches(id.substringBefore(':')) && matrixUserId(id) == id &&
        serviceLocalpart.matches(owner.substringBefore(':')) && matrixUserId(owner) == owner &&
        id.substringAfter(':') == owner.substringAfter(':'))
    if (id == owner) throw DirectoryFailure(DirectoryProblem.Self)
    return id
}

// Credentials always come from the active, validated SDK session. No lookups while typing.
internal class MessengerContactDirectory(private val session: Session, auth: MessengerEmailAuth) {
    private val origin = auth.checkedBaseUrl(session.homeserverUrl).lowercase(Locale.ROOT)
    init {
        require(checkedOrigin(origin))
        if (!serviceLocalpart.matches(session.userId.substringBefore(':'))) throw DirectoryFailure(DirectoryProblem.Unsupported)
    }

    fun settings(change: ContactChange?): ContactSettings {
        if (change != null && change.before.owner != session.userId) throw DirectoryFailure(DirectoryProblem.Changed)
        val response = request(change?.route ?: "self", change?.body() ?: JSONObject())
        return readContactSettings(response, session.userId, origin, change)
    }

    fun resolve(query: ContactLookup, checkSupport: Boolean): String {
        val body = query.body(origin)
        if (checkSupport) settings(null)
        return readContactIdentity(request("resolve", body), session.userId)
    }

    private fun request(route: String, payload: JSONObject): JSONObject {
        require(route in setOf("self", "username", "link", "resolve"))
        val http = URI(origin + DIRECTORY_PATH + route).toURL().openConnection() as HttpURLConnection
        try {
            http.instanceFollowRedirects = false
            http.useCaches = false
            http.setRequestProperty("User-Agent", MESSENGER_USER_AGENT)
            http.requestMethod = "POST"
            http.doOutput = true
            http.connectTimeout = 4_000
            http.readTimeout = 6_000
            http.setRequestProperty("Cache-Control", "no-store")
            http.setRequestProperty("Authorization", "Bearer ${session.accessToken}")
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty("Accept", "application/json")
            val bytes = payload.toString().encodeToByteArray()
            try {
                require(bytes.size <= 512)
                http.setFixedLengthStreamingMode(bytes.size)
                http.outputStream.use { it.write(bytes) }
            } finally { bytes.fill(0) }
            val code = http.responseCode
            if (code != 200) {
                val error = runCatching { http.errorStream?.use(::directoryJson) }.getOrNull()
                throw DirectoryFailure(directoryProblem(code, route, error))
            }
            return http.inputStream.use(::directoryJson)
        } finally { http.disconnect() }
    }
}

internal fun directoryJson(input: java.io.InputStream): JSONObject {
    val buffer = ByteArray(MAX_CONTACT_RESPONSE + 1)
    try {
        var used = 0
        while (used < buffer.size) {
            val count = input.read(buffer, used, buffer.size - used)
            if (count < 0) break
            require(count > 0)
            used += count
        }
        require(used in 1..MAX_CONTACT_RESPONSE)
        return JSONObject(buffer.decodeToString(0, used, throwOnInvalidSequence = true))
    } finally { buffer.fill(0) }
}
