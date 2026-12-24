# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise admissions on a disposable media control plane with no external connections."""
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

from synapse.api.errors import Codes, SynapseError
from vellivex_conference import (
    ConferenceAuthority, CONFERENCE_ROOM_EVENTS, MAX_ROOMS, PARTICIPANTS, ROOM_PREFIX,
)
from vellivex_group_calls import Participant


class ConferenceRecovery(unittest.IsolatedAsyncioTestCase):
    options = {}

    def setUp(self):
        self.relay = SimpleNamespace(api=Mock())
        self.config = dict(service_url="https://service.invalid", sfu_url="wss://media.invalid", max_rooms=1, **self.options)
        self.auth = ConferenceAuthority(self.relay, self.config, media=Mock())
        self.auth.policy = AsyncMock(side_effect=lambda room, actors: {a: ("join", ("m", "s")) for a in actors})
        self.auth.rpc = AsyncMock(side_effect=self.rpc)
        self.rooms = {}
        self.down = set()
        self.private = "!private:fixture.invalid"
        self.actors = [Participant(f"@p{n}:fixture.invalid", "test", n, bytes([n])) for n in range(1, 22)]

    def rpc(self, op, name=None):
        if op in self.down:
            raise RuntimeError("private provider response")
        if op == "rooms":
            return set(self.rooms)
        if op == "create":
            self.assertNotIn(name, self.rooms)
            self.rooms[name] = {}
            return "RM_fixture"
        if op == "close":
            self.rooms.pop(name, None)
            return None
        self.assertEqual(op, "roster")
        return dict(self.rooms[name])

    async def ticket(self, actor, room=None):
        result = await self.auth.handle("token", dict(room_id=room or self.private, slot_id="m.call#ROOM",
            url=self.config["sfu_url"], member_id=actor.user + ":" + actor.device), actor)
        self.assertIn("jwt", result)
        return self.auth.sessions[room or self.private]

    async def seats(self, actor):
        return (await self.auth.handle("devices", {"room": self.private}, actor))["devices"]

    async def seat(self, actor):
        call = await self.ticket(actor)
        self.rooms[call.name][call.grants[actor.user].identity] = f"PA_{actor.token_id}"
        return call

    async def test_rejected_idle_ticket_does_not_touch_the_control_socket(self):
        self.auth.policy.side_effect = lambda room, actors: {}
        with self.assertRaises(SynapseError):
            await self.ticket(self.actors[0])
        self.auth.rpc.assert_not_called()

    async def test_idle_control_traffic_pauses_but_ticket_rechecks_and_active_calls_still_sweep(self):
        await self.auth.periodic_sweep()
        self.auth.rpc.reset_mock()
        for _ in range(50):
            await self.auth.periodic_sweep()
        self.auth.rpc.assert_not_called()
        self.rooms[ROOM_PREFIX + "late"] = {}
        active = await self.seat(self.actors[0])
        self.assertEqual(set(self.rooms), {active.name})
        self.down.add("rooms")
        await self.auth.periodic_sweep()
        self.assertTrue(active.retired)
        self.assertFalse(self.auth.sessions)
        self.auth.rpc.reset_mock()
        await self.auth.periodic_sweep()
        self.auth.rpc.assert_not_called()
        self.down.clear()
        self.auth.idle_check = 0
        await self.auth.periodic_sweep()
        self.assertFalse(self.rooms)

    async def test_outage_limits_waiters_and_repeated_provider_calls(self):
        actor = self.actors[0]
        self.auth.pending = 2 * PARTICIPANTS
        with self.assertRaises(SynapseError) as cap:
            await self.ticket(actor)
        self.assertEqual(cap.exception.code, 429)
        self.auth.pending = 0
        self.auth.rpc = ConferenceAuthority.rpc.__get__(self.auth)
        control = self.auth.api.defer_to_thread = AsyncMock(side_effect=TimeoutError("private provider response"))
        with self.assertRaises(TimeoutError):
            await self.ticket(actor)
        for _ in range(3):
            with self.assertRaises(SynapseError) as paused:
                await self.ticket(actor)
            self.assertEqual(paused.exception.code, 503)
        control.assert_awaited_once()
        self.assertEqual(self.auth.pending, 0)
        self.assertFalse(self.auth.sessions)
        self.auth.retry_after = 0
        control.side_effect = lambda fn, op, **kw: self.rpc(op, **kw)
        self.assertTrue(await self.ticket(actor))
        self.assertEqual(self.auth.pending, 0)

    async def test_periodic_check_is_single_flight_and_uses_monotonic_time(self):
        self.auth.sweeping = True
        await self.auth.periodic_sweep()
        self.auth.rpc.assert_not_called()
        self.auth.sweeping = False
        with patch("vellivex_conference.time", monotonic=Mock(return_value=1000)) as timer:
            await self.auth.periodic_sweep()
            self.auth.rpc.reset_mock()
            timer.monotonic.return_value = 1299
            await self.auth.periodic_sweep()
            self.auth.rpc.assert_not_called()
            timer.monotonic.return_value = 1300
            await self.auth.periodic_sweep()
            self.auth.rpc.assert_awaited_once_with("rooms")

    async def test_one_room_can_serve_twenty_but_another_room_waits_for_cleanup(self):
        for actor in self.actors[:PARTICIPANTS]:
            call = await self.seat(actor)
        for actor in self.actors[:PARTICIPANTS]:
            self.assertEqual(len(await self.seats(actor)), 20)
        # A caller with an unused ticket cannot read the audience. Tickets are not seats.
        await self.ticket(self.actors[20])
        self.assertEqual(await self.seats(self.actors[20]), [])
        with self.assertRaises(SynapseError) as rejected:
            await self.ticket(self.actors[0], "!second:fixture.invalid")
        self.assertEqual(rejected.exception.code, 429)
        self.assertEqual(len(self.rooms), 1)
        del self.rooms[call.name]
        await self.auth.sweep()
        self.assertTrue(call.retired)
        self.assertFalse(call.grants)
        self.assertNotEqual((await self.ticket(self.actors[0], "!second:fixture.invalid")).name, call.name)

    async def test_control_outage_denies_tickets_until_cleanup_and_changes_alias(self):
        actor = self.actors[0]
        old = await self.seat(actor)
        self.down.add("rooms")
        await self.auth.sweep()
        self.assertTrue(old.retired)
        self.assertFalse(old.grants)
        self.assertFalse(self.auth.initialized)
        self.assertFalse(self.auth.sessions)
        self.down = {"close"}
        with self.assertRaises(RuntimeError):
            await self.ticket(actor)
        self.assertEqual(len(self.rooms), 1)
        self.down.clear()
        await self.auth.sweep()
        self.assertTrue(self.auth.initialized)
        self.assertFalse(self.rooms)
        self.assertFalse(self.auth.sessions)
        self.assertNotEqual((await self.ticket(actor)).name, old.name)

    async def test_lost_roster_fails_closed_before_the_next_sweep(self):
        actor = self.actors[0]
        old = await self.seat(actor)
        self.down = {"roster", "close"}
        with self.assertRaises(SynapseError) as unavailable:
            await self.seats(actor)
        self.assertEqual(unavailable.exception.code, 503)
        self.assertNotIn("private provider", str(unavailable.exception))
        self.assertTrue(old.retired)
        self.assertFalse(old.grants)
        await self.auth.sweep()
        self.assertIn(old.name, self.rooms)
        self.down.clear()
        await self.auth.sweep()
        self.assertNotIn(old.name, self.rooms)
        self.assertNotEqual((await self.ticket(actor)).name, old.name)

    async def test_sweep_removes_an_unowned_late_create_without_dropping_the_active_call(self):
        old = await self.seat(self.actors[0])
        self.rooms[ROOM_PREFIX + "late"] = {}
        await self.auth.sweep()
        self.assertEqual(set(self.rooms), {old.name})
        self.assertEqual(len(await self.seats(self.actors[0])), 1)

    async def test_unconfirmed_orphan_cleanup_cannot_silently_exceed_the_room_cap(self):
        await self.auth.initialize()
        self.rooms[ROOM_PREFIX + "late"] = {}
        self.down = {"close"}
        await self.auth.sweep()
        self.assertFalse(self.auth.initialized)
        with self.assertRaises(RuntimeError):
            await self.ticket(self.actors[0])
        self.down.clear()
        call = await self.ticket(self.actors[0])
        self.assertEqual(set(self.rooms), {call.name})

    async def test_unrecognised_or_ambiguous_media_seats_never_leak_a_partial_audience(self):
        for fault in ("unexpected", "duplicate", "empty", "over-capacity"):
            with self.subTest(fault=fault):
                old = await self.seat(self.actors[0])
                if fault == "over-capacity":
                    for actor in self.actors[1:]:
                        await self.seat(actor)
                elif fault == "unexpected":
                    self.rooms[old.name]["unknown"] = "PA_extra"
                else:
                    await self.seat(self.actors[1])
                    second = old.grants[self.actors[1].user]
                    self.rooms[old.name][second.identity] = "PA_1" if fault == "duplicate" else ""
                with self.assertRaises(SynapseError) as refused:
                    await self.seats(self.actors[0])
                self.assertEqual(refused.exception.code, 503)
                self.assertTrue(old.retired)
                await self.auth.sweep()
                self.assertFalse(self.rooms)

    def test_host_room_limit_is_an_integer_bounded_by_the_service_limit(self):
        for cap in (None, False, True, "1", 1.5, 0, MAX_ROOMS + 1):
            with self.subTest(cap=cap), self.assertRaises(ValueError):
                ConferenceAuthority(self.relay, {**self.config, "max_rooms": cap}, media=Mock())
        del self.config["max_rooms"]
        self.assertEqual(ConferenceAuthority(self.relay, self.config, media=Mock()).max_rooms, MAX_ROOMS)


