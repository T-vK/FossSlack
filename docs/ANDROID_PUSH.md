# Can FossSlack use Slack’s Android push notifications?

**Slack rejected the web session in a live registration test.** Its `push.add` method returned `not_allowed_token_type`. Changing battery settings or replacing Play services with microG cannot change the Slack session type. Use **Real-time alerts** for a continuous connection or leave **Background alerts** on for polling.

FossSlack includes **experimental, opt-in cloud messaging**. It uses the installed Google Play services or microG and Slack’s Android push API. It needs no separate server, bundled Firebase SDK, Slack app installation or change to the sign-in flow. The API is undocumented and availability varies by device and workspace.

## Try it on your phone

1. Choose **Auto** availability. In microG, enable device registration and cloud messaging if you want to use FCM.
2. Open **⋮ → Account and alerts**. Enable **Background alerts** and then **Cloud messaging (FCM)**. This replaces Real-time alerts only after the test succeeds. Your current listener stays on during setup.
3. Wait for **Test notification received**. This means the app received a test for this workspace from the expected sender and Slack accepted the acknowledgement. If Slack rejects the sign-in type, keep polling or enable Real-time alerts. For a temporary failure, use **Test again**. Turn cloud messaging off to select Real-time alerts.
4. For a real message check, put the phone to sleep and have another account send a DM. Check Slack’s mobile notification settings and any notification schedule. A test push can succeed even when Slack suppresses an ordinary message.

**Privacy.** Slack receives a token for the installation, a random device identifier, the FossSlack client description and work profile information. Google can process Slack’s notification payload, which may contain message details. The Android receiver checks the protected sender permission, sender number and workspace. Validated channel and thread identifiers can prioritize a joined conversation before the unread count updates. Alerts are built from Slack’s authenticated inbox and history. The app keeps the registration encrypted under Android Keystore and separate from saved sign-in entries. Disabling alerts, switching accounts or signing out discards it locally and attempts to deregister the old destination. Network or session errors may prevent remote cleanup.

## How FossSlack handles delivery

