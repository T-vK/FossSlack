# Design and test plan

## Scope

FossSlack uses one active account at a time, a native inbox, conversations and threads, DM and mention alerts, presence and profile status. It must remain usable without Play services, a hosted relay, administrator-installed workspace integrations or a personal API token pasted into the app.

## Data flow

1. **Identity.** `SignIn` opens Slack over HTTPS. A workspace input becomes a validated Slack hostname. Direct password login checks the workspace URL before submitting credentials. A web handoff requires the exact Slack client origin, the selected team and a valid session in FossSlack’s own WebView. There is no JavaScript bridge exposed to pages. `SessionStore` encrypts the session with AES-GCM under a non-exported Android Keystore key. Backups and device transfers are excluded. Sign-out clears local state.
2. **Transport.** `SlackRpc` allows named methods at a fixed Slack HTTPS origin. It checks the team returned by `auth.test`, disables redirects and automatic connection retries, and maps errors to safe codes. A separate media client validates each HTTPS redirect, sends credentials only to specific Slack file hosts and caps transfer and bitmap sizes. The foreground WebSocket accepts no redirects. Keep production credentials and private workspaces out of fixtures and CI.
3. **Workspace.** `SlackClient` pages through users and joined conversations. Native sessions use `client.userBoot` for membership and `client.counts` for activity. Web sessions use `users.conversations` for membership. It caches the roster for 30 minutes and membership for three. A new unread room can trigger a refresh sooner. It consults the web client’s undocumented unread summary and falls back to scanning three rooms per poll when unavailable. The fallback can delay alerts in larger workspaces. History starts with the latest 100 messages and incremental catch-up is bounded to five pages. The UI holds at most 500 messages per open conversation.
4. **Lifecycle.** `Controller` owns one polling job for the activity and optional service. Stopping the activity pauses polling unless the service is running. Favorites are local and keyed by a hash of the team, member and room. Until the first drag, Favorites uses the same recency order as Home. Dragging or an accessibility move saves a list of the hashed keys. The UI freezes the rows during a drag and commits a move relative to the next chat ID on release. Filtering disables reordering. Missing summaries load independently through at most two concurrent history reads. A preview never marks a message as read. Room reads are serialized. Drafts and in-flight sends are scoped to a room and optional thread. Thread replies use conversations.replies and chat.postMessage with thread_ts. Opening a thread never marks the room read. Switching accounts cancels old work. A failed send keeps the draft for manual retry. Check the conversation before retrying an ambiguous network failure.
5. **Alerts.** `Alerts` deduplicates by Slack message timestamp. It ignores pre-existing unread history on opt-in, self-sent messages, already-read messages and the visible conversation. It checks at most four candidate conversations per pass. The cursor survives service restarts with a maximum catch-up window of 24 hours. `AlertService` uses an opt-in special-use foreground service and separate channels for the listener, messages and disconnect warnings. Each private message preview has a generic public version and a per-conversation immutable PendingIntent.
6. **Live events.** The controller shares one Slack gateway connection between the visible activity and optional real-time listener. The resumed activity checks window focus, screen power and keyguard every 45 seconds while reading. Keyboard and touch events report activity at most once per 20 seconds. Only the most recent foreground input timestamp can survive a handshake, for up to 20 seconds. Backgrounding discards it. After a successful signal, FossSlack reads users.getPresence immediately, after two seconds and again at six seconds if Slack still reports automatic Away. Presence reads are independent of contact loading. A presence_sub request includes the signed-in member and, in the foreground, up to 100 recent DM partners. The client clears contact dots when disconnected, unsubscribes from contacts in the background and retries just the signed-in member if Slack rejects the batch. Single or batched presence_change events drive the dot while connected. Manual Away has priority. Missing or rejected subscriptions fall back to users.getPresence. Disconnecting clears the live state. A socket connection by itself never makes the indicator green. A validated message frame updates previews and can trigger a real-time alert. Both delivery paths use the same deduplication cursor. Room ID events also refresh the current conversation or inbox, coalescing bursts. Active mode is a local preference. The server receives auto, then a tickle with reason polling on a randomized 20–25 second interval. A queued input tickle with reason keydown restarts the timer. Background rechecks at two and six seconds run only while connected in Active mode if the last result was automatic Away. A new gateway connection resumes the loop. Auto, Away, logout, a remote manual Away or the ongoing notification’s Use Auto action stops the loop. The socket closes on stop unless Active or real-time alerts are enabled. Both share a foreground service, a network callback, a renewable partial wake lock and a single ongoing notification. A separate warning channel reports sustained socket loss. Automatic restarts check the opt-in flag and notification permission.
7. **Profile.** The status editor reads and sets only the signed-in user’s profile status. A future status uses the same Keystore key with separate authenticated data. A persisted network-constrained JobScheduler job carries no profile details. The foreground timer and job share a lock, discard expired changes and let Slack enforce the requested expiration. Android can delay jobs.
8. **Delivery.** The app ships with open-source client libraries. Slack itself is proprietary, so the F-Droid metadata declares NonFreeNet. Only the signing job needs release keys. See [publishing](RELEASING.md).

## Signing in and switching accounts

The optional native form keeps typed fields in memory. On the form, selecting an account fills its workspace and email. On the profile sheet, tapping a saved row explicitly starts sign-in. Only an opaque ID goes to the sign-in screen. It resolves that selection against the current vault, starts a single attempt and clears the selection on web handoff so Back cannot trigger a second submission. Read a password only on submission with the identity unchanged. Removing a saved entry requires confirmation and leaves the active session alone. `SavedAccounts` seals each password separately from its encrypted index and uses a different Keystore key from `SessionStore`. Never include page data or passwords in diagnostics. A lost key requires explicit deletion of inaccessible entries.

