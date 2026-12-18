# Design and test plan

## Scope

The first release targets a single account, a native inbox, top-level text conversations, DMs and mentions, and an explicit away switch. It must remain usable without Play services, a hosted relay, administrator-installed workspace integrations or a personal API token pasted into the app.

## Data flow

1. **Identity.** `SignIn` opens Slack over HTTPS. A workspace input becomes a validated Slack hostname. A successful handoff requires the exact Slack client origin, the selected team and a valid session in FossSlack’s own WebView. There is no JavaScript bridge exposed to pages. `SessionStore` encrypts the session with AES-GCM under a non-exported Android Keystore key. Backups and device transfers are excluded. Sign-out clears local state.
2. **Transport.** `SlackRpc` allows named methods at a fixed Slack HTTPS origin. It checks the team returned by `auth.test`, disables redirects and automatic connection retries, and maps errors to safe codes. Only the RPC implementation handles HTTP. Keep production credentials and private workspaces out of fixtures and CI.
3. **Workspace.** `SlackClient` pages through users and joined conversations. It caches the roster for 30 minutes and membership for three. A new unread room can trigger a refresh sooner. It consults the web client’s undocumented unread summary and falls back to scanning three rooms per poll when unavailable. The fallback can delay alerts in larger workspaces. History starts with the latest 100 messages and incremental catch-up is bounded to five pages. The UI holds at most 500 messages per open conversation.
4. **Lifecycle.** `Controller` owns one polling job for the activity and optional service. Stopping the activity pauses polling unless the service is running. Room reads are serialized. Drafts and in-flight sends are scoped to a room. Switching accounts cancels old work. A failed send keeps the draft for manual retry. Check the conversation before retrying an ambiguous network failure.
5. **Alerts.** `Alerts` deduplicates by Slack message timestamp. It ignores pre-existing unread history on opt-in, self-sent messages, already-read messages and the visible conversation. It checks at most four candidate conversations per pass. The cursor survives service restarts with a maximum catch-up window of 24 hours. `AlertService` uses an opt-in special-use foreground service and two Android notification channels. Each private message preview has a generic public version and a per-conversation immutable PendingIntent.
6. **Delivery.** The app ships with open-source client libraries. Slack itself is proprietary, so the F-Droid metadata declares NonFreeNet. Only the signing job needs release keys. See [publishing](RELEASING.md).

## Automated checks

| Layer | What it verifies |
| --- | --- |
| JVM unit | Slack text, identity and origin validation, paging, cursor arithmetic, backoff and cancellation using a virtual clock |
| HTTP integration | Real OkHttp calls to a local MockWebServer with synthetic responses, form encoding, redirects, workspace mismatch and rate limiting |
| Android instrumentation | Keystore encryption, tamper detection, sign-out, Compose filtering, messaging, availability and private notifications |
| Device journey | A real activity, Slack client, service and Android notification manager with simulated Slack responses. Covers sending, receiving, read markers, presence, background delivery, notification taps, stopping and signing out |
| Release | Guard tests plus a complete rehearsal with temporary signing keys and the release APK. Verifies APK identity, F-Droid signatures and identical bytes |

Run instrumentation on a clean emulator. These tests manage a disposable local session, post notifications and grant the test app notification permission. No real account is required. Test reports are in `app/build/reports`.

The background test stops the activity, waits for its immediate inbox check to finish, then simulates a new DM and channel mention. It waits in real time for the next scheduled poll without requesting a refresh. Both notifications must be present before the activity resumes. The test then follows each notification to its conversation and checks that opening one leaves the other alert intact. This takes at least 15 seconds and does not simulate prolonged Android Doze.

## Live smoke check

Use an isolated workspace with permission to test and an up-to-date System WebView. Never place account credentials in a Gradle property, a test fixture or a workflow.

1. Launch the signed build, open the workspace by name and complete Slack’s sign-in prompts. Verify the workspace label and inbox.
2. Send a uniquely identifiable message to your own DM and reopen it. Confirm the sent message appears once. Switch to away, verify in Slack, then restore the previous setting.
3. Enable alerts, put the app in the background and have a second consenting test user send a DM and a channel mention. Check both alerts, their destinations and that your own messages produce no alert.
4. Stop alerts, confirm the listener disappears and sign out. Reopen the app to verify that no message or account appears.

The automated journey validates the Android behavior independently of Slack availability. Live sign-in, workspace policy and web session compatibility still require a live check for each candidate.
