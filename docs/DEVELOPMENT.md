# Design and test plan

## Scope

FossSlack targets one account, a native inbox, conversations and threads, DM and mention alerts, presence and profile status. It must remain usable without Play services, a hosted relay, administrator-installed workspace integrations or a personal API token pasted into the app.

## Data flow

1. **Identity.** `SignIn` opens Slack over HTTPS. A workspace input becomes a validated Slack hostname. A successful handoff requires the exact Slack client origin, the selected team and a valid session in FossSlack’s own WebView. There is no JavaScript bridge exposed to pages. `SessionStore` encrypts the session with AES-GCM under a non-exported Android Keystore key. Backups and device transfers are excluded. Sign-out clears local state.
2. **Transport.** `SlackRpc` allows named methods at a fixed Slack HTTPS origin. It checks the team returned by `auth.test`, disables redirects and automatic connection retries, and maps errors to safe codes. A separate media client validates each HTTPS redirect, sends credentials only to specific Slack file hosts and caps transfer and bitmap sizes. The foreground WebSocket accepts no redirects. Keep production credentials and private workspaces out of fixtures and CI.
3. **Workspace.** `SlackClient` pages through users and joined conversations. It caches the roster for 30 minutes and membership for three. A new unread room can trigger a refresh sooner. It consults the web client’s undocumented unread summary and falls back to scanning three rooms per poll when unavailable. The fallback can delay alerts in larger workspaces. History starts with the latest 100 messages and incremental catch-up is bounded to five pages. The UI holds at most 500 messages per open conversation.
4. **Lifecycle.** `Controller` owns one polling job for the activity and optional service. Stopping the activity pauses polling unless the service is running. Favorites are local and keyed by a hash of the team, member and room. Missing summaries load independently through at most two concurrent history reads. A preview never marks a message as read. Room reads are serialized. Drafts and in-flight sends are scoped to a room and optional thread. Thread replies use conversations.replies and chat.postMessage with thread_ts. Opening a thread never marks the room read. Switching accounts cancels old work. A failed send keeps the draft for manual retry. Check the conversation before retrying an ambiguous network failure.
5. **Alerts.** `Alerts` deduplicates by Slack message timestamp. It ignores pre-existing unread history on opt-in, self-sent messages, already-read messages and the visible conversation. It checks at most four candidate conversations per pass. The cursor survives service restarts with a maximum catch-up window of 24 hours. `AlertService` uses an opt-in special-use foreground service and two Android notification channels. Each private message preview has a generic public version and a per-conversation immutable PendingIntent.
6. **Live events.** The controller shares one Slack gateway connection between the visible activity and optional real-time listener. The resumed activity checks window focus, screen power and keyguard every 45 seconds while reading. Keyboard and touch events report activity at most once per 20 seconds. Only the most recent foreground input timestamp can survive a handshake, for up to 20 seconds. Backgrounding discards it. After a successful signal, FossSlack reads users.getPresence immediately, after two seconds and again at six seconds if Slack still reports automatic Away. Presence reads are independent of contact loading. A socket connection by itself never makes the indicator green. A validated message frame updates previews and can trigger a real-time alert. Both delivery paths use the same deduplication cursor. Room ID events also refresh the current conversation or inbox, coalescing bursts. The socket closes on stop unless real-time mode is active. The service monitors Android network changes and uses a renewable partial wake lock in real-time mode. A separate warning channel reports sustained socket loss. Automatic restarts check the opt-in flag and notification permission.
7. **Profile.** The status editor reads and sets only the signed-in user’s profile status. A future status uses the same Keystore key with separate authenticated data. A persisted network-constrained JobScheduler job carries no profile details. The foreground timer and job share a lock, discard expired changes and let Slack enforce the requested expiration. Android can delay jobs.
8. **Delivery.** The app ships with open-source client libraries. Slack itself is proprietary, so the F-Droid metadata declares NonFreeNet. Only the signing job needs release keys. See [publishing](RELEASING.md).

## Automated checks

| Layer | What it verifies |
| --- | --- |
| JVM unit | Slack rich text and emoji, profile updates and scheduled changes, thread isolation, identity and origin validation, paging, cursor arithmetic, backoff and cancellation using a virtual clock |
| HTTP integration | Real OkHttp calls to a local MockWebServer with synthetic responses, form encoding, redirects, workspace mismatch, WebSocket events and rate limiting |
| Android instrumentation | Keystore encryption, tamper detection, sign-out, WebView handoff and cookie refusal, encrypted schedules, Compose filtering, image viewer, threads, emoji, status editor, availability and private notifications |
| Device journey | A real activity, Slack client, service and Android notification manager with simulated Slack responses. Covers sending, receiving, read markers, presence, background delivery, notification taps, stopping and signing out |
| Release | Guard tests plus a complete rehearsal with temporary signing keys and the release APK. Verifies APK identity, F-Droid signatures and identical bytes |

Run instrumentation on a clean emulator. These tests manage a disposable local session, post notifications and grant the test app notification permission. No real account is required. Test reports are in `app/build/reports`.

The background test stops the activity, waits for its immediate inbox check to finish, then simulates a new DM and channel mention. It waits in real time for the next scheduled poll without requesting a refresh. Both notifications must be present before the activity resumes. The test then follows each notification to its conversation and checks that opening one leaves the other alert intact. This takes at least 15 seconds and does not simulate prolonged Android Doze.

The real-time journey keeps polling results empty and injects a DM exclusively through the live event stream. It stops the connection, checks that a brief outage remains quiet, waits 30 seconds for the actual Android warning, reconnects and checks cancellation. The Stop action must release the background connection. MockWebServer tests separately exercise the WebSocket handshake, heartbeats, network changes, cooldown and input handling.

## Live smoke check

Use an isolated workspace with permission to test and an up-to-date System WebView. Never place account credentials in a Gradle property, a test fixture or a workflow.

1. Launch the signed build, open the workspace by name and complete Slack’s sign-in prompts. Verify the workspace label and inbox.
2. Send a uniquely identifiable message to your own DM and reopen it. Confirm the sent message appears once. Reply in a thread, check the parent count, and verify formatting and emoji. Measure foreground delivery from a separate session without using manual refresh. Switch to away, verify in Slack, then restore the previous setting.
3. Enable alerts, put the app in the background and have a second consenting test user send a DM and a channel mention. Check both alerts, their destinations and that your own messages produce no alert.
4. Enable real-time mode, put the device to sleep and confirm delivery without manual refresh. On an isolated emulator, interrupt connectivity for over 30 seconds, verify the warning, restore connectivity and check that the warning disappears.
5. Stop alerts, confirm the listener disappears and sign out. Reopen the app to verify that no message or account appears.

The automated journey validates the Android behavior independently of Slack availability. Live sign-in, workspace policy and web session compatibility still require a live check for each candidate.