`SlackPasswordLogin` uses fixed HTTPS endpoints for workspace lookup and password sign-in. Each request is one-shot and excludes cookies and redirects. A `missing_pin` challenge keeps the in-progress login in memory. An explicit Verify action sends the password and code to the original team. The code is kept out of saved state and the vault. Unknown responses do not establish an SSO requirement. The web option and the interactive fallback pass only workspace and email. A failed password is never automatically resubmitted. The app validates the new session with `auth.test` before replacing the old session and saving any opted-in details. The device tests use offline HTML, a synthetic workspace, and isolated Keystore aliases. The mock HTTP test covers a rejected code followed by a successful correction, account validation and push registration.

A structured Slack rejection with `ok: false` can carry a verification prompt even on an HTTP 4xx response. Rate limits, redirects and server errors take precedence. Only successful HTTP responses with `ok: true` can advance the lookup or supply a session. The Android sign-in test exercises a rejected saved password, editing the password, successive email and authenticator prompts over HTTP 403 and 401, and a successful session check using a local interceptor.

For a failed direct login, ask for the copied diagnostic line alone. `LoginDiagnostic` limits it to a fixed step, an optional HTTP status and a short machine code. A value that resembles a form entry or fails the code filter becomes `unrecognized_error`. Keep response bodies, headers, workspace names and account details out of diagnostics and logs.

## Archive and alerts

The read-only `users.prefs.get` request runs alongside inbox loading. Use explicit muted conversation or user IDs and per-chat mobile settings, falling back to desktop overrides. A global mentions default does not archive every channel. Reuse a successful response for three minutes. A manual refresh can fetch sooner, subject to retry delays. When the request fails, retain the last successful snapshot in memory. A new session without a snapshot can only use room flags and local overrides.

`Archive` combines these preferences with a local override keyed by a hash of the workspace, member and room. Raw rooms preserve the latest message and Slack read markers. Home and Unread project the same data through `Room.regular()`. For mentions-only rooms, save a separate sort timestamp and mention count. Live events and history previews supply exact timestamps. When only an increased count is available, a provisional position can be corrected when the mention is found. Both alert paths skip muted chats and advance their cursors. A local override never calls a Slack write method.

## Locales and workspace suggestions

The welcome screen and Settings share a language picker. Android 13 and later store the choice through `LocaleManager`. Older versions use the localized activity and service contexts. Resolve app labels, errors and generated message previews from string resources at display time. Keep user text, Slack web content and workspace suggestions in their original language.

Opening the status editor requests `team.prefs.get`. When the preference is absent or that method is unsupported, the client checks `client.userBoot` under `team.prefs`. These web endpoints can change. Each `custom_status_presets` row contains an emoji, text, alternate text and expiration. Ignore invalid rows and unrecognized durations. An explicit opt-out from custom presets or an empty list selects the local defaults. Compute an all-day expiration from the next local midnight after the scheduled start, including on daylight saving transitions.

The controller caches successful reads for five minutes within the session. A failed read leaves editing available and backs off for 30 seconds or the server’s retry interval. Sign-out discards the cache. Status writes and scheduling run independently of suggestion loading.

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
5. On a Google APIs emulator, use direct password sign-in, Auto availability and enable cloud messaging. Wait for the verified state and check the listener has stopped. Reboot, unlock once, put the screen to sleep and use `adb shell am kill io.github.tvk.fossslack.debug` for the debug package. Confirm that `pidof` returns no process. Have a consenting tester send a mention. Compare the Slack timestamp with the protected broadcast and the Android notification. Repeat during deep Doze on a disposable emulator. The immediate read should complete without waiting for the retry job. A force-stop prevents ordinary background delivery.
6. Stop alerts, confirm the listener disappears and sign out. Reopen the app to verify that no message or account appears.

The automated journey validates the Android behavior independently of Slack availability. Live sign-in, workspace policy and web session compatibility still require a live check for each candidate.


## Cloud messaging tests

The default Android suite uses local fixtures for Slack and token issuance. `CloudPushJourneyTest` exercises the Android receiver and notification manager. `PushWindowTest` covers the immediate read, burst handling, network failure and broadcast deadline. `CloudPushTest` covers the handshake, timing, cancellation and rotation. `PushDeviceTest` checks the manifest permission, Android Keystore storage and job lifecycle.

To contact the installed Play services or microG on a disposable device, install the debug app and test APK and run the following command. This opt-in test requests a real address for the app. It does not disclose the address or contact Slack.

```sh
adb shell am instrument -w -e liveProvider true \
  -e class io.github.tvk.fossslack.PushDeviceTest#liveProviderRegistration \
  io.github.tvk.fossslack.debug.test/androidx.test.runner.AndroidJUnitRunner
```

[Use the in-app test](ANDROID_PUSH.md) with a signed-in test workspace to verify Slack delivery separately.

### Opt-in live diagnostics

On a disposable debug installation signed in with a test account, leave alerts, scheduled statuses and forced Active off. Use the Android test APK from the same build. These checks are skipped by default. The registration check adds a temporary destination and requests removal afterward.

```sh
adb shell am instrument -w -e liveSlack true -e class io.github.tvk.fossslack.LiveNativeSessionCheck io.github.tvk.fossslack.debug.test/androidx.test.runner.AndroidJUnitRunner
adb shell am instrument -w -e liveSlack true -e class io.github.tvk.fossslack.LiveRegistrationCheck io.github.tvk.fossslack.debug.test/androidx.test.runner.AndroidJUnitRunner
```
