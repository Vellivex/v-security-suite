package com.vellivex.messenger

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*

internal suspend fun checkNamedGroupRead(sender: MatrixRepository, reader: MatrixRepository, room: String, id: String) {
    val senderId = requireNotNull(sender.state.value.userId)
    val readerId = requireNotNull(reader.state.value.userId)
    val sending = ChatVisit(senderId, room)
    val reading = ChatVisit(readerId, room)
    val enabled = ChatSharing(read = true)
    try {
        assertTrue(sender.setChatSharing(senderId, room, enabled))
        assertTrue(sender.updateChatActivity(sending, null, false, enabled).readers(id).isEmpty())
        assertTrue(reader.setChatSharing(readerId, room, enabled))
        withTimeout(45_000) {
            do {
                reader.updateChatActivity(reading, id, false, enabled)
                val observed = sender.updateChatActivity(sending, null, false, enabled)
                if (observed.readers(id) == setOf(readerId) && observed.readCounts[id] == 1) break
                delay(400)
            } while (true)
        }
        assertTrue(sender.setChatSharing(senderId, room, ChatSharing()))
        assertTrue(sender.updateChatActivity(sending, null, false, enabled).readers(id).isEmpty())
    } finally {
        reading.visible = false
        sending.visible = false
        reader.endChatVisit(reading)
        sender.endChatVisit(sending)
        reader.setChatSharing(readerId, room, ChatSharing())
        sender.setChatSharing(senderId, room, ChatSharing())
    }
}

internal suspend fun checkDirectChatActivity(sender: MatrixRepository, reader: MatrixRepository, room: String) {
    val senderId = requireNotNull(sender.state.value.userId)
    val readerId = requireNotNull(reader.state.value.userId)
    val sending = ChatVisit(senderId, room)
    val reading = ChatVisit(readerId, room)
    val enabled = ChatSharing(true, true)
    val sample = "Receipt fixture " + java.util.UUID.randomUUID()
    try {
        assertEquals(ChatSharing(), reader.chatSharing(readerId, room))
        assertTrue(sender.setChatSharing(senderId, room, enabled))
        assertTrue(sender.sendMessage(sample))
        val id = withTimeout(45_000) { reader.state.first { s -> s.messages.any { it.text == sample } } }
            .messages.single { it.text == sample }.id
        reader.updateChatActivity(reading, id, true, enabled)
        assertNull(reading.lastRead)
        assertEquals(0, sender.updateChatActivity(sending, null, false, enabled).typing)
        assertTrue(reader.setChatSharing(readerId, room, enabled))
        withTimeout(45_000) {
            do {
                reader.updateChatActivity(reading, id, true, enabled)
                val observed = sender.updateChatActivity(sending, null, false, enabled)
                if (observed.typing == 1 && observed.readCounts[id] == 1) break
                delay(400)
            } while (true)
        }
        reader.endChatVisit(reading)
        reading.visible = false
        assertEquals(ChatActivityStatus(), reader.updateChatActivity(reading, id, true, enabled))
        withTimeout(12_000) {
            while (sender.updateChatActivity(sending, null, false, enabled).typing != 0) delay(200)
        }
    } finally {
        reading.visible = false
        sending.visible = false
        reader.endChatVisit(reading)
        sender.endChatVisit(sending)
        reader.setChatSharing(readerId, room, ChatSharing())
        sender.setChatSharing(senderId, room, ChatSharing())
    }
}
