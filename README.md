<p align="center"><img alt="" src="metadata/en-US/images/icon.png" width="86"></p>

# FossSlack

A small, unofficial Android client for Slack with one active workspace at a time. Read your channels, start a direct message, and get alerts for DMs and mentions. Works without Google Play services. No bundled Firebase SDK, analytics, ads or FossSlack relay server.

[![Android CI](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml/badge.svg)](https://github.com/T-vK/FossSlack/actions/workflows/ci.yml)

<p>
<img src="metadata/en-US/images/phoneScreenshots/1.png" width="23%" alt="Home with Archive, status and availability badges, recent conversations and unread counts">
<img src="metadata/en-US/images/phoneScreenshots/2.png" width="23%" alt="Favorites with drag handles in a custom order">
<img src="metadata/en-US/images/phoneScreenshots/3.png" width="23%" alt="Profile menu with status, availability, account switching and sign-out">
<img src="metadata/en-US/images/phoneScreenshots/4.png" width="23%" alt="Settings with a profile shortcut, theme, language and a private FCM test">
</p>

<details>
<summary>See Home, language settings, threads and scheduled statuses in dark mode</summary>
<p>
<img src="metadata/en-US/images/phoneScreenshots/7.png" width="23%" alt="Home in dark mode">
<img src="metadata/en-US/images/phoneScreenshots/8.png" width="23%" alt="Language picker with Follow system, English, Deutsch, Français and Español">
<img src="metadata/en-US/images/phoneScreenshots/5.png" width="22.4%" alt="Thread with an image, replies and the text formatting toolbar">
<img src="metadata/en-US/images/phoneScreenshots/6.png" width="22.4%" alt="Status editor with presets and scheduling">
</p>
</details>

[About the sample workspace and portrait credits](docs/SCREENSHOTS.md)

## Install FossSlack

- **F-Droid** · [Add the signed repository](https://t-vk.github.io/FossSlack/fdroid/). You can also scan its QR code or paste the full URL from that page into **Settings → Repositories → +**. This is an independent repository.
- **APK** · The first link on the [latest release](https://github.com/T-vK/FossSlack/releases/latest) downloads the APK directly. Both channels ship the same signed file with package ID `io.github.tvk.fossslack`.

FossSlack requires Android 8 or later and a current Android System WebView. Slack regularly [changes which browser versions it accepts](https://slack.com/help/articles/115002037526-System-requirements-for-using-Slack). If the login page reports an unsupported browser, update the WebView provider.

## Sign in

1. Tap **Sign in with Slack**. For cloud messaging, enter your workspace, email and password on the same screen and use **Sign in with password**. Existing web sessions stay signed in after an upgrade. To change one to a password session, use **Profile → Switch account** and sign in again.
2. To remember an account, select the save checkbox before continuing. Saving starts off. You can save the workspace and email without supplying a password.
3. If Slack asks for a code after your password, enter the code from your email, text message or authenticator app and tap **Verify**. You can paste a six-digit code or use a nine-digit recovery code. A rejected code can be replaced without starting over. FossSlack never saves verification codes.
4. For passwordless sign-in or single sign-on, choose **Use Slack’s website**. FossSlack can fill the workspace and email. Complete any password, CAPTCHA or verification prompt on Slack’s page. FossSlack declines optional cookies on recognized banners and handles Slack’s browser handoff.
5. FossSlack checks the session with Slack before opening the inbox. No bot, manually copied token, developer console or separate server is needed.

If Slack rejects a saved password, tap **Edit details** and enter a replacement. Your workspace and email stay on the form. To report a sign-in problem, tap the copy icon beside the failed step and share only that line. It includes the step, HTTP status when available and a short error code. Keep your email, password, verification codes and screenshots private.

### Switch accounts

Tap your profile picture on Home or the profile card at the top of **⋮ → Settings**. This opens your status, availability and account controls.

- **Switch account** lists saved logins by email and workspace. Tap a row to sign in immediately. A password starts direct sign-in. An email-only entry opens Slack’s sign-in page in FossSlack. Complete any verification prompt yourself.
- **Add account** at the bottom of the list opens a blank form. Use **Saved accounts** on that form if you want to review or replace a password before signing in. Editing the email or workspace clears the saved password from that attempt.
- Tap the trash icon beside a saved login and confirm **Forget** to remove it from this phone. Your current session stays signed in.
- **Sign out** is a separate action below the picker. It asks for confirmation and keeps your saved logins.

Canceling or failing a switch leaves your current account signed in. A successful switch to another account replaces the active session, clears its drafts and pending status, and stops its background alerts and Active mode. The new account uses its own notification preferences. Only one account receives messages at a time.

FossSlack connects directly to Slack. Workspaces that require an external identity provider, an approved mobile client or device management may restrict sign-in. Only use FossSlack with workspaces where you have permission. Slack’s [API terms](https://slack.com/terms/api) apply to API use. Slack can change its web session format, live connection and unread summary endpoint at any time.

## Messages and alerts

- **Theme** follows Android by default. Choose **Bright**, **Dark** or **System** under **⋮ → Settings**. This preference stays on the device. Slack’s web sign-in uses a light background.
- **Language** follows Android by default. Choose **English**, **Deutsch**, **Français** or **Español** on the welcome screen or under **⋮ → Settings → Language**. Slack controls the language of its web sign-in. Messages and workspace suggestions keep their original wording.
- **Home** shows recent activity first. Under **Settings → Home**, choose recent activity, name or unread first. Turn on **Group chats** for Favorites, Channels and Direct messages in that order. The sort applies inside each group. Pull down to check for messages immediately. Slack sometimes omits the latest message or exact unread count. Previews load progressively, and a badge such as **3+** means at least three unread messages.
- Tap **Unread** for chats with new messages. Tap the pencil to start a direct message.
- Touch and hold a chat, then choose **Add to favorites** or **Remove from favorites**. With at least two favorites and an empty search, drag the handle on the left to rearrange them. Screen readers offer **Move up** and **Move down**. Your order stays on this device for this workspace and account. Once you set an order, new favorites go to the bottom. The Favorites tab keeps your manual order when you change Home sorting.
- Open a conversation to see recent messages and mark the latest loaded message as read. Tap the reply arrow or reply count to open a thread. Replies stay in the thread. Returning to the conversation restores your draft.
- Messages support common Slack formatting, links, mentions, emoji and Slack-hosted images. Tap a thumbnail to enlarge it and pinch to zoom. Animated files show a still frame. External image hosts are not loaded automatically. Huddles are not supported.
- Tap your picture to see your workspace and full status. Tap the status row to edit or clear it. A workspace suggestion fills in the emoji, text and clear time. You can edit all three. If there are no usable workspace suggestions, FossSlack offers four presets in your app language.
- **Later** schedules one upcoming status on this device. **End of day** clears it at midnight after the chosen start, in your local time zone. Android may delay the start when asleep or offline. Slack clears the published status at its expiration time. FossSlack skips a delayed status if it has already expired.

## Search, channels and message actions

- The Home search field filters chat names on your phone. Tap **Search messages** to submit your query to Slack across the workspace. Inside a conversation, use **⋮ → Search messages** to limit results to that chat. Open a result to see its context without advancing your read marker.
- Choose **⋮ → Browse channels** on Home to find and join public channels. Inside a channel, **⋮ → Add people** lets you review an invitation before sending. Slack controls channel membership and search permissions.
- Open **…** on a message to copy, react, pin or forward it. Forwarding shares the original Slack link after you confirm the destination. Recipients need access to the original conversation. You can edit or delete your own messages if Slack allows it. Tap a reaction to add or remove yours.
- Tap an author’s photo or name to start a direct message with a workspace contact or copy their name. Code blocks preserve indentation, scroll horizontally and have a separate copy action.
- When Slack sends a typing event, Home and the open conversation show who is typing. Indicators clear after the person posts, after six seconds without another event, or when the connection closes.

<details>
<summary>See the chat menu, typing indicators, code blocks and reactions</summary>
<p>
<img src="docs/images/chat-menu.png" width="36%" alt="Conversation options for search, notifications, favorites and invitations">
<img src="docs/images/code-and-reactions.png" width="36%" alt="Channel with a typing indicator, a code block with a copy action and an emoji reaction">
</p>
</details>

## Write messages and share files

- Tap the underlined **A** next to the message field. Select text to format it, or tap a style before typing. The toolbar supports bold, italics, strikethrough, links, inline code, code blocks, quotes and lists. Scroll the toolbar sideways for more options. The draft shows Slack’s formatting characters.
- Tap **+** to attach photos, documents or a code snippet. For snippets, choose the syntax and optionally enter a file name. Review the attachments above the message field and remove any you don’t want. You can send them with or without a caption, including in a thread.
- Select up to 10 files per message. FossSlack limits files to 25 MiB each and snippets to 1 MB of UTF-8 text. Your workspace may have additional restrictions. Android grants access to the selected documents. Leaving the conversation discards unsent attachments and their captions.
- If an upload fails, the draft remains available in the conversation. If Slack doesn’t confirm the final share, check the conversation before retrying to avoid posting twice. FossSlack uses Slack’s [upload URLs](https://docs.slack.dev/reference/methods/files.getUploadURLExternal/) and [completion method](https://docs.slack.dev/reference/methods/files.completeUploadExternal/).

## Slash commands

Start a draft with a slash, for example `/remind me to check the build in 5 minutes`. Tap Send, review the destination and choose **Run command**. For channel reminders, use the actual channel and select a unique name, handle or `@me`. A channel reminder will be visible to its members. Commands go to Slack separately from ordinary messages. A failure keeps the draft for review. Check Slack before retrying an uncertain result. Command availability and interactive responses depend on the workspace and account.

## Archive

Archive is on by default. Turn it off under **Settings → Home** to include muted chats without changing their mute or unread settings. With it on, **Archive** appears above your first Home chat when you have muted or mentions-only conversations. The number beside it counts chats. Tap the row to browse or search them by name. Archive keeps the latest messages first.

| Chat setting | Home and Unread | Archive | Message notifications when enabled |
| --- | --- | --- | --- |
| All activity | Every new message updates Home. Unread shows all unread chats. | Hidden | DMs and mentions |
| Mentions only (channels) | Only mentions move the channel up or count toward Unread. The preview still shows the latest message. | Visible | Mentions |
| Muted | Hidden | Visible | None |

FossSlack reads explicit chat settings when Slack makes them available. Open a chat and choose **⋮ → Chat notifications** to override the setting on this phone. **Use Slack settings** removes that override. Pull down to refresh. Muted favorites stay in Favorites as shortcuts without unread badges. These settings never archive a channel for other people or change Slack preferences.

Your photo and one-to-one chats show the status emoji at bottom left and availability at bottom right. A green dot means active and a hollow ring means away. A missing dot on a contact means Slack hasn’t reported their availability. While the app is open, it asks for presence for up to 100 recent DM partners. Status emoji come from periodically refreshed profiles and can lag behind Slack.

## Availability

Tap your avatar to choose **Active**, **Away** or **Auto**. The dot shows [Slack’s reported availability](https://docs.slack.dev/apis/web-api/user-presence-and-status/), which can lag behind your selection. Scheduled status text and emoji are independent.

Confirm **Active** with an optional timer to return to Auto. While Active, FossSlack sends activity signals in the background. Others may see you as available even when you’re away. To end Active, tap **Use Auto** on the ongoing notification, switch to Auto or Away, or remove FossSlack from Recents. [Swiping the individual notification away](https://developer.android.com/about/versions/14/behavior-changes-all#non-dismissable-notifications) where Android permits it also ends Active. A killed process or reboot ends Active. Pressing Home leaves it running.

## Notifications

Notifications default to on for new accounts. Grant Android notification permission when prompted. Existing choices are preserved. Under **⋮ → Settings → Message notifications**, choose how alerts arrive.

- **Cloud messaging (recommended)** uses FCM through Google Play services or microG with device registration and cloud messaging enabled. Direct password sign-in is required. FossSlack tries this first and keeps checking for messages until a real Slack push verifies delivery. Unsupported accounts, missing providers or failed setup fall back to polling. A periodic job checks for missed top-level messages roughly every 15 minutes when Android permits.
- **WebSockets** keeps the Slack connection open with the screen off and also checks for missed messages. Enable **Warn on disconnect** for a warning after 30 seconds offline. This is off by default. The same option is available when Active keeps the socket open.
- **Polling** checks for unread DMs and mentions roughly every 15 seconds. WebSockets and polling work without Google services and show an ongoing notification.

**Battery use.** FCM normally works with battery optimization on. For Active, WebSockets or polling, unrestricted battery use can help Android keep the connection or checks running during sleep. An ongoing notification alone cannot prevent [Doze network restrictions](https://developer.android.com/training/monitoring-device-state/doze-standby). The battery controls in Settings open Android’s approval or optimization screen. To restore optimization, select FossSlack there and choose **Optimized**.

**Test your phone privately.** Under Cloud messaging, tap **Test FCM in 10 seconds**. Lock the phone. FossSlack asks Slack to send a test to this installation. A matching push produces an **FCM test received** notification. The test posts nothing to any conversation and leaves your delivery method unchanged. An error or timeout appears in Settings. Slack’s mobile notification preferences, quiet hours, desktop activity and chat mutes still affect ordinary messages. [Setup, privacy and limitations](docs/ANDROID_PUSH.md).

After a reboot, unlock the phone once so FossSlack can access its encrypted session. Cloud messaging can wake a closed app. WebSockets and polling attempt to restart after reboot or an app update. Active stays off. After force-stopping FossSlack, reopen it to restart alerts. Android restrictions, a stopped service, Slack rate limits and connection loss can delay or prevent delivery, including the disconnect warning. The warning checks the Slack connection, not end-to-end notification delivery.

## Privacy

Direct sign-in sends the password over HTTPS to Slack after confirming the workspace. If Slack requests verification, tapping **Verify** submits the password together with the code to Slack. Choosing the website skips the password from the app form. When you opt in to saving, it stores the details you entered in the native form after a successful login. Saved entries and the active workspace session are encrypted separately using Android Keystore keys. The app clears WebView cookies and web storage when sign-in ends. API requests go directly to Slack.

**Anyone who can open FossSlack on your unlocked phone can use a saved sign-in.** Saved accounts survive sign-out. Use **Saved accounts → Forget** to remove an entry, or leave saving off on a shared device. FossSlack does not collect credentials typed directly into the web page.

**Cloud messaging is the default when supported.** It gives Slack a token for this installation. Slack’s push payloads travel through Google, including with microG, and can contain message content. FossSlack uses the payload to trigger a check and builds alerts from authenticated Slack data. It encrypts the registration locally. Turning the option off or signing out clears it and requests removal from Slack. Removal can fail if the device is offline or the session has expired.

The app keeps messages, drafts and decoded images in memory. An upcoming status is stored encrypted until it is sent, cancelled or expires. Screenshots are allowed, including on the sign-in page. It saves local favorites, notification and Home preferences, chat overrides, unread mention counts and notification timestamps keyed by hashed identifiers so a restarted listener can avoid duplicate alerts. Android may retain notification previews and history according to your system settings.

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
