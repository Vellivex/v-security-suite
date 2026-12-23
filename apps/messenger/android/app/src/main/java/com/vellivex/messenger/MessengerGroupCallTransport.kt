package com.vellivex.messenger

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal data class GroupCallDevice(val user:String,val device:String,val publicKey:String) {
    fun json(callId:String)=JSONObject().put("user",user).put("device",device).put("publicKey",publicKey).put("call",callId)
}
internal data class GroupCallLease(val binding:MessengerGroupCallBinding,val devices:Map<String,GroupCallDevice>)

/** An advertisement never grants entry. The room, SDK and current membership are checked on join. */
internal enum class CallServices(val trio: Boolean, val conference: Boolean) {
    Unreachable(false, false),
    Three(true, false),
    Unconfirmed(true, false),
    Both(true, true);

    companion object {
        fun advertised(result: JSONObject, origin: String): CallServices {
            if (result.opt("version") != 1 || result.opt("maxMembers") != 3) return Unreachable
            val conference = result.optJSONObject("conference") ?: return Three
            return if (ConferenceService.parse(conference, origin) != null) Both else Three
        }
    }
}

internal data class ConferenceTransport(val url: String?, val serviceUrl: String?)
internal data class CheckedCallServices(val available: CallServices, val conference: ConferenceService? = null)

