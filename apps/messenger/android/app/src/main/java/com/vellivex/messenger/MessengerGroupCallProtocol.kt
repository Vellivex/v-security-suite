package com.vellivex.messenger

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64

private const val GROUP_CALL_VERSION = "com.vellivex.group-call.v1"
internal const val GROUP_CALL_FIELD = "com.vellivex.group_call"
private const val GROUP_CALL_WINDOW = 90_000L
internal val groupBase64 = Base64.getUrlEncoder().withoutPadding()
private val groupDecoder = Base64.getUrlDecoder()

data class MessengerGroupCallMember(val userId: String, val membershipEvent: String)

data class MessengerGroupCallBinding(val roomId: String, val epoch: String, val members: List<MessengerGroupCallMember>) {
    internal fun json() = JSONArray().put(roomId).put(epoch).put(JSONArray().apply {
        members.forEach { put(JSONArray().put(it.userId).put(it.membershipEvent)) }
    })

    internal fun matches(room: MessengerRoom) = room.isGroup && room.id == roomId && room.encrypted && room.peerVerified &&
        room.membership == MessengerMembership.Joined && room.members.size == 3 &&
        room.members.all { it.membership == MessengerMembership.Joined && it.verified } &&
        room.members.sortedBy { it.userId }.map { it.userId to it.membershipEvent } == members.map { it.userId to it.membershipEvent }

    internal fun snapshot(room: MessengerRoom): JSONObject {
        require(matches(room))
        return JSONObject().put("room",roomId).put("epoch",epoch).put("encrypted",true).put("group",true)
            .put("complete",true).put("online",true).put("leaseHealthy",true)
            .put("members",JSONArray().apply { members.forEach { member ->
                put(JSONObject().put("id",member.userId).put("membershipEvent",member.membershipEvent)
                    .put("membership","join").put("verified",true))
            } })
    }
    internal companion object {
        fun parse(value: JSONArray): MessengerGroupCallBinding {
            require(value.length() == 3)
            val room=value.getString(0)
            val epoch=value.getString(1)
            val list=value.getJSONArray(2)
            require(room.startsWith("!") && safeGroupValue(room,255) && safeGroupValue(epoch,128) && list.length()==3)
            val members=(0 until 3).map { index ->
                val pair=list.getJSONArray(index)
                val user=pair.getString(0)
                val event=pair.getString(1)
                require(pair.length()==2 && user.startsWith("@") && safeGroupValue(user,255) && event.startsWith("$") && safeGroupValue(event,255))
                MessengerGroupCallMember(user,event)
            }
            require(members.map { it.userId } == members.map { it.userId }.distinct().sorted() && members.map { it.membershipEvent }.distinct().size==3)
            return MessengerGroupCallBinding(room,epoch,members)
        }
    }
}

data class MessengerGroupCall(val id:String,val binding:MessengerGroupCallBinding,val caller:String,val video:Boolean,val expiresAt:Long) {
    val roomId:String get()=binding.roomId
    val epoch:String get()=binding.epoch
    val members:List<MessengerGroupCallMember> get()=binding.members
    internal fun contextJson()=JSONArray().put(GROUP_CALL_VERSION).put(id).put(binding.json()).put(caller).put(video).put(expiresAt)
    internal fun invitationJson()=JSONObject().put("version",GROUP_CALL_VERSION).put("id",id).put("binding",binding.json())
        .put("caller",caller).put("video",video).put("expires",expiresAt)
    internal fun current(now:Long=System.currentTimeMillis())=expiresAt in (now+1)..(now+GROUP_CALL_WINDOW+10_000)
    internal companion object {
        fun newId()=groupBase64.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
        fun new(id:String,binding:MessengerGroupCallBinding,caller:String,video:Boolean,now:Long=System.currentTimeMillis())=
            MessengerGroupCall(id,binding,caller,video,now+GROUP_CALL_WINDOW)
        fun fromContext(ctx:JSONArray):MessengerGroupCall {
            require(ctx.length()==6 && ctx.getString(0)==GROUP_CALL_VERSION && ctx.get(4) is Boolean && ctx.get(5) is Number)
            val id=ctx.getString(1)
            val binding=MessengerGroupCallBinding.parse(ctx.getJSONArray(2))
            require(validGroupBase64(id,16) && binding.members.any { it.userId==ctx.getString(3) })
            return MessengerGroupCall(id,binding,ctx.getString(3),ctx.getBoolean(4),ctx.getLong(5))
        }
    }
}

