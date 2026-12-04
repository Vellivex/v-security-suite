# SPDX-License-Identifier: GPL-3.0-or-later
"""Room capacity for the single-process Vellivex Messenger homeserver."""

import json

from synapse.api.errors import Codes, SynapseError
from synapse.module_api import NOT_SPAM

GROUP_CAPACITY = 100
DEFAULT_BATCH = 10  # Pinned Synapse's ordinary createRoom invite burst.
ENCRYPTION = "m.megolm.v1.aes-sha2"


def is_private_group(config):
    state = {
        event["type"]: event.get("content", {})
        for event in config.get("initial_state", [])
        if isinstance(event, dict) and "type" in event and event.get("state_key", "") == ""
    }
    return (
        bool(config.get("name")) and not config.get("is_direct") and not config.get("creation_content", {}).get("type")
        and config.get("preset", "private_chat") in ("private_chat", "trusted_private_chat")
        and config.get("visibility", "private") == "private"
        and state.get("m.room.encryption", {}).get("algorithm") == ENCRYPTION
        and state.get("m.room.join_rules", {}).get("join_rule", "invite") == "invite"
    )


def joined_contacts(txn, user, invitees):
    # The Android client checks the peer's cross-signing identity. The server can
    # additionally verify each person previously joined a private encrypted
    # two-person room with the creator. A client-supplied contact list is insufficient.
    placeholders = ",".join("?" for _ in invitees)
    txn.execute(
        f"""SELECT peer.user_id, enc_json.json, rule_json.json
            FROM local_current_membership mine
            JOIN local_current_membership peer ON peer.room_id = mine.room_id
            JOIN current_state_events enc ON enc.room_id = mine.room_id AND enc.type = 'm.room.encryption' AND enc.state_key = ''
            JOIN current_state_events rule ON rule.room_id = mine.room_id AND rule.type = 'm.room.join_rules' AND rule.state_key = ''
            JOIN event_json enc_json ON enc_json.event_id = enc.event_id
            JOIN event_json rule_json ON rule_json.event_id = rule.event_id
            WHERE mine.user_id = ? AND mine.membership = 'join' AND peer.membership = 'join'
              AND peer.user_id IN ({placeholders})
              AND NOT EXISTS (SELECT 1 FROM current_state_events other WHERE other.room_id = mine.room_id
                  AND other.type = 'm.room.member' AND other.membership IN ('join','invite')
                  AND other.state_key NOT IN (mine.user_id, peer.user_id))""",
        (user, *invitees),
    )
    return {
        peer for peer, encryption, rules in txn
        if json.loads(encryption)["content"].get("algorithm") == ENCRYPTION
        and json.loads(rules)["content"].get("join_rule") == "invite"
    }


def at_capacity(txn, room, target):
    txn.execute(
        """SELECT NOT EXISTS (SELECT 1 FROM current_state_events WHERE room_id = ?
                  AND type = 'm.room.member' AND state_key = ? AND membership IN ('invite','join'))
              AND EXISTS (SELECT 1 FROM current_state_events WHERE room_id = ?
                  AND type = 'm.room.member' AND membership IN ('invite','join') LIMIT 1 OFFSET ?)""",
        (room, target, room, GROUP_CAPACITY - 1),
    )
    return bool(txn.fetchone()[0])


class MessengerGroupCapacity:
    def __init__(self, config, api):
        self.api = api
        api.register_third_party_rules_callbacks(on_create_room=self.on_create_room)
        api.register_spam_checker_callbacks(user_may_invite=self.user_may_invite, user_may_join_room=self.user_may_join_room)

    async def on_create_room(self, requester, config, is_requester_admin):
        invitees = config.get("invite", [])
        others = config.get("invite_3pid", [])
        if len(invitees) + len(others) <= DEFAULT_BATCH:
            return
        if len(invitees) + len(others) >= GROUP_CAPACITY:
            raise SynapseError(400, "A group can have up to 100 people including its creator.", Codes.INVALID_PARAM)
        user = requester.user.to_string()
        if (others or not is_private_group(config) or any(
            not isinstance(target, str) or target == user or not target.startswith("@")
            or target.partition(":")[2] != self.api.server_name for target in invitees
        ) or len(set(invitees)) != len(invitees)):
            raise SynapseError(400, "Choose distinct local contacts for a private encrypted group.", Codes.INVALID_PARAM)
        known = await self.api.run_db_interaction("vellivex_group_contacts", joined_contacts, user, invitees)
        if known != set(invitees):
            raise SynapseError(403, "Large groups require existing encrypted direct contacts.", Codes.FORBIDDEN)

    async def membership_allowed(self, room, target):
        # On the pinned single-process Synapse, ordinary membership operations
        # hold the per-room membership linearizer through persistence. These
        # callbacks run inside that lock, including each invite in createRoom.
        if await self.api.run_db_interaction("vellivex_group_capacity", at_capacity, room, target):
            state = await self.api.get_room_state(room, [("m.room.encryption", ""), ("m.room.join_rules", "")])
            encryption = state.get(("m.room.encryption", ""))
            rules = state.get(("m.room.join_rules", ""))
            if (encryption and encryption.content.get("algorithm") == ENCRYPTION
                    and rules and rules.content.get("join_rule") == "invite"):
                return Codes.FORBIDDEN
        return NOT_SPAM

    async def user_may_invite(self, inviter, invitee, room_id):
        return await self.membership_allowed(room_id, invitee)

    async def user_may_join_room(self, user_id, room_id, is_invited):
        return await self.membership_allowed(room_id, user_id)
