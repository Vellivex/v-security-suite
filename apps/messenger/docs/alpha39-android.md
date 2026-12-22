# Vellivex Messenger Alpha 39 for Android

Back up first and keep your recovery key. Install the signed test update over the existing app on both phones. Keep your app data. Use fictional chats.

## If a call stays on Connecting

1. Open **Calls → Call settings** on both phones. Keep **Always relay private calls** on for this test. A relay-only call stops if the relay is unavailable.
2. On one phone, choose **Test relay audio → Run test**. Keep it unlocked. When it finishes, do the same on the other phone. Allow a short pause between tests and calls.
3. If both say **Audio travelled both ways**, make a voice call and answer with the screen on. Speak in both directions. Reverse the call, then try locking a phone after the call connects.
4. If a call stalls, note the exact line under **Connecting** on each phone and whether it was on Wi-Fi or mobile data. Avoid sharing contact names, call links or screenshots of private chats.

The check sends two short streams of generated sound through the relay and looks for incoming audio packets at both ends on this phone. It uses no microphone, camera, contact or loudspeaker. Stop it whenever you like. The relay sees your IP address. Test traffic counts towards the shared allowance. Success cannot confirm another phone’s network, microphone, speaker or background behaviour.

| Result | What to check |
| --- | --- |
| Relay settings unavailable | Confirm that Messenger is signed in and online and the trial is still available. |
| Couldn’t reach the relay | The phone could not get both relay connections. Try another network. |
| Relay route failed | The two relay connections could not reach each other. Note the network and time. |
| Connected without audio | A route was selected but audio packets did not arrive in both directions. |
| Relay busy during a call | Give earlier calls time to release their connections before trying again. |

With Always relay enabled, private calls try UDP first when the service offers matching UDP and TCP routes. If a phone cannot reach the relay or does not receive the first audio packets, it can use TCP on the same relay for the retry. A phone already receiving audio can keep its working connection. Audio playback now has a separate player, with a recovery check after screen sleep. These are test changes. A phone-to-phone call still needs to be verified.

## Check alerts

Open the profile settings and tap **Check background delivery**. Review Android’s notification permissions, message and call channels, battery and data restrictions and full-screen alerts. Tap a settings row to review it in Android. The check leaves your choices in place. Quiet hours and mutes still apply.

Open an individual chat’s notification settings and switch on **Hide notification details**. Send a new test message from another account. Check that its notification hides details and offers no quick reply. A second chat keeps its own setting.

## Group calls

The regular call service supports up to three people. The separate 20-person conference requires a server trial. Installing this update does not enable that service. The [conference test guide](../pilots/conference/README.md) describes the isolated test and withdrawal procedure.
