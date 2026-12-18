<p align="center"><img alt="" src="metadata/en-US/images/icon.png" width="86"></p>

# FossSlack

A small, unofficial Android client for one Slack workspace. Read your channels, start a direct message, and get alerts for DMs and mentions. No Firebase, Google Play services, analytics, ads or third-party notification relay.

[![Android CI](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml/badge.svg)](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml)

<p>
<img src="metadata/en-US/images/phoneScreenshots/1.png" width="23%" alt="Home with recent conversations, unread counts and the search bar">
<img src="metadata/en-US/images/phoneScreenshots/2.png" width="23%" alt="Favorites with drag handles in a custom order">
<img src="metadata/en-US/images/phoneScreenshots/3.png" width="23%" alt="Profile menu with status and availability controls">
<img src="metadata/en-US/images/phoneScreenshots/4.png" width="23%" alt="Theme, real-time alerts and battery settings">
</p>

<details>
<summary>See Home, theme settings, threads and scheduled statuses in dark mode</summary>
<p>
<img src="metadata/en-US/images/phoneScreenshots/7.png" width="23%" alt="Home in dark mode">
<img src="metadata/en-US/images/phoneScreenshots/8.png" width="23%" alt="Theme selector with Dark selected">
<img src="metadata/en-US/images/phoneScreenshots/5.png" width="22.4%" alt="Message thread with an image, emoji and replies">
<img src="metadata/en-US/images/phoneScreenshots/6.png" width="22.4%" alt="Status editor with presets and scheduling">
</p>
</details>

## Install FossSlack