class VolatileConference(ConferenceRecovery):
    # Repeat the original room-capacity, outage and revocation tests against the new protocol.
    options = {"volatile_membership": True}

    def test_mode_is_explicit_and_cannot_be_silently_ignored_by_legacy_clients(self):
        default = {k: v for k, v in self.config.items() if k != "volatile_membership"}
        normal = ConferenceAuthority(SimpleNamespace(api=Mock()), default, media=Mock())
        self.assertEqual(normal.capabilities()["protocol"], "matrixrtc")
        normal.api.register_third_party_rules_callbacks.assert_not_called()
        self.assertEqual(self.auth.capabilities(), {
            **normal.capabilities(), "protocol": "matrixrtc-volatile-v1"})
        for invalid in (None, 0, 1, "false", "true", {}, []):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                ConferenceAuthority(self.relay, {**default, "volatile_membership": invalid}, media=Mock())

    async def test_creation_state_and_timeline_hooks_refuse_only_conference_records(self):
        hooks = self.auth.api.register_third_party_rules_callbacks.call_args.kwargs
        check, create = hooks["check_event_allowed"], hooks["on_create_room"]
        for kind in CONFERENCE_ROOM_EVENTS:
            event = SimpleNamespace(type=kind)
            with self.subTest(kind=kind):
                with self.assertRaises(SynapseError) as rejected:
                    await check(event, {})
                self.assertEqual(rejected.exception.code, 403)
                self.assertEqual(await self.auth.member_event(event), Codes.FORBIDDEN)
                with self.assertRaises(SynapseError):
                    await create(None, {"initial_state": [{"type": kind}]}, False)
        for kind in ("m.room.encryption", "m.room.encrypted", "m.room.member", "m.reaction", "m.room.message"):
            self.assertEqual(await check(SimpleNamespace(type=kind), {}), (True, None))
            await create(None, {"initial_state": [{"type": kind}]}, False)
        with self.assertRaises(SynapseError) as rejected:
            await self.auth.enable({"room": self.private, "expectedPowerEvent": "$example"}, self.actors[0], None)
        self.assertEqual(rejected.exception.code, 403)
        self.assertFalse(self.auth.power_edits)

    async def test_no_spectator_or_replaced_session_can_read_a_roster(self):
        first, second, spectator = self.actors[:3]
        await self.seat(first)
        await self.seat(second)
        for invalid in (spectator, Participant(first.user, first.device, 900, first.device_key),
                        Participant(first.user, "replacement", first.token_id, first.device_key)):
            with self.assertRaises(SynapseError) as rejected:
                await self.seats(invalid)
            self.assertEqual(rejected.exception.code, 403)
        await self.ticket(spectator)
        self.assertEqual(await self.seats(spectator), [])
        self.assertEqual([row[0] for row in await self.seats(first)], [first.user, second.user])

    async def test_departure_hides_seat_immediately_and_unused_grant_expires(self):
        first, second = self.actors[:2]
        call = await self.seat(first)
        await self.seat(second)
        grant = call.grants[second.user]
        del self.rooms[call.name][grant.identity]
        self.assertEqual([row[0] for row in await self.seats(first)], [first.user])
        self.assertEqual(await self.seats(second), [])
        # Retain the binding only through the provider's token-validation grace period.
        grant.issued -= 91
        await self.auth.sweep()
        self.assertNotIn(second.user, call.grants)
        with self.assertRaises(SynapseError):
            await self.seats(second)

    async def test_changed_trust_while_reading_media_retires_room_before_reply(self):
        first, second = self.actors[:2]
        call = await self.seat(first)
        await self.seat(second)

        def revoke(operation, **fields):
            if operation == "roster":
                self.auth.policy.side_effect = lambda room, actors: {
                    actor: ("new-join" if actor == second else "join", ("m", "s")) for actor in actors}
            return self.rpc(operation, **fields)

        self.auth.rpc.side_effect = revoke
        with self.assertRaises(SynapseError) as rejected:
            await self.seats(first)
        self.assertEqual(rejected.exception.code, 403)
        self.assertTrue(call.retired)
        self.assertFalse(call.grants)
        self.assertFalse(self.rooms)
        self.assertFalse(self.auth.sessions)


