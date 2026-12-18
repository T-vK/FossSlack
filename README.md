<p align="center"><img alt="" src="metadata/en-US/images/icon.png" width="86"></p>

# FossSlack

A small, unofficial Android client for one Slack workspace. Read your channels, start a direct message, and get alerts for DMs and mentions. No Firebase, Google Play services, analytics, ads or third-party notification relay.

[![Android CI](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml/badge.svg)](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml)

<p>
<img src="metadata/en-US/images/phoneScreenshots/1.png" width="23%" alt="Inbox with direct messages and channels">
<img src="metadata/en-US/images/phoneScreenshots/2.png" width="23%" alt="A channel with a highlighted mention">
<img src="metadata/en-US/images/phoneScreenshots/3.png" width="23%" alt="Start a conversation">
<img src="metadata/en-US/images/phoneScreenshots/4.png" width="23%" alt="Availability and alert settings">
</p>

## Install a preview

- **F-Droid** · [Add the signed repository](https://t-vk.github.io/FossSlack/fdroid/). You can also scan its QR code or paste the full URL from that page into **Settings → Repositories → +**. This is an independent repository.
- **APK** · Download the APK from [GitHub Releases](https://github.com/T-vK/FossSlack/releases). Both channels ship the same signed file with package ID `io.github.tvk.fossslack`.

FossSlack requires Android 8 or later and a current Android System WebView. Slack regularly [changes which browser versions it accepts](https://slack.com/help/articles/115002037526-System-requirements-for-using-Slack). If the login page reports an unsupported browser, update the WebView provider.

## Sign in

1. Tap **Sign in with Slack**. Enter your workspace address, or leave it blank to find workspaces by email.
2. Complete sign-in on Slack’s own website. Workspace sign-in can offer **sign in with a password instead**. Slack may also ask for an email code or a human check such as reCAPTCHA. FossSlack automatically rejects optional cookies on recognized Slack banners and follows Slack’s browser handoff inside the app. If the handoff page changes, you can still select **use Slack in your browser**.
3. When Slack opens the workspace, FossSlack switches to its native inbox. No bot, manually copied token, developer console or separate server is needed.

This preview uses Slack’s **web sign-in** inside the app. It has no privileged access to the official Android app. Workspaces that require an external identity provider, an approved mobile client or device management may block this flow. Only use FossSlack with workspaces where you have permission. Slack’s [API terms](https://slack.com/terms/api) apply to API use. Slack can change its web session format, live connection and unread summary endpoint at any time.

## Messages and alerts

- Search by conversation name, filter unread conversations or tap **New message** to find someone in the workspace.
- Open a conversation to see recent messages and mark the latest loaded message as read. Tap the reply arrow or reply count to open a thread. Replies stay in the thread. Returning to the conversation restores your draft.
- Messages support common Slack formatting, links, mentions, emoji and Slack-hosted images. Tap a thumbnail to enlarge it and pinch to zoom. Animated files show a still frame. External image hosts are not loaded automatically. The composer sends text. Huddles and uploads are not supported.
- Tap your status below the workspace name to choose text and an emoji, use a preset, or clear a status. **Later** schedules one upcoming status on this device. Android may delay the start when asleep or offline. Slack handles automatic expiration once the status has been published. A delayed status whose end time has passed is skipped.
- Tap the workspace name or settings icon. **Set yourself away** sets manual away. Turn it off to restore [automatic presence](https://docs.slack.dev/apis/web-api/user-presence-and-status/). While the app is visible it connects to Slack and signals focus and real interaction. The active indicator reflects what Slack reports. Background alerts do not keep you active.
- Enable **Background alerts** and allow notifications. An ongoing notification has a **Stop** action. Tap a message alert to open its conversation. Alerts cover new unread DMs and mentions in top-level messages. FossSlack uses its own rules and does not mirror Slack’s mute, DND or keyword settings.
- A foreground connection listens for message events and refreshes the affected conversation immediately. As a fallback the inbox is checked about every 15 seconds and the open conversation about every 5 seconds. Background alerts use the inbox checks. This costs battery and data. Android power saving, rate limits and connection loss can delay checks. Reopen FossSlack after a restart or force stop. Do not rely on preview builds for urgent alerts.

## Privacy

The sign-in page belongs to Slack. FossSlack never asks for your password in a native form. It uses the authenticated session for your selected workspace, stores it encrypted with an Android Keystore key, and clears the sign-in WebView’s cookies and web storage. API requests go directly to Slack. The app keeps messages, drafts and decoded images in memory. An upcoming status is stored encrypted until it is sent, cancelled or expires. Screenshots are allowed, including on the sign-in page. It saves the alert preference and timestamps keyed by hashed conversation IDs so a restarted listener can avoid duplicate alerts. Android may retain notification previews and history according to your system settings.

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
