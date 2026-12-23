// SPDX-License-Identifier: GPL-3.0-or-later
package com.vellivex.messenger

import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.RequestConfigOverride

// Test APK only. Exercise compatibility with synthetic messages from earlier encrypted clients.
// The production repository has no legacy send action.
internal suspend fun MatrixRepository.seedLegacyEvent(roomId: String, content: JSONObject): String {
    val room = state.value.rooms.single { it.id == roomId }
    require(!room.isGroup && room.encrypted && room.membership == MessengerMembership.Joined &&
        room.peerVerified && !room.firstContact && !room.contactKeyChanged && !room.contactComparison.requiresCheck)
    val connection = requireNotNull(MatrixRepository::class.java.getDeclaredField("connection")
        .apply { isAccessible = true }.get(this))
    val client = connection.javaClass.getDeclaredField("client").apply { isAccessible = true }.get(connection) as Client
    require(client.userId() == state.value.userId)
    return requireNotNull(client.getRoom(roomId)).use {
        it.sendRaw("m.room.message", content.toString(), RequestConfigOverride(retryLimit = 0uL, timeout = null))
    }
}

internal suspend fun MatrixRepository.seedLegacyText(room: String, text: String): String =
    seedLegacyEvent(room, JSONObject().put("msgtype", "m.text").put("body", text))