data class MessengerGroupCallEvent(val call:MessengerGroupCall,val sender:String,val deviceId:String?=null,val publicKey:String?=null,
    val mediaKey:String?=if (deviceId!=null && publicKey!=null) newCallMediaKey() else null) {
    override fun toString() = "MessengerGroupCallEvent(redacted)"
    val isInvitation:Boolean get()=deviceId==null && publicKey==null
    internal fun body()=if (isInvitation) (if (call.video) "Group video call invitation" else "Group voice call invitation") else "Group call accepted"
    internal fun payload()=if (isInvitation) call.invitationJson() else
        JSONObject().put("context",call.contextJson()).put("seat",JSONArray().put(sender).put(deviceId).put(publicKey))
    internal fun verifiedEnvelope()=JSONObject().put("sender",sender).put("room",call.roomId)
        .put("verified",true).put("encrypted",true).put("content",payload())
}

// Sender media material lives only inside the protected Matrix event. Never put
// it in the public device seat, grouping context, relay request or SDP.
internal fun MessengerGroupCallEvent.toGroupCallContent():String=JSONObject().put("msgtype","m.text").put("body",body())
    .put(GROUP_CALL_FIELD,JSONObject().put("v",2).put("type",if (isInvitation) "invite" else "accept")
        .put("payload",payload()).apply { if (!isInvitation) put("media",requireNotNull(mediaKey)) }).toString()

internal fun parseMessengerGroupCallEvent(content:JSONObject,room:MessengerRoom,sender:String,
    now:Long=System.currentTimeMillis()):MessengerGroupCallEvent?=runCatching {
    val wrap=content.getJSONObject(GROUP_CALL_FIELD)
    val payload=wrap.getJSONObject("payload")
    require(content.getString("msgtype")=="m.text" && wrap.opt("v")==2)
    val event=when(wrap.getString("type")){
        "invite" -> {
            require(wrap.length()==3 && payload.length()==6 && payload.get("video") is Boolean && payload.get("expires") is Number)
            val call=MessengerGroupCall.fromContext(JSONArray().put(payload.getString("version")).put(payload.getString("id"))
                .put(payload.getJSONArray("binding")).put(payload.getString("caller")).put(payload.getBoolean("video")).put(payload.getLong("expires")))
            require(call.caller==sender)
            MessengerGroupCallEvent(call,sender)
        }
        "accept" -> {
            require(wrap.length()==4 && payload.length()==2)
            val media = wrap.get("media") as String
            require(validGroupBase64(media,32))
            val call=MessengerGroupCall.fromContext(payload.getJSONArray("context"))
            val seat=payload.getJSONArray("seat")
            val device=seat.getString(1)
            val key=seat.getString(2)
            require(seat.length()==3 && seat.getString(0)==sender && safeGroupValue(device,128) && validGroupBase64(key,65) && groupDecoder.decode(key)[0]==4.toByte())
            MessengerGroupCallEvent(call,sender,device,key,media)
        }
        else -> error("Unknown group call event")
    }
    require(event.call.current(now) && event.call.binding.matches(room) && event.call.members.any { it.userId==sender } && content.getString("body")==event.body())
    event
}.getOrNull()

internal fun safeGroupValue(value:String,max:Int)=value.length in 1..max && value.none { it<=' ' || it=='\u007f' }
internal fun validGroupBase64(value:String,bytes:Int):Boolean=value.length==(bytes*8+5)/6 && runCatching {
    val raw=groupDecoder.decode(value)
    raw.size==bytes && groupBase64.encodeToString(raw)==value
}.getOrDefault(false)
