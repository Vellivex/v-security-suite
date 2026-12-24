# Vellivex Keyboard for Android

Vellivex Keyboard is a separate application with its own Android input method. It runs on Android 8 or newer and has no requested permissions, network client, typing history, predictive learning, or clipboard access. Messenger includes the same layout engine in its optional Secure Keyboard. Enabling one integration does not enable the other.

## Standalone setup

1. Install the signed Vellivex Keyboard APK. Open **Vellivex Keyboard** and select **Open Android keyboard settings**.
2. Read the Android warning and enable Vellivex Keyboard if you trust it. Choose **Choose default keyboard**, then select **Vellivex Keyboard**.
3. Tap **Standard** on the keyboard to shuffle. Tap **Secure** to return to a fixed layout. Recognised password fields always shuffle. Use **Show keys** to recover hidden labels. The app’s setup screen offers languages, triggers, contrast, spacing and feedback settings.
4. On an ordinary field in a recognised app, select **Remember this mode for this app** to pin the current mode. Update or forget it from the same row. **Forget all app preferences** clears these choices on the setup screen. The keyboard saves an app-specific preference only after you choose it.
5. To restore your old keyboard, tap **Switch** or reopen **Choose default keyboard**. Select your previous keyboard, then disable Vellivex Keyboard in Android settings if desired.

The app receiving a message, password or other text can read it and may store it. Screen protection applies to windows controlled by Vellivex. Other screens may permit screenshots. A camera can always film the screen. The keyboard cannot override device lock screens, apps that block third-party keyboards, or an app’s own number pad. It does not request accessibility access.

The **After sending** trigger reacts when an app accepts the keyboard's Send action. That action cannot confirm delivery. If the app hides the action or uses only its own send button, the keyboard cannot observe it. It reshuffles when reopened. Select **Every character**, a count, or **Shuffle** for immediate changes.

## Messenger setup

Open **Profile → Hardened tools → Privacy & Security · Secure Keyboard**. Enable protected PIN/code entry, password entry, or automatic secure typing in chats. Existing choices remain protective if access expires. New activation requires current access. In a conversation, use the shield to open the local keyboard. Select **Start secure in this chat** to set a chat-specific preference.

Tap **Done** to return to the conversation or PIN form. Review the result before using Send or Unlock. **Standard** changes only the arrangement inside the local keyboard. To use Android’s keyboard, choose **Use Android keyboard…** and confirm **Clear and switch**. This discards the protected draft for the current visit. Leaving the conversation or backgrounding Messenger clears secure drafts. Explicitly scheduled messages and sent messages follow Messenger's normal retention settings.

## Checks for release testers

Use test accounts and dummy text. A passing host build does not certify any physical device or third-party application. Record Android version, model, app version, result and any restrictions for each check. Keep real passwords and personal chats out of the tests.

| Target | Checks to perform |
| --- | --- |
| WhatsApp, Signal, Telegram and Facebook Messenger | Repeat individually. Enter a draft, toggle Secure, try its own send control, verify the fallback when Send is hidden, then discard the draft. |
| Vellivex Messenger | Check standalone typing with the integrated shield off. Then enable the shield, type in a direct chat and private group, edit, caption and switch away. Check that a protected field never opens the Android IME. |
| SMS and email | Use test recipients. Check a multiline message, emoji, backspace, symbols, a working Send key where available and no duplicate submission. |
| Browser and social apps | Use a local test page or a draft. Check Search, Next, Go and Done. Use a dummy password and verify no character preview. |
| Compatible banking app | Use a test account only. Check whether it accepts a third-party keyboard. Record its own keypad or a blocked IME as a host restriction. Never submit a payment. |
| Notes and documents | Type in each language, switch themes and handedness, change label visibility and restore labels. Rotate the device and test narrow and large text layouts. |
| Android settings and lock screen | Restore the previous keyboard. Verify that a locked device cannot use Vellivex to type or read content. Check accessibility and screenshot behaviour within each app’s limits. |

For each supported host, check a long press, rapid taps, shuffled PIN mode, regular layout, every shuffle trigger and independent sound, vibration, animation and preview switches. Test app-specific defaults in two hosts and confirm that forgetting one does not affect the other. Try offline with safe local dummy text. Verify that no typing is restored after restarting the keyboard. Text retained by the receiving app is under that app’s control.