FossSlack requests a registration token for its own package using Slack’s public sender number. This interface is [deprecated in favor of Firebase installation IDs](https://firebase.google.com/docs/cloud-messaging/migrate/tokens-to-fids) and may stop working. The app uses its own Android identity and no copied API keys. The Slack session stays between FossSlack and Slack.

The client registers the address with `push.add`, asks Slack to send a targeted `push.test` and waits up to 20 seconds after the response for a matching test. The notification can arrive before the HTTP response. When Slack supplies an ID with the response, the IDs must match. Otherwise the app accepts a test ID from the protected receiver for that sender and workspace within the pending test window. It then calls `push.ack`. An HTTP success alone never enables push.

After verification, a network job wakes for incoming events. Android may defer expedited work. A separate recovery job checks for missed top-level DMs and mentions about every 15 minutes and checks the provider token daily. A new token triggers a new verification. The existing per-room cursors suppress duplicates and respect mutes. Cold starts defer network requests until there is work. Thread-only replies can be missed. **Active** still needs a continuous Slack connection and a wake lock.

## What the Android APK shows

This is a static inspection of `com.Slack` 26.12.30.0 (version code 90016512), obtained from [APKPure](https://apkpure.net/slack/com.Slack/download). Android’s `apksigner` verified the base APK’s v3 signature. The signing certificate matches [Slack’s published fingerprints](https://slack.com/.well-known/assetlinks.json) for `com.Slack`. The base APK’s SHA-256 was `2a570d3c057760b210d8c5d76e266d35146c20ae8ad4030dfaf83bfbc09e2662`.

1. **Get a delivery address.** The manifest assigns Firebase messaging events to `SlackFirebaseMessagingService`. Its `onNewToken` callback passes the Firebase Cloud Messaging (FCM) token to `PushTokenUpdaterImpl`, which stores it and schedules registration per workspace.
2. **Associate the phone with a workspace.** `AuthedPushApiImpl.pushAdd` fetches the workspace’s Slack token. The `PushApi.add` interface declares a form-encoded POST to `push.add` with separate Slack and Firebase tokens (`token` and `push_token`). The client also supplies an app identifier, device ID, user-agent description, notification settings, payload version and work profile information.
3. **Check delivery.** The app’s diagnostics distinguish a failed `push.add`, a failed `push.test` and a successful `push.test` with no message received within ten seconds. The receiving service reads the workspace and test ID and initiates an acknowledgement through `push.ack`. The API also declares `push.remove` for deregistration.

## Where the Slack authorization comes from

The inspected app uses the Slack account credential it received during sign-in. There is no separate Slack login in the Firebase callback.

- **Sign-in.** `SignInRepositoryImpl.handleSignInResponse` reads the Slack account token from the sign-in response, updates the account and queues push registration. The APK’s manifest declares no `android.accounts.AccountAuthenticator` through which another app could request a Slack session.
- **Registration.** `AuthedPushApiImpl.pushAdd` calls `AuthTokenFetcherImpl.fetchByTeamId` to resolve the account credential for the workspace. It passes the FCM address separately. Getting a fresh FCM token leaves the Slack credential unchanged.
- **FossSlack.** [Session](../app/src/main/java/io/github/tvk/fossslack/Session.kt) represents a Slack web session. The password and email-code options in the web form both lead to the web client. The live `push.add` response was [`not_allowed_token_type`](https://docs.slack.dev/reference/methods/auth.test/). That establishes the result for this session. It does not identify every credential type Slack would accept.

Slack’s [mobile OAuth flow with PKCE](https://docs.slack.dev/authentication/using-pkce/) lets a registered public client obtain [scoped app access](https://docs.slack.dev/authentication/tokens/). The [token exchange method](https://docs.slack.dev/reference/methods/oauth.v2.exchange/) migrates existing app tokens to rotation. Neither documents issuance of the Android client’s session to another app. The [scope directory](https://docs.slack.dev/reference/scopes/) lists no grant for `push.add`. A third-party OAuth token has not been tested for this purpose.

## Can Slack tell which app is registering?

**At Slack**, the registration form contains a client identifier and description. Neither proves which APK made the request. The inspected form has no explicit signing certificate or Play Integrity field. Slack can check the type of session it issued. The live test established a token-type restriction. It did not establish whether Slack also checks the APK’s identity. The [public method directory](https://docs.slack.dev/reference/methods/) does not specify a third-party registration contract.

**At Google**, the [Firebase Installations SDK](https://github.com/firebase/firebase-android-sdk/blob/main/firebase-installations/src/main/java/com/google/firebase/installations/remote/FirebaseInstallationServiceClient.java#L443-L456) sends the Android package name and signing certificate fingerprint to Firebase. The same headers appear in the APK’s `FirebaseInstallationServiceClient`. Google supports [optional Android app restrictions](https://docs.cloud.google.com/docs/authentication/api-keys#android). The APK does not reveal Slack’s server-side configuration. [FCM also checks the sender](https://firebase.google.com/docs/cloud-messaging/error-codes#rest). A registration tied only to FossSlack’s own Firebase project would give Slack’s sender a `SENDER_ID_MISMATCH` error.

## What was verified

Google Play services 23.18.18 on Android 14 and 26.11.36 on Android 17 returned real tokens for the FossSlack debug package with Slack’s sender number. On Android 17, we signed in to a test workspace with the published 0.1.5 APK. Slack declined registration, and the background listener stayed active. An isolated diagnostic using the same login flow confirmed the error code at `push.add`, before `push.test`. No Slack push was delivered. This result applies to the tested web session. We did not test a microG device.

**Live fallback test.** With the Android 17 emulator screen asleep, Slack posted a scheduled mention in a private channel containing only the test user. The signed 0.1.5 build displayed a matching Android notification through its existing polling listener. We verified the message in Slack and archived the channel. This was a real polling delivery.

An Android journey using a simulated provider and Slack API verified the receiver, test acknowledgement, foreground-service shutdown, job scheduling, authenticated message selection and duplicate suppression. That exercise used synthetic events.

## What microG changes

microG [implements FCM](https://github.com/microg/GmsCore/wiki/Implementation-Status). Its [network documentation](https://github.com/microg/GmsCore/wiki/Google-Network-Connections) explains why push requires device registration and communication with Google. Enabling these services can provide the delivery mechanism. Slack still needs a way to address the recipient.

For a Google-free setup, leave cloud messaging off and choose regular background checks or Real-time alerts. The latter trades battery life for a continuously connected Slack socket, a partial wake lock and a warning after a sustained disconnect.
