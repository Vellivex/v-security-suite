package com.vellivex.messenger

import org.json.JSONObject

/** Only explicitly selected identifiers may enter Matrix account data. Never encode the local policy here. */
internal enum class BlockList(val event: String, val field: String) {
    Contacts("m.ignored_user_list", "ignored_users"),
    Groups("com.vellivex.messenger.blocked_rooms.v1", "blocked_rooms");

    fun valid(id: String): Boolean = when (this) {
        Contacts -> matrixUserId(id) == id
        Groups -> id.startsWith('!') && id.length in 2..512 && id.all { it.code in 33..126 }
    }
}

internal data class AccountBlocks(val users: Set<String>, val rooms: Set<String>) {
    fun ids(list: BlockList) = if (list == BlockList.Contacts) users else rooms

    fun replace(list: BlockList, ids: Set<String>) =
        if (list == BlockList.Contacts) copy(users = ids) else copy(rooms = ids)
}

internal data class BlockSyncStatus(val current: Boolean = false, val revision: Long = 0)

/**
 * Matrix updates the complete account event with a single PUT. Read the server first,
 * preserve other clients' fields, and confirm the resulting membership before relaxing any block.
 * Two simultaneous writes on separate devices still have Matrix's last-write-wins semantics.
 */
internal class MatrixBlockLists(
    private val get: (BlockList) -> JSONObject?,
    private val put: (BlockList, JSONObject) -> Unit,
) {
    private fun read(list: BlockList, previous: Set<String>): JSONObject {
        val document = get(list)
        if (document == null) {
            // A missing event is a normal first-use response. Never erase a known list on a 404.
            check(previous.isEmpty())
            return JSONObject().put(list.field, JSONObject())
        }
        ids(list, document)
        return document
    }

    private fun ids(list: BlockList, document: JSONObject): Set<String> {
        val values = document.getJSONObject(list.field)
        return values.keys().asSequence().onEach { id ->
            require(list.valid(id) && values.opt(id) is JSONObject)
        }.toSet()
    }

    fun load(previous: AccountBlocks?): AccountBlocks {
        fun loadList(list: BlockList) = ids(list, read(list, previous?.ids(list).orEmpty()))
        return AccountBlocks(loadList(BlockList.Contacts), loadList(BlockList.Groups))
    }

    fun change(previous: AccountBlocks, list: BlockList, id: String, block: Boolean): AccountBlocks {
        require(list.valid(id))
        val document = read(list, previous.ids(list))
        val entries = document.getJSONObject(list.field)
        if (entries.has(id) == block) return previous.replace(list, ids(list, document))
        if (block) entries.put(id, JSONObject()) else entries.remove(id)
        val expected = ids(list, document)
        put(list, document)
        val actual = ids(list, checkNotNull(get(list)))
        check(expected == actual)
        return previous.replace(list, actual)
    }
}
