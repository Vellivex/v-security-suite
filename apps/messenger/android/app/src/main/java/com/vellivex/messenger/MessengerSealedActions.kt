// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject

internal const val SEALED_REMOVAL = "com.vellivex.sealed.remove.v1"

internal fun sealedRemoval(id: String): JSONObject {
    require(id.startsWith("\$sealed-") && id.length in 10..128)
    return JSONObject().put("msgtype","m.text").put("body","Removal request").put(SEALED_REMOVAL,id)
}

// An inbox holder can request removal only of their own authenticated
// message in this exact room, within the same window as a Matrix retraction.
internal fun sealedRemovals(rows: List<SealedRow>): Set<String> {
    val byId = rows.associateBy { it.id }
    return rows.mapNotNullTo(mutableSetOf()) { control ->
        val id = control.content.opt(SEALED_REMOVAL) as? String ?: return@mapNotNullTo null
        val original = byId[id] ?: return@mapNotNullTo null
        if (!id.startsWith("\$sealed-") || control.own != original.own ||
            control.peer != original.peer || control.roster != original.roster ||
            original.at > control.at || control.at - original.at >= MESSAGE_RETRACTION_MILLIS ||
            original.content.has(PRIVATE_ROSTER_FIELD) || original.content.has(SEALED_REMOVAL) ||
            !sealedContentMatches(control.content,sealedRemoval(id))) null else id
    }
}

internal fun sealedTextTimerApplies(content: JSONObject): Boolean {
    if (content.opt("msgtype") != "m.text" || isProtectedMediaContent(content) ||
        content.has(PRIVATE_ROSTER_FIELD) || content.has(MESSAGE_PIN_FIELD) || content.has(POLL_FIELD) ||
        content.has(GROUP_REQUEST_FIELD) || content.has(SEALED_REMOVAL) ||
        content.has("com.vellivex.reaction") || content.has(DEVICE_DELIVERY_FIELD) ||
        content.optJSONObject(EXPIRY_FIELD)?.has("card") == true ||
        content.optJSONObject("m.relates_to")?.opt("rel_type") == "m.replace") return false
    return messengerTransferName(content.optString("body")) == null
}

internal data class SealedDeliveryState(val ready: Boolean, val pending: String? = null, val at: Long = 0L,
    val managedByGroup: Boolean = false) {
    override fun toString() = "SealedDeliveryState(redacted)"
}