- **F-Droid** · [Add the signed repository](https://t-vk.github.io/FossSlack/fdroid/). You can also scan its QR code or paste the full URL from that page into **Settings → Repositories → +**. This is an independent repository.
- **APK** · The first link on the [latest release](https://github.com/T-vK/FossSlack/releases/latest) downloads the APK directly. Both channels ship the same signed file with package ID `io.github.tvk.fossslack`.

FossSlack requires Android 8 or later and a current Android System WebView. Slack regularly [changes which browser versions it accepts](https://slack.com/help/articles/115002037526-System-requirements-for-using-Slack). If the login page reports an unsupported browser, update the WebView provider.

## Sign in

1. Tap **Sign in with Slack**. Enter your workspace address, or leave it blank to find workspaces by email.
2. Complete sign-in on Slack’s own website. Workspace sign-in can offer **sign in with a password instead**. Slack may also ask for an email code or a human check such as reCAPTCHA. FossSlack automatically rejects optional cookies on recognized Slack banners and follows Slack’s browser handoff inside the app. If the handoff page changes, you can still select **use Slack in your browser**.
3. When Slack opens the workspace, FossSlack switches to its native inbox. No bot, manually copied token, developer console or separate server is needed.

FossSlack uses Slack’s **web sign-in** inside the app. It has no privileged access to the official Android app. Workspaces that require an external identity provider, an approved mobile client or device management may block this flow. Only use FossSlack with workspaces where you have permission. Slack’s [API terms](https://slack.com/terms/api) apply to API use. Slack can change its web session format, live connection and unread summary endpoint at any time.

## Messages and alerts

- **Theme** follows Android by default. Choose **Bright**, **Dark** or **System** under **⋮ → Account and alerts**. This preference stays on the device. Slack’s web sign-in uses a light background.
- **Home** shows chats and channels together, newest first. Search filters by name. Pull down to check for messages immediately. Slack sometimes omits the latest message or exact unread count. Previews load progressively, and a badge such as **3+** means at least three unread messages.
- Tap **Unread** for chats with new messages. Tap the pencil to start a direct message.
- Touch and hold a chat to add it to **Favorites** or remove it. With at least two favorites and an empty search, drag the handle on the left to rearrange them. Screen readers offer **Move up** and **Move down**. Your order stays on this device for this workspace and account. Once you set an order, new favorites go to the bottom. Home and Unread still show the latest messages first.
- Open a conversation to see recent messages and mark the latest loaded message as read. Tap the reply arrow or reply count to open a thread. Replies stay in the thread. Returning to the conversation restores your draft.
- Messages support common Slack formatting, links, mentions, emoji and Slack-hosted images. Tap a thumbnail to enlarge it and pinch to zoom. Animated files show a still frame. External image hosts are not loaded automatically. The composer sends text. Huddles and uploads are not supported.
- Your status emoji sits in the center of your picture. Tap your picture to see your workspace and full status. Tap the status row to choose text and an emoji, use a preset, or clear a status. **Later** schedules one upcoming status on this device. Android may delay the start when asleep or offline. Slack handles automatic expiration once the status has been published. A delayed status whose end time has passed is skipped.

## Availability

Tap your avatar to choose an availability mode. You’ll find the same control in **⋮ → Account and alerts**. The selected mode describes what FossSlack does. The dot shows [Slack’s reported availability](https://docs.slack.dev/apis/web-api/user-presence-and-status/), which can lag or differ from the selected mode. FossSlack subscribes to your own availability and falls back to asking Slack directly when live updates are unavailable. A scheduled profile status changes the text and emoji independently.

- **Auto** is the default. FossSlack reports foreground input and checks every 45 seconds that the unlocked phone still has the app in focus while you read. Pull down to refresh availability and messages.
- **Away** sets Slack’s manual override. Switching to Auto or Active clears it.
- **Active** asks Slack to use automatic presence and sends an activity signal every 20–25 seconds, including in the background. A real input signal restarts the timer. Others may see you as available even when you’re away. The signal contains a type, ID and reason. It contains no typed text or touch coordinates. Slack controls the final result.

Active mode requires notifications and can significantly increase battery use. Its ongoing notification has a **Use Auto** action that leaves your message alerts unchanged. **Stop all** also turns off message alerts. Active mode does not turn on DM or mention alerts by itself. Android may let you dismiss an ongoing notification. Use the availability selector to check the current mode.

## Notifications

Open **⋮ → Account and alerts** and allow notifications. Choose how to receive direct messages and mentions. Use **Stop** or **Stop all** in the ongoing notification to turn off background checks. Tap a message notification to open its conversation or thread. FossSlack uses its own rules and does not mirror workspace mute, DND or keyword settings.

- **Background alerts** checks for unread DMs and mentions about every 15 seconds. The open app also uses live events and refreshes the current conversation about every 5 seconds.
- **Real-time alerts** includes background checks and keeps the Slack connection open with the screen off. Incoming messages can trigger alerts immediately. The app attempts to reconnect after network changes and warns once after detecting a continuous 30-second disconnect. The warning clears on recovery. Checks catch up on top-level messages and may miss thread-only replies while offline.
- **Allow unrestricted battery use** opens an Android prompt. Only you can approve the exemption. Real-time mode keeps the CPU awake for socket heartbeats, which can substantially increase battery use. A live connection may affect Slack’s automatic presence even without activity signals.

Active mode and real-time alerts attempt to restart after reboot or an app update. After force-stopping FossSlack, reopen it to restart alerts. Android restrictions, a stopped service, Slack rate limits and connection loss can delay or prevent delivery, including the disconnect warning. The warning checks the Slack connection, not end-to-end notification delivery.

## Privacy

The sign-in page belongs to Slack. FossSlack never asks for your password in a native form. It uses the authenticated session for your selected workspace, stores it encrypted with an Android Keystore key, and clears the sign-in WebView’s cookies and web storage. API requests go directly to Slack. The app keeps messages, drafts and decoded images in memory. An upcoming status is stored encrypted until it is sent, cancelled or expires. Screenshots are allowed, including on the sign-in page. It saves local favorites, the Active mode preference, alert preferences and timestamps keyed by hashed conversation IDs so a restarted listener can avoid duplicate alerts. Android may retain notification previews and history according to your system settings.

**Sign out** removes this device’s saved session and notification state. To revoke a session at Slack, use Slack’s account settings. Never include a password, cookie, session token, or private messages in a bug report.

## Build and test

Use JDK 17, Android SDK 35 and the included Gradle wrapper. Set `ANDROID_HOME` to the SDK path or set `sdk.dir` in an untracked `local.properties`.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
# With a disposable emulator connected
./gradlew :app:connectedDebugAndroidTest
```

[Design and test plan](docs/DEVELOPMENT.md) · [Automated builds, releases and repository signing](docs/RELEASING.md)

## License

[GPL-3.0-or-later](LICENSE). The Unicode shortcode table is derived from [emoji-data](https://github.com/iamcal/emoji-data) under its [MIT license](app/src/main/resources/fossslack-emoji-license.txt). FossSlack is independent of Slack Technologies and Salesforce. Slack is a trademark of its owner.