class ConferenceCapacity(unittest.TestCase):
    def setUp(self):
        self.scenario = dict(people=20, seconds=600, audio_kbps=40, video_kbps=400,
                             remote_videos=19, overhead_percent=25)

    def test_only_the_remote_video_count_changes_between_selected_camera_and_full_grid(self):
        from deploy.conference_capacity import estimate
        grid = estimate(**self.scenario)
        single = estimate(**{**self.scenario, "remote_videos": 1})
        self.assertEqual(grid["incoming_bytes"], single["incoming_bytes"])
        self.assertEqual(grid["outgoing_bytes"], 15_675_000_000)
        self.assertEqual(single["outgoing_bytes"], 2_175_000_000)
        self.assertIsNone(single["outgoing_estimate_fits"])

    def test_allowance_and_existing_load_are_both_required_for_a_comparison(self):
        from deploy.conference_capacity import estimate
        audio = {**self.scenario, "video_kbps": 0, "remote_videos": 0}
        result = estimate(**audio, remaining_bytes=2_000_000_000, reserve_bytes=575_000_000)
        self.assertEqual(result["outgoing_bytes"], 1_425_000_000)
        self.assertEqual(result["combined_bytes"], 1_500_000_000)
        self.assertTrue(result["outgoing_estimate_fits"])
        too_small = estimate(**audio, remaining_bytes=2_000_000_000, reserve_bytes=575_000_001)
        self.assertFalse(too_small["outgoing_estimate_fits"])
        for change in (dict(people=21), dict(remote_videos=20), dict(seconds=0), dict(audio_kbps=-2),
                       dict(remaining_bytes=3), dict(reserve_bytes=1), dict(video_kbps=0),
                       dict(remaining_bytes=3, reserve_bytes=4), dict(overhead_percent=False)):
            with self.subTest(change=change), self.assertRaises(ValueError):
                estimate(**{**self.scenario, **change})