// An optional conference advertisement can be ahead of the Matrix reverse proxy
// during rollout. Never offer a conference link until the authenticated SDK sees
// one matching URL-only transport. This check neither requests a seat nor opens media.
internal suspend fun checkedCallServices(capabilities: JSONObject, origin: String, legacyFixture: Boolean = false,
    transport: suspend () -> ConferenceTransport?): CheckedCallServices {
    if (capabilities.opt("version") != 1 || capabilities.opt("maxMembers") != 3)
        return CheckedCallServices(CallServices.Unreachable)
    if (!capabilities.has("conference")) return CheckedCallServices(CallServices.Three)
    val unconfirmed = CheckedCallServices(CallServices.Unconfirmed)
    val advertised = capabilities.optJSONObject("conference") ?: return unconfirmed
    val service = ConferenceService.parse(advertised, origin, legacyFixture) ?: return unconfirmed
    val actual = try {
        withTimeoutOrNull(7_500L) { transport() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) { null }
    if (actual == null || actual.url != service.sfu || actual.serviceUrl != null) return unconfirmed
    return CheckedCallServices(CallServices.Both, service)
}

internal enum class CallOption(val description: String, val mayShare: Boolean = false) {
    Offline("Connect to check this call."),
    Checking("Checking call options…"),
    Private("Private call", true),
    Three("Three-person call", true),
    Group("Up to $CONFERENCE_LIMIT verified group members can join the call.", true),
    NotAllowed("Check membership and posting permissions first."),
    NoService("Could not confirm group calling. Check services and try again."),
    NoConference("A private conference is unavailable on this server. A verified group of three can call separately."),
    Unconfirmed("Could not confirm the conference address. Check call services again. Three-person calls use a separate service."),
    Unsupported("Update Android System WebView to use conferences."),
    RelayUnavailable("Relay unavailable. Direct connections stay off."),
    ReviewConference("Relay unavailable. Direct connections stay off. Open the chat to review a separate conference."),
}

// No automatic switch. Each participant must separately review a conference
// and its server before joining. A chat link grants no conference permission.
internal fun MessengerRoom.mayReviewSeparateConference(services: CallServices?, web: Boolean): Boolean =
    services == CallServices.Both && web && members.size == 3 && !hasConferenceCall && canPost &&
        permitsCallLink() && canUseConference()

internal fun callOption(room: MessengerRoom, online: Boolean, services: CallServices?, webConference: Boolean,
    relayOnly: Boolean, relayOffered: Boolean?): CallOption {
    if (!online) return CallOption.Offline
    if (!room.permitsCallLink()) return CallOption.NotAllowed
    val trio = room.isGroup && room.members.size == 3 && !room.hasConferenceCall
    if ((!room.isGroup || trio) && !room.canPost) return CallOption.NotAllowed
    if (room.isGroup) {
        if (services == null) return CallOption.Checking
        if (!services.trio) return CallOption.NoService
        if (!trio) return when {
            services == CallServices.Unconfirmed -> CallOption.Unconfirmed
            !services.conference -> CallOption.NoConference
            !webConference -> CallOption.Unsupported
            else -> CallOption.Group
        }
    }
    if (relayOnly && relayOffered != true) {
        if (relayOffered == false && room.mayReviewSeparateConference(services, webConference))
            return CallOption.ReviewConference
        return if (relayOffered == null) CallOption.Checking else CallOption.RelayUnavailable
    }
    return if (trio) CallOption.Three else CallOption.Private
}

internal class MessengerGroupCallTransport(context:Context,private val self:String,namespace:String="default") {
    private val http=MessengerCallHttp(context,self,namespace,group=true)
    fun options(): CallServices = try {
        http.groupOptions()
    } catch (_: Exception) { CallServices.Unreachable }
    fun available(): Boolean = options().trio
    private val incoming = GroupInvitationProbe(http::post)
    fun invitationOpen(call: MessengerGroupCall) = incoming.isOpen(call)
    fun decline(call: MessengerGroupCall) = incoming.decline(call)

    fun deviceId():String=http.deviceId()
    suspend fun mediaRelay(): JSONObject? = http.mediaRelay()
    fun create(roomId:String,users:List<String>,callId:String):MessengerGroupCallBinding {
        require(validGroupBase64(callId,16) && users.size==3 && users.distinct().size==3 && self in users)
        val body=JSONObject().put("id",callId).put("room",roomId).put("users",JSONArray(users))
        val bound=MessengerGroupCallBinding.parse(http.post("create",body).getJSONArray("binding"))
        require(bound.roomId==roomId && bound.members.map { it.userId }==users.sorted())
        return bound
    }
    fun accept(event:MessengerGroupCallEvent) {
        require(!event.isInvitation && event.sender==self && event.deviceId==deviceId() && event.publicKey!=null)
        http.post("accept",JSONObject().put("id",event.call.id).put("key",event.publicKey))
    }
    fun lease(call:MessengerGroupCall):GroupCallLease {
        val body=http.post("lease",JSONObject().put("id",call.id))
        val binding=MessengerGroupCallBinding.parse(body.getJSONArray("binding"))
        require(binding==call.binding)
        val devices=body.getJSONArray("devices")
        require(devices.length() in 1..3)
        val bound=(0 until devices.length()).map { index ->
            val seat=devices.getJSONArray(index)
            val user=seat.getString(0)
            val device=seat.getString(1)
            val key=seat.getString(2)
            require(seat.length()==3 && binding.members.any { it.userId==user } && safeGroupValue(device,128) && validGroupBase64(key,65))
            GroupCallDevice(user,device,key)
        }.associateBy { it.user }
        require(bound.size==devices.length() && bound[self]?.device==deviceId())
        return GroupCallLease(binding,bound)
    }
    fun send(call:MessengerGroupCall,box:JSONObject) {
        val to=box.getString("to")
        require(box.getString("id")==call.id && box.getString("from")==self && to!=self && call.members.any { it.userId==to })
        val payload=groupBase64.encodeToString(box.toString().encodeToByteArray())
        require(payload.length<=131072)
        http.post("send",JSONObject().put("id",call.id).put("to",to).put("data",payload))
    }
    fun poll(call:MessengerGroupCall,sender:String,after:Int):Pair<Int,JSONObject>? {
        require(sender!=self && call.members.any { it.userId==sender } && after in 0..3)
        val result=http.post("poll",JSONObject().put("id",call.id).put("from",sender).put("after",after)).getJSONArray("events")
        if (result.length()==0) return null
        require(result.length()==1)
        val event=result.getJSONObject(0)
        val seq=event.getInt("seq")
        val data=event.getString("data")
        require(seq==after+1 && seq<=3 && data.length in 39..131072)
        val box=JSONObject(Base64.getUrlDecoder().decode(data).decodeToString(throwOnInvalidSequence=true))
        require(box.getString("id")==call.id && box.getString("from")==sender && box.getString("to")==self && box.getInt("seq")==seq)
        return seq to box
    }
    fun end(id:String) { http.post("end",JSONObject().put("id",id)) }
}

internal class GroupInvitationProbe(private val post: (String, JSONObject) -> JSONObject) {
    private var inviteChecks: Boolean? = null

    // The previous group relay advertised only version and room size. Its original
    // invitation can still be answered after local Matrix verification.
    fun isOpen(call: MessengerGroupCall): Boolean {
        return try {
            if (inviteChecks == null) {
                val capabilities = post("capabilities", JSONObject())
                if (capabilities.optInt("version") != 1 || capabilities.optInt("maxMembers") != 3) return false
                inviteChecks = capabilities.optBoolean("inviteStatus", false)
            }
            if (inviteChecks == false) return true
            val request = JSONObject().put("id", call.id).put("status", true)
                .put("binding", call.binding.json()).put("caller", call.caller)
            post("lease", request).getBoolean("ringing")
        } catch (error: MessengerCallRelay.RelayError) {
            if (error.status in setOf(400, 401, 403, 404, 409)) false else throw error
        }
    }

    fun decline(call: MessengerGroupCall) {
        if (!isOpen(call)) return
        val request = JSONObject().put("id", call.id)
        if (inviteChecks == true) request.put("epoch", call.epoch)
        post("end", request)
    }
}
