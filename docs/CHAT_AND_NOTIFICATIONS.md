# Chat and notification changes

## Delivery and availability

- Trace the transport, fallback and restart paths. Prefer cloud messaging for a new sign-in, request notification permission and preserve choices made on this device. Fall back when the provider, account or registration cannot deliver a test push.
- Give WebSockets and polling distinct names if they use different transports. Make disconnect warnings opt-in. Show battery controls where relevant, including a way to restore optimization. Explain the effect of dismissing the Active notification, stopping the app and setting a timer.
- Exercise permission denial, older preferences, disconnect recovery, FCM failure, the Active action and a service restart.

## Chats and messages

- Long-press a chat for actions. Make Archive optional, keeping it on by default. Keep recent activity as the default Home order, with alphabetical and grouped alternatives. Preserve unread, mute and manual favorite rules.
- Render code blocks as distinct selectable monospace blocks. Offer message copy, reactions, editing and deletion of own messages, pinning and forwarding. Confirm the destination and destructive actions. Show a member menu from chat authors and avatars.
- Display incoming typing events on Home and in the conversation. Handle multiple typists, expiration, incoming messages, reconnects and account switches.
- Use one conversation overflow menu for message search, notification choices and adding people. Offer message search from Home and public channel discovery and joining. Keep pull-to-refresh on Home.
- Cover Slack request mapping and failures, local state transitions, permissions, isolation between conversations and screen interactions. Exercise mutation flows with simulated workspaces so no other people are messaged or invited.

## Release

Run unit and integration tests, Android journeys, lint, release assembly and an F-Droid signing rehearsal. Update the four languages, docs and relevant screenshots. Publish a stable signed release. Verify GitHub, F-Droid, the signer and the upgrade from the previous APK.

## Verification for 0.1.12

- On the Android 14 test emulator, a fresh direct sign-in with notification permission already granted selected cloud messaging and reached **FCM connected** without touching a setting.
- In the test workspace, a disposable self-DM verified an edit with a code block, adding and removing a reaction, pinning and unpinning, workspace and conversation search, and deletion. The test read the message back after each change and confirmed its removal.
- Automated tests covered the socket’s typing frames, multiple authors, expiry and disconnection, the screen and overflow actions, permissions, alert fallback and local ordering. Joining, invitations and forwarding used fixtures. No other workspace members were contacted.
- Android can defer background work. An individual notification swipe is available only where Android permits it. The battery control opens system settings and requires a user decision.
