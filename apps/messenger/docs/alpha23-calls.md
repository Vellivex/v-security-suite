# Messenger Alpha23 calling checks

## Using Calls

Open **Calls** next to search in the inbox. Choose **Voice** or **Video** for a verified contact. For groups, **Call options** opens the group conversation. A three-person call uses a separate verified link between each pair of phones. A larger conference needs the configured conference server and admits up to 20 people. Creating a new call group also creates a private group conversation.

Choose **Share call link** to share a shortcut that expires after 24 hours. Open it with Vellivex or paste it under **Calls → Open call link**. The link works for an existing verified conversation. A change to the group roster invalidates the match. Use **Invite members first** to request or grant group membership separately. The recipient reviews the destination and still chooses whether to start or join a call. No link grants media permission or membership, and a link cannot identify the person who forwarded it.

**Always relay private calls** applies to future direct and three-person calls on this installation. With this setting on, those calls use only the authenticated service’s TURN relay. If the relay is unavailable, the call fails. The relay can see this phone’s network address. Larger conferences already use the conference server. Check this setting again after signing out or changing phones.

**Remember calls while open** starts off. Enabling it keeps up to eight recent conversation shortcuts in memory. Turning it off, leaving Messenger, locking the phone or signing out clears them. The shortcuts never add a server log. Existing encrypted conversation events and the call service’s live session state are separate.

During direct and three-person calls, use **Raise hand**, **Lower hand** or a reaction. Each compatible peer receives the signal on its existing encrypted media connection. The optional controls require an updated peer. A reaction disappears after three seconds. **Flip** requests the other camera on supported phones.

## Checks with synthetic accounts

1. Share a call link and verify that opening it with the app locked first requires unlocking. Confirm that an unrelated account, an expired link, a blocked contact and a changed group cannot start a call. Confirm no microphone or camera activation until explicit consent.
2. Enable relay-only calling. Test voice and video between Wi-Fi and mobile data. Repeat with each phone starting the call, then use a test server without TURN and confirm that the call fails without a direct connection.
3. With three verified members, send reactions, raise and lower a hand and confirm attribution. Turn off the camera, change lenses and lock the phone during a switch. Verify capture stops. For a direct call, verify background audio still works and returning to video requires explicit action.
4. Check that recent shortcuts stay absent by default. Opt in, make a call, then lock the device and confirm that unlocking starts with no shortcuts.
5. Check the larger conference separately on the live deployment with approved test accounts. These browser fixtures exercise two and three endpoints only.

## Local checks

Run the Android unit test class `MessengerCallLinksTest`. The following checks run on the host with Node, Playwright and Chromium. The last two require a local coturn binary.

```sh
node --test tests/messenger-call-consent.test.mjs tests/messenger-group-call-pilot.test.mjs tests/messenger-alpha23-calls.test.mjs
node scripts/test-messenger-call-webrtc.mjs
node scripts/test-messenger-group-call.mjs
node scripts/test-messenger-turn-relay.mjs
node scripts/test-messenger-turn-relay.mjs --group
```

On isolated hosts with no routable network interface, set `CHROME_EXECUTABLE` to a local Chromium launcher that passes `--allow-loopback-in-peer-connection`. The browser fixtures use synthetic devices, local signaling, local discovery and temporary test credentials.
